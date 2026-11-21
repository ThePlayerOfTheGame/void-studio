"""Rewrite a PE so every section's file offset equals its RVA (page-aligned): Wine can then mmap
the sections from the file instead of reading them into anonymous memory.

RobloxStudioBeta.exe has FileAlignment 0x200, so Wine reads its .text and .rdata (~200 MB) into
anonymous memory, which only swap can take. Rewritten, they are file-backed pages Android can drop and
read again. POCO F1, Studio 0.747: ~250 MB less memory that has to stay in RAM or swap.
The rewrite drops the Authenticode signature (its table points at file offsets); nothing on the phone
checks it, and studioinstall.py only checks downloads.

A PE with data past its last section other than its signature (an installer's payload, a self-extractor's archive,
debug data outside the sections) is never rewritten: that overlay would be lost.

  perealign.py SRC DST          write the rewritten copy to DST
  perealign.py --in-place EXE   rewrite EXE (through a temporary file; the original stays on failure)
  perealign.py --in-place [--min-size BYTES] FILE...
                                each FILE at least BYTES long (default 0) rewritten; a line per file:
                                "realigned PATH", "unchanged PATH" or "failed PATH: why"
Exit status: 0 rewritten, 1 nothing to do (already mappable, or a PE this does not handle), 2 error. With several
files: 0 unless one failed (2).
"""
import mmap, os, struct, sys

PAGE = 0x1000

def layout(data):
    """How the realigned file is made from DATA (the original's bytes, a mapped file): (headers, sections, patches,
    size), or None when there is nothing to do. HEADERS are the new file's first bytes, rewritten; SECTIONS
    (rva, raw offset, size, padded size) are copied from DATA to file offset == RVA; PATCHES (offset, bytes) go over
    the copied sections; SIZE is the new file's length. Nothing of the sections is held in memory."""
    pe = struct.unpack_from('<I', data, 0x3c)[0]
    if data[pe:pe + 4] != b'PE\0\0':
        return None
    nsec = struct.unpack_from('<H', data, pe + 6)[0]
    optsz = struct.unpack_from('<H', data, pe + 20)[0]
    opt = pe + 24
    magic = struct.unpack_from('<H', data, opt)[0]
    if magic != 0x20b:
        return None
    salign, falign = struct.unpack_from('<II', data, opt + 32)
    if salign != PAGE:
        return None
    sec0 = opt + optsz
    secs = []
    for i in range(nsec):
        o = sec0 + 40 * i
        vs, va, rs, rp = struct.unpack_from('<IIII', data, o + 8)
        secs.append((o, vs, va, rs, rp))
    if all(rp % PAGE == 0 for _, _, _, rs, rp in secs if rs):
        return None   # already mappable
    if overlay(data, opt, secs):
        return None   # data past the sections that the rewrite would drop
    hdr_end = sec0 + 40 * nsec
    first_va = min(va for _, _, va, _, _ in secs)
    if hdr_end > first_va:
        return None
    head = bytearray(data[:hdr_end]) + bytes(first_va - hdr_end)
    def to_new(off):
        for _, vs, va, rs, rp in secs:
            if rs and rp <= off < rp + rs:
                return va + (off - rp)
        return 0
    def to_old(rva):
        for _, vs, va, rs, rp in secs:
            if rs and va <= rva < va + rs:
                return rp + (rva - va)
        return None
    pieces, end = [], first_va
    for o, vs, va, rs, rp in secs:
        if not rs:
            continue
        size = min(rs, (vs + PAGE - 1) & ~(PAGE - 1)) if vs else rs
        if end > va:
            return None
        padded = (size + PAGE - 1) & ~(PAGE - 1)
        pieces.append((va, rp, size, padded))
        end = va + padded
        struct.pack_into('<II', head, o + 16, padded, va)
    struct.pack_into('<I', head, opt + 36, PAGE)                     # FileAlignment
    struct.pack_into('<I', head, opt + 60, first_va)                 # SizeOfHeaders
    struct.pack_into('<I', head, opt + 64, 0)                        # CheckSum
    ndir = struct.unpack_from('<I', data, opt + 108)[0]
    dirs = opt + 112
    patches = []
    if ndir > 4:
        struct.pack_into('<II', head, dirs + 8 * 4, 0, 0)            # certificate table (file offset)
    if ndir > 6:
        rva, size = struct.unpack_from('<II', data, dirs + 8 * 6)   # debug directory: file pointers
        for e in range(rva, rva + size, 28):                        # file offset == RVA in the new file
            old = to_old(e)
            if e + 28 <= end and old is not None and old + 28 <= len(data):
                ptr = struct.unpack_from('<I', data, old + 24)[0]
                patches.append((e + 24, struct.pack('<I', to_new(ptr))))
    return head, pieces, patches, end


def overlay(data, opt, secs):
    """Whether DATA has bytes past its last section's raw data other than the certificate table (Authenticode, which
    the rewrite drops on purpose) and a little zero padding: an overlay the rewritten file would not carry."""
    end = max((rp + rs for _, _, _, rs, rp in secs if rs), default=0)
    size = len(data)
    if size <= end:
        return False
    ndir = struct.unpack_from('<I', data, opt + 108)[0]
    cert_off = cert_size = 0
    if ndir > 4:
        cert_off, cert_size = struct.unpack_from('<II', data, opt + 112 + 8 * 4)   # a file offset, not an RVA
    rest = []
    if cert_size and cert_off >= end:
        rest = [(end, cert_off), (cert_off + cert_size, size)]
    else:
        rest = [(end, size)]
    for lo, hi in rest:
        if hi > lo and (hi - lo > PAGE or any(data[lo:hi])):
            return True
    return False


def write(data, plan, out):
    """The realigned file into OUT (a binary file, seekable), section by section from DATA."""
    head, pieces, patches, end = plan
    out.write(head)
    for va, rp, size, padded in pieces:
        out.seek(va)               # (a gap is zeros: a hole in a file, filled in by BytesIO)
        out.write(data[rp:rp + size])   # a view of the mapped file: no copy of the section
        out.write(bytes(padded - size))
    for at, value in patches:
        out.seek(at)
        out.write(value)
    out.seek(end)


def realign(data):
    """The realigned image in memory (a bytearray), or None. For small files and tests; rewrite() streams."""
    plan = layout(data)
    if plan is None:
        return None
    import io
    out = io.BytesIO()
    write(data, plan, out)
    return bytearray(out.getbuffer()[:plan[3]])


def rewrite(src, dst):
    """1 if DST was written, 0 if there was nothing to do. The source is mapped, not read, and the new file is
    written straight from it: building the ~240 MB result in Python's memory first peaked at ~380 MB on a phone,
    just before Studio starts. A failed write (a full disk) leaves no .part behind."""
    part = dst + '.part'
    with open(src, 'rb') as f, mmap.mmap(f.fileno(), 0, access=mmap.ACCESS_READ) as m:
        with memoryview(m) as data:   # slices of a memoryview are views, not copies of the sections
            plan = layout(data)
            if plan is None:
                return 0
            try:
                with open(part, 'wb') as out:
                    write(data, plan, out)
                    out.truncate(plan[3])
            except BaseException:
                try:
                    os.unlink(part)
                except OSError:
                    pass
                raise
    try:
        os.chmod(part, os.stat(src).st_mode & 0o777)
    except OSError:
        pass
    os.replace(part, dst)
    return 1


def rewrite_all(paths, min_size=0):
    """--in-place on each of PATHS at least MIN_SIZE bytes long: a line per file; 0, or 2 when one failed."""
    status = 0
    for path in paths:
        try:
            if not os.path.isfile(path) or os.path.getsize(path) < min_size:
                continue
            done = rewrite(path, path)
            print('%s %s' % ('realigned' if done else 'unchanged', path), flush=True)
        except (OSError, ValueError, struct.error) as error:
            print('failed %s: %s' % (path, error), flush=True)
            status = 2
    return status


if __name__ == '__main__':
    args = sys.argv[1:]
    if args[:1] == ['--in-place'] and (len(args) > 2 or args[1:2] == ['--min-size']):
        rest, min_size = args[1:], 0
        if rest[:1] == ['--min-size']:
            try:
                min_size = int(rest[1])
            except (IndexError, ValueError):
                print(__doc__, file=sys.stderr)
                sys.exit(2)
            rest = rest[2:]
        sys.exit(rewrite_all(rest, min_size))
    try:
        if args[:1] == ['--in-place'] and len(args) == 2:
            done = rewrite(args[1], args[1])
        elif len(args) == 2:
            done = rewrite(args[0], args[1])
        else:
            print(__doc__, file=sys.stderr)
            sys.exit(2)
    except (OSError, ValueError, struct.error) as error:
        print('perealign: %s' % error, file=sys.stderr)
        sys.exit(2)
    print('realigned' if done else 'unchanged')
    sys.exit(0 if done else 1)

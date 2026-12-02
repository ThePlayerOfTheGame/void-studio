#!/usr/bin/env python3
"""Keep the built-in plugin loader's signature check bypassed, and Void's Explorer plugin installed.

Studio deserializes a built-in plugin, then asks a gate function whether the file carries Roblox's
signature; on false it logs

    [FLog::PluginLoadingEnhanced] Failed to verify signature for plugin '{}'

and refuses the plugin. Void's Explorer plugin is edited (the native Multi-Select button on Explorer's
search row), so it cannot carry that signature. This rewrites the check from

    84 c0        test al, al
    0f 85 ...    jne  <load>

to

    0c 01        or al, 1
    0f 85 ...    jne  <load>

so the gate's answer is always taken as good and the plugin is loaded and deserialized normally. The
failure branch that logs the message is never reached. Only built-in plugins gain this: Studio's
user-plugin reader still refuses the format-29 Source chunks of the built-in file.

The site is found the way studiomultitouch.dll finds its engine routines: by role, never by a fixed
address or a whole-function signature. In the function that references the message (found through its
string and .pdata), exactly one `call <function start>; test al, al; jne <same function>` is accepted;
anything else is left alone ("unsupported"). A Studio update that only recompiles the loader is
therefore still patched, while an update that changes its shape runs stock: Explorer still loads, just
without Void's button.

  pluginpatch.py check EXE             one JSON line: ok / already / unsupported (exit 0, 0, 1)
  pluginpatch.py patch EXE             the same, applied (exit 0 when patched/already, 1 unsupported)
  pluginpatch.py install VERSION_DIR   for studio.sh and studioupdate.py: patch
                                       VERSION_DIR/RobloxStudioBeta.exe and put
                                       ROBLOX/Void/ExplorerPlugin.rbxm into the version's
                                       BuiltInStandalonePlugins/Optimized_Embedded_Signature/ slot
                                       (the stock file is kept there as ExplorerPlugin.rbxm.stock).
                                       The mod is installed only while the build's stock Explorer
                                       plugin still matches Void/ExplorerPlugin.stock.rbxm, the stock it
                                       was made from: a Studio that changed Explorer runs stock instead.

install is quiet when a stamp (VERSION_DIR/.studio-droid-pluginpatch) shows the same exe already
handled, and prints one line per change. It never installs the modified plugin over an exe it could not
patch: the stock plugin would fail the signature check.

/root/.studio-droid-no-pluginpatch turns the launch-time install off (see studio.sh).
"""
import json
import mmap
import os
import re
import shutil
import struct
import sys
from bisect import bisect_right

LITERAL = b"[FLog::PluginLoadingEnhanced] Failed to verify signature for plugin '{}'"
FORCED = b'\x0c\x01'      # or al, 1: ZF=0, so the jne to the load path is taken
# lea r64, [rip+disp32]: the loader points at the message before calling its logging helper.
LEA = re.compile(rb'[\x48\x4c]\x8d[\x05\x0d\x15\x1d\x25\x2d\x35\x3d](....)', re.S)
# call rel32; test al,al or or al,1; jne rel32  (the check, also found once it is patched).
GATE = re.compile(rb'\xe8(....)(?:\x84\xc0|\x0c\x01)\x0f\x85(....)', re.S)

STAMP = '.studio-droid-pluginpatch'
FAST_STAMP = STAMP + '.fast'
PATCHER = 1                  # bump when the locator or the patched bytes change: stamps are redone
PLUGIN = os.path.join('Void', 'ExplorerPlugin.rbxm')
PLUGIN_SLOT = os.path.join('BuiltInStandalonePlugins', 'Optimized_Embedded_Signature', 'ExplorerPlugin.rbxm')


class Unsupported(Exception):
    """This exe does not have the check in a shape this patcher knows; leave it alone."""


class Unreadable(Exception):
    """The exe could not be read as a PE32+ file."""


def _u16(data, off):
    return struct.unpack_from('<H', data, off)[0]


def _u32(data, off):
    return struct.unpack_from('<I', data, off)[0]


def sections(data):
    """[(name, virtual address, virtual size, file offset, file size)] of a PE32+ file."""
    pe = _u32(data, 0x3c)
    if data[pe:pe + 4] != b'PE\0\0' or _u16(data, pe + 4) != 0x8664:
        raise Unreadable('not an x86-64 PE file')
    count, opt_size = _u16(data, pe + 6), _u16(data, pe + 20)
    opt = pe + 24
    if _u16(data, opt) != 0x20b:
        raise Unreadable('not a PE32+ optional header')
    out = []
    for i in range(count):
        at = opt + opt_size + 40 * i
        name = data[at:at + 8].rstrip(b'\0').decode('latin1')
        virtual_size, address, raw_size, raw = struct.unpack_from('<IIII', data, at + 8)
        out.append((name, address, virtual_size, raw, raw_size))
    if not out:
        raise Unreadable('no sections')
    return out


def _rva_of(sections_, offset):
    for _, address, _, raw, raw_size in sections_:
        if raw <= offset < raw + raw_size:
            return address + offset - raw
    return None


def _file_of(sections_, rva):
    for _, address, virtual_size, raw, raw_size in sections_:
        if address <= rva < address + max(virtual_size, raw_size):
            return raw + rva - address
    return None


def _functions(data, sections_):
    """[(start, end)] of the .pdata function table, as RVAs."""
    pe = _u32(data, 0x3c)
    table, size = struct.unpack_from('<II', data, pe + 24 + 112 + 3 * 8)
    if not table or size < 12 or size % 12:
        raise Unsupported('no .pdata function table')
    # The directory holds an RVA; an exe fresh from Roblox's installer has file offsets that differ.
    raw = _file_of(sections_, table)
    if raw is None or raw + size > len(data):
        raise Unsupported('the .pdata function table is not in a file-backed section')
    return [struct.unpack_from('<II', data, raw + 12 * i) for i in range(size // 12)]


def find_site(data):
    """(site RVA, call target RVA, jne target RVA) of the one loader check, or Unsupported."""
    sections_ = sections(data)
    text = next((s for s in sections_ if s[0] == '.text'), None)
    if text is None:
        raise Unsupported('no .text section')
    offsets = []
    at = data.find(LITERAL)
    while at >= 0:
        offsets.append(at)
        at = data.find(LITERAL, at + 1)
    if not offsets:
        raise Unsupported('the plugin signature message was not found')
    functions = _functions(data, sections_)
    starts = {begin for begin, end in functions}
    _, text_rva, _, text_raw, text_size = text
    refs = set()
    for literal in offsets:
        literal_rva = _rva_of(sections_, literal)
        if literal_rva is None:
            continue
        # The loader's lea to the message, in .text only (the string itself sits in .rdata).
        for m in LEA.finditer(data, text_raw, text_raw + text_size):
            instruction_rva = text_rva + m.start() - text_raw
            displacement = struct.unpack_from('<i', data, m.start() + 3)[0]
            if instruction_rva + 7 + displacement == literal_rva:
                refs.add(instruction_rva)
    if not refs:
        raise Unsupported('no code points at the plugin signature message')
    found = set()
    function_starts = [begin for begin, end in functions]
    for reference in refs:
        i = bisect_right(function_starts, reference) - 1
        if i < 0 or not (functions[i][0] <= reference < functions[i][1]):
            continue
        begin, end = functions[i]
        raw = _file_of(sections_, begin)
        if raw is None:
            continue
        for m in GATE.finditer(data, raw, raw + (end - begin)):
            site = begin + m.start() - raw + 5          # the test al, al (the two bytes rewritten)
            call_target = site + struct.unpack_from('<i', data, m.start() + 1)[0]
            jne_target = site + 8 + struct.unpack_from('<i', data, m.start() + 9)[0]
            if call_target not in starts:                    # a real .pdata function start
                continue
            if not (begin <= jne_target < end) or jne_target <= site:
                continue
            if not (text_rva <= call_target < text_rva + text_size):
                continue
            found.add((site, call_target, jne_target))
    if not found:
        raise Unsupported('the signature check is not in the shape this patcher knows')
    if len(found) > 1:
        raise Unsupported('the signature check matches %d places; refusing to choose' % len(found))
    return found.pop()


def _inspect(path):
    """Open PATH read-only (mapped: Studio's exe is ~225 MB) and locate the check."""
    try:
        with open(path, 'rb') as stream:
            with mmap.mmap(stream.fileno(), 0, access=mmap.ACCESS_READ) as data:
                site, call, jne = find_site(data)
                offset = _file_of(sections(data), site)
                if offset is None:
                    raise Unsupported('the check is not in a file-backed section')
                already = data[offset:offset + 2] == FORCED
                return {'plugin': 'already' if already else 'ok', 'offset': offset,
                        'rva': site, 'call': call, 'jne': jne}
    except OSError as error:
        raise Unreadable(str(error))
    except struct.error as error:
        raise Unreadable('truncated PE data (%s)' % error)


def check(path):
    """{"plugin": "ok"|"already"|"unsupported"|"unreadable", ...} for an exe on disk."""
    try:
        return _inspect(path)
    except Unsupported as error:
        return {'plugin': 'unsupported', 'error': str(error)}
    except Unreadable as error:
        return {'plugin': 'unreadable', 'error': str(error)}


def patch(path):
    """Rewrite the check in PATH (through a temporary copy), returning check()'s result plus 'changed'."""
    info = check(path)
    if info['plugin'] != 'ok':
        return info
    part = path + '.pluginpatch.part'
    try:
        shutil.copyfile(path, part)
        with open(part, 'r+b') as out:
            out.seek(info['offset'])
            out.write(FORCED)
            out.flush()
            os.fsync(out.fileno())
        os.chmod(part, os.stat(path).st_mode & 0o777)
        os.replace(part, path)
    except BaseException:
        try:
            os.unlink(part)
        except OSError:
            pass
        raise
    info['plugin'] = 'patched'
    info['changed'] = True
    return info


def _same(a, b):
    """Whether two files exist and hold the same bytes (the plugin is ~2.3 MB)."""
    try:
        if os.path.getsize(a) != os.path.getsize(b):
            return False
        with open(a, 'rb') as one, open(b, 'rb') as two:
            while True:
                left, right = one.read(1 << 20), two.read(1 << 20)
                if left != right:
                    return False
                if not left:
                    return True
    except OSError:
        return False


def _copy(src, dst):
    part = dst + '.pluginpatch.part'
    shutil.copyfile(src, part)
    os.chmod(part, 0o600)
    os.replace(part, dst)


def _stamp_read(path):
    try:
        with open(path) as stream:
            stamp = json.load(stream)
        return stamp if isinstance(stamp, dict) and stamp.get('patcher') == PATCHER else None
    except (OSError, ValueError):
        return None


def _stamp_write(path, stamp):
    part = path + '.part'
    with open(part, 'w') as stream:
        json.dump(stamp, stream)
    os.replace(part, path)


def _key(path):
    try:
        info = os.stat(path)
        return [info.st_size, info.st_mtime_ns]
    except OSError:
        return None


def _patched_bytes(path, offset):
    if offset is None:
        return False
    try:
        with open(path, 'rb') as stream:
            stream.seek(offset)
            return stream.read(2) == FORCED
    except OSError:
        return False


def _stat_token(path):
    try:
        st = os.stat(path)
    except OSError:
        return '-'
    return '%d:%d' % (st.st_size, int(st.st_mtime))


def _fast_stamp_write(version_dir, exe, source, target):
    path = os.path.join(version_dir, FAST_STAMP)
    part = path + '.part'
    token = '%d %s %s %s\n' % (PATCHER, _stat_token(exe), _stat_token(source), _stat_token(target))
    try:
        with open(part, 'w') as stream:
            stream.write(token)
        os.replace(part, path)
    except OSError:
        pass


def install(version_dir, plugin=None):
    """Patch VERSION_DIR/RobloxStudioBeta.exe and put the modified Explorer plugin in its slot.

    Returns the lines to log (empty when a stamp says this exe and plugin were already handled).
    ROBLOX is VERSION_DIR/../..; the modified plugin defaults to ROBLOX/Void/ExplorerPlugin.rbxm and
    the stock file is kept as ExplorerPlugin.rbxm.stock beside the slot.
    """
    exe = os.path.join(version_dir, 'RobloxStudioBeta.exe')
    if not os.path.isfile(exe):
        raise Unreadable('no RobloxStudioBeta.exe in ' + version_dir)
    stamp_path = os.path.join(version_dir, STAMP)
    stamp = _stamp_read(stamp_path)
    key = _key(exe)
    fresh, state, offset = False, None, None
    if stamp and stamp.get('exe') == key and stamp.get('state') in ('ok', 'unsupported'):
        state, offset = stamp['state'], stamp.get('offset')
        if state == 'ok' and not _patched_bytes(exe, offset):
            state, offset = None, None     # the exe was replaced under the stamp: look again
    lines = []
    if state is None:
        fresh = True
        info = patch(exe)
        result, offset = info['plugin'], info.get('offset')
        state = 'ok' if result in ('ok', 'already', 'patched') else result
        if result == 'patched':
            lines.append('built-in plugin signature check rewritten at 0x%x' % offset)
        elif result == 'already':
            lines.append('built-in plugin signature check already rewritten at 0x%x' % offset)
        elif result == 'unsupported':
            lines.append('built-in plugin signature check left alone (%s; Explorer loads stock)'
                         % info.get('error', state))
        else:
            lines.append('built-in plugin signature check could not be read (%s; Explorer loads stock)'
                         % info.get('error', state))
        key = _key(exe) or key
        _stamp_write(stamp_path, {'patcher': PATCHER, 'exe': key, 'state': state,
                                  'offset': offset, 'error': info.get('error', '')})
    roblox = os.path.dirname(os.path.dirname(os.path.abspath(version_dir)))
    source = plugin or os.path.join(roblox, PLUGIN)
    target = os.path.join(version_dir, PLUGIN_SLOT)
    stock = target + '.stock'
    if state == 'ok':
        baseline = os.path.join(roblox, 'Void', 'ExplorerPlugin.stock.rbxm')
        if os.path.isfile(source):
            if not _same(source, target):
                if os.path.isfile(target) and not os.path.isfile(stock):
                    _copy(target, stock)     # this build's pristine plugin, for restore
                # The mod may only replace the stock file it was made from. A Studio update that changes
                # Explorer needs a mod rebuilt from the new plugin; the old one could break Explorer.
                comparable = os.path.isfile(stock) and os.path.isfile(baseline)
                if comparable and not _same(stock, baseline):
                    if fresh:
                        lines.append('the built-in Explorer plugin changed in this Studio build; '
                                     'not installing the modified one (rebuild it from %s)' % target)
                else:
                    if not os.path.isfile(baseline) and os.path.isfile(stock):
                        _copy(stock, baseline)   # the stock this mod is made from, for later updates
                    os.makedirs(os.path.dirname(target), exist_ok=True)
                    _copy(source, target)
                    lines.append('modified Explorer plugin installed from ' + source)
        elif fresh:
            lines.append('no modified Explorer plugin at %s; Explorer left stock' % source)
    else:
        # The exe is stock: a modified plugin in the slot would fail its signature check.
        if os.path.isfile(stock) and os.path.isfile(target) and not _same(stock, target):
            _copy(stock, target)
            lines.append('stock Explorer plugin restored (the loader could not be patched)')
    if plugin is None and state in ('ok', 'unsupported'):
        _fast_stamp_write(version_dir, exe, source, target)
    return lines


def _json(info):
    line = {'plugin': info['plugin']}
    for name in ('offset', 'rva', 'call', 'jne'):
        if info.get(name) is not None:
            line[name] = '0x%x' % info[name]
    if info.get('error'):
        line['error'] = info['error']
    if info.get('changed'):
        line['changed'] = True
    return json.dumps(line)


def main(argv):
    if len(argv) == 2 and argv[0] in ('check', 'patch'):
        info = check(argv[1]) if argv[0] == 'check' else patch(argv[1])
        print(_json(info), flush=True)
        if info['plugin'] in ('ok', 'already', 'patched'):
            return 0
        return 2 if info['plugin'] == 'unreadable' else 1
    if len(argv) in (2, 4) and argv[0] == 'install' and (len(argv) == 2 or argv[2] == '--plugin'):
        try:
            for line in install(argv[1], argv[3] if len(argv) == 4 else None):
                print(line, flush=True)
        except (OSError, ValueError, Unreadable) as error:
            print('pluginpatch: %s' % error, file=sys.stderr)
            return 2
        return 0
    print(__doc__, file=sys.stderr)
    return 2


if __name__ == '__main__':
    sys.exit(main(sys.argv[1:]))

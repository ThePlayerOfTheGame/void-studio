"""perealign.py on a small synthetic PE32+ (no Roblox files): sections move to file offset == RVA, their
bytes come along unchanged, a second run has nothing to do, and anything else is left alone."""
import importlib.util
import os
from pathlib import Path
import struct
import subprocess
import sys
import tempfile
import unittest

SCRIPTS = Path(__file__).resolve().parents[1] / 'studio/src/main/assets/scripts'
spec = importlib.util.spec_from_file_location('perealign', SCRIPTS / 'perealign.py')
perealign = importlib.util.module_from_spec(spec)
spec.loader.exec_module(perealign)

PAGE = 0x1000


def make_pe(sections):
    """A PE32+ with FileAlignment 0x200: SECTIONS is a list of (name, rva, data)."""
    pe, opt_size = 0x80, 240
    sec0 = pe + 24 + opt_size
    raw = 0x400   # headers, then each section's data at the next 0x200 boundary
    headers = bytearray(raw)
    headers[0:2] = b'MZ'
    struct.pack_into('<I', headers, 0x3c, pe)
    headers[pe:pe + 4] = b'PE\0\0'
    struct.pack_into('<HH', headers, pe + 4, 0x8664, len(sections))
    struct.pack_into('<H', headers, pe + 20, opt_size)
    opt = pe + 24
    struct.pack_into('<H', headers, opt, 0x20b)
    struct.pack_into('<II', headers, opt + 32, PAGE, 0x200)      # SectionAlignment, FileAlignment
    struct.pack_into('<I', headers, opt + 60, raw)               # SizeOfHeaders
    struct.pack_into('<I', headers, opt + 108, 16)               # NumberOfRvaAndSizes (all zero)
    body = bytearray()
    for i, (name, rva, data) in enumerate(sections):
        o = sec0 + 40 * i
        size = (len(data) + 0x1ff) & ~0x1ff
        headers[o:o + 8] = name.ljust(8, b'\0')
        struct.pack_into('<IIII', headers, o + 8, len(data), rva, size, raw + len(body))
        body += data + bytes(size - len(data))
    return bytes(headers + body)


def sections(image):
    pe = struct.unpack_from('<I', image, 0x3c)[0]
    count = struct.unpack_from('<H', image, pe + 6)[0]
    sec0 = pe + 24 + struct.unpack_from('<H', image, pe + 20)[0]
    out = []
    for i in range(count):
        vs, va, rs, rp = struct.unpack_from('<IIII', image, sec0 + 40 * i + 8)
        out.append((va, rp, image[rp:rp + vs]))
    return out


class PeRealignTests(unittest.TestCase):
    def setUp(self):
        self.text = bytes(range(256)) * 20          # 5120 bytes: crosses a page
        self.data = b'studio-droid' * 100
        self.image = make_pe([(b'.text', 0x1000, self.text), (b'.rdata', 0x3000, self.data)])

    def test_sections_land_at_their_rva_with_their_bytes(self):
        out = bytes(perealign.realign(self.image))
        for va, rp, content in sections(out):
            self.assertEqual(va, rp)
            self.assertEqual(rp % PAGE, 0)
        self.assertEqual([c for _, _, c in sections(out)], [self.text, self.data])
        pe = struct.unpack_from('<I', out, 0x3c)[0]
        self.assertEqual(struct.unpack_from('<I', out, pe + 24 + 36)[0], PAGE)   # FileAlignment

    def test_already_mappable_is_left_alone(self):
        out = bytes(perealign.realign(self.image))
        self.assertIsNone(perealign.realign(out))

    def test_not_a_pe32_plus_is_left_alone(self):
        self.assertIsNone(perealign.realign(b'MZ' + bytes(0x3a) + struct.pack('<I', 0x40) + b'XXXX' + bytes(64)))

    def test_in_place_then_nothing_to_do(self):
        with tempfile.TemporaryDirectory() as tmp:
            exe = os.path.join(tmp, 'RobloxStudioBeta.exe')
            with open(exe, 'wb') as f:
                f.write(self.image)
            run = [sys.executable, str(SCRIPTS / 'perealign.py'), '--in-place', exe]
            first = subprocess.run(run, capture_output=True, text=True)
            self.assertEqual((first.returncode, first.stdout.strip()), (0, 'realigned'))
            second = subprocess.run(run, capture_output=True, text=True)
            self.assertEqual((second.returncode, second.stdout.strip()), (1, 'unchanged'))
            self.assertEqual(os.listdir(tmp), ['RobloxStudioBeta.exe'])   # no .part left behind


if __name__ == '__main__':
    unittest.main()

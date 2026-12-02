"""pluginpatch.py on a small synthetic PE32+ (no Roblox files): the signature check is found by role
(call to a .pdata function, test al,al, jne inside the same function), patched once, and the modified
Explorer plugin is installed or restored beside its stock copy."""
import contextlib
import importlib.util
import io
import os
from pathlib import Path
import struct
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[1]
SCRIPTS = ROOT / 'studio/src/main/assets/scripts'
spec = importlib.util.spec_from_file_location('pluginpatch', SCRIPTS / 'pluginpatch.py')
pluginpatch = importlib.util.module_from_spec(spec)
spec.loader.exec_module(pluginpatch)

PAGE = 0x1000
LITERAL = pluginpatch.LITERAL


def make_pe(sections, dirs=None, file_align=0x200):
    """A PE32+ image: SECTIONS is [(name, rva, data)], DIRS {index: (rva, size)}."""
    pe, opt_size = 0x80, 240
    sec0 = pe + 24 + opt_size
    headers_size = 0x400 if file_align == 0x200 else 0x1000
    headers = bytearray(headers_size)
    headers[0:2] = b'MZ'
    struct.pack_into('<I', headers, 0x3c, pe)
    headers[pe:pe + 4] = b'PE\0\0'
    struct.pack_into('<HH', headers, pe + 4, 0x8664, len(sections))
    struct.pack_into('<H', headers, pe + 20, opt_size)
    opt = pe + 24
    struct.pack_into('<H', headers, opt, 0x20b)
    struct.pack_into('<II', headers, opt + 32, PAGE, file_align)   # SectionAlignment, FileAlignment
    struct.pack_into('<I', headers, opt + 60, headers_size)        # SizeOfHeaders
    struct.pack_into('<I', headers, opt + 108, 16)                 # NumberOfRvaAndSizes
    for index, (rva, size) in (dirs or {}).items():
        struct.pack_into('<II', headers, opt + 112 + 8 * index, rva, size)
    body = bytearray()
    raw = headers_size
    for i, (name, rva, data) in enumerate(sections):
        o = sec0 + 40 * i
        size = (len(data) + file_align - 1) & ~(file_align - 1)
        headers[o:o + 8] = name.ljust(8, b'\0')
        struct.pack_into('<IIII', headers, o + 8, len(data), rva, size, raw + len(body))
        body += data + bytes(size - len(data))
    return bytes(headers + body)


def image(literal=LITERAL, first=0x1010, duplicate=False, bad_call=False, file_align=0x200):
    """Text with a gate at 0x1000 and a loader at FIRST that calls it, tests the answer and jumps to
    the load path; .rdata holds LITERAL and .pdata the two functions."""
    gate = 0x1000
    text = bytearray(b'\xc3' + bytes(first - 1 - gate))
    functions = [(gate, gate + 1)]
    hops = [(first, 0x3000)]
    if duplicate:
        hops.append((first + 0x100, 0x3000))
    for start, literal_rva in hops:
        if len(text) < start - gate:
            text += bytes(start - gate - len(text))
        success = start + 23
        call_target = 0x9999 if bad_call and start == first else gate   # not a .pdata function start
        code = b'\x48\x8d\x0d' + struct.pack('<i', literal_rva - (start + 7))
        code += b'\xe8' + struct.pack('<i', call_target - (start + 12))
        code += b'\x84\xc0'                                        # test al, al
        code += b'\x0f\x85' + struct.pack('<i', success - (start + 20))
        code += b'\x31\xc0\xc3'                                    # xor eax,eax; ret (failure)
        code += b'\xb8\x01\x00\x00\x00\xc3'                        # mov eax,1; ret (load)
        text[start - gate:start - gate + len(code)] = code
        functions.append((start, start + 30))
    pdata = b''.join(struct.pack('<III', begin, end, 0) for begin, end in functions)
    rdata = literal + bytes(0x1000 - len(literal))
    sections = [(b'.text', 0x1000, bytes(text)), (b'.rdata', 0x3000, rdata),
                (b'.pdata', 0x4000, pdata)]
    return make_pe(sections, {3: (0x4000, len(pdata))}, file_align=file_align)


class PluginPatchTests(unittest.TestCase):
    def test_finds_the_check_by_role(self):
        data = image()
        site, call, jne = pluginpatch.find_site(data)
        self.assertEqual((site, call), (0x1010 + 12, 0x1000))
        self.assertEqual(jne, 0x1010 + 23)      # the load path, inside the same function

    def test_patch_rewrites_only_the_test_and_is_idempotent(self):
        data = image()
        with tempfile.TemporaryDirectory() as tmp:
            exe = os.path.join(tmp, 'RobloxStudioBeta.exe')
            Path(exe).write_bytes(data)
            first = pluginpatch.patch(exe)
            self.assertEqual(first['plugin'], 'patched')
            offset = first['offset']
            patched = Path(exe).read_bytes()
            self.assertEqual(patched[offset:offset + 2], pluginpatch.FORCED)
            self.assertEqual(patched[offset - 5:offset], data[offset - 5:offset])  # the call is untouched
            self.assertEqual(patched[offset - 5], 0xe8)
            self.assertEqual(pluginpatch.check(exe)['plugin'], 'already')
            again = pluginpatch.patch(exe)
            self.assertEqual(again['plugin'], 'already')
            self.assertNotIn('changed', again)
            self.assertEqual(Path(exe).read_bytes(), patched)

    def test_file_offset_follows_the_section_headers(self):
        data = image()
        with tempfile.TemporaryDirectory() as tmp:
            exe = os.path.join(tmp, 'RobloxStudioBeta.exe')
            Path(exe).write_bytes(data)
            info = pluginpatch.check(exe)
            # FileAlignment 0x200: .text's raw offset is the header size (0x400), not its RVA (0x1000).
            self.assertEqual(info['offset'], 0x400 + 0x10 + 12)
            self.assertEqual(info['rva'], 0x1010 + 12)

    def test_realigned_image_has_offset_equal_to_rva(self):
        # perealign.py rewrites the real exe this way (FileAlignment 0x1000); the patcher may run before
        # or after it, so the file offset must come from the section headers either way.
        data = image(file_align=PAGE)
        with tempfile.TemporaryDirectory() as tmp:
            exe = os.path.join(tmp, 'RobloxStudioBeta.exe')
            Path(exe).write_bytes(data)
            info = pluginpatch.check(exe)
            self.assertEqual(info['plugin'], 'ok')
            self.assertEqual(info['offset'], info['rva'])
            self.assertEqual(pluginpatch.patch(exe)['plugin'], 'patched')

    def test_without_the_message_is_unsupported(self):
        data = image(literal=b'another message')
        with tempfile.TemporaryDirectory() as tmp:
            exe = os.path.join(tmp, 'RobloxStudioBeta.exe')
            Path(exe).write_bytes(data)
            info = pluginpatch.check(exe)
            self.assertEqual(info['plugin'], 'unsupported')
            self.assertIn('signature message', info['error'])

    def test_two_matching_checks_are_refused(self):
        data = image(duplicate=True)
        with tempfile.TemporaryDirectory() as tmp:
            exe = os.path.join(tmp, 'RobloxStudioBeta.exe')
            Path(exe).write_bytes(data)
            info = pluginpatch.check(exe)
            self.assertEqual(info['plugin'], 'unsupported')
            self.assertIn('2 places', info['error'])

    def test_a_call_to_something_that_is_not_a_function_start_is_ignored(self):
        data = image(bad_call=True)
        with tempfile.TemporaryDirectory() as tmp:
            exe = os.path.join(tmp, 'RobloxStudioBeta.exe')
            Path(exe).write_bytes(data)
            self.assertEqual(pluginpatch.check(exe)['plugin'], 'unsupported')

    def test_not_a_pe_is_unreadable(self):
        with tempfile.TemporaryDirectory() as tmp:
            exe = os.path.join(tmp, 'RobloxStudioBeta.exe')
            Path(exe).write_bytes(b'MZ' + bytes(100))
            info = pluginpatch.check(exe)
            self.assertEqual(info['plugin'], 'unreadable')
            with contextlib.redirect_stdout(io.StringIO()):
                self.assertEqual(pluginpatch.main(['check', exe]), 2)


class InstallTests(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.roblox = Path(self.tmp.name)
        self.version = self.roblox / 'Versions' / 'version-test'
        self.slot = self.version / 'BuiltInStandalonePlugins' / 'Optimized_Embedded_Signature'
        self.slot.mkdir(parents=True)
        (self.version / 'RobloxStudioBeta.exe').write_bytes(image())
        (self.slot / 'ExplorerPlugin.rbxm').write_bytes(b'STOCK PLUGIN')
        (self.roblox / 'Void').mkdir()
        self.modified = self.roblox / 'Void' / 'ExplorerPlugin.rbxm'
        self.modified.write_bytes(b'MODIFIED PLUGIN')
        self.baseline = self.roblox / 'Void' / 'ExplorerPlugin.stock.rbxm'

    def tearDown(self):
        self.tmp.cleanup()

    def test_patch_and_modified_plugin_install_once(self):
        lines = pluginpatch.install(str(self.version))
        self.assertTrue(any('rewritten' in line for line in lines))
        self.assertTrue(any('modified Explorer plugin installed' in line for line in lines))
        self.assertEqual((self.slot / 'ExplorerPlugin.rbxm').read_bytes(), b'MODIFIED PLUGIN')
        self.assertEqual((self.slot / 'ExplorerPlugin.rbxm.stock').read_bytes(), b'STOCK PLUGIN')
        self.assertEqual(pluginpatch.check(str(self.version / 'RobloxStudioBeta.exe'))['plugin'], 'already')
        self.assertEqual(pluginpatch.install(str(self.version)), [])

    def test_an_unsupported_exe_restores_the_stock_plugin(self):
        pluginpatch.install(str(self.version))
        (self.version / 'RobloxStudioBeta.exe').write_bytes(image(literal=b'no message here'))
        lines = pluginpatch.install(str(self.version))
        self.assertTrue(any('left alone' in line for line in lines))
        self.assertTrue(any('stock Explorer plugin restored' in line for line in lines))
        self.assertEqual((self.slot / 'ExplorerPlugin.rbxm').read_bytes(), b'STOCK PLUGIN')
        self.assertEqual(pluginpatch.check(str(self.version / 'RobloxStudioBeta.exe'))['plugin'], 'unsupported')

    def test_no_modified_plugin_leaves_the_stock_one(self):
        self.modified.unlink()
        lines = pluginpatch.install(str(self.version))
        self.assertTrue(any('no modified Explorer plugin' in line for line in lines))
        self.assertEqual((self.slot / 'ExplorerPlugin.rbxm').read_bytes(), b'STOCK PLUGIN')
        self.assertFalse((self.slot / 'ExplorerPlugin.rbxm.stock').exists())
        self.assertEqual(pluginpatch.install(str(self.version)), [])   # the note is said once

    def test_a_changed_stock_plugin_keeps_the_stock_one(self):
        pluginpatch.install(str(self.version))                  # establishes Void/ExplorerPlugin.stock.rbxm
        self.assertEqual(self.baseline.read_bytes(), b'STOCK PLUGIN')
        # A newer Studio: same exe shape, but its Explorer plugin is not the one the mod was made from.
        (self.slot / 'ExplorerPlugin.rbxm.stock').unlink()
        (self.version / '.studio-droid-pluginpatch').unlink()
        (self.slot / 'ExplorerPlugin.rbxm').write_bytes(b'STOCK PLUGIN v2')
        lines = pluginpatch.install(str(self.version))
        self.assertTrue(any('changed in this Studio build' in line for line in lines))
        self.assertEqual((self.slot / 'ExplorerPlugin.rbxm').read_bytes(), b'STOCK PLUGIN v2')
        self.assertEqual(pluginpatch.install(str(self.version)), [])   # the warning is said once

    def test_explicit_plugin_path(self):
        other = self.roblox / 'elsewhere.rbxm'
        other.write_bytes(b'OTHER PLUGIN')
        pluginpatch.install(str(self.version), str(other))
        self.assertEqual((self.slot / 'ExplorerPlugin.rbxm').read_bytes(), b'OTHER PLUGIN')

    def test_a_replaced_exe_is_examined_again(self):
        pluginpatch.install(str(self.version))
        exe = self.version / 'RobloxStudioBeta.exe'
        exe.write_bytes(image())            # e.g. Studio reinstalled the pristine file
        lines = pluginpatch.install(str(self.version))
        self.assertTrue(any('rewritten' in line for line in lines))
        self.assertEqual(pluginpatch.check(str(exe))['plugin'], 'already')


if __name__ == '__main__':
    unittest.main()

"""The idle-wakeup and I/O fixes from the performance audit: the play layout probe keeps its own pace however often
the bridge's condition is notified, the native-touch manager doesn't rescan /proc for a Studio it already knows,
perealign streams its output (and cleans up after a failed write), the account switch is one regedit, the Roblox
API client keeps its connections, and the CPU probe's code is made coherent before it runs."""
import importlib.util
import io
import os
from pathlib import Path
import struct
import sys
import tempfile
import threading
import time
import types
import unittest
from unittest import mock

ROOT = Path(__file__).resolve().parents[1]
SCRIPTS = ROOT / 'studio/src/main/assets/scripts'


def load(name, file, modules=None):
    spec = importlib.util.spec_from_file_location(name, SCRIPTS / file)
    module = importlib.util.module_from_spec(spec)
    with mock.patch.dict(sys.modules, modules or {}), mock.patch.object(sys, 'path', [str(SCRIPTS)] + sys.path):
        spec.loader.exec_module(module)
    return module


class StudioError(Exception):
    pass


studiomcp = types.ModuleType('studiomcp')
studiomcp.StudioError = StudioError
studiomcp.StudioMCP = object
bridge = load('controlbridge_idle_test', 'controlbridge.py', {'studiomcp': studiomcp})
native = load('nativetouch_idle_test', 'nativetouch.py')
perealign = load('perealign_idle_test', 'perealign.py')
places = load('places_idle_test', 'places.py', {'xlib': types.ModuleType('xlib')})
cpufeatures = load('cpufeatures_idle_test', 'cpufeatures.py')


class LayoutProbePaceTests(unittest.TestCase):
    def test_loading_and_fresh_pushes_suppress_mcp_but_missing_layout_wakes_it(self):
        called = threading.Event()

        class Studio:
            timeout = 20

            def luau(self, code):
                called.set()
                raise StudioError('test')

        with tempfile.TemporaryDirectory() as directory:
            controls = bridge.Controls(Path(directory) / 'input', factory=Studio, threads=False)
            controls.mode_changed(True, client_ready=False)
            threading.Thread(target=controls._probe, daemon=True).start()
            self.assertFalse(called.wait(0.1))
            controls.publish(dict(mode='play', screen=[486, 762], camera=True, tool='move'))
            controls.mode_changed(True)
            self.assertFalse(called.wait(0.1))
            controls.publish(dict(mode='play', session=controls.session, screen=[100, 100]),
                             probe_started=controls.client_layout_at - 1)
            self.assertEqual(controls.layout['tool'], 'move')
            controls.mode_changed(False)
            controls.mode_changed(True)
            self.assertTrue(called.wait(1))
            controls.mode_changed(False)

    def test_notifications_do_not_make_the_probe_run_again_early(self):
        calls = []

        class Studio:
            timeout = 20

            def luau(self, code, datamodel='Client'):
                calls.append(time.monotonic())
                raise StudioError('no layout yet')

        with tempfile.TemporaryDirectory() as directory:
            controls = bridge.Controls(Path(directory) / 'input', factory=Studio, threads=False)
            controls.mode_changed(True)
            threading.Thread(target=controls._probe, daemon=True).start()
            # Every submit/panel/publish notifies the same condition; the probe used to take each wake as its turn.
            end = time.monotonic() + 1.2
            while time.monotonic() < end:
                controls.panel('tab:explorer')
                time.sleep(0.01)
            self.assertEqual(len(calls), 1)   # the next one is due ~1.5 s after the first (0.5 s back-off + 1 s)
            controls.mode_changed(False)

    def test_idle_threads_sleep_long_between_checks(self):
        self.assertGreaterEqual(bridge.IDLE_WAIT, 1.0)


class NativeTouchProcessIdentityTests(unittest.TestCase):
    def test_start_time_is_read_past_a_command_name_with_spaces_and_parentheses(self):
        with tempfile.TemporaryDirectory() as directory:
            proc = Path(directory)
            (proc / '42').mkdir()
            fields = ['S'] + [str(n) for n in range(4, 22)] + ['123456', '0']
            (proc / '42' / 'stat').write_bytes(('42 (Roblox (Studio) x) ' + ' '.join(fields)).encode())
            original = native.Path
            with mock.patch.object(native, 'Path', side_effect=lambda v: proc if v == '/proc' else original(v)):
                self.assertEqual(native.process_start(42), b'123456')
                self.assertIsNone(native.process_start(43))

    def test_a_live_loaded_studio_is_not_searched_for_again(self):
        bridge_ = native.NativeTouchBridge(state_dir=tempfile.mkdtemp())
        bridge_.loaded_pid, bridge_.loaded_start = 42, b'99'
        bridge_.enabled, bridge_.ready = True, True
        bridge_.status.write_text('{"state":"listening","protocol":1}')
        rounds = []

        def wait(timeout=None):
            rounds.append(timeout)
            if len(rounds) >= 2:
                raise SystemExit   # out of the loop after two rounds

        with mock.patch.object(native, 'process_start', return_value=b'99'), \
                mock.patch.object(native, 'find_target', side_effect=AssertionError('scanned /proc')), \
                mock.patch.object(bridge_.cv, 'wait', side_effect=wait):
            with self.assertRaises(SystemExit):
                bridge_._run()
        self.assertTrue(bridge_.ready)


def make_pe_with_debug():
    """A PE32+ (FileAlignment 0x200) whose .rdata holds a debug directory entry pointing into .text."""
    pe, opt_size = 0x80, 240
    sec0 = pe + 24 + opt_size
    raw = 0x400
    text = bytes(range(256)) * 4                                   # 1024 bytes at file 0x400, RVA 0x1000
    rdata = bytearray(0x200)                                       # at file 0x800, RVA 0x2000
    struct.pack_into('<I', rdata, 24, 0x400 + 0x10)                # PointerToRawData: 0x10 into .text
    headers = bytearray(raw)
    headers[0:2] = b'MZ'
    struct.pack_into('<I', headers, 0x3c, pe)
    headers[pe:pe + 4] = b'PE\0\0'
    struct.pack_into('<HH', headers, pe + 4, 0x8664, 2)
    struct.pack_into('<H', headers, pe + 20, opt_size)
    opt = pe + 24
    struct.pack_into('<H', headers, opt, 0x20b)
    struct.pack_into('<II', headers, opt + 32, 0x1000, 0x200)
    struct.pack_into('<I', headers, opt + 108, 16)
    struct.pack_into('<II', headers, opt + 112 + 8 * 6, 0x2000, 28)   # debug directory at RVA 0x2000
    for i, (name, rva, data, at) in enumerate(((b'.text', 0x1000, text, 0x400), (b'.rdata', 0x2000, rdata, 0x800))):
        o = sec0 + 40 * i
        headers[o:o + 8] = name.ljust(8, b'\0')
        struct.pack_into('<IIII', headers, o + 8, len(data), rva, len(data), at)
    return bytes(headers) + text + bytes(rdata)


class PeRealignStreamingTests(unittest.TestCase):
    def test_debug_pointer_follows_its_section_and_the_file_is_streamed(self):
        image = make_pe_with_debug()
        out = bytes(perealign.realign(image))
        self.assertEqual(struct.unpack_from('<I', out, 0x2000 + 24)[0], 0x1000 + 0x10)
        self.assertEqual(out[0x1000:0x1400], image[0x400:0x800])
        with tempfile.TemporaryDirectory() as directory:
            src, dst = os.path.join(directory, 'a.exe'), os.path.join(directory, 'b.exe')
            Path(src).write_bytes(image)
            self.assertEqual(perealign.rewrite(src, dst), 1)
            self.assertEqual(Path(dst).read_bytes(), out)

    def test_a_failed_write_leaves_no_part_file(self):
        with tempfile.TemporaryDirectory() as directory:
            src = os.path.join(directory, 'a.exe')
            Path(src).write_bytes(make_pe_with_debug())
            with mock.patch.object(perealign, 'write', side_effect=OSError(28, 'No space left on device')):
                with self.assertRaises(OSError):
                    perealign.rewrite(src, src)
            self.assertEqual(sorted(os.listdir(directory)), ['a.exe'])
            self.assertEqual(Path(src).read_bytes(), make_pe_with_debug())


class AccountSwitchTests(unittest.TestCase):
    def test_the_credential_goes_in_with_one_regedit(self):
        runs = []

        def run(args, **kw):
            runs.append(args)
            if 'regedit' in args:
                path = '/' + args[-1][3:].replace('\\', '/')
                runs.append(Path(path).read_text())
            return types.SimpleNamespace(returncode=0, stderr=b'')

        with mock.patch.object(places, 'registry', return_value=''), \
                mock.patch.object(places, 'hexvalue', return_value=b'k' * 16), \
                mock.patch('subprocess.run', run):
            self.assertEqual(places.set_active(123), {'ok': True})
        self.assertEqual(sum(isinstance(r, list) for r in runs), 1)
        self.assertIn('regedit', runs[0])
        reg = runs[1]
        self.assertTrue(reg.startswith('REGEDIT4'))
        self.assertIn('"Password"=hex:', reg)
        self.assertIn('"Persist"=dword:00000002', reg)
        self.assertIn('@="%s"' % places.ACTIVE, reg)

    def test_regedit_failing_falls_back_to_reg_add(self):
        runs = []

        def run(args, **kw):
            runs.append(args)
            return types.SimpleNamespace(returncode=1 if 'regedit' in args else 0, stderr=b'')

        with mock.patch.object(places, 'registry', return_value=''), \
                mock.patch.object(places, 'hexvalue', return_value=b'k' * 16), \
                mock.patch('subprocess.run', run):
            self.assertEqual(places.set_active(123), {'ok': True})
        self.assertEqual(len([r for r in runs if 'add' in r]), 6)


class KeptAliveApiTests(unittest.TestCase):
    def test_requests_share_one_connection_and_429_is_retried(self):
        made = []

        class Response:
            def __init__(self, status, body):
                self.status, self.reason, self.headers, self.body = status, 'x', {}, body

            def read(self):
                return self.body

            def getheader(self, name, default=None):
                return default

        replies = [Response(429, b''), Response(200, b'{"a": 1}'), Response(200, b'{"b": 2}')]

        class Connection:
            def __init__(self, host, timeout, context):
                made.append(host)

            def request(self, method, target, headers):
                self.target = target

            def getresponse(self):
                return replies.pop(0)

            def close(self):
                pass

        with mock.patch.object(places.http.client, 'HTTPSConnection', Connection), \
                mock.patch.object(places.time, 'sleep'):
            places._CONNECTIONS.pool = {}
            self.assertEqual(places.get('https://games.roblox.com/v1/games?universeIds=1'), {'a': 1})
            self.assertEqual(places.get('https://games.roblox.com/v1/games?universeIds=2'), {'b': 2})
            places._CONNECTIONS.pool = {}
        self.assertEqual(made, ['games.roblox.com'])

    def test_a_dropped_kept_connection_is_replaced_once(self):
        made = []

        class Connection:
            def __init__(self, host, timeout, context):
                made.append(self)

            def request(self, method, target, headers):
                if len(made) == 1:
                    raise ConnectionResetError('closed by the server')

            def getresponse(self):
                return types.SimpleNamespace(status=200, reason='OK', headers={}, read=lambda: b'{}',
                                             getheader=lambda name, default=None: default)

            def close(self):
                pass

        with mock.patch.object(places.http.client, 'HTTPSConnection', Connection):
            places._CONNECTIONS.pool = {'games.roblox.com': Connection('games.roblox.com', 12, None)}
            self.assertEqual(places.get('https://games.roblox.com/v1/x'), {})
            places._CONNECTIONS.pool = {}
        self.assertEqual(len(made), 2)


class ProbeCodeCoherenceTests(unittest.TestCase):
    def test_written_code_is_flushed_before_it_runs(self):
        flushed = []
        with mock.patch.object(cpufeatures, 'clear_cache_fn', return_value=lambda a, b: flushed.append(b - a)):
            buf, addr = cpufeatures.executable(b'\xc3' * 8)
        self.assertEqual(flushed, [8])
        self.assertEqual(buf[:8], b'\xc3' * 8)

    def test_without_clear_cache_the_code_comes_from_a_file_mapping(self):
        with mock.patch.object(cpufeatures, 'clear_cache_fn', return_value=None):
            buf, addr = cpufeatures.executable(b'\xc3')
        self.assertEqual(buf[:1], b'\xc3')
        self.assertTrue(addr)


if __name__ == '__main__':
    unittest.main()

import os
from pathlib import Path
import subprocess
import tempfile
import unittest


ROOT = Path(__file__).resolve().parents[1]
SCRIPT = ROOT / 'debug-void-studio.sh'


class DebugReportTests(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.base = Path(temp.name)
        self.out = self.base / 'report.txt'
        self.env = dict(os.environ, PATH=f'{self.base}:{os.environ["PATH"]}', SD_ARCH='test')
        self.mock('adb', '''echo "authCode=ABC123"
echo "gameinfo=mockvalue"
echo "https://example.invalid/login?code=private"
echo "Bearer synthetic"
echo 'AccountID: 987654'
echo '{"placeId":123456}'
echo "access_token=abcdef"
echo "safe diagnostic"''')

    def mock(self, name, command):
        path = self.base / name
        path.write_text('#!/bin/sh\n' + command + '\n')
        path.chmod(0o755)

    def report(self, rootfs=False):
        source = SCRIPT.read_text()
        if rootfs:
            source = source.replace('/tmp/', str(self.base) + '/').replace('/root/', str(self.base) + '/')
            source = source.replace('/opt/studio-droid/scripts', str(self.base))
        return subprocess.run(['bash', '-c', source, 'report', '--print', self.out],
                              env=self.env, capture_output=True, text=True, timeout=10)

    def test_renderer_windows_keep_only_timing_and_frame_counts(self):
        self.mock('adb', """case "$*" in
  *"epoch"*) echo '  1797372775.803 18190 18272 I LorieNative: 31 frames in 5.0 seconds = 6.2 FPS, private'
              echo '  1797372776.125 18190 18272 I Other: 42 frames in 5.0 seconds = 8.4 FPS';;
esac""")
        result = self.report()
        self.assertEqual(result.returncode, 0, result.stderr)
        text = self.out.read_text()
        self.assertIn('1797372775803 renderer frames=31 fps=6.2 window=5s', text)
        self.assertNotIn('renderer frames=42', text)
        self.assertNotIn('private', text)

    def test_adb_all_sections_and_print_are_redacted(self):
        self.assertEqual(SCRIPT.read_bytes(), (ROOT / 'studio/src/main/assets/scripts' / SCRIPT.name).read_bytes())
        result = self.report()
        self.assertEqual(result.returncode, 0, result.stderr)
        for text in (result.stdout, self.out.read_text()):
            self.assertIn('safe diagnostic', text)
            for secret in ('ABC123', 'mockvalue', 'example.invalid', 'synthetic', '987654', '123456', 'abcdef'):
                self.assertNotIn(secret, text)

    def test_rootfs_exports_only_redacted_report(self):
        (self.base / '.studio-droid-recent.987654').write_text('private')
        (self.base / '.studio-droid-fflags.json').write_text('private')
        (self.base / 'studio-droid-fill.log').write_text('gameinfo=private')
        self.env['SD_ARCH'] = 'authCode=private'
        result = self.report(True)
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertNotIn('private', result.stdout)
        self.assertNotIn('987654', result.stdout)
        exported, = (self.base / 'void-studio-export').glob('void-studio-debug-*.txt')
        self.assertIn('[void-studio] export: ' + str(exported), result.stdout)
        self.assertEqual(exported.read_bytes(), self.out.read_bytes())
        self.assertNotIn('private', exported.read_text())

    def test_play_stop_timeline_orders_sources_and_excludes_private_fields(self):
        (self.base / 'void-play.log').write_text(
            '1800000000001 android stop-sent toolbarTest=true\n'
            '1800000000005 android stop+5000ms cover=true\n')
        (self.base / 'void-play-bridge.log').write_text(
            '1800000000002 bridge stop-action ok\n1800000000003 bridge plugin-playend\n'
            '1800000000004 bridge token=private\n')
        (self.base / 'studio-droid-crop').write_text(
            'screen 1000 700\ncrop 10 20 400 350\ncaption private\ntabs private\ntesting 0\n')
        logs = self.base / 'prefix/drive_c/users/user/AppData/Local/Roblox/logs'
        logs.mkdir(parents=True)
        (logs / 'x_Studio_1_last.log').write_text(
            'RightHand is not a valid member\nStack Begin\n' + 'other line\n' * 50)
        result = self.report(True)
        self.assertEqual(result.returncode, 0, result.stderr)
        text = self.out.read_text()
        events = ['stop-sent', 'stop-action ok', 'plugin-playend', 'stop+5000ms']
        self.assertEqual(sorted(events, key=text.index), events)
        self.assertIn('crop 10 20 400 350', text)
        self.assertIn('testing 0', text)
        self.assertIn('RightHand is not a valid member', text)
        self.assertNotIn('private', text)

    def test_redaction_and_write_failures_are_closed(self):
        for command in ('python3', 'mv'):
            self.mock(command, 'exit 1')
            result = self.report()
            self.assertNotEqual(result.returncode, 0)
            self.assertFalse(self.out.exists())
            self.assertEqual(result.stdout, '')
            (self.base / command).unlink()

    def test_copy_failure_emits_no_marker(self):
        self.mock('cp', 'exit 1')
        result = self.report(True)
        self.assertNotEqual(result.returncode, 0)
        self.assertNotIn('[void-studio] export:', result.stdout)

    def test_performance_flag_measures_live_fps_and_memory(self):
        import json
        import socket
        import threading

        srv = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
        srv.bind(('127.0.0.1', 0))
        port = srv.getsockname()[1]
        srv.listen(4)
        calls = [0]

        def serve():
            for _ in range(2):
                conn, _ = srv.accept()
                with conn:
                    req = conn.recv(128)
                    calls[0] += 1
                    presents = 0 if calls[0] == 1 else 24
                    payload = json.dumps({'ok': True, 'hooked': 3, 'cap': 0, 'presents': presents}) + '\n'
                    conn.sendall(payload.encode('utf-8'))

        t = threading.Thread(target=serve, daemon=True)
        t.start()
        try:
            source = SCRIPT.read_text()
            source = source.replace('/tmp/', str(self.base) + '/').replace('/root/', str(self.base) + '/')
            source = source.replace('/opt/studio-droid/scripts', str(self.base))
            env = dict(self.env, SD_MENU_PORT=str(port), SD_PERF_SECONDS='0.2', SD_ENGINE='fex')
            res = subprocess.run(['bash', '-c', source, 'report', '--performance'],
                                 env=env, capture_output=True, text=True, timeout=10)
            self.assertEqual(res.returncode, 0, res.stderr)
            self.assertIn('Void Studio Performance Snapshot (rootfs)', res.stdout)
            self.assertIn('=== PERFORMANCE (FPS & MEMORY) ===', res.stdout)
            self.assertIn('24 frames in', res.stdout)
            self.assertIn('frame_cap=off, hooked=3', res.stdout)
            self.assertIn('ram: used=', res.stdout)
            self.assertIn('app_processes: count=', res.stdout)
            self.assertNotIn('[void-studio] export:', res.stdout)
        finally:
            srv.close()
            t.join(timeout=2)

    def test_adb_performance_flag_redacts_and_includes_section(self):
        result = subprocess.run(['bash', str(SCRIPT), '--performance'],
                                env=self.env, capture_output=True, text=True, timeout=10)
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertIn('Void Studio Performance Snapshot (adb)', result.stdout)
        self.assertIn('=== PERFORMANCE (FPS & MEMORY) ===', result.stdout)
        for secret in ('ABC123', 'mockvalue', 'example.invalid', 'synthetic', '987654', '123456', 'abcdef'):
            self.assertNotIn(secret, result.stdout)

    def test_non_adreno_platform_diagnostics_present(self):
        res_rootfs = self.report(True)
        self.assertEqual(res_rootfs.returncode, 0, res_rootfs.stderr)
        for field in (
            'page_size_bytes:',
            'lse_atomics:',
            'gpu_nodes:',
            'android_vendor_gpu_libs:',
            'expected_backend:',
            'lvpsync_spoof_gpu:',
            'wine_sync:',
            '=== X11 DISPLAY & RENDERING ===',
        ):
            self.assertIn(field, res_rootfs.stdout)

        res_adb = self.report(False)
        self.assertEqual(res_adb.returncode, 0, res_adb.stderr)
        for section in (
            '=== ANDROID GPU & VULKAN ===',
            '=== XLORIE / RENDERER PROBE ===',
            '=== PERFORMANCE (FPS & MEMORY) ===',
        ):
            self.assertIn(section, res_adb.stdout)

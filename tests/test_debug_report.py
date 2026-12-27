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

    def write_timed(self, path, content, seconds):
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_bytes(content)
        ns = int(seconds * 1_000_000_000)
        os.utime(path, ns=(ns, ns))
        return path

    def recovery_fixture(self, session=b'exit-5\n', session_t=1500, recovery_t=2000, start_t=1000):
        logs = self.base / 'prefix/drive_c/users/user/AppData/Local/Roblox/logs'
        self.write_timed(self.base / '.studio-droid-panvk-last', b'recovery\n', recovery_t)
        self.write_timed(self.base / '.studio-droid-panvk-session', session, session_t)
        if start_t is not None:
            self.write_timed(self.base / '.studio-droid-panvk-start', b'', start_t)
        return logs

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

    def test_software_render_target_survives_log_redaction(self):
        self.env['SD_RES_SCALE'] = '0'
        (self.base / 'studio-droid-mode').write_text('mobile 486 634 1080 1409 private\n')
        logs = self.base / 'prefix/drive_c/users/user/AppData/Local/Roblox/logs'
        logs.mkdir(parents=True)
        (logs / 'x_Studio_1_last.log').write_bytes(
            b'[FLog::CreateGraphicsEngine] Using graphics mode 6-Vulkan\r\n'
            b'[FLog::Graphics] SceneManager: resizing main targets to 1202x1171\r\n'
            b'[FLog::Graphics] SceneManager: resizing main targets to 877x1145\r\n'
            b'[FLog::Graphics] SceneManager: resizing main targets to 100x100 token=private\n'
            b'[FLog::StudioHangMonitor] Hang Detected private\r\n'
            b'[FLog::Graphics] private\n')
        result = self.report(True)
        self.assertEqual(result.returncode, 0, result.stderr)
        text = self.out.read_text()
        self.assertIn('SD_RES_SCALE=0', text)
        self.assertIn('mobile_target: 486x634', text)
        self.assertIn('studio_log_source: current', text)
        self.assertIn('studio_graphics: Vulkan', text)
        self.assertIn('studio_hangs: detected=1 in_progress=0', text)
        self.assertIn('studio_render_target: 877x1145', text)
        self.assertNotIn('1202x1171', text)
        self.assertNotIn('private', text)

    def test_recovery_selects_prior_hardware_log_within_launch_bounds(self):
        logs = self.recovery_fixture(session=b'exit-5\n', session_t=1500, recovery_t=2000, start_t=1000)
        self.write_timed(logs / 'old_Studio_old_last.log',
                         b'[FLog::CreateGraphicsEngine] Using graphics mode 6-OpenGL\r\n'
                         b'[FLog::Graphics] SceneManager: resizing main targets to 111x222\r\n'
                         b'token=OLDSECRET\r\n', 900)
        self.write_timed(logs / 'hw_Studio_hardware_last.log',
                         b'[FLog::CreateGraphicsEngine] Using graphics mode 6-Vulkan\r\n'
                         b'[FLog::Graphics] SceneManager: resizing main targets to 486x631\r\n'
                         b'[FLog::StudioHangMonitor] Hang Detected\r\n'
                         b'[FLog::StudioHangMonitor] Hang In Progress\r\n'
                         b'[FLog::StudioHangMonitor] Hang Ended\r\n'
                         b'Unhandled exception code=0xC0000005 token=HWSECRET\r\n'
                         b'[FLog::Graphics] Vulkan swapchain failed token=HWSECRET\r\n'
                         b'[FLog::Graphics] private placeId=123456\r\n', 1200)
        self.write_timed(logs / 'recovery_Studio_software_last.log',
                         b'[FLog::CreateGraphicsEngine] Using graphics mode 6-Direct3D11\r\n'
                         b'[FLog::Graphics] SceneManager: resizing main targets to 777x888\r\n'
                         b'About to normally exit the main event loop. token=RECOVERY_SECRET\r\n',
                         2100)
        result = self.report(True)
        self.assertEqual(result.returncode, 0, result.stderr)
        text = self.out.read_text()
        self.assertIn('studio_log_source: previous-hardware', text)
        self.assertIn('studio_log_reason: selected', text)
        self.assertIn('studio_hangs: detected=1 in_progress=1', text)
        self.assertIn('studio_hang_cleared: 1', text)
        self.assertIn('studio_normal_exit: no', text)
        self.assertIn('studio_graphics: Vulkan', text)
        self.assertIn('studio_render_target: 486x631', text)
        self.assertIn('studio_graphics_errors: 1', text)
        self.assertIn('studio_vulkan_errors: 1', text)
        self.assertIn('studio_swapchain_errors: 1', text)
        self.assertIn('studio_crash_markers: 1', text)
        for unwanted in ('OpenGL', '111x222', 'Direct3D11', '777x888',
                         'OLDSECRET', 'HWSECRET', 'RECOVERY_SECRET', '123456', 'private',
                         'Unhandled exception', 'Vulkan swapchain failed'):
            self.assertNotIn(unwanted, text)
        exported, = (self.base / 'void-studio-export').glob('void-studio-debug-*.txt')
        self.assertEqual(exported.read_bytes(), self.out.read_bytes())
        self.assertNotIn('HWSECRET', exported.read_text())

    def test_lost_session_survives_a_hardware_relaunch(self):
        (self.base / '.studio-droid-panvk-last').write_text('selected\n')
        (self.base / '.studio-droid-panvk-lost').write_text(
            'schema=1\njm_submits=9001\njm_completes=9000\nlast_present_ms=1797862802000\nprivate=1\n')
        self.assertEqual(self.report(True).returncode, 0)
        text = self.out.read_text()
        self.assertIn('panvk_lost_session: jm_submits=9001\npanvk_lost_session: jm_completes=9000\n'
                      'panvk_lost_session: last_present_ms=1797862802000\n', text)
        self.assertNotIn('private', text)

    def test_app_exits_and_swapchain_codes_are_allowlisted(self):
        (self.base / 'studio-droid-app-exits').write_text(
            'app_started 1797862851000\n'
            'exit 1797862850000 reason=LOW_MEMORY status=0 importance=125 pss_mb=900 rss_mb=1200\n'
            'exit 1797862850000 reason=SIGNALED status=9 importance=400 pss_mb=0 rss_mb=0 private\n'
            'private 1797862850000\n')
        problems = self.base / '.cache/void-studio/assistants.log'
        problems.parent.mkdir(parents=True)
        problems.write_text('1797862850000 codex install\n  Error: spawn ENOMEM\n  api_key=hidden\n')
        logs = self.base / 'prefix/drive_c/users/user/AppData/Local/Roblox/logs'
        self.write_timed(logs / 'x_Studio_1_last.log',
                         b'2026-12-21T14:20:02.123Z,1318.5,08e4,6 [FLog::Graphics] Vulkan swapchain error VK_ERROR_OUT_OF_DATE_KHR private\r\n'
                         b'[FLog::Graphics] Vulkan swapchain failed: -4 private\r\n'
                         b'[FLog::Graphics] Vulkan swapchain failed private VK_PRIVATE_NAME 1\r\n', 1200)
        result = self.report(True)
        self.assertEqual(result.returncode, 0, result.stderr)
        text = self.out.read_text()
        self.assertIn('app_started 1797862851000', text)
        self.assertIn('exit 1797862850000 reason=LOW_MEMORY status=0 importance=125 pss_mb=900 rss_mb=1200', text)
        self.assertNotIn('SIGNALED', text)
        self.assertIn('1797862850000 codex install\n  Error: spawn ENOMEM\n', text)
        self.assertNotIn('hidden', text)
        self.assertIn('studio_swapchain_error: DEVICE_LOST=1\nstudio_swapchain_error: OUT_OF_DATE_KHR=1\n'
                      'studio_swapchain_error: unrecognized=1\n', text)
        self.assertNotIn('private', text)
        self.assertNotIn('PRIVATE', text)

    def test_recovery_no_exit_record_uses_session_mtime_as_launch_floor(self):
        logs = self.recovery_fixture(session=b'running\n', session_t=1200,
                                     recovery_t=2000, start_t=None)
        self.write_timed(logs / 'old_Studio_old_last.log',
                         b'[FLog::CreateGraphicsEngine] Using graphics mode 6-OpenGL\r\n', 1100)
        self.write_timed(logs / 'hw_Studio_hardware_last.log',
                         b'[FLog::CreateGraphicsEngine] Using graphics mode 6-Vulkan\r\n'
                         b'[FLog::Graphics] SceneManager: resizing main targets to 640x480\r\n', 1300)
        self.write_timed(logs / 'recovery_Studio_software_last.log',
                         b'[FLog::CreateGraphicsEngine] Using graphics mode 6-Direct3D11\r\n', 2100)
        result = self.report(True)
        self.assertEqual(result.returncode, 0, result.stderr)
        text = self.out.read_text()
        self.assertIn('studio_log_source: previous-hardware', text)
        self.assertIn('studio_graphics: Vulkan', text)
        self.assertIn('studio_render_target: 640x480', text)
        self.assertNotIn('OpenGL', text)
        self.assertNotIn('Direct3D11', text)

    def test_recovery_log_selection_fails_closed_when_ambiguous_or_stale(self):
        logs = self.recovery_fixture()
        self.write_timed(logs / 'a_Studio_one_last.log',
                         b'[FLog::CreateGraphicsEngine] Using graphics mode 6-Vulkan\r\n'
                         b'token=SECRETONE\r\n', 1100)
        self.write_timed(logs / 'b_Studio_two_last.log',
                         b'[FLog::CreateGraphicsEngine] Using graphics mode 6-Direct3D11\r\n'
                         b'token=SECRETTWO\r\n', 1200)
        text = self.report(True).stdout
        self.assertIn('studio_log_source: unavailable', text)
        self.assertIn('studio_log_reason: ambiguous', text)
        for absent in ('studio_graphics:', 'studio_hangs:', 'Vulkan', 'Direct3D11',
                       'SECRETONE', 'SECRETTWO'):
            self.assertNotIn(absent, text)

        # Only a log older than the launch marker is stale and must be rejected.
        for p in logs.glob('*_Studio_*_last.log'):
            p.unlink()
        self.write_timed(logs / 'stale_Studio_old_last.log',
                         b'[FLog::CreateGraphicsEngine] Using graphics mode 6-OpenGL\r\n'
                         b'token=STALESECRET\r\n', 900)
        text = self.report(True).stdout
        self.assertIn('studio_log_source: unavailable', text)
        self.assertIn('studio_log_reason: stale', text)
        self.assertNotIn('studio_graphics:', text)
        self.assertNotIn('OpenGL', text)
        self.assertNotIn('STALESECRET', text)

        # Recovery's own newer log (mtime >= recovery start) is never selected.
        self.write_timed(self.base / '.studio-droid-panvk-start', b'', 1000)
        self.write_timed(logs / 'recovery_Studio_new_last.log',
                         b'[FLog::CreateGraphicsEngine] Using graphics mode 6-Vulkan\r\n', 2000)
        text = self.report(True).stdout
        self.assertIn('studio_log_source: unavailable', text)
        self.assertIn('studio_log_reason: stale', text)
        self.assertNotIn('studio_graphics:', text)

        # An exit-record session has no launch floor without a durable marker.
        (self.base / '.studio-droid-panvk-start').unlink()
        self.write_timed(logs / 'hw_Studio_hardware_last.log',
                         b'[FLog::CreateGraphicsEngine] Using graphics mode 6-Vulkan\r\n', 1200)
        text = self.report(True).stdout
        self.assertIn('studio_log_source: unavailable', text)
        self.assertIn('studio_log_reason: missing-anchor', text)
        self.assertNotIn('studio_graphics:', text)
        self.assertNotIn('Vulkan', text)

    def test_recovery_rejects_stale_anchor_clock_order(self):
        logs = self.recovery_fixture(session=b'exit-5\n', session_t=2100,
                                     recovery_t=2000, start_t=1000)
        self.write_timed(logs / 'hw_Studio_hardware_last.log',
                         b'[FLog::CreateGraphicsEngine] Using graphics mode 6-Vulkan\r\n', 1200)
        text = self.report(True).stdout
        self.assertIn('studio_log_source: unavailable', text)
        self.assertIn('studio_log_reason: stale', text)
        self.assertNotIn('studio_graphics:', text)
        self.assertNotIn('Vulkan', text)

    def test_studio_log_known_values_are_bounded_and_no_raw_text_escapes(self):
        logs = self.base / 'prefix/drive_c/users/user/AppData/Local/Roblox/logs'
        self.write_timed(logs / 'cur_Studio_current_last.log',
                         b'RobloxCrashHandler started\nPlaySolo\nStudioTestService\n'
                         b'[FLog::CreateGraphicsEngine] Using graphics mode 6-Vulkan\r\n'
                         b'[FLog::Graphics] SceneManager: resizing main targets to 486x631\r\n'
                         b'[FLog::StudioHangMonitor] Hang Detected token=SECRET123\r\n'
                         b'[FLog::StudioHangMonitor] Hang Ended\r\n'
                         b'[FLog::Graphics] Warning token=SECRET456\r\n'
                         b'About to normally exit the main event loop. token=SECRET789\r\n'
                         b'raw error message https://example.invalid/private\r\n', 1000)
        result = self.report(True)
        self.assertEqual(result.returncode, 0, result.stderr)
        text = self.out.read_text()
        self.assertIn('studio_log_source: current', text)
        self.assertIn('studio_hangs: detected=1 in_progress=0', text)
        self.assertIn('studio_hang_cleared: 1', text)
        self.assertIn('studio_normal_exit: yes', text)
        self.assertIn('studio_graphics: Vulkan', text)
        self.assertIn('studio_render_target: 486x631', text)
        self.assertIn('studio_warning_lines: 1', text)
        self.assertIn('studio_script_errors: 0', text)
        self.assertIn('studio_crash_markers: 0', text)
        for secret in ('SECRET123', 'SECRET456', 'SECRET789', 'example.invalid',
                       'raw error message', 'token='):
            self.assertNotIn(secret, text)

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
        self.assertIn('studio_script_errors: 2', text)
        self.assertNotIn('RightHand is not a valid member', text)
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

    def test_signin_software_does_not_report_stale_editor_jobs(self):
        (self.base / '.studio-droid-panvk-last').write_text('signin-software')
        (self.base / '.studio-droid-panvk-runtime').write_text('schema=1\njm_submits=237\n')
        text = self.report(True).stdout
        self.assertIn('panvk_last_launch: signin-software', text)
        self.assertNotIn('panvk_runtime:', text)

    def test_failed_panvk_probe_exports_only_numeric_stages(self):
        (self.base / '.studio-droid-panvk-last').write_text('failed-11\n')
        (self.base / '.studio-droid-panvk-probe').write_bytes(
            b'open 0\nflags_errno 22\nenumerate -3\nproduct 9000 private\nother 99999\n\xff\n'
            b'exec_va_pages 1024\nexec_va_errno 1\njm_errno 12\nphysdev_stage 3\njm_errno 12 private\n')
        text = self.report(True).stdout
        self.assertIn('panvk_probe: flags_errno=22', text)
        self.assertIn('panvk_probe: enumerate=-3', text)
        for field in ('exec_va_pages=1024', 'exec_va_errno=1', 'jm_errno=12', 'physdev_stage=3'):
            self.assertEqual(text.count('panvk_probe: ' + field), 1)
        self.assertNotIn('panvk_probe: product', text)
        self.assertNotIn('panvk_probe: other', text)
        (self.base / '.studio-droid-panvk-last').write_text('disabled\n')
        self.assertNotIn('panvk_probe:', self.report(True).stdout)

    def test_recovery_distinguishes_previous_probe_from_current_renderer(self):
        (self.base / '.studio-droid-panvk-last').write_text('recovery\n')
        (self.base / '.studio-droid-panvk-mode').write_text('serial\n')
        (self.base / '.studio-droid-panvk-session').write_text('running\n')
        (self.base / '.studio-droid-panvk-probe').write_bytes(
            b'initialized 1\nenumerate 0\ncount 1\nproduct 37011 private\n')
        text = self.report(True).stdout
        self.assertIn('panvk_last_launch: recovery', text)
        self.assertIn('panvk_previous_session: no-exit-record', text)
        self.assertIn('panvk_previous_mode: serial', text)
        self.assertIn('panvk_previous_probe: enumerate=0', text)
        self.assertIn('panvk_previous_probe: count=1', text)
        self.assertNotIn('panvk_previous_probe: product', text)
        self.assertNotIn('panvk_probe:', text)
        self.assertNotIn('expected_backend: panvk', text)
        (self.base / '.studio-droid-panvk-session').write_text('exit-139\n')
        self.assertIn('panvk_previous_session: exit-139', self.report(True).stdout)
        (self.base / '.studio-droid-panvk-session').write_text('exit-139 private\n')
        self.assertNotIn('panvk_previous_session:', self.report(True).stdout)

    def test_panvk_wine_exception_export_and_launcher(self):
        scripts = ROOT / 'studio/src/main/assets/scripts'
        source = (scripts / 'studio.sh').read_text()
        begin = source.index('    if [ "$' + '{SD_PANVK_ACTIVE:-0}" = 1 ]; then',
                             source.index('touch /tmp/studio-droid-studio-start'))
        end = source.index('\n    if [ -f /tmp/studio-droid-exiting ]; then', begin)
        script = source[begin:end].replace('/root/', str(self.base) + '/').replace(
            '/tmp/studio-droid-exiting', str(self.base / 'exiting')).replace(
            '/opt/studio-droid/scripts', str(scripts))
        self.mock('fakewine', '''test "$WINEDEBUG" = "-all,err+seh" || exit 42
test "$2" = "Place with spaces.rbxl" || exit 43
echo "err:seh:NtRaiseException Unhandled exception code c0000005 flags 0 addr 0xfeedface" >&2
exit 5''')
        env = dict(self.env, dir=str(self.base), WINE='fakewine', SD_PANVK_ACTIVE='1',
                   arg='Place with spaces.rbxl', VOID_PANVK_SEH_PATH=str(self.base / '.studio-droid-panvk-seh'))
        subprocess.run(['bash', '-c', 'panvk_history_end() { :; }\n' + script], cwd=self.base, env=env, check=True, capture_output=True)
        self.assertEqual((self.base / '.studio-droid-panvk-session').read_text().strip(), 'exit-5')
        seh = self.base / '.studio-droid-panvk-seh'
        self.assertNotIn('feedface', seh.read_text())
        with seh.open('a') as out:
            out.write('module_id_1=winevulkan\nmodule_id_2=secret.dll\nexception_code_2=secret123\n')
        for mode, label in [('selected', 'panvk_seh'), ('recovery', 'panvk_previous_seh')]:
            (self.base / '.studio-droid-panvk-last').write_text(mode)
            text = self.report(True).stdout
            self.assertIn(label + ': exception_code_1=c0000005', text)
            self.assertIn(label + ': module_id_1=winevulkan', text)
            self.assertNotIn('secret.dll', text)
            self.assertNotIn('secret123', text)

    def test_initialization_trace_survives_missing_runtime_and_recovery(self):
        status = self.base / '.studio-droid-panvk-last'
        trace = self.base / '.studio-droid-panvk-init'
        trace.write_bytes(b'selected=1\nwine_launch=1\nearly_bind=1\nwine_native=1\nicd_loaded=1\nicd_bound=1\nopen_begin=1\nopen=13\n'
                          b'snapshot_errno=28\nx11_present_ok=16\nx11_present_fail=1\n'
                          b'x11_present_fail_result=4294967295\nx11_present_fail_stage=1\n'
                          b'private=44\nopen=88 private\ninitialized=1')
        for result, label in [('selected', 'panvk_init'), ('recovery', 'panvk_previous_init')]:
            status.write_text(result)
            text = self.report(True).stdout
            self.assertEqual([line for line in text.splitlines() if line.startswith(label + ':')],
                             [label + ': ' + event for event in ('selected=1', 'wine_launch=1',
                              'early_bind=1', 'wine_native=1', 'icd_loaded=1', 'icd_bound=1',
                              'open_begin=1', 'open=13', 'snapshot_errno=28', 'x11_present_ok=16',
                              'x11_present_fail=1', 'x11_present_fail_result=4294967295',
                              'x11_present_fail_stage=1')])
        status.write_text('disabled')
        self.assertNotIn('icd_loaded=', self.report(True).stdout)

    def test_gpu_runtime_counts_are_numeric_and_scoped_to_the_right_launch(self):
        status = self.base / '.studio-droid-panvk-last'
        allocations = ('jm_first_hw_fault=66', 'jm_first_hw_fragment=1', 'jm_first_hw_seqno=291',
                       'jm_frag_ok=32', 'jm_layout=1', 'same_va_mmaps=70', 'bo_frees=13', 'bo_alloc_live_pages=12',
                       'bo_alloc_peak_pages=48', 'bo_alloc_exec_ok=1', 'bo_alloc_fail_va_pages=16',
                       'bo_alloc_fail_commit_pages=4', 'bo_alloc_fail_pan_flags=2',
                       'bo_alloc_fail_kbase_flags=31', 'bo_alloc_fail_retry=0')
        (self.base / '.studio-droid-panvk-runtime').write_bytes(
            b'schema=1\nstage=6\njm_submits=8\njm_completes=5\njm_faults=0\n'
            b'unknown=42\nlast_err_code=12 private\nbo_allocs=-9\n'
            + '\n'.join(allocations).encode('ascii'))
        for result, label in [('selected', 'panvk_runtime'), ('recovery', 'panvk_previous_runtime')]:
            status.write_text(result)
            text = self.report(True).stdout
            self.assertIn(label + ': jm_completes=5', text)
            self.assertIn(label + ': jm_faults=0', text)
            for field in allocations:
                self.assertIn(label + ': ' + field, text)
            for key in ('unknown', 'last_err_code', 'bo_allocs'):
                self.assertNotIn(label + ': ' + key, text)
        status.write_text('failed-11')
        self.assertNotIn('jm_completes=', self.report(True).stdout)

    def test_gpu_fault_number_survives_the_export_filter(self):
        (self.base / '.studio-droid-panvk-last').write_text('selected')
        fault = 'jm_faults=1', 'jm_last_fault=66', 'jm_first_hw_fault=66', 'jm_first_hw_fragment=1', 'jm_first_hw_seqno=445'
        for name in ('runtime', 'lost'):
            (self.base / f'.studio-droid-panvk-{name}').write_text(
                'schema=1\n' + '\n'.join(fault) + '\nlast_err_op=14\nlast_err_code=66\n')
        for name in ('runtime', 'lost'):
            with (self.base / f'.studio-droid-panvk-{name}').open('a') as out:
                out.write('fault_num=66\nfault_job_type=11\nfault_addr_where=3\nfault_draw_height=833\nfault_address=123456\n')
        (self.base / '.studio-droid-panvk-history').write_text(
            '1798078060 selected serial requested-stop 0 445 1 66\n1798078100 private name x 0 0 0 0\n'
            '1798078555 recovery software clean 0 0 0 0\n')
        text = self.report(True).stdout
        self.assertEqual([line for line in text.splitlines() if line.startswith('launch_history')], [
            'launch_history: start=1798078060 gpu=selected mode=serial end=requested-stop frames=0 jobs=445 faults=1 fault_num=66',
            'launch_history: start=1798078555 gpu=recovery mode=software end=clean frames=0 jobs=0 faults=0 fault_num=0'])
        self.assertNotIn('fault_address', text)
        for label in ('panvk_runtime', 'panvk_lost_session'):
            for field in fault + ('last_err_op=14', 'last_err_num=66', 'fault_num=66', 'fault_job_type=11',
                                  'fault_addr_where=3', 'fault_draw_height=833'):
                self.assertIn(f'{label}: {field}\n', text)
        # Lost session fault details survive even if the user disables GPU or signs in before exporting.
        for status in ('disabled', 'signin-software'):
            (self.base / '.studio-droid-panvk-last').write_text(status)
            off = self.report(True).stdout
            self.assertIn('panvk_lost_session: fault_num=66\n', off)
            self.assertNotIn('panvk_runtime:', off)
        # panvk_history_end prefers jm_first_hw_fault over a later cancelled/terminated jm_last_fault.
        env_sh = (ROOT / 'studio/src/main/assets/scripts/env.sh').read_text()
        fn_start = env_sh.index('panvk_history_end() {')
        fn_end = env_sh.index('\n}\n', fn_start) + 3
        fn = env_sh[fn_start:fn_end].replace('/root/', str(self.base) + '/')
        (self.base / '.studio-droid-panvk-history').write_text('1798078060 selected serial running 0 0 0 0\n')
        (self.base / '.studio-droid-panvk-runtime').write_text(
            'schema=1\npresents=12\njm_completes=445\njm_faults=2\njm_first_hw_fault=66\njm_last_fault=2\n')
        subprocess.run(['bash', '-c', fn + 'panvk_history_end requested-stop'], check=True)
        self.assertEqual((self.base / '.studio-droid-panvk-history').read_text().strip(),
                         '1798078060 selected serial requested-stop 12 445 2 66')

    def test_isolated_gpu_export_scope_and_privacy(self):
        self.mock('panvk-probe-aarch64', '''echo "matching_pixels 64" >&3
echo "gfx_clear_ok 3072" >&3
echo "gfx_flat_ok 1024" >&3
echo "gfx_vb_ok 4096" >&3
echo "gfx_tex_lin_ok 4096" >&3
echo "gfx_tex_opt_ok 4096" >&3
echo "gfx_load_bg_ok 3072" >&3
echo "gfx_load_fg_ok 1024" >&3
echo "gfx_ubo_depth_ok 4096" >&3
echo "other 75" >&3
echo "product 1 private" >&3
echo "submitted 1"''')
        (self.base / 'libvulkan_panfrost.so').write_bytes(b'mock-icd-bytes')
        (self.base / 'env.sh').write_text('export PANVK_DEBUG=wsi_no_afbc,noafbc\n')
        source = SCRIPT.read_text().split('collect_gpu_and_platform_rootfs() {')[1].split('\nPY\n')[0]
        source = source.split("<<'PY'\n")[1].replace('/dev/mali0', str(self.base / 'node'))
        source = source.replace('/root/', str(self.base) + '/').replace('/opt/studio-droid/scripts', str(self.base))
        source = source.replace('/lib/ld-linux-aarch64.so.1', '/bin/sh')
        (self.base / 'node').touch()
        (self.base / '.studio-droid-panvk-last').write_text('recovery')
        def run(request, faults, extra='bo_alloc_fails=1\nmem_sync_clean_ok=9\ndraws_total=42\nrp_color_load=7'):
            (self.base / '.studio-droid-panvk-runtime').write_text(
                f'schema=1\n{extra}\njm_faults={faults}\n')
            return subprocess.check_output(['python3', '-I', '-c', source], text=True,
                env=dict(self.env, SD_SOC_MODEL='MT6789', SD_PANVK_REQUESTED=request))
        out = run('1', 0)
        self.assertIn('soc_model: MT6789', out)
        self.assertIn('panvk_driver_sha256: ', out)
        self.assertIn('panvk_probe_sha256: ', out)
        self.assertIn('panvk_debug_flags: wsi_no_afbc,noafbc', out)
        self.assertIn('panvk_previous_runtime: mem_sync_clean_ok=9', out)
        self.assertIn('panvk_previous_runtime: draws_total=42', out)
        self.assertIn('panvk_previous_runtime: rp_color_load=7', out)
        self.assertIn('panvk_check: selftest', out)
        self.assertIn('panvk_check: matching_pixels=64', out)
        self.assertIn('panvk_check: gfx_vb_ok=4096', out)
        self.assertIn('panvk_check: gfx_tex_opt_ok=4096', out)
        self.assertIn('panvk_check: gfx_load_bg_ok=3072', out)
        self.assertIn('panvk_check: gfx_ubo_depth_ok=4096', out)
        for rejected in ('other', 'product', 'submitted'):
            self.assertNotIn('panvk_check: ' + rejected, out)
        self.assertIn('panvk_check: identify', run('1', 1))
        rejected = 'jm_submit_fails=1\njm_submit_errno=22\njm_submits=0'
        self.assertIn('panvk_check: selftest', run('1', 0, rejected))
        self.assertIn('panvk_check: identify', run('1', 1, rejected))
        self.assertIn('panvk_check: identify', run('1', 0, rejected.replace('=22', '=5')))
        self.assertNotIn('panvk_check:', run('0', 0))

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

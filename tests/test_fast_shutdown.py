import importlib.util
import os
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

REPO = Path(__file__).resolve().parents[1]
SCRIPTS = REPO / 'studio/src/main/assets/scripts'
STUDIO_SH = SCRIPTS / 'studio.sh'
RUNTIME_SERVICE = REPO / 'studio/src/main/java/player/studiodroid/runtime/RuntimeService.java'


def _load(name):
    spec = importlib.util.spec_from_file_location(name, SCRIPTS / f'{name}.py')
    mod = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(mod)
    return mod


fill = _load('fill')
import studiolog  # noqa: E402


class FastShutdownTests(unittest.TestCase):
    def test_studiolog_detects_main_loop_exit_only_for_current_session(self):
        with tempfile.TemporaryDirectory() as d:
            start = Path(d) / 'start'
            start.write_text('')
            log_file = Path(d) / '0.748_Studio_abc_last.log'
            log_file.write_bytes(b'00:36:59 Info [FLog::StudioApplicationState] LastWindowClosed\n')
            with patch.object(studiolog, 'LOGS', d), patch.object(studiolog, 'STUDIO_START', str(start)):
                sl = studiolog.StudioLog()
                self.assertEqual(sl.poll(), [])
                self.assertFalse(sl.exiting())
                pos_before = sl.pos

                with open(log_file, 'ab') as f:
                    f.write(b'00:37:00 [FLog::Output] About to normally exit the main event loop.\n')
                # exiting() peeks without advancing self.pos
                self.assertTrue(sl.exiting())
                self.assertEqual(sl.pos, pos_before)
                # poll() also emits b'exiting'
                self.assertIn(b'exiting', sl.poll())

                # Stale log from a previous session (STUDIO_START far in the future) is ignored
                os.utime(start, (os.path.getmtime(log_file) + 100, os.path.getmtime(log_file) + 100))
                sl2 = studiolog.StudioLog()
                self.assertFalse(sl2.exiting())
                self.assertNotIn(b'exiting', sl2.poll())

    def test_studiolog_notes_the_sign_in_page_before_anyone_asks_to_sign_in(self):
        with tempfile.TemporaryDirectory() as d:
            start = Path(d) / 'start'
            start.write_text('')
            log_file = Path(d) / '0.750_Studio_abc_last.log'
            log_file.write_text('1,Info Running plugin sabuiltin_LoginPage.rbxm\n')
            with patch.object(studiolog, 'LOGS', d), patch.object(studiolog, 'STUDIO_START', str(start)), \
                 patch.object(studiolog, 'SIGNIN', str(Path(d) / 'no-sign-in-asked-for')):
                self.assertIn(b'signinpage', studiolog.StudioLog().poll())

    def test_studiolog_keeps_a_marker_the_read_cut_in_two(self):
        with tempfile.TemporaryDirectory() as d:
            start = Path(d) / 'start'
            start.write_text('')
            log_file = Path(d) / '0.750_Studio_abc_last.log'
            line = b'1,Info Running plugin sabuiltin_LoginPage.rbxm\n'
            filler = b'x' * 99 + b'\n'
            # The line starts 20 bytes before the end of the first 65536-byte read.
            head = filler * 655 + b'y' * 15 + b'\n'
            log_file.write_bytes(head + line)
            with patch.object(studiolog, 'LOGS', d), patch.object(studiolog, 'STUDIO_START', str(start)):
                sl = studiolog.StudioLog()
                self.assertEqual(sl.poll() + sl.poll(), [b'pluginload', b'signinpage'])
                # A line still being written waits for its end.
                with open(log_file, 'ab') as f:
                    f.write(b'2,Info login [end][suc')
                self.assertEqual(sl.poll(), [])
                with open(log_file, 'ab') as f:
                    f.write(b'cess]\n')
                self.assertEqual(sl.poll(), [b'signedin'])

    def test_maybe_end_hung_shutdown_waits_grace_then_kills_and_marks_exiting(self):
        with tempfile.TemporaryDirectory() as d:
            marker = Path(d) / 'exiting'
            killed = []
            state = {}
            with patch.object(fill, 'EXITING', str(marker)):
                # First seen at t=10.0: does not kill yet
                self.assertFalse(fill.maybe_end_hung_shutdown(
                    state, True, True, '/logs/a.log', ['/opt/soda/bin/wine'], now=10.0, run_kill=killed.append))
                self.assertEqual(killed, [])
                self.assertFalse(marker.exists())

                # Still inside grace period at t=12.5
                self.assertFalse(fill.maybe_end_hung_shutdown(
                    state, True, False, '/logs/a.log', ['/opt/soda/bin/wine'], now=12.5, run_kill=killed.append))
                self.assertEqual(killed, [])

                # Past SHUTDOWN_GRACE at t=13.1: writes marker and runs wineserver -k
                self.assertTrue(fill.maybe_end_hung_shutdown(
                    state, True, False, '/logs/a.log', ['/opt/soda/bin/wine'], now=13.1, run_kill=killed.append))
                self.assertEqual(killed, [['/opt/soda/bin/wineserver', '-k']])
                self.assertTrue(marker.exists())

                # Throttled for 5 s after killing
                self.assertFalse(fill.maybe_end_hung_shutdown(
                    state, True, False, '/logs/a.log', ['/opt/soda/bin/wine'], now=15.0, run_kill=killed.append))
                self.assertEqual(len(killed), 1)

                # Resets when Studio stops
                self.assertFalse(fill.maybe_end_hung_shutdown(
                    state, False, False, '/logs/a.log', ['/opt/soda/bin/wine'], now=16.0, run_kill=killed.append))
                self.assertEqual(state, {})

    def test_wineserver_cmd_preserves_box64_prefix(self):
        self.assertEqual(fill.wineserver_cmd(['box64', '/opt/soda/bin/wine']), ['box64', '/opt/soda/bin/wineserver'])
        self.assertEqual(fill.wineserver_cmd(['/opt/soda/bin/wine']), ['/opt/soda/bin/wineserver'])

    def test_studio_sh_close_propagates_exit_code_and_handles_exiting_marker(self):
        sh = STUDIO_SH.read_text()
        self.assertIn('/tmp/studio-droid-exiting', sh)
        self.assertIn('$WINE "$STUDIOWIN" close\n    exit $?', sh)

    def test_runtime_service_uses_short_wait_when_no_studio_window(self):
        src = RUNTIME_SERVICE.read_text()
        self.assertIn('closer.exitValue() != 1', src)
        self.assertEqual(src.count('askToClose() ? 35 : 3'), 2)


if __name__ == '__main__':
    unittest.main()

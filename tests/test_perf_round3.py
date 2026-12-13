"""Performance round 3 (round 2 benchmarked on the emulator): /dev/shm and the kernel release for Wine's fsync probe,
studiomenu.dll's off-UI-thread answer when only floated panels and their shadows are up, and fill.py's main loop
sleeping on MAIN_WAKE (and longer while the app is off the screen) instead of looking 20 times a second."""
import importlib.util
import os
from pathlib import Path
import re
import subprocess
import sys
import tempfile
import threading
import time
import types
import unittest
from unittest import mock

ROOT = Path(__file__).resolve().parents[1]
SCRIPTS = ROOT / 'studio/src/main/assets/scripts'
JAVA = ROOT / 'studio/src/main/java/player/studiodroid'


def load(name, file, modules=None):
    spec = importlib.util.spec_from_file_location(name, SCRIPTS / file)
    module = importlib.util.module_from_spec(spec)
    with mock.patch.dict(sys.modules, modules or {}), mock.patch.object(sys, 'path', [str(SCRIPTS)] + sys.path):
        spec.loader.exec_module(module)
    return module


fill = load('fill_round3', 'fill.py', {'xlib': types.ModuleType('xlib')})


def have_bash():
    import shutil
    return shutil.which('bash') is not None


class WineSyncKeyTests(unittest.TestCase):
    """env.sh's fast-sync cache, run in a copy that keeps its cache, knob and /dev/shm in a temporary folder."""

    def run_env(self, tmp, env, shm=True, probe='fsync'):
        probe_script = Path(tmp) / 'probe.py'
        probe_script.write_text('import sys\nopen(sys.argv[0] + ".ran", "a").write("1")\nprint(%r)\n' % probe)
        if shm:
            Path(tmp, 'shm').mkdir(exist_ok=True)
        text = (SCRIPTS / 'env.sh').read_text()
        text = text.replace('/root/.cache', tmp + '/cache').replace('/root/.studio-droid-winesync', tmp + '/knob')
        text = text.replace('/opt/studio-droid/scripts/winesync.py', str(probe_script))
        text = text.replace('/dev/shm', tmp + '/shm')
        Path(tmp, 'env.sh').write_text(text)
        full = dict(os.environ, **dict({'SD_ENGINE': 'native'}, **env))
        for name in ('SD_WINEFSYNC', 'SD_WINENTSYNC'):
            full.pop(name, None)
        out = subprocess.run(['bash', '-c', '. "$1" >/dev/null 2>&1; echo "$WINEFSYNC"', 'env',
                              str(Path(tmp, 'env.sh'))], capture_output=True, text=True, env=full, timeout=60)
        return out.stdout.strip()

    def cache(self, tmp):
        return Path(tmp, 'cache', 'studio-droid-winesync').read_text().splitlines()

    def test_the_apps_kernel_release_and_the_shm_mark_make_the_key(self):
        if not have_bash():
            self.skipTest('no bash')
        with tempfile.TemporaryDirectory() as tmp:
            self.assertEqual(self.run_env(tmp, {'SD_KERNEL': '6.12.81-android16-test'}), '1')
            self.assertEqual(self.cache(tmp), ['2 6.12.81-android16-test native shm', 'fsync'])

    def test_a_cached_answer_from_before_dev_shm_is_asked_again(self):
        if not have_bash():
            self.skipTest('no bash')
        with tempfile.TemporaryDirectory() as tmp:
            Path(tmp, 'cache').mkdir()
            # What the emulator had cached: version 1, no release (SELinux), "none" (no /dev/shm).
            Path(tmp, 'cache', 'studio-droid-winesync').write_text('1  native\nnone\n')
            self.assertEqual(self.run_env(tmp, {'SD_KERNEL': '6.12.81'}), '1')
            self.assertTrue(Path(tmp, 'probe.py.ran').exists())
            self.assertEqual(self.cache(tmp)[1], 'fsync')

    def test_the_same_key_is_not_probed_again_and_no_shm_changes_it(self):
        if not have_bash():
            self.skipTest('no bash')
        with tempfile.TemporaryDirectory() as tmp:
            self.run_env(tmp, {'SD_KERNEL': '6.12.81'})
            os.remove(Path(tmp, 'probe.py.ran'))
            self.assertEqual(self.run_env(tmp, {'SD_KERNEL': '6.12.81'}), '1')
            self.assertFalse(Path(tmp, 'probe.py.ran').exists())   # cached
        with tempfile.TemporaryDirectory() as tmp:
            self.assertEqual(self.run_env(tmp, {'SD_KERNEL': '6.12.81'}, shm=False, probe='none'), '0')
            self.assertEqual(self.cache(tmp)[0], '2 6.12.81 native ')

    def test_without_sd_kernel_the_proc_file_is_read(self):
        if not have_bash():
            self.skipTest('no bash')
        try:
            release = Path('/proc/sys/kernel/osrelease').read_text().strip()
        except OSError:
            self.skipTest('no osrelease here')
        with tempfile.TemporaryDirectory() as tmp:
            env = dict(os.environ)
            env.pop('SD_KERNEL', None)
            with mock.patch.dict(os.environ, env, clear=True):
                self.run_env(tmp, {})
            self.assertEqual(self.cache(tmp)[0], '2 %s native shm' % release)

    def test_runtime_binds_dev_shm_and_passes_the_release(self):
        source = (JAVA / 'runtime/Runtime.java').read_text()
        self.assertRegex(source, r'"-b", "/dev", "-b", shmDir\(ctx\)\.getAbsolutePath\(\) \+ ":/dev/shm"')
        self.assertIn('"SD_KERNEL=" + kernelRelease()', source)
        self.assertIn('android.system.Os.uname().release', source)
        self.assertIn('new File(ctx.getFilesDir(), "shm")', source)


class StudioMenuPopupTests(unittest.TestCase):
    """popup_up() decides whether "read" and "popups" need Studio's UI thread at all."""

    source = (ROOT / 'tools/studiowin/studiomenu.c').read_text()

    def body(self, name):
        match = re.search(r'\nstatic int %s\((?:HWND h|void)\)\n\{\n(.*?)\n\}\n' % name, self.source, re.S)
        self.assertIsNotNone(match, name)
        return match.group(1)

    def test_floated_panels_and_their_shadow_slivers_are_no_popup(self):
        candidate = self.body('popup_candidate')
        self.assertIn('(style & WS_CAPTION) != WS_CAPTION', candidate)
        self.assertIn('r.right - r.left > SLIVER && r.bottom - r.top > SLIVER', candidate)
        self.assertIn('h != main_window && (style & WS_POPUP)', candidate)
        self.assertRegex(self.source, r'#define SLIVER 8\b')

    def test_popup_up_read_and_is_popup_share_the_filter(self):
        self.assertIn('EnumWindows(check_popup,', self.body('popup_up'))
        self.assertIn('if (popup_candidate(hwnd))', self.source)
        self.assertIn('if (!popup_candidate(h)) return 0;', self.body('is_popup'))
        read = self.source[self.source.index('if (!strcmp(cmd, "read")) {'):]
        read = read[:read.index('} else if')]
        self.assertIn('if (!popup_candidate(windows[i])) continue;', read)
        req = self.source[self.source.index('static int request(const char *cmd)'):]
        req = req[:req.index('\nstatic int resolve')]
        self.assertIn('if (!main_window_kept()) find_windows();', req)
        self.assertNotIn('if (polled || !main_window_kept()) find_windows();', req)

    def test_styles_seen_on_the_emulator(self):
        # The C test in Python: the bits popup_candidate looks at, for the windows of the mobile layout.
        WS_POPUP, WS_CAPTION = 0x80000000, 0x00C00000

        def candidate(style, w, h):
            return bool(style & WS_POPUP) and (style & WS_CAPTION) != WS_CAPTION and w > 8 and h > 8
        self.assertFalse(candidate(0x86cd0000, 364, 587))   # a floated panel (Explorer)
        self.assertFalse(candidate(0x96000000, 4, 588))     # its shadow, left/right
        self.assertFalse(candidate(0x96000000, 371, 4))     # top/bottom
        self.assertTrue(candidate(0x96000000, 180, 400))    # a frameless popup of a usable size (a menu)

    def test_wins_lists_every_window_for_debugging(self):
        self.assertIn('!strcmp(cmd, "wins")', self.source)

    def test_imfocus_ignores_item_views_and_autocomplete_enter_is_script_only(self):
        im = self.source[self.source.index('!strcmp(cmd, "imfocus")'):]
        im = im[:im.index('!strcmp(cmd, "wins")')]
        self.assertIn('cast(obj, "QAbstractItemView")', im)
        self.assertIn('enabled = 0;', im)
        inp = (ROOT / 'studio/src/main/java/player/studiodroid/input/StudioInput.java').read_text()
        start = inp.index('if (keyboardOnTap) {')
        tap = inp[start:inp.index('TextFieldKeyboard.checkAfterTap(activity, 220);', start)]
        self.assertIn('popupat ', tap)
        self.assertIn('KEYCODE_ENTER', tap)


class FakeWatch:
    def __init__(self):
        self.active = True
        self.counts = {}

    def count(self, name):
        return self.counts.get(name, 0)


class MainWaitTests(unittest.TestCase):
    def setUp(self):
        self.watch = FakeWatch()
        patches = [mock.patch.object(fill, 'WATCH', self.watch),
                   mock.patch.object(fill, 'MAIN_WAKE', threading.Event()),
                   mock.patch.object(fill, 'COMMAND_SEEN', threading.Event()),
                   mock.patch.object(fill, 'STATE_EVENT', threading.Event()),
                   mock.patch.object(fill, 'MENU_WAIT', [0.0]),
                   mock.patch.object(fill, 'DIALOG_GONE', [0.0]),
                   mock.patch.object(fill, 'WINDOW_SHOWN', [0.0]),
                   mock.patch.dict(fill.SETTINGS, {'moved': 0.0})]
        for p in patches:
            p.start()
            self.addCleanup(p.stop)
        self.seen = {'mode': 0, 'away': 0}

    def wait(self, timeout, after=None, delay=0.1):
        if after:
            threading.Timer(delay, after).start()
        started = time.monotonic()
        fill.main_wait(timeout, time.monotonic(), self.seen)
        return time.monotonic() - started

    def test_sleeps_the_whole_timeout_without_a_single_poll(self):
        with mock.patch.object(fill.time, 'sleep', side_effect=AssertionError('polled')):
            self.assertGreaterEqual(self.wait(0.3), 0.29)

    def test_each_wake_source_ends_the_wait_at_once(self):
        def command():
            fill.COMMAND_SEEN.set()
            fill.MAIN_WAKE.set()

        def state():
            fill.STATE_EVENT.set()
            fill.MAIN_WAKE.set()

        def settings():
            fill.SETTINGS['moved'] = time.monotonic()
            fill.MAIN_WAKE.set()

        def dialog():
            fill.DIALOG_GONE[0] = time.monotonic()
            fill.MAIN_WAKE.set()

        def shown():
            fill.WINDOW_SHOWN[0] = time.monotonic()
            fill.MAIN_WAKE.set()

        def mode():
            self.watch.counts[os.path.basename(fill.MODE)] = 1
            fill.MAIN_WAKE.set()

        def back():
            self.watch.counts[os.path.basename(fill.AWAY)] = 1
            fill.MAIN_WAKE.set()
        for wake in (command, state, settings, dialog, shown, mode, back):
            self.seen = {'mode': 0, 'away': 0}
            self.assertLess(self.wait(5, wake), 1.0, wake.__name__)
        self.assertFalse(fill.COMMAND_SEEN.is_set())   # taken
        self.assertFalse(fill.STATE_EVENT.is_set())
        self.assertEqual(self.seen['mode'], 1)

    def test_a_wake_for_nothing_it_answers_keeps_waiting(self):
        # (The theme written: mode_changed sets MAIN_WAKE, but the main loop has nothing to do for it.)
        self.assertGreaterEqual(self.wait(0.4, fill.MAIN_WAKE.set), 0.39)

    def test_a_file_item_just_tapped_looks_every_50_ms(self):
        fill.MENU_WAIT[0] = time.monotonic() + 6
        took = self.wait(5)
        self.assertGreaterEqual(took, 0.04)
        self.assertLess(took, 0.5)

    def test_without_the_watch_it_polls_the_mode_file(self):
        self.watch.active = False
        with tempfile.TemporaryDirectory() as tmp:
            mode = os.path.join(tmp, 'mode')
            Path(mode).write_text('mobile 1 2')
            self.seen = {'mode': os.stat(mode).st_mtime_ns, 'away': None}

            def rewrite():
                os.utime(mode, ns=(1, 1))
            with mock.patch.object(fill, 'MODE', mode), mock.patch.object(fill, 'mode_changed') as changed:
                self.assertLess(self.wait(5, rewrite), 1.0)
            changed.assert_called_once()

    def test_main_backs_off_while_away_and_registers_the_wakes(self):
        source = (SCRIPTS / 'fill.py').read_text()
        main = source[source.index('\ndef main():'):]
        self.assertIn('main_wait(0.1 if quick else AWAY_WAIT if away else 1.0, waited, seen_files)', main)
        self.assertIn("WATCH.on_change((os.path.basename(AWAY),), MAIN_WAKE.set)", main)
        self.assertNotIn('for _ in range(2 if fit.busy()', main)
        self.assertGreaterEqual(fill.AWAY_WAIT, 5)
        for site in ("SETTINGS['moved'] = time.monotonic()\n    MAIN_WAKE.set()",
                     'STATE_EVENT.set()\n            MAIN_WAKE.set()',
                     'MENU_WAIT[0] = time.monotonic() + 6\n    MAIN_WAKE.set()',
                     'DIALOG_GONE[0] = time.monotonic()\n                    MAIN_WAKE.set()',
                     'COMMAND_SEEN.set()\n                MAIN_WAKE.set()',
                     'MODE_COND.notify_all()\n    MAIN_WAKE.set()'):
            self.assertIn(site, source)

    def test_the_app_writes_the_away_marker(self):
        source = (JAVA / 'overlay/StudioIdle.java').read_text()
        self.assertIn('"studio-droid-away"', source)
        self.assertIn('markAway(!shown);', source)
        self.assertEqual(os.path.basename(fill.AWAY), 'studio-droid-away')


if __name__ == '__main__':
    unittest.main()

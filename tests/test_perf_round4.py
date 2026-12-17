"""Performance round 4: hide-stray-windows.py X11 caching & conditional XSync/away backoff,
xlib.Display.tree() parent-offset coordinates & child WM_CLASS skip, and studio.sh startup
fast-paths (pluginpatch fast-stamp, offline cleanup guard, proxy/settings overlap).
"""
import importlib.util
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import time
import unittest
from unittest import mock

ROOT = Path(__file__).resolve().parent.parent
SCRIPTS = ROOT / 'studio/src/main/assets/scripts'
sys.path.insert(0, str(SCRIPTS))

import pluginpatch
import xlib


def _load_hsw():
    spec = importlib.util.spec_from_file_location('hide_stray_windows', SCRIPTS / 'hide-stray-windows.py')
    mod = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(mod)
    return mod


class HideStrayCacheTests(unittest.TestCase):
    def test_scan_caches_class_and_caption_and_prunes_dead_windows(self):
        hsw = _load_hsw()
        hsw._studio_cache.clear()
        hsw._caption_cache.clear()
        hsw.visibility_snapshot = (time.monotonic(), {10: True, 20: False})

        prop_calls = []
        class_calls = []

        def fake_prop(display, win, name):
            prop_calls.append((win, name))
            if win == 10:
                return [hsw.WS_CAPTION]
            if win == 20:
                return [0x10000000]
            if win == 30:
                return [0x10000000]
            return []

        def fake_text_prop(display, win, name):
            class_calls.append((win, name))
            if win in (10, 20):
                return 'steam_proton\0'
            if win == 30:
                return 'other_app\0'
            return ''

        def fake_get_attrs(display, win, attrs_ptr):
            attrs = attrs_ptr._obj
            attrs.map_state = 2
            attrs.width = 400 if win == 10 else 200
            attrs.height = 400 if win == 10 else 200
            return 1

        kids = [10, 20, 30]
        with mock.patch.object(hsw, 'root_children', side_effect=lambda d: list(kids)), \
             mock.patch.object(hsw, 'prop', side_effect=fake_prop), \
             mock.patch.object(hsw, 'text_prop', side_effect=fake_text_prop), \
             mock.patch.object(hsw.X, 'XGetWindowAttributes', side_effect=fake_get_attrs):
            studio1, strays1 = hsw.scan(None)
            self.assertEqual(studio1, [10, 20])
            self.assertEqual(strays1, [20])
            self.assertEqual(len(prop_calls), 3)
            self.assertEqual(len(class_calls), 3)

            # Second scan: zero _WINE_HWND_STYLE or WM_CLASS queries for cached windows.
            prop_calls.clear()
            class_calls.clear()
            studio2, strays2 = hsw.scan(None)
            self.assertEqual(studio2, [10, 20])
            self.assertEqual(strays2, [20])
            self.assertEqual(prop_calls, [])
            self.assertEqual(class_calls, [])
            self.assertTrue(hsw.captioned(None, 10))
            self.assertFalse(hsw.captioned(None, 20))
            self.assertEqual(prop_calls, [])

            # Pruned when windows disappear.
            kids[:] = [10]
            hsw.scan(None)
            self.assertIn(10, hsw._studio_cache)
            self.assertNotIn(20, hsw._studio_cache)
            self.assertNotIn(30, hsw._studio_cache)
            self.assertNotIn(20, hsw._caption_cache)

    def test_scan_keeps_studios_own_window_not_a_larger_closed_dialog(self):
        # An Assistant Settings window laid out for a tablet tab (1966 x 879) is larger than Studio's window
        # (1248 x 1312). Taking the largest for Studio's own left the closed dialog mapped: the app kept showing its
        # empty page over the place (2026-12-15).
        hsw = _load_hsw()
        hsw._studio_cache.clear()
        hsw._caption_cache.clear()
        at = time.monotonic()
        hsw.visibility_snapshot = (at, {10: True, 20: False})
        hsw.main_snapshot = (at, 10)

        def fake_prop(display, win, name):
            return [0x10000000]

        def fake_text_prop(display, win, name):
            return 'steam_proton\0'

        def fake_get_attrs(display, win, attrs_ptr):
            attrs = attrs_ptr._obj
            attrs.map_state = 2
            attrs.width, attrs.height = (400, 400) if win == 10 else (1966, 879)
            return 1

        with mock.patch.object(hsw, 'root_children', return_value=[10, 20]), \
                mock.patch.object(hsw, 'prop', side_effect=fake_prop), \
                mock.patch.object(hsw, 'text_prop', side_effect=fake_text_prop), \
                mock.patch.object(hsw.X, 'XGetWindowAttributes', side_effect=fake_get_attrs):
            studio, strays = hsw.scan(None)
        self.assertEqual(studio, [10, 20])
        self.assertEqual(strays, [20])

    def test_read_visibility_keeps_the_helpers_main_window_with_its_snapshot(self):
        import io
        hsw = _load_hsw()

        class Snapshot:
            stdout = io.StringIO('main 1f\nwindows 1f:1 20:0\n')

        hsw.read_visibility(Snapshot())
        at, values = hsw.visibility_snapshot
        self.assertEqual(values, {0x1f: True, 0x20: False})
        self.assertEqual(hsw.main_snapshot, (at, 0x1f))


class XlibTreePerfTests(unittest.TestCase):
    def test_tree_uses_parent_origin_and_skips_child_wm_class(self):
        d = object.__new__(xlib.Display)
        d.d = 1
        d.root = 100
        d.classes = {}
        d.wm_class = 67

        children_map = {100: [1], 1: [2], 2: []}
        attrs_map = {
            1: (10, 20, 800, 600, 2, 2),   # x, y, w, h, border_width, map_state
            2: (5, 7, 300, 200, 1, 2),
        }
        class_queries = []
        translate_queries = []

        def fake_get_attrs(disp, win, ptr):
            x, y, w, h, bw, ms = attrs_map[win]
            a = ptr._obj
            a.x, a.y, a.width, a.height, a.border_width, a.map_state = x, y, w, h, bw, ms
            a.override_redirect = 0
            return 1

        def fake_class(win):
            class_queries.append(win)
            return 'steam_proton' if win == 1 else ''

        def fake_translate(*args):
            translate_queries.append(args)
            return 1

        d._children = lambda w: children_map.get(w, [])
        d._name = lambda w: 'Roblox Studio' if w == 1 else None
        d._class = fake_class

        with mock.patch.object(xlib.X, 'XGetWindowAttributes', side_effect=fake_get_attrs), \
             mock.patch.object(xlib.X, 'XTranslateCoordinates', side_effect=fake_translate):
            tree = d.tree()

        self.assertEqual(translate_queries, [])
        self.assertEqual(class_queries, [1])
        self.assertEqual([(w.id, w.depth, w.x, w.y, w.cls) for w in tree], [
            (1, 1, 12, 22, 'steam_proton'),
            (2, 2, 18, 30, ''),
        ])


class StartupFastPathTests(unittest.TestCase):
    def test_pluginpatch_writes_fast_stamp_matching_studio_sh_format(self):
        with tempfile.TemporaryDirectory() as tmp:
            vdir = Path(tmp) / 'Versions/version-test'
            vdir.mkdir(parents=True)
            exe = vdir / 'RobloxStudioBeta.exe'
            exe.write_bytes(b'not-a-pe')
            with mock.patch.object(pluginpatch, 'patch', return_value={'plugin': 'already', 'offset': 0}):
                pluginpatch.install(str(vdir))
            fast = vdir / pluginpatch.FAST_STAMP
            self.assertTrue(fast.is_file())
            parts = fast.read_text().strip().split()
            self.assertEqual(len(parts), 4)
            self.assertEqual(parts[0], str(pluginpatch.PATCHER))
            st = os.stat(exe)
            self.assertEqual(parts[1], f'{st.st_size}:{int(st.st_mtime)}')
            self.assertEqual(parts[2], '-')
            self.assertEqual(parts[3], '-')

    def test_studio_sh_syntax_and_fast_paths(self):
        res = subprocess.run(['bash', '-n', str(SCRIPTS / 'studio.sh')], capture_output=True, text=True)
        self.assertEqual(res.returncode, 0, res.stderr)
        text = (SCRIPTS / 'studio.sh').read_text()
        self.assertIn('.studio-droid-pluginpatch.fast', text)
        self.assertIn('.studio-droid-offline-dirty', text)
        # studiosettings.py runs before waiting for the offline proxy port file.
        self.assertLess(text.index('studiosettings.py'), text.index('offline mode: local cache proxy'))


if __name__ == '__main__':
    unittest.main()

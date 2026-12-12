"""Fixes from the 2026-12-08 tablet test: a pane window Win32 shows but X left unmapped (black side pane), and a
script Studio restored docked beside the place (half the 3D view covered on open)."""
import importlib.util
from pathlib import Path
import sys
import time
import unittest
from unittest import mock

ROOT = Path(__file__).resolve().parent.parent
SCRIPTS = ROOT / 'studio/src/main/assets/scripts'
sys.path.insert(0, str(SCRIPTS))


def _load_hsw():
    spec = importlib.util.spec_from_file_location('hide_stray_windows', SCRIPTS / 'hide-stray-windows.py')
    mod = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(mod)
    return mod


class LostWindowTests(unittest.TestCase):
    def scan(self, hsw, geometry, visible):
        """scan() over windows {id: (x, y, w, h, mapped)} with Win32 visibility VISIBLE, on a 2848 x 1300 screen."""
        hsw._studio_cache.clear()
        hsw._caption_cache.clear()
        hsw.visibility_snapshot = (time.monotonic(), visible)

        def fake_attrs(display, win, ptr):
            a = ptr._obj
            a.x, a.y, a.width, a.height, mapped = geometry[win]
            a.map_state = 2 if mapped else 0
            return 1

        with mock.patch.object(hsw, 'root_children', side_effect=lambda d: list(geometry)), \
                mock.patch.object(hsw, 'prop', side_effect=lambda d, w, n: [0x10000000]), \
                mock.patch.object(hsw, 'text_prop', side_effect=lambda d, w, n: 'steam_proton\0'), \
                mock.patch.object(hsw.X, 'XGetWindowAttributes', side_effect=fake_attrs), \
                mock.patch.object(hsw.X, 'XDisplayWidth', return_value=2848), \
                mock.patch.object(hsw.X, 'XDisplayHeight', return_value=1300):
            return hsw.scan(1)

    def test_shown_but_unmapped_window_on_screen_is_lost(self):
        hsw = _load_hsw()
        geometry = {1: (-4, -34, 968, 1312, True),     # Studio's window
                    2: (963, 15, 388, 647, False),     # the pane's Explorer + Properties window (the bug)
                    3: (4200, 15, 388, 647, False),    # a parked panel, off the screen: Wine's own choice
                    4: (963, 700, 388, 2, False)}      # a sliver
        studio, strays = self.scan(hsw, geometry, {1: True, 2: True, 3: True, 4: True})
        self.assertEqual(strays, [])
        self.assertEqual(hsw.lost_windows, [2])

    def test_hidden_or_mapped_windows_are_not_lost(self):
        hsw = _load_hsw()
        geometry = {1: (-4, -34, 968, 1312, True), 2: (963, 15, 388, 647, False), 5: (963, 15, 388, 647, True)}
        self.scan(hsw, geometry, {1: True, 2: False, 5: True})
        self.assertEqual(hsw.lost_windows, [])

    def test_watch_maps_lost_windows_unless_minimized(self):
        src = (SCRIPTS / 'hide-stray-windows.py').read_text()
        self.assertIn('lost_since', src)
        self.assertIn('not style[0] & WS_MINIMIZE', src)
        self.assertIn("log.write('mapped lost window", src)


class LooseScriptTests(unittest.TestCase):
    def test_fill_floats_a_script_docked_beside_the_place(self):
        src = (SCRIPTS / 'fill.py').read_text()
        self.assertIn('def float_loose_scripts(', src)
        # Only for a while after a place opens, and only while no script is in front.
        self.assertIn("SCRIPT_WINDOW['loose_until'] = time.monotonic() + 90", src)
        self.assertIn("if mobile and not SCRIPT and not SCRIPT_WINDOW['busy']", src)
        # Floated by name into the script place, and the place made the active document again.
        body = src[src.index('def float_loose_scripts('):src.index('def dock_script_window(')]
        self.assertIn("'floatscript %d %d %d %d %s'", body)
        self.assertIn("MENUS.ask('showplace ' + place", body)
        # Never the place: only documents the touch plugin reports as scripts, once the place's document is up.
        self.assertIn("scripts = {t['name'] for spec, t in tab_specs()} - {place}", body)
        self.assertIn("any(p.get('caption') == place for p in panels)", body)


class SlowPanelRetryTests(unittest.TestCase):
    def test_a_panel_still_being_made_is_asked_for_again_for_a_while(self):
        src = (ROOT / 'studio/src/main/java/player/studiodroid/overlay/MobileOverlay.java').read_text()
        # The timer starts when another panel is wanted (not on every retry).
        self.assertIn("toolRetries = 4;\n            toolAskedAt = android.os.SystemClock.uptimeMillis();\n        }", src)
        self.assertIn("} else if (crop == null && android.os.SystemClock.uptimeMillis() - toolAskedAt < 90_000) {", src)


class OpeningDialogTests(unittest.TestCase):
    def test_a_dialog_while_a_place_opens_is_shown_on_the_start_page(self):
        src = (SCRIPTS / 'fill.py').read_text()
        self.assertIn("if page == 'home' and not (reopening(page) and dialog_open(tree, main) and dialog_settled(tree, main)):",
                      src)


class PluginPanelRefitTests(unittest.TestCase):
    def test_a_plugin_panel_is_floated_again_when_the_view_changes(self):
        src = (ROOT / 'studio/src/main/java/player/studiodroid/overlay/MobileOverlay.java').read_text()
        follow = src[src.index('private static void followPluginPanel('):src.index('private static void watchPluginPanel(')]
        self.assertIn('int[] now = lastViewportCrop, was = pluginPlacedFor;', follow)
        self.assertIn('watchPluginPanel(activity);', follow)
        self.assertIn('pluginPlacedFor = v0.clone();', src)


class StalePlayPluginTests(unittest.TestCase):
    def test_the_desktop_builds_play_plugin_is_not_installed_as_an_add_on(self):
        script = (SCRIPTS / 'studio.sh').read_text()
        loop = script[script.index('install_addons() {'):script.index('install_classic() {')]
        self.assertIn('StudioDroidPlay.luau) rm -f "$src" "$dir/StudioDroidPlay.lua"; continue ;;', loop)


if __name__ == '__main__':
    unittest.main()

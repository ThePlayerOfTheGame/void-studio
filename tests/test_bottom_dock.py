"""The Animation Editor and Accessory Fitting Tool live in the band under the 3D view, with Output (2026-11-27)."""
import importlib.util
import pathlib
import sys
import unittest
from unittest import mock

ROOT = pathlib.Path(__file__).resolve().parents[1]
SCRIPTS = ROOT / 'studio/src/main/assets/scripts'
OVERLAY = ROOT / 'studio/src/main/java/player/studiodroid/overlay/MobileOverlay.java'


def load_fill():
    sys.path.insert(0, str(SCRIPTS))
    spec = importlib.util.spec_from_file_location('fill_dock_test', SCRIPTS / 'fill.py')
    mod = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(mod)
    return mod


class FloaterTests(unittest.TestCase):
    def test_app_panel_tabs_are_not_floaters(self):
        # Floated into the strip by the app, the Animation Editor was reported as a plugin's panel ("pluginui") and
        # shown over the 3D view, its tab dropped back to the place.
        fill = load_fill()
        for found, want in ((['Animation Editor'], ''), (['Accessory Fitting Tool'], ''),
                            (['Animation Editor', 'Plugin Management'], ''),
                            (['Plugin Management', 'Collaborators'], 'Collaborators')):
            with mock.patch.object(fill.MENUS, 'ask', return_value={'panels': found}):
                fill.PLUGIN_UI = ''
                fill.check_floaters()
            self.assertEqual(fill.FLOATER[0], want)


class DockSourceTests(unittest.TestCase):
    src = OVERLAY.read_text()

    def test_editors_dock_under_the_place(self):
        self.assertIn('if (openPanels.contains("animation")) list.add("animation");', self.src)
        self.assertIn('if (openPanels.contains("accessory")) list.add("accessory");', self.src)
        # Their tab goes to the place: never a full panel tab of their own.
        self.assertIn('if (dockPanelNow(activity, tab)) {   // (in the band under the place', self.src)

    def test_band_tabs_only_with_two_or_more(self):
        self.assertIn('if (dockPanels(activity).size() > 1 && outArea.height()', self.src)

    def test_closed_with_studios_action_not_qtitan(self):
        start = self.src.index('private static void closeDockOnly(')
        body = self.src[start:self.src.index('\n    }\n', start)]
        self.assertIn('"qaction " + action', body)
        self.assertNotIn('tool close', body)

    def test_icons_exist_in_studio_paths(self):
        self.assertIn('"WidgetIcons/Dark/Large/AnimationEditor"', self.src)
        self.assertIn('"WidgetIcons/Dark/Large/AccessoryFittingTool"', self.src)


if __name__ == '__main__':
    unittest.main()


def load_tracklist():
    sys.path.insert(0, str(SCRIPTS))
    spec = importlib.util.spec_from_file_location('tracklist_test', SCRIPTS / 'tracklist.py')
    mod = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(mod)
    return mod


class TrackListTests(unittest.TestCase):
    """The editor's name and "..." menu were under its play buttons: its track list is widened (2026-11-27)."""
    BG, BAR, LINE, TL, BLUE = (25, 26, 31), (32, 34, 39), (53, 55, 65), (25, 26, 31), (0, 120, 255)

    def row(self, border=60, playhead=120):
        r = [self.BG] * 40 + [self.BAR] * 20 + [self.LINE] * 2 + [self.TL] * 100
        r[border:border + 2] = [self.LINE, self.LINE]
        r[playhead:playhead + 2] = [self.BLUE, self.BLUE]
        return r

    def test_finds_the_border_left_of_the_playhead(self):
        tl = load_tracklist()
        self.assertEqual(tl.find_border([self.row()] * 4, 1000), 1060)

    def test_scrollbar_thumb_in_one_row_still_found(self):
        tl = load_tracklist()
        thumb = [self.BG] * 40 + [self.LINE] * 22 + [self.TL] * 100
        self.assertEqual(tl.find_border([thumb] + [self.row()] * 3, 0), 60)

    def test_shaded_timeline_rows_still_found(self):
        # Alternating shaded timeline tracks share the border's (53,55,65) colour on its right.
        tl = load_tracklist()
        shaded = [self.BG] * 40 + [self.BAR] * 20 + [self.LINE] * 102
        self.assertEqual(tl.find_border([shaded, shaded, self.row(), self.row()], 0), 60)

    def test_nothing_in_a_plain_panel(self):
        tl = load_tracklist()
        self.assertIsNone(tl.find_border([[self.BG] * 160] * 4, 0))

    def test_column_must_be_one_line(self):
        tl = load_tracklist()
        self.assertTrue(tl.column_is_line([self.LINE] * 50, [self.LINE] * 50))
        self.assertFalse(tl.column_is_line([self.LINE] * 10 + [self.BG] * 40, [self.LINE] * 50))

    def test_fill_takes_the_rect(self):
        src = (SCRIPTS / 'fill.py').read_text()
        self.assertIn("if self.path == '/editor/tracklist':", src)
        self.assertIn('WIDENER.set(rect or None)', src)

    def test_app_posts_and_clears(self):
        src = OVERLAY.read_text()
        self.assertIn('if ("animation".equals(panel)) postTrackList(rect);', src)
        self.assertIn('if ("animation".equals(tab)) postTrackList(null);', src)
        self.assertIn('DOCK_ANIMATION_WIDTH = 2.15f', src)

    def test_border_reported_for_compact_animation_regions(self):
        fill_src = (SCRIPTS / 'fill.py').read_text()
        self.assertIn("aeborder %d", fill_src)
        overlay_src = OVERLAY.read_text()
        self.assertIn('animationRegions(', overlay_src)
        self.assertIn('outputInputAt(', overlay_src)
        self.assertIn('outputInputForSource(', overlay_src)
        tl = load_tracklist()
        w = tl.TrackListWidener()
        self.assertEqual(w.border(), 0)
        self.assertTrue(tl.topbar_dimmed([(25, 26, 31), (95, 95, 100)]))
        self.assertFalse(tl.topbar_dimmed([(25, 26, 31), (200, 200, 205)]))


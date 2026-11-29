"""Landscape side pane one panel at a time, band popups answered as dialogs (POCO, 2026-11-29)."""
import pathlib
import unittest

ROOT = pathlib.Path(__file__).resolve().parents[1]
SCRIPTS = ROOT / 'studio/src/main/assets/scripts'
JAVA = ROOT / 'studio/src/main/java/player/studiodroid'
OVERLAY = (JAVA / 'overlay/MobileOverlay.java').read_text()
FILL = (SCRIPTS / 'fill.py').read_text()


class PaneTests(unittest.TestCase):
    def test_pair_stacks_only_in_a_tall_pane(self):
        self.assertIn('return h >= w * 1.1f;', OVERLAY)
        self.assertIn('boolean both = pairOpen && pairTab(paneTab) && paneStacks(box, activity);', OVERLAY)
        self.assertIn('boolean showingPair = pairOpen && pairTab(paneTab) && paneStacks(box, activity);', OVERLAY)

    def test_split_pair_each_at_its_own_slot(self):
        self.assertIn('pairOpen && !both ? panelPlace(paneTab) : 0', OVERLAY)
        self.assertIn('String other = "explorer".equals(paneTab) ? "properties" : "explorer";', OVERLAY)

    def test_short_band_keeps_the_panels_share(self):
        self.assertIn('Math.min(area.height() - dp(activity, 100), h)', OVERLAY)


class BandPopupTests(unittest.TestCase):
    def test_band_popups_are_dialogs(self):
        self.assertIn("(not w.popup or band_popup(w))", FILL)
        self.assertIn('STRIP_POPUPS[0] = {tuple(p) for p in answer.get', FILL)
        self.assertIn('if band_popup(w):\n        return False', FILL)


if __name__ == '__main__':
    unittest.main()

"""The top bar's ribbon tabs follow the screen's width after a turn: inline at 600 dp and over, else the open tab and
its list arrow. Chosen once when the bar was built, a phone turned upright kept the inline row (Undo, Play and Stop
pushed off the bar's end), in edit mode and in a test's Client or Server view alike (POCO, 2026-12-12)."""
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
OVERLAY = (ROOT / 'studio/src/main/java/player/studiodroid/overlay/MobileOverlay.java').read_text()


def body(signature, size=1200):
    return OVERLAY[OVERLAY.index(signature):][:size]


class RibbonTabsRotationTests(unittest.TestCase):
    def test_both_kinds_built(self):
        top = body('private static View buildTop(MainActivity activity) {', 5000)
        self.assertNotIn('boolean inlineTabs', top)
        self.assertNotIn('ribbonTabPicker = null;', top)
        self.assertIn('ribbonTabViews[i] = t;', top)
        self.assertIn('ribbonTabPicker = picker;', top)
        self.assertIn('ribbonTabArrow = arrow;', top)
        self.assertIn('showRibbonTabs(activity);', top)

    def test_width_picks_the_one_shown(self):
        self.assertIn('return m.widthPixels / m.density >= 600f;', body('private static boolean ribbonTabsInline(', 300))
        show = body('private static void showRibbonTabs(', 700)
        self.assertIn('boolean inline = ribbonTabsInline(ctx);', show)
        self.assertIn('t.setVisibility(inline ? View.VISIBLE : View.GONE);', show)
        self.assertIn('ribbonTabPicker.setVisibility(inline ? View.GONE : View.VISIBLE);', show)
        self.assertIn('ribbonTabArrow.setVisibility(inline ? View.GONE : View.VISIBLE);', show)
        self.assertIn('ribbonTabPopup.dismiss();', show)

    def test_turn_and_refresh_show_the_right_kind(self):
        rotated = body('private static void rotated() {', 600)
        self.assertLess(rotated.index('showRibbonTabs(activity);'), rotated.index('if (lastWideBars != null && lastWideBars == wide) return;'))
        refresh = OVERLAY[OVERLAY.index('        showRibbonTabs(activity);\n        if (ribbonTabPicker != null) {'):][:2500]
        self.assertIn('for (int i = 0; i < RIBBON_TABS.length; i++) {   // (both kept up to date', refresh)
        self.assertNotIn('} else {\n            for (int i = 0; i < RIBBON_TABS.length; i++) {', refresh)


if __name__ == '__main__':
    unittest.main()

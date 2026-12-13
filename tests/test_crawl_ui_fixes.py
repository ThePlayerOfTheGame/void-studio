import pathlib
import unittest

ROOT = pathlib.Path(__file__).resolve().parents[1]
OVERLAY = (ROOT / 'studio/src/main/java/player/studiodroid/overlay/MobileOverlay.java').read_text()
STUDIO_MENU = (ROOT / 'studio/src/main/java/player/studiodroid/ui/StudioMenu.java').read_text()
TOUCH = (ROOT / 'studio/src/main/assets/scripts/StudioDroidTouch.luau').read_text()


class CrawlUiFixTests(unittest.TestCase):
    def test_dismissmenus_uses_touch_menus_and_clears_hint(self):
        self.assertIn('if name == "dismissmenus" then', TOUCH)
        self.assertIn('for _, m in touchMenus or {} do', TOUCH)
        dm = OVERLAY[OVERLAY.index('private static void dismissMenus('):][:250]
        self.assertIn('menuHintUntil = 0;', dm)
        self.assertIn('sendCommand(activity, "act:dismissmenus");', dm)

    def test_material_picker_min_height_fits_card_row(self):
        self.assertIn('math.clamp(math.floor(room), 340, 560)', TOUCH)

    def test_corner_wedge_uses_distinct_class_icon(self):
        self.assertIn('{ "Corner Wedge", "CornerWedgePart", nil, nil }', TOUCH)
        self.assertIn('classIcon(img, item[2])', TOUCH)

    def test_file_menu_shows_vertical_scroll_cue_on_overflow(self):
        self.assertIn('boolean overflows = rows.getMeasuredHeight() > height;', STUDIO_MENU)
        self.assertIn('scroll.setVerticalScrollBarEnabled(overflows);', STUDIO_MENU)
        self.assertIn('scroll.setVerticalFadingEdgeEnabled(overflows);', STUDIO_MENU)

    def test_explorer_close_gated_on_visibility_while_merge_available(self):
        self.assertIn('front ? () -> closePanelTab(activity, panel) : null', OVERLAY)
        self.assertIn('if (close != null || more != null) cell.setOnLongClickListener(', OVERLAY)

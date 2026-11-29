"""Selecting several items in Explorer by touch (POCO, 2026-11-29)."""
import pathlib
import unittest

ROOT = pathlib.Path(__file__).resolve().parents[1]
JAVA = ROOT / 'studio/src/main/java/player/studiodroid'
INPUT = (JAVA / 'input/StudioInput.java').read_text()
MENUS = (JAVA / 'overlay/PluginMenus.java').read_text()
OVERLAY = (JAVA / 'overlay/MobileOverlay.java').read_text()
MULTI = (JAVA / 'input/ExplorerMultiSelect.java').read_text()


class ExplorerMultiSelectTests(unittest.TestCase):
    def test_explorer_hold_marks_its_menu(self):
        self.assertIn('rightClick(view, p[0], p[1], activate, true);', INPUT)
        self.assertIn('PluginMenus.recordRightClick(lastRawX, lastRawY, explorer);', INPUT)

    def test_explorer_menu_gets_select_multiple(self):
        self.assertIn('addMultiSelectRow(activity, list, depth, chosen);', MENUS)
        self.assertIn('"Select multiple"', MENUS)
        self.assertIn('ExplorerMultiSelect.start(activity, MobileOverlay.selectionName())', MENUS)
        self.assertIn('"Done selecting multiple"', MENUS)

    def test_taps_are_ctrl_clicks_while_selecting(self):
        self.assertIn('final boolean ctrl = onExplorer && ExplorerMultiSelect.active();', INPUT)
        self.assertIn('if (ctrl) handler.postDelayed(() -> view.sendKeyEvent(29, android.view.KeyEvent.KEYCODE_CTRL_LEFT, false), at + 130);', INPUT)

    def test_mode_ends_on_back_done_or_another_tab(self):
        self.assertIn('if (player.studiodroid.input.ExplorerMultiSelect.active()) {   // selecting several in Explorer: done', OVERLAY)
        self.assertIn('if (!tab.equals(prevTab) && player.studiodroid.input.ExplorerMultiSelect.active())', OVERLAY)
        self.assertIn('done.setOnClickListener(v -> stop(activity));', MULTI)

    def test_hold_keeps_a_selection_of_several(self):
        self.assertIn('boolean activate = !explorerActive && !ExplorerMultiSelect.active()', INPUT)
        self.assertIn('&& !player.studiodroid.overlay.MobileOverlay.multiSelected();', INPUT)

    def test_menu_action_ends_selecting(self):
        self.assertIn('if (!pick.optBoolean("submenu") && player.studiodroid.input.ExplorerMultiSelect.active())', MENUS)

    def test_toggle_on_explorers_search_row(self):
        self.assertIn('private static void updateMultiToggle(MainActivity activity) {', OVERLAY)
        self.assertIn('float x0 = win[0] + win[2] - MULTI_RIGHT_X - MULTI_SIZE_X, y0 = win[1] + MULTI_TOP_X;', OVERLAY)
        self.assertIn('player.studiodroid.input.ExplorerMultiSelect.start(activity, selName);', OVERLAY)
        self.assertIn('player.studiodroid.overlay.MobileOverlay.multiSelectChanged(activity);', MULTI)

    def test_bar_shows_the_selection(self):
        self.assertIn('ExplorerMultiSelect.update(selName);', OVERLAY)
        self.assertIn('"Nothing selected"', MULTI)


if __name__ == '__main__':
    unittest.main()

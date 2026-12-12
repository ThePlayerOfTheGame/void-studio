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

    def test_explorer_menu_has_no_select_multiple_row(self):
        self.assertNotIn('addMultiSelectRow', MENUS)
        self.assertNotIn('"Select multiple"', MENUS)
        self.assertNotIn('"Done selecting multiple"', MENUS)

    def test_taps_are_ctrl_clicks_while_selecting(self):
        self.assertIn('final boolean ctrl = onExplorer && ExplorerMultiSelect.active();', INPUT)
        self.assertIn('if (ctrl) handler.postDelayed(() -> view.sendKeyEvent(29, android.view.KeyEvent.KEYCODE_CTRL_LEFT, false), at + 130);', INPUT)

    def test_mode_ends_on_back_done_or_another_tab(self):
        self.assertIn('if (player.studiodroid.input.ExplorerMultiSelect.active()) {   // selecting several in Explorer: done', OVERLAY)
        self.assertIn('if (!tab.equals(prevTab) && player.studiodroid.input.ExplorerMultiSelect.active())', OVERLAY)
        self.assertIn('player.studiodroid.input.ExplorerMultiSelect.stop(activity);', OVERLAY)

    def test_hold_keeps_a_selection_of_several(self):
        self.assertIn('boolean activate = !explorerActive && !ExplorerMultiSelect.active()', INPUT)
        self.assertIn('&& !player.studiodroid.overlay.MobileOverlay.multiSelected();', INPUT)

    def test_menu_action_ends_selecting(self):
        self.assertIn('if (!pick.optBoolean("submenu") && player.studiodroid.input.ExplorerMultiSelect.active())', MENUS)

    def test_explorer_actions_belong_to_plugin(self):
        self.assertNotIn('addExplorerActions', OVERLAY)
        self.assertNotIn('clearExplorerHover', INPUT)
        self.assertIn('!lastTapOutput && !lastTapLeftPane && MobileOverlay.paneExplorerAt(p[1])', INPUT)

    def test_no_search_row_overlay_toggle(self):
        self.assertNotIn('MultiSelectToggle', OVERLAY)
        self.assertNotIn('MULTI_RIGHT_X', OVERLAY)
        self.assertNotIn('updateMultiToggle', OVERLAY)

    def test_bridge_syncs_multiselect_state(self):
        fill = (ROOT / 'studio/src/main/assets/scripts/fill.py').read_text()
        self.assertIn("('/multiselect/on', '/multiselect/off')", fill)
        self.assertIn("== '/multiselect'", fill)
        self.assertIn('"multiselect on".equals(action)', OVERLAY)
        self.assertIn('ExplorerMultiSelect.startFromPlugin(activity, selName)', OVERLAY)
        self.assertIn('MobileOverlay.syncMultiSelect(true)', MULTI)
        self.assertIn('MobileOverlay.syncMultiSelect(false)', MULTI)

    def test_no_selection_popup(self):
        # The "N selected / Done" bar is gone (2026-11-30): the lit toggle is the only sign.
        self.assertNotIn('"Nothing selected"', MULTI)
        self.assertNotIn('addView', MULTI)

    def test_explorer_drag_is_stepped(self):
        # Hold then drag: pressed, held, then moved in steps (bandStep); a one-jump drag never started Explorer's.
        self.assertIn('bandExplorer = true;', INPUT)
        self.assertIn('float step = bandExplorer && bandTravel >= EXPLORER_START_PX ? EXPLORER_STEP_PX : BAND_STEP_PX;', INPUT)


if __name__ == '__main__':
    unittest.main()

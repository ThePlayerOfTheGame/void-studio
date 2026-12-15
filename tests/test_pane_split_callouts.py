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
        self.assertIn('both ? 0 : isTerrain || isAccessory || railPane || pairOpen ? panelPlace(paneTab) : 0', OVERLAY)
        self.assertIn('String other = "explorer".equals(paneTab) ? "properties" : "explorer";', OVERLAY)

    def test_portrait_combined_pair_splits_in_low_landscape_pane(self):
        self.assertIn('if (combinedMade) {\n'
                      '                    // Explorer and Properties were combined in portrait', OVERLAY)
        self.assertIn('paneCombinedMade = true;\n'
                      '                    combinedMade = false;', OVERLAY)

    def test_short_band_keeps_the_panels_share(self):
        self.assertIn('Math.min(area.height() - dp(activity, 100), h)', OVERLAY)


class BandPopupTests(unittest.TestCase):
    def test_band_popups_are_dialogs(self):
        self.assertIn("(not w.popup or band_popup(w))", FILL)
        self.assertIn('STRIP_POPUPS[0] = {tuple(p) for p in answer.get', FILL)
        self.assertIn('if band_popup(w):\n        return False', FILL)


PLUGIN_MENUS = (JAVA / 'overlay/PluginMenus.java').read_text()


class BackTurnsPluginToolsOffTests(unittest.TestCase):
    def test_back_presses_a_lit_plugin_button_before_going_home(self):
        self.assertIn('PluginMenus.backOrElse(activity, () -> goHome(activity));', OVERLAY)
        self.assertIn('if (lit != null && !busy) press(activity, lit[0], lit[1]);', PLUGIN_MENUS)

    def test_the_apps_own_touch_ui_toggle_is_never_pressed(self):
        self.assertIn('if ("Void Studio".equals(bar.getKey())) continue;', PLUGIN_MENUS)

    def test_plugin_panels_float_below_the_tab_strip(self):
        self.assertIn('new int[] {v0[0], v0[1] + cover, v0[2], v0[3] - cover}', OVERLAY)


class StopTests(unittest.TestCase):
    def test_stop_triggers_studios_stop_action_first(self):
        self.assertIn("MENUS.ask('qaction simulationResetAction', 3)", FILL)


KEYBOARD = (JAVA / 'input/TextFieldKeyboard.java').read_text()
LORIE = (ROOT / 'lorie/src/main/java/com/termux/x11/LorieView.java').read_text()


class EnterHidesKeyboardTests(unittest.TestCase):
    def test_enter_from_the_keyboard_rechecks_the_text_focus(self):
        self.assertIn("text.charAt(text.length() - 1) == '\\n'", LORIE)
        self.assertIn('LorieView.enterHook = player.studiodroid.input.TextFieldKeyboard::afterEnter;', OVERLAY)
        self.assertIn('answer.optInt("enabled", -1) != 0', KEYBOARD)

    def test_not_in_a_script(self):
        self.assertIn('if (activity == null || MobileOverlay.scriptInFront()) return;', KEYBOARD)


class ScriptCloseKeyboardTests(unittest.TestCase):
    def test_closing_the_last_script_hides_the_keyboard(self):
        self.assertIn('boolean closed = scriptOpen && !script;', OVERLAY)
        self.assertIn('if (closed && !ScriptEditor.shown()) {', OVERLAY)


if __name__ == '__main__':
    unittest.main()

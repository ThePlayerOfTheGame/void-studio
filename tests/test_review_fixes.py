import pathlib
import unittest

ROOT = pathlib.Path(__file__).resolve().parents[1]
OVERLAY = (ROOT / 'studio/src/main/java/player/studiodroid/overlay/MobileOverlay.java').read_text()
INPUT = (ROOT / 'studio/src/main/java/player/studiodroid/input/StudioInput.java').read_text()
TOUCH = (ROOT / 'studio/src/main/assets/scripts/StudioDroidTouch.luau').read_text()
LORIE = (ROOT / 'lorie/src/main/java/com/termux/x11/LorieView.java').read_text()
HANDLER = (ROOT / 'lorie/src/main/java/com/termux/x11/input/TouchInputHandler.java').read_text()


class MenuTests(unittest.TestCase):
    def test_material_menu_registered_and_menus_fit_the_height(self):
        self.assertIn('if registerMenu then registerMenu(menu) end', TOUCH)
        self.assertIn('table.unpack(lateMenus)', TOUCH)
        self.assertIn('function fitMenu(menu, size)', TOUCH)
        self.assertIn('local w = (menu.AbsoluteSize.X / s) * k', TOUCH)
        self.assertIn('if paletteMenu.Visible and fitMenu then', TOUCH)

    def test_server_side_knows_the_tab_cover(self):
        self.assertIn('appTopCover = tonumber(string.match(mode, "^mobile %d+ %d+ %d+ %d+ %d+ (%d+)")) or appTopCover', TOUCH)
        self.assertIn('coverUnits = coverPx / s', TOUCH)
        self.assertIn('function topCover()', TOUCH)
        self.assertNotIn('DBG click', TOUCH)

    def test_hex_ring_above_neighbours_and_matches_pill(self):
        self.assertIn('hexImage(Color3.fromHex("3B8DF5"), 44, hexGrid)', TOUCH)
        self.assertIn('for _, list in { hexes, pillHexes } do', TOUCH)
        layout = TOUCH[TOUCH.index('local function layoutHexes()'):TOUCH.index('paletteMenu:GetPropertyChangedSignal')]
        self.assertGreater(layout.index('if hexSelected then'), layout.index('for i, h in pillHexes do'))

    def test_back_closes_menus_or_deselects(self):
        self.assertIn('if name == "back" then', TOUCH)
        self.assertIn('public static volatile java.util.function.Predicate<Boolean> backHook;', HANDLER)
        self.assertIn('sendCommand(activity, "act:back");', OVERLAY)
        self.assertIn('if (scriptOpen && !playReady) {', OVERLAY)


class ChromeTests(unittest.TestCase):
    def test_client_side_edit_actions_dimmed_only_while_starting_and_no_double_stick(self):
        self.assertIn('"act".equals(key) || "snap".equals(key) || "insert".equals(key)', OVERLAY)
        self.assertIn('boolean toolsOff = playStarting && !playReady;', OVERLAY)
        self.assertIn('&& !contentNotView() && !isPanelTab(chromeTab)', OVERLAY)
        self.assertIn('showVisuals(activity, !game && !panels && !(play && client));', INPUT)

    def test_back_goes_home_without_killing_terminal_and_closes_menus_and_play_panels(self):
        self.assertIn('FLAG_ACTIVITY_REORDER_TO_FRONT | Intent.FLAG_ACTIVITY_SINGLE_TOP', OVERLAY)
        self.assertNotIn('FLAG_ACTIVITY_CLEAR_TOP', OVERLAY[OVERLAY.index('private static void goHome'):OVERLAY.index('private static void attach')])
        self.assertIn('if (!"view".equals(chromeTab)) {', OVERLAY)
        self.assertIn('if (menuUp || hasSel) {', OVERLAY)
        main = (ROOT / 'lorie/src/main/java/com/termux/x11/MainActivity.java').read_text()
        self.assertIn('if (hook == null || !hook.test(false))\n            super.onBackPressed();', main)
        home = (ROOT / 'studio/src/main/java/player/studiodroid/home/HomeActivity.java').read_text()
        self.assertIn('"Return to Studio"', home)
        self.assertIn('"Terminal", "Close Studio"', home)
        self.assertIn('new Intent(this, TerminalActivity.class)\n                .addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT | Intent.FLAG_ACTIVITY_SINGLE_TOP)', home)
        manifest = (ROOT / 'studio/src/main/AndroidManifest.xml').read_text()
        term_block = manifest[manifest.index('TerminalActivity'):manifest.index('PlacesActivity')]
        self.assertIn('android:configChanges=', term_block)

    def test_editor_tool_restored_after_a_test(self):
        self.assertIn('chromeTool = toolBeforeTest;', OVERLAY)

    def test_plugin_close_guards_play_and_qtitan_close(self):
        self.assertIn('playGuardUntil = android.os.SystemClock.uptimeMillis() + 2500;', OVERLAY)
        self.assertIn('playGuardUntil = Math.max(playGuardUntil, android.os.SystemClock.uptimeMillis() + 1200);', OVERLAY)
        self.assertIn('MobileOverlay.closePluginFromTitleBar(activity);', INPUT)

    def test_dividers_hide_with_the_keyboard(self):
        self.assertIn('private static boolean imeShown(View view)', OVERLAY)
        self.assertIn('&& !imeShown(frame);', OVERLAY)
        loader = OVERLAY[OVERLAY.index('private static void showPanelLoading'):OVERLAY.index('private static int belowStrip')]
        self.assertEqual(loader.count('updateSplitHandle(activity);'), 2)

    def test_tab_strip_scrolls_active_script_and_settings_tabs_into_view(self):
        self.assertIn('settingsInFront ? "doctab:settings"', OVERLAY)
        self.assertIn('"doctab:script:" + activeScriptId', OVERLAY)

    def test_pane_height_never_below_minimum(self):
        self.assertIn('int next = Math.max(PANE_X_MIN_H, askH + off);', OVERLAY)
        self.assertIn('top = tabStrip.getTop();', OVERLAY)
        self.assertIn('frame.isInLayout()', OVERLAY)

    def test_light_theme_icons(self):
        self.assertIn('path.replace("/Dark/", "/Light/")', OVERLAY)
        self.assertIn('studioIcons.clear();   // (icons are the theme', OVERLAY)
        retheme = OVERLAY[OVERLAY.index('private static void rethemeChrome()'):OVERLAY.index('private static boolean onBack')]
        self.assertIn('updateTabStrip(activity);', retheme)

    def test_no_extract_keyboard_and_no_panel_pinch(self):
        self.assertIn('IME_FLAG_NO_EXTRACT_UI', LORIE)
        self.assertIn('if (pluginGesture || paneGesture || !keyboardOnTap) {', INPUT)


if __name__ == '__main__':
    unittest.main()

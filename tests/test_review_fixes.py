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
        loader = OVERLAY[OVERLAY.index('private static void showPanelLoading'):OVERLAY.index('static int belowStrip')]
        self.assertEqual(loader.count('updateSplitHandle(activity);'), 2)

    def test_tab_strip_scrolls_active_script_and_settings_tabs_into_view(self):
        self.assertIn('settingsInFront ? "doctab:settings"', OVERLAY)
        self.assertIn('"doctab:script:" + activeScriptId', OVERLAY)

    def test_pane_height_never_below_minimum(self):
        # Off the rails never below PANE_X_MIN_H; under them the pane's shape (its column caps the width).
        self.assertIn('final int pairMinH = railPane ? PANE_RAIL_MIN_H : PANE_X_MIN_H;', OVERLAY)
        self.assertIn('int next = Math.max(pairMinH, railPane ? Math.min(maxH, askH + off) : askH + off);', OVERLAY)
        self.assertIn('return tabStrip.getTop();', OVERLAY)
        self.assertIn('if (railsShown(activity)) return Math.max(surfaceTop, pictureTop(activity));', OVERLAY)
        self.assertEqual(OVERLAY.count('top = paneContentTop(activity, frame, top);'), 3)
        self.assertIn('frame.isInLayout()', OVERLAY)

    def test_light_theme_icons(self):
        self.assertIn('path.replace("/Dark/", "/Light/")', OVERLAY)
        self.assertIn('studioIcons.clear();   // (icons are the theme', OVERLAY)
        retheme = OVERLAY[OVERLAY.index('private static void rethemeChrome()'):OVERLAY.index('private static boolean onBack')]
        self.assertIn('updateTabStrip(activity);', retheme)

    def test_no_extract_keyboard_and_no_panel_pinch(self):
        self.assertIn('IME_FLAG_NO_EXTRACT_UI', LORIE)
        self.assertIn('if (pluginGesture || paneGesture || !keyboardOnTap) {', INPUT)

    def test_first_install_defaults_to_mobile_and_return_to_studio_respects_places(self):
        runtime_service = (ROOT / 'studio/src/main/java/player/studiodroid/runtime/RuntimeService.java').read_text()
        home = (ROOT / 'studio/src/main/java/player/studiodroid/home/HomeActivity.java').read_text()
        self.assertIn('MobileOverlay.prepareSignIn(this);', runtime_service)
        self.assertIn('MobileOverlay.prepareMobileMode(this);', runtime_service)
        self.assertIn('public static void prepareMobileMode(Context ctx)', OVERLAY)
        self.assertIn('public static void prepareSignIn(Context ctx)', OVERLAY)
        self.assertIn('public static boolean hasActivePlace()', OVERLAY)
        self.assertIn('if (!MobileOverlay.isSigningIn())', home)
        self.assertIn('action("Return to Studio", 0, v -> returnToStudio());', home)
        self.assertIn('if (wasInstalling && installed && running && !openedForSignIn)', home)
        self.assertIn('MobileOverlay.prepareMobileMode(this);', home)

    def test_phone_scroll_guard_reattached_and_play_device_uses_retry_and_display(self):
        scale_widget = TOUCH[TOUCH.index('local function scaleWidget('):TOUCH.index('local function showWidget(')]
        reparent = scale_widget.index('u.Parent = g', scale_widget.index('u.Parent = nil'))
        self.assertIn('guardScrollCanvas(g, u)', scale_widget[reparent:])
        play_fn = TOUCH[TOUCH.index('function play(area)'):TOUCH.index('local ok, err = pcall(function() (game:GetService("StudioTestService")')]
        self.assertIn('isTabletDisplay(rawScale)', play_fn)
        self.assertIn('setDeviceWithRetry(sim, name)', play_fn)
        editor_fn = TOUCH[TOUCH.index('function enableEditorTouch()'):TOUCH.index('function play(area)')]
        self.assertIn('isTabletDisplay(rawScale)', editor_fn)
        self.assertIn('setDeviceWithRetry(sim, name)', editor_fn)

    def test_tablet_tool_switch_and_pane_panel_fixes(self):
        on_tool = OVERLAY[OVERLAY.index('private static void onTool('):OVERLAY.index('private static void clearSharedSlotPeer(')]
        self.assertIn('fromSettings = settingsFront();', on_tool)
        self.assertIn('switchedScript = switchOffScriptTab(activity);', on_tool)
        self.assertIn('boolean returningToView = fromPanel || fromSettings || switchedScript;', on_tool)
        self.assertIn('if (switchedScript) {', on_tool)

        sync_start = OVERLAY.index('private static void syncCombinedFlag()')
        sync_combined = OVERLAY[sync_start:OVERLAY.index('private static void splitPanels(', sync_start)]
        self.assertIn('openPanels.contains("terrain") && themeActivity != null && wideBars(themeActivity)', sync_combined)

        wait_panel = OVERLAY[OVERLAY.index('private static boolean waitPanel('):OVERLAY.index('private static void ribbonCell(')]
        self.assertIn('"toolbox".equals(tab) || "comments".equals(tab)', wait_panel)

        open_panel = OVERLAY[OVERLAY.index('private static void openStudioPanel('):OVERLAY.index('private static void openAssistant()')]
        self.assertIn('"comments".equals(tab) && themeActivity != null && wideTablet(themeActivity)', open_panel)

        split_drag = OVERLAY[OVERLAY.index('private static void splitDrag('):OVERLAY.index('private static int panelPlace(')]
        self.assertIn('if (up) splitDragging = false;', split_drag)
        pane_start = OVERLAY.index('private static void paneSplitDrag(')
        pane_split_drag = OVERLAY[pane_start:OVERLAY.index('private static void applyPaneRegion(', pane_start)]
        self.assertIn('if (up) paneSplitDragging = false;', pane_split_drag)

    def test_live_settheme_handles_desktop_mode_abort_and_live_wine_guard(self):
        menu_c = (ROOT / 'tools/studiowin/studiomenu.c').read_text()
        theme_java = (ROOT / 'studio/src/main/java/player/studiodroid/ui/StudioTheme.java').read_text()
        pre_start = menu_c.index('static LRESULT CALLBACK on_window_pre')
        post_start = menu_c.index('static LRESULT CALLBACK on_window(', pre_start)
        pre_hook = menu_c[pre_start:post_start]
        self.assertIn('int silent = is_silent_settings(m->hwnd) || is_silent_filedialog(m->hwnd);', pre_hook)
        self.assertIn('int audience = !silent && hide_menus && manage_audience(m->hwnd);', pre_hook)
        post_hook = menu_c[post_start:menu_c.index('static int is_popup(', post_start)]
        self.assertIn('int silent = is_silent_settings(m->hwnd) || is_silent_filedialog(m->hwnd);', post_hook)
        settheme = menu_c[menu_c.index('} else if (!strncmp(cmd, "settheme ", 9)) {'):menu_c.index('emit("{}\\n");', menu_c.index('} else if (!strncmp(cmd, "settheme ", 9)) {'))]
        self.assertIn('int abort_only = !strcmp(want, "abort");', settheme)
        self.assertIn('PluginMenus.ask("settheme abort");', theme_java)
        self.assertIn('if (!studioResponded && !RuntimeService.studioRunning() && !RuntimeService.studioStarting())', theme_java)

    def test_fill_checks_dockwindow_qclass_before_moving_or_opening_file_dialog(self):
        fill_src = (ROOT / 'studio/src/main/assets/scripts/fill.py').read_text()
        block = fill_src[fill_src.index('other = dialog_window(tree, main)'):fill_src.index('if dlg:\n                return')]
        read_idx = block.index('DIALOG.read(other, main.name)')
        dock_idx = block.index("info.get('qclass') == 'Qtitan::DockWindow'")
        move_idx = block.index('move_dialog(other,')
        file_idx = block.index('file_window_opened(other)')
        self.assertLess(read_idx, dock_idx)
        self.assertLess(dock_idx, move_idx)
        self.assertLess(dock_idx, file_idx)
        self.assertIn('PANEL_IDS.add(other.id)', block)

    def test_emulator_qa_fixes_terrain_comments_sliver_and_studiotheme(self):
        # 1. studiomenu.c pulls windows back from OFF_SCREEN/AWAY_X in both tool size and tool show.
        menu_c = (ROOT / 'tools/studiowin/studiomenu.c').read_text()
        self.assertIn('cur.left <= OFF_SCREEN / 2 || cur.left >= AWAY_X - 100', menu_c)
        self.assertIn('shown_at.left <= OFF_SCREEN / 2 || shown_at.left >= AWAY_X - 100', menu_c)

        # 2. MobileOverlay hides parked combined Explorer|Properties when stripX shifts,
        #    parks dock panels on first open on both phones and tablets, reopens the active dock
        #    panel (not hardcoded output), and rejects off-screen rects (< -100).
        self.assertIn('lastStripX > 0 && toolSize[2] != lastStripX', OVERLAY)
        self.assertIn('String cmd = !dockSeen.contains(name) ? "tool park " : "tool size ";', OVERLAY)
        self.assertIn('reopenStudioPanel(panel);', OVERLAY)
        self.assertIn('rect.optInt(0) >= -100', OVERLAY)

        # 3. studiotheme.py in webstudio.tgz parses Luau type-cast annotations (`nil :: string?`).
        import importlib.util, tarfile, tempfile
        tgz = ROOT / 'studio/src/main/assets/webstudio.tgz'
        with tempfile.TemporaryDirectory() as tmp:
            with tarfile.open(tgz, 'r:gz') as tf:
                tf.extractall(tmp)
            st = pathlib.Path(tmp) / 'studiotheme.py'
            sample = pathlib.Path(tmp) / 'Dark.lua'
            sample.write_text('return function(scale) return { Color = { Surface = { BackgroundImage = nil :: string?, A = { Color3 = Color3.fromRGB(1, 2, 3), Transparency = 0 } } } } end\n')
            import sys
            sys.path.insert(0, tmp)
            try:
                spec = importlib.util.spec_from_file_location('studiotheme_check', st)
                mod = importlib.util.module_from_spec(spec)
                spec.loader.exec_module(mod)
                parsed = mod.parse_theme(sample)
                self.assertEqual(parsed['Color']['Surface']['A']['Color3'], ('rgb', 1, 2, 3))
            finally:
                sys.path.remove(tmp)


class AccountSwitchTests(unittest.TestCase):
    def test_account_changes_require_a_closed_session(self):
        java = ROOT / 'studio/src/main/java/player/studiodroid'
        places = (java / 'places/PlacesActivity.java').read_text()
        self.assertIn('RuntimeService.studioRunning() ? "" : run("switch"', places)
        add = places[places.index('private void addAccount()'):places.index('run("addaccount")')]
        self.assertIn('if (RuntimeService.studioRunning())', add)
        self.assertIn('return;', add[add.index('closeStudioAndWait();'):])

    def test_place_switch_and_ordinary_close_preserve_live_sessions(self):
        runtime = ROOT / 'studio/src/main/java/player/studiodroid/runtime'
        service = (runtime / 'RuntimeService.java').read_text()
        opening = service[service.index('private void open('):service.index('private void closeStudio(')]
        self.assertIn('RuntimeService.ACTION_OPEN', (runtime / 'LinkActivity.java').read_text())
        self.assertNotIn('stopSession(', opening)
        # Opening another place and restarting in desktop mode share one close; still open, neither goes on.
        self.assertIn('return false;', opening[opening.index('if (!running.waitFor'):opening.index('studio = null')])
        self.assertEqual(opening.count('if (!closedForAnother()) {'), 2)
        for after in opening.split('if (!closedForAnother()) {')[1:]:
            self.assertIn('return;', after[:after.index('startStudio(')])
        close = service[service.index('private void closeStudio('):service.index('private void stopSession(')]
        self.assertIn('stopSession(running)', close[close.index('if (immediate)'):close.index('} else')])
        normal = close[close.index('} else'):close.index('studio = null')]
        self.assertNotIn('stopSession(', normal)
        self.assertIn('return;', normal[:normal.index('catch')])
        for path in (opening, normal):
            self.assertIn('!running.waitFor(askToClose() ? 35 : 3,', path)


if __name__ == '__main__':
    unittest.main()

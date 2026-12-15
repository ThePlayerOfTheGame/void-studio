"""Explorer, Properties and Output open by default; Explorer and Properties combined by dropping one tab on the other's
panel, Studio's split (Explorer over Properties) with its drop preview (2026-11-21)."""
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
OVERLAY = (ROOT / 'studio/src/main/java/player/studiodroid/overlay/MobileOverlay.java').read_text()
PREVIEW = (ROOT / 'studio/src/main/java/player/studiodroid/overlay/DockPreview.java').read_text()
FILL = (ROOT / 'studio/src/main/assets/scripts/fill.py').read_text()
MENU = (ROOT / 'tools/studiowin/studiomenu.c').read_text()


class DefaultPanelsTests(unittest.TestCase):
    def test_explorer_properties_output_open_as_a_place_opens(self):
        begin = OVERLAY[OVERLAY.index('public static void beginPlace()'):]
        begin = begin[:begin.index('\n    }\n')]
        for tab in ('explorer', 'properties', 'output'):
            self.assertIn('openPanels.add("%s");' % tab, begin)
        self.assertIn('chromeTab = "view";', begin)   # the 3D view stays in front


class CombineTests(unittest.TestCase):
    def test_tab_dropped_on_the_other_panel_combines(self):
        self.assertIn('if (dockDragOver(activity, v, e.getRawY())) return true;', OVERLAY)
        self.assertIn('dockDrop = "combine";', OVERLAY)
        self.assertIn('dockDrop = "split";', OVERLAY)
        # Explorer always on top, Properties under it.
        self.assertIn('if ("properties".equals(dragged)) dockPreview.show(x0, middle, x1, y1, false, scale);', OVERLAY)
        self.assertIn('"tool combine "', OVERLAY)
        self.assertIn('panelName("explorer") + "|" + panelName("properties")', OVERLAY)

    def test_combined_window_is_the_rooms_shape(self):
        self.assertIn('int ideal = Math.round(got.optInt(2) * roomShape), off = ideal - got.optInt(3);', OVERLAY)

    def test_fill_leaves_combined_panels_to_the_app(self):
        self.assertIn("COMBINED_FILE = '/tmp/studio-droid-combined'", FILL)
        self.assertIn('if name in combined_panels():', FILL)
        self.assertIn('COMBINED_FILE = "studio-droid-combined"', OVERLAY)

    def test_landscape_first_explorer_size_registers_its_frame(self):
        body = MENU.split('} else if (!strcmp(op, "size"))', 1)[1].split('} else if (!strcmp(op, "split"))', 1)[0]
        self.assertIn('slot < 0 && placed && !strcmp(name, "Explorer")', body)
        self.assertIn('single_dock(panels, count, panel, top)', body)
        self.assertIn('frame_off[slot].x = cur.left - x', body)
        self.assertIn('frame_off[slot].y = cur.top - y', body)

    def test_park_resizes_only_independent_floating_windows_in_place(self):
        body = MENU.split('} else if (!strcmp(op, "park") && app_shown(panel) && hwnd', 1)[1].split('} else if', 1)[0]
        self.assertIn('own != main_widget', body)
        self.assertIn('single_dock(panels, count, panel, own)', body)
        self.assertIn('qt_window_of(other) == own', MENU)
        self.assertIn('away ? wnd_away.left - frame_off[slot].x : x', body)
        self.assertIn('qt_set_geometry(own, rect)', body)
        self.assertIn('made_size[slot][0] = w', body)
        self.assertNotIn('qtn_add_window', body)
        self.assertNotIn('qtn_set_float', body)

    def test_dll_docks_with_qtitan_and_splits_back(self):
        self.assertIn('?insertDockPanel@DockPanelManager@Qtitan@@QEAAXPEAVDockWidgetPanel@2@W4DockPanelArea@2@PEAVDockPanelBase@2@@Z', MENU)
        self.assertIn('qtn_insert_panel(manager, lower, 8 /* Qtitan::BottomDockPanelArea */, panel);', MENU)
        self.assertIn('!strcmp(op, "split")', MENU)
        # Back from where "tool hide" moved it (Win32 only).
        self.assertIn('SetWindowPos(placed, HWND_TOP, x + frame_off[top_slot].x', MENU)

    def test_closing_one_splits_them(self):
        self.assertIn('boolean wasCombined = pairTab(tab) && combinedShown(activity);', OVERLAY)
        self.assertIn('if (wasCombined) splitPanels(activity);', OVERLAY)


class SplitHandleTests(unittest.TestCase):
    def test_properties_title_bar_hidden_and_both_rects_reported(self):
        self.assertIn('if (lower_bar && qt_hide) qt_hide(lower_bar);', MENU)
        self.assertIn('\\"top\\":[%d,%d,%d,%d],', MENU)

    def test_handle_drags_studios_splitter_without_separate_button(self):
        handle = (ROOT / 'studio/src/main/java/player/studiodroid/overlay/SplitHandle.java').read_text()
        self.assertNotIn('separate()', handle)
        self.assertIn('PluginMenus.ask("tool splitpos " + targetY + " " + pairNames);', OVERLAY)
        self.assertIn('Qtitan::DockPanelSplitter', MENU)
        self.assertIn('private static float splitPoint(int[] top, int[] bottom)', OVERLAY)
        self.assertIn('view.screenToView(crop[0], splitY, mapped)', OVERLAY)
        self.assertIn('separatedByGroupDrag', OVERLAY)

    def test_window_asked_again_after_separating(self):
        self.assertIn('for (long delay : new long[] {400, 1500})', OVERLAY)
        self.assertIn('TOOL_WINDOWS.execute(() -> {\n                    PluginMenus.ask("tool split "', OVERLAY)


class PreviewTests(unittest.TestCase):
    def test_studios_measured_preview(self):
        self.assertIn('BAND = 5f, TAB_W = 85f, TAB_H = 18f', PREVIEW)
        self.assertIn('OUTLINE = 0xFF989898, FILL = 0xFF0F1013', PREVIEW)


class OutputViewportGroupAndTabOutlineTests(unittest.TestCase):
    def test_output_recovers_a_missing_window_without_reopening_other_tools(self):
        # A cached park can return ok=true, visible=false, rect=null indefinitely.
        request = OVERLAY[OVERLAY.index('private static org.json.JSONArray dockRect('):OVERLAY.index('private static void syncOutputDock(')]
        self.assertIn('"Output".equals(name) && r != null && r.has("visible")', request)
        self.assertIn('!r.optBoolean("visible") || r.optJSONArray("rect") == null', request)
        self.assertLess(request.index('key.equals(outputWanted)'), request.index('PluginMenus.ask("tool show " + args)'))
        self.assertIn('dockRect(key, cmd, bounds + askH, name)', OVERLAY)
        self.assertIn('dockRect(key, "tool size ", bounds + next, name)', OVERLAY)

    def test_portrait_output_borrows_only_an_unused_second_column(self):
        sync = OVERLAY[OVERLAY.index('private static void syncOutputDock('):OVERLAY.index('private static int[] outputSrcCrop(')]
        self.assertIn('!Runtime.isTablet(activity) && !wideBars(activity) && rows == 2', sync)
        self.assertIn('!openPanels.contains("comments") && !openPanels.contains("animation")', sync)
        self.assertIn('spanPhone ? slotW * 2 : slotW', sync)
        self.assertIn('Math.min(maxOutW, Math.round(outArea.width() / (density * 0.98f)))', sync)

    def test_output_can_be_grouped_under_viewport_in_edit_and_play(self):
        self.assertIn('"outputGrouped"', OVERLAY)
        self.assertIn('"outputDockFrac"', OVERLAY)
        self.assertIn('dockDrop = "output_dock";', OVERLAY)
        self.assertIn('dockDrop = "output_split";', OVERLAY)
        self.assertIn('separatedOutputDrag', OVERLAY)
        self.assertIn('outputHandle = new SplitHandle(activity);', OVERLAY)
        self.assertIn('syncCombinedFlag()', OVERLAY)
        # Works in Play mode too: outputDockedView allows playReady/playStarting, onPlay subtracts docked Output
        # height so the simulated phone fits above Output, and StudioInput checks outputInput before playTouch.
        body = OVERLAY[OVERLAY.index('private static boolean outputDockedView'):][:350]
        self.assertIn('playReady', body)
        play_body = OVERLAY[OVERLAY.index('private static void onPlay'):][:1800]
        self.assertIn('outputDockHeight(activity, playArea)', play_body)
        inp = (ROOT / 'studio/src/main/java/player/studiodroid/input/StudioInput.java').read_text()
        self.assertLess(inp.index('MobileOverlay.outputInputAt('), inp.index('playTouch(event, view, action);'))

    def test_grouped_tabs_wrap_full_blue_outline_around_group(self):
        self.assertIn('private static void applyTabLook(MainActivity activity, View tab, boolean active, int groupPos)', OVERLAY)
        self.assertIn('private static String tabGroupOf(MainActivity activity, String tag)', OVERLAY)
        self.assertIn('keepAdjacent(tabs, "doctab:place", "doctab:panel:output");', OVERLAY)
        self.assertIn('keepAdjacent(tabs, "doctab:panel:explorer", "doctab:panel:properties");', OVERLAY)
        # First tab wraps blue on left/top/bottom; last tab wraps blue on top/right/bottom.
        look = OVERLAY[OVERLAY.index('private static void applyTabLook'):][:1200]
        self.assertIn('int left = groupPos == 1 ? b : 0;', look)
        self.assertIn('look.setLayerInset(1, 0, b, b, b);', look)
        # Landscape side pane applies the same grouped outline when both Explorer and Properties are in the pane.
        self.assertIn('if (showingPair && pairTab(panel)) applyTabLook(activity, tab, activeTab, "explorer".equals(panel) ? 1 : 2);', OVERLAY)

    def test_home_and_plugins_tabs_are_enabled_in_play_client(self):
        self.assertIn('ribbonTabViews[i].setAlpha(playStarting && !playReady ? C_DISABLED : 1f);', OVERLAY)
        body = OVERLAY[OVERLAY.index('private static void onRibbonTab'):][:1400]
        self.assertIn('if (playReady && chromeClient)', body)
        self.assertIn('playBarsShown = true;', body)
        self.assertIn('sendCommand(activity, "showui");', body)
        self.assertIn('sendCommand(activity, "hideui");', body)
        self.assertIn('updateTabStrip(activity);', body)

    def test_play_client_ribbon_and_output_resize_simulated_viewport(self):
        inset = OVERLAY[OVERLAY.index('private static void applyToolsInset'):][:1600]
        self.assertIn('int ribbonH = ribbonShown() ? dp(activity, TOOLS_DP) : 0;', inset)
        self.assertIn('int toolsInset = ribbonH + (clientTest && ribbonShown() && playTabs() && !railsShown(activity) ? dp(activity, STRIP_DP) : 0);', inset)
        self.assertIn('int wantTop = dp(activity, TOP_DP + nameDp()) + ribbonH;', inset)
        ptop = OVERLAY[OVERLAY.index('private static int pictureTop'):][:200]
        self.assertIn('(ribbonShown() ? dp(activity, TOOLS_DP) : 0)', ptop)
        lua = (ROOT / 'studio/src/main/assets/scripts/StudioDroidTouch.luau').read_text()
        self.assertIn('local forPlay = testing', lua)
        self.assertIn('if testing then\n\t\t\t\t\t\tif area then enableEditorTouch() end', lua)

    def test_output_buttons_and_menus_work_in_offline_play_and_combined_panels_persist(self):
        # StudioInput routes docked Output touches before `!enabled || crop == null` (Offline Play has ready=false).
        inp = (ROOT / 'studio/src/main/java/player/studiodroid/input/StudioInput.java').read_text()
        on_touch = inp[inp.index('public boolean onTouch('):][:4800]
        self.assertLess(on_touch.index('MobileOverlay.outputInputAt('), on_touch.index('if (!enabled || crop == null) return false;'))
        # outputHandle sits above Output's toolbar (`top - h`: the band's tab row, else Output's top), never
        # swallowing button taps.
        handle = OVERLAY[OVERLAY.index('private static void updateOutputHandle'):][:2600]
        self.assertIn('int top = tabsAt != null ? tabsAt.top : dst.top;', handle)
        self.assertIn('lp.topMargin = viewAt[1] - base[1] + top - h;', handle)
        # Qt popup menus (All Messages, All Contexts, ...) are watched during Play and mapped through outputInputForSource.
        watch = OVERLAY[OVERLAY.index('static boolean watchMenus('):][:200]
        self.assertIn('(uiReady || playReady)', watch)
        pm = (ROOT / 'studio/src/main/java/player/studiodroid/overlay/PluginMenus.java').read_text()
        self.assertIn('MobileOverlay.outputInputForSource(x, y), MobileOverlay.paneInput()', pm)
        # Explorer and Properties remain combined in Play mode too.
        sync = OVERLAY.split('private static void syncToolWindow', 1)[1].split('\n    }', 1)[0]
        self.assertIn('combinedShown(activity) && !(playStarting && !playReady)', sync)
        split = OVERLAY[OVERLAY.index('private static void updateSplitHandle'):][:800]
        self.assertIn('!(playStarting && !playReady)', split)

    def test_widget_action_menus_and_stay_open_checkbox_dropdowns(self):
        # studiomenu.c reads QWidgetAction embedded widgets (Output's All Messages / All Contexts / ... menus),
        # translates off-screen click coordinates independently of window state, and hides lower_bar before repaint.
        self.assertIn('?defaultWidget@QWidgetAction@@QEBAPEAVQWidget@@XZ', MENU)
        self.assertIn('inspect_widget_item(w, &wname, &wcheckable, &wchecked, &wenabled);', MENU)
        self.assertIn('if (from_widget) emit(",\\"widget\\":true");', MENU)
        post = MENU[MENU.index('static void post_click('):][:700]
        self.assertLess(post.index('if (x <= OFF_SCREEN / 2) x -= OFF_SCREEN;'), post.index('GetWindowRect(hwnd, &r)'))
        combine = MENU[MENU.index('if (!strcmp(op, "combine"))'):][:5000]
        self.assertLess(combine.index('if (lower_bar && qt_hide) qt_hide(lower_bar);'),
                        combine.index('RedrawWindow(combined,'))
        # PluginMenus resets lastMenuHwnd when closed (persistent QMenus reuse HWND) and refreshes stay-open menus.
        pm = (ROOT / 'studio/src/main/java/player/studiodroid/overlay/PluginMenus.java').read_text()
        wc = pm[pm.index('private static void waitClosed()'):][:500]
        self.assertIn('if (menus().length() == 0) lastMenuHwnd = 0;', wc)
        self.assertIn('private static void populateMenuRows(', pm)
        self.assertIn('(pick.has("checked") || pick.optBoolean("widget"))', pm)
        self.assertIn('!PluginMenus.showing()', OVERLAY)
        # Docked Output lifts above the IME when Filter... opened the keyboard.
        pane = OVERLAY[OVERLAY.index('private static void applyPaneRegion('):][:900]
        self.assertIn('if (StudioInput.lastTapWasOutput())', pane)

    def test_lavapipe_queue_and_query_pool_serialization_guard(self):
        # studiomenu.c hooks winevulkan.dll's __wine_unix_call_dispatcher on lavapipe to serialize
        # queue submits against unsynchronized query-pool / pipeline-destroy calls into device->queue.ctx.
        for name in ('vkQueueSubmit', 'vkQueueSubmit2', 'vkQueuePresentKHR', 'vkQueueWaitIdle',
                     'vkDeviceWaitIdle', 'vkResetQueryPool', 'vkDestroyQueryPool',
                     'vkGetQueryPoolResults', 'vkDestroyPipeline'):
            self.assertIn(f'"{name}"', MENU)
        self.assertIn('InterlockedExchangePointer((volatile PVOID *)common_slot, (void *)lvp_sync_dispatcher);', MENU)
        self.assertIn('if (!strcmp(cmd, "lvpsync"))', MENU)
        env = (ROOT / 'studio/src/main/assets/scripts/env.sh').read_text()
        self.assertIn('SD_LVP_SYNC=${SD_LVP_SYNC:-1}', env)
        # Transient tool size failure keeps the last valid outputSrc instead of blanking Output black.
        sync = OVERLAY.split('private static void syncOutputDock(', 1)[1].split('\n    }', 1)[0]
        self.assertLess(sync.index('if (rect == null)'), sync.index('outputSrc = rect;'))


if __name__ == '__main__':
    unittest.main()

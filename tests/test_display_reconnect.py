"""Regression tests for X11 display connection handoff and reconnect loop prevention."""
from pathlib import Path
import unittest

ROOT = Path(__file__).resolve().parents[1]
CMD_ENTRY = ROOT / 'lorie/src/main/java/com/termux/x11/CmdEntryPoint.java'
MAIN_ACTIVITY = ROOT / 'lorie/src/main/java/com/termux/x11/MainActivity.java'
ACTIVITY_CPP = ROOT / 'lorie/src/main/cpp/lorie/activity.cpp'
MOBILE_OVERLAY = ROOT / 'studio/src/main/java/player/studiodroid/overlay/MobileOverlay.java'
HOME_ACTIVITY = ROOT / 'studio/src/main/java/player/studiodroid/home/HomeActivity.java'


class DisplayReconnectTests(unittest.TestCase):
    def test_cmd_entry_point_uses_foreground_broadcast_queue(self):
        src = CMD_ENTRY.read_text(encoding='utf-8')
        self.assertIn('intent.addFlags(Intent.FLAG_RECEIVER_FOREGROUND);', src)
        self.assertIn('intent.addFlags(0x00400000 /* FLAG_RECEIVER_FROM_SHELL */);', src)

    def test_request_connection_handles_immediate_loopback_connect(self):
        src = ACTIVITY_CPP.read_text(encoding='utf-8')
        self.assertIn('if (r == 0 || (r < 0 && errno == EINPROGRESS))', src)

    def test_main_activity_keeps_waiting_while_server_alive_and_preserves_binder(self):
        src = MAIN_ACTIVITY.read_text(encoding='utf-8')
        self.assertIn('public static java.util.function.BooleanSupplier serverAliveHook;', src)
        self.assertIn('if (serverAliveHook != null && serverAliveHook.getAsBoolean()) {', src)
        self.assertIn('private void preservePendingConnection()', src)
        self.assertIn('app.pendingConnections.putIfAbsent(tag, binder);', src)

    def test_mobile_overlay_wires_server_alive_hook(self):
        src = MOBILE_OVERLAY.read_text(encoding='utf-8')
        self.assertIn('MainActivity.serverAliveHook = () -> XServerService.isServerAlive()', src)
        self.assertIn('RuntimeService.studioRunning()', src)
        self.assertIn('RuntimeService.placePending()', src)

    def test_home_replaces_more_menu_with_repair_void(self):
        src = HOME_ACTIVITY.read_text(encoding='utf-8')
        self.assertNotIn('showMoreMenu', src)
        self.assertIn('new String[] {"Terminal", "Close Studio", "Repair Void"}', src)
        self.assertIn('new String[] {"Desktop mode", "Terminal", "Repair Void"}', src)

    def test_closing_combined_explorer_or_properties_keeps_peer_open(self):
        src = MOBILE_OVERLAY.read_text(encoding='utf-8')
        body = src[src.index('private static void closePanelTab('):][:5200]
        self.assertIn('boolean wasCombined = pairTab(tab) && combinedShown(activity);', body)
        self.assertIn('String survivingPeer = pairTab(tab) ? ("explorer".equals(tab) ? "properties" : "explorer") : null;', body)
        self.assertIn('selectTab(activity, survivingPeer);', body)

    def test_split_panels_and_docked_output_default_on(self):
        src = MOBILE_OVERLAY.read_text(encoding='utf-8')
        self.assertIn('.getBoolean("panelsCombined", true)', src)
        self.assertIn('.getBoolean("outputGrouped", true)', src)

    def test_output_selection_opens_android_copy_paste_action_mode(self):
        inp = (ROOT / 'studio/src/main/java/player/studiodroid/input/StudioInput.java').read_text(encoding='utf-8')
        self.assertIn('ActionMode.TYPE_FLOATING', inp)
        self.assertIn('android.R.id.copy', inp)
        self.assertIn('android.R.id.paste', inp)
        self.assertIn('android.R.id.selectAll', inp)
        self.assertIn('showTextActionMode(activity, view, scriptDownX, scriptDownY, event.getX(), event.getY())', inp)
        self.assertIn('if (controls.dismissOutputMenu()) return true;', MOBILE_OVERLAY.read_text(encoding='utf-8'))

    def test_script_editor_has_the_cut_copy_paste_menu_too(self):
        inp = (ROOT / 'studio/src/main/java/player/studiodroid/input/StudioInput.java').read_text(encoding='utf-8')
        self.assertIn('showMenuAtCaret(activity, view, event.getX(), event.getY());', inp)
        self.assertIn('PluginMenus.ask("caret "', inp)
        self.assertIn('android.R.id.cut', inp)

    def test_unanswered_rest_request_is_sent_again(self):
        # Studio can carry it out after the app gave up on it: with nothing sent after, it never drew again.
        idle = MOBILE_OVERLAY.with_name('StudioIdle.java').read_text(encoding='utf-8')
        self.assertIn('unsure = answer == null || !answer.optBoolean("ok");', idle)
        self.assertIn('if (sending || (!unsure && sent != null', idle)
        self.assertIn('if (!edit && front && !unsure && !Boolean.TRUE.equals(sent)) return;', idle)

    def test_docked_output_preserves_toolbar_and_bottom_lines_when_short(self):
        src = MOBILE_OVERLAY.read_text(encoding='utf-8')
        self.assertIn('int minOut = dp(activity, 130);', src)
        self.assertIn('int minH = "output".equals(panel) ? 140 : 160;', src)
        self.assertIn('int bodySrcY = rawSrc[1] + rawSrc[3] - bodySrcH;', src)


if __name__ == '__main__':
    unittest.main()

"""Studio's own Beta Features window, dock loading indicator, and landscape-to-portrait recovery."""
import importlib.util
import pathlib
import sys
import tempfile
import types
import unittest
from unittest.mock import MagicMock, patch

ROOT = pathlib.Path(__file__).resolve().parents[1]
JAVA = ROOT / 'studio/src/main/java/player/studiodroid/overlay'
OVERLAY = (JAVA / 'MobileOverlay.java').read_text()
TAPS = (JAVA / 'DialogTaps.java').read_text()
MENU_C = (ROOT / 'tools/studiowin/studiomenu.c').read_text()

spec = importlib.util.spec_from_file_location('beta_fill', ROOT / 'studio/src/main/assets/scripts/fill.py')
fill = importlib.util.module_from_spec(spec)
with patch.dict(sys.modules, {'xlib': types.ModuleType('xlib')}):
    spec.loader.exec_module(fill)
    import studiodialogs  # noqa: E402  (fill.py's sibling module, found on the path it adds)


def window(id, w=900, h=700):
    return types.SimpleNamespace(id=id, w=w, h=h, x=0, y=0, name='Beta Features', depth=1, viewable=True)


class BetaFeaturesWindowTests(unittest.TestCase):
    def test_app_draws_no_screen_of_its_own_over_studios_window(self):
        self.assertFalse((JAVA / 'BetaFeaturesTab.java').exists())
        self.assertNotIn('BetaFeaturesTab', OVERLAY)
        self.assertNotIn('"betalist"', MENU_C)

    def test_auto_enable_switch_keeps_its_shape(self):
        # 40 x 24 scaled with the 12 px text, in the switch's own sheet: it outranks the dialog's QPushButton rule.
        body = MENU_C[MENU_C.index('static void fonts_everywhere('):MENU_C.index('static void emit_color_layout(')]
        self.assertIn('strstr(old, "/Toggle/toggle_")', body)
        self.assertIn('px * 40 / 12, px * 40 / 12, px * 2, px * 2', body)

    def test_a_drag_stays_with_the_list_it_began_on(self):
        self.assertIn('float[] from = toX(view, downX, downY);\n                    if (from == null) break;', TAPS)
        self.assertIn('scrollBy(from[0], from[1], dy);', TAPS)

    def test_row_ticks_fit_their_cell(self):
        # Studio's own sheet indents them 14 px in a 33 px cell: the phone's 29 px box was cut off.
        body = MENU_C[MENU_C.index('static void fonts_everywhere('):MENU_C.index('static void emit_color_layout(')]
        self.assertIn('strstr(old, "* {margin-left: 14px;}")', body)
        self.assertIn('int box = px < 31 ? px : 31;', body)
        self.assertIn('(33 - box) / 2, box, box);', body)

    def test_a_settings_tab_coasts_after_a_flick(self):   # Beta Features, Studio Settings...
        self.assertIn('DialogTaps.show(regions, tab);', OVERLAY)
        self.assertIn('path.fling(', TAPS)
        self.assertIn('else if (r.optInt("moved") == 0) coasting = null;', TAPS)
        # A finger put down to stop it is not a tap on a checkbox.
        self.assertIn('if (moved || stoppedCoast) break;', TAPS)


class ClosedAndReopenedTabTests(unittest.TestCase):
    def unmapped(self, answer, tabs):
        screen = MagicMock()
        with patch.dict(fill.SETTINGS, {'id': 7, 'hwnd': 100, 'check': 0.0}), \
                patch.object(fill.DIALOG, 'tabs', tabs), patch.object(fill.MENUS, 'ask', return_value=answer), \
                patch.object(fill, 'display', return_value=screen):
            fill.close_hidden_tab([window(7)])
        return screen.unmap.call_args_list

    def test_a_tab_window_studio_closed_is_taken_off_the_screen(self):
        self.assertEqual([c.args for c in self.unmapped({'shown': False}, {7: 'Beta Features'})], [(7,)])

    def test_an_open_or_unanswered_one_is_left(self):
        self.assertEqual(self.unmapped({'shown': True}, {7: 'Beta Features'}), [])
        self.assertEqual(self.unmapped(None, {7: 'Beta Features'}), [])   # Studio busy: no answer is not "closed"
        self.assertEqual(self.unmapped({'shown': False}, {}), [])         # not a File menu tab (Studio Settings)


class CloseSettingsWindowTests(unittest.TestCase):
    def close(self, shown, clicks=0):
        sent = []
        def ask(command, *args):
            sent.append(command)
            if command.startswith('closewin'):
                return {'ok': True}
            if command.startswith('shown'):
                return shown
            return {}
        screen = MagicMock()
        with patch.dict(fill.SETTINGS, {'id': 7, 'hwnd': 100, 'kind': 'assistant', 'closing': None}), \
                patch.object(fill, 'settings_front', return_value=window(7)), \
                patch.object(fill, 'clear_command'), patch.object(fill.MENUS, 'ask', side_effect=ask), \
                patch.object(fill, 'display', return_value=screen), patch.object(fill.time, 'sleep'):
            fill.settings_command('settings close', [])
        return sent, screen.unmap.call_args_list

    def test_close_waits_for_the_new_crop_before_restoring_the_editor(self):
        # The old viewport coordinates still sample the Settings window on the shared X screen.
        close = OVERLAY[OVERLAY.index('private static void closeSettings('):OVERLAY.index('private static void frontSettings(')]
        self.assertLess(close.index('CloseBackdrop.holdTab('), close.index('settingsCommand(activity, "settings close")'))
        self.assertNotIn('settingsShown = settingsWaiting = settingsAway = false', close)
        self.assertIn('handler.postAtTime(', close)  # a rejected close may produce no new crop
        gate = OVERLAY[OVERLAY.index('if (settingsClosingUntil != 0) {'):OVERLAY.index('boolean wasFront = settingsFront()')]
        self.assertIn('settingsOver && dialogCrop != null', gate)  # Discard still takes over
        self.assertIn('crop != null && !settingsBehind && !waiting', gate)
        self.assertLess(gate.index('return;'), gate.index('CloseBackdrop.releaseTab(handler)'))

    def test_a_closed_assistant_settings_window_is_unmapped(self):
        # Wine hides it in Win32 (WM_CLOSE) but leaves its X window mapped: the closed tab showed its empty page.
        sent, unmapped = self.close({'shown': False})
        self.assertIn('closewin 100', sent)
        self.assertEqual([c.args for c in unmapped], [(7,)])

    def test_command_arriving_during_close_is_preserved(self):
        def ask(cmd, *args):
            if cmd.startswith('shown '):
                self.assertEqual(fill.read_command(), '')
                fill.write_command('stop')
                return {'shown': False}
            return {'ok': True}

        with tempfile.TemporaryDirectory() as tmp, patch.dict(fill.read_command.__globals__, COMMAND=tmp + '/cmd'), \
                patch.dict(fill.SETTINGS, id=7, hwnd=100, kind='assistant'), patch.object(fill, 'display'), \
                patch.object(fill, 'settings_front', return_value=window(7)), patch.object(fill.DIALOG, 'info', None), \
                patch.object(fill.MENUS, 'ask', side_effect=ask):
            fill.write_command('settings close')
            fill.handle_command([])
            self.assertEqual(fill.read_command(), 'stop')

    def test_a_window_still_up_is_not_unmapped(self):
        with patch.object(fill.time, 'monotonic', side_effect=[0.0, 0.0, 2.0]):
            sent, unmapped = self.close({'shown': True})
        self.assertIn('closewin 100', sent)
        self.assertEqual(unmapped, [])

    def test_a_reopened_tab_window_is_fitted_again(self):
        def ask(command, *args):
            if command.startswith('dialogscale '):
                return {'ok': False, 'seen': True}
            if command.startswith('dialog '):
                return {'hwnd': 100, 'title': 'Beta Features', 'text': [], 'buttons': [{'name': 'Save'}], 'checks': []}
            return {'ok': True}
        menus = MagicMock()
        menus.ask.side_effect = ask
        mirror = studiodialogs.DialogMirror(menus, screen=lambda: (2128, 1300), room=lambda: (1786, 884, 29))
        mirror.tabs[7] = 'Beta Features'
        mirror.read(window(7))
        mirror.thread.join(5)
        self.assertIn('tabfit 100 29 1786 884', [c.args[0] for c in menus.ask.call_args_list])


class SlowWindowTests(unittest.TestCase):
    """The File menu's window can take Studio many seconds to build, the first time most of all."""
    def asked(self, **state):
        return patch.dict(fill.SETTINGS, {'id': None, 'asked': 1000.0, 'asked_kind': 'Beta Features', 'claimed': None,
                                          'dropped': False, 'closing': None, 'lowered': None, 'away': False, 'before': frozenset(),
                                          **state})

    def after(self, seconds):
        return patch.object(fill.time, 'monotonic', return_value=1000.0 + seconds)

    def claimed(self, win, seconds):
        tabs = {}
        with self.asked(), self.after(seconds), patch.object(fill.DIALOG, 'tabs', tabs), \
                patch.object(fill, 'dialog_room', return_value=(1786, 884, 29)):
            fill.file_window_opened(win)
        return tabs

    def test_its_tab_waits_for_it(self):
        with self.asked(), self.after(20):
            self.assertTrue(fill.settings_coming())
        with self.asked(), self.after(fill.WINDOW_WAIT_S + 1):
            self.assertFalse(fill.settings_coming())

    def test_a_late_window_still_becomes_the_tab(self):
        self.assertEqual(self.claimed(window(7), 20), {7: 'Beta Features'})
        prompt = window(8)
        prompt.name = 'Auto Recovery'
        self.assertEqual(self.claimed(prompt, 20), {})
        self.assertEqual(self.claimed(prompt, 3), {8: 'Beta Features'})   # soon after asking, whatever its name

    def test_closing_the_empty_tab_closes_the_window_when_it_comes(self):
        sent = []

        def ask(command, *args):
            sent.append(command)
            return {'hwnd': 100, 'ok': True, 'shown': True}
        screen = MagicMock()
        with self.asked(), self.after(8), patch.object(fill, 'clear_command'), \
                patch.object(fill.MENUS, 'ask', side_effect=ask), patch.object(fill, 'display', return_value=screen):
            fill.settings_command('settings close', [])
            self.assertFalse(fill.settings_coming())
            self.assertTrue(fill.dropped_window(window(7)))   # never shown
            fill.close_dropped([window(7)])
        self.assertIn('closewin 100', sent)
        screen.lower.assert_called_with(7)   # out of sight behind Studio's window while it closes

    def test_studio_settings_window_is_known_by_reading_it(self):   # its window is named only "Roblox Studio"
        def closed(read):
            settings, prompt = window(7), window(8, w=400, h=200)
            settings.name = prompt.name = 'Roblox Studio'
            with self.asked(asked_kind='studio', dropped=True), self.after(8), \
                    patch.object(fill.MENUS, 'ask', return_value=read), patch.object(fill, 'display'):
                fill.close_dropped([settings, prompt])
                return fill.dropped_window(settings), fill.dropped_window(prompt)
        self.assertEqual(closed({'hwnd': 100, 'settings': True}), (True, False))
        self.assertEqual(closed({'hwnd': 100}), (False, False))   # another large window of Studio's: left alone

    def test_asked_again_while_coming_it_is_not_opened_twice(self):
        with self.asked(dropped=True), self.after(8), patch.object(fill, 'start_menu_job') as job:
            fill.file_window_asked('Beta Features', [])
            self.assertTrue(fill.settings_coming())
        job.assert_not_called()

    def test_a_window_whose_tab_was_left_or_closed_goes_behind_as_it_comes(self):
        for state, behind in (({'away': True}, True), ({'dropped': True}, True), ({}, False)):
            xd = MagicMock()
            xd.window.return_value = window(7)
            with self.asked(**state), self.after(8):
                fill.window_came(xd, 7)
            self.assertEqual(xd.lower.called, behind, state)

    def test_tapping_its_tab_raises_the_window_kept_behind(self):
        screen = MagicMock()
        with self.asked(id=7, hwnd=100, lowered=7, shown=None, away=True), self.after(8), \
                patch.object(fill.MENUS, 'ask', return_value={'ok': True, 'rect': [0, 0, 900, 700]}), \
                patch.object(fill, 'display', return_value=screen):
            fill.settings_front([window(7)], (1080, 2028), True)
        screen.raise_.assert_called_once_with(7)

    def test_leaving_the_empty_tab_does_not_pull_the_user_back(self):
        written = []
        with self.asked(), self.after(8), patch.object(fill.xlib, 'Display', create=True), \
                patch.object(fill, 'settings_front', return_value=None), patch.object(fill, 'log_timing'), \
                patch.object(fill, 'report', written.append):
            fill.settings_switch('settings away')
            fill.report_page((2128, 1300), 'crop off', 'place', True)
        self.assertIn('settings away Beta Features\n', written[0])
        self.assertNotIn('dialogread', written[0])

    def test_a_menu_item_that_is_not_there_leaves_no_empty_tab(self):
        with self.asked(), self.after(1), patch.object(fill.xlib, 'Display', create=True), \
                patch.object(fill, 'dialogs_now', return_value=set()), patch.object(fill, 'request'), \
                patch.object(fill, 'click_studio_menu', return_value=False):
            fill.menu_job('Beta Features')
            self.assertFalse(fill.settings_coming())


class PanelAndDockLoadTests(unittest.TestCase):
    def test_bottom_dock_shows_loading_indicator(self):
        self.assertIn('private static void showDockLoading(', OVERLAY)
        self.assertIn('showDockLoading(activity, view, oDst, oDst != null && outputSrc == null', OVERLAY)

    def test_animation_and_assets_recheck_faster(self):
        self.assertIn('|| "plugins".equals(tab) || "animation".equals(tab);', OVERLAY)
        self.assertIn('new int[] {3000, 7000, 15000, 30000, 50000, 80000}', OVERLAY)
        self.assertIn('if (waitPanel(name, 2500, "animation")', OVERLAY)

    def test_pane_off_refreshes_mode_for_portrait_resize(self):
        self.assertIn('toolWanted = null;\n            applyMode(activity);', OVERLAY)


if __name__ == '__main__':
    unittest.main()

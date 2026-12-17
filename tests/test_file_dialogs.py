"""Win32 file dialogs Studio or a plugin opens by itself (the Terrain Editor's Import) answered from Android's picker."""
import importlib.util
import pathlib
import sys
import types
import unittest
from trim_arms import kept_by_default, trim_arm
from unittest import mock

ROOT = pathlib.Path(__file__).resolve().parents[1]
SCRIPTS = ROOT / 'studio/src/main/assets/scripts'
JAVA = ROOT / 'studio/src/main/java/player/studiodroid'


def load_fill():
    sys.path.insert(0, str(SCRIPTS))
    spec = importlib.util.spec_from_file_location('fill_filedialog_test', SCRIPTS / 'fill.py')
    mod = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(mod)
    return mod


def window(xid, name='Import File'):
    return types.SimpleNamespace(id=xid, depth=1, viewable=True, cls='steam_proton', name=name, x=0, y=0, w=668,
                                 h=526, popup=False)


class FileDialogTests(unittest.TestCase):
    def setUp(self):
        self.fill = load_fill()
        self.fill.FILE_DIALOGS.clear()
        self.fill.FILE_DIALOGS_SEEN.clear()
        self.main = window(4, 'Place.rbxlx - Roblox Studio')
        self.main.w, self.main.h = 1144, 1189
        self.requests = []
        patcher = mock.patch.object(self.fill, 'request', self.requests.append)
        patcher.start()
        self.addCleanup(patcher.stop)
        for name in ('floating_panel', 'script_window', 'strip_window'):
            p = mock.patch.object(self.fill, name, return_value=False)
            p.start()
            self.addCleanup(p.stop)

    def check(self, answer, *windows, mobile=False):
        with mock.patch.object(self.fill.MENUS, 'ask', return_value=answer) as ask, \
                mock.patch.object(self.fill.os.path, 'exists', return_value=False):
            self.fill.check_file_dialogs([self.main, *windows], self.main, mobile=mobile)
        self._ask = ask
        return ask

    def test_open_dialog_asks_for_the_picker_and_is_hidden(self):
        dlg = window(0x10000b3)
        self.check({'file': True, 'hwnd': 77, 'title': 'Import File', 'ok': '&Open',
                    'types': 'Allowed files (*.png *.jpg *.JPEG)'}, dlg)
        self.assertEqual(self.requests, ['pickfile %d jpeg,jpg,png' % dlg.id])
        # Moved off the screen meanwhile: X draws it over the place otherwise.
        self.assertIn(mock.call('moveto 77 %d 0' % self.fill.SETTINGS_AWAY_X, 2), self._ask.call_args_list)
        self.assertFalse(self.fill.is_dialog(dlg, self.main))   # the app shows the place meanwhile
        # Asked once: not again on the next turn of the main loop.
        ask = self.check({'file': True, 'hwnd': 77, 'ok': '&Open'}, dlg)
        ask.assert_not_called()
        self.assertEqual(len(self.requests), 1)

    def test_other_dialogs_and_save_dialogs_are_left_alone(self):
        self.check({'file': False}, window(11, 'Save changes?'))
        self.check({'file': True, 'hwnd': 5, 'ok': '&Save', 'types': '*.rbxl'}, window(12, 'Save As'))
        self.assertEqual(self.requests, [])
        self.assertEqual(self.fill.FILE_DIALOGS, {})

    def test_mobile_place_save_hidden_and_answered_without_taps(self):
        dlg = window(42, 'Save As')
        self.check({'file': True, 'hwnd': 7, 'ok': '&Save', 'types': 'Roblox Place Files (*.rbxl)'}, dlg, mobile=True)
        self.assertEqual(self.requests, ['saveplace 42 rbxl'])
        self.assertFalse(self.fill.is_dialog(dlg, self.main))
        self._ask.assert_any_call('moveto 7 %d 0' % self.fill.SETTINGS_AWAY_X, 2)
        display = mock.Mock()
        display.tree.side_effect = [[dlg], []]
        with mock.patch.object(self.fill.xlib, 'Display', return_value=display, create=True), \
                mock.patch.object(self.fill.MENUS, 'ask', return_value={'ok': True}) as ask, \
                mock.patch.dict(self.fill.os.environ, USER='user', WINEPREFIX='/prefix'), \
                mock.patch.object(self.fill.os, 'makedirs'), \
                mock.patch.object(self.fill.os, 'listdir', return_value=['PLACE.rbxl', 'Place (2).rbxl.lock']):
            self.fill.answer_picked_file(42, 'Place')
        ask.assert_called_once_with(r'filesubmit 7 C:\users\user\Documents\Places\Place (3).rbxl', 4)
        display.click_paced.assert_not_called()
        display.type_text.assert_not_called()
        self.assertNotIn(42, self.fill.FILE_DIALOGS)

    def test_mobile_place_save_rejects_paths_and_replays(self):
        self.check({'file': True, 'hwnd': 8, 'ok': 'Save', 'types': '*.rbxlx'}, window(14), mobile=True)
        self.assertEqual(self.requests, ['saveplace 14 rbxlx'])
        with mock.patch.object(self.fill.threading, 'Thread') as thread:
            for answer in ('save:../foo', 'save:C:\\bad', 'save:CON', 'save:', 'save:bad\nname', '/root/imports/file'):
                self.assertFalse(self.fill.file_dialog_answer('14|' + answer))
            self.assertFalse(self.fill.file_dialog_answer('15|save:Test'))
            thread.assert_not_called()
            self.assertTrue(self.fill.file_dialog_answer('14|save:My place'))
            self.assertFalse(self.fill.file_dialog_answer('14|save:My place'))
            self.assertEqual(thread.call_args.kwargs['args'], (14, 'My place'))

    def test_mobile_non_place_save_keeps_its_dialog(self):
        self.check({'file': True, 'hwnd': 8, 'ok': 'Save', 'types': '*.rbxm'}, window(15), mobile=True)
        self.assertEqual(self.requests, [])
        self.assertFalse(self.fill.FILE_DIALOGS)

    def test_the_apps_own_file_menu_job_answers_its_dialog(self):
        job = mock.Mock()
        job.is_alive.return_value = True
        with mock.patch.object(self.fill, 'FILE_JOB', [job]):
            ask = self.check({'file': True, 'hwnd': 1, 'ok': '&Open'}, window(13))
        ask.assert_not_called()
        self.assertEqual(self.requests, [])

    def test_a_closed_dialog_is_forgotten(self):
        dlg = window(14)
        self.check({'file': True, 'hwnd': 9, 'ok': '&Open', 'types': ''}, dlg)
        self.assertEqual(self.requests, ['pickfile 14 *'])
        self.check({'file': False})
        self.assertEqual(self.fill.FILE_DIALOGS, {})

    def test_answer_command_is_validated(self):
        started = []
        for cmd in ('filedialog 14|/root/imports/1-map.png', 'filedialog 14|cancel',
                    'filedialog 14|/etc/passwd', 'filedialog x|cancel', 'filedialog 14|/root/imports/../x'):
            with mock.patch.object(self.fill.threading, 'Thread',
                                   side_effect=lambda **k: started.append(k['args']) or mock.Mock()), \
                    mock.patch.object(self.fill, 'read_command', return_value=cmd), \
                    mock.patch.object(self.fill, 'dialog_let_go'), \
                    mock.patch.object(self.fill, 'clear_command') as cleared:
                self.fill.handle_command([])
            cleared.assert_called_once()
        self.assertEqual(started, [(14, '/root/imports/1-map.png'), (14, None)])

    def test_an_unanswered_dialog_is_put_back(self):
        dlg = window(15)
        dlg.x, dlg.y = 200, 300
        self.check({'file': True, 'hwnd': 9, 'ok': '&Open', 'types': ''}, dlg)
        self.fill.FILE_DIALOGS[15]['at'] -= self.fill.FILE_DIALOG_HIDE + 1
        ask = self.check({'file': True, 'hwnd': 9, 'ok': '&Open'}, dlg)
        ask.assert_any_call('moveto 9 200 300', 2)
        self.assertEqual(self.fill.FILE_DIALOGS, {})

    def cancel(self, closes_on):
        # The dialog stays until the closes_on-th way of closing it (1: WM_CLOSE, 2: IDCANCEL).
        dlg = window(16)
        tries = []
        self.fill.FILE_DIALOGS[16] = {'hwnd': 9, 'at': 0, 'home': (10, 20)}
        display = mock.Mock()
        display.tree.side_effect = lambda: [] if len(tries) >= closes_on else [dlg]
        display.press.side_effect = lambda *a, **k: tries.append(('key', a, k))
        ask = mock.Mock(side_effect=lambda cmd, t: tries.append(cmd) if cmd.startswith(('closewin', 'filecancel')) else {})
        with mock.patch.object(self.fill.xlib, 'Display', return_value=display), \
                mock.patch.object(self.fill.MENUS, 'ask', ask), mock.patch.object(self.fill.time, 'sleep'):
            self.fill.answer_picked_file(16, None)
        self.assertEqual(self.fill.FILE_DIALOGS, {})
        display.click_paced.assert_not_called()
        display.press.assert_not_called()
        return tries

    def test_cancel_closes_the_dialog(self):
        self.assertEqual(self.cancel(1), ['closewin 9'])

    def test_cancel_falls_back_to_the_same_dialog(self):
        self.assertEqual(self.cancel(2), ['closewin 9', 'filecancel 9'])


class JobDialogTests(unittest.TestCase):
    def test_a_file_dialog_the_menu_job_answers_is_not_shown(self):
        # Off the screen and answered through Win32 (filesubmit): not zoomed onto, not drawn over the place.
        fill = load_fill()
        main = window(4, 'Place - Roblox Studio')
        main.w, main.h = 1144, 1189
        dlg = window(21, 'Export Place')
        asked = []

        def ask(cmd, timeout):
            asked.append(cmd)
            return {'file': True, 'hwnd': 7} if cmd.startswith('filedialog') else {'ok': True}
        display = mock.Mock()
        display.tree.side_effect = lambda: [main] if any(c.startswith('filesubmit') for c in asked) else [main, dlg]
        with mock.patch.object(fill, 'main_window', return_value=main), \
                mock.patch.object(fill.MENUS, 'ask', side_effect=ask), \
                mock.patch.object(fill.time, 'sleep'), mock.patch.object(fill.threading, 'Timer'):
            for name in ('floating_panel', 'script_window', 'strip_window'):
                mock.patch.object(fill, name, return_value=False).start()
            self.assertTrue(fill.answer_file_dialog(display, '/tmp/x/model.obj', set(), timeout=5))
            self.assertFalse(fill.is_dialog(dlg, main))
            mock.patch.stopall()
        self.assertEqual(asked[1], 'moveto 7 %d 0' % fill.SETTINGS_AWAY_X)
        self.assertTrue(asked[2].startswith('filesubmit 7 '))
        display.click_paced.assert_not_called()

    def test_an_options_dialog_first_is_left_to_the_user(self):
        # glTF: "Export Configuration" comes first; the path goes into the Save As after it, not into it.
        fill = load_fill()
        main = window(4, 'Place - Roblox Studio')
        main.w, main.h = 1144, 1189
        options, save = window(22, 'Export Configuration'), window(23, 'Save As')
        asked, rounds = [], []

        def ask(cmd, timeout):
            asked.append(cmd)
            if cmd == 'filedialog 22':
                return {'file': False}
            return {'file': True, 'hwnd': 9} if cmd == 'filedialog 23' else {'ok': True}

        def tree():
            rounds.append(1)
            if any(c.startswith('filesubmit') for c in asked):
                return [main]
            return [main, options] if len(rounds) < 3 else [main, save]
        display = mock.Mock()
        display.tree.side_effect = tree
        with mock.patch.object(fill, 'main_window', return_value=main), \
                mock.patch.object(fill.MENUS, 'ask', side_effect=ask), \
                mock.patch.object(fill.time, 'sleep'), mock.patch.object(fill.threading, 'Timer'):
            for name in ('floating_panel', 'script_window', 'strip_window'):
                mock.patch.object(fill, name, return_value=False).start()
            self.assertTrue(fill.answer_file_dialog(display, '/tmp/x/model.glb', set(), timeout=5))
            mock.patch.stopall()
        self.assertTrue(any(c.startswith('filesubmit 9 ') for c in asked))
        self.assertFalse(any(c.startswith('filesubmit 22') or c.startswith('moveto 22') for c in asked))
        display.press.assert_not_called()

    def test_save_copy_of_a_local_place_uses_its_own_file(self):
        fill = load_fill()
        main = window(4, 'C:\\users\\user\\Documents\\Places\\Place14.rbxlx - Roblox Studio')
        display = mock.Mock()
        display.tree.return_value = [main]
        with mock.patch.object(fill, 'main_window', return_value=main), \
                mock.patch.object(fill.os.path, 'isfile', return_value=True):
            self.assertEqual(fill.local_place_file(display),
                             '/root/prefix/drive_c/users/user/Documents/Places/Place14.rbxlx')
        main.name = 'Void Studio Test - Roblox Studio'
        with mock.patch.object(fill, 'main_window', return_value=main):
            self.assertIsNone(fill.local_place_file(display))

    def test_the_picker_from_a_place_returns_to_it(self):
        overlay = (JAVA / 'overlay/MobileOverlay.java').read_text()
        picker = (JAVA / 'places/FilePickerActivity.java').read_text()
        self.assertIn('.putExtra(FilePickerActivity.EXTRA_FROM_PLACE, true)', overlay)
        self.assertIn('getIntent().getBooleanExtra(EXTRA_FROM_PLACE, false)', picker)


class PluginManagementTabTests(unittest.TestCase):
    """Plugins > Manage Plugins is a panel tab, not a window floated over the 3D view (2026-11-29)."""

    def test_it_is_one_of_the_apps_panels(self):
        fill = load_fill()
        self.assertIn('Plugin Management', fill.TOOL_PANELS)
        self.assertEqual(fill.PANEL_SLOTS['Plugin Management'], fill.PANEL_SLOTS['Assistant'])
        overlay = (JAVA / 'overlay/MobileOverlay.java').read_text()
        self.assertIn('if ("plugins".equals(tab)) return "Plugin Management";', overlay)
        self.assertIn('openStudioAction("managePluginsAction", "Plugin Management", tab)', overlay)
        menus = (JAVA / 'overlay/PluginMenus.java').read_text()
        self.assertIn('MobileOverlay.togglePanelTab(activity, "plugins")', menus)

    def test_a_saved_open_one_is_closed_through_its_action(self):
        fill = load_fill()
        asked = []
        with mock.patch.object(fill.MENUS, 'ask', side_effect=lambda c, t: asked.append(c) or {'checked': True}):
            self.assertTrue(fill.close_saved_plugin_management())
            self.assertFalse(fill.close_saved_plugin_management())   # (once per Studio)
        self.assertEqual(asked, ['qchecked managePluginsAction', 'qaction managePluginsAction'])


class SettingsTabTests(unittest.TestCase):
    def test_a_tab_a_pixel_or_two_taller_than_the_screen_is_shown(self):
        # Customize Shortcuts and Beta Features came out 882 high on an 880 screen: their tabs stayed empty.
        src = (SCRIPTS / 'fill.py').read_text()
        self.assertIn('and other.y + other.h <= size[1] + 8', src)


class FileDialogSourceTests(unittest.TestCase):
    def test_dll_reports_file_dialogs(self):
        src = (ROOT / 'tools/studiowin/studiomenu.c').read_text()
        self.assertIn('!strncmp(cmd, "filedialog ", 11)', src)
        self.assertIn('"SHELLDLL_DefView"', src)
        self.assertIn('!strncmp(cmd, "filesubmit ", 11)', src)

    def test_app_opens_the_picker_and_answers(self):
        overlay = (JAVA / 'overlay/MobileOverlay.java').read_text()
        picker = (JAVA / 'places/FilePickerActivity.java').read_text()
        self.assertIn('action.matches("pickfile \\\\d{1,20} [A-Za-z0-9,*]{1,200}")', overlay)
        self.assertIn('answerDialog(getApplicationContext(), dialog, "cancel")', picker)
        self.assertIn('"http://127.0.0.1:8791/filedialog"', picker)
        fill = (SCRIPTS / 'fill.py').read_text()
        self.assertIn("if self.path == '/filedialog':", fill)
        self.assertIn('Intent.EXTRA_MIME_TYPES', picker)



class OnlineChecksTests(unittest.TestCase):
    """Publish said "Feature not available in offline mode" on an online phone (POCO F1, 2026-11-28)."""

    def test_dll_answers_studios_internet_check(self):
        src = (ROOT / 'tools/studiowin/studiomenu.c').read_text()
        self.assertIn('!strcmp(name, "InternetGetConnectedState")', src)
        self.assertIn('hook_connected_state();', src)

    def test_settings_plugins_are_kept_on_phones(self):
        script = (SCRIPTS / 'studio.sh').read_text()
        for plugin in ('GameSettings.rbxm', 'AvatarSettings.rbxm', 'CreatorConfig.rbxm', 'AssetExport.rbxm', 'AssetImporter.rbxm'):
            self.assertTrue(kept_by_default(trim_arm(script, plugin)), plugin)
        self.assertIn('GameSettings AvatarSettings CreatorConfig', script)

    def test_toolless_touchscreen_events_are_fingers(self):
        src = (ROOT / 'lorie/src/main/java/com/termux/x11/input/TouchInputHandler.java').read_text()
        self.assertIn('MotionEvent.TOOL_TYPE_UNKNOWN', src)


if __name__ == '__main__':
    unittest.main()

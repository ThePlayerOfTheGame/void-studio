"""Win32 file dialogs Studio or a plugin opens by itself (the Terrain Editor's Import) answered from Android's picker."""
import importlib.util
import pathlib
import sys
import types
import unittest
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

    def check(self, answer, *windows):
        with mock.patch.object(self.fill.MENUS, 'ask', return_value=answer) as ask, \
                mock.patch.object(self.fill.os.path, 'exists', return_value=False):
            self.fill.check_file_dialogs([self.main, *windows], self.main)
        return ask

    def test_open_dialog_asks_for_the_picker_and_is_hidden(self):
        dlg = window(0x10000b3)
        self.check({'file': True, 'hwnd': 77, 'title': 'Import File', 'ok': '&Open',
                    'types': 'Allowed files (*.png *.jpg *.JPEG)'}, dlg)
        self.assertEqual(self.requests, ['pickfile %d jpeg,jpg,png' % dlg.id])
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


class FileDialogSourceTests(unittest.TestCase):
    def test_dll_reports_file_dialogs(self):
        src = (ROOT / 'tools/studiowin/studiomenu.c').read_text()
        self.assertIn('!strncmp(cmd, "filedialog ", 11)', src)
        self.assertIn('"SHELLDLL_DefView"', src)

    def test_app_opens_the_picker_and_answers(self):
        overlay = (JAVA / 'overlay/MobileOverlay.java').read_text()
        picker = (JAVA / 'places/FilePickerActivity.java').read_text()
        self.assertIn('action.matches("pickfile \\\\d{1,20} [A-Za-z0-9,*]{1,200}")', overlay)
        self.assertIn('"filedialog " + dialog + "|cancel"', picker)
        self.assertIn('Intent.EXTRA_MIME_TYPES', picker)


if __name__ == '__main__':
    unittest.main()

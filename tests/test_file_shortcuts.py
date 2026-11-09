"""File > Save / Publish: the touch plugin's requests become Studio's own shortcuts on the X display."""
import importlib.util
import os
from pathlib import Path
import re
import sys
import tempfile
import types
import unittest
from unittest.mock import MagicMock, patch

SCRIPTS = Path(__file__).resolve().parents[1] / 'studio/src/main/assets/scripts'
spec = importlib.util.spec_from_file_location('shortcut_fill', SCRIPTS / 'fill.py')
fill = importlib.util.module_from_spec(spec)
with patch.dict(sys.modules, {'xlib': types.ModuleType('xlib')}):
    spec.loader.exec_module(fill)
    import studiolog  # noqa: E402  (fill.py's sibling modules, found on the path it adds)

S, P = 0x73, 0x70


class FileShortcutTests(unittest.TestCase):
    def setUp(self):
        self.display = MagicMock()
        for p in [patch.object(fill, 'display', lambda: self.display),
                  patch.object(fill, 'TESTING', False), patch.object(fill, 'PLAY', False)]:
            p.start()
            self.addCleanup(p.stop)

    def test_studio_default_shortcuts(self):
        expected = {'save': (S, {'ctrl': True}), 'saveas': (S, {'ctrl': True, 'shift': True}),
                    'publish': (P, {'alt': True}), 'publishas': (P, {'alt': True, 'shift': True})}
        for name, (keysym, mods) in expected.items():
            self.display.reset_mock()
            self.assertTrue(fill.studio_key(name))
            self.display.press.assert_called_once_with(keysym, **mods)

    def test_other_words_press_nothing(self):
        for name in ('ui', 'touch', 'places', '', 'Save'):
            self.assertFalse(fill.studio_key(name))
        self.display.press.assert_not_called()

    def test_not_during_a_play_test(self):
        with patch.object(fill, 'TESTING', True):
            self.assertTrue(fill.studio_key('save'))
        with patch.object(fill, 'PLAY', True):
            self.assertTrue(fill.studio_key('publish'))
        self.display.press.assert_not_called()

    def test_app_command_presses_and_clears(self):
        cleared = []
        with patch.object(fill, 'read_command', lambda: 'publishas'), \
                patch.object(fill, 'clear_command', lambda: cleared.append(1)):
            fill.handle_command([])
        self.display.press.assert_called_once_with(P, alt=True, shift=True)
        self.assertEqual(cleared, [1])

    def test_not_a_plugin_command(self):
        for name in fill.STUDIO_KEYS:
            self.assertFalse(fill.plugin_command(name))

    def test_log_requests_arrive_once_and_never_replay(self):
        with tempfile.TemporaryDirectory() as logs, patch.object(studiolog, 'LOGS', logs):
            path = os.path.join(logs, '0.1_Studio_1_last.log')
            with open(path, 'w') as f:
                f.write('[StudioDroid] save\n')
            log = fill.StudioLog()
            self.assertEqual(log.poll(), [])   # an old log's save is not pressed again
            with open(path, 'a') as f:
                f.write('x [StudioDroid] saveas\n[StudioDroid] publish\n[StudioDroid] publishas\n')
            self.assertEqual(log.poll(), [b'saveas', b'publish', b'publishas'])

    def test_plugin_file_items_use_these_words(self):
        plugin = (SCRIPTS / 'StudioDroidTouch.luau').read_text()
        items = dict(re.findall(r'fileItem\("([^"]+)", "(\w+)"\)', plugin))
        self.assertEqual(items.get('Save to Roblox'), 'save')
        self.assertEqual(items.get('Save to Roblox As'), 'saveas')
        self.assertEqual(items.get('Publish'), 'publish')
        self.assertEqual(items.get('Publish As'), 'publishas')
        self.assertIn('fileItem("Studio Settings", function() studioSettings.open() end)', plugin)
        self.assertIn('elseif current == "settings" then studioSettings.render()', plugin)


class XlibPressTests(unittest.TestCase):
    def test_modifiers_wrap_the_key_in_order(self):
        xlib_spec = importlib.util.spec_from_file_location('shortcut_xlib', SCRIPTS / 'xlib.py')
        xlib = importlib.util.module_from_spec(xlib_spec)
        try:
            xlib_spec.loader.exec_module(xlib)
        except OSError:
            self.skipTest('no libX11')
        events = []
        x, xt = MagicMock(), MagicMock()
        x.XKeysymToKeycode.side_effect = lambda d, sym: sym & 0xff
        xt.XTestFakeKeyEvent.side_effect = lambda d, code, down, delay: events.append((code, down))
        with patch.object(xlib, 'X', x), patch.object(xlib, 'XT', xt):
            dpy = object.__new__(xlib.Display)
            dpy.d = None
            dpy.press(0x73, ctrl=True, shift=True)
            self.assertEqual(events, [(0xe3, 1), (0xe1, 1), (0x73, 1), (0x73, 0), (0xe1, 0), (0xe3, 0)])
            events.clear()
            dpy.press(0x70, alt=True)
            self.assertEqual(events, [(0xe9, 1), (0x70, 1), (0x70, 0), (0xe9, 0)])
            events.clear()
            dpy.press(0xffc2, shift=True)
            self.assertEqual(events, [(0xe1, 1), (0xc2, 1), (0xc2, 0), (0xe1, 0)])


if __name__ == '__main__':
    unittest.main()

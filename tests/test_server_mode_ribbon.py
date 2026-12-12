import pathlib
import unittest

ROOT = pathlib.Path(__file__).resolve().parents[1]
OVERLAY = (ROOT / 'studio/src/main/java/player/studiodroid/overlay/MobileOverlay.java').read_text()
FILL = (ROOT / 'studio/src/main/assets/scripts/fill.py').read_text()
TOUCH = (ROOT / 'studio/src/main/assets/scripts/StudioDroidTouch.luau').read_text()


class ServerModeRibbonTests(unittest.TestCase):
    def test_actions_allowed_on_both_play_sides_once_ready(self):
        self.assertGreaterEqual(OVERLAY.count('if (playStarting && !playReady) return;'), 8)
        self.assertIn('boolean zoomOff = test && !playReady;', OVERLAY)

    def test_play_plugin_polls_fill_py_and_relays_client_commands_without_mcp(self):
        self.assertIn("self.path == '/playcmd'", FILL)
        self.assertIn("CONTROLS.mode == 'play' and time.monotonic() - SERVER_POLLED[0] < 8", FILL)
        self.assertIn("wire = cmd if CONTROLS.view == 'Server' else 'client:' + cmd", FILL)
        self.assertNotIn('CONTROLS.panel(\'tab:view\'', FILL)
        self.assertIn('http://127.0.0.1:8791/playcmd?wait=5', TOUCH)
        self.assertIn('pcall(_G.__sdPlay, line)', TOUCH)
        self.assertIn('StudioDroidClientBridge', TOUCH)
        self.assertIn('line:sub(1, 7) == "client:"', TOUCH)

    def test_play_ribbon_action_brings_the_3d_view_forward(self):
        self.assertIn('private static void viewForPlayAction(MainActivity activity)', OVERLAY)
        self.assertEqual(OVERLAY.count('viewForPlayAction(activity);'), 2)

    def test_pane_views_changed_on_the_main_thread(self):
        body = OVERLAY[OVERLAY.index('private static void applyPaneInset'):][:600]
        self.assertIn('Looper.getMainLooper()', body)

    def test_server_side_touch_works_over_http_without_mcp(self):
        self.assertIn("'/controls/server'", FILL)
        self.assertIn("'tapat ', 'addselect '", FILL)
        self.assertIn('http://127.0.0.1:8791/controls/server?wait=0.5', TOUCH)
        self.assertIn('mode = "server"', TOUCH)
        self.assertIn('cmd:sub(1, 6) == "tapat "', TOUCH)
        self.assertIn('cmd:sub(1, 10) == "addselect "', TOUCH)
        inp = (ROOT / 'studio/src/main/java/player/studiodroid/input/StudioInput.java').read_text()
        self.assertIn('boolean serverLayout = data.optBoolean("server");', inp)
        self.assertIn('else if (play && !game && !serverLayout && !data.optBoolean("menu")) blocks = new StudioControls.Rect[0];', inp)
        self.assertIn('controls.toolMode((boxSelect || (play && tool && !serverLayout)) && !panels);', inp)
        self.assertIn('if (playReady && !chromeClient && crop != null && !serverProfile)', OVERLAY)

    def test_client_play_layout_keeps_menu_sel_and_tool_and_fill_relays_over_playcmd(self):
        import importlib.util, sys, tempfile, time, types
        from unittest import mock
        try:
            from tests.test_control_bridge import bridge
        except ImportError:
            from test_control_bridge import bridge
        with tempfile.TemporaryDirectory() as tmp:
            controls = bridge.Controls(pathlib.Path(tmp) / 'input', threads=False)
            controls.mode_changed(True)
            controls.publish({'mode': 'play', 'screen': [648, 1323], 'camera': True, 'scale': 2,
                              'stick': [0, 800, 300, 300], 'jump': [500, 900, 80, 80],
                              'blocks': [[100, 200, 200, 300]], 'grips': [], 'tool': 'move',
                              'menu': True, 'sel': True})
            self.assertEqual(controls.layout['tool'], 'move')
            self.assertTrue(controls.layout['menu'])
            self.assertTrue(controls.layout['sel'])
        spec = importlib.util.spec_from_file_location('fill_client_relay_test', ROOT / 'studio/src/main/assets/scripts/fill.py')
        fill = importlib.util.module_from_spec(spec)
        with mock.patch.dict(sys.modules, {'xlib': types.ModuleType('xlib')}):
            spec.loader.exec_module(fill)
        fill.CONTROLS.mode, fill.CONTROLS.view = 'play', 'Client'
        fill.SERVER_POLLED[0] = time.monotonic()
        fill.SERVER_CMDS.clear()
        fill.play_panel('parts')
        self.assertEqual([c for _, c in fill.SERVER_CMDS], ['client:parts'])


if __name__ == '__main__':
    unittest.main()

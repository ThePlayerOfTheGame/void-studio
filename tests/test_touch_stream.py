"""Regression checks for the Studio plugin's single WebSocket control stream.

POCO F1 under Wine/FEX: every Studio HttpService request costs several ms of CPU in HttpClient,
its handlers and wineserver (a 60 Hz editor poll spent ~40% of a core). The edit-mode touch plugin
now keeps one WebSocket (HttpService:CreateWebStreamClient, Studio plugin-only) and receives
camera input, mode/theme/view state and plugin commands pushed by fill.py; the HTTP long polls
stay as fallbacks while connecting/after errors/on older Studio.
"""
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
SCRIPTS = ROOT / 'studio/src/main/assets/scripts'


class TouchStreamTests(unittest.TestCase):
    def test_touch_plugin_streams_camera_mode_and_commands_over_websocket(self):
        touch = (SCRIPTS / 'StudioDroidTouch.luau').read_text()
        self.assertIn('CreateWebStreamClient', touch)
        self.assertIn('Enum.WebStreamClientType.WebSocket', touch)
        self.assertIn('ws://127.0.0.1:8791/ws', touch)
        self.assertIn('MessageReceived:Connect', touch)
        self.assertIn('data.t == "mode"', touch)
        self.assertIn('data.t == "plugin"', touch)
        # Camera push feeds the same per-frame path; HTTP long poll stays as the fallback.
        self.assertIn('if wsOpen then', touch)
        self.assertIn('ok, result = true, takeEditor()', touch)
        self.assertIn('controls/editor?wait=" .. pollWait', touch)
        self.assertIn('task.wait(0)', touch)
        # Mode/command loops consume pushed state while connected and poll HTTP otherwise.
        self.assertIn('not streamRef.modeDirty do task.wait(0.05)', touch)
        self.assertIn('not streamRef.pluginDirty do task.wait(0.05)', touch)
        self.assertIn('http://127.0.0.1:8791/mode" .. (modeSeen', touch)
        self.assertIn('/plugincmd" .. (have and "?wait=5&have=" .. have', touch)
        self.assertIn('http://127.0.0.1:8791/playcmd?wait=5', touch)
        # Unmount closes the stream so a reloaded plugin does not leave a stale WebStreamClient.
        self.assertIn('_G.__sdCloseStream', touch)
        self.assertIn('_G.__sdStream', touch)
        self.assertIn('client:Close()', touch)

    def test_fill_py_serves_websocket_push_of_editor_mode_and_plugin_state(self):
        fill = (SCRIPTS / 'fill.py').read_text()
        self.assertIn('class WSClient', fill)
        self.assertIn("== '/ws'", fill)
        self.assertIn('handle_websocket(self)', fill)
        self.assertIn('Sec-WebSocket-Accept', fill)
        self.assertIn('CONTROLS.editor(0)', fill)
        self.assertIn('CONTROLS.cv.wait(0.05)', fill)
        self.assertIn("'look': [float(look[0]), float(look[1])]", fill)
        self.assertIn("'t': 'mode'", fill)
        self.assertIn("'t': 'plugin'", fill)
        self.assertIn('def mode_state_text', fill)
        self.assertIn('def plugin_state_body', fill)
        self.assertIn('body = plugin_state_body().encode()', fill)
        self.assertIn('text = mode_state_text()', fill)


if __name__ == '__main__':
    unittest.main()

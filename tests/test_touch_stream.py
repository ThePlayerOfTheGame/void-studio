"""Regression checks for the Studio plugin's single WebSocket control stream.

POCO F1 under Wine/FEX: every Studio HttpService request costs several ms of CPU in HttpClient,
its handlers and wineserver (a 60 Hz editor poll spent ~40% of a core). The edit-mode touch plugin
now keeps one WebSocket (HttpService:CreateWebStreamClient, Studio plugin-only) and receives
camera input, mode/theme/view state and plugin commands pushed by fill.py; the HTTP long polls
stay as fallbacks while connecting/after errors/on older Studio.
"""
import importlib.util
from concurrent.futures import ThreadPoolExecutor
import shutil
import socket
import subprocess
import sys
import tempfile
import threading
import types
import unittest
from unittest.mock import patch
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
SCRIPTS = ROOT / 'studio/src/main/assets/scripts'


spec = importlib.util.spec_from_file_location('stream_fill', SCRIPTS / 'fill.py')
fill = importlib.util.module_from_spec(spec)
with patch.dict(sys.modules, {'xlib': types.ModuleType('xlib')}), patch.object(sys, 'path', sys.path.copy()):
    spec.loader.exec_module(fill)


class PushLoopTests(unittest.TestCase):
    def test_overlapping_http_and_websocket_consume_undo_exactly_once(self):
        barrier = threading.Barrier(2, timeout=3)
        read = fill.read_command

        def concurrent_read():
            command = read()
            barrier.wait()
            return command

        with tempfile.TemporaryDirectory() as tmp, \
                patch.dict(read.__globals__, COMMAND=tmp + '/cmd'), \
                patch.object(fill, 'read_command', concurrent_read), ThreadPoolExecutor(2) as pool:
            fill.write_command('undo')
            http = pool.submit(fill.plugin_state_body)
            ws = pool.submit(fill.take_plugin_update)
            self.assertCountEqual([http.result().splitlines()[0], ws.result()[0]], ['undo', ''])
            self.assertEqual(read(), '')

    def test_small_plugin_requests_are_answered_over_the_stream_in_order(self):
        """Studio refuses HTTP to this device's own address, so the plugin sends them as "http <id> <path>"."""
        asked = []

        class Answer:
            status = 200

            def __init__(self, path):
                self.path = path

            def read(self):
                return ('ok ' + self.path).encode()

        class Conn:
            def __init__(self, *_args, **_kw):
                pass

            def request(self, method, path, body):
                asked.append((method, path, body))

            def getresponse(self):
                return Answer(asked[-1][1])

            def close(self):
                pass

        client = fill.WSClient(None)
        client.calls = fill.queue.Queue()
        sent = []
        client.send_json = lambda value: sent.append(value) or True
        for payload in (b'http 1 /filemenu\n[{"item":"New"}]', b'http 2 /state?sel=Part&selscript=0\n',
                        b'http 3 /plugincmd\n', b'http x /filemenu\n[]', None):
            client.calls.put(payload)
        with patch.object(fill.http.client, 'HTTPConnection', Conn):
            client.call_loop()
        self.assertEqual(asked, [('POST', '/filemenu', b'[{"item":"New"}]'),
                                 ('GET', '/state?sel=Part&selscript=0', None)])
        self.assertEqual([(m['id'], m['status']) for m in sent], [(1, 200), (2, 200), (3, 403)])

    def test_close_interrupts_a_stalled_sender(self):
        sender, peer = socket.socketpair()
        client = fill.WSClient(sender)
        sender.setsockopt(socket.SOL_SOCKET, socket.SO_SNDBUF, 4096)
        with ThreadPoolExecutor(2) as pool:
            try:
                send = pool.submit(client.send_frame, 1, b'a' * 262144)
                peer.settimeout(2)
                self.assertTrue(peer.recv(1))  # inside sendall, with the lock held
                self.assertFalse(send.done())
                pool.submit(client.close).result(timeout=2)
                self.assertFalse(send.result(timeout=2))
            finally:
                peer.close()
                sender.close()

    def run_stream(self, updates, held=False, during_send=None):
        controls = fill.Controls(threads=False)
        client = fill.WSClient(None)
        frames = []
        clock = [10.0]
        if held:
            controls.move, controls.move_at = [1, 0], clock[0]

        def tick(timeout):
            clock[0] += timeout
            if clock[0] <= 11.5:  # Android keeps refreshing the same axis, then goes silent
                controls.move_at = clock[0]
            if clock[0] > 12.2:
                client.closed = True

        def send(frame):
            if during_send and not frames:
                during_send(controls)
            frames.append((clock[0], frame))
            return True

        client.send_json = send
        with patch.object(fill, 'CONTROLS', controls), patch.object(fill, 'WS_STATE_WAKE', [False]), \
                patch.object(fill.time, 'monotonic', side_effect=lambda: clock[0]), \
                patch.object(controls.cv, 'wait', side_effect=tick), \
                patch.object(fill, 'mode_state_text', return_value='mobile'), \
                patch.object(fill, 'take_plugin_update', side_effect=lambda: updates.pop(0) if updates else ('', 0, 0, 0)):
            client.push_loop()
        return frames

    def test_camera_input_arriving_during_send_does_not_wait_for_timeout(self):
        def drag(controls):
            with controls.cv:
                controls.dx = 3
                controls.cv.notify_all()

        frames = self.run_stream([], during_send=drag)
        self.assertEqual([(t, f['look']) for t, f in frames if f['t'] == 'editor'],
                         [(frames[0][0], [3, 0])])

    def test_held_stick_refreshes_then_expires(self):
        moves = [(t, f['move']) for t, f in self.run_stream([], True) if f['t'] == 'editor']
        self.assertEqual(moves[-1][1], [0, 0])
        self.assertGreater(moves[-1][0], 11.9)
        for (t, axis), (next_t, _) in zip(moves, moves[1:]):
            self.assertEqual(axis, [1, 0])
            self.assertLess(next_t - t, 0.75)

    def test_repeated_commands_and_zoom_are_events(self):
        updates = [('undo', 0, 0, 0)] * 2 + [('', 1, 0, 0)] * 2
        expected = [fill.plugin_state_body(u) for u in updates]
        frames = self.run_stream(updates)
        self.assertEqual([f['body'] for _, f in frames if f['t'] == 'plugin'], expected)


class TouchStreamTests(unittest.TestCase):
    @unittest.skipUnless(shutil.which('lua'), 'Lua interpreter required')
    def test_idle_editor_waits_for_an_event_and_coalesces_active_frames(self):
        source = (SCRIPTS / 'StudioDroidTouch.luau').read_text()
        start = source.index('local movingSig = nil', source.index('local function tryStream()'))
        loop = source[start:source.index('inputReady:Destroy()', start)]
        script = """
local alive, wsOpen, same, layout = true, true, 0, {camera=true}
local RunService = {IsEdit=function() return true end}
local frames, sleeps, camPending = 0, 0, false
local function tryStream() end
local function takeEditor()
    if camPending then camPending=false; return {} end
end
local function waitForInput()
    sleeps = sleeps + 1
    camPending = true
    if sleeps == 2 then alive=false end
end
local task = {wait=function() frames=frames+1; assert(frames <= 1) end}
""" + loop.replace('cameraZoomPending +=', 'cameraZoomPending = cameraZoomPending +') + """
assert(frames == 1 and sleeps == 2)
"""
        subprocess.run(['lua', '-'], input=script, text=True, check=True, timeout=5)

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
        self.assertIn('table.insert(stream.pluginQueue,', touch)
        self.assertIn('table.remove(streamRef.pluginQueue, 1)', touch)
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

"""Play input routing: one camera channel, the game's own controls untouched, strict validation."""
import importlib.util
import json
from pathlib import Path
import sys
import tempfile
import threading
import types
import unittest
from unittest.mock import patch

ROOT = Path(__file__).resolve().parents[1]
SCRIPTS = ROOT / 'studio/src/main/assets/scripts'


def load():
    fake = types.ModuleType('studiomcp')

    class StudioError(Exception):
        pass

    class StudioMCP:
        def call(self, *a, **k):
            raise StudioError('not connected')

        def luau(self, *a, **k):
            raise StudioError('not connected')

        def close(self):
            pass

    fake.StudioError = StudioError
    fake.StudioMCP = StudioMCP
    spec = importlib.util.spec_from_file_location('controlbridge', SCRIPTS / 'controlbridge.py')
    module = importlib.util.module_from_spec(spec)
    with patch.dict(sys.modules, {'studiomcp': fake}), patch.object(sys, 'path', [str(SCRIPTS)] + sys.path):
        spec.loader.exec_module(module)
    return module, StudioError


bridge, StudioError = load()


class ControlBridgeTests(unittest.TestCase):
    def setUp(self):
        self.directory = tempfile.TemporaryDirectory()
        self.addCleanup(self.directory.cleanup)
        self.controls = bridge.Controls(Path(self.directory.name) / 'input', threads=False)

    def layout(self, **extra):
        self.controls.mode_changed(True)
        body = {'mode': 'play', 'screen': [640, 960], 'camera': True, 'scale': 2,
                'stick': [0, 528, 320, 432], 'jump': [520, 800, 100, 100], 'blocks': []}
        body.update(extra)
        self.controls.publish(body)

    def test_panel_commands_are_whitelisted(self):
        # The Server view's visible part (fill.py server_visible) is a panel command too; anything else that
        # could break out of the Luau string is refused.
        self.assertIn('view 0.2717 0.0000 0.4566 1.0000', bridge.panel_call('view 0.2717 0.0000 0.4566 1.0000'))
        self.assertIn('tool:move', bridge.panel_call('tool:move'))
        self.assertIn('tool:box', bridge.panel_call('tool:box'))
        for bad in ('view 1 2 3 4', 'view 0.1 0.2 0.3', 'view 0.1 0.2 0.3 0.4") os.exit("', 'tool:Move'):
            with self.assertRaises(ValueError):
                bridge.panel_call(bad)

    def test_stick_directions_match_eight_way_movement(self):
        self.assertEqual(bridge.movement_keys([0, -1], False), {'W'})
        self.assertEqual(bridge.movement_keys([0, 1], False), {'S'})
        self.assertEqual(bridge.movement_keys([-1, 0], False), {'A'})
        self.assertEqual(bridge.movement_keys([1, 0], False), {'D'})
        self.assertEqual(bridge.movement_keys([1, -1], False), {'W', 'D'})
        self.assertEqual(bridge.movement_keys([0, 0], True), {'Space'})
        self.assertEqual(bridge.movement_keys([0.05, 0.05], False), set())

    def test_vectors_and_zoom_are_bounded(self):
        with self.assertRaises(ValueError):
            bridge.numbers([1], 2, 1)
        with self.assertRaises(ValueError):
            bridge.numbers([float('nan'), 0], 2, 1)
        with self.assertRaises(ValueError):
            bridge.numbers([2, 0], 2, 1)
        with self.assertRaises(ValueError):
            self.controls.submit({'session': 'x', 'zoom': 9})

    def test_game_layout_is_parsed_from_the_client(self):
        screen, stick, jump, blocks = bridge.parse_layout('640,960;0,528,320,432;520,800,100,100;10,20,30,40')
        self.assertEqual(screen, [640.0, 960.0])
        self.assertEqual(stick, [0.0, 528.0, 320.0, 432.0])
        self.assertEqual(jump, [520.0, 800.0, 100.0, 100.0])
        self.assertEqual(blocks, [[10.0, 20.0, 30.0, 40.0]])
        for bad in ('', '640', '0,960;0,0,1,1;0,0,0,0', '640,960;1,2,3'):
            with self.assertRaises(ValueError):
                bridge.parse_layout(bad)

    def test_camera_moves_made_during_a_stall_are_not_played_back(self):
        import time
        self.controls.publish({'mode': 'edit', 'screen': [400, 300], 'camera': True})
        session, now = self.controls.session, time.time() * 1000
        self.assertTrue(self.controls.submit({'session': session, 'look': [90, 5], 'zoom': 1, 'at': now - 5000}))
        self.assertEqual((self.controls.dx, self.controls.dy, self.controls.zoom), (0, 0, 0))
        self.assertTrue(self.controls.submit({'session': session, 'look': [3, 4], 'zoom': 1, 'at': now}))
        self.assertEqual((self.controls.dx, self.controls.dy, self.controls.zoom), (3, 4, 1))

    def test_input_needs_the_current_ready_session(self):
        self.assertFalse(self.controls.submit({'session': 's1', 'look': [1, 2]}))
        self.layout()
        # Play input is raw touch; the published layout is the readiness gate.
        self.assertTrue(self.controls.ready())
        self.assertTrue(self.controls.submit({'session': self.controls.session, 'look': [1, 2]}))
        self.assertFalse(self.controls.submit({'session': 'old', 'look': [1, 2]}))

    def test_editor_reports_nothing_during_play(self):
        self.layout()
        self.assertEqual(self.controls.editor(), {'move': [0, 0], 'look': [0, 0], 'zoom': 0})

    def test_layout_from_the_wrong_mode_is_ignored(self):
        body = {'mode': 'play', 'screen': [640, 960], 'camera': True,
                'stick': [0, 0, 1, 1], 'jump': [0, 0, 0, 0], 'blocks': []}
        self.controls.publish(body)
        self.assertEqual(self.controls.layout, {})
        self.layout()
        self.assertEqual(self.controls.layout['jump'], [520.0, 800.0, 100.0, 100.0])

    def test_old_play_probe_cannot_replace_a_new_sessions_layout(self):
        self.layout()
        old = self.controls.session
        self.controls.mode_changed(False)
        self.controls.mode_changed(True)
        self.controls.publish({'mode': 'play', 'session': old, 'screen': [640, 960], 'camera': True})
        self.assertEqual(self.controls.layout, {})

    def test_each_play_starts_a_new_session(self):
        self.layout()
        first = self.controls.session
        self.assertTrue(first.startswith('play-'))
        self.controls.mode_changed(False)
        self.assertTrue(self.controls.session.startswith('edit-'))
        self.layout()
        self.assertTrue(self.controls.session.startswith('play-'))
        self.assertNotEqual(first, self.controls.session)

    def test_published_profile_is_shared_with_the_app(self):
        self.layout()
        profile = json.loads((Path(self.directory.name) / 'input').read_text())
        self.assertEqual(profile['mode'], 'play')
        self.assertEqual(profile['session'], self.controls.session)
        self.assertEqual(profile['stick'], [0.0, 528.0, 320.0, 432.0])
        self.assertTrue(profile['ready'])


    def edit_layout(self, camera=True):
        self.controls.publish({'mode': 'edit', 'screen': [640, 960], 'camera': camera, 'scale': 1.5,
                               'stick': [16, 800, 132, 132], 'jump': [0, 0, 0, 0], 'blocks': [[0, 0, 50, 50]]})

    def test_edit_stick_look_and_zoom_reach_the_plugin_together(self):
        self.edit_layout()
        self.assertTrue(self.controls.ready())
        session = self.controls.session
        self.assertTrue(self.controls.submit({'session': session, 'move': [0, -1], 'jump': True}))
        self.assertTrue(self.controls.submit({'session': session, 'look': [3, 4], 'zoom': 0.1}))
        self.assertTrue(self.controls.submit({'session': session, 'look': [1, 1]}))
        self.assertEqual(self.controls.editor(), {'move': [0.0, -1.0], 'look': [4.0, 5.0], 'zoom': 0.1})
        # Look and zoom are drained, the held stick stays; edit never queues keys or jumps.
        self.assertEqual(self.controls.editor()['look'], [0, 0])
        self.assertEqual(self.controls.editor()['move'], [0.0, -1.0])
        self.assertFalse(self.controls.jump)
        self.assertFalse(self.controls.key_queue)

    def test_edit_long_poll_waits_for_input_and_wakes_on_it(self):
        import threading, time
        self.edit_layout()
        session = self.controls.session
        started = time.monotonic()
        self.assertEqual(self.controls.editor(0.2)['look'], [0, 0])   # nothing: waits it out
        self.assertGreaterEqual(time.monotonic() - started, 0.18)
        threading.Timer(0.05, lambda: self.controls.submit({'session': session, 'look': [2, 0]})).start()
        started = time.monotonic()
        self.assertEqual(self.controls.editor(1.0)['look'], [2.0, 0.0])  # input: answers at once
        self.assertLess(time.monotonic() - started, 0.5)

    def test_edit_stick_release_is_answered_at_once_and_a_quiet_stick_stops(self):
        import threading, time
        self.edit_layout()
        session = self.controls.session
        self.assertTrue(self.controls.submit({'session': session, 'move': [0, -1]}))
        self.assertEqual(self.controls.editor(1.0)['move'], [0.0, -1.0])   # a change: at once
        # Held and unchanged: re-answered after MOVE_REFRESH, not the whole wait.
        started = time.monotonic()
        self.assertEqual(self.controls.editor(1.0)['move'], [0.0, -1.0])
        self.assertLess(time.monotonic() - started, bridge.MOVE_REFRESH + 0.15)
        # The release wakes a waiting poll at once.
        threading.Timer(0.05, lambda: self.controls.submit({'session': session, 'move': [0, 0]})).start()
        started = time.monotonic()
        self.assertEqual(self.controls.editor(1.0)['move'], [0.0, 0.0])
        self.assertLess(time.monotonic() - started, 0.2)
        # A lost release: the stick stops MOVE_EXPIRY after the app's last report, not after 1 s.
        self.assertTrue(self.controls.submit({'session': session, 'move': [1, 0]}))
        self.controls.editor()
        self.controls.move_at -= bridge.MOVE_EXPIRY + 0.01
        self.assertEqual(self.controls.editor()['move'], [0.0, 0.0])
        self.assertLess(bridge.MOVE_EXPIRY, 1)

    def test_play_stick_expiry_lets_go_of_the_keys(self):
        self.layout()
        self.controls.keys_ready = self.controls.camera_ready = True
        session = self.controls.session
        self.assertTrue(self.controls.submit({'session': session, 'move': [0, -1], 'jump': True}))
        self.controls.move_at -= bridge.MOVE_EXPIRY + 0.01
        self.controls._expire()
        self.assertEqual(self.controls.move, [0.0, 0.0])
        self.assertEqual(self.controls.key_queue[-1], (session, {'Space'}))

    def test_play_threads_start_once(self):
        controls = bridge.Controls(Path(self.directory.name) / 'input2', threads=True)
        started = []
        with patch.object(bridge.threading, 'Thread') as thread:
            thread.return_value.start.side_effect = lambda: started.append(1)
            controls.mode_changed(True)
            first = len(started)
            controls.mode_changed(False)
            controls.mode_changed(True)
        self.assertGreater(first, 0)
        self.assertEqual(len(started), first)

    def test_edit_without_the_camera_view_is_not_ready(self):
        self.edit_layout(camera=False)
        self.assertFalse(self.controls.ready())
        self.assertFalse(self.controls.submit({'session': self.controls.session, 'look': [1, 1]}))

    def test_play_stick_and_jump_are_keys_together(self):
        self.layout()
        self.controls.keys_ready = self.controls.camera_ready = True
        session = self.controls.session
        self.controls.key_queue.clear()
        self.assertTrue(self.controls.submit({'session': session, 'move': [0, -1], 'jump': True}))
        self.assertEqual(self.controls.key_queue[-1], (session, {'W', 'Space'}))
        self.assertTrue(self.controls.submit({'session': session, 'look': [5, 0]}))
        self.assertEqual((self.controls.dx, self.controls.wanted), (5.0, {'W', 'Space'}))


    def test_server_view_flies_the_server_camera_and_stops_on_leaving(self):
        calls, seen = [], threading.Event()

        class Studio:
            timeout = 20

            def luau(self, code, datamodel='Client'):
                calls.append((datamodel, code))
                seen.set()
                return 'ok'

        controls = bridge.Controls(Path(self.directory.name) / 'input3', factory=Studio, threads=False)
        controls.mode_changed(True)
        controls.publish({'mode': 'play', 'screen': [640, 960], 'camera': True, 'scale': 1,
                          'stick': [0, 528, 320, 432], 'jump': [520, 800, 100, 100], 'blocks': []})
        session = controls.session
        # A turn made on the Client side must not turn the server's camera after the switch.
        self.assertTrue(controls.submit({'session': session, 'look': [300, 0]}))
        controls.set_view('server')
        self.assertEqual((controls.dx, controls.dy), (0.0, 0.0))
        threading.Thread(target=controls._server_camera, daemon=True).start()
        self.assertFalse(seen.wait(0.3))   # nothing to do: no calls
        self.assertTrue(controls.submit({'session': session, 'move': [1, 0], 'look': [12, -4]}))
        self.assertTrue(seen.wait(2))
        datamodel, code = calls[0]
        self.assertEqual(datamodel, 'Server')
        self.assertIn('s.dx += 12.0', code)
        self.assertIn('s.mx = 1.0', code)
        seen.clear()
        controls.set_view('client')
        self.assertTrue(seen.wait(2))
        self.assertEqual(calls[-1][0], 'Server')
        self.assertIn('s.mx = 0.0', calls[-1][1])

    def test_play_panel_commands_go_to_the_side_on_screen(self):
        self.assertFalse(self.controls.panel('tab:explorer'))   # not in a test
        self.layout()
        self.controls.set_view('server')
        self.assertTrue(self.controls.panel('tab:explorer'))
        session, view, call = self.controls.panel_queue[-1]
        self.assertEqual((session, view), (self.controls.session, 'Server'))
        self.assertIn('_G.__sdPlay("tab:explorer")', call)
        for bad in ('tab:"); evil()--', 'stop', 'tool:Move'):
            with self.assertRaises(ValueError):
                self.controls.panel(bad)
        self.controls.mode_changed(False)
        self.controls.mode_changed(True)
        self.assertEqual(self.controls.view, 'Client')


    def test_server_view_moves_the_camera_not_the_character(self):
        self.layout()
        self.controls.keys_ready = self.controls.camera_ready = True
        session = self.controls.session
        self.assertTrue(self.controls.submit({'session': session, 'move': [0, -1], 'jump': False}))
        self.assertEqual(self.controls.wanted, {'W'})
        self.controls.set_view('server')
        self.assertEqual(self.controls.wanted, set())
        self.assertEqual(self.controls.key_queue[-1], (session, set()))
        self.assertTrue(self.controls.submit({'session': session, 'move': [1, 0], 'jump': True}))
        self.assertEqual(self.controls.wanted, set())
        self.assertEqual(self.controls.move, [1.0, 0.0])
        self.controls.set_view('client')
        self.assertTrue(self.controls.submit({'session': session, 'move': [1, 0], 'jump': False}))
        self.assertEqual(self.controls.wanted, {'D'})

    def test_edit_grips_cap_accommodates_rotate_rings(self):
        self.controls.mode_changed(False)
        grips = [[i * 4, 20, 16, 16] for i in range(110)]
        self.controls.publish({'mode': 'edit', 'screen': [1000, 1000], 'camera': True, 'scale': 1,
                               'stick': [0, 800, 100, 100], 'jump': [0, 0, 0, 0], 'blocks': [], 'grips': grips})
        self.assertEqual(len(self.controls.layout['grips']), 96)

    def test_server_http_layout_and_camera_work_offline_without_mcp(self):
        import threading, time
        self.controls.mode_changed(True)
        # Offline Client has no MCP layout yet -> not ready.
        self.assertFalse(self.controls.ready())
        # Server plugin publishes its own layout over HTTP.
        self.controls.publish({'mode': 'server', 'screen': [954, 1360], 'camera': True, 'scale': 2,
                               'stick': [0, 880, 380, 340], 'rest': [132, 1108, 148, 148],
                               'jump': [0, 0, 0, 0], 'blocks': [[20, 40, 200, 300]],
                               'grips': [[400, 500, 40, 40]]})
        # Still on Client view: Server layout does not bleed into Client.
        self.assertFalse(self.controls.ready())
        profile_client = json.loads((Path(self.directory.name) / 'input').read_text())
        self.assertEqual(profile_client['view'], 'Client')
        self.assertFalse(profile_client['ready'])
        # Switch to Server: immediately ready with Server's own layout, blocks, grips, and rest ring.
        self.controls.set_view('server')
        self.assertTrue(self.controls.ready())
        profile_server = json.loads((Path(self.directory.name) / 'input').read_text())
        self.assertEqual(profile_server['view'], 'Server')
        self.assertTrue(profile_server['server'])
        self.assertTrue(profile_server['ready'])
        self.assertEqual(profile_server['screen'], [954.0, 1360.0])
        self.assertEqual(profile_server['rest'], [132.0, 1108.0, 148.0, 148.0])
        self.assertEqual(profile_server['blocks'], [[20.0, 40.0, 200.0, 300.0]])
        self.assertEqual(profile_server['grips'], [[400.0, 500.0, 40.0, 40.0]])
        # Server long-poll receives move, look and zoom directly without MCP.
        session = self.controls.session
        self.assertTrue(self.controls.submit({'session': session, 'move': [0.5, -0.5], 'look': [10, -6], 'zoom': 0.2}))
        got = self.controls.server(0.2)
        self.assertEqual(got, {'move': [0.5, -0.5], 'look': [10.0, -6.0], 'zoom': 0.2})
        # Look/zoom drain; held stick stays; leaving Server wakes poll with zeros and restores Client state.
        threading.Timer(0.05, lambda: self.controls.set_view('client')).start()
        started = time.monotonic()
        left = self.controls.server(1.0)
        self.assertLess(time.monotonic() - started, 0.5)
        self.assertEqual(left, {'move': [0, 0], 'look': [0, 0], 'zoom': 0})
        self.assertFalse(self.controls.ready())
        profile_back = json.loads((Path(self.directory.name) / 'input').read_text())
        self.assertEqual(profile_back['view'], 'Client')
        self.assertFalse(profile_back.get('server', False))

    def test_server_tap_and_hold_panel_commands_are_whitelisted(self):
        self.assertIn('tapat 123.5 456.0', bridge.panel_call('tapat 123.5 456.0'))
        self.assertIn('addselect 12 34', bridge.panel_call('addselect 12 34'))
        for bad in ('tapat 12', 'tapat -1 2', 'tapat 1 2") os.exit("', 'addselect a b'):
            with self.assertRaises(ValueError):
                bridge.panel_call(bad)


if __name__ == '__main__':
    unittest.main()

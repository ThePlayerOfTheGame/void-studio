"""Server view mouse offset (2026-11-23): Studio's device simulator scaled the mouse in a play test's Server view.

Option 1: the simulated phone is made the edit view's picture size (fill.py passes "view W H" through /mode), so the
simulator's fit, and the mouse scale with it, is 1:1. Option 2: a finger on a Server-view transform handle (or the selection) is dragged by the
touch plugin ("hdrag"), not through Studio's mouse.
"""
import importlib.util
from pathlib import Path
import sys
import tempfile
import types
import unittest
from unittest import mock

try:
    from tests.test_control_bridge import bridge
except ImportError:
    from test_control_bridge import bridge

ROOT = Path(__file__).resolve().parents[1]
SCRIPTS = ROOT / 'studio' / 'src' / 'main' / 'assets' / 'scripts'
PLUGIN = (SCRIPTS / 'StudioDroidTouch.luau').read_text()
INPUT = (ROOT / 'studio' / 'src' / 'main' / 'java' / 'player' / 'studiodroid' / 'input' / 'StudioInput.java').read_text()


def load_fill():
    spec = importlib.util.spec_from_file_location('fill_server_mouse_test', SCRIPTS / 'fill.py')
    fill = importlib.util.module_from_spec(spec)
    with mock.patch.dict(sys.modules, {'xlib': types.ModuleType('xlib')}):
        spec.loader.exec_module(fill)
    return fill


class EditViewSizeTests(unittest.TestCase):
    def setUp(self):
        self.fill = load_fill()
        self.fill.EDIT_VIEW[0] = None
        self.changed = mock.patch.object(self.fill, 'mode_changed').start()
        self.addCleanup(mock.patch.stopall)

    def test_the_edit_views_crop_is_kept(self):
        self.fill.note_edit_view('screen 3776 1497\ncrop 18 215 928 1041\npage place\nui 1\nplay 0\ntesting 0\n')
        self.assertEqual(self.fill.EDIT_VIEW[0], (928, 1041))
        self.changed.assert_called_once()
        # The same size again wakes nobody.
        self.fill.note_edit_view('screen 3776 1497\ncrop 18 215 928 1041\npage place\nui 1\nplay 0\ntesting 0\n')
        self.changed.assert_called_once()

    def test_play_tests_dialogs_and_other_pages_are_not_the_edit_view(self):
        for text in ('screen 3776 1497\ncrop 3 39 954 1360\npage place\nui 1\nplay 1\ntesting 1\n',
                     'screen 3776 1497\ncrop 290 650 358 229 dialog\npage place\nplay 0\n',
                     'screen 3776 1497\ncrop 0 0 800 600\npage places\nplay 0\n'):
            self.fill.note_edit_view(text)
        self.assertIsNone(self.fill.EDIT_VIEW[0])
        self.changed.assert_not_called()


class PluginDeviceScaleTests(unittest.TestCase):
    def test_the_simulated_phone_is_made_at_the_views_pixel_size(self):
        self.assertIn('function deviceK(area)', PLUGIN)
        self.assertIn('Width = math.round(area.X * k), Height = math.round(area.Y * k)', PLUGIN)
        self.assertIn('ResolutionScale = scale * k', PLUGIN)
        self.assertIn('Width = math.round(vs.X * k), Height = math.round(vs.Y * k)', PLUGIN)
        # A view of another shape than the app's area (a panel tab's) is not used.
        self.assertIn('if math.abs(v.X / v.Y - want) > want * 0.02 then return 1 end', PLUGIN)
        self.assertIn('string.match(result, "\\nview (%d+) (%d+)")', PLUGIN)


class ServerDragTests(unittest.TestCase):
    def test_hdrag_is_a_whitelisted_server_command(self):
        self.assertIn('hdrag 477.0 496.7 477.0 366.7 end', bridge.panel_call('hdrag 477.0 496.7 477.0 366.7 end'))
        self.assertIn('hdrag 10 20 -5.5 30 move', bridge.panel_call('hdrag 10 20 -5.5 30 move'))
        for bad in ('hdrag 1 2 3 4', 'hdrag 1 2 3 4 drop', 'hdrag -1 2 3 4 begin', 'hdrag 1 2 3 4 end") x("'):
            with self.assertRaises(ValueError):
                bridge.panel_call(bad)

    def test_the_server_layout_carries_its_tool(self):
        with tempfile.TemporaryDirectory() as tmp:
            controls = bridge.Controls(Path(tmp) / 'input', threads=False)
            controls.mode_changed(True)
            body = {'mode': 'server', 'screen': [954, 1340], 'camera': True, 'scale': 2,
                    'stick': [0, 880, 380, 340], 'jump': [0, 0, 0, 0], 'blocks': [], 'grips': []}
            controls.publish(dict(body, tool='move'))
            self.assertEqual(controls.server_layout['tool'], 'move')
            controls.publish(dict(body, tool='Move") x("'))
            self.assertNotIn('tool', controls.server_layout)

    def test_fill_routes_hdrag_to_the_side_on_screen_and_takes_commands(self):
        fill = load_fill()
        self.assertTrue(fill.play_side('hdrag 1 2 3 4 move'))
        source = (SCRIPTS / 'fill.py').read_text()
        self.assertIn('cmd = take_command() or cmd', source)

    def test_app_and_plugin_sides(self):
        self.assertIn('serverDrag = play && !client && serverLayout && SERVER_DRAG_TOOLS.contains(data.optString("tool"));', INPUT)
        self.assertIn('Arrays.asList("select", "move", "scale", "rotate")', INPUT)
        # A finger that stops still has its last place sent.
        self.assertIn('handler.postDelayed(hdragTrail, HDRAG_MS);', INPUT)
        self.assertIn('if (pluginDrag(action, id, x, y)) return;', INPUT)
        self.assertIn('serverHandleDrag = function(x0, y0, x, y, phase)', PLUGIN)
        self.assertIn('if key == doneKey then return end', PLUGIN)
        self.assertIn('if not partDragTool() then drag = nil; return end', PLUGIN)
        self.assertIn('pcall(function() CHS:SetWaypoint(WAYPOINT[kind] or "Move") end)', PLUGIN)

    def test_every_transform_handle_has_a_server_drag(self):
        for kind in ('kind = "axis"', 'kind = "plane"', 'kind = "scale"', 'kind = "rotate"'):
            self.assertIn(kind, PLUGIN)
        self.assertIn('currentTool == "scale" and n == "Handle"', PLUGIN)
        self.assertIn('currentTool == "rotate" and n == "OnTopHandle"', PLUGIN)
        # Off the handles, the selection itself moves along the ground.
        self.assertIn('if not hit or not isSelected(hit.Instance) then return nil end', PLUGIN)
        self.assertIn('Dragger.AngleSnapEnabled and Dragger.AngleSnapIncrement', PLUGIN)


if __name__ == '__main__':
    unittest.main()

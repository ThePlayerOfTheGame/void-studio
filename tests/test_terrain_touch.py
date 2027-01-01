"""Terrain Editor brushes by touch, the plugin's requests over HTTP, and the Studio-stopped watch (2026-11-28)."""
import importlib.util
import json
import pathlib
import sys
import tempfile
import types
import unittest
from unittest.mock import patch

ROOT = pathlib.Path(__file__).resolve().parents[1]
SCRIPTS = ROOT / 'studio/src/main/assets/scripts'
JAVA = ROOT / 'studio/src/main/java/player/studiodroid'
PLUGIN = (SCRIPTS / 'StudioDroidTouch.luau').read_text()
OVERLAY = (JAVA / 'overlay/MobileOverlay.java').read_text()
INPUT = (JAVA / 'input/StudioInput.java').read_text()
RUNTIME = (JAVA / 'runtime/RuntimeService.java').read_text()


def load(name, path, extra=None):
    spec = importlib.util.spec_from_file_location(name, path)
    module = importlib.util.module_from_spec(spec)
    with patch.dict(sys.modules, extra or {}), patch.object(sys, 'path', [str(SCRIPTS)] + sys.path):
        spec.loader.exec_module(module)
    return module


def fake_mcp():
    fake = types.ModuleType('studiomcp')

    class StudioError(Exception):
        pass

    class StudioMCP:
        def call(self, *a, **k):
            raise StudioError('not connected')

        luau = call

        def close(self):
            pass

    fake.StudioError, fake.StudioMCP = StudioError, StudioMCP
    return fake


SIGNAL_PLUGIN = pathlib.Path(__file__).resolve().parents[1] / 'studio/src/main/assets/scripts/StudioDroidTouch.luau'

class TerrainLayoutTests(unittest.TestCase):
    def test_bridge_passes_the_terrain_flag(self):
        # The bridge copies only known fields: "terrain" was dropped, and strokes kept turning the camera.
        bridge = load('controlbridge_terrain', SCRIPTS / 'controlbridge.py', {'studiomcp': fake_mcp()})
        with tempfile.TemporaryDirectory() as directory:
            controls = bridge.Controls(pathlib.Path(directory) / 'input', threads=False)
            controls.mode_changed(False)
            base = {'mode': 'edit', 'session': controls.session, 'screen': [640, 960], 'camera': True,
                    'scale': 2, 'stick': [0, 0, 0, 0], 'jump': [0, 0, 0, 0], 'blocks': []}
            controls.publish(dict(base, terrain=True))
            self.assertTrue(json.loads((pathlib.Path(directory) / 'input').read_text()).get('terrain'))
            controls.publish(dict(base, terrain=False))
            self.assertNotIn('terrain', json.loads((pathlib.Path(directory) / 'input').read_text()))

    def test_plugin_steps_aside_for_a_brush(self):
        self.assertIn('CoreGui:FindFirstChild("BrushVisual")', PLUGIN)
        self.assertIn('and not commentCursor and not terrainBrush', PLUGIN)
        self.assertIn('terrain = active and terrainBrush', PLUGIN)
        # Every write of the camera surface's visibility goes through the one rule.
        self.assertNotIn('appMobile and currentTool == nil and not testing', PLUGIN)

    def test_app_routes_a_brush_like_box_select(self):
        self.assertIn('boolean boxSelect = "box".equals(chromeTool) || terrainBrush;', OVERLAY)

    def test_terrain_taps_are_primed_with_a_middle_click(self):
        self.assertIn('public static int[] terrainPrimePoint(boolean onBand)', OVERLAY)
        self.assertIn('MobileOverlay.terrainPrimePoint(lastTapOutput)', INPUT)
        self.assertIn('InputStub.BUTTON_MIDDLE, true', INPUT)

    def test_band_height_is_per_panel(self):
        self.assertIn('"dockFrac_" + panel', OVERLAY)
        self.assertIn('setOutputFrac(activity, next, up);', OVERLAY)


class PluginSignalTests(unittest.TestCase):
    def test_a_slow_start_keeps_the_requests_out_of_the_output(self):
        import shutil
        import subprocess
        import tempfile
        lua = next((n for n in ('lua', 'lua5.4', 'lua5.3', 'lua5.2') if shutil.which(n)), None)
        if not lua:
            self.skipTest('needs Lua')
        with tempfile.NamedTemporaryFile('w', suffix='.lua') as f:
            f.write(self.SIGNALS)
            f.flush()
            r = subprocess.run([lua, f.name, str(SIGNAL_PLUGIN)], capture_output=True, text=True, timeout=20)
        self.assertEqual(r.stderr, '')
        said = dict(line.split('|', 1) for line in r.stdout.splitlines())
        for name in ('fast', 'first try failed', 'slow'):
            self.assertEqual(said[name], 'tabs [],ui,late|')
        self.assertEqual(said['opens after giving up'], 'late|12.0 [StudioDroid] tabs []/12.0 [StudioDroid] ui')
        self.assertEqual(said['never'].count('[StudioDroid]'), 3)   # (the app still gets them, from Studio's log)
        self.assertEqual(said['old Studio'], 'http,http,http|')

    SIGNALS = r'''
local src=io.open(arg[1]):read("a")
local body=src:match("(local signalQueue.-\nend\n)")
local function case(name,openAt,unsupported,httpOk)
  local now,out,sent=0,{},{}
  local stream={open=false,unsupported=unsupported,send=function(m) sent[#sent+1]=m return true end}
  local env={_G={__sdStream=stream},PLAY_DM=false,os={clock=function() return now end},table=table,pcall=pcall,print=function(m) out[#out+1]=("%.1f "):format(now)..m end,
   Enum={HttpContentType={}},game={GetService=function() return {PostAsync=function() if not httpOk then error("blocked") end sent[#sent+1]="http" end} end}}
  local threads={}
  env.task={spawn=function(f) local c=coroutine.create(f) threads[#threads+1]=c assert(coroutine.resume(c)) end,wait=function() coroutine.yield() end}
  assert(load(body,"s","t",env))()
  env.signal("tabs []") env.signal("ui")
  for i=1,1000 do now=now+0.05 if openAt and now>=openAt then stream.open=true end
    if i==300 then env.signal("late") end
    for _,t in ipairs(threads) do if coroutine.status(t)=="suspended" then assert(coroutine.resume(t)) end end end
  print(name.."|"..table.concat(sent,",").."|"..table.concat(out,"/"))
end
case("fast",0.3) case("first try failed",2.3) case("slow",8) case("opens after giving up",13) case("never") case("old Studio",nil,true,true) case("old Studio, blocked",nil,true,false)
'''

    def test_parse(self):
        studiolog = load('studiolog_signal', SCRIPTS / 'studiolog.py')
        self.assertEqual(studiolog.plugin_signal(b'ui'), b'ui')
        self.assertEqual(studiolog.plugin_signal(b'tabs [{"id":"1"}]\n'), b'tabs [{"id":"1"}]')
        self.assertEqual(studiolog.plugin_signal(b'experiencesettings 123'), b'experiencesettings 123')
        self.assertIsNone(studiolog.plugin_signal(b'two words'))
        self.assertIsNone(studiolog.plugin_signal(b''))

    def test_edit_side_requests_are_posted_not_printed(self):
        self.assertIn('http:PostAsync("http://127.0.0.1:8791/plugin/signal"', PLUGIN)
        self.assertIn('signal("ui")', PLUGIN)
        self.assertIn('signal("tabs " .. text)', PLUGIN)
        self.assertNotIn('print("[StudioDroid] ui")', PLUGIN)
        # A play client relays keyboard focus through the play server bridge (print only as fallback).
        self.assertIn('task.spawn(clientSignal, "keyboardshow")', PLUGIN)


class StudioWatchTests(unittest.TestCase):
    def test_asked_for_closes_are_not_crashes(self):
        self.assertIn('public static boolean closedOnPurpose()', RUNTIME)
        self.assertIn('!RuntimeService.closedOnPurpose()', OVERLAY)

    def test_nothing_is_opened_over_another_screen(self):
        self.assertIn('isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED)', OVERLAY)


if __name__ == '__main__':
    unittest.main()

"""Exercise the touch plugin's simulator calls with the POCO's measured rotation sequence."""
from pathlib import Path
import shutil
import subprocess
import unittest

ROOT = Path(__file__).resolve().parents[1]
PLUGIN = (ROOT / 'studio/src/main/assets/scripts/StudioDroidTouch.luau').read_text()


class RotationResizeTests(unittest.TestCase):
    def test_merged_pane_transfers_before_background_parking(self):
        overlay = (ROOT / "studio/src/main/java/player/studiodroid/overlay/MobileOverlay.java").read_text()
        off = overlay[overlay.index("private static void paneOff("):overlay.index("private static int[] paneBox(")]
        transfer = off.index("combinedMade = paneCombinedMade && combinedShown(activity);")
        self.assertLess(transfer, off.index("syncCombinedFlag();"))
        self.assertIn("if (paneCombinedMade && !combinedMade)", off)
        self.assertNotIn("combinedMade = false;", off)

    @unittest.skipUnless(shutil.which('lua'), 'Lua interpreter required')
    def test_return_turn_reuses_device_and_recovers_if_discarded(self):
        plugin = PLUGIN[PLUGIN.index('local DEVICE = "StudioDroid_phone"'):PLUGIN.index('function play(area)')]
        # This section uses ordinary Lua apart from compound assignment and two math functions.
        plugin = plugin.replace('scale *=', 'scale = scale *')
        script = """
math.round = function(x) return math.floor(x + 0.5) end
math.clamp = function(x, lo, hi) return math.min(hi, math.max(lo, x)) end
local created, switches, devices = 0, 0, {}
local sim = {}
function sim:RemoveDeviceAsync(name) devices[name] = nil end
function sim:CreateDeviceAsync(spec)
    created = created + 1
    devices[spec.Name] = spec
end
function sim:SetDeviceAsync(name)
    assert(devices[name])
    switches = switches + 1
end
function sim:SetScalingModeAsync() end
local RunService = {IsEdit = function() return true end}
local game = {GetService = function() return sim end}
local workspace = {}
local Enum = {DeviceForm = {Phone = 1}, DeviceSimulatorScalingMode = {FitToWindow = 1}}
local task = {spawn = function(f) f() end, defer = function(f) f() end}
local appMobile = true
local function v(x, y) return {X = x, Y = y} end
local portrait, landscape = v(648, 707), v(680, 438)
local appArea = portrait
""" + plugin + """
local function turn(area, view)
    appArea = area
    enableEditorTouch()  -- the previous view is still reported
    sdEditView = view
    enableEditorTouch()
    assert(devices[editorDeviceName].Width == view.X)
end
sdEditView = v(662, 722)
enableEditorTouch()
turn(landscape, v(840, 541))
turn(portrait, v(662, 722))
assert(created == 4)
for i = 1, 5 do
    turn(landscape, v(840, 541))
    turn(portrait, v(662, 722))
end
assert(created == 4 and switches == 14)
devices = {}
turn(landscape, v(840, 541))
assert(created == 5 and switches == 15)
"""
        subprocess.run(['lua', '-'], input=script, text=True, check=True)

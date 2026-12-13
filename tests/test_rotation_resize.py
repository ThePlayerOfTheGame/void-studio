"""Exercise the touch plugin's simulator calls with the POCO's measured rotation sequence."""
from pathlib import Path
import shutil
import subprocess
import unittest
from unittest.mock import MagicMock, patch

if __package__:
    from .test_mobile_display import fill, window
else:
    from test_mobile_display import fill, window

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


class MobileRotationTests(unittest.TestCase):
    portrait, landscape = (648, 874), (840, 480)
    size = (960, 1300)

    def setUp(self):
        self.main = window(*self.size, name='Place - Roblox Studio', depth=1, id=1)
        self.view = window(*self.portrait, y=120)
        self.now, self.generation = 10.0, 1
        self.xd = MagicMock()
        self.xd.size.return_value = self.size
        self.xd.tree.return_value = [self.main, self.view]
        self.reports = []
        for p in (patch.object(fill.time, 'monotonic', lambda: self.now),
                  patch.object(fill.time, 'sleep', self.advance),
                  patch.object(fill, 'mode_generation', lambda: self.generation),
                  patch.object(fill, 'display', return_value=self.xd),
                  patch.object(fill, 'TREE_AT', [self.now]),
                  patch.object(fill, 'uncover'), patch.object(fill, 'SIDE', 0),
                  patch.object(fill, 'report_page', lambda *r: self.reports.append(r))):
            p.start()
            self.addCleanup(p.stop)
        self.fit = fill.MobileFit()
        self.poll(self.portrait)
        self.advance(3)
        self.poll(self.portrait)
        self.assertTrue(self.fit.fitted)
        self.reports.clear()

    def advance(self, seconds):
        self.now += seconds

    def poll(self, target):
        self.fit.step([self.main, self.view], target, self.size, self.main, generation=self.generation)

    def test_timed_out_crop_does_not_prevent_retry_after_rotation(self):
        self.view = window(600, 500, y=120)
        self.poll(self.portrait)
        want = self.fit.pending
        self.assertEqual(want, (1024, 1696))
        self.advance(8)
        self.poll(self.portrait)
        self.assertEqual(self.reports[-1][:2], (self.size, 'crop 0 120 600 500'))

        self.view = window(*self.landscape, y=120)
        self.poll(self.landscape)
        self.view = window(600, 500, y=120)
        self.xd.tree.return_value = [self.main, self.view]
        self.poll(self.portrait)
        self.assertEqual(self.fit.pending, want)

    def test_rotation_during_dialog_check_cancels_landscape_grow(self):
        def rotate_back(tree, main):
            self.generation += 1
            return None

        self.view = window(*self.landscape, x=150, y=120)
        with patch.object(fill, 'dialog_window', side_effect=rotate_back):
            self.poll(self.landscape)
        self.assertEqual(self.reports, [])
        self.assertIsNone(self.fit.pending)

    def test_grow_timeout_survives_round_trip_before_acknowledgement(self):
        self.view = window(*self.landscape, x=150, y=120)
        self.poll(self.landscape)
        want = self.fit.pending
        self.assertEqual(want, (1008, 1300))
        self.advance(0.1)
        self.poll(self.portrait)
        self.advance(0.1)
        self.poll(self.landscape)
        self.advance(8)
        self.poll(self.landscape)
        self.assertIn((self.size, want), self.fit.timed_out)
        self.assertIsNone(self.fit.pending)
        self.assertEqual([r[0] for r in self.reports].count(want), 1)

    def test_rapid_rotations_reuse_usable_screen(self):
        for target in (self.landscape, self.portrait, self.landscape, self.portrait):
            self.generation += 1
            self.view = window(*target, y=120)
            self.poll(target)
            self.assertTrue(self.fit.quick and self.fit.fitted)
            self.advance(0.05)
        self.assertEqual([r[0] for r in self.reports], [self.size] * 4)
        self.assertEqual(len(self.fit.done), 2)

    def test_new_portrait_mode_interrupts_each_landscape_settle(self):
        def rotate_back():
            self.generation += 1
            return [self.main, window(*self.landscape, y=120)]

        self.xd.tree.side_effect = rotate_back
        for turn in range(2):
            self.generation += 1
            self.poll(self.landscape)
            self.assertEqual(len(self.reports), turn)
            self.assertIsNone(self.fit.pending)
            self.poll(self.portrait)
            self.assertEqual(self.reports[-1][:2], (self.size, 'crop 0 120 648 874'))
        self.assertEqual(self.xd.tree.call_count, 2)
        self.assertLess(self.now - 13, 0.1)

    def test_settle_rejects_missing_replaced_or_resized_geometry(self):
        new_main = window(*self.size, name=self.main.name, depth=1, id=7)
        new_view = window(*self.landscape, y=120, id=8)
        for tree, size in (([self.main], self.size), ([self.view], self.size),
                           ([new_main, self.view], self.size), ([self.main, new_view], self.size),
                           ([self.main, self.view], (1300, 960))):
            with self.subTest(ids=[w.id for w in tree], size=size):
                self.xd.tree.return_value = tree
                self.xd.size.return_value = size
                self.poll(self.landscape)
                self.assertFalse(self.reports)
                self.assertIsNotNone(self.fit.settle)
                self.assertIsNone(self.fit.pending)
        self.assertEqual(self.xd.tree.call_count, 5)

    def test_rotation_does_not_promote_transient_frame_to_floor(self):
        self.view = window(*self.landscape, y=120)
        main = self.main
        self.main = window(1200, 1300, name=main.name, depth=1, id=1)
        self.poll(self.landscape)
        self.assertIsNone(self.fit.pending)
        self.main = main
        self.poll(self.landscape)
        self.assertTrue(self.fit.fitted)
        self.assertEqual(self.fit.floor, (0, 0))

    def test_successful_layout_cache_evicts_oldest_target(self):
        for width in range(650, 660):
            target = (width, 874)
            self.view = window(*target, y=120)
            self.poll(target)
        self.assertEqual(len(self.fit.done), 8)
        self.assertNotIn((self.main.id, self.portrait, 'place'), self.fit.done)
        self.assertIn((self.main.id, target, 'place'), self.fit.done)

    def test_changing_target_keeps_outstanding_request(self):
        self.view = window(*self.landscape, x=150, y=120)
        self.poll(self.landscape)
        want, changed = self.fit.pending, self.fit.changed
        self.assertIsNotNone(want)
        self.advance(0.1)
        self.view = window(*self.portrait, y=120)
        self.poll(self.portrait)
        self.assertEqual((self.fit.pending, self.fit.changed), (want, changed))
        self.assertEqual(len(self.reports), 1)
        self.advance(8)
        self.poll(self.portrait)
        self.assertTrue(self.fit.fitted)
        self.assertEqual(self.reports[-1][0], self.size)

    def test_panel_move_during_park_cancels_follow_up_font_and_placement(self):
        def move(*args, **kwargs):
            fill.TOOL_WINDOW['x'] += 80

        size = (316, 510)
        with patch.dict(fill.TOOL_WINDOW, size=size, x=724, slot=352, row=518, park_at=50, busy=True), \
                patch.object(fill, 'TOOL_PANELS', ('Properties', 'Explorer')), \
                patch.object(fill, 'combined_panels', return_value=set()), \
                patch.object(fill.MENUS, 'ask', side_effect=move) as ask:
            fill.park_tool_windows(size)
            ask.assert_called_once()
            self.assertFalse(fill.TOOL_WINDOW['busy'])
            self.assertEqual(fill.TOOL_WINDOW['park_at'], 0)

    def test_publish_uses_current_strip_on_rotation_and_desktop(self):
        mode = ['mobile', '648', '874', '1080', '2205']
        with patch.dict(fill.TOOL_WINDOW), patch.object(fill, 'LAST_SCREEN', None), \
                patch.object(fill, 'SIDE', 500), patch.object(fill, 'write_screen', return_value=True) as write, \
                patch.object(fill, 'strip_layout', side_effect=[(400, 200, 600, 1.5, 300, 500), None]):
            fill.update_tool_geometry(mode, (1920, 1300))
            write.assert_called_once_with(1520, 1300)
            fill.update_tool_geometry(['desktop'], (1920, 1300))
            write.assert_called_with(1920, 1300)
            self.assertEqual(write.call_count, 2)

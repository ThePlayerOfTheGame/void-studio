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
        transfer = off.index("combinedMade = paneCombinedMade && (combinedShown(activity) || (pinnedEdit && pairTab(chromeTab)));")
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

    def test_poco_turn_keeps_screen_while_prior_surface_is_visible(self):
        # Replay the old portrait image seen just after the Android rails switch.
        self.size = (3160, 889)
        self.main = window(1016, 889, name=self.main.name, depth=1, id=1)
        self.view = window(664, 734, x=169, y=50)
        target = (634, 438)
        with patch.object(fill, 'SIDE', 2144), patch.object(fill, 'TABLET', False), \
                patch.object(fill, 'log_timing') as timing:
            self.poll(target)
            self.xd.tree.assert_not_called()
            self.advance(1.6)
            self.poll(target)
            self.assertIsNone(self.fit.pending)
            self.view = window(922, 637, x=14, y=50)
            self.poll(target)
            self.assertEqual(self.reports[-1][:2], (self.size, 'crop 14 50 922 637'))
            self.assertEqual((self.fit.attempts, self.fit.grow_attempts), (0, 0))
            self.assertIn('refit ready', timing.call_args.args[0])

    def test_tablet_turn_keeps_the_screen_it_has(self):
        # The Pixel Tablet's turn to sideways: the old upright picture in a view whose aspect the new target does not
        # have. Refitted, the screen went to 803 pixels high and back, black each time.
        self.size = (2848, 1300)
        self.main = window(960, 1300, name=self.main.name, depth=1, id=1)
        self.view = window(861, 996, x=50, y=60)
        target = (430, 414)
        with patch.object(fill, 'SIDE', 1888), patch.object(fill, 'TABLET', True), patch.object(fill, 'log_timing'):
            self.poll(target)
            self.advance(3)
            self.poll(target)
            self.assertIsNone(self.fit.pending)
            self.assertEqual((self.fit.attempts, self.fit.grow_attempts), (0, 0))
            self.assertEqual(self.reports[-1][:2], (self.size, 'crop 50 60 861 996'))

    def test_offline_tablet_grows_both_rows_even_when_view_already_fits(self):
        self.size = (2536, 600)
        self.main = window(1032, 600, name=self.main.name, depth=1, id=1)
        self.view = window(640, 444, x=100, y=60)
        with patch.object(fill, 'SIDE', 1504), patch.object(fill, 'TABLET', True), \
                patch.object(fill, 'log_timing'), patch.object(fill, 'side_for', return_value=1888):
            self.poll((640, 444))
            self.advance(3)
            self.poll((640, 444))
            self.assertEqual(self.fit.pending, (2920, 1300))

    def test_tablet_turn_still_refits_a_screen_far_too_small(self):
        # Opened offline the screen was 600 pixels high: upright, the view's picture was 366 wide for a 640 wide
        # device.
        self.size = (2536, 600)
        self.main = window(1032, 600, name=self.main.name, depth=1, id=1)
        self.view = window(366, 444, x=300, y=60)
        target = (640, 777)
        with patch.object(fill, 'SIDE', 1504), patch.object(fill, 'TABLET', True), patch.object(fill, 'log_timing'):
            self.poll(target)
            self.advance(3)
            self.poll(target)
            self.assertIsNotNone(self.fit.pending)
            self.assertGreater(self.fit.pending[1], 900)

    def tablet_turned_upright(self):
        """The Pixel Tablet just turned upright: the device already 936 x 1082, still at the wide view's top."""
        self.size = (2848, 1300)
        self.main = window(960, 1300, name=self.main.name, depth=1, id=1)
        self.view = window(936, 1082, x=14, y=451)
        for p in (patch.object(fill, 'SIDE', 1888), patch.object(fill, 'TABLET', True),
                  patch.object(fill, 'log_timing')):
            p.start()
            self.addCleanup(p.stop)
        self.poll((640, 740))

    def test_tablet_screen_does_not_grow_for_a_view_on_its_way_to_its_place(self):
        self.tablet_turned_upright()
        self.assertIsNone(self.fit.pending)
        self.advance(0.4)
        self.view = window(936, 1082, x=14, y=195)
        self.poll((640, 740))
        self.assertIsNone(self.fit.pending)
        self.assertEqual(self.reports[-1][:2], (self.size, 'crop 14 195 936 1082'))

    def test_tablet_screen_still_grows_for_a_view_that_stays_past_it(self):
        self.tablet_turned_upright()
        self.advance(1.6)
        self.poll((640, 740))
        self.assertEqual(self.fit.pending, (2848, 1545))

    def test_short_landscape_start_makes_room_for_portrait_panels_once(self):
        self.fit = fill.MobileFit()
        self.size = (3264, 792)
        self.main = window(960, 792, name=self.main.name, depth=1, id=1)
        self.view = window(922, 637, x=14, y=62)
        target = (634, 438)
        mode = 'mobile 648 524 1080 874 154 34 154 1670 154'.split()
        with patch.dict(fill.os.environ, SD_LOW_MEMORY='1', SD_DPI='96'), \
                patch.object(fill, 'SIDE', 2304), patch.object(fill, 'TABLET', False), \
                patch.object(fill, 'LOW_MEM_2', False), patch.object(fill, 'log_timing'), \
                patch.dict(fill.TOOL_WINDOW, size=(236, 386), slot=576, mode=mode), \
                patch.object(fill, 'strip_slots', return_value={'wide': 576}):
            self.poll(target)
            self.advance(2.1)
            self.poll(target)
            self.assertEqual(self.fit.pending, (3264, 1300))
            self.size = self.fit.pending
            self.main = window(960, 1300, name=self.main.name, depth=1, id=1)
            self.advance(3.1)
            self.poll(target)
            self.assertTrue(self.fit.fitted)
            self.view = window(788, 637, x=60, y=62)
            self.poll((648, 524))
            self.assertIsNone(self.fit.pending)
            side, slot, row, _, width, height = fill.strip_layout(mode, self.size[1])
            self.assertEqual((side, slot), (2304, 576))
            self.assertGreaterEqual(width, 390)
            self.assertLessEqual(height + fill.tool_chrome()[1], row - 8)

    def test_panel_room_respects_memory_budget_and_toolbox_minimum(self):
        for tier, width in [('2', 960), ('1', 1600)]:
            with self.subTest(tier=tier), patch.dict(fill.os.environ, SD_LOW_MEMORY=tier, SD_DPI='96'), \
                    patch.object(fill, 'SIDE', 2304), patch.object(fill, 'TABLET', False), \
                    patch.dict(fill.TOOL_WINDOW, slot=576):
                self.fit = fill.MobileFit()
                self.size = (width + 2304, 792)
                self.main = window(width, 792, name=self.main.name, depth=1, id=1)
                self.view = window(922, 637, x=14, y=62)
                self.poll((634, 438))
                self.assertIsNone(self.fit.pending)
                self.advance(2.1)
                self.poll((634, 438))
                self.assertIsNone(self.fit.pending)
                self.assertEqual(fill.panel_window_size('Toolbox', (236, 386)), (288, 386))
                self.assertEqual(fill.panel_window_size('Toolbox', (400, 640)), (400, 640))

    def test_phone_strip_does_not_move_when_rail_changes_aspect(self):
        with patch.dict(fill.TOOL_WINDOW, size=(320, 410), slot=536), \
                patch.dict(fill.STRIP_SLOTS, {'wide': 536, 'tall': 320}), \
                patch.object(fill, 'TABLET', False), patch.object(fill, 'LOW_MEM_2', False):
            for m in ('mobile 648 714 1080 1190', 'mobile 634 438 1056 730', 'mobile 1072 438 1786 730'):
                side, slot, _, _, width, _ = fill.strip_layout(m.split(), 889)
                self.assertEqual((side, slot), (2144, 536))
                self.assertLessEqual(width + fill.tool_chrome()[0] + 8, slot)

    def test_unidentified_dock_does_not_flash_as_a_dialog_on_turn(self):
        dock = window(345, 368, x=440, y=120, name='RobloxStudio', depth=1, id=8)
        self.view = window(*self.landscape, y=120)
        with patch.object(fill, 'SIDE', 2100), patch.object(fill, 'log_timing'), \
                patch.object(fill, 'dialog_open', return_value=True), \
                patch.object(fill, 'dialog_settled', return_value=True), \
                patch.object(fill, 'dialog_window', return_value=dock), \
                patch.object(fill.DIALOG, 'read', return_value=None), \
                patch.object(fill.DIALOG, 'reading', return_value=True):
            self.poll(self.landscape)
            self.assertFalse(self.reports)
            self.advance(1.6)
            self.poll(self.landscape)
            self.assertIn('dialog', self.reports[-1][1])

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

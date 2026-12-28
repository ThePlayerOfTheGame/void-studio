"""Regression coverage for memory bounds and readiness during mode transitions."""
import importlib.util
import io
import re
import json
import os
from pathlib import Path
import sys
import tempfile
import types
import unittest
from unittest.mock import MagicMock, patch
from urllib.error import HTTPError
from urllib.request import Request, urlopen

SCRIPT = Path(__file__).resolve().parents[1] / 'studio/src/main/assets/scripts/fill.py'
spec = importlib.util.spec_from_file_location('mobile_fill', SCRIPT)
fill = importlib.util.module_from_spec(spec)
with patch.dict(sys.modules, {'xlib': types.ModuleType('xlib')}):
    spec.loader.exec_module(fill)
    import studiolog, studiodialogs, webview2  # noqa: E402  (fill.py's sibling modules, found on the path it adds)


def window(w, h, *, x=0, y=0, name=None, depth=2, id=2):
    return types.SimpleNamespace(w=w, h=h, x=x, y=y, name=name, cls='', depth=depth, popup=False,
                                 id=id, viewable=True, geometry=lambda: (x, y, w, h))


class TracerSchedulingTests(unittest.TestCase):
    def attempt(self, name='libproot.so', allowed=(0, 2, 3), enabled=True, uid=None):
        def read(path):
            if path == '/proc/self/status':
                return io.StringIO('TracerPid: 77')
            if path == '/proc/77/comm':
                return io.StringIO(name)
            if path.startswith('/sys/devices/system/cpu/cpu'):
                return io.StringIO('1700000' if 'cpu0/' in path else '2800000')
            self.fail(path)

        with patch.object(fill.os.path, 'isfile', return_value=enabled), \
                patch.object(fill, 'open', side_effect=read, create=True), \
                patch.object(fill.os, 'stat', return_value=types.SimpleNamespace(st_uid=os.getuid() if uid is None else uid)), \
                patch.object(fill.os, 'sched_getaffinity', return_value=set(allowed)), \
                patch.object(fill.os, 'sched_setaffinity') as apply:
            fill.prefer_fast_tracer()
            return apply

    def test_only_tracer_on_allowed_big_cores(self):
        self.attempt().assert_called_once_with(77, {2, 3})
        self.attempt(enabled=False).assert_not_called()
        self.attempt(name='other').assert_not_called()
        self.attempt(uid=os.getuid() + 1).assert_not_called()
        self.attempt(allowed=(0, 3)).assert_not_called()
        self.attempt(allowed=(2, 3)).assert_not_called()


class PlayDiagnosticsTests(unittest.TestCase):
    def test_edit_ready_releases_play_without_reusing_client_as_edit_size(self):
        with tempfile.TemporaryDirectory() as d, patch.object(fill, 'CROP', d + '/crop'), \
                patch.object(fill, 'play_trace'), patch.object(fill, '_last_play_crop', None), \
                patch.object(fill, 'note_edit_view') as remember:
            crop = 'screen 3120 1829\ncrop 258 50 486 762\npage place\nui 1\n'
            Path(fill.CROP).write_text(crop + 'play 1\ntesting 1\ncaption My place\n')
            fill.publish_edit_ready()
            self.assertEqual(Path(fill.CROP).read_text(), crop + 'play 0\ntesting 0\ncaption My place\n')
            remember.assert_not_called()
            fill.publish_edit_ready()
            fill.play_trace.assert_called_once()

    def test_only_layout_changes_are_traced_without_titles_or_scripting_content(self):
        with tempfile.TemporaryDirectory() as d, patch.object(fill, 'CROP', d + '/crop'), \
                patch.object(fill, 'PLAY_LOG', d + '/trace'), patch.object(fill, '_last_play_crop', None), \
                patch.object(fill, 'note_edit_view'):
            crop = 'screen 800 600\ncrop 10 20 640 400\nplay 1\ntesting 1\n'
            fill.report(crop + 'caption Private Name\ntabs script source\n')
            fill.report(crop + 'caption Another title\n')
            fill.report('crop off\nplay 0\ntesting 0\n')
            lines = Path(fill.PLAY_LOG).read_text().splitlines()
            self.assertEqual(len(lines), 2)
            self.assertIn('crop 10 20 640 400', lines[0])
            self.assertIn('crop off play 0 testing 0', lines[1])
            self.assertNotRegex(' '.join(lines), 'caption|title|Private|script source')

    def test_stop_trace_distinguishes_success_timeout_and_keyboard_fallback(self):
        for result, status, fallback in (({'ok': True}, 'ok', False),
                                         (None, 'no-reply', False),
                                         ({'ok': False, 'found': False}, 'missing', True),
                                         ({'ok': False, 'found': True}, 'failed', False)):
            with self.subTest(status=status), patch.object(fill, 'read_command', return_value='stop'), \
                    patch.object(fill, 'clear_command'), patch.object(fill, 'dialog_let_go'), \
                    patch.object(fill, 'CONTROLS') as controls, patch.object(fill, 'display') as display, \
                    patch.object(fill.MENUS, 'ask', return_value=result), patch.object(fill, 'play_trace') as trace:
                fill.handle_command([])
                controls.set_paused.assert_called_once_with(True)
                expected = ['stop-received', 'stop-action ' + status]
                if fallback:
                    expected.append('stop-fallback-shift-f5')
                self.assertEqual([call.args[0] for call in trace.call_args_list], expected)
                self.assertEqual(display.return_value.press.called, fallback)

    def test_diagnostic_write_failure_is_nonfatal(self):
        with patch.object(fill, 'PLAY_LOG', '/dev/null/no-directory'):
            fill.play_trace('stop-received')


class RenderWindowTests(unittest.TestCase):
    def test_simulator_does_not_chase_temporary_dock_size(self):
        with patch.object(fill, 'RENDER_SIZES', [(108, 93)]), patch.object(fill, 'EDIT_VIEW', [None]), \
                patch.object(fill, 'mode_changed') as changed:
            for crop in ('410 353', '108 93', '409 353', '108 93'):
                fill.note_edit_view('crop 276 50 ' + crop + '\npage place\nplay 0\n')
                self.assertEqual(fill.EDIT_VIEW[0], (108, 93))
            changed.assert_called_once()

    def test_tiny_landscape_surface_is_recognized_during_rotation(self):
        picture = window(123, 73, x=188, y=84)
        noise = window(131, 74, x=10, y=82)
        with patch.object(fill, 'RENDER_SIZES', [(108, 161), (123, 73)]):
            self.assertIs(fill.view_window([noise, picture]), picture)
            self.assertIs(fill.play_view([noise, picture], record=False), picture)
        self.assertIsNone(fill.view_window([noise, picture]))

    def test_resize_targets_only_the_measured_child_and_stops_when_matched(self):
        with tempfile.TemporaryDirectory() as directory, patch.object(fill, 'SIDE', 2816), \
                patch.object(fill, 'LAST_SCREEN', ((3792, 239), 2816)), \
                patch.object(fill, 'SCREEN', str(Path(directory) / 'screen')), \
                patch.object(fill, 'RENDER_SIZES', [(123, 73)]):
            fit = fill.MobileFit()
            fit.resize_picture((184, 50, 594, 353), (123, 73), 1)
            self.assertEqual(Path(fill.SCREEN).read_text(), '976 239\n184 50 594 353 123 73\n')
            with patch.object(fill, 'write_screen') as writer:
                fit.resize_picture((184, 50, 594, 353), (123, 73), 1.2)
                fit.resize_picture((184, 50, 123, 73), (123, 73), 2)
                fit.resize_picture((184, 50, 123, 73), (108, 161), 3)
                writer.assert_not_called()


    def test_lavapipe_auto_uses_scaled_mobile_viewport(self):
        mode = 'mobile 486 634 1080 1409 158 34 158 1837 158'.split()
        size = (3088, 1300)
        with patch.dict(os.environ, SD_RES_SCALE='0', SD_DPI='96',
                        VK_ICD_FILENAMES='/usr/share/vulkan/icd.d/lvp_icd.aarch64.json'), \
                patch.object(fill, 'TOOL_WINDOW', fill.TOOL_WINDOW.copy()), \
                patch.object(fill, 'SIDE', 0), patch.object(fill, 'RENDER_SIZES', []), \
                patch.object(fill, 'screen') as screen:
            fill.update_tool_geometry(mode, size, place=True)
            screen.assert_called_with((3088, 800))
            self.assertEqual(fill.RENDER_SIZES, [(486, 634)])
            fill.update_tool_geometry(mode, size, place=False)
            screen.assert_called_with(size)
            self.assertEqual(fill.RENDER_SIZES, [])
            os.environ['VK_ICD_FILENAMES'] = 'panfrost_icd.aarch64.json'
            self.assertEqual(fill.studio_window_size(mode, size, True), (3088, 800))
            os.environ['SD_RES_SCALE'] = '100'
            self.assertEqual(fill.studio_window_size(mode, size, True), size)
            os.environ.update(SD_RES_SCALE='0', VK_ICD_FILENAMES='freedreno_icd.aarch64.json')
            self.assertEqual(fill.studio_window_size(mode, size, True), size)

    def test_manual_resolution_bounds_window_only(self):
        size = (3776, 1560)
        mode = 'mobile 108 161 1080 1610'.split()
        with patch.dict(os.environ, SD_RES_SCALE='10', SD_DPI='96', VK_ICD_FILENAMES='freedreno_icd.aarch64.json'):
            self.assertEqual(fill.studio_window_size(mode, size, True), (3776, 327))
            self.assertEqual(fill.studio_window_size(mode, size, False), size)
            self.assertEqual(fill.studio_window_size(mode[:3], size, True), size)
            os.environ['SD_RES_SCALE'] = '50'
            self.assertEqual(fill.studio_window_size('mobile 540 805 1080 1610'.split(), size, True), (3776, 971))
            for scale in ('0', '100', 'invalid'):
                os.environ['SD_RES_SCALE'] = scale
                self.assertEqual(fill.studio_window_size(mode, size, True), size)


class MobileDisplayTests(unittest.TestCase):
    def setUp(self):
        self.now = 10.0
        self.reports = []
        self.fit = fill.MobileFit()
        self.stack = []
        for p in [patch.object(fill.time, 'monotonic', lambda: self.now),
                  patch.object(fill, 'report_page', lambda *r: self.reports.append(r)),
                  patch.object(fill, 'uncover'), patch.dict(os.environ, SD_LOW_MEMORY='1')]:
            p.start()
            self.addCleanup(p.stop)

    def step(self, size, view, target=(810, 1521), page='place'):
        main = window(*size, name='Place - Roblox Studio', depth=1, id=1)
        self.fit.step([main, view], target, size, main, page, True)
        self.now += 4
        return self.reports[-1]

    def test_accessory_keeps_landscape_strip_until_pane_closes(self):
        mode = 'mobile 634 438 1056 730 0 0 154 730 154'.split()
        with patch.dict(fill.STRIP_SLOTS, {'wide': 704, 'tall': 376}), patch.object(fill, 'combined_panels') as panels:
            panels.return_value = {'!accessoryPane'}
            self.assertEqual(fill.strip_layout(mode, 680)[:2], (2816, 704))
            panels.return_value = set()
            self.assertLess(fill.strip_layout(mode, 680)[1], 704)

    def test_accessory_pane_waits_for_simulator_without_moving_strip(self):
        main = window(1120, 1300, name='Place - Roblox Studio', depth=1, id=1)
        with patch.object(fill, 'SIDE', 2816), patch.object(fill, 'combined_panels', return_value={'!accessoryPane'}):
            self.fit.step([main, window(1096, 500, x=14, y=120)], (634, 438), (3936, 1300), main)
            self.now += 4
            for height in (500, 600, 720, 757):
                view = window(1096, height, x=14, y=120)
                self.fit.step([main, view], (634, 438), (3936, 1300), main, 'place', True)
                self.assertIsNone(self.fit.pending)
                self.assertEqual(self.reports[-1][1], 'crop 14 120 1096 %d' % height)
                self.now += 4

    def test_a_tab_left_while_its_window_loaded_is_filled_behind_and_stays_behind(self):
        size, view = (1080, 2028), window(623, 679, x=0, y=249)
        late = window(600, 800, x=40, y=60, name='Beta Features', depth=1, id=7)
        late.cls = 'steam_app_default'
        screen = MagicMock()
        info = {'settings': True, 'hwnd': 100, 'rect': [0, 0, 600, 800]}
        state = {'id': None, 'hwnd': None, 'asked': self.now - 8, 'asked_kind': 'Beta Features', 'claimed': None,
                 'dropped': False, 'closing': None, 'lowered': None, 'before': frozenset(), 'away': True,
                 'seen': (None, 0.0), 'shown': None, 'ready': 0.0}
        with patch.dict(fill.SETTINGS, state), patch.object(fill.DIALOG, 'tabs', {}), \
                patch.object(fill.DIALOG, 'read', return_value=info), \
                patch.object(fill.DIALOG, 'reading', return_value=True), \
                patch.object(fill.MENUS, 'ask', return_value={'ok': True, 'rect': [5600, 60, 600, 800]}), \
                patch.object(fill, 'display', return_value=screen), \
                patch.object(fill, 'dialog_room', return_value=(600, 800, 29)):
            for _ in range(3):
                main = window(*size, name='Place - Roblox Studio', depth=1, id=1)
                self.fit.step([late, main, view], (810, 1521), size, main, 'place', True)
                self.now += 1
            self.assertEqual((fill.SETTINGS['id'], fill.SETTINGS['away']), (7, True))
        screen.lower.assert_called_once_with(7)
        self.assertTrue(self.reports)
        self.assertEqual([r for r in self.reports if len(r) > 4], [])   # the dialog itself is never reported

    def test_a_dialog_qt_put_off_the_screen_is_moved_through_windows(self):
        # Studio's drop-down lists open from where Windows has the dialog, which a move of the X window alone left.
        size, view = (2128, 1300), window(623, 679, x=0, y=249)
        dialog = window(684, 1083, x=-7, y=140, name='Roblox Studio', depth=1, id=7)
        dialog.cls = 'steam_app_default'
        screen, asked = MagicMock(), []
        screen.size.return_value = size
        state = {'id': None, 'hwnd': None, 'asked': self.now - 1, 'asked_kind': 'studio', 'claimed': None,
                 'dropped': False, 'closing': None, 'lowered': None, 'before': frozenset(), 'away': False,
                 'seen': (None, 0.0), 'shown': None, 'ready': 0.0}

        def ask(command, *args):
            asked.append(command)
            return {'ok': True}
        for info in ({'settings': True, 'hwnd': 100, 'rect': [-7, 140, 684, 1083]},
                     {'settings': True, 'rect': [-7, 140, 684, 1083]}):   # no HWND: the X window is all there is
            asked.clear()
            screen.reset_mock()
            with patch.dict(fill.SETTINGS, state), patch.object(fill.DIALOG, 'tabs', {}), \
                    patch.object(fill.DIALOG, 'read', return_value=info), \
                    patch.object(fill.DIALOG, 'reading', return_value=False), \
                    patch.object(fill.MENUS, 'ask', side_effect=ask), patch.object(fill, 'SIDE', 1408), \
                    patch.object(fill, 'display', return_value=screen):
                main = window(728, 1312, x=-4, y=-34, name='Place - Roblox Studio', depth=1, id=1)
                self.fit.step([dialog, main, view], (648, 874), size, main, 'place', True)
            if 'hwnd' in info:
                self.assertIn('moveto 100 18 108', asked)
                screen.move.assert_not_called()
            else:
                screen.move.assert_called_once_with(7, 18, 108)

    def test_fixed_surface_never_causes_unbounded_growth(self):
        size = (1080, 2028)
        for _ in range(20):
            # A stale surface stays small even after a resize (old code grew forever here).
            report = self.step(size, window(400, 300, x=10, y=200))
            size = report[0]
            self.assertLessEqual(size[0] * size[1], 2_500_000)
        self.assertLessEqual(self.fit.attempts, 3)
        self.assertTrue(report[1].startswith('crop '))
        self.assertNotEqual(report[1], 'crop off')

    def test_unacknowledged_grow_is_bounded(self):
        size, target = (960, 1300), (1000, 874)
        for x, expected in ((90, 1), (120, 2), (150, 2)):
            for _ in range(30):
                self.step(size, window(*target, x=x, y=120), target)
            self.assertEqual(self.fit.grow_attempts, expected)
            self.assertIsNone(self.fit.pending)
        self.assertEqual([r[0] for r in self.reports if r[0] != size], [(1104, 1300), (1136, 1300)])
        self.assertEqual(self.fit.attempts, 0)

    def test_unacknowledged_resize_waits_for_geometry_change(self):
        size = (1080, 2028)
        for _ in range(12):
            self.step(size, window(623, 1679, y=249))
        self.assertEqual(self.fit.attempts, 1)
        self.step(size, window(600, 1600, y=249))
        self.assertEqual(self.fit.attempts, 2)

    def test_viewport_overflow_uses_crop_slack_on_both_axes(self):
        size, target = (960, 1300), (648, 874)
        for axis in (0, 1):
            for overflow in (8, 9, 10, 12, 13):
                with self.subTest(axis=axis, overflow=overflow):
                    self.fit = fill.MobileFit()
                    x, y = (312 + overflow, 120) if axis == 0 else (90, 426 + overflow)
                    view = window(*target, x=x, y=y)
                    self.step(size, view, target)
                    want, crop = self.step(size, view, target)[:2]
                    if overflow == 8:
                        self.assertEqual(want, size)
                        self.assertEqual(crop, 'crop 320 120 640 874' if axis == 0 else 'crop 90 434 648 866')
                    else:
                        self.assertGreaterEqual(want[axis], size[axis] + overflow)
                        self.assertEqual(want[1 - axis], size[1 - axis])
                        self.assertEqual(crop, 'crop off')
                    self.assertEqual(self.fit.floor, (0, 0))

    def test_wine_frame_keeps_twelve_pixels_of_slack(self):
        size, target = (960, 1300), (648, 874)
        view = window(*target, y=120)
        for overflow in (12, 13):
            main = window(960 + overflow, 1300, depth=1, id=1)
            for _ in range(2):
                self.fit.step([main, view], target, size, main)
                self.now += 4
            self.assertEqual(self.fit.grow_attempts, int(overflow > 12))
        self.assertEqual(self.fit.floor, (985, 0))

    def test_invalid_growth_does_not_poison_floor(self):
        size, target = (960, 1300), (648, 874)
        for width in (1900, 5000):
            main = window(width, size[1], depth=1, id=1)
            view = window(*target, y=120)
            for _ in range(2):
                self.fit.step([main, view], target, size, main)
                self.now += 4
            self.assertEqual(self.fit.floor, (0, 0))
            self.assertEqual(self.fit.grow_attempts, 0)
        self.step(size, window(600, 500, y=120), target)
        self.assertEqual(self.fit.attempts, 1)

    def test_tier_two_skips_frame_only_growth_with_usable_view(self):
        size, target = (720, 1100), (600, 800)
        main, view = window(740, 1100, depth=1, id=1), window(*target, y=120)
        with patch.dict(os.environ, SD_LOW_MEMORY='2'):
            for _ in range(3):
                self.fit.step([main, view], target, size, main)
                self.now += 4
        self.assertEqual(self.fit.grow_attempts, 0)
        self.assertTrue(self.fit.fitted)

    def test_rejected_crop_does_not_mark_fitted(self):
        size, target = (960, 1300), (648, 874)
        view = window(*target, y=120)
        self.step(size, view, target)
        with patch.object(fill, 'report_page', return_value=False):
            self.step(size, view, target)
        self.assertFalse(self.fit.fitted)
        self.assertFalse(self.fit.done)
        self.step(size, view, target)
        self.assertTrue(self.fit.fitted)

    def test_rejected_resize_does_not_consume_attempt(self):
        size = (960, 1300)
        for view in (window(600, 500, y=120), window(1000, 874, x=90, y=120)):
            self.fit = fill.MobileFit()
            self.step(size, view)
            with patch.object(fill, 'report_page', return_value=False) as report:
                self.step(size, view)
                report.assert_called_once()
                self.assertNotEqual(report.call_args.args[0], size)
            self.assertIsNone(self.fit.pending)
            self.assertEqual((self.fit.attempts, self.fit.grow_attempts), (0, 0))
            self.step(size, view)
            self.assertIsNotNone(self.fit.pending)

    def test_desktop_reset_clears_pending_and_busy(self):
        view = window(1000, 874, x=90, y=120)
        for _ in range(2):
            self.step((960, 1300), view)
        self.assertTrue(self.fit.busy())
        self.fit.quick = self.fit.fitted = True
        self.fit.settle = self.now
        self.fit.view_seen = (view.geometry(), self.now)
        self.fit.reset()
        self.assertFalse(self.fit.busy())
        self.assertFalse(self.fit.quick or self.fit.fitted)
        self.assertIsNone(self.fit.pending)
        self.assertIsNone(self.fit.settle)
        self.assertEqual(self.fit.view_seen, (None, 0.0))
        self.assertEqual(self.fit.grow_attempts, 0)

    def test_side_change_preserves_pending_and_uses_usable_width(self):
        size, target = (1360, 1300), (648, 874)
        def poll(side, size, view, target):
            main = window(size[0] - side, size[1], depth=1, id=1)
            with patch.object(fill, 'SIDE', side):
                self.fit.step([main, view], target, size, main)

        for _ in range(2):
            poll(400, size, window(*target, y=120), target)
            self.now += 4
        target = (800, 600)
        view = window(*target, x=100, y=742)
        self.fit.view_seen = (view.geometry(), self.now - 1)
        with patch.object(fill, 'side_for', return_value=480):
            poll(520, size, view, target)
        self.assertTrue(self.fit.quick)
        self.assertEqual(self.fit.view_seen, (None, 0.0))
        want = self.fit.pending
        self.assertEqual(want, (1392, 1354))
        self.now += 0.1
        poll(480, size, view, target)
        self.assertEqual(self.fit.pending, want)
        self.assertEqual(self.fit.grow_attempts, 1)
        # The total width grew by 32, the usable width by 72.
        view = window(872, 654, x=20, y=120)
        poll(480, want, view, target)
        self.assertEqual(self.fit.pending, want)
        self.now += 0.2
        poll(480, want, view, target)
        self.assertIsNone(self.fit.pending)
        self.assertTrue(self.fit.fitted)
        self.assertEqual(self.fit.grow_attempts, 1)

    def test_studio_minimum_height_does_not_start_a_resize_and_grow_loop(self):
        # POCO F1: while its panels were still docked Studio's window stayed 1393 high whatever the screen. Each
        # resize asked for ~1050, the window overflowed, the screen grew back, and the strip's width (SIDE, which
        # follows the screen's height) changed the key, so the attempts never counted past 1.
        size, changes = (1824, 1468), 0
        for _ in range(30):
            side = 864 if size[1] > 1200 else 720
            main = window(size[0] - side + 8, max(1393, size[1] + 34), x=-4, y=-34,
                          name='Place - Roblox Studio', depth=1, id=1)
            view = window(main.w - 308, main.h - 194, x=4, y=134)
            with patch.object(fill, 'SIDE', side):
                self.fit.step([main, view], (648, 874), size, main, 'place', True)
            self.now += 4
            if self.reports[-1][0] != size:
                size, changes = self.reports[-1][0], changes + 1
        self.assertLessEqual(changes, 4)
        self.assertGreaterEqual(size[1], 1393 - 34 + 12)
        self.assertTrue(self.reports[-1][1].startswith('crop '))

    def test_back_from_a_play_test_keeps_the_fitted_screen(self):
        # POCO F1: every return to editing resized four times, to end at the screen it had before Play (Studio's
        # least window size keeps the view from an exact fit, and the new key started the attempts again).
        def studio(size):
            main = window(max(1100, size[0] - 600 + 8), max(1322, size[1] + 34), x=-4, y=-34,
                          name='Place - Roblox Studio', depth=1, id=1)
            return main, window(main.w - 308, main.h - 194, x=4, y=134)

        def run(steps, size, playing):
            for _ in range(steps):
                main, view = studio(size)
                with patch.object(fill, 'SIDE', 600), patch.object(fill, 'PLAY', playing), \
                        patch.object(fill, 'play_view', lambda *a: view):
                    self.fit.step([main, view], (648, 874), size, main, 'place', True)
                self.now += 4
                size = self.reports[-1][0]
            return size

        fitted = run(25, (1872, 1014), False)
        self.assertTrue(self.reports[-1][1].startswith('crop '))
        before = len({r[0] for r in self.reports})
        self.assertEqual(run(6, fitted, True), fitted)
        self.assertEqual(run(25, fitted, False), fitted)
        self.assertEqual(len({r[0] for r in self.reports}), before)   # no size asked for on the way back

    def test_pending_resize_not_reissued_while_wine_catches_up(self):
        view = window(623, 1679, x=0, y=249)
        self.step((1080, 2028), view)
        requested = self.step((1080, 2028), view)[0]
        self.now -= 3.5
        before = len(self.reports)
        self.step((1080, 2028), view)
        self.assertEqual(len(self.reports), before)
        self.assertNotEqual(requested, (1080, 2028))

    def test_landscape_screen_for_an_upright_phone_goes_back_upright(self):
        # The simulated phone (the view) already has the target's shape, letterboxed in a wide viewport: the
        # screen used to stay 1912x540 for good.
        view = window(229, 336, x=980, y=132)
        self.step((1912, 540), view, target=(648, 946))
        report = self.step((1912, 540), view, target=(648, 946))
        self.assertGreater(report[0][1], report[0][0])
        self.assertEqual(report[1], 'crop off')

    def test_fitted_view_uses_actual_rectangle_without_cutting_ui(self):
        view = window(822, 1533, x=0, y=240)
        self.step((1280, 1880), view)
        report = self.step((1280, 1880), view)
        self.assertEqual(report[1], 'crop 0 240 822 1533')
        self.assertEqual(self.fit.attempts, 0)

    def test_crop_follows_the_picture_inside_studio_frame_offset(self):
        # Studio's frame and title bar sit above and left of the screen: the 3D view is drawn 4 px left and
        # 30 px up of the position its surface reports, so the crop must be taken from the picture.
        main = window(1304, 1190, x=-4, y=-30, name='Place - Roblox Studio', depth=1, id=1)
        view = window(556, 971, x=367, y=132)
        for playing in (False, True):
            with patch.object(fill, 'PLAY', playing):
                self.fit.step([main, view], (648, 1131), (1296, 1178), main, 'place', True)
                self.now += 4
                self.fit.step([main, view], (648, 1131), (1296, 1178), main, 'place', True)
                self.assertEqual(self.reports[-1][1], 'crop 363 102 556 971')

    def test_home_preview_does_not_grow_framebuffer(self):
        for _ in range(10):
            report = self.step((1080, 2028), window(125, 125), page='home')
            self.assertEqual(report[:2], ((1080, 2028), 'crop off'))

    def test_phone_aspect_survives_studio_minimum_width(self):
        # Observed POCO F1 geometry: the 960px desktop leaves a 777px viewport,
        # even though the phone requested only 648px. Height must follow that width.
        view = window(777, 1229, x=180, y=89)
        target = (648, 1217)
        self.step((960, 1412), view, target=target)
        width, height = self.step((960, 1412), view, target=target)[0]
        self.assertAlmostEqual((width - 183) / (height - 183), target[0] / target[1], places=3)
        self.assertGreater(height, 1412)
        self.assertLessEqual(width * height, 2_000_000)

    def test_large_target_obeys_memory_and_dimension_limits(self):
        view = window(600, 800, x=10, y=200)
        self.step((1080, 2028), view, target=(10000, 20000))
        size = self.step((1080, 2028), view, target=(10000, 20000))[0]
        self.assertLessEqual(size[0] * size[1], 2_500_000)
        self.assertLessEqual(max(size), 4096)

    def test_play_does_not_grow_desktop_from_simulator_letterboxing(self):
        with patch.object(fill, 'PLAY', True):
            view = window(777, 1150, x=180, y=87)
            for _ in range(10):
                report = self.step((960, 1331), view, target=(648, 1080))
                self.assertEqual(report[:2], ((960, 1331), 'crop 180 87 777 1150'))
            self.assertEqual(self.fit.attempts, 0)

    def test_log_retains_play_end_after_readiness(self):
        with tempfile.TemporaryDirectory() as directory, patch.object(studiolog, 'LOGS', directory):
            path = Path(directory) / 'test_Studio_1_last.log'
            path.write_text('[StudioDroid] ui\n[StudioDroid] playstarting\n'
                            '[StudioDroid] play\n[StudioDroid] playend\n')
            self.assertEqual(fill.StudioLog().poll(), [b'ui', b'playstarting', b'play', b'playend'])

    def test_log_recovers_readiness_without_replaying_actions(self):
        with tempfile.TemporaryDirectory() as directory, patch.object(studiolog, 'LOGS', directory):
            path = Path(directory) / 'test_Studio_1_last.log'
            path.write_text('[StudioDroid] openfile\n[StudioDroid] ui\n')
            log = fill.StudioLog()
            self.assertEqual(log.poll(), [b'ui'])
            with path.open('a') as stream:
                stream.write('[StudioDroid] ui0\n[StudioDroid] places\n')
            self.assertEqual(log.poll(), [b'ui0', b'places'])
            path.write_text('[StudioDroid] ui\n')
            self.assertEqual(log.poll(), [b'ui'])

    def test_screen_size_is_published_for_the_windows_helper(self):
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / 'screen'
            size = (2024, 994)
            with patch.object(fill, 'SCREEN', str(path)), patch.object(fill, 'LAST_SCREEN', None), \
                    patch.object(fill, 'display', lambda: types.SimpleNamespace(size=lambda: size)):
                self.assertEqual(fill.screen(), size)
                self.assertEqual(path.read_text(), '2024 994\n')
                size = (1080, 2028)
                self.assertEqual(fill.screen(), size)
                self.assertEqual(path.read_text(), '1080 2028\n')

    def test_failed_screen_replace_is_retried(self):
        with tempfile.TemporaryDirectory() as directory, patch.object(fill, 'LAST_SCREEN', None), \
                patch.object(fill, 'SCREEN', str(Path(directory) / 'screen')):
            with patch.object(fill.os, 'replace', side_effect=OSError):
                fill.publish_screen((1300, 960), 400)
            self.assertIsNone(fill.LAST_SCREEN)
            fill.publish_screen((1300, 960), 400)
            self.assertEqual(Path(fill.SCREEN).read_text(), '900 960\n')
            self.assertEqual(fill.LAST_SCREEN, ((1300, 960), 400))

    def test_mode_endpoint_tracks_switches_and_exposes_only_mode(self):
        with tempfile.TemporaryDirectory() as directory:
            mode = Path(directory) / 'mode'
            theme = Path(directory) / 'theme'
            with patch.object(fill, 'MODE', str(mode)), patch.object(fill, 'THEME', str(theme)):
                server = fill.ThreadingHTTPServer(('127.0.0.1', 0), fill.ModeHandler)
                thread = fill.threading.Thread(target=server.serve_forever, daemon=True)
                thread.start()
                url = 'http://127.0.0.1:%d' % server.server_port
                try:
                    for value in ('desktop', 'mobile 810 1521', 'desktop'):
                        mode.write_text(value)
                        with urlopen(url + '/mode', timeout=2) as response:
                            self.assertEqual(response.read().decode().strip(), value + '\ntheme dark auto')
                    # The app's theme (StudioTheme.record) rides along on the second line.
                    theme.write_text('light auto')
                    with urlopen(url + '/mode', timeout=2) as response:
                        self.assertEqual(response.read().decode().split('\n')[1], 'theme light auto')
                    with self.assertRaises(HTTPError) as error:
                        urlopen(url + '/etc/passwd', timeout=2)
                    self.assertEqual(error.exception.code, 404)
                    error.exception.close()
                finally:
                    server.shutdown()
                    server.server_close()
                    thread.join()

    def test_camera_zoom_accumulates_without_overwriting_toolbar_commands(self):
        with patch.object(fill, 'CAMERA_ZOOM', 0.0), \
                patch.object(fill, 'read_command', lambda: 'tool:move'), \
                patch.object(fill, 'take_command', side_effect=lambda: 'tool:move') as clear:
            server = fill.ThreadingHTTPServer(('127.0.0.1', 0), fill.ModeHandler)
            thread = fill.threading.Thread(target=server.serve_forever, daemon=True)
            thread.start()
            url = 'http://127.0.0.1:%d' % server.server_port
            try:
                for amount in (0.1, 0.2, -0.05):
                    request = Request(url + '/camera/zoom', data=str(amount).encode(), method='POST')
                    with urlopen(request, timeout=2) as response:
                        self.assertEqual(response.status, 204)
                clear.assert_not_called()
                with urlopen(url + '/plugincmd', timeout=2) as response:
                    self.assertEqual(response.read(), b'tool:move\nzoom 0.250000000\ntextsize 0\ncommentcursor 0\n')
                with urlopen(url + '/plugincmd', timeout=2) as response:
                    self.assertIn(b'zoom 0.000000000', response.read())
                for invalid in (b'nan', b'inf', b'5', b'', b'x' * 65):
                    with self.assertRaises(HTTPError) as error:
                        urlopen(Request(url + '/camera/zoom', data=invalid, method='POST'), timeout=2)
                    self.assertEqual(error.exception.code, 400)
                    error.exception.close()
            finally:
                server.shutdown()
                server.server_close()
                thread.join()

    def test_bottom_zoom_returns_from_native_panel_in_one_command(self):
        command = ['act:zoom']
        with patch.object(fill, 'PANEL_TAB', [True]), \
                patch.object(fill, 'TOOL_WINDOW', {'size': (400, 700)}), \
                patch.object(fill, 'CAMERA_ZOOM', 0.0), \
                patch.object(fill, 'read_command', lambda: command[0]), \
                patch.object(fill, 'take_command', side_effect=lambda: command[0]) as clear:
            server = fill.ThreadingHTTPServer(('127.0.0.1', 0), fill.ModeHandler)
            thread = fill.threading.Thread(target=server.serve_forever, daemon=True)
            thread.start()
            url = 'http://127.0.0.1:%d/plugincmd' % server.server_port
            try:
                with urlopen(url, timeout=2) as response:
                    self.assertEqual(response.read(), b'act:zoom\nzoom 0.000000000\ntextsize 0\ncommentcursor 0\n')
                self.assertFalse(fill.PANEL_TAB[0])
                clear.assert_called_once()
                # Native panel navigation still works after the bottom action returned to the place.
                command[0] = 'tab:explorer'
                with urlopen(url, timeout=2) as response:
                    self.assertTrue(response.read().startswith(b'tab:view\n'))
                self.assertTrue(fill.PANEL_TAB[0])
                command[0] = 'tab:view'
                with urlopen(url, timeout=2) as response:
                    self.assertTrue(response.read().startswith(b'tab:view\n'))
                self.assertFalse(fill.PANEL_TAB[0])
            finally:
                server.shutdown()
                server.server_close()
                thread.join()


if __name__ == '__main__':
    unittest.main()


class DialogCropTests(unittest.TestCase):
    def test_dialog_is_reported_as_its_own_window(self):
        dlg = types.SimpleNamespace(x=300, y=700, w=470, h=160)
        self.assertEqual(studiodialogs.dialog_crop(dlg, (1080, 1577)), 'crop 300 700 470 160 dialog')

    def test_dialog_at_the_edge_stays_on_the_screen(self):
        dlg = types.SimpleNamespace(x=-6, y=1500, w=500, h=90)
        self.assertEqual(studiodialogs.dialog_crop(dlg, (1080, 1577)), 'crop 0 1500 494 77 dialog')

    def test_largest_answerable_dialog_wins(self):
        main = window(1080, 1500, depth=1, id=1, name='Roblox Studio')
        small = window(220, 100, depth=1, id=3, name='x')
        big = window(470, 160, depth=1, id=4, name='Auto Recovery')
        for w in (main, small, big):
            w.cls = 'steam_proton'
        self.assertIs(fill.dialog_window([main, small, big], main), big)


class DialogMirrorTests(unittest.TestCase):
    INFO = {'title': 'Roblox Studio', 'rect': [300, 600, 360, 160], 'text': ['Save changes?'],
            'buttons': [{'name': 'Save', 'enabled': True, 'rect': [320, 700, 80, 30]},
                        {'name': "Don't Save", 'enabled': True, 'rect': [410, 700, 90, 30]}], 'checks': []}

    def test_report_carries_the_dialog_on_one_line(self):
        lines = []
        with patch.object(fill, 'report', lines.append):
            fill.report_page((960, 1554), 'crop 1 2 3 4 dialog', 'place', True, dict(self.INFO))
        dialog = [l for l in lines[0].split('\n') if l.startswith('dialog ')]
        self.assertEqual(len(dialog), 1)
        self.assertIn('"Don\'t Save"', dialog[0])

    def test_read_keeps_a_dialog_with_buttons(self):
        mirror = studiodialogs.DialogMirror(fill.MENUS)
        done = types.SimpleNamespace(returncode=0, stdout=__import__('json').dumps(self.INFO) + '\n')
        dlg = window(360, 160, name='Roblox Studio', depth=1, id=9)
        # Qt's accessibility (studiomenu.dll) finds nothing; UI Automation (the helper) reads it.
        with patch.object(mirror, 'helper', return_value=done) as helper, \
                patch.object(fill.MENUS, 'ask', return_value=None):
            mirror.read(dlg)   # the read runs in the background
            mirror.thread.join(5)
            info = mirror.read(dlg)
            mirror.read(dlg)
        self.assertEqual(helper.call_count, 1)
        self.assertEqual(info['window'], 9)

    def test_read_records_the_scaled_qt_font_for_matching_the_app_tabs(self):
        read = {'hwnd': 42, 'title': 'Roblox Studio', 'qclass': 'RbxQt::PopupMessageBox',
                'rect': [300, 600, 360, 160], 'text': ['Save changes?'],
                'buttons': [{'name': 'Save', 'enabled': True, 'rect': [320, 700, 80, 30]}], 'checks': []}
        calls = []

        class Menus:
            def ask(self, cmd, *args):
                calls.append(cmd)
                if cmd.startswith('dialogscale '):
                    return {'ok': True}
                if cmd.startswith('dialog '):
                    return dict(read)
                return None

        menus = Menus()
        mirror = studiodialogs.DialogMirror(menus, screen=lambda: (1424, 1300))
        dlg = window(360, 160, name='Roblox Studio', depth=1, id=9)
        with patch.object(mirror, 'helper') as helper:
            mirror.read(dlg)
            mirror.thread.join(5)
            info = mirror.read(dlg)
        helper.assert_not_called()
        self.assertTrue(any(c.startswith('dialogscale 42 16 ') for c in calls), calls)
        self.assertEqual(info['font_px'], 16)

    def test_dialog_font_survives_resize_and_expires_when_window_is_destroyed(self):
        responses = iter([{'ok': True}, {'ok': False, 'seen': True}])

        def ask(cmd):
            if cmd.startswith('dialogscale '):
                return next(responses)
            return {'hwnd': 42, 'title': 'Test', 'qclass': 'QDialog', 'buttons': [{'name': 'OK'}]}

        menus = MagicMock()
        menus.ask.side_effect = ask
        mirror = studiodialogs.DialogMirror(menus, screen=lambda: (2848, 1300))
        for width in (320, 1200, 2600):  # first scale, already scaled, too wide for a new scale
            dlg = window(width, 190, name='Test', depth=1, id=9)
            mirror.forget_gone([dlg])
            mirror.read(dlg)
            mirror.thread.join(5)
            self.assertEqual(mirror.read(dlg)['font_px'], 30)
        mirror.forget_gone([])
        mirror.read(dlg)
        mirror.thread.join(5)
        self.assertNotIn('font_px', mirror.read(dlg))

    def test_assistant_settings_is_kept_as_a_tab_without_buttons_or_rescaling(self):
        # Drawn by Luau: no Qt buttons. Read as a settings tab it is kept as read, never handed to UI Automation
        # (seconds under Wine) or given dialogscale (Qt's resize leaves its content cut off).
        read = {'hwnd': 262270, 'title': 'Assistant Settings', 'rect': [0, 538, 728, 518], 'text': [], 'buttons': [],
                'checks': [], 'settings': True, 'tab': 'assistant'}
        mirror = studiodialogs.DialogMirror(fill.MENUS, screen=lambda: (1808, 1650), room=lambda: (700, 1200, 20))
        dlg = window(728, 518, name='Assistant Settings', depth=1, id=7)
        with patch.object(mirror, 'helper') as helper, patch.object(fill.MENUS, 'ask', return_value=read) as ask:
            mirror.read(dlg)
            mirror.thread.join(5)
            info = mirror.read(dlg)
        helper.assert_not_called()
        self.assertFalse(any(c.args[0].startswith('dialogscale') for c in ask.call_args_list))
        self.assertEqual((info['tab'], info['window']), ('assistant', 7))

    def test_assistant_settings_tab_is_named_while_it_is_read(self):
        # Emulator, 2026-11-15: the tab said "Studio Settings" for seconds until the Assistant's window was read.
        dlg = window(728, 518, name='Assistant Settings', depth=1, id=7)
        self.assertEqual(fill.settings_kind(dlg), 'assistant')
        self.assertEqual(fill.settings_kind(window(900, 700, name='Studio Settings', depth=1)), 'studio')
        with patch.object(fill.DIALOG, 'reading', return_value=True):
            self.assertTrue(fill.settings_dialog(dlg, None))

    def test_assistant_settings_is_never_rescaled_through_qt(self):
        # Its page keeps the 720 x 480 its plugin fixed whatever Qt does (emulator, 2026-11-15): never dialogscale.
        info = {'hwnd': 262270, 'settings': True, 'tab': 'assistant'}
        self.assertIsNone(studiodialogs.scale_command(info, 728, 518, (2112, 1650), (900, 1400, 20)))

    def test_a_large_message_box_is_not_made_the_areas_shape(self):
        # Emulator, 2026-11-27: Script Sync's "Sync a folder" message (large, with a picture) was laid out phone-tall,
        # mostly empty, with small text. A message gets the larger font; a large window still the area's shape.
        message = {'hwnd': 5, 'qclass': 'RbxQt::PopupMessageBox'}
        command = studiodialogs.scale_command(message, 500, 420, (3776, 1380), (558, 1362, 20))
        self.assertTrue(command.startswith('dialogscale 5 30 '), command)
        self.assertEqual(len(command.split()), 5)
        window_ = {'hwnd': 6, 'qclass': 'QDialog'}
        self.assertEqual(studiodialogs.scale_command(window_, 500, 420, (3776, 1380), (558, 1362, 20)),
                         'dialogscale 6 20 558 1362 558 1362')

    def test_press_without_invoke_clicks_the_button(self):
        mirror = studiodialogs.DialogMirror(display=lambda: clicks)
        mirror.info = dict(self.INFO)
        clicks = types.SimpleNamespace(click=lambda x, y: clicks.at.append((x, y)), at=[])
        with patch.object(mirror, 'helper', return_value=types.SimpleNamespace(returncode=3, stdout='')):
            mirror.answer('dialog press 1')
        self.assertEqual(clicks.at, [(455, 715)])
        self.assertIsNone(mirror.info)

    def test_dialog_moved_by_x_is_clicked_where_it_is_now(self):
        # POCO F1: fill.py centred Studio Settings with an X move; Wine kept the old Win32 place, so the app showed the
        # right half of the screen and Close was clicked 452 px left of the button.
        moved = window(360, 160, x=752, y=600, depth=1, id=9)
        clicks = types.SimpleNamespace(click=lambda x, y: clicks.at.append((x, y)), at=[], tree=lambda: [moved],
                                       window=lambda i, depth=0: moved if i == 9 else None)
        mirror = studiodialogs.DialogMirror(display=lambda: clicks)
        mirror.info = dict(self.INFO, via='qt', window=9)
        mirror.answer('dialog press 1')
        self.assertEqual(clicks.at, [(455 + 452, 715)])
        self.assertEqual(studiodialogs.placed(self.INFO, None, moved)['rect'][:2], [752, 600])


class AssistantSettingsLayoutTests(unittest.TestCase):
    def test_permissions_keep_desktop_layout_width_and_tab_aspect(self):
        # Permissions has fixed-width navigation and action buttons; squeezing its
        # 720px layout made the remaining label column wrap one letter per line.
        for phone_w, phone_h in ((1080, 1717), (720, 1280), (1717, 1080)):
            with self.subTest(size=(phone_w, phone_h)), patch.dict(
                fill.TOOL_WINDOW, mode=['mobile', '648', '995', str(phone_w),
                                        '1659', '147', '34', '147', str(phone_h)]
            ):
                w, h = fill.assistant_room()
                self.assertGreaterEqual(w, 720)
                # The page (less the hidden sidebar) has the shape of the room under the app's header.
                density = float(fill.os.environ.get('SD_DENSITY') or 440)
                room_h = phone_h - round(fill.ASSIST_HEADER_DP * density / 160)
                self.assertLessEqual(abs(h - (w - fill.ASSIST_SIDEBAR) * room_h / phone_w), 0.5)

    def test_tablet_assistant_page_uses_the_full_room_at_the_header_text_size(self):
        with tempfile.TemporaryDirectory() as tmp, patch.object(fill, 'TAB_ROOM', tmp + '/room'), \
                patch.object(fill, 'TABLET', True), \
                patch.dict(fill.TOOL_WINDOW, mode='mobile 726 459 1815 1148 0 34 0 1228 112'.split()), \
                patch.dict(os.environ, {'SD_DENSITY': '320'}):
            Path(fill.TAB_ROOM).write_text('2560 1340 1815')
            w, h = fill.assistant_room((2848, 1300))
            header = round(fill.ASSIST_HEADER_DP * 2)
            self.assertGreater(w, 1500)
            # The page fills the tab room under the native header, and scales its 24px text to the 17sp header.
            self.assertAlmostEqual((w - fill.ASSIST_SIDEBAR) / h, 2560 / (1340 - header), places=2)
            k = fill.ASSIST_TITLE_SP * 2 / fill.ASSIST_TEXT_PX
            self.assertAlmostEqual(2560 / (w - fill.ASSIST_SIDEBAR), k, places=1)

    def test_portrait_assistant_includes_the_frame_in_the_desktop_limit(self):
        with tempfile.TemporaryDirectory() as tmp, patch.object(fill, 'TAB_ROOM', tmp + '/room'), \
                patch.object(fill, 'TABLET', True), patch.dict(os.environ, SD_DENSITY='320'), \
                patch.dict(fill.TOOL_WINDOW, mode='mobile 640 740 1600 1850 0 34 0 2000 112'.split()):
            Path(fill.TAB_ROOM).write_text('1600 2000 1600')
            w, h = fill.assistant_room((2848, 1300))
            self.assertLessEqual(h + fill.DIALOG_TITLE, 1300)
            self.assertGreaterEqual(w, 720)
            self.assertAlmostEqual((w - fill.ASSIST_SIDEBAR) / h, 1600 / 1896, places=2)
            w, h = fill.assistant_room((960, 600))
            self.assertLessEqual(h + fill.DIALOG_TITLE, 600)
            self.assertGreaterEqual(w, 720)

    def test_assistant_resends_size_on_rotation_and_desktop_resize(self):
        with tempfile.TemporaryDirectory() as tmp, patch.object(fill, 'TAB_ROOM', tmp + '/room'), \
                patch.object(fill, 'TABLET', True), patch.dict(os.environ, SD_DENSITY='320'), \
                patch.dict(fill.TOOL_WINDOW, mode='mobile 726 414 1815 1036 0 34 112 1228 112'.split()), \
                patch.object(fill, 'ASSIST_SENT', [None]), patch.object(fill.MENUS, 'ask') as ask:
            Path(fill.TAB_ROOM).write_text('2560 1228 1815')
            fill.assistant_size_step((2848, 1300))
            fill.assistant_size_step((2848, 1300))
            self.assertEqual(ask.call_count, 1)
            self.assertEqual(ask.call_args.args[0], 'assistsize 1958 793')
            fill.TOOL_WINDOW['mode'] = 'mobile 640 740 1600 1850 0 34 112 2188 112'.split()
            Path(fill.TAB_ROOM).write_text('1600 2188 1600')
            fill.assistant_size_step((2848, 1300))
            self.assertEqual(ask.call_count, 2)
            self.assertEqual(ask.call_args.args[0], 'assistsize 1079 1209')
            fill.assistant_size_step((2848, 1800))
            self.assertEqual(ask.call_count, 3)
            self.assertEqual(ask.call_args.args[0], 'assistsize 1280 1471')

    def test_selected_section_is_read_from_the_sidebar_pill(self):
        bg, pill = (25, 26, 31), fill.ASSIST_PILL
        for selected in range(fill.ASSIST_SECTIONS):
            col = [[pill if abs(y - (28 + 40 * selected)) < 14 else bg] for y in range(28 + 40 * fill.ASSIST_SECTIONS)]
            screen = type('S', (), {'pixels': lambda self, *a: col})()
            with self.subTest(row=selected), patch.object(fill, 'display', lambda: screen):
                self.assertEqual(fill.assistant_nav({'client': [100, 50, 720, 900]}), selected)
        none = [[bg]] * (28 + 40 * fill.ASSIST_SECTIONS)
        with patch.object(fill, 'display', lambda: type('S', (), {'pixels': lambda self, *a: none})()):
            self.assertIsNone(fill.assistant_nav({'client': [100, 50, 720, 900]}))

    def test_assistant_text_size_restores_when_hidden_or_stale(self):
        now = 100.0
        with patch.object(fill.time, 'monotonic', return_value=now), \
                patch.object(fill, 'TEXT_ASSISTANT', [now]), \
                patch.object(fill, 'TEXT_BIG', [-10.0]), \
                patch.object(fill, 'CAMERA_ZOOM', 0.0), \
                patch.object(fill, 'read_command', lambda: ''), \
                patch.dict(fill.SETTINGS, away=False):
            server = fill.ThreadingHTTPServer(('127.0.0.1', 0), fill.ModeHandler)
            thread = fill.threading.Thread(target=server.serve_forever, daemon=True)
            thread.start()
            try:
                for away, assistant_at, dialog_at, expected in (
                    (False, now, -10.0, 1),
                    (True, now, -10.0, 0),
                    (False, now - 10, -10.0, 0),
                    (False, now, now, fill.DIALOG_TEXT_LEVEL),   # a Lua-drawn prompt: its own, smaller level
                ):
                    with self.subTest(away=away, assistant_at=assistant_at, dialog_at=dialog_at):
                        fill.SETTINGS['away'] = away
                        fill.TEXT_ASSISTANT[0], fill.TEXT_BIG[0] = assistant_at, dialog_at
                        with urlopen('http://127.0.0.1:%d/plugincmd' % server.server_port, timeout=2) as response:
                            lines = response.read().decode().splitlines()
                        self.assertIn('textsize %d' % expected, lines)
            finally:
                server.shutdown()
                server.server_close()
                thread.join()

    def test_assistant_text_size_stays_while_its_settings_are_open(self):
        # Flipped off and on with every tab change, Studio laid its Lua UI out again each time (2026-11-17).
        now = 100.0
        for opened, away, explorer, expected in (
            (True, False, False, 1),
            (True, True, False, 1),    # another tab in front: still Largest, no relayout on the way back
            (True, True, True, 0),     # Explorer's rows, the Assistant chat's header and footer clip it
            (False, True, False, 0),   # closed: restored
        ):
            with self.subTest(opened=opened, away=away, explorer=explorer), \
                    patch.dict(fill.SETTINGS, id=7 if opened else None, assistant=opened, away=away), \
                    patch.object(fill, 'TABLET', False), patch.object(fill, 'SMALL_TEXT_TAB', [explorer]), \
                    patch.object(fill, 'TEXT_ASSISTANT', [-10.0]), patch.object(fill, 'TEXT_BIG', [-10.0]):
                self.assertEqual(fill.text_size_now(now), expected)

    def test_docked_explorer_restores_as_soon_as_settings_leaves(self):
        with patch.object(fill, 'TABLET', True), patch.object(fill, 'SMALL_TEXT_TAB', [False]), \
                patch.dict(fill.SETTINGS, id=7, assistant=True, away=True, wanted=False), \
                patch.object(fill, 'TEXT_ASSISTANT', [100.0]), patch.object(fill, 'TEXT_BIG', [-10.0]):
            self.assertEqual(fill.text_size_now(100.1), 0)
            fill.SETTINGS['away'] = False
            self.assertEqual(fill.text_size_now(100.2), 1)
            fill.settings_step([])
            self.assertEqual(fill.text_size_now(100.3), 0)

    def test_chat_under_assistant_settings_is_small_again_when_settings_goes_away(self):
        # Settings opened from the chat's "..." menu: the app's last tab is the chat, and tapping it back sends only
        # "settings away". Settings coming in front must not forget that the chat is under it.
        with patch.object(fill, 'SMALL_TEXT_TAB', [True]), patch.object(fill, 'MENUS', types.SimpleNamespace(ask=lambda *a: None)), \
                patch.object(fill, 'settings_front', lambda *a, **k: None), patch.object(fill, 'log_timing', lambda line: None), \
                patch.object(fill.xlib, 'Display', lambda: types.SimpleNamespace(window=lambda *a: None, tree=lambda: [],
                                                                               size=lambda: (100, 100), close=lambda: None),
                             create=True):
            fill.settings_switch('settings front')
            self.assertTrue(fill.SMALL_TEXT_TAB[0])

    def test_desktop_settings_are_not_forced_into_a_mobile_layout(self):
        with patch.dict(fill.TOOL_WINDOW, mode=['desktop', '1920', '1080', '1920', '1080']):
            self.assertIsNone(fill.assistant_room())


class StudioSettingsTabTests(unittest.TestCase):
    def setUp(self):
        self.now, self.moves, self.written = 50.0, [], []
        self.win = window(900, 1400, x=10, y=40, name='RobloxStudio', depth=1, id=9)
        xd = types.SimpleNamespace(size=lambda: (1728, 1650), move=lambda i, x, y: self.moves.append((i, x, y)),
                                   tree=lambda: [self.win], window=lambda i, depth=0: self.win if i == 9 else None,
                                   close=lambda: None)
        for p in [patch.object(fill.time, 'monotonic', lambda: self.now), patch.object(fill, 'display', lambda: xd),
                  patch.object(fill, 'log_timing', lambda line: None),
                  patch.object(fill.xlib, 'Display', lambda: xd, create=True),
                  patch.object(fill, 'write_command', self.written.append), patch.object(fill, 'clear_command'),
                  patch.object(fill, 'SIDE', 424),
                  patch.dict(fill.SETTINGS, id=9, hwnd=None, away=False, asked=0.0, ready=0.0, seen=(None, 0.0))]:
            p.start()
            self.addCleanup(p.stop)

    def test_settings_room_is_client_sized_and_reserves_wine_frame(self):
        mode = 'mobile 680 530 1134 884 0 0 0 730 154'.split()
        with tempfile.TemporaryDirectory() as tmp, patch.object(fill, 'TAB_ROOM', tmp + '/room'), \
                patch.dict(fill.TOOL_WINDOW, mode=mode):
            Path(fill.TAB_ROOM).write_text('1510 884 1134')
            self.assertEqual(fill.dialog_room()[:2], (1510, 884))
            Path(fill.TAB_ROOM).write_text('1510 884 999')
            self.assertEqual(fill.dialog_room()[:2], (1134, 730))
            mode[3], mode[8] = '1080', '1864'
            w, h, _ = fill.dialog_room()
            self.assertLessEqual(h + fill.DIALOG_TITLE, 1650 * .96)
            self.assertAlmostEqual(w / h, 1080 / 1864, places=3)

    def test_small_ribbon_change_refits_settings_but_not_native_color_tab(self):
        with patch.dict(fill.SETTINGS, hwnd=7, assistant=False, kind='studio', raised=999,
                        fit=(1200, 800, 24), fit_seen=(None, 0.0)), \
                patch.object(fill, 'dialog_room', return_value=(1200, 750, 24)), \
                patch.object(fill.MENUS, 'ask', return_value={'ok': True}) as ask:
            fill.tab_fit_step()
            ask.assert_not_called()
            self.now += 1
            fill.tab_fit_step()
            ask.assert_called_once_with('tabfit 7 24 1200 750', 3)
            fill.SETTINGS.update(kind='Color', fit=(500, 400, 12))
            fill.tab_fit_step()
            self.assertEqual(fill.SETTINGS['fit_seen'], (None, 0.0))

    def test_a_sideways_tab_is_not_raised_over_its_own_drop_down(self):
        raised = []
        xd = types.SimpleNamespace(raise_=raised.append)
        panel = window(340, 278, x=800, y=20, name='RobloxStudio', depth=1, id=11)
        drop = window(309, 252, x=100, y=200, depth=1, id=12)
        drop.popup = True
        with patch.dict(fill.SETTINGS, hwnd=7, assistant=False, kind='studio', raised=0.0, fit=(1786, 884, 24)), \
                patch.object(fill, 'dialog_room', return_value=(1786, 884, 24)), \
                patch.object(fill, 'display', lambda: xd):
            fill.tab_fit_step([drop, self.win, panel])   # its list over it, the panel already under
            self.assertEqual(raised, [])
            self.now += 3
            fill.tab_fit_step([drop, panel, self.win])   # a panel over it: raised, the list kept on top
            self.assertEqual(raised, [9, 12])

    def test_color_dialog_uses_native_tab_even_with_localized_title(self):
        profile = studiodialogs.match_profile('Farbe wählen', 'QColorDialog')
        self.assertEqual(profile['tab_title'], 'Color')
        info = dict(profile=profile['id'], hwnd=123)
        self.assertEqual(studiodialogs.scale_command(info, 530, 437, (1728, 1650), (900, 1400, 20), profile),
                         'dialogscale 123 15 1728 1650')

    def test_screen_picker_button_tracks_native_dialog_position(self):
        info = dict(profile='color_picker', window=9, rect=[110, 240, 530, 437],
                    buttons=[dict(name='&Pick Screen Color', rect=[125, 456, 224, 25])])
        self.assertEqual(fill.color_pick_button(info, fill.display()), [25, 256, 224, 25])
        info['profile'] = 'different'
        self.assertIsNone(fill.color_pick_button(info, fill.display()))

    def test_another_tab_puts_settings_behind_and_its_tab_brings_it_back(self):
        fill.settings_switch('settings away|tab:view')
        self.assertEqual(self.moves[-1], (9, fill.SETTINGS_AWAY_X, 40))   # off the screen, still open
        self.assertEqual(self.written, ['tab:view'])                       # the tapped tab's own command still runs
        self.assertTrue(fill.SETTINGS['away'])
        fill.settings_switch('settings front')
        _, x, y = self.moves[-1]
        self.assertFalse(fill.SETTINGS['away'])
        self.assertTrue(0 <= x and x + 900 <= 1728 - 424 and 0 <= y and y + 1400 <= 1650)   # over Studio's window

    def test_settings_brought_back_is_reported_at_once_and_not_hidden_by_a_stale_round(self):
        reports = []
        moveto = lambda what, timeout=None: {'ok': True, 'rect': [int(v) for v in what.split()[2:]] + [900, 1400]}
        for p in [patch.object(fill, 'report', reports.append), patch.object(fill.MENUS, 'ask', moveto),
                  patch.dict(fill.SETTINGS, hwnd=5, shown=None, at=None, moved=0.0),
                  patch.object(fill, 'TREE_AT', [0.0])]:
            p.start()
            self.addCleanup(p.stop)
        fill.TREE_AT[0] = self.now
        info = {'settings': True, 'window': 9, 'rect': [202, 125, 900, 1400], 'buttons': []}
        self.assertIs(fill.report_page((1728, 1650), 'crop 202 125 900 1400', 'place', True, info), True)
        shown = reports[-1]
        self.now += 1
        fill.settings_switch('settings away|tab:view')
        self.now += 1
        fill.settings_switch('settings front')
        self.assertEqual(reports[-1], shown)   # its tab shows it now, not after the main loop's round
        self.assertIs(fill.report_page((1728, 1650), 'crop off dialog', 'place', True, reading='settings'), False)
        self.assertEqual(reports[-1], shown)   # the stale tree cannot hide the settings tab

    def test_settings_shown_only_once_laid_out_at_its_new_size(self):
        fill.SETTINGS['id'] = None
        info = {'settings': True, 'rect': [5, 36, 910, 1510]}
        self.assertFalse(fill.settings_laid_out(self.win, info))           # read for the new size, not there yet
        grown = window(910, 1510, x=5, y=36, depth=1, id=9)
        self.assertFalse(fill.settings_laid_out(grown, info))              # there: Qt paints it first
        self.now += 0.5
        self.assertTrue(fill.settings_laid_out(grown, info))


class RecoveryPromptTests(unittest.TestCase):
    def setUp(self):
        self.dir = tempfile.TemporaryDirectory()
        self.addCleanup(self.dir.cleanup)
        for name in ('Boneheads1_AutoRecovery_0.rbxl', 'Other_AutoRecovery_2.rbxl', 'notes.txt'):
            Path(self.dir.name, name).touch()
        patcher = patch.object(studiodialogs, 'AUTOSAVES', self.dir.name)
        patcher.start()
        self.addCleanup(patcher.stop)
        self.dlg = window(358, 203, x=288, y=478, name='RobloxStudio', depth=1, id=7)

    def test_recovery_files_by_place(self):
        self.assertEqual(studiodialogs.recovery_files('Boneheads1'), ['Boneheads1_AutoRecovery_0.rbxl'])
        self.assertEqual(sorted(studiodialogs.recovery_files()), ['Boneheads1_AutoRecovery_0.rbxl', 'Other_AutoRecovery_2.rbxl'])

    def test_prompt_of_a_place_with_a_recovery_copy(self):
        buttons = [[508, 641, 55, 24], [574, 641, 50, 24]]
        with patch.object(studiodialogs, 'button_row', return_value=buttons):
            info = studiodialogs.recovery_prompt(self.dlg, r'C:\users\user\Documents\Places\Boneheads1.rbxl - Roblox Studio')
        self.assertEqual([b['name'] for b in info['buttons']], ['Review', 'Ignore'])
        self.assertEqual(info['buttons'][1]['rect'], [574, 641, 50, 24])
        self.assertEqual(info['via'], 'qt')   # answered by clicking where Studio drew the button
        self.assertIn('Boneheads1', info['text'][0])

    def test_no_prompt_without_a_recovery_copy_or_two_buttons(self):
        with patch.object(studiodialogs, 'button_row', return_value=[[1, 2, 3, 4], [5, 6, 7, 8]]):
            self.assertIsNone(studiodialogs.recovery_prompt(self.dlg, 'C:/Places/ClassicObby1.rbxl - Roblox Studio'))
        with patch.object(studiodialogs, 'button_row', return_value=[[1, 2, 3, 4]]):
            self.assertIsNone(studiodialogs.recovery_prompt(self.dlg, 'C:/Places/Boneheads1.rbxl - Roblox Studio'))


class ScriptWindowTests(unittest.TestCase):
    def test_slow_float_keeps_script_until_focus_report_catches_up(self):
        tabs = '[{"id":"a","name":"Script","active":false},{"id":"b","name":"Script","active":false}]'
        with patch.multiple(fill, TABS=tabs, SCRIPT=True, NOSCRIPT_AT=[10.0]), \
                patch.dict(fill.SCRIPT_WINDOW, busy=True, active_id='b'):
            self.assertFalse(fill.script_focus_lost(16.9))
            fill.SCRIPT_WINDOW.update(busy=False, rect=[800, 4, 640, 900])
            fill.update_script_tabs(tabs, True)
            self.assertFalse(fill.script_focus_lost(17.1))
            self.assertEqual([t['active'] for t in json.loads(fill.displayed_tabs())], [False, True])
            self.assertEqual(fill.TABS, tabs)
            self.assertFalse(fill.script_focus_lost(30.0))  # focus alone never closes a floating tab
            fill.NOSCRIPT_AT[0] = None
            self.assertFalse(fill.script_focus_lost(18.0))

    def test_user_switch_or_close_wins_during_float(self):
        tabs = '[{"id":"a","name":"Script","active":true},{"id":"b","name":"Script","active":false}]'
        with patch.multiple(fill, TABS=tabs, SCRIPT=True, NOSCRIPT_AT=[10.0]), \
                patch.dict(fill.SCRIPT_WINDOW, busy=True, active_id='b', opening=True):
            fill.update_script_tabs(tabs, True)
            self.assertEqual(fill.SCRIPT_WINDOW['active_id'], 'a')
            self.assertEqual(json.loads(fill.displayed_tabs()), json.loads(tabs))
            fill.SCRIPT_WINDOW['active_id'] = None
            fill.SCRIPT_WINDOW['view_at'] = 10.5
            self.assertTrue(fill.script_focus_lost(11.0))
            fill.SCRIPT_WINDOW['view_at'] = 0
            fill.update_script_tabs(tabs, True)
            fill.update_script_tabs('[]', True)
            self.assertIsNone(fill.SCRIPT_WINDOW['active_id'])
            self.assertTrue(fill.script_focus_lost(11.0))
            self.assertEqual(fill.displayed_tabs(), '[]')

    def test_first_float_waits_for_the_editor_then_reactivates(self):
        def answer(cmd, **kwargs):
            if cmd == 'scriptwindow':
                return {'rect': None}
            return {'ok': True}

        with patch.dict(fill.SCRIPT_WINDOW, busy=True, opening=True, target='EarlierScript', target_at=1), \
                patch.object(fill.MENUS, 'ask', side_effect=answer) as ask, \
                patch.object(fill, 'script_size', return_value=(800, 4, 640, 900)), \
                patch.object(fill, 'editor_settled', return_value=None), patch.object(fill, 'place_floated', return_value=False), \
                patch.object(fill, 'log_timing'), patch.object(fill.time, 'sleep'):
            fill.arrange_script_window((648, 946), 1080, (2128, 1040), 'Script')
            self.assertFalse(fill.SCRIPT_WINDOW['opening'])
            self.assertFalse(fill.SCRIPT_WINDOW['busy'])
            ask.assert_any_call('showplace Script', timeout=6)

    def test_editor_is_the_area_under_the_tab_strip(self):
        # POCO F1: 440 dpi, the app's area 1080 px wide shown as 648 X pixels; the strip is 34 dp.
        with patch.dict(os.environ, SD_DENSITY='440'):
            self.assertEqual(fill.script_area((648, 946), 1080), (648, 890))

    def test_script_window_is_not_a_dialog(self):
        main = window(984, 1176, name='Place - Roblox Studio', depth=1, id=1)
        floating = window(650, 970, x=5, y=11, name='RobloxStudio', depth=1, id=5)
        floating.cls = 'steam_proton'
        with patch.dict(fill.SCRIPT_WINDOW, rect=[6, 4, 650, 970]):
            self.assertFalse(fill.is_dialog(floating, main))
        with patch.dict(fill.SCRIPT_WINDOW, rect=None):
            self.assertTrue(fill.is_dialog(floating, main))

    def test_tool_window_is_not_a_dialog(self):
        main = window(984, 1176, name='Place - Roblox Studio', depth=1, id=1)
        floating = window(652, 932, x=6, y=4, name='RobloxStudio', depth=1, id=6)
        floating.cls = 'steam_proton'
        with patch.dict(fill.SCRIPT_WINDOW, rect=None), patch.dict(fill.TOOL_WINDOW, size=(652, 932)):
            self.assertFalse(fill.is_dialog(floating, main))
        away = window(652, 932, x=6000, y=4, name='RobloxStudio', depth=1, id=7)
        away.cls = 'steam_proton'
        with patch.dict(fill.SCRIPT_WINDOW, rect=None), patch.dict(fill.TOOL_WINDOW, size=(652, 932)):
            self.assertFalse(fill.is_dialog(away, main))
        with patch.dict(fill.SCRIPT_WINDOW, rect=None), patch.dict(fill.TOOL_WINDOW, size=None):
            self.assertTrue(fill.is_dialog(floating, main))

    def test_panel_left_behind_by_the_strip_is_not_the_dialog_even_in_a_play_test(self):
        # POCO F1: Properties was parked at x 1171, then the strip moved to 1284 and, in the play test that followed,
        # the panel (larger) won over Auto Recovery, which itself was shown cut off inside the play crop.
        main = window(1288, 1026, x=-4, y=-34, name='Place - Roblox Studio', depth=1, id=1)
        panel = window(341, 487, x=1171, y=520, name='RobloxStudio', depth=1, id=6)
        recovery = window(358, 189, x=392, y=403, name='RobloxStudio', depth=1, id=7)
        for w in (main, panel, recovery):
            w.cls = 'steam_proton'
        reports = []
        dialogs = types.SimpleNamespace(read=lambda *a: None, reading=lambda: False, tabs={})
        with patch.object(fill, 'SIDE', 600), patch.object(fill, 'PANEL_IDS', set()), \
                patch.dict(fill.SCRIPT_WINDOW, rect=None, size=None):
            with patch.dict(fill.TOOL_WINDOW, size=(341, 487), x=1171, row=516):
                fill.note_panels([main, panel, recovery])   # in its place in the strip
                self.assertEqual(fill.PANEL_IDS, {6})
            with patch.dict(fill.TOOL_WINDOW, size=(282, 497), x=1284, row=505), \
                    patch.object(fill, 'PLAY', True), patch.object(fill, 'DIALOG', dialogs), \
                    patch.object(fill, 'dialog_settled', lambda *a: True), \
                    patch.object(fill, 'report_page', lambda *r: reports.append(r)):
                self.assertIs(fill.dialog_window([main, panel, recovery], main), recovery)
                fill.MobileFit().step([main, panel, recovery], (648, 874), (1872, 1014), main, 'place', True)
        self.assertEqual(reports[-1][1], 'crop 392 403 358 189 dialog')

    def test_new_black_dialog_is_not_zoomed_onto_until_painted(self):
        # Opening a place, Studio maps short-lived windows that stay black and close again: the app zoomed onto each.
        main = window(1288, 1026, x=-4, y=-34, name='Place - Roblox Studio', depth=1, id=1)
        flash = window(358, 189, x=392, y=403, name='RobloxStudio', depth=1, id=7)
        for w in (main, flash):
            w.cls = 'steam_proton'
        clock = [100.0]
        painted = [False]
        with patch.object(fill.time, 'monotonic', lambda: clock[0]), \
                patch.object(fill, 'dialog_painted', lambda w: painted[0]), \
                patch.dict(fill.SETTINGS, id=None, asked=0.0), patch.object(fill, 'DIALOG_SEEN', [None, 0.0, False]):
            self.assertFalse(fill.dialog_settled([main, flash], main))
            clock[0] += 1.0
            self.assertFalse(fill.dialog_settled([main, flash], main))   # up a second, still black
            painted[0] = True
            self.assertTrue(fill.dialog_settled([main, flash], main))    # painted and up long enough
            painted[0], fill.DIALOG_SEEN[:] = False, [None, 0.0, False]
            self.assertFalse(fill.dialog_settled([main, flash], main))
            clock[0] += fill.DIALOG_BLACK_MAX_S
            self.assertTrue(fill.dialog_settled([main, flash], main))    # black for good: shown anyway

    def test_select_color_is_shown_without_waiting_to_settle(self):
        main = window(1288, 1026, x=-4, y=-34, name='Place - Roblox Studio', depth=1, id=1)
        color = window(530, 496, x=147, y=223, name='Select Color', depth=1, id=7)
        for w in (main, color):
            w.cls = 'steam_proton'
        with patch.object(fill, 'dialog_painted', lambda w: False), \
                patch.dict(fill.SETTINGS, id=None, asked=0.0), patch.object(fill, 'DIALOG_SEEN', [None, 0.0, False]):
            self.assertTrue(fill.dialog_settled([main, color], main))

    def test_a_dialog_being_got_ready_is_looked_at_again_soon(self):
        dialog = window(530, 496, id=7)
        clock = [100.0]
        with patch.object(fill.time, 'monotonic', lambda: clock[0]):
            fit = fill.MobileFit()
            self.assertFalse(fit.busy())
            fit.await_dialog(dialog, True)
            self.assertTrue(fit.busy())
            clock[0] += fill.DIALOG_QUICK_S   # never readable: back to the usual looks, and stays so
            fit.await_dialog(dialog, True)
            self.assertFalse(fit.busy())
            fit.await_dialog(dialog, False)   # shown, or gone: the same window opened again counts anew
            fit.await_dialog(dialog, True)
            self.assertTrue(fit.busy())
            fit.await_dialog(dialog, False)
            self.assertFalse(fit.busy())

    def test_panel_strip_surfaces_are_not_the_3d_view(self):
        view = window(632, 1037, x=18, y=371, name=None, depth=2, id=8)
        view.cls = ''
        explorer = window(648, 1064, x=2, y=17, name=None, depth=2, id=9)
        explorer.cls = ''
        with patch.dict(fill.TOOL_WINDOW, size=(650, 1088)):
            self.assertIs(fill.view_window([explorer, view]), view)


class OrphanWebViewTests(unittest.TestCase):
    GPU = (5, r'C:\webview2\155\msedgewebview2.exe --type=gpu-process')
    BROWSER = (4, r'C:\webview2\155\msedgewebview2.exe --embedded-browser-webview=1')

    def test_helpers_without_their_browser_are_ended(self):
        self.assertEqual(webview2.orphan_webview([self.GPU, (9, 'RobloxStudioBeta.exe')]), [5])

    def test_helpers_of_a_running_browser_stay(self):
        self.assertEqual(webview2.orphan_webview([self.BROWSER, self.GPU]), [])


class SettingsApiTests(unittest.TestCase):
    def test_settings_list_has_the_sections_reflection_hides(self):
        import json
        api = json.loads((SCRIPT.parent / 'settings_api.json').read_text())
        for section in ('Studio', 'RenderSettings', 'PhysicsSettings', 'DebugSettings'):
            self.assertTrue(api.get(section), section)
        quality = next(p for p in api['RenderSettings'] if p['name'] == 'EditQualityLevel')
        self.assertEqual((quality['ty'], quality['enum'], quality['write']), ('EnumItem', 'QualityLevel', True))


class PlayViewTests(unittest.TestCase):
    def test_client_view_picks_the_phone_shaped_surface_under_a_stale_server_one(self):
        tree = [window(954, 1211, x=3, y=47, id=3), window(656, 1145, x=145, y=102, id=4)]
        self.assertEqual(fill.play_view(tree, [647, 1111]).id, 4)
        self.assertEqual(fill.play_view(tree).id, 3)

    def test_the_surface_alone_before_a_switch_stays_the_clients(self):
        with patch.object(fill, 'CLIENT_SURFACE', [None]):
            client = window(768, 1471, x=149, y=134, id=4)
            self.assertEqual(fill.play_view([client]).id, 4)
            # Test > Toggle Client View: the server's surface appears (larger) and stays mapped after
            # switching back, so the larger one is not the client's.
            both = [window(1066, 1545, x=7, y=71, id=9), client]
            self.assertEqual(fill.play_view(both, client=False).id, 9)
            self.assertEqual(fill.play_view(both, client=True).id, 4)

    def test_floating_panel_surface_at_the_top_is_never_the_client(self):
        with patch.object(fill, 'CLIENT_SURFACE', [None]), patch.dict(fill.TOOL_WINDOW, {'size': None}):
            panel = window(372, 592, x=2, y=13, id=7)    # an off-screen floating panel's D3D surface
            # Mid-switch the panel's surface was the only one mapped: not recorded as the Client's.
            self.assertEqual(fill.play_view([panel]).id, 7)
            self.assertIsNone(fill.CLIENT_SURFACE[0])
            server = window(954, 856, x=7, y=73, id=9)
            client = window(646, 782, x=154, y=136, id=4)
            small = window(233, 402, x=2, y=13, id=8)
            tree = [server, small, panel, client]
            self.assertEqual(fill.play_view(tree, [647, 764], client=True).id, 4)
            self.assertEqual(fill.play_view(tree, [647, 764], client=False).id, 9)

    def test_client_server_client_ignores_combined_explorer_and_preplay_edit_surface(self):
        with patch.object(fill, 'CLIENT_SURFACE', [None]), \
             patch.object(fill, 'EDIT_SURFACE', [9]), \
             patch.dict(fill.TOOL_WINDOW, {'size': (364, 635), 'row': 648}):
            explorer = window(360, 310, x=0, y=24, id=2)   # combined Explorer D3D surface under 24 px title bar
            edit_or_server = window(994, 1164, x=3, y=69, id=9)
            client = window(807, 1140, x=96, y=102, id=4)
            # During playstarting (record=False), the lone Edit surface must not be saved as CLIENT_SURFACE.
            self.assertEqual(fill.play_view([explorer, edit_or_server], record=False).id, 9)
            self.assertIsNone(fill.CLIENT_SURFACE[0])
            # Once Play starts with Explorer combined, Explorer is filtered out so Client is recorded cleanly.
            self.assertEqual(fill.play_view([explorer, client], [1080, 1470], client=True, record=True).id, 4)
            self.assertEqual(fill.CLIENT_SURFACE[0], 4)
            # Client -> Server -> Client returns Server then Client accurately.
            all_three = [explorer, edit_or_server, client]
            self.assertEqual(fill.play_view(all_three, [1080, 1470], client=False, record=True).id, 9)
            self.assertEqual(fill.play_view(all_three, [1080, 1470], client=True, record=True).id, 4)
            # Even if CLIENT_SURFACE were absent, EDIT_SURFACE is excluded so Client wins over Server.
            fill.CLIENT_SURFACE[0] = None
            self.assertEqual(fill.play_view(all_three, [1080, 1260], client=True, record=True).id, 4)

    def test_server_view_at_y35_is_not_filtered_out_as_floating_panel(self):
        with patch.object(fill, 'CLIENT_SURFACE', [4]), patch.dict(fill.TOOL_WINDOW, {'size': None}):
            client = window(432, 618, x=312, y=50, id=4)
            server = window(1098, 592, x=-1, y=35, id=9)
            panel = window(372, 592, x=2, y=13, id=7)
            self.assertEqual(fill.play_view([panel, client, server], client=False).id, 9)
            self.assertEqual(fill.play_view([panel, client, server], [432, 618], client=True).id, 4)

    def test_picture_rect_clamps_negative_origin_to_visible_screen(self):
        main = window(1100, 1300, x=-4, y=-30, depth=1, name='Baseplate - Roblox Studio', id=1)
        server = window(1098, 612, x=3, y=17, id=9)
        self.assertEqual(fill.picture_rect(server, main), (0, 0, 1097, 599))


class CommentCursorTests(unittest.TestCase):
    def test_state_follows_file_and_unchanged_state_does_not_expire(self):
        # The app writes the file only when the state changes: an old file still holds the live state.
        with tempfile.TemporaryDirectory() as directory:
            path = os.path.join(directory, 'studio-droid-commentcursor')
            with patch.object(fill, 'COMMENT_CURSOR', path), patch.object(fill.WATCH, 'active', False), \
                    patch.object(fill, 'COMMENT_CURSOR_SEEN', [None, 0]):
                self.assertEqual(fill.comment_cursor(), 0)
                Path(path).write_text('1\n')
                self.assertEqual(fill.comment_cursor(), 1)
                Path(path).write_text('0\n')
                os.utime(path, ns=(os.stat(path).st_mtime_ns + 10**9,) * 2)
                self.assertEqual(fill.comment_cursor(), 0)
                Path(path).write_text('1\n')
                old = os.stat(path).st_mtime - 60
                os.utime(path, (old, old))
                self.assertEqual(fill.comment_cursor(), 1)
                os.remove(path)
                self.assertEqual(fill.comment_cursor(), 0)

    def test_unchanged_file_is_not_read_again(self):
        with tempfile.TemporaryDirectory() as directory:
            path = os.path.join(directory, 'studio-droid-commentcursor')
            Path(path).write_text('1\n')
            with patch.object(fill, 'COMMENT_CURSOR', path), patch.object(fill.WATCH, 'active', False), \
                    patch.object(fill, 'COMMENT_CURSOR_SEEN', [None, 0]):
                self.assertEqual(fill.comment_cursor(), 1)
                with patch('builtins.open', side_effect=AssertionError('read again')):
                    self.assertEqual(fill.comment_cursor(), 1)


class PlayToEditTransitionTests(unittest.TestCase):
    def test_leaving_play_publishes_edit_crop_without_two_second_crop_off(self):
        fitter = fill.MobileFit()
        main = window(1100, 1300, depth=1, name='Baseplate - Roblox Studio', id=1)
        play_surface = window(432, 618, x=312, y=50, id=2)
        edit_surface = window(432, 501, x=309, y=50, id=3)
        reports = []
        with patch.object(fill, 'report_page', side_effect=lambda *a: reports.append(a) or True), \
                patch.object(fill, 'SIDE', 0), patch.object(fill, 'TABLET', False), \
                patch.object(fill, 'PLAY', True), patch.object(fill, 'TESTING', True), \
                patch.object(fill, 'CLIENT_SURFACE', [None]), patch.object(fill, 'EDIT_SURFACE', [None]), \
                patch.object(fill, 'dialog_open', return_value=False), \
                patch.object(fill, 'dialog_window', return_value=None), \
                patch.object(fill, 'plugin_init_dialog', return_value=None):
            fitter.step([main, play_surface], (432, 618), (1100, 1300), main, page='place', ui=True)
            self.assertEqual(reports[-1][1], 'crop 312 50 432 618')
            reports.clear()
            fill.PLAY = False
            fill.TESTING = False
            fitter.step([main, edit_surface], (432, 501), (1100, 1300), main, page='place', ui=True)
        self.assertTrue(reports)
        self.assertEqual(reports[-1][1], 'crop 309 50 432 501')
        self.assertTrue(fitter.quick)
        self.assertIsNone(fitter.settle)

    def test_mobile_play_keeps_device_simulator_active_on_stop(self):
        plugin = (Path(__file__).resolve().parents[1] / 'studio/src/main/assets/scripts/StudioDroidTouch.luau').read_text()
        self.assertIn('if simulated and not appMobile then', plugin)
        self.assertIn('local returnArea = appMobile and appArea or nil', plugin)
        self.assertIn('elseif returnArea and appArea == vs then', plugin)

    def test_play_server_signals_use_persistent_websocket(self):
        plugin = (Path(__file__).resolve().parents[1] / 'studio/src/main/assets/scripts/StudioDroidTouch.luau').read_text()
        self.assertIn('ws://127.0.0.1:8791/ws?play=1', plugin)
        self.assertIn('elseif kind == "signal" and type(payload) == "string" then', plugin)
        self.assertIn('serverSignal("play")', plugin)
        self.assertIn('b:FireServer("signal", msg)', plugin)
        self.assertIn('task.spawn(clientSignal, "keyboardshow")', plugin)
        self.assertIn('task.spawn(clientSignal, "keyboardhide")', plugin)
        # Verify fill.py's WSClient.read_loop queues valid text frames into PLUGIN_SIGNALS.
        frame = bytes([0x81, 4]) + b'play' + bytes([0x88, 0])
        dummy_sock = types.SimpleNamespace(sendall=lambda data: None, shutdown=lambda how: None, close=lambda: None)
        ws = fill.WSClient(dummy_sock)
        with patch.object(fill, 'PLUGIN_SIGNALS', fill.collections.deque()):
            ws.read_loop(io.BytesIO(frame))
            self.assertEqual(list(fill.PLUGIN_SIGNALS), [b'play'])
        # Verify WSClient.read_loop also publishes Play/Edit layout JSON sent as "layout {...}".
        layout_bytes = b'layout {"mode":"play","camera":true,"screen":[432,618]}'
        layout_frame = bytes([0x81, len(layout_bytes)]) + layout_bytes + bytes([0x88, 0])
        published = []
        ws2 = fill.WSClient(dummy_sock)
        with patch.object(fill.CONTROLS, 'publish', side_effect=published.append):
            ws2.read_loop(io.BytesIO(layout_frame))
        self.assertEqual(published, [{'mode': 'play', 'camera': True, 'screen': [432, 618]}])

    def test_file_import_posts_directly_to_fill_http(self):
        picker = (Path(__file__).resolve().parents[1]
                  / 'studio/src/main/java/player/studiodroid/places/FilePickerActivity.java').read_text()
        self.assertIn('http://127.0.0.1:8791/fileimport', picker)
        self.assertIn('postFileImport(getApplicationContext(), item, path);', picker)
        self.assertIn("if self.path == '/fileimport':", SCRIPT.read_text())

    def test_an_imported_files_type_picks_studios_importer(self):
        # A script picked from File > Import went to the 3D importer, which only shows an error for it.
        picker = (Path(__file__).resolve().parents[1]
                  / 'studio/src/main/java/player/studiodroid/places/FilePickerActivity.java').read_text()
        self.assertIn('String item = importItem(action, path);', picker)
        body = picker.split('static String importItem(', 1)[1].split('\n    }\n', 1)[0]
        rules = re.findall(r'name\.matches\("(.*?)"\)\)\s*return "(.*?)";', body)
        rules = [(rule.replace('\\\\', '\\'), item) for rule, item in rules]

        def item(name):
            return next((i for rule, i in rules if re.fullmatch(rule, name)), None)
        for name in ('a.lua', 'a.luau', 'a.client.lua', 'a.rbxm', 'a.rbxmx'):
            self.assertEqual(item(name), 'Import Roblox Model', name)
        for name in ('a.fbx', 'a.obj', 'a.gltf', 'a.glb'):
            self.assertEqual(item(name), 'Import', name)
        for name in ('a.png', 'lua', 'a.lua.txt'):   # (the menu item tapped decides)
            self.assertIsNone(item(name), name)

    def test_bottom_docked_import_queue_strip_does_not_hijack_3d_view(self):
        view = window(432, 330, x=241, y=50, name=None, depth=2, id=8)
        view.cls = ''
        import_queue = window(960, 151, x=0, y=451, name=None, depth=2, id=9)
        import_queue.cls = ''
        self.assertIs(fill.view_window([import_queue, view]), view)

    def test_floated_import_tab_window_is_not_treated_as_strip_window(self):
        main = window(960, 600, x=0, y=0, name='Baseplate - Roblox Studio', depth=1, id=1)
        floated = window(864, 1200, x=48, y=56, name='RobloxStudio', depth=1, id=42)
        with patch.object(fill, 'SIDE', 650), \
                patch.dict(fill.TOOL_WINDOW, size=(864, 1200), x=970), \
                patch.dict(fill.SETTINGS, id=42):
            self.assertFalse(fill.strip_window(floated, main))




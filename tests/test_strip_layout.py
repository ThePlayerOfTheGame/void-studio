import importlib.util
from pathlib import Path
import unittest
from unittest import mock

ROOT = Path(__file__).resolve().parents[1]
SPEC = importlib.util.spec_from_file_location('fill_strip_test', ROOT / 'studio/src/main/assets/scripts/fill.py')
fill = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(fill)


class StripLayoutTests(unittest.TestCase):
    def test_rotation_during_park_cancels_old_sizes(self):
        def rotate(*args, **kwargs):
            fill.TOOL_WINDOW['size'] = (316, 510)

        with mock.patch.dict(fill.TOOL_WINDOW, size=(338, 240), busy=True, x=900, slot=352, row=553), \
                mock.patch.object(fill, 'combined_panels', return_value=set()), \
                mock.patch.object(fill.MENUS, 'ask', side_effect=rotate) as ask:
            fill.park_tool_windows((338, 240))
            self.assertEqual(ask.call_count, 1)
            self.assertFalse(fill.TOOL_WINDOW['busy'])

    def test_pair_claims_output_during_park(self):
        claimed = set()
        def claim(*args, **kwargs):
            claimed.add('Output')

        with mock.patch.dict(fill.TOOL_WINDOW, size=(316, 510), x=724, slot=352, row=518), \
                mock.patch.object(fill, 'TOOL_PANELS', ('Explorer', 'Output')), \
                mock.patch.object(fill, 'LOW_MEM_2', False), \
                mock.patch.object(fill, 'combined_panels', side_effect=lambda: claimed.copy()), \
                mock.patch.object(fill.MENUS, 'ask', side_effect=claim) as ask:
            fill.park_tool_windows((316, 510))
            self.assertEqual(ask.call_count, 1)

    def test_all_tool_panels_have_slots_within_four_columns(self):
        self.assertEqual(set(fill.PANEL_SLOTS.keys()), set(fill.TOOL_PANELS))
        self.assertTrue(all(0 <= slot < fill.SCRIPT_SLOT for slot in fill.PANEL_SLOTS.values()))
        cols = -(-(fill.SCRIPT_SLOT + 1) // fill.STRIP_ROWS)
        self.assertEqual(cols, 4)

    def test_landscape_and_portrait_strip_leave_room_for_studio_window(self):
        with mock.patch.object(fill, 'strip_slots', return_value={}):
            # Portrait phone (1080x2400) and landscape phone (2400x1080)
            portrait = fill.strip_layout(['mobile', '1080', '1900', '1080', '2400', '0', '0', '120', '2000', '120'], 2400)
            landscape = fill.strip_layout(['mobile', '2400', '800', '2400', '1080', '0', '0', '120', '900', '120'], 1280)
        self.assertIsNotNone(portrait)
        self.assertIsNotNone(landscape)
        self.assertLessEqual(portrait[0], fill.STRIP_MAX)
        self.assertLessEqual(landscape[0], fill.STRIP_MAX)
        # On a 4096-wide X screen, Studio's main window must keep at least 1200 px in landscape.
        self.assertGreaterEqual(4096 - landscape[0], 1200)

    def test_tablet_script_size_spans_two_columns_at_native_dp_scale(self):
        m = ['mobile', '893', '518', '1786', '1036', '0', '34', '112', '1228', '112']
        old_tw = dict(fill.TOOL_WINDOW)
        try:
            fill.TOOL_WINDOW.update({'x': 963, 'slot': 472, 'row': 653, 'k': 1.98, 'size': (462, 645)})
            with mock.patch.object(fill, 'TABLET', True), \
                    mock.patch.object(fill, 'SIDE', 1888), \
                    mock.patch.object(fill, 'combined_panels', return_value={'Explorer', 'Properties'}):
                sx, sy, ww, wh = fill.script_size((893, 614), 1786, (2848, 1310), m)
            self.assertEqual(sx, 963 + 472)
            self.assertEqual(sy, 360)
            self.assertGreaterEqual(ww, 880)
            self.assertLessEqual(ww, 920)
            self.assertGreaterEqual(wh, 640)
            # When Terrain/Comments occupies col 2 ("!col2"), script stays within col 1.
            with mock.patch.object(fill, 'TABLET', True), \
                    mock.patch.object(fill, 'SIDE', 1888), \
                    mock.patch.object(fill, 'combined_panels', return_value={'Explorer', 'Properties', '!col2'}):
                sx2, sy2, ww2, wh2 = fill.script_size((893, 614), 1786, (2848, 1310), m)
            self.assertEqual(sx2, 963 + 472)
            self.assertEqual(sy2, 360)
            self.assertLessEqual(ww2, 472 - 8)
        finally:
            fill.TOOL_WINDOW.clear()
            fill.TOOL_WINDOW.update(old_tw)


if __name__ == '__main__':
    unittest.main()

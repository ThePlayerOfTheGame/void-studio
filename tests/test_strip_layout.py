import importlib.util
from pathlib import Path
import unittest
from unittest import mock

ROOT = Path(__file__).resolve().parents[1]
SPEC = importlib.util.spec_from_file_location('fill_strip_test', ROOT / 'studio/src/main/assets/scripts/fill.py')
fill = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(fill)


class StripLayoutTests(unittest.TestCase):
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


if __name__ == '__main__':
    unittest.main()

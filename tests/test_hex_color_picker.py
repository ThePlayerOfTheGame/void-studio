import pathlib
import unittest

ROOT = pathlib.Path(__file__).resolve().parents[1]
TOUCH = (ROOT / 'studio/src/main/assets/scripts/StudioDroidTouch.luau').read_text()


class HexColorPickerTests(unittest.TestCase):
    def test_studio_palette_order_and_grey_pill(self):
        self.assertIn('local HEX_MAIN = {\n\t141, 301, 107, 26, 1012,', TOUCH)
        self.assertIn('local HEX_BOTTOM = { 199, 194, 1002, 325, 348, 26, 302, 311, 320, 335, 1001, 1 }', TOUCH)

    def test_studio_hexagon_sizes_and_image(self):
        self.assertIn('local HEX_STEP, HEX_W, HEX_H, HEX_RING = 16, 28, 32, 16', TOUCH)
        self.assertIn('img_set_3x_12.png', TOUCH)
        self.assertIn('Vector2.new(932, 840), Vector2.new(72, 84)', TOUCH)

    def test_nearest_centre_hit_test_and_selected_ring(self):
        self.assertIn('return bestD < HEX_STEP * HEX_STEP and best or nil', TOUCH)
        self.assertIn('ringHex(first and first.Color or nil)', TOUCH)
        self.assertNotIn('BrickColor.palette(index)', TOUCH)


if __name__ == '__main__':
    unittest.main()

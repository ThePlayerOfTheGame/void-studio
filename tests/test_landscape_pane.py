import pathlib
import unittest

ROOT = pathlib.Path(__file__).resolve().parents[1]
OVERLAY = (ROOT / 'studio/src/main/java/player/studiodroid/overlay/MobileOverlay.java').read_text()
INPUT = (ROOT / 'studio/src/main/java/player/studiodroid/input/StudioInput.java').read_text()
LORIE = (ROOT / 'lorie/src/main/java/com/termux/x11/LorieView.java').read_text()
MENU = (ROOT / 'tools/studiowin/studiomenu.c').read_text()


class LandscapePaneTests(unittest.TestCase):
    def test_pane_only_on_its_side_while_editing(self):
        self.assertIn('wideBars(activity)', OVERLAY[OVERLAY.index('private static boolean paneReserved('):][:400])
        self.assertIn('paneReserved(activity)', OVERLAY[OVERLAY.index('private static boolean paneOn('):][:200])
        self.assertIn('"explorer,properties"', OVERLAY)

    def test_picture_gives_its_right_side_to_the_pane(self):
        self.assertIn('setExtraRightInset', LORIE)
        self.assertIn('- (dimensionsFrozen ? 0 : extraRightInset)', LORIE)
        self.assertIn('view.setExtraRightInset(want);', OVERLAY)

    def test_pane_window_drawn_as_region_and_touches_mapped_into_it(self):
        pane_reg = OVERLAY[OVERLAY.index('private static void applyPaneRegion('):][:6000]
        self.assertIn('view.setRegions(all);', pane_reg)
        self.assertIn('all[pos++] = src[0]; all[pos++] = src[1]; all[pos++] = src[2]; all[pos++] = src[3];', pane_reg)
        self.assertIn('MobileOverlay.paneInput()', INPUT)
        self.assertIn('int[] m = paneMap;', INPUT)

    def test_panels_tall_enough_for_studio(self):
        self.assertIn('PANE_X_MIN_H = 440', OVERLAY)

    def test_tabs_move_between_pane_and_main(self):
        self.assertIn('if ("pane".equals(drop)) {', OVERLAY)
        self.assertIn('paneTabs(activity).remove(panel);', OVERLAY)
        self.assertIn('if (inPane(activity, panel)', OVERLAY)

    def test_main_combine_off_while_one_is_in_the_pane(self):
        body = OVERLAY[OVERLAY.index('private static boolean combinedShown'):][:500]
        self.assertIn('inPane(', body)

    def test_pane_rechecked_once_not_forever(self):
        self.assertIn('if (!isAccessory && paneRechecked.add(key))', OVERLAY)

    def test_size_op_floats_a_docked_panel_first(self):
        body = MENU[MENU.index('strcmp(op, "size")'):][:1200]
        self.assertIn('qtn_add_window(manager, panel, rect);', body)


if __name__ == '__main__':
    unittest.main()


class PaneDividerTests(unittest.TestCase):
    def test_pane_has_the_divider_and_it_drags_studios_splitter(self):
        self.assertIn('paneHandle = new SplitHandle(activity);', OVERLAY)
        self.assertIn('PluginMenus.ask("tool splitpos " + targetY + " " + pairNames);', OVERLAY)
        self.assertIn('updatePaneHandle(activity);', OVERLAY)


class DeviceShapeTests(unittest.TestCase):
    def test_shape_change_during_a_device_switch_is_not_lost(self):
        touch = (ROOT / 'studio/src/main/assets/scripts/StudioDroidTouch.luau').read_text()
        body = touch[touch.index('function enableEditorTouch()'):touch.index('function play(area)')]
        self.assertIn('task.defer(enableEditorTouch)', body)

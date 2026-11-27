"""The editor's camera stick lets a tap through, and the panel buttons live in the Home ribbon (2026-11-21)."""
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
CONTROLS = (ROOT / 'lorie/src/main/java/com/termux/x11/input/StudioControls.java').read_text()
OVERLAY = (ROOT / 'studio/src/main/java/player/studiodroid/overlay/MobileOverlay.java').read_text()


class StickTapTests(unittest.TestCase):
    def test_editor_stick_waits_for_a_drag(self):
        # Landing in the editor's stick area is a camera-area finger (a tap clicks what is under it) ...
        self.assertIn('finger.stickWait = true;', CONTROLS)
        # ... that becomes the stick only once it moves, from where it landed.
        self.assertIn('if (f.stickWait && !f.moved && Math.hypot(x - f.startX, y - f.startY) / scale > 4) {', CONTROLS)
        self.assertIn('f.role = MOVE;', CONTROLS)
        # No shift-click hold for a resting thumb, and no tap after a long rest.
        self.assertIn('!finger.stickWait && !finger.moved && lookFingers() == 1', CONTROLS)
        self.assertIn('!(f.stickWait && android.os.SystemClock.uptimeMillis() - f.downAt > HOLD_MS)', CONTROLS)

    def test_a_3d_handle_in_the_stick_area_is_the_handles(self):
        # Moon's rotate balls (or Studio's handles) under the stick: grips win, as anywhere in the view.
        self.assertIn('stick.contains(x, y) && !blocked && moveId < 0\n                && !onGrip(x, y)) {', CONTROLS)
        # The editor never takes the stick at once (that branch is the game's).
        self.assertIn('} else if (!(protectStickBlocks && !rawStick)', CONTROLS)

    def test_stick_finger_beside_a_camera_finger_is_no_pinch(self):
        # One finger turning the camera, a thumb put on the stick: that was two camera fingers, a zoom.
        self.assertIn('f.role == LOOK && !f.stickWait) {', CONTROLS)
        self.assertIn('for (Finger f : fingers) if (f != null && f.role == LOOK && !f.stickWait) n++;', CONTROLS)
        self.assertIn('} else if (f.role == LOOK && !f.stickWait) {', CONTROLS)

    def test_play_stick_is_unchanged(self):
        # In a game the stick still takes its finger at once (protectStickBlocks is the editor's).
        self.assertIn('if (protectStickBlocks && !rawStick && stick != null && stick.contains(x, y)', CONTROLS)


class SnapZoneTests(unittest.TestCase):
    def test_a_finger_in_a_zone_presses_the_nearest_control(self):
        self.assertIn('Snap snap = rawId < 0 ? snapAt(x, y) : null;', CONTROLS)
        self.assertIn('finger.offX = inside(x, snap.control.x, snap.control.w) - x;', CONTROLS)
        # Its press, moves and release all keep the offset.
        self.assertIn('sink.raw(TouchContactState.BEGIN, id, x + finger.offX, y + finger.offY);', CONTROLS)
        self.assertIn('sink.raw(TouchContactState.UPDATE, id, x + f.offX, y + f.offY);', CONTROLS)
        self.assertIn('sink.raw(TouchContactState.END, id, x + f.offX, y + f.offY);', CONTROLS)
        app = (ROOT / 'studio/src/main/java/player/studiodroid/input/StudioInput.java').read_text()
        self.assertIn('JSONArray snapList = (JSONArray) data.remove("snaps");', app)
        self.assertIn('controls.snaps(snaps);', app)


class RibbonPanelsTests(unittest.TestCase):
    def test_panels_zoom_and_insert_are_in_the_home_ribbon(self):
        self.assertIn('ribbonCell(activity, row, "explorer", "Explorer", "panel:explorer", v -> onPanelButton(activity, "explorer"));', OVERLAY)
        self.assertIn('ribbonCell(activity, row, "properties", "Properties", "panel:properties", v -> onPanelButton(activity, "properties"));', OVERLAY)
        self.assertIn('ribbonCell(activity, row, "output", "Output", "panel:output", v -> onPanelButton(activity, "output"));', OVERLAY)
        self.assertIn('ribbonCell(activity, row, "zoom", "Zoom To", "zoom", v -> zoomTo(activity));', OVERLAY)
        self.assertIn('View insert = insertCell(activity, true);', OVERLAY)

    def test_bottom_keeps_only_the_tools_row(self):
        self.assertNotIn('chromeTabCells', OVERLAY)
        self.assertNotIn('TABS_DP', OVERLAY)
        self.assertIn('setLorieMargins(activity, dp(activity, TOP_DP + nameDp()), 0);', OVERLAY)
        # Carrying a Toolbox item onto Explorer still opens Explorer's tab, now from the ribbon's button.
        self.assertIn('if ("panel:explorer".equals(c[1])) explorer = (View) c[0];', OVERLAY)


if __name__ == '__main__':
    unittest.main()

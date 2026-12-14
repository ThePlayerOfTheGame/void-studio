import os
import pathlib
import sys
import types
import unittest
from unittest.mock import patch

ROOT = pathlib.Path(__file__).resolve().parent.parent
sys.path.insert(0, str(ROOT / "studio/src/main/assets/scripts"))
import fill  # noqa: E402


def make_win(w, h, x=0, y=0, name="Place - Roblox Studio", wid=1):
    win = types.SimpleNamespace(
        id=wid, x=x, y=y, w=w, h=h, name=name, cls="steam_proton",
        children=[],
    )
    win.geometry = lambda: (win.x, win.y, win.w, win.h)
    return win


class SplitScreenResizeTests(unittest.TestCase):
    def test_exiting_split_screen_does_not_feed_letterbox_into_chrome_h(self):
        # Coming back from split-screen: X screen is portrait (960 x 1300 usable),
        # target is tall full-screen (1080 x 1250), but the stale simulated-phone viewport
        # is still a short, wide split-screen strip (900 x 250) -> 1050 px of vertical letterbox.
        fit = fill.MobileFit()
        main = make_win(960, 1300, wid=1)
        view = make_win(900, 250, x=30, y=180, name="RobloxStudio", wid=2)
        reports = []
        with patch.dict(os.environ, {"SD_LOW_MEMORY": "0"}), \
                patch.object(fill, "SIDE", 0), \
                patch.object(fill, "PLAY", False), \
                patch.object(fill, "TESTING", False), \
                patch.object(fill, "SCRIPT", False), \
                patch.object(fill, "dialog_open", lambda *a: False), \
                patch.object(fill, "plugin_init_dialog", lambda *a: None), \
                patch.object(fill, "dialog_window", lambda *a: None), \
                patch.object(fill, "view_window", lambda *a: view), \
                patch.object(fill, "picture_rect", lambda v, m: (v.x, v.y, v.w, v.h)), \
                patch.object(fill, "side_for", lambda h: 0), \
                patch.object(fill, "report_page", lambda sz, *a: reports.append(sz)):
            fit.changed = -100.0
            fit.step([main, view], (1080, 1250), (960, 1300), main, generation=fill.mode_generation())
            # Second step after initial measurement if needed
            fit.changed = -100.0
            fit.step([main, view], (1080, 1250), (960, 1300), main, generation=fill.mode_generation())
        self.assertIsNotNone(fit.pending, "expected MobileFit to issue a resize")
        asked_w, asked_h = fit.pending
        self.assertNotEqual((asked_w, asked_h), (960, 1300))
        # With chrome_h clamped to 460 (instead of 1050 of split-screen letterbox),
        # asked_h is 1724 instead of exploding past 2300.
        self.assertEqual((asked_w, asked_h), (1152, 1724))

    def test_mobile_overlay_hides_stale_rail_panels_when_strip_x_shifts(self):
        overlay = (ROOT / "studio/src/main/java/player/studiodroid/overlay/MobileOverlay.java").read_text(encoding="utf-8")
        self.assertIn("lastStripX > 0 && toolSize[2] != lastStripX", overlay)
        self.assertIn("for (String t : railPlaced)", overlay)
        self.assertIn('PluginMenus.ask("tool hide " + panelName(t));', overlay)


if __name__ == "__main__":
    unittest.main()

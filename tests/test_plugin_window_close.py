"""Plugin windows (Plugins > Manage Plugins): shown on the place's tab and closed without hanging Studio (2026-11-21)."""
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
OVERLAY = (ROOT / 'studio/src/main/java/player/studiodroid/overlay/MobileOverlay.java').read_text()
TOUCH = (ROOT / 'studio/src/main/assets/scripts/StudioDroidTouch.luau').read_text()
COMMANDS = (ROOT / 'studio/src/main/assets/scripts/appcommands.py').read_text()
VISUALS = (ROOT / 'studio/src/main/java/player/studiodroid/overlay/TouchVisuals.java').read_text()
INPUT = (ROOT / 'studio/src/main/java/player/studiodroid/input/StudioInput.java').read_text()


class PluginWindowTests(unittest.TestCase):
    def test_opened_over_a_panel_tab_it_shows_on_the_place_tab(self):
        # Left on Explorer's tab, the loading mark waited for Explorer's (put away) window over the plugin's.
        self.assertIn('if (panel != null && isPanelTab(chromeTab)) {', OVERLAY)
        self.assertIn('isPanelTab(chromeTab) && toolCrop == null && pluginPanel == null', OVERLAY)

    def test_closed_by_the_touch_plugin_first(self):
        # Qtitan's close of Manage Plugins hung Studio's main thread; the widget switched off instead.
        self.assertIn('sendCommand(activity, "closepluginui " + panel);', OVERLAY)
        self.assertLess(OVERLAY.index('sendCommand(activity, "closepluginui " + panel);'),
                        OVERLAY.index('PluginMenus.ask("tool close " + panel);'))
        self.assertIn('cmd:sub(1, 14) == "closepluginui "', TOUCH)
        self.assertIn('g.Enabled = false', TOUCH)
        self.assertIn("'closepluginui '", COMMANDS)

    def test_stick_rest_not_drawn_over_a_plugin_window(self):
        self.assertIn('if (restHidden && controls.stickTouch() == null) return;', VISUALS)
        self.assertIn('visuals.setRestHidden(area != null);', INPUT)


if __name__ == '__main__':
    unittest.main()

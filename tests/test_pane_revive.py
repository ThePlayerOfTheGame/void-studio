"""A Luau panel (Explorer, Properties, the Toolbox) brought back from off the screen is resized a pixel and back: one
Studio had to redraw while "tool hide" kept it away came back a still frame that took taps and scrolls but never
showed them (POCO, 2026-12-12: Explorer in a play test's Server view, after a turn or the pane folded and opened)."""
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
OVERLAY = (ROOT / 'studio/src/main/java/player/studiodroid/overlay/MobileOverlay.java').read_text()


def body(signature, size=1200):
    return OVERLAY[OVERLAY.index(signature):][:size]


class PaneReviveTests(unittest.TestCase):
    def test_nudge_is_a_pixel_taller_and_back(self):
        nudge = body('private static void nudgeWindow(', 700)
        self.assertIn('if (!current.getAsBoolean()) return;', nudge)
        self.assertIn('PluginMenus.ask(cmd + (h + 1) + " " + names);', nudge)
        self.assertIn('PluginMenus.ask(cmd + h + " " + names);', nudge)
        self.assertIn('TOOL_WINDOWS.execute(', nudge)   # (behind the pane's own asks, never alongside them)
        settle = body('private static void paneSettle(', 300)
        self.assertIn('nudgeWindow(() -> key.equals(paneWanted), "tool size "', settle)

    def test_revive_leaves_output_alone(self):
        revive = body('private static void paneRevive(', 300)
        self.assertIn('names.equals(panelName("output"))', revive)
        self.assertIn('h <= 100', revive)
        self.assertIn('handler.postDelayed(() -> nudgeWindow(current, cmd, h, names), 400);', revive)

    def test_explorer_keeps_its_size_through_tab_restore(self):
        sync = OVERLAY.split('private static void syncPaneWindow(', 1)[1].split('\n    }', 1)[0]
        self.assertIn('if (paneHiddenForTab || restoringPane || tabOverPane()) return;', sync)
        self.assertLess(sync.index('paneHiddenForTab'), sync.index('paneShapeKey'))
        self.assertIn('else if (both && paneSettled.add(key))', sync)
        self.assertIn('!paneSplitDragging, reviveCmd[0], reviveH[0], names)', sync)

    def test_right_pane_revives_what_it_brings_back(self):
        sync = OVERLAY.split('private static void syncPaneWindow(', 1)[1].split('\n    }', 1)[0]
        self.assertIn('reviveCmd[0] = "tool combine " + x + " " + y + " " + w + " ";', sync)
        self.assertIn('reviveH[0] = askH;', sync)
        self.assertIn('reviveCmd[0] = "tool size " + x + " " + y + " " + askW + " ";', sync)
        self.assertIn('if (!names.equals(paneLive)) {', sync)
        self.assertIn('paneRevive(() -> key.equals(paneWanted), reviveCmd[0], reviveH[0], names);', sync)
        self.assertIn('paneLive = null;', body('private static void paneOff(', 400))

    def test_left_pane_revives_what_it_brings_back(self):
        sync = OVERLAY.split('private static void syncLeftPaneWindow(', 1)[1].split('\n    }', 1)[0]
        self.assertLess(sync.index('if (got == null)'), sync.index('leftPaneSrc = got;'))
        self.assertIn('if (railPane && leftPaneSrc == null)', sync)
        self.assertIn('if (key.equals(leftPaneWanted)) TOOL_WINDOWS.execute(placeLeft);', sync)
        self.assertIn('String reviveCmd = "tool size " + x + " " + y + " " + askW + " ";', sync)
        self.assertIn('if (!names.equals(leftPaneLive)) {', sync)
        self.assertIn('paneRevive(() -> key.equals(leftPaneWanted), reviveCmd, reviveH, names);', sync)
        self.assertIn('leftPaneLive = null;', body('private static void leftPaneOff(', 300))

    def test_tabs_revive_what_they_bring_back(self):
        sync = body('private static void syncToolWindow(', 26000)
        self.assertIn('toolLive = null;   // (its window put away', sync)
        self.assertIn('if (next != null && !pluginDock && !want.equals(toolLive)) {', sync)
        self.assertIn('paneRevive(() -> key.equals(toolWanted), (pair ? "tool combine " : "tool size ")', sync)

    def test_phone_catalog_owns_its_measured_window(self):
        sync = OVERLAY.split('private static void syncToolWindow(', 1)[1].split('\n    }', 1)[0]
        self.assertIn('("toolbox".equals(chromeTab) || "assets".equals(chromeTab))', sync)
        self.assertIn('boolean shapePanel = phoneChat || phoneCenter || tabletCenter || phoneCatalog || (tabletUpright && !pair);', sync)
        self.assertIn('room != null && (pair || shapePanel)', sync)
        self.assertLess(sync.index('if (shapePanel && centerTabMade.add(want)) syncCombinedFlag();'),
                        sync.index('pluginDock ? "tool float " : "tool show "'))
        self.assertIn('phoneCatalog ? Math.min(288, maxSlotW)', sync)

    def test_loading_marks_follow_each_rail_and_clear_on_close(self):
        regions = OVERLAY.split('private static void applyPaneRegion(', 1)[1].split('\n    }', 1)[0]
        self.assertIn('leftLoader.rail(activity, panes && leftPaneOn(activity), showLeft, true)', regions)
        self.assertIn('rightLoader.rail(activity, panes && paneOn(activity), showPane, false)', regions)
        self.assertIn('!dialogRegion && !settingsWaiting\n                && (railsShown(activity) || wideTablet(activity))', regions)
        # Another panel on a tablet: the last one's (now empty) place gives way to the mark, as under the rails.
        self.assertIn('if ((railPane || tablet) && paneSrc != null && !names.equals(paneLive)) {', OVERLAY)
        loader = OVERLAY.split('private static final class PanelLoader {', 1)[1].split('\n    }', 1)[0]
        self.assertIn('finish(open ? 400 : 0)', loader)
        self.assertIn('mark.removeCallbacks(hide)', loader.split('void show(', 1)[1])
        rotated = OVERLAY.split('private static void rotated()', 1)[1].split('\n    }', 1)[0]
        self.assertIn('if (!Runtime.isTablet(activity)) outputSrc = null;', rotated)


if __name__ == '__main__':
    unittest.main()

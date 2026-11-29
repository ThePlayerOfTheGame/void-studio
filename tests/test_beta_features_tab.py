"""Native Android Beta Features tab, dock loading indicator, and landscape-to-portrait recovery."""
import pathlib
import unittest

ROOT = pathlib.Path(__file__).resolve().parents[1]
JAVA = ROOT / 'studio/src/main/java/player/studiodroid/overlay'
OVERLAY = (JAVA / 'MobileOverlay.java').read_text()
BETA = (JAVA / 'BetaFeaturesTab.java').read_text()
MENU_C = (ROOT / 'tools/studiowin/studiomenu.c').read_text()


class BetaFeaturesTabTests(unittest.TestCase):
    def test_dll_exposes_beta_features_bridge(self):
        self.assertIn('!strcmp(cmd, "betalist")', MENU_C)
        self.assertIn('!strncmp(cmd, "betasave ", 9)', MENU_C)
        self.assertIn('!strcmp(cmd, "betacancel")', MENU_C)
        self.assertIn('BetaFeaturesDialog', MENU_C)
        self.assertIn('?cellWidget@QTableWidget@@QEBAPEAVQWidget@@HH@Z', MENU_C)
        self.assertIn('?click@QAbstractButton@@QEAAXXZ', MENU_C)

    def test_native_beta_features_tab_wired_into_overlay(self):
        self.assertIn('BetaFeaturesTab.sync(', OVERLAY)
        self.assertIn('BetaFeaturesTab.reset();', OVERLAY)
        self.assertIn('PluginMenus.ask("betalist")', BETA)
        self.assertIn('betasave ', BETA)
        self.assertIn('PluginMenus.ask("betacancel")', BETA)
        self.assertIn('Search beta features…', BETA)
        self.assertIn('Auto-Enable Upcoming Features', BETA)


class PanelAndDockLoadTests(unittest.TestCase):
    def test_bottom_dock_shows_loading_indicator(self):
        self.assertIn('private static void showDockLoading(', OVERLAY)
        self.assertIn('showDockLoading(activity, view, oDst, oDst != null && outputSrc == null', OVERLAY)

    def test_animation_and_assets_recheck_faster(self):
        self.assertIn('|| "plugins".equals(tab) || "animation".equals(tab);', OVERLAY)
        self.assertIn('new int[] {3000, 7000, 15000, 30000, 50000, 80000}', OVERLAY)
        self.assertIn('if (waitPanel(name, 2500, "animation")', OVERLAY)

    def test_pane_off_refreshes_mode_for_portrait_resize(self):
        self.assertIn('toolWanted = null;\n            applyMode(activity);', OVERLAY)


if __name__ == '__main__':
    unittest.main()

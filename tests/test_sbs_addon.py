"""Studio Build Suite (SBS) mobile add-on (StudioDroidSBS.luau)."""
import pathlib
import unittest

ROOT = pathlib.Path(__file__).resolve().parents[1]
SCRIPTS = ROOT / 'studio/src/main/assets/scripts'
SBS = (SCRIPTS / 'StudioDroidSBS.luau').read_text()
STUDIO_SH = (SCRIPTS / 'studio.sh').read_text()


class SBSAddonTests(unittest.TestCase):
    def test_sbs_addon_installed_by_studio_sh(self):
        self.assertIn('install_sbs()', STUDIO_SH)
        self.assertIn('StudioDroidSBS.luau', STUDIO_SH)
        self.assertIn('StudioDroidSBS.lua', STUDIO_SH)

    def test_sbs_addon_scales_and_anchors_below_tab_strip(self):
        self.assertIn('CoreGui:FindFirstChild("sbs")', SBS)
        self.assertIn('applyScaleToChildren(frame, s)', SBS)
        self.assertIn('_G.__sdMobile', SBS)
        self.assertIn('topInset', SBS)
        self.assertIn('_G.__sdSBSCleanup', SBS)

    def test_sbs_addon_has_collapse_pill_and_scroll_controls(self):
        self.assertIn('TogglePill', SBS)
        self.assertIn('ScrollUp', SBS)
        self.assertIn('ScrollDown', SBS)
        self.assertIn('restoreFrame(', SBS)

    def test_sbs_addon_hides_panel_when_deactivated(self):
        # SBS DeactivateGUI() leaves Screen.Enabled true and toggles MouseOver.Visible false.
        self.assertIn('FindFirstChild("MouseOver")', SBS)
        self.assertIn('not mouseOver.Visible', SBS)
        self.assertIn('restoreFrame(true)', SBS)
        self.assertIn('trackedScreen.Enabled = false', SBS)
        self.assertIn('collapsed = false', SBS)

    def test_sbs_addon_clears_watched_sets_and_reenables_panel_on_reactivate(self):
        clear_fn = SBS[SBS.index('local function clearHandleConns()'):SBS.index('local function watchSBSHandle')]
        self.assertIn('table.clear(watchedHandles)', clear_fn)
        self.assertIn('table.clear(watchedButtons)', clear_fn)
        find_fn = SBS[SBS.index('local function findSBS()'):SBS.index('local trackedScreen')]
        self.assertIn('screen == disabledScreen', find_fn)
        self.assertIn('screen.Enabled = true', find_fn)


if __name__ == '__main__':
    unittest.main()

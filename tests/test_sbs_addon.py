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
        self.assertIn('restoreFrame()', SBS)


if __name__ == '__main__':
    unittest.main()

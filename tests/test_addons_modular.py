"""Modular mobile plugin add-on framework (_G.VoidStudioAddons v1) and Rojo add-on."""
from pathlib import Path
import subprocess
import tempfile
import unittest

ROOT = Path(__file__).resolve().parent.parent
SCRIPTS = ROOT / 'studio/src/main/assets/scripts'
TOUCH = (SCRIPTS / 'StudioDroidTouch.luau').read_text()
ROJO = (SCRIPTS / 'StudioDroidRojo.luau').read_text()
SBS = (SCRIPTS / 'StudioDroidSBS.luau').read_text()
ANIM = (SCRIPTS / 'StudioDroidAnimators.luau').read_text()
STUDIO_SH = (SCRIPTS / 'studio.sh').read_text()


class ModularAddonFrameworkTests(unittest.TestCase):
    def test_touch_exposes_v1_registry_and_flushes_pending_addons(self):
        self.assertIn('_G.VoidStudioAddons = {', TOUCH)
        self.assertIn('version = 1', TOUCH)
        self.assertIn('_G.__sdPendingAddons', TOUCH)
        self.assertIn('addonWidgetRule(g)', TOUCH)
        self.assertIn('addonCoreGuiExcluded(g.Name)', TOUCH)
        self.assertIn('notifyAddonsState()', TOUCH)

    def test_all_shipped_addons_register_with_load_order_fallback(self):
        for name, src, addon_id in (
            ('StudioDroidAnimators.luau', ANIM, 'id = "animators"'),
            ('StudioDroidSBS.luau', SBS, 'id = "sbs"'),
            ('StudioDroidRojo.luau', ROJO, 'id = "rojo"'),
        ):
            self.assertIn(addon_id, src, name)
            self.assertIn('_G.VoidStudioAddons.register', src, name)
            self.assertIn('_G.__sdPendingAddons', src, name)

    def test_rojo_addon_handles_multi_widget_and_toast_connect(self):
        self.assertIn('matchWidget = matchRojoWidget', ROJO)
        self.assertIn('return "ignore"', ROJO)
        self.assertIn('return "allow"', ROJO)
        self.assertIn('api.allowWidgets(15)', ROJO)
        self.assertIn('serving at ', ROJO)

    def test_studio_sh_install_addons_copies_builtin_and_community(self):
        res = subprocess.run(['bash', '-n', str(SCRIPTS / 'studio.sh')], capture_output=True, text=True)
        self.assertEqual(res.returncode, 0, res.stderr)
        lines = STUDIO_SH.splitlines()
        start = next(i for i, l in enumerate(lines) if l.startswith('install_addons()'))
        end = next(i for i in range(start + 1, len(lines)) if lines[i] == '}') + 1
        fn = '\n'.join(lines[start:end])

        with tempfile.TemporaryDirectory() as tmp:
            t = Path(tmp)
            prefix = t / 'prefix'
            community = prefix / 'drive_c/users/user/AppData/Local/Roblox/Void/Addons'
            community.mkdir(parents=True)
            (community / 'CommunityTool.luau').write_text('-- community addon\n')
            (community / 'OtherTool.lua').write_text('-- other addon\n')
            # Redirect /opt/studio-droid/scripts to the repo's scripts folder for the test.
            fn_test = fn.replace('/opt/studio-droid/scripts', str(SCRIPTS)).replace(
                '/root/.studio-droid-addons', str(t / 'empty-addons'))
            script = f'set -u\nWINEPREFIX="{prefix}"\nUSER=user\n{fn_test}\ninstall_addons\n'
            r = subprocess.run(['bash', '-c', script], capture_output=True, text=True)
            self.assertEqual(r.returncode, 0, r.stderr)
            plugins = prefix / 'drive_c/users/user/AppData/Local/Roblox/Plugins'
            self.assertTrue((plugins / 'StudioDroidRojo.lua').is_file())
            self.assertTrue((plugins / 'CommunityTool.lua').is_file())
            self.assertTrue((plugins / 'OtherTool.lua').is_file())
            # Touch, Animators, and SBS are installed by their own functions, not duplicated here.
            self.assertFalse((plugins / 'StudioDroidTouch.lua').exists())


if __name__ == '__main__':
    unittest.main()

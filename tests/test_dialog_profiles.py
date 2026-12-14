"""Regression tests for config-driven dialog profiles (auto-tab, scaling, special cropping) and qaction log parsing."""
import importlib.util
import json
from pathlib import Path
import types
import unittest
from unittest.mock import patch
import sys

ROOT = Path(__file__).resolve().parents[1]
SCRIPTS = ROOT / 'studio/src/main/assets/scripts'


def _load(name):
    spec = importlib.util.spec_from_file_location(name, SCRIPTS / f'{name}.py')
    mod = importlib.util.module_from_spec(spec)
    with patch.dict(sys.modules, {'xlib': types.ModuleType('xlib')}):
        spec.loader.exec_module(mod)
    return mod


sys.path.insert(0, str(SCRIPTS))
studiodialogs = _load('studiodialogs')
studiolog = _load('studiolog')


class DialogProfilesTests(unittest.TestCase):
    def test_default_profiles_json_is_valid_and_loads(self):
        profiles = studiodialogs.load_profiles()
        self.assertGreaterEqual(len(profiles), 5)
        ids = {p['id'] for p in profiles}
        self.assertIn('message_box', ids)
        self.assertIn('publish_place', ids)
        self.assertIn('asset_config', ids)
        self.assertIn('version_notes', ids)

    def test_match_profile_distinguishes_qmessagebox_from_publish_tab(self):
        # A QMessageBox titled "Publish to Roblox" (e.g. error box) stays a dialog, not a full-screen tab.
        msg = studiodialogs.match_profile('Publish to Roblox', 'QMessageBox')
        self.assertEqual(msg['id'], 'message_box')
        self.assertEqual(msg['mode'], 'dialog')
        # A real Publish dialog converts into a full-screen tab.
        tab = studiodialogs.match_profile('Publish to Roblox', 'QDialog')
        self.assertEqual(tab['id'], 'publish_place')
        self.assertEqual(tab['mode'], 'tab')
        self.assertEqual(tab['tab_title'], 'Publish')

    def test_apply_crop_insets_supports_pixels_and_fractions(self):
        # Pixel insets
        self.assertEqual(studiodialogs.apply_crop_insets([100, 50, 400, 300], [10, 20, 10, 30]),
                         [110, 70, 380, 250])
        # Fractional insets
        self.assertEqual(studiodialogs.apply_crop_insets([0, 0, 1000, 500], [0.1, 0.1, 0.1, 0.2]),
                         [100, 50, 800, 350])
        # Over-aggressive crop falls back safely
        self.assertEqual(studiodialogs.apply_crop_insets([0, 0, 100, 100], [50, 50, 50, 50]),
                         [0, 0, 100, 100])

    def test_scale_command_honors_profile_overrides(self):
        info = {'hwnd': 42, 'qclass': 'QDialog'}
        cmd_tab = studiodialogs.scale_command(info, 300, 200, (1080, 1920), room=(600, 900, 16),
                                              profile={'mode': 'tab', 'fill_room': True})
        self.assertEqual(cmd_tab, 'dialogscale 42 16 600 900 600 900')
        cmd_dlg = studiodialogs.scale_command(info, 500, 400, (1080, 1920), room=(600, 900, 16),
                                              profile={'mode': 'dialog', 'font_px': 18})
        self.assertEqual(cmd_dlg, 'dialogscale 42 18 1036 1728')

    def test_room_scale_enlarges_the_tab_window(self):
        info = {'hwnd': 42, 'qclass': 'QDialog'}
        cmd = studiodialogs.scale_command(info, 300, 200, (1080, 1920), room=(600, 900, 16),
                                          profile={'mode': 'tab', 'fill_room': True, 'room_scale': 1.2})
        self.assertEqual(cmd, 'dialogscale 42 16 720 1080 720 1080')
        capped = studiodialogs.scale_command(info, 300, 200, (700, 1000), room=(600, 900, 16),
                                             profile={'mode': 'tab', 'room_scale': 1.2})
        self.assertEqual(capped, 'dialogscale 42 16 672 920 672 920')

    def test_studiolog_preserves_qaction_arguments(self):
        src = (SCRIPTS / 'studiolog.py').read_text(encoding='utf-8')
        self.assertIn('(?:pluginui|menu|export|tabs|qaction)', src)

    def test_studio_sh_keeps_place_version_history(self):
        src = (SCRIPTS / 'studio.sh').read_text(encoding='utf-8')
        self.assertIn('PlaceVersionHistory', src)
        self.assertIn('PublishPlaceAs.rbxm', src)
        self.assertIn('ConvertToPackage.rbxm', src)
        self.assertIn('ConnectionIndicator.rbxm', src)

    def test_fill_routes_publish_and_saveas_through_qaction(self):
        src = (SCRIPTS / 'fill.py').read_text(encoding='utf-8')
        self.assertIn("'publish': 'publishToRobloxAction'", src)
        self.assertIn("'publishas': 'publishToRobloxAsAction'", src)
        self.assertIn("'saveas': 'savePlaceToRobloxAsAction'", src)

    def test_experience_settings_back_returns_to_main_activity(self):
        src = (ROOT / 'studio/src/main/java/player/studiodroid/settings/ExperienceSettingsActivity.java').read_text(encoding='utf-8')
        self.assertIn('private void returnToStudio()', src)
        self.assertIn('com.termux.x11.MainActivity.class', src)


if __name__ == '__main__':
    unittest.main()

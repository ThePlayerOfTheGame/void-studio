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

    def test_asset_config_keeps_footer_in_landscape_and_caps_height_in_portrait(self):
        prof = studiodialogs.match_profile('Asset Configuration', 'QDialog')
        self.assertEqual(prof['id'], 'asset_config')
        info = {'hwnd': 77, 'qclass': 'QDialog', 'settings': True, 'tab': 'Upload'}
        with patch.dict('os.environ', {'SD_DENSITY': '440', 'SD_TABLET': '0'}):
            self.assertNotIn('sidebar_width', prof)
            # Portrait caps the full window at the available X screen height.
            port = studiodialogs.scale_command(info, 900, 700, (3776, 1190), room=(714, 1104, 21), profile=prof)
            self.assertEqual(port, 'dialogscale 77 21 1080 1138 1080 1138')
            land = studiodialogs.scale_command(info, 900, 700, (3776, 1190), room=(1786, 884, 29), profile=prof)
            self.assertEqual(land, 'dialogscale 77 29 1080 535 1080 535')
        with patch.dict('os.environ', {'SD_DENSITY': '320', 'SD_TABLET': '1'}):
            # Tablet landscape (2400x1250 room): keeps full side-by-side preview without sidebar crop.
            tab = studiodialogs.scale_command(info, 900, 700, (3776, 1600), room=(2400, 1250, 22), profile=prof)
            self.assertEqual(tab, 'dialogscale 77 22 1080 562 1080 562')

    def test_avatar_validation_prompt_fits_its_close_button(self):
        profile = studiodialogs.match_profile('Avatar Item Category Errors', 'QDialog')
        self.assertEqual(profile['mode'], 'dialog')
        info = {'hwnd': 77, 'qclass': 'QDialog', 'text': [], 'buttons': []}
        for height in (213, 269):
            self.assertEqual(studiodialogs.scale_command(info, 342, height, (2848, 1300),
                             room=(1080, 1500, 21), profile=profile),
                             'dialogscale 77 12 420 300 420 300')

    def test_small_luau_prompt_skips_qt_dialogscale(self):
        # Discard confirmation over Asset Configuration: small Luau QDialog (no Qt buttons/text),
        # left unscaled in Qt so MobileOverlay zooms it like the Save prompt card.
        info = {'hwnd': 590154, 'title': 'Discard', 'qclass': 'QDialog', 'text': [], 'buttons': [], 'checks': []}
        self.assertIsNone(studiodialogs.scale_command(info, 272, 125, (3776, 1190), room=(714, 1104, 21)))

    def test_teaching_tip_keeps_the_size_studio_painted_its_card_at(self):
        # The Animation Editor's first-time tips: a larger font moved the text off their painted cards.
        info = {'hwnd': 65832, 'title': 'RobloxStudio', 'qclass': 'CalloutImpl', 'text': ['Curve Editor'],
                'buttons': [{'name': 'Got it!'}], 'checks': []}
        self.assertIsNone(studiodialogs.scale_command(info, 320, 200, (4736, 1300), room=(714, 1104, 21)))
        # The same card as a plain window would still be enlarged.
        self.assertIsNotNone(studiodialogs.scale_command(dict(info, qclass='QDialog'), 320, 200, (4736, 1300)))

    def test_teaching_tip_is_cropped_to_its_card(self):
        # The Curve Editor tip as studiomenu.dll read it: the card is 10 px in (its pointer 23 px from the top).
        window = [2032, 47, 338, 211]
        objects = [['QVBoxLayout', 0, 0, 1, 1], ['QLabel', 2062, 90, 278, 22], ['QLabel', 2062, 122, 278, 60],
                   ['QPushButton', 2218, 192, 122, 34], ['RESTRICTED_RuiHyperlink', 2062, 192, 78, 34]]
        insets = studiodialogs.card_insets(window, objects)
        self.assertEqual(insets, [12, 25, 12, 14])
        self.assertEqual(studiodialogs.apply_crop_insets(window, insets), [2044, 72, 314, 172])
        self.assertIsNone(studiodialogs.card_insets(window, []))
        self.assertIsNone(studiodialogs.card_insets(window, objects[:1]))

    def test_teaching_tips_are_drawn_at_the_tabs_text_size_whatever_their_height(self):
        overlay = (ROOT / 'studio/src/main/java/player/studiodroid/overlay/MobileOverlay.java').read_text()
        self.assertIn('"CalloutImpl".equals(dialogJson(json).optString("qclass"))', overlay)
        self.assertIn('if (!tab && teachingTip(dialogInfo)) k = Math.min(k, tabTextPx(activity) / 12f);', overlay)

    def test_floating_dialogs_match_the_app_tabs_instead_of_a_fixed_tablet_size(self):
        overlay = (ROOT / 'studio/src/main/java/player/studiodroid/overlay/MobileOverlay.java').read_text()
        self.assertIn('private static int dialogFontPx(String json)', overlay)
        self.assertIn('k = Math.min(k, tabTextPx(activity) / (font > 0 ? font : 15f));', overlay)
        # The old fixed 540 x 440 dp tablet cap blew the card up much larger than the surrounding tab labels.
        self.assertNotIn('float maxW = dp(activity, 540), maxH = dp(activity, 440);', overlay)

    def test_modal_prompt_above_settings_tab_wins_dialog_window(self):
        fill = _load('fill')
        main = types.SimpleNamespace(id=1, depth=1, viewable=True, cls='steam_app', name='Place - Roblox Studio',
                                     x=0, y=0, w=960, h=1100, popup=False)
        upload = types.SimpleNamespace(id=10, depth=1, viewable=True, cls='steam_app', name='Asset Configuration',
                                       x=79, y=0, w=936, h=1132, popup=False)
        discard = types.SimpleNamespace(id=20, depth=1, viewable=True, cls='steam_app', name='Discard',
                                        x=331, y=484, w=272, h=125, popup=False)
        with patch.dict(fill.SETTINGS, {'id': 10, 'away': False}):
            # Tree is topmost-first: Discard sits above Asset Configuration and must win.
            self.assertIs(fill.dialog_window([discard, upload, main], main), discard)
            # Once Discard closes, Asset Configuration is active again.
            self.assertIs(fill.dialog_window([upload, main], main), upload)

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

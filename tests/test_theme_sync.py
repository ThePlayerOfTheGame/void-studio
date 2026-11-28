import importlib.util
from pathlib import Path
import re
import sys
import tempfile
import unittest
from unittest.mock import patch
from urllib.error import HTTPError
from urllib.request import urlopen

ROOT = Path(__file__).resolve().parents[1]
SCRIPTS = ROOT / 'studio/src/main/assets/scripts'
JAVA = ROOT / 'studio/src/main/java/player/studiodroid'

if str(SCRIPTS) not in sys.path:
    sys.path.insert(0, str(SCRIPTS))

import appcommands  # noqa: E402
import fill  # noqa: E402
import places  # noqa: E402


class StudioToMobileThemeSyncTests(unittest.TestCase):
    def test_studiotheme_endpoint_requests_mobile_update_only_when_effective_theme_differs(self):
        with tempfile.TemporaryDirectory() as directory:
            tmp = Path(directory)
            theme = tmp / 'studio-droid-theme'
            req = tmp / 'studio-droid-request'
            with patch.object(fill, 'THEME', str(theme)), \
                    patch.object(appcommands, 'REQUEST', str(req)):
                server = fill.ThreadingHTTPServer(('127.0.0.1', 0), fill.ModeHandler)
                thread = fill.threading.Thread(target=server.serve_forever, daemon=True)
                thread.start()
                url = 'http://127.0.0.1:%d' % server.server_port
                try:
                    # Matching effective theme ("light auto" vs "light"): no request (preserves "auto", no loop).
                    theme.write_text('light auto')
                    with urlopen(url + '/studiotheme/light', timeout=2) as resp:
                        self.assertEqual(resp.read(), b'ok\n')
                    self.assertFalse(req.exists())

                    # Matching effective theme ("dark dark" vs "dark"): no request.
                    theme.write_text('dark dark')
                    with urlopen(url + '/studiotheme/dark', timeout=2) as resp:
                        self.assertEqual(resp.read(), b'ok\n')
                    self.assertFalse(req.exists())

                    # Studio switched to Light while Mobile is dark auto -> emit studiotheme light request.
                    theme.write_text('dark auto')
                    with urlopen(url + '/studiotheme/light', timeout=2) as resp:
                        self.assertEqual(resp.read(), b'ok\n')
                    self.assertEqual(req.read_text().strip(), 'studiotheme light')

                    # Studio switched back to Dark while Mobile is light light -> emit studiotheme dark request.
                    req.unlink()
                    theme.write_text('light light')
                    with urlopen(url + '/studiotheme/dark', timeout=2) as resp:
                        self.assertEqual(resp.read(), b'ok\n')
                    self.assertEqual(req.read_text().strip(), 'studiotheme dark')

                    # Unknown theme names are rejected.
                    with self.assertRaises(HTTPError) as err:
                        urlopen(url + '/studiotheme/auto', timeout=2)
                    self.assertEqual(err.exception.code, 404)
                    err.exception.close()
                finally:
                    server.shutdown()
                    server.server_close()
                    thread.join()

    def test_luau_listens_to_studio_theme_changed_and_never_sets_studio_theme_on_polling_thread(self):
        luau = (SCRIPTS / 'StudioDroidTouch.luau').read_text()
        self.assertIn('settings().Studio.Theme', luau)
        self.assertIn('on(studio.ThemeChanged, function()', luau)
        self.assertIn('http://127.0.0.1:8791/studiotheme/', luau)
        self.assertIn('STUDIO_THEME_SYNC_TARGET', luau)
        # Critical invariant: never write settings().Studio.Theme from Luau (hard-asserts requireUIContext).
        self.assertIsNone(re.search(r'settings\(\)\.Studio\.Theme\s*=', luau))

    def test_mobile_overlay_and_activities_handle_studio_theme_updates(self):
        overlay = (JAVA / 'overlay/MobileOverlay.java').read_text()
        places_java = (JAVA / 'places/PlacesActivity.java').read_text()
        settings_java = (JAVA / 'settings/StudioSettingsActivity.java').read_text()
        home_java = (JAVA / 'home/HomeActivity.java').read_text()
        self.assertIn('action.matches("studiotheme (light|dark)")', overlay)
        self.assertIn('StudioTheme.chooseFromStudio(activity, action.substring(12));', overlay)
        self.assertIn('PluginMenus.applyTheme(dark);', overlay)
        self.assertIn('ScriptEditor.applyTheme(dark);', overlay)
        self.assertIn('StudioTheme.syncPending(activity)', overlay)
        self.assertIn('StudioTheme.syncPending(this)', places_java)
        self.assertIn('StudioTheme.syncPending(this)', settings_java)
        self.assertIn('builtDark != StudioTheme.dark(this)', home_java)


class MobileToStudioThemeSyncTests(unittest.TestCase):
    def test_places_set_theme_updates_user_reg_when_wineserver_stopped(self):
        with tempfile.TemporaryDirectory() as directory:
            reg = Path(directory) / 'user.reg'
            reg.write_text(
                'WINE REGISTRY Version 2\n\n'
                '[Software\\\\Roblox\\\\RobloxStudio\\\\Other]\n'
                '"Keep"=dword:00000001\n'
            )
            with patch.object(places, 'REG', str(reg)), \
                    patch.object(places, 'wineserver_running', return_value=False):
                self.assertEqual(places.set_theme('Light'), {'ok': True})
                text = reg.read_text()
                self.assertIn('[Software\\\\Roblox\\\\RobloxStudio\\\\Themes]', text)
                self.assertIn('"CurrentTheme"="Light"', text)
                self.assertIn('"Keep"=dword:00000001', text)

                self.assertEqual(places.set_theme('Dark'), {'ok': True})
                text = reg.read_text()
                self.assertIn('"CurrentTheme"="Dark"', text)
                self.assertNotIn('"CurrentTheme"="Light"', text)
                self.assertEqual(places.set_theme('Neon'), {'ok': False, 'error': 'unknown theme'})

    def test_studio_theme_java_syncs_user_reg_and_file_menus_use_it(self):
        studio_theme = (JAVA / 'ui/StudioTheme.java').read_text()
        overlay = (JAVA / 'overlay/MobileOverlay.java').read_text()
        places_java = (JAVA / 'places/PlacesActivity.java').read_text()
        settings_java = (JAVA / 'settings/StudioSettingsActivity.java').read_text()
        studio_sh = (SCRIPTS / 'studio.sh').read_text()

        self.assertIn('public static void chooseFromStudio(Context ctx, String choice)', studio_theme)
        self.assertIn('public static void syncStudioTheme(Context ctx)', studio_theme)
        self.assertIn('public static boolean updateUserRegTheme(File regFile, String themeName)', studio_theme)
        self.assertIn(r'\"CurrentTheme\"', studio_theme)
        self.assertIn('places.sh", "settheme"', studio_theme)

        # MobileOverlay FILE > Theme updates StudioTheme (and thus user.reg) + mobile chrome immediately.
        file_menu_section = overlay[overlay.index('menu.choice("Theme"'):overlay.index('hasAnyRow = true;\n            } else if (!item.isEmpty())')]
        self.assertIn('StudioTheme.choose(activity, choices[pick]);', file_menu_section)
        self.assertIn('rethemeChrome(false);', file_menu_section)

        # PlacesActivity FILE > Theme calls StudioTheme.choose (which syncs user.reg).
        self.assertIn('StudioTheme.choose(this, choices[i]);', places_java)

        # StudioSettingsActivity reads StudioTheme.choice and writes both StudioTheme + user.reg without double sync.
        self.assertIn('StudioTheme.choose(this, choice, false);', settings_java)
        self.assertIn('setTheme(player.studiodroid.ui.StudioTheme.studioThemeName(this));', settings_java)

        # studio.sh keeps user.reg CurrentTheme in sync even if DPI stamp matched.
        self.assertIn('places.py settheme "$studio_theme"', studio_sh)


if __name__ == '__main__':
    unittest.main()

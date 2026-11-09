import importlib.util
import io
import json
from pathlib import Path
import sys
import tempfile
import types
import unittest
from unittest import mock
import urllib.error

ROOT = Path(__file__).resolve().parents[1]
SOURCE = ROOT / 'studio/src/main/assets/scripts/places.py'
spec = importlib.util.spec_from_file_location('places', SOURCE)
places = importlib.util.module_from_spec(spec)
spec.loader.exec_module(places)

FILL = ROOT / 'studio/src/main/assets/scripts/fill.py'
fill_spec = importlib.util.spec_from_file_location('settings_fill', FILL)
fill = importlib.util.module_from_spec(fill_spec)
with mock.patch.dict(sys.modules, {'xlib': types.ModuleType('xlib')}):
    fill_spec.loader.exec_module(fill)
    import studiolog  # noqa: E402  (fill.py's sibling modules, found on the path it adds)


class Response(io.BytesIO):
    def __enter__(self):
        return self

    def __exit__(self, *exc):
        return False


def http_error(url, code, body=b'', headers=None):
    import email.message
    message = email.message.Message()
    for k, v in (headers or {}).items():
        message[k] = v
    return urllib.error.HTTPError(url, code, 'error', message, io.BytesIO(body))


CONFIG = {'id': 42, 'name': 'Obby', 'genre': 'Adventure', 'playableDevices': ['Computer', 'Phone', 'Toaster'],
          'privacyType': 'Public', 'isFriendsOnly': False, 'allowPrivateServers': True, 'privateServerPrice': 10,
          'universeAvatarType': 'MorphToR15', 'universeScaleType': 'AllScales', 'universeAnimationType': 'Standard',
          'universeCollisionType': 'OuterBox', 'universeBodyType': 'Standard',
          'universeJointPositioningType': 'ArtistIntent', 'isStudioAccessToApisAllowed': True}


class BuildPatchTests(unittest.TestCase):
    def test_splits_changes_into_configuration_place_and_privacy(self):
        config, place, action = places.build_patch({
            'name': '  New name ', 'description': 'hi', 'genre': 'RPG', 'playableDevices': ['Phone', 'Phone', 'VR'],
            'maxPlayers': '30', 'universeAvatarType': 'PlayerChoice', 'audience': 'Friends',
            'allowPrivateServers': True})
        self.assertEqual(config, {'name': 'New name', 'description': 'hi', 'genre': 'RPG',
                                  'playableDevices': ['Phone', 'VR'], 'universeAvatarType': 'PlayerChoice',
                                  'isFriendsOnly': True, 'allowPrivateServers': True, 'privateServerPrice': 0})
        self.assertEqual(place, {'maxPlayerCount': 30})
        self.assertEqual(action, 'activate')

    def test_private_deactivates_without_touching_the_configuration(self):
        self.assertEqual(places.build_patch({'audience': 'Private'}), ({}, {}, 'deactivate'))
        self.assertEqual(places.build_patch({'audience': 'Public'}), ({'isFriendsOnly': False}, {}, 'activate'))

    def test_rejects_bad_values_before_sending(self):
        for changes in ({'name': '  '}, {'genre': 'Cooking'}, {'playableDevices': []},
                        {'playableDevices': ['Fridge']}, {'maxPlayers': 0}, {'maxPlayers': 'many'},
                        {'universeScaleType': 'Huge'}, {'audience': 'Everyone'}, {'isArchived': True},
                        {'universeAvatarMinScales': {'tail': 1}}):
            with self.subTest(changes=changes), self.assertRaises(ValueError):
                places.build_patch(changes)

    def test_avatar_scales_and_overrides(self):
        config, _, _ = places.build_patch({
            'universeAvatarMinScales': {'height': '0.9', 'width': 1},
            'universeAvatarAssetOverrides': [{'assetTypeID': '18', 'isPlayerChoice': False, 'assetID': '123'}]})
        self.assertEqual(config['universeAvatarMinScales'], {'height': 0.9, 'width': 1.0})
        self.assertEqual(config['universeAvatarAssetOverrides'], [{'assetTypeID': 18, 'isPlayerChoice': False, 'assetID': 123}])


class ReadSettingsTests(unittest.TestCase):
    def test_merges_configuration_game_and_place(self):
        out = places.read_settings(CONFIG, {'description': 'Jump', 'rootPlaceId': 7, 'maxPlayers': 12,
                                            'creator': {'name': 'player'}}, {'maxPlayerCount': 20})
        self.assertEqual(out['name'], 'Obby')
        self.assertEqual(out['description'], 'Jump')
        self.assertEqual(out['playableDevices'], ['Computer', 'Phone'])
        self.assertEqual(out['audience'], 'Public')
        self.assertEqual(out['maxPlayers'], 20)
        self.assertEqual(out['rootPlaceId'], 7)
        self.assertEqual(out['universeJointPositioningType'], 'ArtistIntent')
        self.assertTrue(out['studioAccessToApisAllowed'])

    def test_audience(self):
        self.assertEqual(places.audience({'privacyType': 'Private', 'isFriendsOnly': True}), 'Private')
        self.assertEqual(places.audience({'privacyType': 'Public', 'isFriendsOnly': True}), 'Friends')
        self.assertEqual(places.audience({'isActive': False}), 'Private')
        self.assertEqual(places.audience({'privacyType': 'Public'}), 'Public')


class NetworkTests(unittest.TestCase):
    def setUp(self):
        places.COOKIE, places.USER_ID = '_|WARNING:test', 1
        places.CSRF['token'] = ''

    def tearDown(self):
        places.COOKIE, places.USER_ID = None, None

    def test_send_repeats_with_the_csrf_token(self):
        seen = []

        def urlopen(request, timeout):
            seen.append((request.get_method(), request.full_url, request.get_header('X-csrf-token'),
                         json.loads(request.data) if request.data else None))
            if len(seen) == 1:
                raise http_error(request.full_url, 403, b'{"errors":[{"message":"Token Validation Failed"}]}',
                                 {'x-csrf-token': 'abc'})
            return Response(b'{}')
        with mock.patch.object(places.urllib.request, 'urlopen', urlopen):
            self.assertEqual(places.send('PATCH', 'https://develop.roblox.com/v2/universes/42/configuration', {'name': 'x'}), {})
        self.assertEqual([s[2] for s in seen], ['', 'abc'])
        self.assertEqual(seen[1][0], 'PATCH')
        self.assertEqual(seen[1][3], {'name': 'x'})

    def test_send_reports_robloxs_message(self):
        def urlopen(request, timeout):
            raise http_error(request.full_url, 400, b'{"errors":[{"code":3,"message":"The name is moderated."}]}')
        with mock.patch.object(places.urllib.request, 'urlopen', urlopen):
            with self.assertRaisesRegex(places.ApiError, 'moderated'):
                places.send('PATCH', 'https://develop.roblox.com/v2/universes/42/configuration', {'name': 'x'})

    def test_send_refuses_other_hosts(self):
        with self.assertRaises(ValueError):
            places.send('POST', 'https://example.com/v1/universes/1/activate')

    def test_set_settings_makes_each_call(self):
        calls = []
        with mock.patch.object(places, 'send', lambda m, u, b=None: calls.append((m, u, b)) or {}), \
                mock.patch.object(places, 'settings', lambda u: {'universeId': u}):
            result = places.set_settings(42, {'name': 'New', 'maxPlayers': 8, 'audience': 'Private', 'rootPlaceId': 7})
        self.assertEqual(result, {'ok': True, 'errors': [], 'settings': {'universeId': 42}})
        self.assertEqual(calls, [
            ('PATCH', 'https://develop.roblox.com/v2/universes/42/configuration', {'name': 'New'}),
            ('PATCH', 'https://develop.roblox.com/v1/places/7', {'maxPlayerCount': 8}),
            ('POST', 'https://develop.roblox.com/v1/universes/42/deactivate', None)])

    def test_set_settings_keeps_going_and_reports_failures(self):
        def send(m, u, b=None):
            if 'configuration' in u:
                raise places.ApiError('Forbidden')
            return {}
        with mock.patch.object(places, 'send', send), mock.patch.object(places, 'settings', lambda u: {}):
            result = places.set_settings(42, {'genre': 'RPG', 'audience': 'Public', 'rootPlaceId': 7})
        self.assertFalse(result['ok'])
        self.assertEqual(result['errors'], ['Experience settings: Forbidden'])

    def test_set_settings_rejects_invalid_changes_without_calls(self):
        with mock.patch.object(places, 'send', mock.Mock()) as send:
            result = places.set_settings(42, {'genre': 'Cooking'})
        self.assertFalse(result['ok'])
        send.assert_not_called()

    def test_settings_reads_everything(self):
        replies = {
            'https://develop.roblox.com/v1/universes/42/configuration': CONFIG,
            'https://games.roblox.com/v1/games?universeIds=42': {'data': [{'rootPlaceId': 7, 'description': 'd'}]},
            'https://develop.roblox.com/v1/places/7': {'id': 7, 'maxPlayerCount': 16},
            'https://develop.roblox.com/v1/universes/42/places?limit=100': {'data': [{'id': 7, 'name': 'Start'}]},
        }
        with mock.patch.object(places, 'get', lambda url: replies[url]):
            out = places.settings(42)
        self.assertEqual(out['maxPlayers'], 16)
        self.assertEqual(out['places'], [{'id': 7, 'name': 'Start'}])
        self.assertEqual(out['universeId'], 42)

    def test_settings_reports_a_refused_read(self):
        def get(url):
            raise http_error(url, 401, b'{"errors":[{"message":"Authorization has been denied for this request."}]}')
        with mock.patch.object(places, 'get', get):
            self.assertIn('denied', places.settings(42)['error'])


class StudioLogTests(unittest.TestCase):
    def test_settings_requests_keep_the_universe_id(self):
        with tempfile.TemporaryDirectory() as directory, mock.patch.object(studiolog, 'LOGS', directory):
            path = Path(directory) / 'test_Studio_1_last.log'
            path.write_text('[StudioDroid] ui\n')
            log = fill.StudioLog()
            self.assertEqual(log.poll(), [b'ui'])
            with path.open('a') as stream:
                stream.write('[StudioDroid] experiencesettings 12345\n[StudioDroid] avatarsettings 7\n'
                             '[StudioDroid] audience 99\n[StudioDroid] touch contacts 3\n[StudioDroid] places\n')
            self.assertEqual(log.poll(), [b'experiencesettings 12345', b'avatarsettings 7', b'audience 99',
                                          b'touch', b'places'])

    def test_file_menu_requests_keep_the_item_name(self):
        with tempfile.TemporaryDirectory() as directory, mock.patch.object(studiolog, 'LOGS', directory):
            path = Path(directory) / 'test_Studio_1_last.log'
            path.write_text('[StudioDroid] ui\n')
            log = fill.StudioLog()
            log.poll()
            with path.open('a') as stream:
                stream.write('[StudioDroid] export Export as .obj\n[StudioDroid] menu About Roblox Studio\n'
                             '[StudioDroid] newplace\n')
            self.assertEqual(log.poll(), [b'export Export as .obj', b'menu About Roblox Studio', b'newplace'])
            self.assertIn('Export as .obj', fill.STUDIO_EXPORTS)
            self.assertIn('About Roblox Studio', fill.STUDIO_MENU)

    def test_settings_requests_are_not_replayed_on_restart(self):
        with tempfile.TemporaryDirectory() as directory, mock.patch.object(studiolog, 'LOGS', directory):
            (Path(directory) / 'test_Studio_1_last.log').write_text('[StudioDroid] experiencesettings 5\n[StudioDroid] ui\n')
            self.assertEqual(fill.StudioLog().poll(), [b'ui'])


if __name__ == '__main__':
    unittest.main()

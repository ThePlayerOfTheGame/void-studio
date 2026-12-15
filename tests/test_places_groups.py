"""Tests for group discovery, batch permissions, Team Create, and PlacesActivity group routing."""
import importlib.util
from pathlib import Path
import types
import unittest
from unittest import mock

ROOT = Path(__file__).resolve().parents[1]
PLACES_PY = ROOT / 'studio/src/main/assets/scripts/places.py'
PLACES_JAVA = ROOT / 'studio/src/main/java/player/studiodroid/places/PlacesActivity.java'


def load_places():
    spec = importlib.util.spec_from_file_location('places_groups_test', PLACES_PY)
    mod = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(mod)
    return mod


places = load_places()


class FakeOffline:
    OFFLINE_UID = 0

    def is_offline(self):
        return False

    def save_template_catalog(self, templates):
        pass

    def cached_templates(self):
        return []


def run_listing(routes, user_id=42, recent=None):
    """Run places.listing() against a fake Roblox API router function/dict."""
    seen_urls = []

    def fake_get(url):
        seen_urls.append(url)
        res = routes(url) if callable(routes) else routes.get(url)
        if isinstance(res, Exception):
            raise res
        if res is None:
            raise RuntimeError('unmocked url: ' + url)
        return res

    with mock.patch.object(places, 'COOKIE', '_|WARNING:test'), \
            mock.patch.object(places, 'USER_ID', user_id), \
            mock.patch.object(places, 'registry', return_value=''), \
            mock.patch.object(places, 'local_files', return_value=[]), \
            mock.patch.object(places, 'recent_universes', return_value=list(recent or [])), \
            mock.patch.object(places, '_offline', return_value=FakeOffline()), \
            mock.patch.object(places, 'get', side_effect=fake_get):
        return places.listing(offline_mode=False), seen_urls


class PlacesGroupsTests(unittest.TestCase):
    def test_finds_group_past_thirty_without_scanning_fan_groups(self):
        # User is in 60 groups; their dev group is #55 in groups/roles.
        roles = [{'group': {'id': 1000 + i, 'name': f'Fan {i}'}, 'role': {'rank': 1}} for i in range(60)]
        roles[55] = {'group': {'id': 9955, 'name': 'My Studio Group'}, 'role': {'rank': 255}}

        def api(url):
            if 'users/authenticated' in url:
                return {'id': 42, 'name': 'dev', 'displayName': 'Dev'}
            if 'v1/user/universes' in url:
                return {'data': []}
            if 'creator-home-api/v1/groups' in url:
                return {'groups': [{'id': 9955, 'name': 'My Studio Group'}]}
            if 'canmanagegamesoritems' in url or 'groups/canmanage' in url:
                return {'data': [{'id': 9955, 'name': 'My Studio Group'}]}
            if 'groups/roles' in url:
                return {'data': roles}
            if 'CreatorType=Team' in url:
                return {'data': []}
            if 'v1/groups/9955/universes' in url:
                return {'data': [{'id': 777, 'name': 'Secret RPG', 'rootPlaceId': 778, 'isActive': False,
                                  'privacyType': 'Private', 'creatorType': 'Group', 'creatorTargetId': 9955,
                                  'creatorName': 'My Studio Group', 'updated': '2026-12-14T00:00:00Z'}]}
            if 'multiget/permissions' in url:
                return {'data': [{'universeId': 777, 'canManage': True, 'canCloudEdit': True}]}
            if 'games.roblox.com/v1/games' in url:
                return {'data': [{'id': 777, 'name': 'Secret RPG', 'rootPlaceId': 778,
                                  'creator': {'id': 9955, 'type': 'Group', 'name': 'My Studio Group'},
                                  'updated': '2026-12-14T00:00:00Z'}]}
            if 'universes/multiget?' in url:
                return {'data': [{'id': 777, 'privacyType': 'Private', 'isActive': False}]}
            return {'data': []}

        out, urls = run_listing(api)
        groups = [s for s in out['sections'] if s['kind'] == 'group']
        self.assertEqual(len(groups), 1)
        self.assertEqual(groups[0]['title'], 'My Studio Group')
        self.assertEqual(groups[0]['groupId'], 9955)
        self.assertEqual([i['id'] for i in groups[0]['items']], [777])
        # Never queried any of the 59 unrelated fan groups, and never hit per-universe /permissions.
        self.assertFalse(any('/v1/groups/100' in u for u in urls))
        self.assertFalse(any('/v1/universes/777/permissions' in u for u in urls))
        self.assertTrue(any('/v1/universes/multiget/permissions' in u for u in urls))

    def test_private_group_team_create_discovered_when_develop_group_returns_403(self):
        # Collaborator has per-experience Team Create access on a Private group game,
        # without group-wide manage permissions (so develop/v1/groups/*/universes fails with 403
        # and gamesV2?accessFilter=2 returns empty because the game is Private).
        def api(url):
            if 'users/authenticated' in url:
                return {'id': 42, 'name': 'collab', 'displayName': 'Collab'}
            if 'v1/user/universes' in url:
                return {'data': []}
            if 'creator-home-api/v1/groups' in url:
                return {'groups': []}
            if 'canmanagegamesoritems' in url or 'groups/canmanage' in url:
                return {'data': []}
            if 'groups/roles' in url:
                return {'data': [{'group': {'id': 555, 'name': 'Collab Studio'}, 'role': {'rank': 50}}]}
            if 'CreatorType=Team' in url:
                return {'filteredUniverses': [{
                    'id': 888, 'name': 'Private Prototype', 'rootPlaceId': 889,
                    'creatorType': 'Group', 'creatorTargetId': 555, 'creatorName': 'Collab Studio',
                    'visibility': 'Private', 'updated': '2026-12-14T00:00:00Z',
                }]}
            if 'v1/groups/555/universes' in url:
                raise RuntimeError('403 Forbidden')
            if 'CreatorType=Group&CreatorTargetId=555' in url:
                return {'filteredUniverses': []}
            if 'gamesV2' in url:
                return {'data': []}
            if 'multiget/permissions' in url:
                return {'data': [{'universeId': 888, 'canManage': False, 'canCloudEdit': True}]}
            if 'games.roblox.com/v1/games' in url:
                # Simulate games/v1/games omitting a private unpublished game; fallback metadata must keep it.
                return {'data': []}
            return {'data': []}

        out, _ = run_listing(api)
        groups = [s for s in out['sections'] if s['kind'] == 'group']
        self.assertEqual(len(groups), 1)
        self.assertEqual(groups[0]['title'], 'Collab Studio')
        self.assertEqual(groups[0]['groupId'], 555)
        self.assertEqual(groups[0]['items'][0]['id'], 888)
        self.assertEqual(groups[0]['items'][0]['name'], 'Private Prototype')
        self.assertEqual(groups[0]['items'][0]['privacy'], 'Private')

    def test_empty_studio_group_stays_visible_while_clothing_only_empty_group_is_hidden(self):
        def api(url):
            if 'users/authenticated' in url:
                return {'id': 42, 'name': 'dev', 'displayName': 'Dev'}
            if 'v1/user/universes' in url:
                return {'data': []}
            if 'creator-home-api/v1/groups' in url:
                return {'groups': [{'id': 111, 'name': 'Brand New Studio'}]}
            if 'groups/canmanagegamesoritems' in url:
                return {'data': [{'id': 111, 'name': 'Brand New Studio'}, {'id': 222, 'name': 'Clothing Only'}]}
            if 'groups/canmanage' in url:
                return {'data': [{'id': 111, 'name': 'Brand New Studio'}]}
            if 'groups/roles' in url:
                return {'data': []}
            if 'CreatorType=Team' in url:
                return {'data': []}
            if 'v1/groups/111/universes' in url:
                return {'data': []}
            if 'v1/groups/222/universes' in url:
                raise RuntimeError('403 Forbidden')
            return {'data': []}

        out, _ = run_listing(api)
        groups = [s for s in out['sections'] if s['kind'] == 'group']
        self.assertEqual([(g['groupId'], g['title'], g['items']) for g in groups],
                         [(111, 'Brand New Studio', [])])

    def test_outage_fallback_scans_all_roles_past_thirty_highest_rank_first(self):
        roles = [{'group': {'id': 100 + i, 'name': f'Member {i}'}, 'role': {'rank': 1}} for i in range(40)]
        roles[38] = {'group': {'id': 4038, 'name': 'Owned #39'}, 'role': {'rank': 255}}

        def api(url):
            if 'users/authenticated' in url:
                return {'id': 42, 'name': 'dev', 'displayName': 'Dev'}
            if 'v1/user/universes' in url:
                return {'data': []}
            if 'creator-home-api/v1/groups' in url or 'canmanage' in url or 'CreatorType=Team' in url:
                raise RuntimeError('500 outage')
            if 'groups/roles' in url:
                return {'data': roles}
            if 'v1/groups/4038/universes' in url:
                return {'data': [{'id': 9001, 'name': 'Game 39', 'rootPlaceId': 9002,
                                  'creatorType': 'Group', 'creatorTargetId': 4038, 'creatorName': 'Owned #39'}]}
            if 'multiget/permissions' in url:
                return {'data': [{'universeId': 9001, 'canManage': True, 'canCloudEdit': True}]}
            if 'games.roblox.com/v1/games' in url:
                return {'data': [{'id': 9001, 'name': 'Game 39', 'rootPlaceId': 9002,
                                  'creator': {'id': 4038, 'type': 'Group', 'name': 'Owned #39'}}]}
            return {'data': []}

        out, _ = run_listing(api)
        groups = [s for s in out['sections'] if s['kind'] == 'group']
        self.assertEqual([g['groupId'] for g in groups], [4038])

    def test_editable_batches_permissions_and_falls_back_on_batch_error(self):
        seen = []

        def fake_get(url):
            seen.append(url)
            if 'multiget/permissions' in url:
                if 'ids=60' in url:
                    raise RuntimeError('transient 500')
                return {'data': [{'universeId': u, 'canManage': (u % 2 == 0), 'canCloudEdit': False}
                                 for u in range(1, 51)]}
            if '/universes/60/permissions' in url:
                return {'canManage': False, 'canCloudEdit': True}
            if '/universes/61/permissions' in url:
                return {'canManage': False, 'canCloudEdit': False}
            return None

        with mock.patch.object(places, 'get', side_effect=fake_get):
            allowed = places.editable(list(range(1, 51)) + [60, 61])
        expected = {u for u in range(1, 51) if u % 2 == 0} | {60}
        self.assertEqual(allowed, expected)
        # First 50 IDs checked in a single multiget call; only failed batch fell back to per-universe.
        self.assertEqual(sum('multiget/permissions' in u for u in seen), 2)
        self.assertEqual(sum('/permissions' in u and 'multiget' not in u for u in seen), 2)

    def test_pagination_url_encodes_cursors(self):
        seen = []

        def fake_get(url):
            seen.append(url)
            if 'cursor=' not in url:
                return {'data': [{'id': 1}], 'nextPageCursor': 'abc+def/ghi=='}
            return {'data': [{'id': 2}], 'nextPageCursor': None}

        with mock.patch.object(places, 'get', side_effect=fake_get):
            ids = places.universe_list('https://develop.roblox.com/v1/user/universes?limit=100')
        self.assertEqual(ids, [1, 2])
        self.assertIn('cursor=abc%2Bdef%2Fghi%3D%3D', seen[1])

    def test_places_activity_routes_groups_by_stable_group_id(self):
        java = PLACES_JAVA.read_text()
        self.assertIn('private JSONObject groupSection(String p)', java)
        self.assertIn('String target = gid > 0 ? "group:id:" + gid : "group:" + i;', java)
        self.assertIn('Long.parseLong(key.substring(3))', java)


if __name__ == '__main__':
    unittest.main()

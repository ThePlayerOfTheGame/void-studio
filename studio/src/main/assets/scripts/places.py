"""Places for the app's place picker (mobile mode never shows Studio's start page).

    places.py list                JSON: the signed-in user, recent experiences, the user's own, each group's,
                                  and other creators' (recently opened, grouped by creator)
    places.py places UNIVERSE     JSON: that experience's places
    places.py new                 JSON: a new local Baseplate file to open

It uses the account Studio signed in with: Studio keeps the .ROBLOSECURITY cookie in Wine's Credential
Manager (the prefix's user.reg; Wine encrypts each password with RC4 under a key stored next to it).
The cookie is only ever sent to roblox.com over HTTPS, the way Studio itself uses it.
"""
import concurrent.futures
import json
import os
import re
import sys
import time
import urllib.error
import urllib.parse
import urllib.request

PREFIX = os.environ.get('WINEPREFIX', '/root/prefix')
USER = os.environ.get('USER', 'user')
REG = os.path.join(PREFIX, 'user.reg')


def registry():
    try:
        with open(REG, encoding='utf-8', errors='replace') as f:
            return f.read()
    except OSError:
        return ''


def section(text, pattern):
    """The body of the first user.reg section whose name matches, continuation lines joined."""
    m = re.search(r'^\[' + pattern + r'\][^\n]*\n(.*?)(?=^\[|\Z)', text, re.M | re.S)
    return m[1].replace('\\\n', '') if m else ''


def hexvalue(body, name):
    m = re.search(r'^"' + re.escape(name) + r'"=hex:([0-9a-f,\s]*)$', body, re.M)
    return bytes(int(x, 16) for x in re.findall(r'[0-9a-f]{2}', m[1])) if m else None


def rc4(key, data):
    s = list(range(256))
    j = 0
    for i in range(256):
        j = (j + s[i] + key[i % len(key)]) % 256
        s[i], s[j] = s[j], s[i]
    out, i, j = bytearray(), 0, 0
    for byte in data:
        i = (i + 1) % 256
        j = (j + s[i]) % 256
        s[i], s[j] = s[j], s[i]
        out.append(byte ^ s[(s[i] + s[j]) % 256])
    return bytes(out)


def account():
    """(user id, cookie) of the account Studio is signed in with, or (None, None)."""
    text = registry()
    key = hexvalue(section(text, r'Software\\\\Wine\\\\Credential Manager'), 'EncryptionKey')
    m = re.search(r'^\[Software\\\\Wine\\\\Credential Manager\\\\Generic: https://www\.roblox\.com:RobloxStudioAuth\.ROBLOSECURITY(\d+)\]', text, re.M)
    if not (key and m):
        return None, None
    blob = hexvalue(section(text, re.escape(m[0][1:-1])), 'Password')
    if not blob:
        return None, None
    raw = rc4(key, blob)
    for encoding in ('utf-8', 'utf-16-le'):
        try:
            cookie = raw.decode(encoding)
        except UnicodeDecodeError:
            continue
        if cookie.startswith('_|WARNING'):
            return int(m[1]), cookie
    return None, None


USER_ID, COOKIE = None, None


def get(url):
    headers = {'Accept': 'application/json', 'User-Agent': 'RobloxStudio/StudioDroid'}
    if COOKIE and urllib.parse.urlparse(url).hostname.endswith('.roblox.com') and url.startswith('https://'):
        headers['Cookie'] = '.ROBLOSECURITY=' + COOKIE
    for attempt in range(4):
        try:
            with urllib.request.urlopen(urllib.request.Request(url, headers=headers), timeout=12) as r:
                return json.loads(r.read())
        except urllib.error.HTTPError as e:
            if e.code != 429 or attempt == 3:   # Roblox rate-limits bursts: wait and try again
                raise
            time.sleep(1.0 + attempt)


def safe(fn, default):
    try:
        return fn()
    except Exception:  # offline, rate-limited, an endpoint that changed: show what there is
        return default


def recent_universes(text):
    body = section(text, r'Software\\\\Roblox\\\\RobloxStudio\\\\rbxRecentRobloxApiGames_v\d+_' + str(USER_ID))
    return [int(v) for k, v in re.findall(r'^"(\d*gameId)"="(\d+)"$', body, re.M)]


def recent_files(text):
    body = section(text, r'Software\\\\Roblox\\\\RobloxStudio\\\\' + str(USER_ID) + r'rbxRecentFiles_v\d+')
    return [v.replace('\\\\', '\\') for k, v in re.findall(r'^"(\d+name)"="(.*)"$', body, re.M)]


def batches(ids, fn):
    ids = list(dict.fromkeys(ids))
    with concurrent.futures.ThreadPoolExecutor(6) as pool:
        return list(pool.map(fn, [ids[k:k + 50] for k in range(0, len(ids), 50)]))


def games(ids):
    """Name, creator, start place, update time for universes (public details, in batches)."""
    out = {}
    for data in batches(ids, lambda batch: safe(lambda: get('https://games.roblox.com/v1/games?universeIds=' + ','.join(map(str, batch))), {})):
        for g in data.get('data', []):
            out[g['id']] = {'id': g['id'], 'name': g.get('name'), 'rootPlaceId': g.get('rootPlaceId'),
                            'creator': (g.get('creator') or {}).get('name'), 'creatorType': (g.get('creator') or {}).get('type'),
                            'creatorId': (g.get('creator') or {}).get('id'), 'updated': g.get('updated')}
    return out


def editable(ids):
    """The universes the signed-in user may edit: canManage, or canCloudEdit for Team Create.

    A group lists every experience it owns, including ones the user's role cannot open in Studio;
    those would only fail after the picker handed them to Studio. Keep the ones with edit access.
    If the check itself cannot run (offline, endpoint changed), keep the experience: an empty
    picker is worse than one extra entry.
    """
    def one(universe):
        p = safe(lambda: get(f'https://develop.roblox.com/v1/universes/{universe}/permissions'), None)
        return p is None or bool(p.get('canManage') or p.get('canCloudEdit'))
    ids = list(dict.fromkeys(ids))
    with concurrent.futures.ThreadPoolExecutor(6) as pool:
        return {u for u, ok in zip(ids, pool.map(one, ids)) if ok}


def icons(ids):
    out = {}
    for data in batches(ids, lambda batch: safe(lambda: get('https://thumbnails.roblox.com/v1/games/icons?size=150x150&format=Png&universeIds='
                                                             + ','.join(map(str, batch))), {})):
        for t in data.get('data', []):
            if t.get('state') == 'Completed':
                out[t['targetId']] = t['imageUrl']
    return out


def universe_list(url):
    out, cursor = [], ''
    for _ in range(4):
        data = safe(lambda: get(url + ('&cursor=' + cursor if cursor else '')), {})
        out += [u['id'] for u in data.get('data', [])]
        cursor = data.get('nextPageCursor') or ''
        if not cursor:
            break
    return out


def listing():
    text = registry()
    if not COOKIE:
        return {'signedIn': False, 'sections': []}
    me = safe(lambda: get('https://users.roblox.com/v1/users/authenticated'), {})
    mine = universe_list('https://develop.roblox.com/v1/user/universes?isArchived=false&limit=50&sortOrder=Desc')
    groups = safe(lambda: get(f'https://groups.roblox.com/v1/users/{USER_ID}/groups/roles'), {}).get('data', [])

    def group_universes(g):
        gid = g['group']['id']
        ids = universe_list(f'https://develop.roblox.com/v1/groups/{gid}/universes?isArchived=false&limit=50&sortOrder=Desc')
        if not ids:
            data = safe(lambda: get(f'https://games.roblox.com/v2/groups/{gid}/gamesV2?accessFilter=2&limit=50&sortOrder=Desc'), {})
            ids = [u['id'] for u in data.get('data', [])]
        return g['group']['name'], ids

    with concurrent.futures.ThreadPoolExecutor(4) as pool:
        per_group = [(n, ids) for n, ids in pool.map(group_universes, groups[:30]) if ids]
    # Group sections hold only what this account can edit, not every experience the group owns.
    allowed = editable([u for _, ids in per_group for u in ids])
    per_group = [(n, [u for u in ids if u in allowed]) for n, ids in per_group]
    per_group = [(n, ids) for n, ids in per_group if ids]
    recent = recent_universes(text)
    every = recent + mine + [u for _, ids in per_group for u in ids]
    with concurrent.futures.ThreadPoolExecutor(2) as pool:
        info_f, pics_f = pool.submit(games, every), pool.submit(icons, every)
        info, pics = info_f.result(), pics_f.result()

    def card(u):
        g = info.get(u)
        if not g:
            return None
        card = dict(g, icon=pics.get(u))
        if g.get('name') == 'MIC [DEV]' and os.path.exists(os.path.join(
                PREFIX, 'drive_c', 'users', USER, 'Documents', 'Places', 'MIC-DEV.rbxl')):
            card['localFile'] = 'C:/users/' + USER + '/Documents/Places/MIC-DEV.rbxl'
        return card

    sections = []
    if recent:
        sections.append({'title': 'Recent', 'items': [c for c in map(card, recent) if c]})
    sections.append({'title': 'My experiences', 'items': [c for c in map(card, mine) if c]})
    for name, ids in per_group:
        items = [c for c in map(card, ids) if c]
        if items:
            sections.append({'title': name, 'kind': 'group', 'items': items})
    # Other creators: experiences opened before that belong to someone else, one section per creator.
    known = set(mine) | {u for _, ids in per_group for u in ids}
    others = {}
    for u in recent:
        g = info.get(u)
        if g and u not in known:
            others.setdefault(g['creator'] or 'Other creators', []).append(card(u))
    for creator, items in sorted(others.items()):
        sections.append({'title': creator, 'kind': 'creator', 'items': items})
    files = recent_files(text)
    if files:
        sections.append({'title': 'Files', 'kind': 'files', 'items': [{'name': os.path.basename(f.replace('\\', '/')), 'file': f}
                                                                       for f in files]})
    local_mic = os.path.join(PREFIX, 'drive_c', 'users', USER, 'Documents', 'Places', 'MIC-DEV.rbxl')
    if os.path.exists(local_mic):
        sections.append({'title': 'Local copies', 'kind': 'files',
                         'items': [{'name': 'MIC [DEV] (local)', 'file': 'C:/users/' + USER + '/Documents/Places/MIC-DEV.rbxl'}]})
    return {'signedIn': True, 'user': {'id': USER_ID, 'name': me.get('name'), 'displayName': me.get('displayName')},
            'sections': sections}


def places(universe):
    data = safe(lambda: get(f'https://develop.roblox.com/v1/universes/{universe}/places?limit=100'), {})
    return {'universeId': universe, 'places': [{'id': p['id'], 'name': p.get('name')} for p in data.get('data', [])]}


# A new place: Roblox's Baseplate template is a cloud place Studio copies; locally the app writes a
# minimal place file of its own (a baseplate and a spawn) and opens that.
BASEPLATE = '''<roblox version="4">
  <Item class="Workspace" referent="RBX0"><Properties><string name="Name">Workspace</string></Properties>
    <Item class="Part" referent="RBX1"><Properties>
      <string name="Name">Baseplate</string><bool name="Anchored">true</bool><bool name="Locked">true</bool>
      <Vector3 name="size"><X>2048</X><Y>16</Y><Z>2048</Z></Vector3>
      <CoordinateFrame name="CFrame"><X>0</X><Y>-8</Y><Z>0</Z><R00>1</R00><R01>0</R01><R02>0</R02><R10>0</R10><R11>1</R11><R12>0</R12><R20>0</R20><R21>0</R21><R22>1</R22></CoordinateFrame>
      <Color3uint8 name="Color3uint8">4284177243</Color3uint8>
    </Properties></Item>
    <Item class="SpawnLocation" referent="RBX2"><Properties>
      <string name="Name">SpawnLocation</string><bool name="Anchored">true</bool>
      <Vector3 name="size"><X>12</X><Y>1</Y><Z>12</Z></Vector3>
      <CoordinateFrame name="CFrame"><X>0</X><Y>0.5</Y><Z>0</Z><R00>1</R00><R01>0</R01><R02>0</R02><R10>0</R10><R11>1</R11><R12>0</R12><R20>0</R20><R21>0</R21><R22>1</R22></CoordinateFrame>
    </Properties></Item>
  </Item>
</roblox>
'''


def new_place():
    folder = os.path.join(PREFIX, 'drive_c', 'users', USER, 'Documents', 'Places')
    os.makedirs(folder, exist_ok=True)
    n = 1
    while os.path.exists(os.path.join(folder, f'Place{n}.rbxlx')):
        n += 1
    path = os.path.join(folder, f'Place{n}.rbxlx')
    with open(path, 'w') as f:
        f.write(BASEPLATE)
    return {'file': 'C:\\users\\' + USER + '\\Documents\\Places\\' + f'Place{n}.rbxlx', 'name': f'Place{n}'}


def refresh_local_mic():
    """Refresh the runnable local copy of MIC [DEV] from the cloud (latest saved place)."""
    if not COOKIE:
        return {'ok': False, 'error': 'not signed in'}
    folder = os.path.join(PREFIX, 'drive_c', 'users', USER, 'Documents', 'Places')
    os.makedirs(folder, exist_ok=True)
    path = os.path.join(folder, 'MIC-DEV.rbxl')
    req = urllib.request.Request('https://assetdelivery.roblox.com/v1/asset/?id=109186522155300',
                                 headers={'Cookie': '.ROBLOSECURITY=' + COOKIE,
                                          'User-Agent': 'RobloxStudio/StudioDroid',
                                          'Accept': 'application/octet-stream'})
    with urllib.request.urlopen(req, timeout=90) as response:
        data = response.read()
    with open(path, 'wb') as f:
        f.write(data)
    return {'ok': True, 'bytes': len(data),
            'file': 'C:/users/' + USER + '/Documents/Places/MIC-DEV.rbxl'}


def main():
    global USER_ID, COOKIE
    USER_ID, COOKIE = account()
    if sys.argv[1:2] == ['check']:   # for testing: whether the sign-in can be read (never prints it)
        print(json.dumps({'user': USER_ID, 'cookie': bool(COOKIE) and len(COOKIE)}))
    elif sys.argv[1:2] == ['places'] and len(sys.argv) == 3:
        print(json.dumps(places(int(sys.argv[2]))))
    elif sys.argv[1:2] == ['new']:
        print(json.dumps(new_place()))
    elif sys.argv[1:2] == ['refresh']:
        print(json.dumps(refresh_local_mic()))
    else:
        print(json.dumps(listing()))


main()

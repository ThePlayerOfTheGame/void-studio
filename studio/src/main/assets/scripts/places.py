"""Places for the app's place picker (mobile mode never shows Studio's start page).

    places.py list                JSON: the signed-in user, recent experiences, the user's own, each group's,
                                  other creators' (recently opened, grouped by creator), the place files
                                  on this phone and Studio's templates
    places.py places UNIVERSE     JSON: that experience's places
    places.py new                 JSON: a new local Baseplate file to open
    places.py template PLACE NAME JSON: a new local place file copied from that Studio template
    places.py settings UNIVERSE   JSON: the experience's settings (basic info, audience, avatar, places)
    places.py webcookie           JSON: the active account's cookie, for the app's Creator Hub WebView only
    places.py setsettings UNIVERSE CHANGES
                                  applies CHANGES (a JSON object of changed settings); JSON {ok, errors, settings}
    places.py accounts            JSON: the accounts Studio is signed in with ({active, accounts: [{id, name,
                                  picture}]}), from Studio's own list of signed-in users
    places.py switch USERID       makes that account Studio's active one (Studio must not be running)
    places.py addaccount          no active account: Studio shows its sign-in page and adds the next account
                                  to the list (the others stay signed in)
    places.py settheme THEME      Studio's theme (Default, Light, Dark); it is read when Studio starts
    places.py delete PATHS_JSON   delete one or more local place files; JSON {ok, deleted, errors, files}
    places.py duplicate PATHS_JSON
                                  duplicate one or more local place files; JSON {ok, created, errors, files}
    places.py rename PATH NEWNAME rename a local place file (keeping its extension); JSON {ok, name, error, files}

It uses the account Studio signed in with: Studio keeps the .ROBLOSECURITY cookie in Wine's Credential
Manager (the prefix's user.reg; Wine encrypts each password with RC4 under a key stored next to it).
The cookie is only ever sent to roblox.com over HTTPS, the way Studio itself uses it.
"""
import concurrent.futures
import errno
import http.client
import io
import json
import os
import re
import shutil
import ssl
import sys
import tempfile
import threading
import time
import urllib.error
import urllib.parse
import urllib.request

PREFIX = os.environ.get('WINEPREFIX', '/root/prefix')
USER = os.environ.get('USER', 'user')
REG = os.path.join(PREFIX, 'user.reg')
RECENT = os.environ.get('SD_RECENT', '/root/.studio-droid-recent')
IMPORTS_DIR = os.environ.get('SD_IMPORTS_DIR', '/root/imports')


def _offline():
    """Load the sibling offline.py helper without requiring it on sys.path beforehand."""
    scripts_dir = os.path.dirname(os.path.abspath(__file__))
    if scripts_dir not in sys.path:
        sys.path.insert(0, scripts_dir)
    import offline
    return offline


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


CREDENTIALS = r'Software\\\\Wine\\\\Credential Manager'
ACTIVE = 'https://www.roblox.com:RobloxStudioAuthuserid'


def active_user(text):
    """The account Studio signs in with: its RobloxStudioAuthuserid credential (the user id as text)."""
    key = hexvalue(section(text, CREDENTIALS), 'EncryptionKey')
    blob = hexvalue(section(text, CREDENTIALS + r'\\\\Generic: ' + re.escape(ACTIVE)), 'Password')
    if not (key and blob):
        return None
    raw = rc4(key, blob)
    for encoding in ('ascii', 'utf-16-le'):
        try:
            value = raw.decode(encoding)
        except UnicodeDecodeError:
            continue
        if value.isdigit():
            return int(value)
    return None


def accounts():
    """Studio's signed-in accounts (LoggedInUsersStore: id -> username, picture) and the active one."""
    text = registry()
    body = section(text, r'Software\\\\Roblox\\\\RobloxStudio\\\\LoggedInUsersStore\\\\https:\\\\www\.roblox\.com')
    m = re.search(r'^"users"="(.*)"$', body, re.M)
    users = {}
    if m:
        raw = m[1].replace('\\"', '"').replace('\\\\', '\\')
        # Studio appends separate JSON objects delimited by semicolons, not one JSON object.
        decoder = json.JSONDecoder()
        while raw:
            raw = raw.lstrip(' ;\t\r\n')
            if not raw:
                break
            try:
                entry, end = decoder.raw_decode(raw)
            except ValueError:
                break
            if isinstance(entry, dict):
                users.update(entry)
            raw = raw[end:]
    offline_uid = _offline().OFFLINE_UID
    signed = set(int(i) for i in re.findall(r'RobloxStudioAuth\.ROBLOSECURITY(\d+)\]', text) if int(i) != offline_uid)
    listed = [{'id': int(uid), 'name': info.get('username', uid), 'picture': info.get('profilePicUrl', '')}
              for uid, info in users.items() if uid.isdigit() and int(uid) in signed]
    active = active_user(text)
    if active == offline_uid:
        active = None
    return {'active': active, 'accounts': listed}


def set_active(user_id):
    """Writes (or with None removes) Studio's active-account credential through Wine's reg.exe, encrypted
    the way Wine's Credential Manager stores it. Wine's registry server owns user.reg while it runs, so the
    file is never edited directly."""
    import subprocess
    import shlex
    wine = shlex.split(os.environ.get('WINE', 'wine'))
    path = 'HKCU\\Software\\Wine\\Credential Manager\\Generic: ' + ACTIVE
    if user_id is None:
        subprocess.run(wine + ['reg', 'delete', path, '/f'], capture_output=True, timeout=60)
        return {'ok': True}
    key = hexvalue(section(registry(), CREDENTIALS), 'EncryptionKey')
    if not key:
        return {'ok': False, 'error': 'no credential key'}
    blob = rc4(key, str(int(user_id)).encode('ascii')).hex()
    stamp = (int(time.time() * 10_000_000) + 116444736000000000).to_bytes(8, 'little').hex()
    # One regedit for the whole key, not a reg.exe (a Wine start under FEX, seconds on a phone) per value.
    done = import_reg(wine, credential_reg(ACTIVE, stamp, blob))
    if done is None:
        return {'ok': True}
    # (regedit couldn't take it: value by value, the old way, which says what failed.)
    for args in (['/ve', '/t', 'REG_SZ', '/d', ACTIVE], ['/v', 'Type', '/t', 'REG_DWORD', '/d', '1'],
                 ['/v', 'Flags', '/t', 'REG_DWORD', '/d', '0'], ['/v', 'Persist', '/t', 'REG_DWORD', '/d', '2'],
                 ['/v', 'LastWritten', '/t', 'REG_BINARY', '/d', stamp],
                 ['/v', 'Password', '/t', 'REG_BINARY', '/d', blob]):
        done = subprocess.run(wine + ['reg', 'add', path] + args + ['/f'], capture_output=True, timeout=60)
        if done.returncode:
            return {'ok': False, 'error': (done.stderr or b'').decode(errors='replace')[-200:]}
    return {'ok': True}


def credential_reg(target, stamp, blob):
    """The active-account credential (what set_active's reg.exe calls wrote) as a REGEDIT4 file."""
    def text(value):
        return '"%s"' % value.replace('\\', '\\\\').replace('"', '\\"')
    def binary(hexdigits):
        return 'hex:' + ','.join(hexdigits[i:i + 2] for i in range(0, len(hexdigits), 2))
    return '\r\n'.join([
        'REGEDIT4', '',
        '[HKEY_CURRENT_USER\\Software\\Wine\\Credential Manager\\Generic: %s]' % target,
        '@=' + text(target),
        '"Type"=dword:00000001',
        '"Flags"=dword:00000000',
        '"Persist"=dword:00000002',
        '"LastWritten"=' + binary(stamp),
        '"Password"=' + binary(blob),
        '', ''])


def import_reg(wine, content):
    """Imports CONTENT (a .reg file's text) with one `regedit /S`; None when it went in, else the error."""
    import subprocess
    import tempfile
    try:
        with tempfile.NamedTemporaryFile('w', suffix='.reg', dir='/tmp', delete=False, encoding='ascii') as f:
            f.write(content)
            name = f.name
    except (OSError, UnicodeEncodeError) as error:
        return str(error)
    try:
        done = subprocess.run(wine + ['regedit', '/S', 'Z:' + name.replace('/', '\\')],
                              capture_output=True, timeout=60)
        return None if done.returncode == 0 else (done.stderr or b'').decode(errors='replace')[-200:] or 'regedit failed'
    except (OSError, subprocess.SubprocessError) as error:
        return str(error)
    finally:
        try:
            os.unlink(name)
        except OSError:
            pass


def wineserver_running():
    """A running Wine server owns user.reg; while it does, only reg.exe may change it."""
    for pid in os.listdir('/proc'):
        if pid.isdigit():
            try:
                with open('/proc/%s/cmdline' % pid, 'rb') as stream:
                    if b'wineserver' in stream.read():
                        return True
            except OSError:
                pass
    return False


def set_theme(name):
    """Studio's theme ("Default" follows Windows, "Light", "Dark"), read when Studio starts. With no Wine
    server (Studio closed) user.reg is edited directly: reg.exe under box64 takes tens of seconds on a
    phone. While a server runs it owns the file, so use reg.exe as for the account credentials."""
    import subprocess
    import shlex
    if name not in ('Default', 'Light', 'Dark'):
        return {'ok': False, 'error': 'unknown theme'}
    # Studio's wineserver can outlive Studio by a few seconds; while it does, it owns the file.
    for _ in range(50):
        if not wineserver_running():
            break
        time.sleep(0.1)
    if not wineserver_running():
        try:
            with open(REG, encoding='utf-8', errors='replace') as stream:
                text = stream.read()
        except OSError as error:
            return {'ok': False, 'error': str(error)}
        header = 'Software\\\\Roblox\\\\RobloxStudio\\\\Themes'
        found = re.search(r'^\[' + re.escape(header) + r'\][^\n]*\n(?:(?!\[).*\n)*', text, re.M)
        value = '"CurrentTheme"="%s"' % name
        if found:
            block = found.group(0)
            if re.search(r'^"CurrentTheme"=.*$', block, re.M):
                block = re.sub(r'^"CurrentTheme"=.*$', value, block, count=1, flags=re.M)
            else:
                block += value + '\n'
            text = text[:found.start()] + block + text[found.end():]
        else:
            text += '\n[%s] %d\n%s\n' % (header, int(time.time()), value)
        part = REG + '.part'
        try:
            with open(part, 'w', encoding='utf-8') as stream:
                stream.write(text)
            os.replace(part, REG)
            return {'ok': True}
        except OSError as error:
            return {'ok': False, 'error': str(error)}
    done = subprocess.run(shlex.split(os.environ.get('WINE', 'wine')) + [
        'reg', 'add', 'HKCU\\Software\\Roblox\\RobloxStudio\\Themes', '/v', 'CurrentTheme', '/t', 'REG_SZ',
        '/d', name, '/f'], capture_output=True, timeout=60)
    if done.returncode:
        return {'ok': False, 'error': (done.stderr or b'').decode(errors='replace')[-200:]}
    return {'ok': True}


def account():
    """(user id, cookie) of the account Studio is signed in with, or (None, None)."""
    text = registry()
    key = hexvalue(section(text, r'Software\\\\Wine\\\\Credential Manager'), 'EncryptionKey')
    active = active_user(text)
    if active is None or active == _offline().OFFLINE_UID:
        # No active account (after "Add another account" or temporary offline placeholder): Studio shows its
        # sign-in page, so does the picker, with the other signed-in accounts still in the account menu.
        return None, None
    pattern = str(active)
    m = re.search(r'^\[Software\\\\Wine\\\\Credential Manager\\\\Generic: https://www\.roblox\.com:RobloxStudioAuth\.ROBLOSECURITY(' + pattern + r')\]', text, re.M)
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


# Kept-alive HTTPS connections, one per host per thread: the listing makes ~100 requests to a few hosts, and a new
# TCP + TLS handshake for each (through PRoot) was most of their time.
_CONNECTIONS = threading.local()
_TLS = []


def _connection(host):
    """(connection, reused) for HOST on this thread."""
    pool = getattr(_CONNECTIONS, 'pool', None)
    if pool is None:
        pool = _CONNECTIONS.pool = {}
    if host in pool:
        return pool[host], True
    if not _TLS:
        _TLS.append(ssl.create_default_context())
    pool[host] = http.client.HTTPSConnection(host, timeout=12, context=_TLS[0])
    return pool[host], False


def _drop(host):
    conn = getattr(_CONNECTIONS, 'pool', {}).pop(host, None)
    if conn is not None:
        conn.close()


def get(url):
    headers = {'Accept': 'application/json', 'User-Agent': 'RobloxStudio/StudioDroid'}
    if COOKIE and urllib.parse.urlparse(url).hostname.endswith('.roblox.com') and url.startswith('https://'):
        headers['Cookie'] = '.ROBLOSECURITY=' + COOKIE
    parts = urllib.parse.urlsplit(url)
    if parts.scheme != 'https' or not parts.hostname:
        return _get_urllib(url, headers)
    target = (parts.path or '/') + ('?' + parts.query if parts.query else '')
    attempt = 0
    while True:
        conn, reused = _connection(parts.netloc)
        try:
            conn.request('GET', target, headers=headers)
            response = conn.getresponse()
            body = response.read()
        except (http.client.HTTPException, OSError):
            _drop(parts.netloc)
            if reused:
                continue   # a kept connection the server had closed: once more on a new one
            raise
        if response.getheader('Connection', '').lower() == 'close':
            _drop(parts.netloc)
        if 300 <= response.status < 400:
            return _get_urllib(url, headers)   # (redirects: urllib follows them)
        if response.status == 429 and attempt < 3:   # Roblox rate-limits bursts: wait and try again
            time.sleep(1.0 + attempt)
            attempt += 1
            continue
        if response.status >= 400:
            raise urllib.error.HTTPError(url, response.status, response.reason, response.headers, io.BytesIO(body))
        return json.loads(body)


def _get_urllib(url, headers):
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
    """Experiences opened lately, newest first: the app's own list (studio.sh remember_recent; Studio
    doesn't record places it is handed), then Studio's, for ones opened from Studio itself."""
    try:
        # The old shared history has no owner, so leave it untouched rather than showing it to another account.
        with open(RECENT + '.' + str(USER_ID)) as f:
            mine = [int(line) for line in f if line.strip().isdigit()]
    except OSError:
        mine = []
    body = section(text, r'Software\\\\Roblox\\\\RobloxStudio\\\\rbxRecentRobloxApiGames_v\d+_' + str(USER_ID))
    studio = [int(v) for k, v in re.findall(r'^"(\d*gameId)"="(\d+)"$', body, re.M)]
    return list(dict.fromkeys(mine + studio))


def recent_files(text):
    if USER_ID is None:
        return []
    body = section(text, r'Software\\\\Roblox\\\\RobloxStudio\\\\' + str(USER_ID) + r'rbxRecentFiles_v\d+')
    return [v.replace('\\\\', '\\') for k, v in re.findall(r'^"(\d+name)"="(.*)"$', body, re.M)]


# Every request of a listing goes through these threads (and their kept connections): the lookups ran in a pool of
# five, each with its own pool of six (35 threads at once, which drew HTTP 429s from Roblox). Never waited on from
# inside one of its own tasks.
_REQUESTS = []


def requests_pool():
    if not _REQUESTS:
        _REQUESTS.append(concurrent.futures.ThreadPoolExecutor(6, thread_name_prefix='roblox api'))
    return _REQUESTS[0]


def batches(ids, fn):
    ids = list(dict.fromkeys(ids))
    return list(requests_pool().map(fn, [ids[k:k + 50] for k in range(0, len(ids), 50)]))


def games(ids):
    """Name, creator, start place, update time for universes (public details, in batches)."""
    out = {}
    for data in batches(ids, lambda batch: safe(lambda: get('https://games.roblox.com/v1/games?universeIds=' + ','.join(map(str, batch))), {})):
        for g in data.get('data', []):
            out[g['id']] = {'id': g['id'], 'name': g.get('name'), 'rootPlaceId': g.get('rootPlaceId'),
                            'creator': (g.get('creator') or {}).get('name'), 'creatorType': (g.get('creator') or {}).get('type'),
                            'creatorId': (g.get('creator') or {}).get('id'), 'updated': g.get('updated')}
    return out


def thumbnails(ids):
    """Each experience's first game thumbnail (the start page's card picture), 16:9."""
    out = {}
    for data in batches(ids, lambda batch: safe(lambda: get(
            'https://thumbnails.roblox.com/v1/games/multiget/thumbnails?countPerUniverse=1&defaults=false'
            '&size=480x270&format=Png&universeIds=' + ','.join(map(str, batch))), {})):
        for t in data.get('data', []):
            pics = [p for p in t.get('thumbnails') or [] if p.get('state') == 'Completed']
            if pics:
                out[t['universeId']] = pics[0]['imageUrl']
    return out


def privacy(ids):
    """Public / Private, as the start page's badge."""
    out = {}
    for data in batches(ids, lambda batch: safe(lambda: get(
            'https://develop.roblox.com/v1/universes/multiget?' + '&'.join('ids=%d' % u for u in batch)), {})):
        for u in data.get('data', []):
            out[u['id']] = u.get('privacyType') or ('Public' if u.get('isActive') else 'Private')
    return out


def templates():
    """Studio's templates (the start page's "Open a Template"), with their pictures."""
    data = safe(lambda: get('https://develop.roblox.com/v1/gametemplates'), {}).get('data', [])
    items = [{'name': t['universe'].get('name'), 'universeId': t['universe'].get('id'),
              'placeId': t['universe'].get('rootPlaceId'), 'type': t.get('gameTemplateType')}
             for t in data if t.get('universe')]
    pics = thumbnails([t['universeId'] for t in items])
    for t in items:
        t['thumbnail'] = pics.get(t['universeId'])
    return items


def _to_unix_path(windows):
    """Map a stored local place path (Windows or Unix) to its normalized Unix path, or None."""
    if not isinstance(windows, str) or not windows.strip():
        return None
    path = windows.replace('\\', '/')
    unix = path
    if re.match(r'^[A-Za-z]:/', path):
        unix = os.path.join(PREFIX, 'drive_c' if path[0].lower() == 'c' else 'dosdevices/' + path[0].lower() + ':', path[3:])
    return os.path.abspath(unix)


def resolve_local_file(windows):
    """Map a local place entry's stored path (Windows or Unix) to its existing Unix path, or None."""
    unix = _to_unix_path(windows)
    if not unix or not unix.lower().endswith(('.rbxl', '.rbxlx')) or not os.path.isfile(unix):
        return None
    return unix


def _sibling_path(original, new_filename):
    """Build a sibling entry path in ORIGINAL's folder, preserving its Windows or Unix prefix."""
    head = re.sub(r'[^/\\]+$', '', original)
    if head:
        return head + new_filename
    return os.path.join(os.path.dirname(original), new_filename)


def _tracked_files_path():
    return os.path.join(PREFIX, '.studio-droid-local-files.json')


def _is_outside_managed_dirs(unix):
    folder = os.path.normcase(os.path.abspath(os.path.dirname(unix)))
    places_dir = os.path.normcase(os.path.abspath(os.path.join(PREFIX, 'drive_c', 'users', USER, 'Documents', 'Places')))
    imports_dir = os.path.normcase(os.path.abspath(IMPORTS_DIR))
    return folder not in (places_dir, imports_dir)


def _read_tracked_local_files():
    try:
        with open(_tracked_files_path(), encoding='utf-8') as f:
            data = json.load(f)
        return [p for p in data if isinstance(p, str) and p.strip()] if isinstance(data, list) else []
    except (OSError, ValueError):
        return []


def _write_tracked_local_files(entries):
    store = _tracked_files_path()
    os.makedirs(os.path.dirname(store), exist_ok=True)
    tmp_path = None
    try:
        fd, tmp_path = tempfile.mkstemp(dir=os.path.dirname(store), prefix='.local-files-', suffix='.part')
        with os.fdopen(fd, 'w', encoding='utf-8') as out:
            json.dump(entries, out)
        os.replace(tmp_path, store)
        tmp_path = None
    except OSError:
        pass
    finally:
        if tmp_path:
            try:
                os.unlink(tmp_path)
            except OSError:
                pass


def _update_tracked_local_files(add=(), remove=()):
    """Persist extra local place paths outside Documents/Places and imports across refreshes and restarts."""
    if not add and not remove:
        return
    existing = _read_tracked_local_files()
    remove_keys = {os.path.normcase(os.path.abspath(u)) for u in remove if u}
    add_keys = set()
    for entry in add:
        u = _to_unix_path(entry)
        if u:
            add_keys.add(os.path.normcase(u))
    updated = []
    seen = set()
    for entry in existing:
        u = _to_unix_path(entry)
        if not u:
            continue
        k = os.path.normcase(u)
        if k in remove_keys or k in add_keys or k in seen:
            continue
        seen.add(k)
        updated.append(entry)
    for entry in add:
        u = _to_unix_path(entry)
        if not u:
            continue
        k = os.path.normcase(u)
        if k in seen:
            continue
        seen.add(k)
        updated.append(entry)
    if updated != existing:
        _write_tracked_local_files(updated)


def _clean_stem(unix):
    stem = os.path.splitext(os.path.basename(unix))[0]
    if os.path.abspath(os.path.dirname(unix)) == os.path.abspath(IMPORTS_DIR):
        return re.sub(r'^\d{10,16}-', '', stem) or stem
    return stem


def delete_local_files(paths):
    """Delete one or more local place files; returns {ok, deleted, errors, files}."""
    if not isinstance(paths, list) or not paths:
        return {'ok': False, 'deleted': 0, 'errors': ['No files selected'], 'files': local_files(registry())}
    deleted, errors, seen, removed = 0, [], set(), []
    for p in paths:
        unix = resolve_local_file(p)
        if not unix:
            errors.append('File not found: %s' % p)
            continue
        key = os.path.normcase(unix)
        if key in seen:
            continue
        seen.add(key)
        try:
            os.unlink(unix)
            deleted += 1
            removed.append(unix)
        except OSError as e:
            errors.append('%s: %s' % (os.path.basename(unix), e.strerror or e))
    if removed:
        _update_tracked_local_files(remove=removed)
    return {'ok': deleted > 0 and not errors, 'deleted': deleted, 'errors': errors, 'files': local_files(registry())}


def _publish_duplicate(src_unix, folder, base, ext):
    """Copy SRC_UNIX to a temp file in FOLDER, then publish it under an unused Copy name without overwriting."""
    tmp_path = None
    try:
        fd, tmp_path = tempfile.mkstemp(dir=folder, prefix='.copy-', suffix='.part')
        os.close(fd)
        shutil.copyfile(src_unix, tmp_path)
        try:
            shutil.copymode(src_unix, tmp_path)
        except OSError:
            pass
        n = 1
        while True:
            suffix = ' Copy' if n == 1 else f' Copy {n}'
            candidate = os.path.join(folder, f'{base}{suffix}{ext}')
            n += 1
            if os.path.lexists(candidate):
                continue
            try:
                os.link(tmp_path, candidate)
                return candidate
            except FileExistsError:
                continue
            except OSError as link_err:
                if link_err.errno not in (
                    errno.EPERM, errno.EACCES, errno.ENOTSUP, errno.EOPNOTSUPP,
                    errno.ENOSYS, errno.EXDEV, errno.EMLINK,
                ):
                    raise
                if os.path.lexists(candidate):
                    continue
                os.replace(tmp_path, candidate)
                tmp_path = None
                return candidate
    finally:
        if tmp_path:
            try:
                os.unlink(tmp_path)
            except OSError:
                pass


def duplicate_local_files(paths):
    """Duplicate one or more local place files alongside the originals; returns {ok, created, errors, files}."""
    if not isinstance(paths, list) or not paths:
        return {'ok': False, 'created': [], 'errors': ['No files selected'], 'files': local_files(registry())}
    created, errors, seen, tracked_add = [], [], set(), []
    for p in paths:
        unix = resolve_local_file(p)
        if not unix:
            errors.append('File not found: %s' % p)
            continue
        key = os.path.normcase(unix)
        if key in seen:
            continue
        seen.add(key)
        folder = os.path.dirname(unix)
        ext = os.path.splitext(unix)[1]
        base = _clean_stem(unix)
        try:
            published = _publish_duplicate(unix, folder, base, ext)
            created.append(os.path.splitext(os.path.basename(published))[0])
            if _is_outside_managed_dirs(published):
                tracked_add.append(_sibling_path(p, os.path.basename(published)))
        except OSError as e:
            errors.append('%s: %s' % (os.path.basename(unix), e.strerror or e))
    if tracked_add:
        _update_tracked_local_files(add=tracked_add)
    return {'ok': bool(created) and not errors, 'created': created, 'errors': errors, 'files': local_files(registry())}


def rename_local_file(path, new_name):
    """Rename a local place file (preserving its .rbxl/.rbxlx extension); returns {ok, name, error, files}."""
    unix = resolve_local_file(path)
    if not unix:
        return {'ok': False, 'error': 'File not found', 'files': local_files(registry())}
    name = (new_name or '').strip()
    ext = os.path.splitext(unix)[1]
    if name.lower().endswith(('.rbxl', '.rbxlx')):
        name = os.path.splitext(name)[0].strip()
    if not name or name in ('.', '..'):
        return {'ok': False, 'error': 'Enter a file name', 'files': local_files(registry())}
    if re.search(r'[<>:"/\\|?*\x00-\x1f]', name):
        return {'ok': False, 'error': 'File name contains invalid characters', 'files': local_files(registry())}
    dst = os.path.join(os.path.dirname(unix), name + ext)
    if dst == unix:
        return {'ok': True, 'name': name, 'files': local_files(registry())}
    if os.path.exists(dst) and os.path.normcase(os.path.abspath(dst)) != os.path.normcase(os.path.abspath(unix)):
        return {'ok': False, 'error': 'A file with that name already exists', 'files': local_files(registry())}
    try:
        os.rename(unix, dst)
    except OSError as e:
        return {'ok': False, 'error': e.strerror or str(e), 'files': local_files(registry())}
    if _is_outside_managed_dirs(dst):
        _update_tracked_local_files(add=[_sibling_path(path, os.path.basename(dst))], remove=[unix])
    return {'ok': True, 'name': name, 'files': local_files(registry())}


def local_files(text):
    """Place files on this phone: Documents/Places, imported places, plus Studio's recent files, newest first."""
    folder = os.path.join(PREFIX, 'drive_c', 'users', USER, 'Documents', 'Places')
    seen, out = set(), []

    def add(windows, display_name=None):
        unix = _to_unix_path(windows)
        if not unix:
            return
        key = os.path.normcase(unix)
        if key in seen or not os.path.isfile(unix):
            return
        seen.add(key)
        path = windows.replace('\\', '/')
        name = display_name or os.path.splitext(os.path.basename(path))[0]
        out.append({'name': name, 'file': windows,
                    'modified': int(os.path.getmtime(unix))})
    try:
        for name in os.listdir(folder):
            if name.lower().endswith(('.rbxl', '.rbxlx')):
                add('C:/users/' + USER + '/Documents/Places/' + name)
    except OSError:
        pass
    try:
        for name in os.listdir(IMPORTS_DIR):
            if name.lower().endswith(('.rbxl', '.rbxlx')):
                # Strip FilePickerActivity's leading "<epochms>-" prefix for a clean title.
                stem = os.path.splitext(name)[0]
                clean = re.sub(r'^\d{10,16}-', '', stem) or stem
                add(os.path.join(IMPORTS_DIR, name), display_name=clean)
    except OSError:
        pass
    for f in recent_files(text):
        add(f)
    for f in _read_tracked_local_files():
        add(f)
    out.sort(key=lambda f: -f['modified'])
    return out


def editable(ids):
    """The universes the signed-in user may edit: canManage, or canCloudEdit for Team Create.

    Uses develop.roblox.com's batch multiget/permissions endpoint (up to 50 IDs per call) so
    accounts with many group experiences do not trigger HTTP 429 rate-limit storms. Falls back
    to per-universe checks only for batches or IDs that multiget could not answer, keeping an
    experience if the check itself cannot run (offline, endpoint changed).
    """
    ids = list(dict.fromkeys(ids))
    if not ids:
        return set()
    allowed = set()
    retry_single = []

    def check_batch(batch):
        url = ('https://develop.roblox.com/v1/universes/multiget/permissions?'
               + '&'.join('ids=%d' % u for u in batch))
        return batch, safe(lambda: get(url), None)

    for batch, data in requests_pool().map(check_batch, [ids[k:k + 50] for k in range(0, len(ids), 50)]):
        if not isinstance(data, dict) or not isinstance(data.get('data'), list):
            retry_single.extend(batch)
            continue
        seen = {}
        for item in data['data']:
            uid = item.get('universeId')
            if uid is not None:
                seen[uid] = bool(item.get('canManage') or item.get('canCloudEdit'))
        for u in batch:
            if seen.get(u):
                allowed.add(u)
            elif u not in seen:
                retry_single.append(u)

    if retry_single:
        def one(universe):
            p = safe(lambda: get(f'https://develop.roblox.com/v1/universes/{universe}/permissions'), None)
            return p is None or bool(p.get('canManage') or p.get('canCloudEdit'))
        for u, ok in zip(retry_single, requests_pool().map(one, retry_single)):
            if ok:
                allowed.add(u)
    return allowed


def icons(ids):
    """Experience icons, asking Roblox for each place's auto-generated 3D render when no custom icon is set."""
    out = {}
    for data in batches(ids, lambda batch: safe(lambda: get(
            'https://thumbnails.roblox.com/v1/games/icons?returnPolicy=AutoGenerated&size=256x256&format=Png&universeIds='
            + ','.join(map(str, batch))), {})):
        for t in data.get('data', []):
            if t.get('state') == 'Completed' and t.get('imageUrl'):
                out[t['targetId']] = t['imageUrl']
    missing = [u for u in dict.fromkeys(ids) if u not in out]
    if missing:
        for data in batches(missing, lambda batch: safe(lambda: get(
                'https://thumbnails.roblox.com/v1/games/icons?size=256x256&format=Png&universeIds='
                + ','.join(map(str, batch))), {})):
            for t in data.get('data', []):
                if t.get('state') == 'Completed' and t.get('imageUrl'):
                    out[t['targetId']] = t['imageUrl']
    return out


def _universe_fallback(u):
    """Extract basic card metadata returned directly by develop/search endpoints as a fallback if games() omits u."""
    if not isinstance(u, dict) or not u.get('id'):
        return None
    root_place = u.get('rootPlaceId')
    if not root_place and isinstance(u.get('rootPlace'), dict):
        root_place = u['rootPlace'].get('id')
    creator = u.get('creator') if isinstance(u.get('creator'), dict) else {}
    privacy_val = u.get('privacyType') or u.get('visibility')
    if not privacy_val and 'isActive' in u:
        privacy_val = 'Public' if u.get('isActive') else 'Private'
    return {
        'id': u['id'],
        'name': u.get('name'),
        'rootPlaceId': root_place,
        'creator': u.get('creatorName') or creator.get('name'),
        'creatorType': u.get('creatorType') or creator.get('type'),
        'creatorId': u.get('creatorTargetId') or creator.get('id'),
        'updated': u.get('updated'),
        '_privacy': privacy_val,
    }


def _universe_items(url, cursor_param='cursor', max_pages=4):
    """Paginate a Roblox universe listing/search endpoint, URL-encoding cursors."""
    out, cursor = [], ''
    ok = False
    for _ in range(max_pages):
        sep = '&' if '?' in url else '?'
        page_url = url + (f'{sep}{cursor_param}={urllib.parse.quote(cursor, safe="")}' if cursor else '')
        data = safe(lambda: get(page_url), None)
        if not isinstance(data, dict):
            break
        ok = True
        items = data.get('data')
        if not isinstance(items, list):
            items = data.get('filteredUniverses')
        if not isinstance(items, list):
            break
        out.extend(items)
        cursor = data.get('nextPageCursor') or data.get('nextPageToken') or ''
        if not cursor:
            break
    return out, ok


def universe_list(url):
    items, _ = _universe_items(url)
    return [u['id'] for u in items if isinstance(u, dict) and u.get('id')]


def _parse_groups(data):
    """Normalize group entries from creator-home-api, develop canmanage*, and groups/roles."""
    if not isinstance(data, dict):
        return []
    raw = data.get('groups') if isinstance(data.get('groups'), list) else data.get('data')
    if not isinstance(raw, list):
        return []
    out = []
    for entry in raw:
        if not isinstance(entry, dict):
            continue
        g = entry.get('group') if isinstance(entry.get('group'), dict) else entry
        gid = g.get('id')
        name = g.get('name') or ''
        role = entry.get('role') if isinstance(entry.get('role'), dict) else {}
        rank = role.get('rank') or 0
        if isinstance(gid, int) and gid > 0:
            out.append((gid, name, rank))
    return out


def listing(offline_mode=None):
    text = registry()
    off = _offline()
    if offline_mode is None:
        offline_mode = off.is_offline()
    if offline_mode:
        files = local_files(text)
        sections = [{'title': 'Local files', 'kind': 'files', 'items': files}] if files else []
        return {
            'signedIn': True,
            'offline': True,
            'user': {'id': USER_ID or 0, 'name': 'Offline', 'displayName': 'Offline Mode'},
            'sections': sections,
            'templates': off.cached_templates(),
        }
    if not COOKIE:
        return {'signedIn': False, 'sections': []}
    me = safe(lambda: get('https://users.roblox.com/v1/users/authenticated'), {})
    network_failed = not bool(me)
    uid = me.get('id') or USER_ID
    fallback_meta = {}
    meta_lock = threading.Lock()

    def record_meta(items):
        ids = []
        for u in items:
            meta = _universe_fallback(u)
            if meta:
                with meta_lock:
                    fallback_meta.setdefault(meta['id'], meta)
                ids.append(meta['id'])
        return list(dict.fromkeys(ids))

    # Fetch personal experiences, Studio/manageable groups, full role membership, and Team Create
    # experiences in parallel instead of slicing groups/roles[:30] (users can belong to 100 groups).
    team_url = (
        f'https://apis.roblox.com/universes/v1/search?CreatorType=Team&CreatorTargetId={uid}'
        '&IsArchived=false&PageSize=50&SortParam=LastUpdated&SortOrder=Desc'
        if uid else
        'https://apis.roblox.com/universes/v1/search?CreatorType=Team'
        '&IsArchived=false&PageSize=50&SortParam=LastUpdated&SortOrder=Desc'
    )
    with concurrent.futures.ThreadPoolExecutor(6) as pool:
        mine_f = pool.submit(_universe_items, 'https://develop.roblox.com/v1/user/universes?isArchived=false&limit=100&sortOrder=Desc')
        studio_groups_f = pool.submit(lambda: safe(lambda: get('https://apis.roblox.com/creator-home-api/v1/groups?surface=StudioStartPage'), None))
        can_manage_items_f = pool.submit(lambda: safe(lambda: get('https://develop.roblox.com/v1/user/groups/canmanagegamesoritems'), None))
        can_manage_f = pool.submit(lambda: safe(lambda: get('https://develop.roblox.com/v1/user/groups/canmanage'), None))
        roles_f = pool.submit(lambda: safe(lambda: get(f'https://groups.roblox.com/v1/users/{uid}/groups/roles'), {}) if uid else {})
        team_f = pool.submit(_universe_items, team_url)
        mine_items, _ = mine_f.result()
        studio_groups_res = studio_groups_f.result()
        can_manage_items_res = can_manage_items_f.result()
        can_manage_res = can_manage_f.result()
        roles_res = roles_f.result()
        team_items, team_ok = team_f.result()

    mine = record_meta(mine_items)
    role_groups = _parse_groups(roles_res)
    role_names = {gid: name for gid, name, _ in role_groups if name}

    # Build the ordered map of groups to query: Studio Start Page groups + manageable groups +
    # any group with a Team Create experience shared with this user (including private ones).
    target_groups = {}      # gid -> name
    keep_if_empty = set()   # groups explicitly authorized for Studio/experience management

    def add_group(gid, name='', empty_ok=False):
        if not isinstance(gid, int) or gid <= 0:
            return
        resolved = name or target_groups.get(gid) or role_names.get(gid) or f'Group {gid}'
        target_groups[gid] = resolved
        if empty_ok:
            keep_if_empty.add(gid)

    for gid, name, _ in _parse_groups(studio_groups_res):
        add_group(gid, name, empty_ok=True)
    for gid, name, _ in _parse_groups(can_manage_res):
        add_group(gid, name, empty_ok=True)
    for gid, name, _ in _parse_groups(can_manage_items_res):
        add_group(gid, name, empty_ok=False)

    team_by_group = {}
    team_other = []
    for u in team_items:
        meta = _universe_fallback(u)
        if not meta:
            continue
        with meta_lock:
            fallback_meta.setdefault(meta['id'], meta)
        if (meta.get('creatorType') or '').lower() == 'group' and isinstance(meta.get('creatorId'), int):
            gid = meta['creatorId']
            add_group(gid, meta.get('creator') or '', empty_ok=False)
            team_by_group.setdefault(gid, []).append(meta['id'])
        else:
            team_other.append(meta['id'])

    # If the dedicated Studio/manageable-group APIs and Team Create search all failed (or returned
    # nothing because those endpoints errored), fall back to all membership groups ordered by
    # highest role rank first instead of truncating at 30.
    managed_apis_failed = studio_groups_res is None and can_manage_items_res is None and can_manage_res is None
    if (managed_apis_failed or (studio_groups_res is None and not team_ok)) and not target_groups and role_groups:
        for gid, name, _ in sorted(role_groups, key=lambda r: -r[2]):
            add_group(gid, name, empty_ok=False)

    def group_universes(entry):
        gid, name = entry
        items, dev_ok = _universe_items(
            f'https://develop.roblox.com/v1/groups/{gid}/universes?isArchived=false&limit=100&sortOrder=Desc')
        ids = record_meta(items)
        if not ids:
            # Granular per-experience permissions or Team Create roles can get 403 on develop/v1/groups/*/universes
            # even for private experiences; Studio's universes/v1/search handles both private and granular access.
            s_items, _ = _universe_items(
                f'https://apis.roblox.com/universes/v1/search?CreatorType=Group&CreatorTargetId={gid}'
                '&IsArchived=false&PageSize=50&SortParam=LastUpdated&SortOrder=Desc')
            ids = record_meta(s_items)
        if not ids:
            g_items, _ = _universe_items(
                f'https://games.roblox.com/v2/groups/{gid}/gamesV2?accessFilter=2&limit=50&sortOrder=Desc')
            ids = record_meta(g_items)
        if gid in team_by_group:
            ids = list(dict.fromkeys(ids + team_by_group[gid]))
        return gid, name, ids, dev_ok

    queried = list(requests_pool().map(group_universes, list(target_groups.items())))
    # Group sections hold only what this account can edit, not every experience the group owns.
    all_group_ids = [u for _, _, ids, _ in queried for u in ids]
    allowed = editable(all_group_ids)
    per_group = []
    for gid, name, ids, dev_ok in queried:
        kept = [u for u in ids if u in allowed]
        if kept or (gid in keep_if_empty and (dev_ok or not ids)):
            per_group.append((gid, name, kept))

    recent = recent_universes(text)
    every = recent + mine + [u for _, _, ids in per_group for u in ids] + team_other
    with concurrent.futures.ThreadPoolExecutor(5) as pool:
        info_f, pics_f = pool.submit(games, every), pool.submit(icons, every)
        thumbs_f, privacy_f, templates_f = pool.submit(thumbnails, every), pool.submit(privacy, every), pool.submit(templates)
        info, pics, thumbs, private = info_f.result(), pics_f.result(), thumbs_f.result(), privacy_f.result()
        template_list = templates_f.result()
    if template_list:
        off.save_template_catalog(template_list)

    def card(u):
        g = info.get(u)
        fb = fallback_meta.get(u)
        if not g:
            if not fb or not fb.get('name'):
                return None
            g = {k: v for k, v in fb.items() if k != '_privacy'}
        priv = private.get(u) or (fb.get('_privacy') if fb else None)
        return dict(g, icon=pics.get(u), thumbnail=thumbs.get(u), privacy=priv)

    sections = []
    if recent:
        sections.append({'title': 'Recent', 'kind': 'recent', 'items': [c for c in map(card, recent) if c]})
    sections.append({'title': 'My experiences', 'kind': 'mine', 'items': [c for c in map(card, mine) if c]})
    for gid, name, ids in per_group:
        items = [c for c in map(card, ids) if c]
        if items or gid in keep_if_empty:
            sections.append({'title': name, 'kind': 'group', 'groupId': gid, 'items': items})
    # Other creators: shared experiences or recently opened ones that belong to someone else.
    known = set(mine) | {u for _, _, ids in per_group for u in ids}
    others = {}
    for u in list(dict.fromkeys(recent + team_other)):
        c = card(u)
        if c and u not in known:
            others.setdefault(c.get('creator') or 'Other creators', []).append(c)
    for creator, items in sorted(others.items()):
        sections.append({'title': creator, 'kind': 'creator', 'items': items})
    files = local_files(text)
    if files:
        sections.append({'title': 'Local files', 'kind': 'files', 'items': files})
    uname = me.get('name')
    dname = me.get('displayName')
    if not uname:
        for acc in accounts().get('accounts', []):
            if acc.get('id') == USER_ID and acc.get('name'):
                uname = acc['name']
                dname = dname or uname
                break
    out = {'signedIn': True, 'user': {'id': USER_ID, 'name': uname or '', 'displayName': dname or uname or ''},
           'sections': sections, 'templates': template_list}
    if network_failed:
        out['networkFailed'] = True
    return out


def places(universe):
    data = safe(lambda: get(f'https://develop.roblox.com/v1/universes/{universe}/places?limit=100'), {})
    return {'universeId': universe, 'places': [{'id': p['id'], 'name': p.get('name')} for p in data.get('data', [])]}


# ---------------------------------------------------------------- experience settings
# Studio's Experience Settings / Avatar Settings / Manage Audience, through the same web APIs Studio's
# own dialogs use: develop.roblox.com's universe configuration (GET v1, PATCH v2), the start place
# (max players), and universes/{id}/activate|deactivate for public/private.

GENRES = ('All', 'Adventure', 'Tutorial', 'Funny', 'Ninja', 'FPS', 'Scary', 'Fantasy', 'War', 'Pirate',
          'RPG', 'SciFi', 'Sports', 'TownAndCity', 'WildWest')
DEVICES = ('Computer', 'Phone', 'Tablet', 'Console', 'VR')
AUDIENCES = ('Public', 'Friends', 'Private')
AVATAR = {
    'universeAvatarType': ('MorphToR6', 'MorphToR15', 'PlayerChoice'),
    'universeScaleType': ('NoScales', 'AllScales'),
    'universeAnimationType': ('Standard', 'PlayerChoice'),
    'universeCollisionType': ('InnerBox', 'OuterBox'),
    'universeBodyType': ('Standard', 'PlayerChoice'),
    'universeJointPositioningType': ('Standard', 'ArtistIntent'),
}
SCALES = ('height', 'width', 'head', 'depth', 'proportion', 'bodyType')
MAX_PLAYERS = 700
CSRF = {'token': ''}


class ApiError(Exception):
    pass


def api_error(error):
    """Roblox's own message for a failed call ({"errors": [{"message": ...}]}), else the HTTP status."""
    try:
        body = json.loads(error.read() or b'{}')
        messages = [e.get('message') for e in body.get('errors') or [] if e.get('message')]
        if messages:
            return '; '.join(messages)
    except Exception:
        pass
    return 'HTTP %s' % getattr(error, 'code', '?')


def send(method, url, body=None):
    """A write to roblox.com: POST/PATCH with the account's cookie and the X-CSRF-TOKEN dance (the first
    403 hands back a token in its x-csrf-token header; the call is repeated with it)."""
    if not (url.startswith('https://') and urllib.parse.urlparse(url).hostname.endswith('.roblox.com')):
        raise ValueError('not a roblox.com URL')
    data = json.dumps(body).encode() if body is not None else b''
    for attempt in range(4):
        headers = {'Accept': 'application/json', 'Content-Type': 'application/json',
                   'User-Agent': 'RobloxStudio/StudioDroid', 'X-CSRF-TOKEN': CSRF['token']}
        if COOKIE:
            headers['Cookie'] = '.ROBLOSECURITY=' + COOKIE
        try:
            with urllib.request.urlopen(urllib.request.Request(url, data=data, headers=headers, method=method),
                                        timeout=15) as r:
                raw = r.read()
                return json.loads(raw) if raw.strip() else {}
        except urllib.error.HTTPError as e:
            token = e.headers.get('x-csrf-token') if e.headers else None
            if e.code == 403 and token and token != CSRF['token'] and attempt < 3:
                CSRF['token'] = token
                continue
            if e.code == 429 and attempt < 3:
                time.sleep(1.0 + attempt)
                continue
            raise ApiError(api_error(e)) from e


def audience(config):
    """Public / Friends / Private from the configuration (privacyType, isFriendsOnly)."""
    if config.get('privacyType') == 'Private' or config.get('isActive') is False:
        return 'Private'
    return 'Friends' if config.get('isFriendsOnly') else 'Public'


def read_settings(config, game, place):
    """The settings screen's JSON from the three reads (configuration, games/v1/games, the start place)."""
    out = {
        'universeId': config.get('id'),
        'name': config.get('name') or game.get('name') or '',
        'description': game.get('description') or place.get('description') or '',
        'genre': config.get('genre') or game.get('genre') or 'All',
        'playableDevices': [d for d in config.get('playableDevices') or [] if d in DEVICES],
        'audience': audience(config),
        'allowPrivateServers': bool(config.get('allowPrivateServers')),
        'privateServerPrice': config.get('privateServerPrice'),
        'maxPlayers': place.get('maxPlayerCount') or game.get('maxPlayers'),
        'rootPlaceId': game.get('rootPlaceId') or place.get('id'),
        'creator': (game.get('creator') or {}).get('name'),
        'studioAccessToApisAllowed': config.get('isStudioAccessToApisAllowed',
                                                config.get('studioAccessToApisAllowed')),
        'universeAvatarAssetOverrides': config.get('universeAvatarAssetOverrides') or [],
        'universeAvatarMinScales': config.get('universeAvatarMinScales') or {},
        'universeAvatarMaxScales': config.get('universeAvatarMaxScales') or {},
    }
    for key in AVATAR:
        out[key] = config.get(key)
    return out


def settings(universe):
    if not COOKIE:
        return {'error': 'Sign in to Roblox Studio first'}
    try:
        config = get(f'https://develop.roblox.com/v1/universes/{universe}/configuration')
    except urllib.error.HTTPError as e:
        return {'error': api_error(e)}
    except Exception as e:  # offline
        return {'error': str(e) or 'offline'}
    game = next(iter(safe(lambda: get(f'https://games.roblox.com/v1/games?universeIds={universe}'), {}).get('data') or []), {})
    root = game.get('rootPlaceId') or config.get('rootPlaceId')
    place = safe(lambda: get(f'https://develop.roblox.com/v1/places/{root}'), {}) if root else {}
    out = read_settings(config, game, place)
    out['universeId'] = universe
    out['places'] = places(universe)['places']
    return out


def number(value, low, high, name):
    try:
        n = int(value)
    except (TypeError, ValueError):
        raise ValueError(f'{name} must be a whole number')
    if not low <= n <= high:
        raise ValueError(f'{name} must be between {low} and {high}')
    return n


def build_patch(changes):
    """The changed fields (the settings screen sends only those) as the calls that make them:
    (universe configuration PATCH body, start place PATCH body, 'activate' / 'deactivate' / None).
    Unknown keys and bad values raise ValueError before anything is sent."""
    config, place, action = {}, {}, None
    for key, value in changes.items():
        if key == 'name':
            value = str(value).strip()
            if not value:
                raise ValueError('The name cannot be empty')
            if len(value) > 50:
                raise ValueError('The name can be at most 50 characters')
            config['name'] = value
        elif key == 'description':
            value = str(value)
            if len(value) > 1000:
                raise ValueError('The description can be at most 1000 characters')
            config['description'] = value
        elif key == 'genre':
            if value not in GENRES:
                raise ValueError('Unknown genre: %s' % value)
            config['genre'] = value
        elif key == 'playableDevices':
            devices = list(dict.fromkeys(value or []))
            if not devices:
                raise ValueError('Choose at least one device')
            bad = [d for d in devices if d not in DEVICES]
            if bad:
                raise ValueError('Unknown device: %s' % ', '.join(map(str, bad)))
            config['playableDevices'] = devices
        elif key == 'maxPlayers':
            place['maxPlayerCount'] = number(value, 1, MAX_PLAYERS, 'Max players')
        elif key == 'allowPrivateServers':
            config['allowPrivateServers'] = bool(value)
        elif key == 'privateServerPrice':
            config['privateServerPrice'] = number(value, 0, 1_000_000, 'Private server price')
        elif key == 'studioAccessToApisAllowed':
            config['studioAccessToApisAllowed'] = bool(value)
        elif key == 'audience':
            if value not in AUDIENCES:
                raise ValueError('Unknown audience: %s' % value)
            if value == 'Private':
                action = 'deactivate'
            else:
                action = 'activate'
                config['isFriendsOnly'] = value == 'Friends'
        elif key in AVATAR:
            if value not in AVATAR[key]:
                raise ValueError(f'Unknown {key}: {value}')
            config[key] = value
        elif key in ('universeAvatarMinScales', 'universeAvatarMaxScales'):
            if not isinstance(value, dict) or set(value) - set(SCALES):
                raise ValueError(f'Bad {key}')
            config[key] = {k: float(v) for k, v in value.items()}
        elif key == 'universeAvatarAssetOverrides':
            if not isinstance(value, list):
                raise ValueError('Bad universeAvatarAssetOverrides')
            config[key] = [{'assetTypeID': int(o['assetTypeID']), 'isPlayerChoice': bool(o.get('isPlayerChoice', True)),
                            'assetID': int(o.get('assetID') or 0)} for o in value]
        else:
            raise ValueError('Unknown setting: %s' % key)
    if config.get('allowPrivateServers') and 'privateServerPrice' not in config:
        config['privateServerPrice'] = 0
    return config, place, action


def set_settings(universe, changes):
    """Apply the changes; {'ok', 'errors', 'settings'} (the settings as Roblox now has them)."""
    if not COOKIE:
        return {'ok': False, 'errors': ['Sign in to Roblox Studio first']}
    changes = dict(changes)
    root = changes.pop('rootPlaceId', None)
    try:
        config, place, action = build_patch(changes)
    except (ValueError, KeyError, TypeError) as e:
        return {'ok': False, 'errors': [str(e)]}
    errors = []
    base = f'https://develop.roblox.com/v%d/universes/{universe}/configuration'
    if config:
        try:
            send('PATCH', base % 2, config)
        except ApiError as e:
            errors.append('Experience settings: %s' % e)
        except Exception as e:  # offline
            errors.append('Experience settings: %s' % (str(e) or 'offline'))
    if place:
        root = root or next(iter(safe(lambda: get(
            f'https://games.roblox.com/v1/games?universeIds={universe}'), {}).get('data') or []), {}).get('rootPlaceId')
        try:
            if not root:
                raise ApiError('the start place is unknown')
            send('PATCH', f'https://develop.roblox.com/v1/places/{root}', place)
        except Exception as e:
            errors.append('Max players: %s' % (str(e) or 'offline'))
    if action:
        try:
            send('POST', f'https://develop.roblox.com/v1/universes/{universe}/{action}')
        except Exception as e:
            errors.append('Audience: %s' % (str(e) or 'offline'))
    return {'ok': not errors, 'errors': errors, 'settings': settings(universe)}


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


def from_template(place, name):
    """A new local place file from one of Studio's templates (cached on disk for offline reuse)."""
    folder = os.path.join(PREFIX, 'drive_c', 'users', USER, 'Documents', 'Places')
    os.makedirs(folder, exist_ok=True)
    base = re.sub(r'[^A-Za-z0-9 _-]', '', name).strip().replace(' ', '') or 'Template'
    n = 1
    while os.path.exists(os.path.join(folder, f'{base}{n}.rbxl')):
        n += 1
    off = _offline()
    cached = off.cached_template_path(place)
    data = None
    if off.is_offline():
        if cached:
            with open(cached, 'rb') as f:
                data = f.read()
        else:
            raise ValueError('template not cached for offline use')
    else:
        headers = {'User-Agent': 'RobloxStudio/StudioDroid', 'Accept': 'application/octet-stream'}
        if COOKIE:
            headers['Cookie'] = '.ROBLOSECURITY=' + COOKIE
        try:
            # The same template can arrive as gzip or plain bytes on successive requests.
            _, _, data = off._http_request('https://assetdelivery.roblox.com/v1/asset/?id=%d' % place,
                                           headers=headers, timeout=90)
            if not data.startswith(b'<roblox'):
                raise ValueError('Roblox did not return a place file')
        except Exception:
            if not cached:
                raise
            with open(cached, 'rb') as f:
                data = f.read()
        else:
            # Failure to update the optional offline copy must not discard a valid download.
            try:
                off.save_template_cache(place, data, name)
            except OSError:
                pass
    if not data or not data.startswith(b'<roblox'):
        raise ValueError('not a place file')
    path = os.path.join(folder, f'{base}{n}.rbxl')
    with open(path + '.part', 'wb') as f:
        f.write(data)
    os.replace(path + '.part', path)
    return {'file': 'C:\\users\\' + USER + '\\Documents\\Places\\' + f'{base}{n}.rbxl', 'name': f'{base}{n}'}


def main():
    global USER_ID, COOKIE
    offline_arg = '--offline' in sys.argv[2:]
    if not offline_arg and not _offline().is_offline():
        _offline().cleanup_offline_credentials()
    USER_ID, COOKIE = account()
    if sys.argv[1:2] == ['accounts']:
        print(json.dumps(accounts()))
    elif sys.argv[1:2] == ['switch'] and len(sys.argv) == 3 and sys.argv[2].isdigit():
        print(json.dumps(set_active(int(sys.argv[2]))))
    elif sys.argv[1:2] == ['settheme'] and len(sys.argv) == 3:
        print(json.dumps(set_theme(sys.argv[2])))
    elif sys.argv[1:2] == ['addaccount']:
        print(json.dumps(set_active(None)))
    elif sys.argv[1:2] == ['webcookie']:
        # For the app's Creator Hub page (CreatorHubActivity) only: its Android WebView signs in as Studio's account.
        user, cookie = account()
        print(json.dumps({'user': user, 'cookie': cookie} if cookie else {'error': 'not signed in'}))
    elif sys.argv[1:2] == ['check']:   # for testing: whether the sign-in can be read (never prints it)
        print(json.dumps({'user': USER_ID, 'cookie': bool(COOKIE) and len(COOKIE)}))
    elif sys.argv[1:2] == ['places'] and len(sys.argv) == 3:
        print(json.dumps(places(int(sys.argv[2]))))
    elif sys.argv[1:2] == ['new']:
        print(json.dumps(new_place()))
    elif sys.argv[1:2] == ['delete'] and len(sys.argv) == 3:
        try:
            paths = json.loads(sys.argv[2])
        except ValueError as error:
            print(json.dumps({'ok': False, 'deleted': 0, 'errors': [str(error)], 'files': local_files(registry())}))
        else:
            print(json.dumps(delete_local_files(paths)))
    elif sys.argv[1:2] == ['duplicate'] and len(sys.argv) == 3:
        try:
            paths = json.loads(sys.argv[2])
        except ValueError as error:
            print(json.dumps({'ok': False, 'created': [], 'errors': [str(error)], 'files': local_files(registry())}))
        else:
            print(json.dumps(duplicate_local_files(paths)))
    elif sys.argv[1:2] == ['rename'] and len(sys.argv) == 4:
        print(json.dumps(rename_local_file(sys.argv[2], sys.argv[3])))
    elif sys.argv[1:2] == ['template'] and len(sys.argv) == 4:
        try:
            print(json.dumps(from_template(int(sys.argv[2]), sys.argv[3])))
        except Exception as error:  # offline, or Roblox would not hand the template out
            print(json.dumps({'error': str(error)}))
    elif sys.argv[1:2] == ['settings'] and len(sys.argv) == 3:
        print(json.dumps(settings(int(sys.argv[2]))))
    elif sys.argv[1:2] == ['setsettings'] and len(sys.argv) == 4:
        try:
            changes = json.loads(sys.argv[3])
            if not isinstance(changes, dict):
                raise ValueError('changes must be a JSON object')
        except ValueError as error:
            print(json.dumps({'ok': False, 'errors': [str(error)]}))
        else:
            print(json.dumps(set_settings(int(sys.argv[2]), changes)))
    else:
        offline_arg = '--offline' in sys.argv[2:]
        print(json.dumps(listing(offline_mode=True if offline_arg else None)))


if __name__ == '__main__':
    main()

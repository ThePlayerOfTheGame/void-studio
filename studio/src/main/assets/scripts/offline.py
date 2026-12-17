"""Offline mode support for Void Studio: local asset caching and a loopback-only proxy.

Roblox Studio normally refuses to open even local .rbxl/.rbxlx files without an internet
connection (LoginController fails on OAuth discovery metadata and shows "Studio is unable
to connect"), and any rbxassetid:// meshes, textures, decals, sounds, fonts, or models in
a local file need to be served from a local cache when offline.

Commands:
    offline.py status                  JSON: cached asset/template counts, total bytes, offline flag
    offline.py cache [FILE ...]        While online, cache startup metadata + every asset referenced
                                       by local .rbxl/.rbxlx files (or the given FILE paths), recursively
    offline.py pin                     Extend expired rbx-storage.db TTLs when Studio is not running
    offline.py clear                   Delete cached offline assets and templates (keeps local places)
    offline.py prepare-studio VDIR     Install local CA into VDIR/ssl/cacert.pem + offline creds if signed out
    offline.py cleanup-studio VDIR     Remove local CA from VDIR/ssl/cacert.pem + temp offline creds
    offline.py proxy --port-file PATH  Run loopback-only (127.0.0.1) HTTPS proxy serving cached assets
                                       and offline auth/config responses (never touches the network)
"""
import base64
import concurrent.futures
import ctypes
import ctypes.util
import gzip
import hashlib
import http.client
import json
import os
import re
import select
import shutil
import signal
import socket
import sqlite3
import ssl
import struct
import subprocess
import sys
import threading
import time
import urllib.error
import urllib.parse
import urllib.request
import zlib

PREFIX = os.environ.get('WINEPREFIX', '/root/prefix')
USER = os.environ.get('USER', 'user')
ROBLOX_ROOT = os.path.join(PREFIX, 'drive_c', 'users', USER, 'AppData', 'Local', 'Roblox')
PLACES_DIR = os.path.join(PREFIX, 'drive_c', 'users', USER, 'Documents', 'Places')
IMPORTS_DIR = os.environ.get('SD_IMPORTS_DIR', '/root/imports')
CACHE_DIR = os.environ.get('SD_OFFLINE_CACHE', '/root/.studio-droid-offline-cache')
OFFLINE_FLAG = os.environ.get('SD_OFFLINE_FLAG', '/root/.studio-droid-offline')

OFFLINE_UID = 999999999
OFFLINE_NAME = 'Offline'
OFFLINE_COOKIE = (
    '_|WARNING:-DO-NOT-SHARE-THIS.--Sharing-this-will-allow-someone-to-log-in-as-you-'
    'and-to-steal-your-ROBUX-and-items.|_STUDIO_DROID_OFFLINE_LOCAL_ONLY'
)
OFFLINE_REFRESH = 'studio-droid-offline-refresh-token'

CA_BEGIN = b'\n# BEGIN STUDIO-DROID-OFFLINE-CA\n'
CA_END = b'# END STUDIO-DROID-OFFLINE-CA\n'

# Fallback OIDC discovery document (same public schema returned by apis.roblox.com).
DEFAULT_OPENID = {
    'issuer': 'https://apis.roblox.com/oauth/',
    'authorization_endpoint': 'https://apis.roblox.com/oauth/v1/authorize',
    'token_endpoint': 'https://apis.roblox.com/oauth/v1/token',
    'introspection_endpoint': 'https://apis.roblox.com/oauth/v1/token/introspect',
    'revocation_endpoint': 'https://apis.roblox.com/oauth/v1/token/revoke',
    'resources_endpoint': 'https://apis.roblox.com/oauth/v1/token/resources',
    'userinfo_endpoint': 'https://apis.roblox.com/oauth/v1/userinfo',
    'jwks_uri': 'https://apis.roblox.com/oauth/v1/certs',
    'scopes_supported': ['openid', 'profile', 'email', 'verification', 'credentials'],
    'response_types_supported': ['none', 'code'],
    'subject_types_supported': ['public'],
    'id_token_signing_alg_values_supported': ['ES256'],
    'token_endpoint_auth_methods_supported': ['client_secret_post', 'client_secret_basic'],
}


def is_offline():
    """True when the app's offline-mode marker file or SD_OFFLINE=1 is active."""
    return os.environ.get('SD_OFFLINE') == '1' or os.path.isfile(OFFLINE_FLAG)


def _assets_dir():
    return os.path.join(CACHE_DIR, 'assets')


def _templates_dir():
    return os.path.join(CACHE_DIR, 'templates')


def _meta_dir():
    return os.path.join(CACHE_DIR, 'meta')


def _ca_dir():
    return os.path.join(CACHE_DIR, 'ca')


def _cred_marker():
    return os.path.join(CACHE_DIR, 'offline-cred.json')


def _atomic_write(path, data):
    os.makedirs(os.path.dirname(path), exist_ok=True)
    part = f'{path}.{os.getpid()}.{threading.get_ident()}.part'
    mode = 'wb' if isinstance(data, (bytes, bytearray)) else 'w'
    with open(part, mode) as f:
        f.write(data)
    os.replace(part, path)


def _read_json(path, default=None):
    try:
        with open(path, encoding='utf-8') as f:
            return json.load(f)
    except (OSError, ValueError):
        return default


# ---------------------------------------------------------------- binary .rbxl / .rbxm scanner

_ZSTD_LIB = None
_ZSTD_CHECKED = False


def _zstd_decompress(data, max_size=None):
    global _ZSTD_LIB, _ZSTD_CHECKED
    if not _ZSTD_CHECKED:
        _ZSTD_CHECKED = True
        name = ctypes.util.find_library('zstd') or 'libzstd.so.1'
        try:
            lib = ctypes.CDLL(name)
            lib.ZSTD_getFrameContentSize.argtypes = [ctypes.c_void_p, ctypes.c_size_t]
            lib.ZSTD_getFrameContentSize.restype = ctypes.c_ulonglong
            lib.ZSTD_decompress.argtypes = [ctypes.c_void_p, ctypes.c_size_t, ctypes.c_void_p, ctypes.c_size_t]
            lib.ZSTD_decompress.restype = ctypes.c_size_t
            lib.ZSTD_isError.argtypes = [ctypes.c_size_t]
            lib.ZSTD_isError.restype = ctypes.c_uint
            _ZSTD_LIB = lib
        except OSError:
            _ZSTD_LIB = None
    if _ZSTD_LIB is not None:
        sz = max_size or _ZSTD_LIB.ZSTD_getFrameContentSize(data, len(data))
        if sz and sz < 128 * 1024 * 1024:
            buf = ctypes.create_string_buffer(int(sz))
            got = _ZSTD_LIB.ZSTD_decompress(buf, int(sz), data, len(data))
            if not _ZSTD_LIB.ZSTD_isError(got):
                return buf.raw[:got]
    zstd_bin = shutil.which('zstd')
    if zstd_bin:
        p = subprocess.run([zstd_bin, '-d', '--stdout'], input=data, capture_output=True, timeout=30)
        if p.returncode == 0:
            return p.stdout
    return None


def lz4_decompress(src, out_len=0):
    """Decompress a raw LZ4 block (used by Roblox binary .rbxl / .rbxm chunks)."""
    out = bytearray()
    i, n = 0, len(src)
    while i < n:
        token = src[i]
        i += 1
        lit = token >> 4
        if lit == 15:
            while i < n:
                b = src[i]
                i += 1
                lit += b
                if b != 255:
                    break
        if lit:
            out.extend(src[i:i + lit])
            i += lit
        if i >= n:
            break
        if i + 2 > n:
            break
        offset = src[i] | (src[i + 1] << 8)
        i += 2
        if offset == 0 or offset > len(out):
            break
        mlen = (token & 0x0F) + 4
        if (token & 0x0F) == 15:
            while i < n:
                b = src[i]
                i += 1
                mlen += b
                if b != 255:
                    break
        pos = len(out) - offset
        if offset >= mlen:
            out.extend(out[pos:pos + mlen])
        else:
            for _ in range(mlen):
                out.append(out[pos])
                pos += 1
        if out_len and len(out) >= out_len:
            break
    return bytes(out[:out_len] if out_len else out)


_ASSET_RE = re.compile(
    rb'(?:rbxassetid://|'
    rb'roblox\.com/asset/\?(?:[^"\'<>\s&]*&)*id=|'
    rb'assetdelivery\.roblox\.com/v\d+/asset/\?(?:[^"\'<>\s&]*&)*id=|'
    rb'assetdelivery\.roblox\.com/v\d+/assetId/)(\d{4,18})'
)


def extract_asset_ids(data):
    """Return sorted unique Roblox asset IDs referenced inside binary/XML RBXL/RBXM or Font JSON bytes."""
    if not data:
        return []
    blobs = [data]
    if data.startswith(b'<roblox!\x89\xff\r\n\x1a\n') and len(data) >= 32:
        pos = 32
        total = len(data)
        while pos + 16 <= total:
            ctype = data[pos:pos + 4]
            clen, ulen, _ = struct.unpack_from('<III', data, pos + 4)
            pos += 16
            if ctype == b'END\x00':
                break
            if clen == 0:
                if pos + ulen > total:
                    break
                blobs.append(data[pos:pos + ulen])
                pos += ulen
            else:
                if pos + clen > total:
                    break
                comp = data[pos:pos + clen]
                pos += clen
                if comp.startswith(b'\x28\xb5\x2f\xfd'):
                    dec = _zstd_decompress(comp, ulen)
                    if dec:
                        blobs.append(dec)
                else:
                    try:
                        blobs.append(lz4_decompress(comp, ulen))
                    except Exception:
                        pass
    ids = set()
    for blob in blobs:
        for m in _ASSET_RE.findall(blob):
            ids.add(int(m))
    return sorted(ids)


def local_place_paths():
    """All local .rbxl / .rbxlx files in Documents/Places and /root/imports."""
    seen, out = set(), []
    for folder in (PLACES_DIR, IMPORTS_DIR):
        try:
            entries = sorted(os.listdir(folder))
        except OSError:
            continue
        for name in entries:
            if name.lower().endswith(('.rbxl', '.rbxlx')):
                full = os.path.join(folder, name)
                key = os.path.normcase(os.path.abspath(full))
                if key not in seen and os.path.isfile(full):
                    seen.add(key)
                    out.append(full)
    return out


# ---------------------------------------------------------------- Studio & asset cache

def _studio_running():
    for pid in os.listdir('/proc'):
        if not pid.isdigit():
            continue
        try:
            cmd = open(f'/proc/{pid}/cmdline', 'rb').read()
            if b'RobloxStudioBeta' in cmd:
                return True
        except OSError:
            pass
    return False


def pin_rbx_storage(roblox_root=None):
    """Extend expired/short TTLs in Studio's rbx-storage.db while Studio is stopped so
    previously fetched category=11 CDN pointers keep resolving to cached category=10 blobs."""
    root = roblox_root or ROBLOX_ROOT
    db = os.path.join(root, 'rbx-storage.db')
    if not os.path.isfile(db) or _studio_running():
        return {'pinned': 0, 'skipped': True}
    target_ttl = int(time.time()) + 10 * 365 * 86400
    try:
        con = sqlite3.connect(db, timeout=5)
        try:
            cur = con.execute(
                'UPDATE files SET ttl = ? WHERE ttl > 0 AND ttl < ?',
                (target_ttl, target_ttl),
            )
            pinned = cur.rowcount if cur.rowcount >= 0 else 0
            con.commit()
            return {'pinned': pinned, 'skipped': False}
        finally:
            con.close()
    except sqlite3.Error as e:
        return {'pinned': 0, 'skipped': True, 'error': str(e)}


def _asset_bin_path(asset_id):
    return os.path.join(_assets_dir(), f'{int(asset_id)}.bin')


def _asset_meta_path(asset_id):
    return os.path.join(_assets_dir(), f'{int(asset_id)}.json')


def is_asset_cached(asset_id):
    return os.path.isfile(_asset_bin_path(asset_id)) and os.path.isfile(_asset_meta_path(asset_id))


def _load_places_module():
    scripts_dir = os.path.dirname(os.path.abspath(__file__))
    if scripts_dir not in sys.path:
        sys.path.insert(0, scripts_dir)
    import places
    return places


def _cookie_and_user():
    try:
        places = _load_places_module()
        uid, cookie = places.account()
        if cookie == OFFLINE_COOKIE or uid == OFFLINE_UID:
            return None, None
        return uid, cookie
    except Exception:
        return None, None


def _http_request(url, method='GET', body=None, headers=None, timeout=25):
    hdrs = {'User-Agent': 'RobloxStudio/StudioDroid', 'Accept-Encoding': 'gzip'}
    if headers:
        hdrs.update(headers)
    req = urllib.request.Request(url, data=body, headers=hdrs, method=method)
    with urllib.request.urlopen(req, timeout=timeout) as resp:
        raw = resp.read()
        enc = (resp.headers.get('Content-Encoding') or '').lower()
        if enc == 'gzip' and raw[:2] == b'\x1f\x8b':
            raw = gzip.decompress(raw)
        elif enc == 'deflate':
            raw = zlib.decompress(raw)
        elif enc == 'zstd' or raw[:4] == b'\x28\xb5\x2f\xfd':
            dec = _zstd_decompress(raw)
            if dec is not None:
                raw = dec
        ct = resp.headers.get('Content-Type') or 'application/octet-stream'
        return resp.status, ct, raw


def cache_startup_metadata(cookie=None, uid=None):
    """Cache OIDC discovery metadata and active user info while online."""
    os.makedirs(_meta_dir(), exist_ok=True)
    saved = []
    try:
        _, _, raw = _http_request('https://apis.roblox.com/oauth/.well-known/openid-configuration', timeout=10)
        doc = json.loads(raw)
        if isinstance(doc, dict) and 'token_endpoint' in doc:
            _atomic_write(os.path.join(_meta_dir(), 'openid.json'), json.dumps(doc))
            saved.append('openid')
    except Exception:
        pass
    if cookie:
        try:
            _, _, raw = _http_request(
                'https://users.roblox.com/v1/users/authenticated',
                headers={'Cookie': '.ROBLOSECURITY=' + cookie, 'Accept': 'application/json'},
                timeout=10,
            )
            me = json.loads(raw)
            if isinstance(me, dict) and me.get('id'):
                _atomic_write(os.path.join(_meta_dir(), 'user.json'), json.dumps(me))
                saved.append('user')
        except Exception:
            pass
    elif uid:
        # Preserve username from LoggedInUsersStore if available.
        try:
            places = _load_places_module()
            for acc in places.accounts().get('accounts', []):
                if acc.get('id') == uid:
                    _atomic_write(os.path.join(_meta_dir(), 'user.json'), json.dumps({
                        'id': uid, 'name': acc.get('name') or OFFLINE_NAME,
                        'displayName': acc.get('name') or OFFLINE_NAME,
                    }))
                    saved.append('user')
                    break
        except Exception:
            pass
    return saved


def _fetch_batch_locations(asset_ids, cookie=None):
    """Ask assetdelivery.roblox.com/v1/assets/batch for CDN download locations."""
    payload = [{'assetId': int(aid), 'requestId': str(aid)} for aid in asset_ids]
    headers = {
        'Content-Type': 'application/json',
        'Accept': 'application/json',
        'Roblox-Browser-Asset-Request': 'false',
    }
    if cookie:
        headers['Cookie'] = '.ROBLOSECURITY=' + cookie
    _, _, raw = _http_request(
        'https://assetdelivery.roblox.com/v1/assets/batch',
        method='POST',
        body=json.dumps(payload).encode('utf-8'),
        headers=headers,
        timeout=25,
    )
    items = json.loads(raw)
    return items if isinstance(items, list) else []


def _download_one_asset(aid, item, cookie=None):
    """Download and persist one asset; returns (aid, ok, nested_ids, nbytes)."""
    location = item.get('location') if isinstance(item, dict) else None
    asset_type_id = item.get('assetTypeId', 0) if isinstance(item, dict) else 0
    metadatas = item.get('assetMetadatas') if isinstance(item, dict) else None
    is_archived = bool(item.get('isArchived', False)) if isinstance(item, dict) else False
    try:
        if location:
            _, ct, data = _http_request(location, timeout=30)
        else:
            headers = {'Accept': 'application/octet-stream'}
            if cookie:
                headers['Cookie'] = '.ROBLOSECURITY=' + cookie
            _, ct, data = _http_request(
                f'https://assetdelivery.roblox.com/v1/asset/?id={int(aid)}',
                headers=headers,
                timeout=30,
            )
    except Exception:
        return aid, False, [], 0
    if not data:
        return aid, False, [], 0
    meta = {
        'id': int(aid),
        'assetTypeId': int(asset_type_id or 0),
        'contentType': ct,
        'size': len(data),
        'sha256': hashlib.sha256(data).hexdigest(),
        'isArchived': is_archived,
        'assetMetadatas': metadatas or [],
        'cachedAt': int(time.time()),
    }
    _atomic_write(_asset_bin_path(aid), data)
    _atomic_write(_asset_meta_path(aid), json.dumps(meta))
    nested = []
    head = data[:16]
    if head.startswith(b'<roblox') or head.lstrip().startswith(b'{'):
        nested = extract_asset_ids(data)
    return aid, True, nested, len(data)


def cache_asset_ids(asset_ids, cookie=None, max_depth=3, workers=6):
    """Download and cache ASSET_IDS (and nested assets in RBXM/Decal/Font payloads)."""
    os.makedirs(_assets_dir(), exist_ok=True)
    seen = set()
    frontier = [int(a) for a in sorted(set(asset_ids)) if int(a) > 0]
    downloaded = 0
    already = 0
    failed = 0
    new_bytes = 0

    for _depth in range(max_depth):
        to_fetch = []
        next_frontier = set()
        for aid in frontier:
            if aid in seen:
                continue
            seen.add(aid)
            if is_asset_cached(aid):
                already += 1
                # Still inspect cached XML/RBXM/Font payloads in case nested children are missing.
                # Peek only the first 16 bytes first so large binary textures/audio/meshes are never read into RAM.
                try:
                    with open(_asset_bin_path(aid), 'rb') as f:
                        head = f.read(16)
                        if head.startswith(b'<roblox') or head.lstrip().startswith(b'{'):
                            raw = head + f.read()
                            for cid in extract_asset_ids(raw):
                                if cid not in seen:
                                    next_frontier.add(cid)
                except OSError:
                    pass
            else:
                to_fetch.append(aid)
        if not to_fetch:
            frontier = sorted(next_frontier)
            if not frontier:
                break
            continue

        resolved = {}
        for i in range(0, len(to_fetch), 50):
            batch = to_fetch[i:i + 50]
            try:
                for item in _fetch_batch_locations(batch, cookie=cookie):
                    rid = item.get('requestId')
                    if rid and str(rid).isdigit():
                        resolved[int(rid)] = item
            except Exception:
                # Fallback per-asset GET if batch call fails.
                pass

        with concurrent.futures.ThreadPoolExecutor(max_workers=workers) as pool:
            futs = [pool.submit(_download_one_asset, aid, resolved.get(aid), cookie) for aid in to_fetch]
            for fut in concurrent.futures.as_completed(futs):
                aid, ok, nested, nbytes = fut.result()
                if ok:
                    downloaded += 1
                    new_bytes += nbytes
                    for cid in nested:
                        if cid not in seen:
                            next_frontier.add(cid)
                else:
                    failed += 1
        frontier = sorted(next_frontier)
        if not frontier:
            break

    return {
        'total': len(seen),
        'downloaded': downloaded,
        'alreadyCached': already,
        'failed': failed,
        'newBytes': new_bytes,
    }


def cache_files(paths=None, include_metadata=True, pin=True):
    """Scan local .rbxl/.rbxlx files (or PATHS) and cache all referenced assets for offline use."""
    uid, cookie = _cookie_and_user()
    if include_metadata:
        cache_startup_metadata(cookie=cookie, uid=uid)
    targets = [p for p in (paths if paths else local_place_paths()) if os.path.isfile(p)]
    all_ids = set()
    for p in targets:
        try:
            with open(p, 'rb') as f:
                all_ids.update(extract_asset_ids(f.read()))
        except OSError:
            continue
    res = cache_asset_ids(all_ids, cookie=cookie)
    res['files'] = len(targets)
    if pin:
        res['rbxStorage'] = pin_rbx_storage()
    res['status'] = status()
    return res


def save_template_cache(place_id, data, name=None):
    """Persist a downloaded template .rbxl so it can be used offline later."""
    os.makedirs(_templates_dir(), exist_ok=True)
    path = os.path.join(_templates_dir(), f'{int(place_id)}.rbxl')
    _atomic_write(path, data)
    # Also remember it in templates index if not yet listed.
    idx_path = os.path.join(_templates_dir(), 'index.json')
    items = _read_json(idx_path, [])
    if not isinstance(items, list):
        items = []
    if not any(t.get('placeId') == int(place_id) for t in items if isinstance(t, dict)):
        items.append({'name': name or f'Template {place_id}', 'placeId': int(place_id), 'universeId': 0, 'type': 'Local'})
        _atomic_write(idx_path, json.dumps(items))
    return path


def save_template_catalog(items):
    """Save the online template list metadata so cached templates keep their names/icons offline."""
    if not isinstance(items, list):
        return
    os.makedirs(_templates_dir(), exist_ok=True)
    _atomic_write(os.path.join(_templates_dir(), 'index.json'), json.dumps(items))


def cached_template_path(place_id):
    p = os.path.join(_templates_dir(), f'{int(place_id)}.rbxl')
    return p if os.path.isfile(p) else None


def cached_templates():
    """Templates that have a downloaded .rbxl on disk and can be created offline."""
    tdir = _templates_dir()
    if not os.path.isdir(tdir):
        return []
    index = _read_json(os.path.join(tdir, 'index.json'), [])
    by_place = {}
    if isinstance(index, list):
        for item in index:
            if isinstance(item, dict) and item.get('placeId'):
                by_place[int(item['placeId'])] = item
    out = []
    for name in sorted(os.listdir(tdir)):
        if not name.endswith('.rbxl'):
            continue
        stem = name[:-5]
        if not stem.isdigit():
            continue
        pid = int(stem)
        entry = dict(by_place.get(pid) or {'name': f'Template {pid}', 'placeId': pid, 'universeId': 0, 'type': 'Cached'})
        entry['cached'] = True
        out.append(entry)
    return out


def status():
    """Return summary counts and bytes of the offline cache."""
    assets_count = 0
    assets_bytes = 0
    adir = _assets_dir()
    if os.path.isdir(adir):
        for name in os.listdir(adir):
            if name.endswith('.bin'):
                assets_count += 1
                try:
                    assets_bytes += os.path.getsize(os.path.join(adir, name))
                except OSError:
                    pass
    templates_count = 0
    templates_bytes = 0
    tdir = _templates_dir()
    if os.path.isdir(tdir):
        for name in os.listdir(tdir):
            if name.endswith('.rbxl'):
                templates_count += 1
                try:
                    templates_bytes += os.path.getsize(os.path.join(tdir, name))
                except OSError:
                    pass
    rbx_bytes = 0
    rbx_db = os.path.join(ROBLOX_ROOT, 'rbx-storage.db')
    if os.path.isfile(rbx_db):
        try:
            rbx_bytes += os.path.getsize(rbx_db)
        except OSError:
            pass
    rbx_dir = os.path.join(ROBLOX_ROOT, 'rbx-storage')
    if os.path.isdir(rbx_dir):
        for root, _, files in os.walk(rbx_dir):
            for fn in files:
                try:
                    rbx_bytes += os.path.getsize(os.path.join(root, fn))
                except OSError:
                    pass
    return {
        'offline': is_offline(),
        'localFiles': len(local_place_paths()),
        'assets': assets_count,
        'assetsBytes': assets_bytes,
        'templates': templates_count,
        'templatesBytes': templates_bytes,
        'studioCacheBytes': rbx_bytes,
        'totalBytes': assets_bytes + templates_bytes + rbx_bytes,
    }


def clear_cache():
    """Remove downloaded offline assets and templates (never deletes local places or Studio's prefix)."""
    removed = 0
    for sub in (_assets_dir(), _templates_dir()):
        if os.path.isdir(sub):
            for root, _, files in os.walk(sub):
                removed += len(files)
            shutil.rmtree(sub, ignore_errors=True)
    return {'ok': True, 'removed': removed, 'status': status()}


# ---------------------------------------------------------------- CA & cacert.pem management

def ensure_ca():
    """Generate a per-device local root CA for the loopback offline proxy (once)."""
    cdir = _ca_dir()
    os.makedirs(cdir, exist_ok=True)
    os.chmod(cdir, 0o700)
    key = os.path.join(cdir, 'ca.key')
    crt = os.path.join(cdir, 'ca.crt')
    if os.path.isfile(key) and os.path.isfile(crt):
        return key, crt
    subprocess.check_call([
        'openssl', 'req', '-x509', '-newkey', 'rsa:2048', '-nodes',
        '-keyout', key, '-out', crt, '-days', '3650',
        '-subj', '/CN=StudioDroid Offline Local CA',
        '-addext', 'basicConstraints=critical,CA:TRUE',
        '-addext', 'keyUsage=critical,keyCertSign,cRLSign',
    ], stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
    os.chmod(key, 0o600)
    return key, crt


def _strip_ca_block(data):
    start = data.find(CA_BEGIN)
    if start < 0:
        return data
    end = data.find(CA_END, start)
    if end < 0:
        return data[:start]
    return data[:start] + data[end + len(CA_END):]


def install_ca(version_dir):
    """Append the local offline CA block to Studio's ssl/cacert.pem (idempotent)."""
    cacert = os.path.join(version_dir, 'ssl', 'cacert.pem')
    if not os.path.isfile(cacert):
        return False
    _, crt = ensure_ca()
    with open(cacert, 'rb') as f:
        base = _strip_ca_block(f.read())
    with open(crt, 'rb') as f:
        ca_pem = f.read().strip() + b'\n'
    _atomic_write(cacert, base.rstrip(b'\n') + b'\n' + CA_BEGIN + ca_pem + CA_END)
    return True


def remove_ca(version_dir):
    """Remove the local offline CA block from Studio's ssl/cacert.pem."""
    cacert = os.path.join(version_dir, 'ssl', 'cacert.pem')
    if not os.path.isfile(cacert):
        return False
    with open(cacert, 'rb') as f:
        orig = f.read()
    cleaned = _strip_ca_block(orig)
    if cleaned != orig:
        _atomic_write(cacert, cleaned)
        return True
    return False


# ---------------------------------------------------------------- temporary offline credentials

def _user_reg_path():
    return os.path.join(PREFIX, 'user.reg')


def _reg_hex(data):
    return 'hex:' + ','.join(f'{b:02x}' for b in data)


def _reg_section_pattern(name):
    return re.compile(r'^\[' + re.escape(name) + r'\][^\n]*\n(?:(?!\[).*\n)*', re.M)


def _set_reg_credential(text, key, target, secret_bytes):
    """Insert or replace one Wine Credential Manager Generic entry in user.reg text."""
    places = _load_places_module()
    blob = places.rc4(key, secret_bytes)
    stamp = (int(time.time() * 10_000_000) + 116444736000000000).to_bytes(8, 'little')
    sec = f'Software\\\\Wine\\\\Credential Manager\\\\Generic: {target}'
    escaped_target = target.replace('\\', '\\\\').replace('"', '\\"')
    block = (
        f'[{sec}] {int(time.time())}\n'
        f'@="{escaped_target}"\n'
        '"Flags"=dword:00000000\n'
        f'"LastWritten"={_reg_hex(stamp)}\n'
        f'"Password"={_reg_hex(blob)}\n'
        '"Persist"=dword:00000002\n'
        '"Type"=dword:00000001\n\n'
    )
    pat = _reg_section_pattern(sec)
    if pat.search(text):
        return pat.sub(lambda _: block, text, count=1)
    return text.rstrip('\n') + '\n\n' + block


def _remove_reg_credential(text, target):
    sec = f'Software\\\\Wine\\\\Credential Manager\\\\Generic: {target}'
    pat = _reg_section_pattern(sec)
    return pat.sub('', text)


def _ensure_cred_key(text):
    places = _load_places_module()
    key = places.hexvalue(places.section(text, places.CREDENTIALS), 'EncryptionKey')
    if key:
        return text, key
    key = os.urandom(16)
    sec = 'Software\\\\Wine\\\\Credential Manager'
    block = f'[{sec}] {int(time.time())}\n"EncryptionKey"={_reg_hex(key)}\n\n'
    pat = _reg_section_pattern(sec)
    if pat.search(text):
        text = pat.sub(lambda m: m.group(0).rstrip('\n') + f'\n"EncryptionKey"={_reg_hex(key)}\n\n', text, count=1)
    else:
        text = text.rstrip('\n') + '\n\n' + block
    return text, key


def prepare_offline_credentials():
    """Isolate Offline Studio onto synthetic OFFLINE_UID (999999999) in user.reg so
    LoginController enters User scope offline without ever reading, rotating, or
    overwriting a signed-in user's real cookies, refresh tokens, or access tokens.
    Records the prior active userid in offline-cred.json so cleanup restores it."""
    reg_path = _user_reg_path()
    if not os.path.isfile(reg_path):
        return {'mode': 'no-reg'}
    places = _load_places_module()

    # Wait briefly if wineserver is still shutting down; never edit user.reg while owned.
    for _ in range(30):
        if not places.wineserver_running():
            break
        time.sleep(0.1)
    if places.wineserver_running():
        return {'mode': 'wineserver-busy'}

    # Re-read fresh user.reg now that wineserver is idle.
    text = places.registry()
    text, key = _ensure_cred_key(text)

    # Preserve the real active userid (never overwrite a saved real uid with OFFLINE_UID).
    marker = _read_json(_cred_marker(), None)
    if marker is None:
        prev_uid = places.active_user(text)
        if prev_uid == OFFLINE_UID:
            prev_uid = None
        marker = {'previousActiveUid': prev_uid, 'addedTargets': []}

    target_uid = OFFLINE_UID
    added = list(marker.get('addedTargets') or [])

    userid_target = 'https://www.roblox.com:RobloxStudioAuthuserid'
    text = _set_reg_credential(text, key, userid_target, str(target_uid).encode('ascii'))
    if userid_target not in added:
        added.append(userid_target)

    cookie_target = f'https://www.roblox.com:RobloxStudioAuth.ROBLOSECURITY{target_uid}'
    text = _set_reg_credential(text, key, cookie_target, OFFLINE_COOKIE.encode('utf-8'))
    if cookie_target not in added:
        added.append(cookie_target)

    refresh_uid_target = f'https://www.roblox.com:RobloxStudioAuthoauth2RefreshToken{target_uid}'
    text = _set_reg_credential(text, key, refresh_uid_target, OFFLINE_REFRESH.encode('utf-8'))
    if refresh_uid_target not in added:
        added.append(refresh_uid_target)

    # Only seed the unsuffixed refresh-token key if absent (never touch a real user's key).
    unsuffixed = 'https://www.roblox.com:RobloxStudioAuthoauth2RefreshToken'
    if not _reg_section_pattern(f'Software\\\\Wine\\\\Credential Manager\\\\Generic: {unsuffixed}').search(text):
        text = _set_reg_credential(text, key, unsuffixed, OFFLINE_REFRESH.encode('utf-8'))
        if unsuffixed not in added:
            added.append(unsuffixed)

    marker['addedTargets'] = added
    marker['uid'] = target_uid
    _atomic_write(reg_path, text.encode('utf-8'))
    _atomic_write(_cred_marker(), json.dumps(marker))
    return {'mode': 'seeded', 'uid': target_uid, 'previousActiveUid': marker.get('previousActiveUid'), 'added': added}


def _strip_offline_uid_sections(text):
    """Remove every Wine Credential Manager section belonging to synthetic OFFLINE_UID
    (including accessToken/expiresAtSecSinceEpoch keys Studio writes itself during an offline run)."""
    pat = re.compile(
        r'^\[Software\\\\Wine\\\\Credential Manager\\\\Generic: [^\]]*'
        + str(OFFLINE_UID)
        + r'\]'
        + r'[^\n]*\n(?:(?!\[).*\n)*',
        re.M,
    )
    return pat.sub('', text)


def cleanup_offline_credentials():
    """Remove all synthetic OFFLINE_UID credentials from user.reg and restore the real active userid."""
    marker = _read_json(_cred_marker(), None)
    reg_path = _user_reg_path()
    if not os.path.isfile(reg_path):
        if marker:
            try:
                os.unlink(_cred_marker())
            except OSError:
                pass
        return {'cleaned': False}
    places = _load_places_module()
    initial = places.registry()
    has_leftover = str(OFFLINE_UID) in initial or places.active_user(initial) == OFFLINE_UID
    if not marker and not has_leftover:
        return {'cleaned': False}

    for _ in range(30):
        if not places.wineserver_running():
            break
        time.sleep(0.1)
    if places.wineserver_running():
        return {'cleaned': False, 'reason': 'wineserver-busy'}

    text = places.registry()
    key = places.hexvalue(places.section(text, places.CREDENTIALS), 'EncryptionKey')
    if marker:
        for target in marker.get('addedTargets') or []:
            text = _remove_reg_credential(text, target)
    text = _strip_offline_uid_sections(text)

    # Restore prior real active userid (or delete userid if none was active before offline mode).
    prev_uid = marker.get('previousActiveUid') if marker else None
    if prev_uid is not None and prev_uid != OFFLINE_UID and key:
        text = _set_reg_credential(
            text, key, 'https://www.roblox.com:RobloxStudioAuthuserid', str(int(prev_uid)).encode('ascii')
        )
    elif places.active_user(text) == OFFLINE_UID:
        text = _remove_reg_credential(text, 'https://www.roblox.com:RobloxStudioAuthuserid')

    _atomic_write(reg_path, text.encode('utf-8'))
    if marker:
        try:
            os.unlink(_cred_marker())
        except OSError:
            pass
    return {'cleaned': True, 'restoredUid': prev_uid}


# ---------------------------------------------------------------- loopback offline HTTPS proxy

def _b64url(data):
    return base64.urlsafe_b64encode(data).rstrip(b'=').decode('ascii')


def _fake_jwt(claims):
    header = _b64url(json.dumps({'alg': 'ES256', 'typ': 'JWT'}).encode('utf-8'))
    payload = _b64url(json.dumps(claims).encode('utf-8'))
    sig = _b64url(hashlib.sha256((header + '.' + payload).encode('utf-8')).digest())
    return f'{header}.{payload}.{sig}'


def _offline_user_profile():
    """Offline Studio always runs under synthetic OFFLINE_UID so real signed-in account
    tokens in Wine's Credential Manager are never read or overwritten."""
    return {'id': OFFLINE_UID, 'name': OFFLINE_NAME, 'displayName': OFFLINE_NAME}


def _rbx_storage_lookup_hash(md5_hex):
    """Fallback lookup of a 32-char CDN hash in Studio's own rbx-storage/ or rbx-storage.db."""
    if not md5_hex or len(md5_hex) != 32:
        return None
    md5_hex = md5_hex.lower()
    # Direct file in rbx-storage/<prefix>/<hash>
    cand = os.path.join(ROBLOX_ROOT, 'rbx-storage', md5_hex[:2], md5_hex)
    if os.path.isfile(cand):
        try:
            raw = open(cand, 'rb').read()
            return _strip_rbxh(raw)
        except OSError:
            pass
    # SQLite blob lookup (read-only)
    db = os.path.join(ROBLOX_ROOT, 'rbx-storage.db')
    if os.path.isfile(db):
        try:
            con = sqlite3.connect(f'file:{db}?mode=ro', uri=True, timeout=2)
            try:
                row = con.execute(
                    'SELECT content FROM files WHERE id = ? AND content IS NOT NULL LIMIT 1',
                    (bytes.fromhex(md5_hex),),
                ).fetchone()
                if row and row[0]:
                    return _strip_rbxh(bytes(row[0]))
            finally:
                con.close()
        except (sqlite3.Error, ValueError):
            pass
    return None


def _strip_rbxh(raw):
    """Strip Roblox's RBXH cache wrapper header if present."""
    if not raw or not raw.startswith(b'RBXH') or len(raw) < 12:
        return raw
    # RBXH header: 4B magic + 4B version + 4B header/url length + url/meta + payload
    # In category=10 blobs, look for payload after the null-padded URL header.
    ver, hlen = struct.unpack_from('<II', raw, 4)
    if 12 + hlen < len(raw):
        body = raw[12 + hlen:]
        # Some RBXH entries have an extra 4B or 8B field before payload; keep raw if unclear.
        return body
    return raw


class OfflineProxy:
    """Loopback-only HTTPS MITM proxy serving cached assets and offline auth/config responses."""

    # The touch bridge and Studio's local service are the only offline upgrades.
    WEBSOCKET_PORTS = frozenset((8791, 13469))

    def __init__(self, cache_dir=None, log_path=None):
        self.cache_dir = cache_dir or CACHE_DIR
        self.log_path = log_path
        self._cert_lock = threading.Lock()
        self._cert_cache = {}
        self._log_lock = threading.Lock()
        self._ca_key, self._ca_crt = ensure_ca()
        self._hosts_dir = os.path.join(_ca_dir(), 'hosts')
        os.makedirs(self._hosts_dir, exist_ok=True)
        self._profile = _offline_user_profile()
        self._openid = _read_json(os.path.join(_meta_dir(), 'openid.json'), DEFAULT_OPENID) or DEFAULT_OPENID

    def _log(self, msg):
        if not self.log_path:
            return
        with self._log_lock:
            try:
                with open(self.log_path, 'a', encoding='utf-8') as f:
                    f.write(msg + '\n')
            except OSError:
                pass

    def _host_ctx(self, host):
        with self._cert_lock:
            ctx = self._cert_cache.get(host)
            if ctx is not None:
                return ctx
            safe = re.sub(r'[^A-Za-z0-9._-]', '_', host)
            key = os.path.join(self._hosts_dir, f'{safe}.key')
            crt = os.path.join(self._hosts_dir, f'{safe}.crt')
            if not (os.path.isfile(key) and os.path.isfile(crt)):
                csr = os.path.join(self._hosts_dir, f'{safe}.csr')
                ext = os.path.join(self._hosts_dir, f'{safe}.ext')
                with open(ext, 'w', encoding='utf-8') as f:
                    f.write(
                        f'subjectAltName=DNS:{host}\n'
                        'basicConstraints=CA:FALSE\n'
                        'keyUsage=digitalSignature,keyEncipherment\n'
                        'extendedKeyUsage=serverAuth\n'
                    )
                subprocess.check_call([
                    'openssl', 'req', '-newkey', 'rsa:2048', '-nodes',
                    '-keyout', key, '-out', csr, '-subj', f'/CN={host}',
                ], stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
                subprocess.check_call([
                    'openssl', 'x509', '-req', '-in', csr,
                    '-CA', self._ca_crt, '-CAkey', self._ca_key, '-CAcreateserial',
                    '-out', crt, '-days', '825', '-extfile', ext,
                ], stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
                for tmp in (csr, ext):
                    try:
                        os.unlink(tmp)
                    except OSError:
                        pass
            ctx = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
            ctx.load_cert_chain(crt, key)
            self._cert_cache[host] = ctx
            return ctx

    def _json_resp(self, obj, status=200, reason='OK'):
        body = json.dumps(obj).encode('utf-8')
        return status, reason, [('Content-Type', 'application/json; charset=utf-8')], body

    def _asset_batch(self, body, headers=None, v2=False):
        raw = self._decode_req_body(body, headers)
        try:
            reqs = json.loads(raw or b'[]')
        except ValueError:
            reqs = []
        if not isinstance(reqs, list):
            reqs = []
        out = []
        for idx, item in enumerate(reqs):
            if not isinstance(item, dict):
                continue
            rid = str(item.get('requestId', idx))
            aid = item.get('assetId') if item.get('assetId') is not None else item.get('id')
            if aid is None:
                continue
            try:
                aid = int(aid)
            except (TypeError, ValueError):
                continue
            if is_asset_cached(aid):
                meta = _read_json(_asset_meta_path(aid), {}) or {}
                loc = f'https://offline-cache.rbxcdn.com/asset/{aid}'
                if v2:
                    entry = {
                        'locations': [{'assetFormat': 'source', 'location': loc}],
                        'requestId': rid,
                        'isArchived': bool(meta.get('isArchived', False)),
                        'assetTypeId': int(meta.get('assetTypeId', 0)),
                        'assetMetadatas': meta.get('assetMetadatas') or [],
                    }
                else:
                    entry = {
                        'location': loc,
                        'requestId': rid,
                        'isArchived': bool(meta.get('isArchived', False)),
                        'assetTypeId': int(meta.get('assetTypeId', 0)),
                        'assetMetadatas': meta.get('assetMetadatas') or [],
                        'isRecordable': True,
                    }
                out.append(entry)
            else:
                out.append({
                    'errors': [{'code': 404, 'message': 'Asset not cached for offline mode'}],
                    'requestId': rid,
                })
        return self._json_resp(out)

    @staticmethod
    def _decode_req_body(body, headers):
        if not body:
            return b''
        enc = ''
        for k, v in (headers or ()):
            if k.lower() == 'content-encoding':
                enc = v.lower().strip()
                break
        try:
            if enc == 'gzip' or body[:2] == b'\x1f\x8b':
                return gzip.decompress(body)
            if enc == 'deflate':
                return zlib.decompress(body)
            if enc == 'zstd' or body[:4] == b'\x28\xb5\x2f\xfd':
                dec = _zstd_decompress(body)
                if dec is not None:
                    return dec
        except Exception:
            pass
        return body

    @staticmethod
    def _forward_loopback(method, port, target, headers, body):
        """Pass localhost/127.0.0.1 HTTP traffic (StudioDroidTouch -> fill.py on 8791, etc.) straight through."""
        req_headers = {}
        for k, v in (headers or ()):
            if k.lower() in ('proxy-connection', 'connection', 'transfer-encoding', 'content-length'):
                continue
            req_headers[k] = v
        if body:
            req_headers['Content-Length'] = str(len(body))
        conn = http.client.HTTPConnection('127.0.0.1', int(port or 80), timeout=10)
        try:
            conn.request(method, target, body=body if body else None, headers=req_headers)
            resp = conn.getresponse()
            data = resp.read()
            rh = [(k, v) for k, v in resp.getheaders()
                  if k.lower() not in ('transfer-encoding', 'connection', 'keep-alive')]
            return resp.status, resp.reason, rh, data
        except Exception:
            return 502, 'Bad Gateway', [], b''
        finally:
            conn.close()

    def _relay_websocket(self, client, method, path, headers, body, port):
        """Bridge a loopback WebSocket upgrade (StudioDroidTouch -> fill.py /ws, Studio -> localhost:13469) as a
        raw TCP tunnel. The HTTP-only forwarder cannot stream the 101 handshake and frames."""
        try:
            upstream = socket.create_connection(('127.0.0.1', int(port or 80)), timeout=10)
        except OSError:
            self._send_http(client, 502, 'Bad Gateway', [], b'', close=True)
            return
        # select handles idle connections. Bound writes to a stalled peer.
        upstream.settimeout(10)
        try:
            lines = [f'{method} {path} HTTP/1.1'.encode('latin1')]
            has_host = False
            for k, v in headers or ():
                if k.lower() == 'proxy-connection':
                    continue
                if k.lower() == 'host':
                    has_host = True
                lines.append(f'{k}: {v}'.encode('latin1'))
            if not has_host:
                lines.append(f'Host: 127.0.0.1:{int(port or 80)}'.encode('latin1'))
            upstream.sendall(b'\r\n'.join(lines) + b'\r\n\r\n' + (body or b''))
            while True:
                readable, _, _ = select.select([client, upstream], [], [])
                for sock in readable:
                    data = sock.recv(65536)
                    if not data:
                        return
                    (upstream if sock is client else client).sendall(data)
        finally:
            upstream.close()

    def _serve_cached_asset(self, aid):
        if not is_asset_cached(aid):
            return 404, 'Not Found', [('Content-Type', 'text/plain')], b'Not cached offline'
        meta = _read_json(_asset_meta_path(aid), {}) or {}
        ct = meta.get('contentType') or 'application/octet-stream'
        try:
            with open(_asset_bin_path(aid), 'rb') as f:
                data = f.read()
        except OSError:
            return 404, 'Not Found', [('Content-Type', 'text/plain')], b'Missing asset file'
        return 200, 'OK', [('Content-Type', ct), ('Cache-Control', 'public, max-age=31536000')], data

    def dispatch(self, method, host, target, headers, body, port=443):
        """Return (status, reason, resp_headers, resp_body) locally without touching the network."""
        parsed = urllib.parse.urlsplit(target)
        path = parsed.path or '/'
        qs = urllib.parse.parse_qs(parsed.query)
        host_l = (host or '').lower()
        p = self._profile
        uid = p['id']
        now = int(time.time())

        # 0. Local loopback helpers (e.g. StudioDroidTouch -> fill.py on 127.0.0.1:8791)
        if host_l in ('127.0.0.1', 'localhost'):
            return self._forward_loopback(method, port, target, headers, body)

        # 1. Local cached asset CDN
        if host_l == 'offline-cache.rbxcdn.com' and path.startswith('/asset/'):
            stem = path[len('/asset/'):].strip('/')
            if stem.isdigit():
                return self._serve_cached_asset(int(stem))
            return 404, 'Not Found', [], b''

        # 2. Asset Delivery API (v1/v2 batch & single asset)
        if host_l in ('assetdelivery.roblox.com', 'apis.roblox.com') and (
            '/assets/batch' in path or path.startswith('/asset-delivery-api/')
        ):
            if '/assets/batch' in path:
                return self._asset_batch(body, headers=headers, v2='/v2/' in path)
            m = re.search(r'/assetId/(\d+)', path)
            if m:
                aid = int(m.group(1))
                if is_asset_cached(aid):
                    loc = f'https://offline-cache.rbxcdn.com/asset/{aid}'
                    if '/v2/' in path:
                        return self._json_resp({'locations': [{'assetFormat': 'source', 'location': loc}]})
                    return self._json_resp({'location': loc})
                return 404, 'Not Found', [('Content-Type', 'application/json')], b'{"errors":[{"code":404}]}'

        if host_l in ('assetdelivery.roblox.com', 'www.roblox.com', 'assetgame.roblox.com') and path.rstrip('/') in (
            '/v1/asset', '/asset'
        ):
            ids = qs.get('id') or qs.get('ID') or []
            if ids and ids[0].isdigit():
                return self._serve_cached_asset(int(ids[0]))
            return 404, 'Not Found', [], b''

        # 3. Roblox CDN fallback into Studio's rbx-storage
        if host_l.endswith('.rbxcdn.com') or host_l == 'contentdelivery.roblox.com':
            m = re.search(r'/([0-9a-fA-F]{32})(?:$|/|\?)', path)
            if m:
                blob = _rbx_storage_lookup_hash(m.group(1))
                if blob is not None:
                    return 200, 'OK', [('Content-Type', 'application/octet-stream')], blob
            return 404, 'Not Found', [], b''

        # 4. OAuth2 / LoginController startup endpoints
        if host_l == 'apis.roblox.com' and path == '/oauth/.well-known/openid-configuration':
            return self._json_resp(self._openid)

        if host_l == 'users.roblox.com' and path == '/v1/users/authenticated':
            return self._json_resp({'id': uid, 'name': p['name'], 'displayName': p['displayName']})

        if host_l == 'apis.roblox.com' and path == '/oauth/v1/token':
            form = urllib.parse.parse_qs(body.decode('utf-8', 'replace'))
            # Echo back the exact refresh_token Studio sent so a signed-in user's real token is never overwritten.
            refresh = (form.get('refresh_token') or [OFFLINE_REFRESH])[0]
            claims = {
                'iss': 'https://apis.roblox.com/oauth/',
                'sub': str(uid),
                'aud': 'studio',
                'exp': now + 300,
                'iat': now,
                'name': p['displayName'],
                'nickname': p['displayName'],
                'preferred_username': p['name'],
            }
            tok = _fake_jwt(claims)
            return self._json_resp({
                'access_token': tok,
                'id_token': tok,
                'refresh_token': refresh,
                'token_type': 'Bearer',
                'expires_in': 300,
                'scope': 'openid profile',
            })

        if (host_l == 'apis.roblox.com' and path == '/oauth/v1/token/revoke') or (
            host_l == 'auth.roblox.com' and path == '/v2/logout'
        ):
            return self._json_resp({})

        if host_l == 'apis.roblox.com' and path == '/oauth/v1/userinfo':
            return self._json_resp({
                'sub': str(uid),
                'name': p['displayName'],
                'nickname': p['displayName'],
                'preferred_username': p['name'],
                'profile': f'https://www.roblox.com/users/{uid}/profile',
                'picture': '',
                'created_at': 1577836800,
                'age_bracket': 'Age13OrOver',
                'age_checked': True,
                'verified': False,
                'roles': [],
                'internal_user': False,
            })

        if host_l in ('www.roblox.com', 'assetgame.roblox.com') and path == '/my/settings/json':
            return self._json_resp({
                'UserId': uid,
                'Name': p['name'],
                'DisplayName': p['displayName'],
                'IsAnyBuildersClubMember': False,
                'IsPremium': False,
                'AccountAgeInDays': 365,
                'UserAbove13': True,
            })

        # 5. Studio config / metadata endpoints (instant local replies)
        if host_l == 'clientsettings.roblox.com' and path.startswith('/v2/user-channel'):
            return self._json_resp({'channelName': 'LIVE'})
        if host_l == 'clientsettingscdn.roblox.com' and path.startswith('/v2/ota-version/'):
            return self._json_resp({'version': '', 'clientVersionUpload': ''})
        if host_l == 'apis.roblox.com' and path == '/studio-user-data-api/beta-feature-metadata':
            return self._json_resp({'BetaFeaturesEnrolled': False})
        if host_l == 'apis.roblox.com' and (
            path.startswith('/studio-user-data-api/')
            or path.startswith('/studio-user-settings/')
            or path.startswith('/access-management/')
        ):
            return self._json_resp({'data': []})
        if host_l == 'apis.roblox.com' and path.startswith('/realtime-replay-api/'):
            return self._json_resp({'enabled': False})
        if host_l == 'apis.roblox.com' and path.startswith('/product-experimentation-platform/'):
            return self._json_resp({'layers': {}})

        # 6. Telemetry / metrics / analytics (silently accepted, zero retry delay)
        if host_l in ('ecsv2.roblox.com', 'tracing.roblox.com', 'ephemeralcounters.api.roblox.com') or (
            host_l == 'apis.roblox.com' and (
                path.startswith('/experience-signals-ingest/')
                or path.startswith('/user-heartbeats-api/')
            )
        ):
            return 200, 'OK', [], b''

        # 7. Everything else: fast local offline refusal (no DNS/TCP hang)
        return self._json_resp({'errors': [{'code': 0, 'message': 'Offline mode'}]}, status=503, reason='Offline')

    @staticmethod
    def _read_http(sock, allow_upgrade=False):
        buf = b''
        while b'\r\n\r\n' not in buf:
            chunk = sock.recv(65536)
            if not chunk:
                return None
            buf += chunk
            if len(buf) > 1024 * 1024:
                return None
        head, rest = buf.split(b'\r\n\r\n', 1)
        lines = head.split(b'\r\n')
        parts = lines[0].decode('latin1').split(' ', 2)
        if len(parts) < 3:
            return None
        method, target, _ = parts
        headers = []
        clen = 0
        chunked = False
        for line in lines[1:]:
            if b':' not in line:
                continue
            k, v = line.split(b':', 1)
            ks, vs = k.decode('latin1').strip(), v.decode('latin1').strip()
            headers.append((ks, vs))
            if ks.lower() == 'content-length':
                try:
                    clen = max(0, int(vs))
                except ValueError:
                    clen = 0
            elif ks.lower() == 'transfer-encoding' and 'chunked' in vs.lower():
                chunked = True
        if allow_upgrade and any(k.lower() == 'upgrade' and v.lower() == 'websocket' for k, v in headers):
            # recv can also return the beginning of the upgraded stream. Relay
            # these bytes verbatim, even when there is no HTTP Content-Length.
            return method, target, headers, rest
        if chunked:
            chunks = [rest]
            tail = rest[-16:]
            while b'\r\n0\r\n\r\n' not in tail and not (len(chunks) == 1 and rest.startswith(b'0\r\n\r\n')):
                chunk = sock.recv(65536)
                if not chunk:
                    break
                chunks.append(chunk)
                tail = (tail + chunk)[-16:]
            body = b''.join(chunks)
            out = bytearray()
            pos = 0
            while pos < len(body):
                nl = body.find(b'\r\n', pos)
                if nl < 0:
                    break
                sz = int(body[pos:nl].split(b';')[0], 16)
                pos = nl + 2
                if sz == 0:
                    break
                out += body[pos:pos + sz]
                pos += sz + 2
            body = bytes(out)
        else:
            chunks = [rest]
            got = len(rest)
            while got < clen:
                chunk = sock.recv(min(65536, clen - got))
                if not chunk:
                    break
                chunks.append(chunk)
                got += len(chunk)
            body = b''.join(chunks)[:clen] if clen else b''
        return method, target, headers, body

    @staticmethod
    def _send_http(sock, status, reason, headers, body, close=False):
        lines = [f'HTTP/1.1 {status} {reason}'.encode('latin1')]
        has_len = False
        for k, v in headers:
            if k.lower() == 'content-length':
                has_len = True
            lines.append(f'{k}: {v}'.encode('latin1'))
        if not has_len:
            lines.append(f'Content-Length: {len(body)}'.encode('latin1'))
        lines.append(b'Connection: close' if close else b'Connection: keep-alive')
        sock.sendall(b'\r\n'.join(lines) + b'\r\n\r\n' + body)

    def _handle_client(self, client):
        try:
            client.settimeout(30)
            req = self._read_http(client, allow_upgrade=True)
            if not req:
                return
            method, target, headers, body = req
            if method == 'CONNECT':
                host, _, port_s = target.partition(':')
                port = int(port_s) if port_s.isdigit() else 443
                client.sendall(b'HTTP/1.1 200 Connection Established\r\n\r\n')
                ctx = self._host_ctx(host)
                tls = ctx.wrap_socket(client, server_side=True)
                tls.settimeout(30)
                while True:
                    inner = self._read_http(tls)
                    if not inner:
                        break
                    im, it, ih, ib = inner
                    st, reas, rh, rb = self.dispatch(im, host, it, ih, ib, port=port)
                    self._log(f'{im} https://{host}{it[:120]} -> {st} ({len(rb)}B)')
                    self._send_http(tls, st, reas, rh, rb, close=False)
            else:
                parsed = urllib.parse.urlsplit(target)
                host = parsed.hostname or ''
                port = parsed.port
                if not host:
                    # Origin-form requests (Studio's WebStream client and local Studio helpers): the target is
                    # only "/path"; the host and port are in the Host header.
                    host_hdr = next((v for k, v in headers if k.lower() == 'host'), '')
                    hp = urllib.parse.urlsplit('//' + host_hdr)
                    host = hp.hostname or ''
                    if port is None:
                        port = hp.port
                if port is None:
                    port = 80
                path = (parsed.path or '/') + (('?' + parsed.query) if parsed.query else '')
                upgrade = next((v for k, v in headers if k.lower() == 'upgrade'), '').lower()
                if upgrade == 'websocket':
                    if (method != 'GET' or host.lower() not in ('127.0.0.1', 'localhost')
                            or port not in self.WEBSOCKET_PORTS or (port == 8791 and parsed.path != '/ws')):
                        self._send_http(client, 403, 'Forbidden', [], b'', close=True)
                        return
                    self._log(f'{method} ws://{host}:{port}{path[:120]} -> tunnel')
                    self._relay_websocket(client, method, path, headers, body, port)
                    return
                st, reas, rh, rb = self.dispatch(method, host, path, headers, body, port=port)
                self._log(f'{method} http://{host}:{port}{path[:120]} -> {st} ({len(rb)}B)')
                self._send_http(client, st, reas, rh, rb, close=True)
        except Exception as e:
            self._log(f'ERR {e}')
        finally:
            try:
                client.close()
            except Exception:
                pass

    def serve(self, port=0, port_file=None):
        srv = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
        srv.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        srv.bind(('127.0.0.1', int(port)))
        srv.listen(128)
        actual_port = srv.getsockname()[1]
        if port_file:
            _atomic_write(port_file, f'{actual_port}\n')
        self._log(f'LISTENING 127.0.0.1:{actual_port} uid={self._profile["id"]}')
        stop = threading.Event()

        def _sig(_signum, _frame):
            stop.set()
            try:
                srv.close()
            except OSError:
                pass

        signal.signal(signal.SIGTERM, _sig)
        signal.signal(signal.SIGINT, _sig)
        try:
            while not stop.is_set():
                try:
                    conn, _ = srv.accept()
                except OSError:
                    break
                threading.Thread(target=self._handle_client, args=(conn,), daemon=True).start()
        finally:
            try:
                srv.close()
            except OSError:
                pass


def main(argv=None):
    args = sys.argv[1:] if argv is None else argv
    cmd = args[0] if args else 'status'
    if cmd == 'status':
        print(json.dumps(status()))
    elif cmd == 'cache':
        paths = [a for a in args[1:] if not a.startswith('-')]
        print(json.dumps(cache_files(paths or None)))
    elif cmd == 'pin':
        print(json.dumps(pin_rbx_storage()))
    elif cmd == 'clear':
        print(json.dumps(clear_cache()))
    elif cmd == 'prepare-studio' and len(args) >= 2:
        ca_ok = install_ca(args[1])
        cred = prepare_offline_credentials()
        pin = pin_rbx_storage()
        print(json.dumps({'ok': True, 'ca': ca_ok, 'credentials': cred, 'rbxStorage': pin}))
    elif cmd == 'cleanup-creds':
        print(json.dumps(cleanup_offline_credentials()))
    elif cmd == 'cleanup-studio' and len(args) >= 2:
        ca_removed = remove_ca(args[1])
        cred = cleanup_offline_credentials()
        print(json.dumps({'ok': True, 'caRemoved': ca_removed, 'credentials': cred}))
    elif cmd == 'proxy':
        port = 0
        port_file = None
        log_path = None
        i = 1
        while i < len(args):
            if args[i] == '--port' and i + 1 < len(args):
                port = int(args[i + 1])
                i += 2
            elif args[i] == '--port-file' and i + 1 < len(args):
                port_file = args[i + 1]
                i += 2
            elif args[i] == '--log' and i + 1 < len(args):
                log_path = args[i + 1]
                i += 2
            else:
                i += 1
        OfflineProxy(log_path=log_path).serve(port=port, port_file=port_file)
    else:
        print(json.dumps({'error': f'unknown command: {cmd}'}))
        return 2
    return 0


if __name__ == '__main__':
    sys.exit(main())

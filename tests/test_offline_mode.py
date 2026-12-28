import gzip
import importlib.util
import json
import os
from pathlib import Path
import socket
import sqlite3
import struct
import subprocess
import tempfile
import threading
import unittest
from unittest import mock

ROOT = Path(__file__).resolve().parents[1]
SCRIPTS = ROOT / 'studio/src/main/assets/scripts'
JAVA = ROOT / 'studio/src/main/java/player/studiodroid'


def _load(name, filename):
    spec = importlib.util.spec_from_file_location(name, SCRIPTS / filename)
    mod = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(mod)
    return mod


offline = _load('offline', 'offline.py')
places = _load('places_offline_test', 'places.py')


def _lz4_compress_literals(data: bytes) -> bytes:
    """Valid raw LZ4 block encoding DATA purely as literals (for round-trip tests)."""
    n = len(data)
    if n < 15:
        return bytes([n << 4]) + data
    rem = n - 15
    extra = bytearray()
    while rem >= 255:
        extra.append(255)
        rem -= 255
    extra.append(rem)
    return bytes([0xF0]) + bytes(extra) + data


def _build_binary_rbxl(payload_text: bytes, compressed: bool = True) -> bytes:
    header = b'<roblox!\x89\xff\r\n\x1a\n' + b'\x00' * 18
    if compressed:
        comp = _lz4_compress_literals(payload_text)
        chunk = b'PROP' + struct.pack('<III', len(comp), len(payload_text), 0) + comp
    else:
        chunk = b'PROP' + struct.pack('<III', 0, len(payload_text), 0) + payload_text
    end = b'END\x00' + struct.pack('<III', 0, 9, 0) + b'</roblox>'
    return header + chunk + end


class OfflineAssetScannerTests(unittest.TestCase):
    def test_lz4_decompress_literals_and_backreference(self):
        # Literal "abc" (3), match offset=3 len=6 -> "abcabcabc"
        block = bytes([(3 << 4) | 2]) + b'abc' + struct.pack('<H', 3)
        self.assertEqual(offline.lz4_decompress(block, 9), b'abcabcabc')

    def test_extracts_ids_from_xml_binary_lz4_and_font_json(self):
        xml = b'<roblox><Content><url>rbxassetid://12345678</url></Content>' \
              b'<url>https://www.roblox.com/asset/?id=87654321</url></roblox>'
        self.assertEqual(offline.extract_asset_ids(xml), [12345678, 87654321])

        rbxl = _build_binary_rbxl(b'TextureId\x00rbxassetid://555666777\x00MeshId\x00https://assetdelivery.roblox.com/v1/asset/?id=999888777', compressed=True)
        self.assertEqual(offline.extract_asset_ids(rbxl), [555666777, 999888777])

        font = b'{"name":"Builder","faces":[{"assetId":"rbxassetid://16480736149"}]}'
        self.assertEqual(offline.extract_asset_ids(font), [16480736149])


class OfflineCacheAndPinTests(unittest.TestCase):
    def test_recursive_asset_caching_downloads_nested_decal_texture(self):
        with tempfile.TemporaryDirectory() as tmp:
            decal_xml = b'<roblox version="4"><Item class="Decal"><Properties>' \
                        b'<Content name="Texture"><url>rbxassetid://20002</url></Content>' \
                        b'</Properties></Item></roblox>'
            png_bytes = b'\x89PNG\r\n\x1a\nFAKEPNG'

            def fake_batch(ids, cookie=None):
                return [{'requestId': str(i), 'location': f'https://cdn.example/{i}', 'assetTypeId': 13 if i == 10001 else 1} for i in ids]

            def fake_http(url, method='GET', body=None, headers=None, timeout=25):
                if url.endswith('/10001'):
                    return 200, 'application/xml', decal_xml
                if url.endswith('/20002'):
                    return 200, 'image/png', png_bytes
                raise RuntimeError('unexpected ' + url)

            with mock.patch.object(offline, 'CACHE_DIR', tmp), \
                 mock.patch.object(offline, '_fetch_batch_locations', side_effect=fake_batch), \
                 mock.patch.object(offline, '_http_request', side_effect=fake_http):
                res1 = offline.cache_asset_ids([10001])
                self.assertEqual(res1['downloaded'], 2)
                self.assertEqual(res1['failed'], 0)
                self.assertTrue(offline.is_asset_cached(10001))
                self.assertTrue(offline.is_asset_cached(20002))
                self.assertEqual(Path(offline._asset_bin_path(20002)).read_bytes(), png_bytes)
                # Second run should reuse cached entries without re-downloading.
                res2 = offline.cache_asset_ids([10001])
                self.assertEqual(res2['downloaded'], 0)
                self.assertEqual(res2['alreadyCached'], 2)

    def test_pin_rbx_storage_extends_only_positive_ttls(self):
        with tempfile.TemporaryDirectory() as tmp:
            db = Path(tmp) / 'rbx-storage.db'
            con = sqlite3.connect(db)
            con.execute('CREATE TABLE files (id BLOB PRIMARY KEY, content BLOB, size INTEGER, hits INTEGER, atime INTEGER, category INTEGER, score INTEGER, ttl INTEGER)')
            con.execute('INSERT INTO files VALUES (?, ?, 10, 1, 100, 10, 0, 0)', (b'\x01' * 16, b'blob'))
            con.execute('INSERT INTO files VALUES (?, ?, 10, 1, 100, 11, 0, 1700000000)', (b'\x02' * 16, b'url'))
            con.commit()
            con.close()
            with mock.patch.object(offline, '_studio_running', return_value=False):
                out = offline.pin_rbx_storage(tmp)
            self.assertEqual(out['pinned'], 1)
            con = sqlite3.connect(db)
            rows = dict(con.execute('SELECT category, ttl FROM files').fetchall())
            con.close()
            self.assertEqual(rows[10], 0)
            self.assertGreater(rows[11], 1800000000)


class OfflineCaAndCredentialsTests(unittest.TestCase):
    def test_install_and_remove_ca_is_reversible_and_idempotent(self):
        with tempfile.TemporaryDirectory() as tmp:
            vdir = Path(tmp) / 'version-test'
            (vdir / 'ssl').mkdir(parents=True)
            cacert = vdir / 'ssl' / 'cacert.pem'
            orig = b'-----BEGIN CERTIFICATE-----\nORIG\n-----END CERTIFICATE-----\n'
            cacert.write_bytes(orig)
            fake_ca = Path(tmp) / 'ca.crt'
            fake_ca.write_bytes(b'-----BEGIN CERTIFICATE-----\nLOCALCA\n-----END CERTIFICATE-----\n')
            with mock.patch.object(offline, 'ensure_ca', return_value=(str(Path(tmp) / 'ca.key'), str(fake_ca))):
                self.assertTrue(offline.install_ca(str(vdir)))
                self.assertTrue(offline.install_ca(str(vdir)))
                mid = cacert.read_bytes()
                self.assertEqual(mid.count(b'LOCALCA'), 1)
                self.assertTrue(offline.remove_ca(str(vdir)))
                self.assertEqual(cacert.read_bytes(), orig)

    def test_prepare_and_cleanup_offline_credentials_preserves_signed_in_account(self):
        with tempfile.TemporaryDirectory() as tmp:
            reg = Path(tmp) / 'user.reg'
            key = b'\x11' * 16
            real_uid = 1172260314
            real_cookie = '_|WARNING:-DO-NOT-SHARE-THIS.|_REAL_SESSION_COOKIE'
            real_refresh = 'REAL_REFRESH_TOKEN_123'
            real_access = 'REAL_ACCESS_TOKEN_456'
            text = (
                'WINE REGISTRY Version 2\n\n[Software\\\\Wine\\\\Credential Manager] 1\n'
                f'"EncryptionKey"={offline._reg_hex(key)}\n\n'
            )
            with mock.patch.object(offline, '_load_places_module', return_value=places):
                text = offline._set_reg_credential(text, key, 'https://www.roblox.com:RobloxStudioAuthuserid', str(real_uid).encode('ascii'))
                text = offline._set_reg_credential(text, key, f'https://www.roblox.com:RobloxStudioAuth.ROBLOSECURITY{real_uid}', real_cookie.encode('utf-8'))
                text = offline._set_reg_credential(text, key, f'https://www.roblox.com:RobloxStudioAuthoauth2RefreshToken{real_uid}', real_refresh.encode('utf-8'))
                text = offline._set_reg_credential(text, key, f'https://www.roblox.com:RobloxStudioAuthaccessToken{real_uid}', real_access.encode('utf-8'))
            reg.write_text(text, encoding='utf-8')
            with mock.patch.object(offline, 'PREFIX', tmp), \
                 mock.patch.object(offline, 'CACHE_DIR', tmp), \
                 mock.patch.object(places, 'PREFIX', tmp), \
                 mock.patch.object(places, 'REG', str(reg)), \
                 mock.patch.object(places, 'wineserver_running', return_value=False), \
                 mock.patch.object(offline, '_load_places_module', return_value=places), \
                 mock.patch.object(places, '_offline', return_value=offline):
                seeded = offline.prepare_offline_credentials()
                self.assertEqual(seeded['mode'], 'seeded')
                self.assertEqual(seeded['uid'], offline.OFFLINE_UID)
                self.assertEqual(seeded['previousActiveUid'], real_uid)
                # Real account credentials must remain completely untouched during offline mode.
                mid = reg.read_text()
                self.assertIn(f'RobloxStudioAuth.ROBLOSECURITY{real_uid}', mid)
                self.assertIn(f'RobloxStudioAuthoauth2RefreshToken{real_uid}', mid)
                self.assertIn(f'RobloxStudioAuthaccessToken{real_uid}', mid)
                # Simulate Studio writing accessToken999999999 & expiresAtSecSinceEpoch999999999 during offline run.
                mid = offline._set_reg_credential(mid, key, f'https://www.roblox.com:RobloxStudioAuthaccessToken{offline.OFFLINE_UID}', b'fake')
                mid = offline._set_reg_credential(mid, key, f'https://www.roblox.com:RobloxStudioAuthexpiresAtSecSinceEpoch{offline.OFFLINE_UID}', b'9999999999')
                reg.write_text(mid, encoding='utf-8')
                cleaned = offline.cleanup_offline_credentials()
                self.assertTrue(cleaned['cleaned'])
                self.assertEqual(cleaned['restoredUid'], real_uid)
                after = reg.read_text()
                self.assertNotIn(str(offline.OFFLINE_UID), after)
                # Real signed-in account is restored cleanly.
                self.assertEqual(places.account(), (real_uid, real_cookie))

    def test_signin_disables_panel_strip_and_waits_for_full_window_width(self):
        import sys, types
        spec = importlib.util.spec_from_file_location('fill_signin_test', SCRIPTS / 'fill.py')
        fill = importlib.util.module_from_spec(spec)
        with mock.patch.dict(sys.modules, {'xlib': types.ModuleType('xlib')}):
            spec.loader.exec_module(fill)
        with tempfile.TemporaryDirectory() as tmp:
            marker = Path(tmp) / 'studio-droid-signin'
            marker.write_text('')
            size = (1920, 1080)
            fill.SIDE = 1088
            fill.SIGNIN_READY_AT = 1.0
            fill.SIGNED_IN = False
            with mock.patch.object(fill, 'SIGNIN', str(marker)), \
                 mock.patch.object(fill, 'screen', return_value=(1920, 1080)) as scr, \
                 mock.patch.object(fill, 'assistant_size_step'):
                self.assertEqual(fill.side_for(1080), 0)
                fill.tool_window_step(['mobile', '648', '1323', '1080', '2205'], (1920, 1080))
                self.assertEqual(fill.SIDE, 0)
                self.assertIsNone(fill.TOOL_WINDOW['size'])
                scr.assert_called_once()
                narrow = types.SimpleNamespace(id=1, x=-4, y=-34, w=840, h=1092, geometry=lambda: (-4, -34, 840, 1092))
                # A window the sign-in page shrank after it was filled is filled again: the helper is given a size
                # one pixel different each time, at most every few seconds.
                size_file = Path(tmp) / 'studio-droid-screen'
                fill.LAST_SCREEN = ((1920, 1080), 0)
                with mock.patch.object(fill, 'SCREEN', str(size_file)):
                    self.assertEqual(fill.signin_card(None, narrow, size), 'signin loading\n')
                    self.assertEqual(size_file.read_text(), '1920 1081\n')
                    size_file.unlink()
                    fill.signin_card(None, narrow, size)
                    self.assertFalse(size_file.exists())
                    fill.REFILL[0] -= 5.0
                    fill.signin_card(None, narrow, size)
                    self.assertEqual(size_file.read_text(), '1920 1080\n')
                full = types.SimpleNamespace(id=1, x=0, y=0, w=1920, h=1080, geometry=lambda: (0, 0, 1920, 1080))
                self.assertEqual(fill.signin_card(None, full, size), 'signin 520 306 880 494\n')

                # On a compact screen the logo fits but the button and QR code
                # are below the bottom edge. Even a previously painted card must wait.
                tall = types.SimpleNamespace(id=1, geometry=lambda: (0, 0, 1200, 1280))
                fitted = types.SimpleNamespace(id=1, geometry=lambda: (0, 0, 1200, 600))
                with mock.patch.object(fill, 'refill_window') as refit:
                    self.assertEqual(fill.signin_card(None, tall, (1200, 600)), 'signin loading\n')
                    refit.assert_called_once()
                    self.assertFalse(fill.SIGNIN_PAINTED)
                    self.assertEqual(fill.signin_card(None, fitted, (1200, 600)), 'signin 160 66 880 494\n')
                    refit.assert_called_once()

                # Refit hides the title bar above the screen. Clipping the surface
                # before centering loses the top of the portrait heading.
                refitted = types.SimpleNamespace(id=1, name='Roblox Studio', geometry=lambda: (-4, -24, 1208, 612))
                surface = types.SimpleNamespace(id=2, depth=2, viewable=True, name=None, cls='',
                                                x=1, y=1, w=1206, h=610, geometry=lambda: (1, 1, 1206, 610))
                self.assertEqual(fill.signin_card([refitted, surface], refitted, (1200, 600)),
                                 'signin 160 35 880 494\n')

                # When a docked panel (e.g. Collection Debugger) shrinks the central login surface,
                # centre the 880x494 card inside that surface and lower 100x100 black fallback windows.
                main = types.SimpleNamespace(id=10, x=-4, y=-34, w=1928, h=1092, depth=1, viewable=True,
                                             name='Roblox Studio', cls='steam_proton',
                                             geometry=lambda: (-4, -34, 1928, 1092))
                junk = types.SimpleNamespace(id=20, x=893, y=437, w=100, h=100, depth=1, viewable=True,
                                             name='RobloxStudio', cls='steam_proton',
                                             geometry=lambda: (893, 437, 100, 100))
                login_surf = types.SimpleNamespace(id=30, x=5, y=35, w=1740, h=1052, depth=2, viewable=True,
                                                   name=None, cls='',
                                                   geometry=lambda: (5, 35, 1740, 1052))
                dock_surf = types.SimpleNamespace(id=31, x=1750, y=58, w=173, h=1030, depth=2, viewable=True,
                                                  name=None, cls='',
                                                  geometry=lambda: (1750, 58, 173, 1030))
                fake_dpy = mock.MagicMock()
                with mock.patch.object(fill, 'display', return_value=fake_dpy):
                    self.assertEqual(
                        fill.signin_card([junk, main, login_surf, dock_surf], main, size),
                        'signin 431 280 880 494\n',
                    )
                    fake_dpy.lower.assert_called_once_with(20)
                    fake_dpy.lower.reset_mock()
                    # Once lowered below main, do not issue redundant XLowerWindow calls.
                    self.assertEqual(
                        fill.signin_card([main, login_surf, dock_surf, junk], main, size),
                        'signin 431 280 880 494\n',
                    )
                    fake_dpy.lower.assert_not_called()

                    # Hold the loading cover while Studio's sign-in surface is still blank grey (#191a1f)
                    # on slow box64/llvmpipe phones, and reveal once the white lockup pixels are painted.
                    # The sign-in page loaded before "Sign in" was tapped (Studio started early): still shown, once
                    # the app asks, after its first frames.
                    fill.SIGNIN_PAGE, fill.SIGNIN_READY_AT = True, 0.0
                    self.assertEqual(fill.signin_card([main, login_surf, dock_surf, junk], main, size), 'signin loading\n')
                    self.assertGreater(fill.SIGNIN_READY_AT, fill.time.monotonic())
                    fill.SIGNIN_READY_AT = fill.time.monotonic() - 1.0
                    self.assertEqual(
                        fill.signin_card([main, login_surf, dock_surf, junk], main, size),
                        'signin 431 280 880 494\n',
                    )

                    fill.SIGNIN_PAINTED = False
                    fill.SIGNIN_READY_AT = fill.time.monotonic() - 1.0
                    fake_dpy.pixels.return_value = [[(25, 26, 31)] * 60 for _ in range(10)]
                    self.assertEqual(fill.signin_card([main, login_surf, dock_surf, junk], main, size), 'signin loading\n')
                    fake_dpy.pixels.return_value = [[(240, 240, 240)] * 60 for _ in range(10)]
                    self.assertEqual(
                        fill.signin_card([main, login_surf, dock_surf, junk], main, size),
                        'signin 431 280 880 494\n',
                    )

        studio_sh = (ROOT / 'studio/src/main/assets/scripts/studio.sh').read_text()
        self.assertIn("flags['FIntStudioLoginAccessTokenRefreshTimeoutMs'] = 180000", studio_sh)
        self.assertIn("flags['FIntStudioValidateCookieOnCachedLoginTimeoutMs'] = 30000", studio_sh)


class OfflineProxyDispatchTests(unittest.TestCase):
    def _make_proxy(self, tmp):
        with mock.patch.object(offline, 'CACHE_DIR', tmp), \
             mock.patch.object(offline, 'ensure_ca', return_value=(tmp + '/k', tmp + '/c')), \
             mock.patch.object(offline, '_offline_user_profile', return_value={'id': 42, 'name': 'TestDev', 'displayName': 'TestDev'}):
            return offline.OfflineProxy(cache_dir=tmp)

    def test_auth_userinfo_and_token_echo_preserve_refresh_token(self):
        with tempfile.TemporaryDirectory() as tmp:
            proxy = self._make_proxy(tmp)
            st, _, _, body = proxy.dispatch('GET', 'apis.roblox.com', '/oauth/.well-known/openid-configuration', [], b'')
            self.assertEqual(st, 200)
            self.assertIn('token_endpoint', json.loads(body))

            st, _, _, body = proxy.dispatch('POST', 'apis.roblox.com', '/oauth/v1/token', [], b'grant_type=refresh_token&refresh_token=REAL_TOKEN_KEEP_ME')
            self.assertEqual(st, 200)
            tok = json.loads(body)
            self.assertEqual(tok['refresh_token'], 'REAL_TOKEN_KEEP_ME')
            self.assertEqual(len(tok['id_token'].split('.')), 3)

            st, _, _, body = proxy.dispatch('GET', 'apis.roblox.com', '/oauth/v1/userinfo', [], b'')
            self.assertEqual(st, 200)
            info = json.loads(body)
            self.assertEqual(info['sub'], '42')
            self.assertEqual(info['age_bracket'], 'Age13OrOver')
            self.assertEqual(info['roles'], [])
            self.assertFalse(info['internal_user'])

    def test_gzipped_asset_batch_and_direct_asset_serving(self):
        with tempfile.TemporaryDirectory() as tmp:
            with mock.patch.object(offline, 'CACHE_DIR', tmp):
                os.makedirs(offline._assets_dir(), exist_ok=True)
                Path(offline._asset_bin_path(12345)).write_bytes(b'MESH_DATA')
                Path(offline._asset_meta_path(12345)).write_text(json.dumps({'id': 12345, 'assetTypeId': 4, 'contentType': 'application/octet-stream'}))
                proxy = self._make_proxy(tmp)
                req_gz = gzip.compress(json.dumps([
                    {'assetId': 12345, 'requestId': '0'},
                    {'assetId': 99999, 'requestId': '1'},
                ]).encode())
                st, _, _, body = proxy.dispatch('POST', 'assetdelivery.roblox.com', '/v1/assets/batch',
                                                [('Content-Encoding', 'gzip')], req_gz)
                self.assertEqual(st, 200)
                items = json.loads(body)
                self.assertEqual(items[0]['location'], 'https://offline-cache.rbxcdn.com/asset/12345')
                self.assertIn('errors', items[1])

                st, _, _, raw = proxy.dispatch('GET', 'offline-cache.rbxcdn.com', '/asset/12345', [], b'')
                self.assertEqual(st, 200)
                self.assertEqual(raw, b'MESH_DATA')

                st, _, _, raw2 = proxy.dispatch('GET', 'assetdelivery.roblox.com', '/v1/asset/?id=12345&xcachesplit=0', [], b'')
                self.assertEqual(st, 200)
                self.assertEqual(raw2, b'MESH_DATA')

    def test_loopback_requests_forward_instead_of_503(self):
        with tempfile.TemporaryDirectory() as tmp:
            proxy = self._make_proxy(tmp)
            with mock.patch.object(offline.OfflineProxy, '_forward_loopback', return_value=(200, 'OK', [], b'mobile')) as fwd:
                st, _, _, body = proxy.dispatch('GET', '127.0.0.1', '/mode', [], b'', port=8791)
                self.assertEqual(st, 200)
                self.assertEqual(body, b'mobile')
                fwd.assert_called_once()

    def test_origin_form_loopback_uses_the_host_header(self):
        with tempfile.TemporaryDirectory() as tmp:
            proxy = self._make_proxy(tmp)
            client, server = socket.socketpair()
            self.addCleanup(client.close)
            client.settimeout(5)
            thread = threading.Thread(target=proxy._handle_client, args=(server,), daemon=True)
            with mock.patch.object(offline.OfflineProxy, '_forward_loopback', return_value=(200, 'OK', [], b'mobile')) as fwd:
                thread.start()
                client.sendall(b'GET /mode HTTP/1.1\r\nHost: 127.0.0.1:8791\r\nConnection: close\r\n\r\n')
                data = b''
                while True:
                    chunk = client.recv(4096)
                    if not chunk:
                        break
                    data += chunk
                thread.join(5)
                client.close()
            self.assertTrue(data.startswith(b'HTTP/1.1 200'), data)
            self.assertIn(b'mobile', data)
            fwd.assert_called_once()
            self.assertEqual(fwd.call_args[0][1], 8791)

    def test_only_known_local_websocket_services_are_tunneled(self):
        with tempfile.TemporaryDirectory() as tmp:
            proxy = self._make_proxy(tmp)
            for port, path, allowed in [(8791, '/ws', True), (8791, '/other', False),
                                        (13469, '/', True), (12345, '/ws', False)]:
                with self.subTest(port=port, path=path), mock.patch.object(proxy, '_relay_websocket') as relay:
                    client, server = socket.socketpair()
                    with client, server:
                        client.sendall(('GET %s HTTP/1.1\r\nHost: localhost:%d\r\n'
                                        'Upgrade: websocket\r\nConnection: Upgrade\r\n\r\n' % (path, port)).encode())
                        proxy._handle_client(server)
                        self.assertEqual(relay.called, allowed)
                        if not allowed:
                            self.assertIn(b'403 Forbidden', client.recv(256))

    def test_loopback_websocket_upgrade_is_tunneled(self):
        with tempfile.TemporaryDirectory() as tmp:
            proxy = self._make_proxy(tmp)
            upstream = socket.socket()
            upstream.bind(('127.0.0.1', 0))
            upstream.listen(1)
            upstream.settimeout(5)
            self.addCleanup(upstream.close)
            port = upstream.getsockname()[1]
            proxy.WEBSOCKET_PORTS = {port}
            seen = {}

            def serve():
                conn, _ = upstream.accept()
                try:
                    conn.settimeout(5)
                    buf = b''
                    while b'\r\n\r\n' not in buf:
                        chunk = conn.recv(4096)
                        if not chunk:
                            break
                        buf += chunk
                    seen['req'] = buf
                    conn.sendall(b'HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\n'
                                 b'Connection: Upgrade\r\n\r\n')
                    data = buf.split(b'\r\n\r\n', 1)[1]
                    while len(data) < 4:
                        chunk = conn.recv(4 - len(data))
                        if not chunk:
                            return
                        data += chunk
                    seen['data'] = data
                    conn.sendall(b'echo:' + data)
                finally:
                    conn.close()
                    upstream.close()

            upstream_thread = threading.Thread(target=serve, daemon=True)
            upstream_thread.start()
            client, server = socket.socketpair()
            self.addCleanup(client.close)
            client.settimeout(5)
            proxy_thread = threading.Thread(target=proxy._handle_client, args=(server,), daemon=True)
            proxy_thread.start()
            client.sendall(
                b'GET /ws HTTP/1.1\r\nHost: 127.0.0.1:%d\r\nConnection: Upgrade\r\nUpgrade: websocket\r\n'
                b'Sec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\nSec-WebSocket-Version: 13\r\n\r\npi' % port)
            response = b''
            while b'\r\n\r\n' not in response:
                chunk = client.recv(4096)
                self.assertTrue(chunk, 'EOF before WebSocket handshake completed')
                response += chunk
            self.assertTrue(response.startswith(b'HTTP/1.1 101'), response)
            client.sendall(b'ng')
            echo = b''
            while len(echo) < 9:
                chunk = client.recv(4096)
                self.assertTrue(chunk, 'EOF before WebSocket echo completed')
                echo += chunk
            self.assertEqual(echo, b'echo:ping')
            client.close()
            proxy_thread.join(5)
            upstream_thread.join(5)
            self.assertIn(b'GET /ws HTTP/1.1', seen['req'])
            self.assertIn(b'Upgrade: websocket', seen['req'])
            self.assertEqual(seen['data'], b'ping')


class PlacesOfflineIntegrationTests(unittest.TestCase):
    def test_platformer_decodes_before_validation_and_caching(self):
        data = b'<roblox!\x89\xff\r\n\x1a\n' + b'platformer'
        for encoding, body in [("gzip", gzip.compress(data)), ("", data)]:
            with self.subTest(encoding=encoding), tempfile.TemporaryDirectory() as tmp, \
                    mock.patch.object(offline, 'CACHE_DIR', str(Path(tmp) / 'cache')), \
                    mock.patch.object(offline, 'is_offline', return_value=False), \
                    mock.patch.object(places, 'PREFIX', tmp), \
                    mock.patch.object(places, '_offline', return_value=offline), \
                    mock.patch.object(places.urllib.request, 'urlopen') as urlopen:
                response = urlopen.return_value.__enter__.return_value
                response.headers = {'Content-Encoding': encoding}
                response.read.return_value = body
                result = places.from_template(18636963376, 'Platformer')
                self.assertEqual(result['name'], 'Platformer1')
                self.assertEqual(Path(places.resolve_local_file(result['file'])).read_bytes(), data)
                self.assertEqual(Path(offline.cached_template_path(18636963376)).read_bytes(), data)
                # A bad CDN response must not overwrite the last known good copy.
                response.read.return_value = b'<html>Unavailable</html>'
                retry = places.from_template(18636963376, 'Platformer')
                self.assertEqual(Path(places.resolve_local_file(retry['file'])).read_bytes(), data)
                self.assertEqual(Path(offline.cached_template_path(18636963376)).read_bytes(), data)

    def test_places_offline_listing_and_cached_templates_without_cookie_or_network(self):
        with tempfile.TemporaryDirectory() as tmp:
            places_dir = Path(tmp) / 'drive_c/users/user/Documents/Places'
            imports_dir = Path(tmp) / 'imports'
            cache_dir = Path(tmp) / 'cache'
            places_dir.mkdir(parents=True)
            imports_dir.mkdir(parents=True)
            (places_dir / 'MyMap.rbxl').write_bytes(b'<roblox>')
            (imports_dir / '1795000000000-ImportedMap.rbxlx').write_bytes(b'<roblox>')
            with mock.patch.object(offline, 'CACHE_DIR', str(cache_dir)), \
                 mock.patch.object(places, 'PREFIX', tmp), \
                 mock.patch.object(places, 'USER', 'user'), \
                 mock.patch.object(places, 'REG', str(Path(tmp) / 'user.reg')), \
                 mock.patch.object(places, 'IMPORTS_DIR', str(imports_dir)), \
                 mock.patch.object(places, 'COOKIE', None), \
                 mock.patch.object(places, 'USER_ID', None), \
                 mock.patch.object(places, '_offline', return_value=offline), \
                 mock.patch.object(places, 'get', side_effect=AssertionError('network call in offline mode!')):
                offline.save_template_cache(95206881, b'<roblox>BASE</roblox>', 'Baseplate')
                res = places.listing(offline_mode=True)
                self.assertTrue(res['signedIn'])
                self.assertTrue(res['offline'])
                names = [f['name'] for f in res['sections'][0]['items']]
                self.assertIn('MyMap', names)
                self.assertIn('ImportedMap', names)
                self.assertEqual(len(res['templates']), 1)
                self.assertEqual(res['templates'][0]['placeId'], 95206881)

                # Creating from cached template works offline.
                with mock.patch.object(offline, 'is_offline', return_value=True):
                    made = places.from_template(95206881, 'Baseplate')
                    self.assertTrue(made['name'].startswith('Baseplate'))
                    with self.assertRaises(ValueError):
                        places.from_template(123456, 'Uncached')

    def test_studio_sh_and_java_offline_wiring(self):
        sh = (SCRIPTS / 'studio.sh').read_text()
        syntax = subprocess.run(['bash', '-n', str(SCRIPTS / 'studio.sh')], capture_output=True, text=True)
        self.assertEqual(syntax.returncode, 0, syntax.stderr)
        self.assertIn('SD_OFFLINE', sh)
        self.assertIn('offline.py prepare-studio', sh)
        self.assertIn('offline.py cleanup-studio', sh)
        self.assertIn('offline.py proxy', sh)
        self.assertIn('StudioAppSettings.json', sh)
        self.assertIn("flags.pop('DFStringHttpCurlProxyHostAndPortForExternalUrl', None)", sh)

        runtime_java = (JAVA / 'runtime/Runtime.java').read_text()
        self.assertIn('public static boolean offlineMode(', runtime_java)
        self.assertIn('SD_OFFLINE=', runtime_java)

        places_java = (JAVA / 'places/PlacesActivity.java').read_text()
        self.assertIn('list", "--offline"', places_java)
        self.assertIn('Cache assets for offline', places_java)

        settings_java = (JAVA / 'settings/StudioSettingsActivity.java').read_text()
        self.assertIn('Offline mode (local files only)', settings_java)
        self.assertIn('Offline asset cache', settings_java)

        overlay_java = (JAVA / 'overlay/MobileOverlay.java').read_text()
        self.assertIn('isCloudOnlyFileItem', overlay_java)


if __name__ == '__main__':
    unittest.main()

"""studioupdate.py: Roblox Studio updates are offered, built (multi-touch wired in) and only then started."""
import os
import sys
import tempfile
import time
import unittest
from pathlib import Path
from unittest import mock

ROOT = Path(__file__).resolve().parents[1]
SCRIPTS = ROOT / 'studio/src/main/assets/scripts'
sys.path.insert(0, str(SCRIPTS))
import studioinstall  # noqa: E402
import studioupdate  # noqa: E402


class StudioUpdateTests(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.roblox = self.tmp.name
        self.versions = os.path.join(self.roblox, 'Versions')
        self.make('version-old', '0.748.0.7481526')
        out = mock.patch('builtins.print')
        out.start()
        self.addCleanup(out.stop)

    def tearDown(self):
        self.tmp.cleanup()

    def make(self, name, number, pending=False):
        path = os.path.join(self.versions, name)
        os.makedirs(path, exist_ok=True)
        Path(path, 'RobloxStudioBeta.exe').write_bytes(b'MZ')
        Path(path, studioupdate.NAME).write_text(number)
        if pending:
            Path(path, studioinstall.PENDING).touch()
        return path

    def fake_install(self, roblox, version, installer, pending=False):
        self.assertTrue(pending)   # an update is never installed straight into use
        self.make(version, '', pending=True)
        return True

    def run_update(self, touch_ok, app='1.0-1'):
        details = {'touch': 'ok', 'layout': '0 0x1358 0x1360'} if touch_ok else \
            {'touch': 'unsupported', 'error': 'native touch send routine not found exactly once'}
        with mock.patch.object(studioupdate, 'latest', return_value=('version-new', '0.749.0.7491234')), \
                mock.patch.object(studioinstall, 'install', side_effect=self.fake_install), \
                mock.patch.object(studioupdate, 'touch_check', return_value=(touch_ok, details)):
            return studioupdate.update(self.roblox, app)

    def check(self, app='1.0-1'):
        with mock.patch.object(studioupdate, 'latest', return_value=('version-new', '0.749.0.7491234')):
            return studioupdate.check(self.roblox, app)

    def test_newer_build_is_offered(self):
        data = self.check()
        self.assertEqual(data['state'], 'available')
        self.assertEqual((data['installed'], data['installedName']), ('version-old', '0.748.0.7481526'))
        self.assertEqual(data['latestName'], '0.749.0.7491234')

    def test_failed_build_is_deleted_the_old_one_kept_and_remembered(self):
        result = self.run_update(touch_ok=False)
        self.assertEqual(result['state'], 'failed')
        self.assertIn('send routine', result['reason'])
        self.assertFalse(os.path.exists(os.path.join(self.versions, 'version-new')))
        self.assertTrue(os.path.isfile(os.path.join(self.versions, 'version-old', 'RobloxStudioBeta.exe')))
        self.assertEqual(studioupdate.installed(self.versions), 'version-old')
        # Not offered again with the same app: "Build failed", wait for an app update.
        self.assertEqual(self.check()['state'], 'failed')
        # A new app may wire it: offered again.
        self.assertEqual(self.check(app='1.1-2')['state'], 'available')

    def test_transient_check_error_is_retryable_and_not_saved_as_failed(self):
        details = {'touch': 'unchecked', 'error': 'the checker gave no answer'}
        with mock.patch.object(studioupdate, 'latest', return_value=('version-new', '0.749.0.7491234')), \
                mock.patch.object(studioinstall, 'install', side_effect=self.fake_install), \
                mock.patch.object(studioupdate, 'touch_check', return_value=(False, details)):
            result = studioupdate.update(self.roblox, '1.0-1')
        self.assertEqual(result['state'], 'error')
        self.assertFalse(os.path.exists(os.path.join(self.versions, 'version-new')))
        self.assertFalse(os.path.exists(os.path.join(self.versions, studioupdate.FAILED)))
        # Still offered on the next check (not locked out as 'failed').
        self.assertEqual(self.check()['state'], 'available')

    def test_built_update_is_started_next_and_the_old_one_left_for_studio_sh(self):
        time.sleep(0.01)
        result = self.run_update(touch_ok=True)
        self.assertEqual(result['state'], 'updated')
        self.assertEqual(studioupdate.installed(self.versions), 'version-new')
        self.assertFalse(os.path.exists(os.path.join(self.versions, 'version-new', studioinstall.PENDING)))
        # The old build stays until studio.sh prunes it before the next start (a Studio may be running from it).
        self.assertTrue(os.path.isdir(os.path.join(self.versions, 'version-old')))
        self.assertEqual(self.check()['state'], 'current')

    def test_pending_build_is_never_the_installed_one(self):
        path = self.make('version-new', '0.749.0.7491234', pending=True)
        os.utime(path, (time.time() + 60, time.time() + 60))   # newer than the old one, still pending
        self.assertEqual(studioupdate.installed(self.versions), 'version-old')

    def test_studio_sh_no_longer_updates_in_the_background(self):
        sh = (SCRIPTS / 'studio.sh').read_text()
        self.assertNotIn('studioinstall.py --update', sh)
        self.assertIn('prune_versions', sh)
        self.assertIn('.studio-droid-pending', (SCRIPTS / 'env.sh').read_text())


class DownloadProgress(unittest.TestCase):
    """The progress moves while a package comes in, and a failed try isn't counted twice."""

    def install(self, packages, broken=()):
        import hashlib, http.server, io, re, threading, zipfile
        files, manifest, tries = {}, ['v0'], {}
        for name, size in packages:
            data = io.BytesIO()
            with zipfile.ZipFile(data, 'w') as z:
                z.writestr('RobloxStudioBeta.exe' if name == 'RobloxStudio.zip' else 'a', os.urandom(size))
            files[name] = data.getvalue()
            manifest += [name, hashlib.md5(files[name]).hexdigest(), str(len(files[name])), str(size)]

        class Server(http.server.BaseHTTPRequestHandler):
            def do_GET(self):
                name = self.path.split('version-x-', 1)[1]
                body = '\n'.join(manifest).encode() if name == 'rbxPkgManifest.txt' else files[name]
                tries[name] = tries.get(name, 0) + 1
                self.send_response(200)
                self.end_headers()
                self.wfile.write(body[:len(body) * 3 // 4] if name in broken and tries[name] == 1 else body)

            def log_message(self, *args):
                pass

        server = http.server.ThreadingHTTPServer(('127.0.0.1', 0), Server)
        self.addCleanup(server.server_close)
        self.addCleanup(server.shutdown)
        threading.Thread(target=server.serve_forever, daemon=True).start()
        said = []
        with tempfile.TemporaryDirectory() as roblox, \
                mock.patch.object(studioinstall, 'SETUP', 'http://127.0.0.1:%d/' % server.server_port), \
                mock.patch.object(studioinstall, 'say', side_effect=said.append), \
                mock.patch.object(studioinstall.time, 'sleep'):
            studioinstall.install(roblox, 'version-x', '/nonexistent', pending=True)
            self.assertTrue(os.path.isfile(os.path.join(roblox, 'Versions', 'version-x', 'RobloxStudioBeta.exe')))
        found = [re.fullmatch(r'  (\d+) / (\d+) MB', line) for line in said]
        return [int(m.group(1)) for m in found if m], [int(m.group(2)) for m in found if m][0], tries

    def test_moves_inside_one_package(self):
        done, total, _ = self.install([('RobloxStudio.zip', 40 << 20)])
        self.assertGreater(len(done), 5)
        self.assertEqual(done, sorted(done))
        self.assertEqual(done[-1], total)

    def test_failed_try_is_taken_back(self):
        done, total, tries = self.install([('RobloxStudio.zip', 24 << 20), ('content-fonts.zip', 8 << 20)],
                                          broken=('RobloxStudio.zip',))
        self.assertEqual(tries['RobloxStudio.zip'], 2)
        self.assertEqual(max(done), total)
        self.assertEqual(done[-1], total)
        self.assertEqual(done, sorted(done))


if __name__ == '__main__':
    unittest.main()

import importlib.util
import json
import os
from pathlib import Path
import tempfile
import unittest
from unittest.mock import Mock, patch

ROOT = Path(__file__).resolve().parents[1]
SCRIPT = ROOT / 'studio/src/main/assets/scripts/nativetouch.py'
spec = importlib.util.spec_from_file_location('native_touch_manager_test', SCRIPT)
native = importlib.util.module_from_spec(spec)
spec.loader.exec_module(native)


class NativeTouchManagerTests(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name)
        self.change = Mock()
        self.bridge = native.NativeTouchBridge(self.root / 'tmp', self.root / 'prefix', self.change)
        # Test the state machine without spawning Wine or background worker threads.
        self.thread = patch.object(native.threading, 'Thread').start()
        self.addCleanup(patch.stopall)

    def test_authorization_rotates_on_play_and_view_changes(self):
        self.bridge.configure('play1', True)
        first = self.bridge.token
        text = self.bridge.config.read_text()
        self.assertEqual(text, 'SDT1 %s 1\n' % first)
        self.assertEqual(self.bridge.config.stat().st_mode & 0o777, 0o600)
        self.bridge._publish(first, True)
        self.assertEqual(self.bridge.profile()['token'], first)
        self.bridge.configure('play1', False)
        self.assertNotEqual(self.bridge.token, first)
        self.assertTrue(self.bridge.config.read_text().endswith(' 0\n'))
        self.assertFalse(self.bridge.profile()['ready'])
        self.assertNotIn('token', self.bridge.profile())
        self.bridge.configure('play2', True)
        self.assertNotEqual(self.bridge.token, first)
        self.thread.assert_called_once()

    def test_unchanged_profile_does_not_rewrite_or_reauthorize(self):
        self.bridge.configure('play1', True)
        before = self.bridge.config.stat().st_mtime_ns
        token = self.bridge.token
        self.bridge.configure('play1', True)
        self.assertEqual(self.bridge.token, token)
        self.assertEqual(self.bridge.config.stat().st_mtime_ns, before)

    def test_old_loader_cannot_publish_into_the_next_session(self):
        self.bridge.configure('play1', True)
        old = self.bridge.token
        self.bridge.configure('play2', True)
        self.bridge._publish(old, True)
        self.assertFalse(self.bridge.profile()['ready'])

    def test_unsupported_signature_report_is_surfaced(self):
        prefix = self.root / 'prefix'
        version = prefix / 'drive_c/users/user/AppData/Local/Roblox/Versions/version'
        version.mkdir(parents=True)
        exe = version / 'RobloxStudioBeta.exe'
        exe.write_bytes(b'future Studio build')

        def fake_run(*args, **kwargs):
            self.bridge.status.parent.mkdir(parents=True, exist_ok=True)
            self.bridge.status.write_text(json.dumps({
                'protocol': 1, 'state': 'unsupported', 'pid': 1,
                'error': 'unsupported Studio build: native entry signatures not found'}))
            return Mock(returncode=0, stdout='', stderr='')

        with patch.object(native.shutil, 'copyfile'), patch.object(native.os, 'replace'), \
                patch.object(native.subprocess, 'run', side_effect=fake_run):
            with self.assertRaisesRegex(ValueError, 'signatures not found'):
                self.bridge._load(1234, {}, exe)
        self.assertEqual(self.bridge.unsupported_pid, 1234)

    def test_running_version_wins_over_newer_staged_version(self):
        prefix = self.root / 'prefix'
        old = prefix / 'drive_c/users/user/AppData/Local/Roblox/Versions/version-old'
        new = old.with_name('version-new')
        old.mkdir(parents=True); new.mkdir()
        (old / 'RobloxStudioBeta.exe').write_bytes(b'old')
        (new / 'RobloxStudioBeta.exe').write_bytes(b'new')
        proc = self.root / 'proc'
        entry = proc / '1234'
        entry.mkdir(parents=True)
        (entry / 'cmdline').write_bytes(b'RobloxStudioBeta.exe\0')
        (entry / 'environ').write_bytes(('WINEPREFIX=%s\0' % prefix).encode())
        (entry / 'cwd').symlink_to(old)
        original = Path
        with patch.object(native, 'Path', side_effect=lambda value: proc if value == '/proc' else original(value)):
            pid, env, exe = native.find_target(prefix)
        self.assertEqual(pid, 1234)
        self.assertEqual(exe, old / 'RobloxStudioBeta.exe')

    def test_wines_mapped_image_identifies_the_version_after_chdir_root(self):
        prefix = self.root / 'prefix'
        version = prefix / 'drive_c/users/user/AppData/Local/Roblox/Versions/version-running'
        version.mkdir(parents=True)
        (version / 'RobloxStudioBeta.exe').write_bytes(b'actual mapped image')
        proc = self.root / 'proc'
        entry = proc / '1234'
        entry.mkdir(parents=True)
        (entry / 'cmdline').write_bytes(b'RobloxStudioBeta.exe\0')
        (entry / 'environ').write_bytes(('WINEPREFIX=%s\0' % prefix).encode())
        (entry / 'cwd').symlink_to('/')
        (entry / 'maps').write_text('140000000-140001000 r--p 00000000 103:05 1889473 '
                                  '/data/user/0/player.studiodroid/files/rootfs-void/root/prefix/drive_c/'
                                  'users/user/AppData/Local/Roblox/Versions/version-running/RobloxStudioBeta.exe\n')
        with patch.object(native, 'Path', side_effect=lambda value: proc if value == '/proc' else Path(value)):
            pid, env, exe = native.find_target(prefix)
        self.assertEqual(exe, version / 'RobloxStudioBeta.exe')

    def test_fragmented_handshake_reply_is_read_completely(self):
        self.bridge.configure('play1', True)
        transport = Mock()
        transport.recv.side_effect = [b'SD', b'T1', b'\0\0', b'\0\0']
        context = Mock()
        context.__enter__ = Mock(return_value=transport)
        context.__exit__ = Mock(return_value=False)
        with patch.object(native.socket, 'create_connection', return_value=context):
            self.bridge._authorize(self.bridge.token)
        transport.sendall.assert_called_once_with(b'SDT1' + self.bridge.token.encode())

    def test_native_failure_is_exposed_without_the_secret(self):
        self.bridge.configure('play1', True)
        self.bridge._publish(self.bridge.token, False, 'unsupported executable')
        profile = self.bridge.profile()
        self.assertFalse(profile['ready'])
        self.assertEqual(profile['error'], 'unsupported executable')
        self.assertNotIn(self.bridge.token, json.dumps(profile))

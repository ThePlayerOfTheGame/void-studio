import os
from pathlib import Path
import subprocess
import tempfile
import unittest


ROOT = Path(__file__).resolve().parents[1]
SCRIPT = ROOT / 'debug-void-studio.sh'


class DebugReportTests(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.base = Path(temp.name)
        self.out = self.base / 'report.txt'
        self.env = dict(os.environ, PATH=f'{self.base}:{os.environ["PATH"]}', SD_ARCH='test')
        self.mock('adb', '''echo "authCode=ABC123"
echo "gameinfo=mockvalue"
echo "https://example.invalid/login?code=private"
echo "Bearer synthetic"
echo 'AccountID: 987654'
echo '{"placeId":123456}'
echo "access_token=abcdef"
echo "safe diagnostic"''')

    def mock(self, name, command):
        path = self.base / name
        path.write_text('#!/bin/sh\n' + command + '\n')
        path.chmod(0o755)

    def report(self, rootfs=False):
        source = SCRIPT.read_text()
        if rootfs:
            source = source.replace('/tmp/', str(self.base) + '/').replace('/root/', str(self.base) + '/')
            source = source.replace('/opt/studio-droid/scripts', str(self.base))
        return subprocess.run(['bash', '-c', source, 'report', '--print', self.out],
                              env=self.env, capture_output=True, text=True, timeout=10)

    def test_adb_all_sections_and_print_are_redacted(self):
        self.assertEqual(SCRIPT.read_bytes(), (ROOT / 'studio/src/main/assets/scripts' / SCRIPT.name).read_bytes())
        result = self.report()
        self.assertEqual(result.returncode, 0, result.stderr)
        for text in (result.stdout, self.out.read_text()):
            self.assertIn('safe diagnostic', text)
            for secret in ('ABC123', 'mockvalue', 'example.invalid', 'synthetic', '987654', '123456', 'abcdef'):
                self.assertNotIn(secret, text)

    def test_rootfs_exports_only_redacted_report(self):
        (self.base / '.studio-droid-recent.987654').write_text('private')
        (self.base / '.studio-droid-fflags.json').write_text('private')
        (self.base / 'studio-droid-fill.log').write_text('gameinfo=private')
        self.env['SD_ARCH'] = 'authCode=private'
        result = self.report(True)
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertNotIn('private', result.stdout)
        self.assertNotIn('987654', result.stdout)
        exported, = (self.base / 'void-studio-export').glob('void-studio-debug-*.txt')
        self.assertIn('[void-studio] export: ' + str(exported), result.stdout)
        self.assertEqual(exported.read_bytes(), self.out.read_bytes())
        self.assertNotIn('private', exported.read_text())

    def test_redaction_and_write_failures_are_closed(self):
        for command in ('python3', 'mv'):
            self.mock(command, 'exit 1')
            result = self.report()
            self.assertNotEqual(result.returncode, 0)
            self.assertFalse(self.out.exists())
            self.assertEqual(result.stdout, '')
            (self.base / command).unlink()

    def test_copy_failure_emits_no_marker(self):
        self.mock('cp', 'exit 1')
        result = self.report(True)
        self.assertNotEqual(result.returncode, 0)
        self.assertNotIn('[void-studio] export:', result.stdout)

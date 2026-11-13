"""The real Java asset selector: themed built-ins without touching third-party artwork."""
import os
from pathlib import Path
import shutil
import subprocess
import tempfile
import unittest


ROOT = Path(__file__).resolve().parents[1]
SOURCE = ROOT / 'studio/src/main/java/player/studiodroid/ui/StudioPluginIcons.java'
HARNESS = r'''
import java.io.File;
import player.studiodroid.ui.StudioPluginIcons;

public class PluginIconTest {
    public static void main(String[] args) {
        File icon = StudioPluginIcons.find(new File(args[0]), args[1], Boolean.parseBoolean(args[2]));
        System.out.print(icon == null ? "missing" : icon.getAbsolutePath());
    }
}
'''


class PluginIconTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        home = os.environ.get('JAVA_HOME')
        javac = str(Path(home) / 'bin/javac') if home else shutil.which('javac')
        cls.java = str(Path(home) / 'bin/java') if home else shutil.which('java')
        if not javac or not cls.java:
            raise unittest.SkipTest('JDK required to exercise the Java icon selector')
        cls.compiled = tempfile.TemporaryDirectory()
        cls.addClassCleanup(cls.compiled.cleanup)
        harness = Path(cls.compiled.name) / 'PluginIconTest.java'
        harness.write_text(HARNESS)
        subprocess.run([javac, '-d', cls.compiled.name, str(SOURCE), str(harness)],
                       check=True, capture_output=True, timeout=30)

    def setUp(self):
        self.directory = tempfile.TemporaryDirectory()
        self.addCleanup(self.directory.cleanup)
        self.versions = Path(self.directory.name) / 'Versions'

    def asset(self, version, theme='Dark', size='Large', resource='ManagePlugins', scale='@2x'):
        file = self.versions / version / 'content/studio_svg_textures/Shared/WidgetIcons' \
            / theme / size / f'{resource}{scale}.png'
        file.parent.mkdir(parents=True, exist_ok=True)
        file.write_bytes(b'untouched Studio artwork')
        return file

    def choose(self, action='Manage Plugins', dark=True):
        result = subprocess.run([self.java, '-cp', self.compiled.name, 'PluginIconTest',
                                 str(self.versions), action, str(dark).lower()],
                                capture_output=True, text=True, timeout=10)
        self.assertEqual(result.returncode, 0, result.stderr)
        return result.stdout

    def test_manage_plugins_follows_dark_and_light_theme(self):
        dark = self.asset('version-a')
        light = self.asset('version-a', theme='Light')
        self.assertEqual(self.choose(), str(dark))
        self.assertEqual(self.choose(dark=False), str(light))

    def test_folder_uses_its_own_artwork_without_recolouring(self):
        folder = self.asset('version-a', resource='PluginsFolder')
        self.assertEqual(self.choose('Plugins Folder'), str(folder))
        self.assertEqual(folder.read_bytes(), b'untouched Studio artwork')

    def test_newest_installed_version_wins(self):
        old = self.asset('version-old')
        new = self.asset('version-new')
        os.utime(self.versions / 'version-old', (100, 100))
        os.utime(self.versions / 'version-new', (200, 200))
        self.assertNotEqual(old, new)
        self.assertEqual(self.choose(), str(new))

    def test_standard_size_is_a_fallback(self):
        standard = self.asset('version-a', size='Standard')
        self.assertEqual(self.choose(), str(standard))
        large = self.asset('version-a', scale='')
        self.assertEqual(self.choose(), str(large))

    def test_hidpi_variants_are_preferred(self):
        self.asset('version-a', scale='')
        self.asset('version-a', scale='@3x')
        two = self.asset('version-a')
        self.assertEqual(self.choose(), str(two))

    def test_missing_theme_does_not_substitute_the_wrong_theme(self):
        self.asset('version-a', theme='Light')
        self.assertEqual(self.choose(), 'missing')

    def test_missing_installation_uses_the_callers_fallback(self):
        self.assertEqual(self.choose(), 'missing')

    def test_other_plugins_are_not_replaced_or_used_as_paths(self):
        self.asset('version-a')
        for action in ['Moon Animator', 'Touch UI', '../ManagePlugins', 'Manage Plugins Extra']:
            self.assertEqual(self.choose(action), 'missing')


if __name__ == '__main__':
    unittest.main()

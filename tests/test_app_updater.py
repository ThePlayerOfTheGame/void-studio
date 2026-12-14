import json
import os
import pathlib
import shutil
import subprocess
import tempfile
import unittest

ROOT = pathlib.Path(__file__).resolve().parent.parent
MANIFEST = ROOT / "studio/src/main/AndroidManifest.xml"
UPDATE_PATHS = ROOT / "studio/src/main/res/xml/update_paths.xml"
GEAR_ICON = ROOT / "studio/src/main/res/drawable/ic_settings_gear.xml"
UPDATER = ROOT / "studio/src/main/java/player/studiodroid/home/AppUpdater.java"
HOME = ROOT / "studio/src/main/java/player/studiodroid/home/HomeActivity.java"


def version_check_source():
    """AppUpdater's version comparison on its own (no Android in it), as a program that answers cases."""
    text = UPDATER.read_text(encoding="utf-8")
    patterns = [line for line in text.splitlines() if "static final Pattern " in line]
    start = text.index("static boolean isNewer(")
    end = text.index("private static String safeApkFileName(")
    return "\n".join([
        "import java.util.*;",
        "import java.util.regex.*;",
        "public class Versions {",
        *patterns,
        text[start:end],
        "public static void main(String[] a) {",
        "    for (int i = 0; i < a.length; i += 6)",
        "        System.out.println(isNewer(a[i], Long.parseLong(a[i + 1]), a[i + 2], a[i + 3], a[i + 4],",
        "                Boolean.parseBoolean(a[i + 5])));",
        "}",
        "}",
    ])


class AppUpdaterTests(unittest.TestCase):
    def test_manifest_has_install_permission_and_file_provider(self):
        text = MANIFEST.read_text(encoding="utf-8")
        self.assertIn("android.permission.REQUEST_INSTALL_PACKAGES", text)
        self.assertIn("androidx.core.content.FileProvider", text)
        self.assertIn("${applicationId}.updates", text)
        self.assertIn("@xml/update_paths", text)
        self.assertTrue(UPDATE_PATHS.is_file())
        self.assertIn('path="updates/"', UPDATE_PATHS.read_text(encoding="utf-8"))

    def test_updater_targets_void_studio_github_repo(self):
        text = UPDATER.read_text(encoding="utf-8")
        self.assertIn("https://github.com/ThePlayerOfTheGame/void-studio", text)
        self.assertIn("https://api.github.com/repos/ThePlayerOfTheGame/void-studio/releases/latest", text)
        self.assertIn("https://api.github.com/repos/ThePlayerOfTheGame/void-studio/releases?per_page=10", text)
        self.assertIn("SHA-256", text)
        self.assertIn("application/vnd.android.package-archive", text)
        self.assertIn("canRequestPackageInstalls()", text)
        self.assertIn("getBoolean(KEY_AUTO_UPDATE, true)", text)

    def test_home_activity_has_top_right_gear_and_settings_dialog(self):
        self.assertTrue(GEAR_ICON.is_file())
        text = HOME.read_text(encoding="utf-8")
        self.assertIn("R.drawable.ic_settings_gear", text)
        self.assertIn("Gravity.TOP | Gravity.END", text)
        self.assertIn("showAppSettingsDialog()", text)
        self.assertIn('"Auto-update"', text)
        self.assertIn('"Include pre-releases"', text)
        self.assertIn("AppUpdater.maybeCheck(this);", text)
        self.assertIn("AppUpdater.RELEASES_PAGE_URL", text)

    def test_version_code_read_works_on_android_8(self):
        # PackageInfo.getLongVersionCode() is Android 9; the app installs on 8.
        for source in (UPDATER, HOME):
            text = source.read_text(encoding="utf-8")
            self.assertNotIn("info.getLongVersionCode()", text, source.name)
            self.assertIn("PackageInfoCompat", text, source.name)

    def test_only_a_newer_release_is_offered(self):
        home = os.environ.get("JAVA_HOME")
        javac = str(pathlib.Path(home) / "bin/javac") if home else shutil.which("javac")
        java = str(pathlib.Path(home) / "bin/java") if home else shutil.which("java")
        if not javac or not java:
            self.skipTest("needs a JDK")
        installed = ("0.3.4-void-prerelease", 48)
        # (tag, title, notes, marked pre-release on GitHub) -> offered?
        cases = [
            # A dated test build whose notes name the installed version and build: nothing new.
            (("test-2026-12-12", "Void Studio Test Build (2026-12-12)", "Void Studio 0.3.4, build 48", True), False),
            (("test-2027-01-05", "Void Studio Test Build", "Void Studio 0.3.4, build 49", True), True),
            (("v0.3.4", "0.3.4", "", False), True),                        # final after its pre-release
            (("v0.3.4", "0.3.4 prerelease", "build 48", True), False),     # GitHub's mark, no suffix
            (("v0.3.5", "0.3.5", "", True), True),
            (("v0.3.3", "0.3.3", "Android build 99", False), False),
            (("nightly", "Nightly", "Fixes a crash in 0.3.2", False), False),
        ]
        with tempfile.TemporaryDirectory() as directory:
            source = pathlib.Path(directory) / "Versions.java"
            source.write_text(version_check_source(), encoding="utf-8")
            subprocess.run([javac, "-d", directory, str(source)], check=True, capture_output=True)
            args = []
            for (tag, title, notes, prerelease), _ in cases:
                args += [installed[0], str(installed[1]), tag, title, notes, str(prerelease).lower()]
            answers = subprocess.run([java, "-cp", directory, "Versions", *args], check=True,
                                     capture_output=True, text=True).stdout.split()
        self.assertEqual([json.loads(answer) for answer in answers], [wanted for _, wanted in cases],
                         [release for release, _ in cases])


if __name__ == "__main__":
    unittest.main()

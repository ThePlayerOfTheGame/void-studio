import os
import pathlib
import shutil
import subprocess
import tempfile
import unittest

ROOT = pathlib.Path(__file__).resolve().parent.parent
REPORT = ROOT / "studio/src/main/java/player/studiodroid/runtime/SignInReport.java"
HOME = ROOT / "studio/src/main/java/player/studiodroid/home/HomeActivity.java"
SETUP = ROOT / "studio/src/main/assets/scripts/setup.sh"


def filter_helper_source():
    text = REPORT.read_text(encoding="utf-8")
    start = text.index("public static boolean isLoadingNoise(")
    end = text.index("private static void section(")
    return "\n".join([
        "public class NoiseCheck {",
        text[start:end],
        "public static void main(String[] args) {",
        "    String raw = String.join(\"\\n\",",
        "        \"[studio-droid] unpacking Soda\",",
        "        \"Failed to open /etc/machine-id, error No such file or directory.\",",
        "        \"[BOX64] Error initializing native libGL.so.1 (last dlerror is libGL.so.1: cannot open shared object file)\",",
        "        \"[BOX64] Error initializing native libSDL2-2.0.so.0 (last dlerror is ...)\",",
        "        \"[BOX64] Error initializing native libusb-1.0.so.0 (last dlerror is ...)\",",
        "        \"wineserver: using server-side synchronization.\",",
        "        \"proot warning: can't sanitize binding\",",
        "        \"0024:fixme:ntdll:NtQuerySystemInformation stub\",",
        "        \"[studio-droid] setup failed: real error\");",
        "    String got = filterLogForDisplay(raw);",
        "    String want = \"[studio-droid] unpacking Soda\\n[studio-droid] setup failed: real error\";",
        "    if (!got.equals(want)) throw new AssertionError(\"got=\" + got);",
        "    if (isLoadingNoise(\"[BOX64] Error initializing native libvulkan.so.1\"))",
        "        throw new AssertionError(\"should not hide libvulkan error\");",
        "    System.out.println(\"OK\");",
        "}",
        "}",
    ])


class LogNoiseFilterTests(unittest.TestCase):
    def test_setup_creates_machine_id(self):
        text = SETUP.read_text(encoding="utf-8")
        self.assertIn("ensure_machine_id", text)
        self.assertIn("/etc/machine-id", text)
        subprocess.run(["bash", "-n", str(SETUP)], check=True)

    def test_home_activity_filters_last_line_and_details(self):
        text = HOME.read_text(encoding="utf-8")
        self.assertIn("SignInReport.isLoadingNoise(l)", text)
        self.assertIn("SignInReport.filterLogForDisplay(", text)

    def test_filter_strips_harmless_warnings_only(self):
        home = os.environ.get("JAVA_HOME")
        javac = str(pathlib.Path(home) / "bin/javac") if home else shutil.which("javac")
        java = str(pathlib.Path(home) / "bin/java") if home else shutil.which("java")
        if not javac or not java:
            self.skipTest("needs a JDK")
        with tempfile.TemporaryDirectory() as directory:
            source = pathlib.Path(directory) / "NoiseCheck.java"
            source.write_text(filter_helper_source(), encoding="utf-8")
            subprocess.run([javac, "-d", directory, str(source)], check=True, capture_output=True)
            res = subprocess.run([java, "-cp", directory, "NoiseCheck"], check=True, capture_output=True, text=True)
            self.assertEqual(res.stdout.strip(), "OK")


if __name__ == "__main__":
    unittest.main()

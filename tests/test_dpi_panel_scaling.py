import os
import pathlib
import shutil
import subprocess
import sys
import tempfile
import types
import unittest
from unittest.mock import patch

ROOT = pathlib.Path(__file__).resolve().parent.parent
sys.path.insert(0, str(ROOT / "studio/src/main/assets/scripts"))
import fill  # noqa: E402

RUNTIME = ROOT / "studio/src/main/java/player/studiodroid/runtime/Runtime.java"


def dpi_helper_source():
    text = RUNTIME.read_text(encoding="utf-8")
    start = text.index("static int studioDpiFor(")
    end = text.index("public static int studioDpi(")
    return "\n".join([
        "public class DpiCheck {",
        text[start:end],
        "public static void main(String[] args) {",
        "    if (studioDpiFor(420, true) != 96) throw new AssertionError(\"420 compact\");",
        "    if (studioDpiFor(450, true) != 96) throw new AssertionError(\"450 compact\");",
        "    if (studioDpiFor(600, true) != 96) throw new AssertionError(\"600 compact\");",
        "    if (studioDpiFor(640, true) != 96) throw new AssertionError(\"640 compact cap\");",
        "    if (studioDpiFor(450, false) != 168) throw new AssertionError(\"450 tablet\");",
        "    System.out.println(\"OK\");",
        "}",
        "}",
    ])


class DpiPanelScalingTests(unittest.TestCase):
    def test_tool_chrome_and_min_height_scale_with_sd_dpi(self):
        with patch.dict(os.environ, {"SD_DPI": "96"}):
            self.assertEqual(fill.tool_chrome(), (2, 24))
            self.assertEqual(fill.tool_min_h(), 616)
        with patch.dict(os.environ, {"SD_DPI": "168"}):
            self.assertEqual(fill.tool_chrome(), (4, 42))
            self.assertEqual(fill.tool_min_h(), 1078)

    def test_tool_surface_recognizes_explorer_at_high_dpi(self):
        with patch.dict(os.environ, {"SD_DPI": "168"}):
            cw, ch = fill.tool_chrome()
            size = (520, 1080)
            w = types.SimpleNamespace(x=0, y=ch, w=size[0] - cw, h=size[1] - ch)
            with patch.dict(fill.TOOL_WINDOW, size=size, row=1160):
                self.assertTrue(fill.tool_surface(w))

    def test_compact_qt_coordinates_match_x_pixels_even_at_high_density(self):
        text = RUNTIME.read_text(encoding="utf-8")
        self.assertIn("lowMemoryDevice(ctx) || !isTablet(ctx)", text)
        home = os.environ.get("JAVA_HOME")
        javac = str(pathlib.Path(home) / "bin/javac") if home else shutil.which("javac")
        java = str(pathlib.Path(home) / "bin/java") if home else shutil.which("java")
        if not javac or not java:
            self.skipTest("needs a JDK")
        with tempfile.TemporaryDirectory() as directory:
            source = pathlib.Path(directory) / "DpiCheck.java"
            source.write_text(dpi_helper_source(), encoding="utf-8")
            subprocess.run([javac, "-d", directory, str(source)], check=True, capture_output=True)
            res = subprocess.run([java, "-cp", directory, "DpiCheck"], check=True, capture_output=True, text=True)
            self.assertEqual(res.stdout.strip(), "OK")


if __name__ == "__main__":
    unittest.main()

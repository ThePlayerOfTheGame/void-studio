import re
import shutil
import subprocess
import tempfile
import unittest
from pathlib import Path

MAIN = Path(__file__).resolve().parents[1] / 'studio/src/main'
MANIFEST = MAIN / 'AndroidManifest.xml'
OVERLAY = MAIN / 'java/player/studiodroid/overlay/MobileOverlay.java'


class VirtualDisplayTest(unittest.TestCase):
    def test_every_screen_may_open_on_an_untrusted_virtual_display(self):
        # Android 11 moved the ones without it from scrcpy's window to the phone's own screen.
        for activity in re.findall(r'<activity\b[^>]*>', MANIFEST.read_text()):
            if '.runtime.LinkActivity' not in activity:   # (no window of its own)
                self.assertIn('android:allowEmbedded="true"', activity)

    @unittest.skipUnless(shutil.which('java'), 'needs a JDK')
    def test_desktop_mode_is_enlarged_for_the_display_it_is_on(self):
        method = re.search(r'    static int desktopScale\(.*?\n    }\n', OVERLAY.read_text(), re.S)[0]
        cases = [(1080, 440, True), (720, 280, True), (2000, 440, True),       # phones: as before
                 (1374, 200, False), (480, 200, False), (1080, 160, False),    # a PC window of any size: Studio's own
                 (2160, 320, False), (1080, 440, False)]                       # a dense monitor
        calls = ''.join('System.out.println(desktopScale(%d, %d, %s));' % (a, b, str(c).lower()) for a, b, c in cases)
        with tempfile.TemporaryDirectory() as tmp:
            source = Path(tmp) / 'Scale.java'
            source.write_text('class Scale {\n%s\npublic static void main(String[] a) {%s}\n}' % (method, calls))
            out = subprocess.run(['java', str(source)], capture_output=True, text=True, check=True).stdout
        self.assertEqual([int(n) for n in out.split()], [150, 130, 220, 100, 100, 100, 160, 220])

    @unittest.skipUnless(shutil.which('java'), 'needs a JDK')
    def test_mobile_mode_draws_as_many_pixels_an_inch_as_on_the_phone(self):
        # At the phone's 40%, Play's own buttons were 2.5 times too big in a PC window.
        runtime = (MAIN / 'java/player/studiodroid/runtime/Runtime.java').read_text()
        method = re.search(r'    static int screenScale\(.*?\n    }\n', runtime, re.S)[0]
        cases = [(40, 440, 440), (40, 440, 374), (60, 440, 540),   # the phone, at any "Display size": as chosen
                 (40, 440, 200), (60, 440, 200), (10, 440, 200), (100, 440, 160),
                 (50, 280, 280), (40, 440, 0)]
        calls = ''.join('System.out.println(screenScale(%d, %d, %d));' % c for c in cases)
        with tempfile.TemporaryDirectory() as tmp:
            source = Path(tmp) / 'Scale.java'
            source.write_text('class Scale {\n%s\npublic static void main(String[] a) {%s}\n}' % (method, calls))
            out = subprocess.run(['java', str(source)], capture_output=True, text=True, check=True).stdout
        self.assertEqual([int(n) for n in out.split()], [40, 40, 60, 88, 100, 22, 100, 50, 40])


if __name__ == '__main__':
    unittest.main()

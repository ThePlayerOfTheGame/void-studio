"""Desktop mode leaves out the optional built-in plugins by itself when memory is short as it starts."""
import re
import shutil
import subprocess
import tempfile
import unittest
from pathlib import Path

JAVA = Path(__file__).resolve().parents[1] / 'studio/src/main/java/player/studiodroid'


class DesktopMemoryTest(unittest.TestCase):
    @unittest.skipUnless(shutil.which('java'), 'needs a JDK')
    def test_free_memory_and_swap_decide(self):
        runtime = (JAVA / 'runtime/Runtime.java').read_text()
        method = re.search(r'    static boolean desktopShort\(.*?\n    }\n', runtime, re.S)[0]
        needs = re.search(r'static final int DESKTOP_NEEDS_MB = \d+;', runtime)[0]
        cases = [(2417, 2275, False), (4300, 3500, False), (7000, 0, False), (4300, 0, False),
                 (4300, 3500, True), (None, None, False)]   # the POCO F1; 8 GB with and without swap; pressed before; unread
        calls = ''
        for free, swap, ran in cases:
            lines = [] if free is None else ['MemTotal: 9999999 kB', f'MemAvailable: {free * 1024} kB',
                                             'SwapTotal: 9999999 kB', f'SwapFree:   {swap * 1024} kB']
            listed = ', '.join(f'"{line}"' for line in lines)
            calls += f'System.out.println(desktopShort(java.util.Arrays.asList({listed}), {str(ran).lower()}));\n'
        with tempfile.TemporaryDirectory() as tmp:
            source = Path(tmp) / 'Short.java'
            source.write_text(f'class Short {{\n{needs}\n{method}\npublic static void main(String[] a) {{{calls}}}\n}}')
            out = subprocess.run(['java', str(source)], capture_output=True, text=True, check=True).stdout
        self.assertEqual(out.split(), ['true', 'false', 'false', 'true', 'true', 'false'])

    def test_only_a_desktop_start_is_checked_and_its_switch_turns_it_off(self):
        runtime = (JAVA / 'runtime/Runtime.java').read_text()
        self.assertIn('if (mobile || !autoTrimDesktop(ctx) ||', runtime)
        service = (JAVA / 'runtime/RuntimeService.java').read_text()
        self.assertLess(service.index('Runtime.checkDesktopMemory(this, MobileOverlay.enabled)'),
                        service.index('Runtime.script(this, false, "studio.sh", "run")'))
        self.assertIn('Runtime.setAutoTrimDesktop(this, on)', (JAVA / 'settings/StudioSettingsActivity.java').read_text())


if __name__ == '__main__':
    unittest.main()

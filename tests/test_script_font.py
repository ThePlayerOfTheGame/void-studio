import json
import sys
import tempfile
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / 'studio/src/main/assets/scripts'))
import studiosettings  # noqa: E402

SETTINGS = ('<x><QFont name="CommandBarFont">Fira Mono,10,-1</QFont>'
            '<QFont name="Font">Fira Mono,15,-1,5,50,0,0,0,0,0</QFont>'
            '<QFont name="Output Font">Fira Mono,10,-1</QFont></x>')


class ScriptFontTests(unittest.TestCase):
    def setUp(self):
        self.root = Path(tempfile.mkdtemp())
        self.file = self.root / 'GlobalSettings_13.xml'
        self.file.write_text(SETTINGS)

    def size(self):
        return int(self.file.read_text().split('name="Font">Fira Mono,')[1].split(',')[0])

    def test_mobile_gets_its_own_size_and_desktop_gets_its_back(self):
        studiosettings.set_script_font(self.root, True)
        self.assertEqual(self.size(), studiosettings.SCRIPT_FONT_MOBILE)
        studiosettings.set_script_font(self.root, False)
        self.assertEqual(self.size(), 15)

    def test_a_pinched_size_is_kept_for_its_view(self):
        studiosettings.set_script_font(self.root, True)
        self.file.write_text(self.file.read_text().replace('Fira Mono,%d' % studiosettings.SCRIPT_FONT_MOBILE, 'Fira Mono,9'))   # a pinch, saved by Studio
        studiosettings.set_script_font(self.root, False)
        self.assertEqual(self.size(), 15)
        studiosettings.set_script_font(self.root, True)
        self.assertEqual(self.size(), 9)
        self.assertEqual(json.loads((self.root / studiosettings.SCRIPT_FONT_SAVED).read_text())['desktop'], 15)

    def test_a_new_default_replaces_the_size_kept_for_the_old_one(self):
        (self.root / studiosettings.SCRIPT_FONT_SAVED).write_text('{"view": "desktop", "desktop": 15, "mobile": 12}')
        studiosettings.set_script_font(self.root, True)
        self.assertEqual(self.size(), studiosettings.SCRIPT_FONT_MOBILE)
        self.file.write_text(self.file.read_text().replace('Fira Mono,%d' % studiosettings.SCRIPT_FONT_MOBILE,
                                                           'Fira Mono,9'))   # then pinched: kept from now on
        studiosettings.set_script_font(self.root, False)
        studiosettings.set_script_font(self.root, True)
        self.assertEqual(self.size(), 9)

    def test_a_fractional_size_is_read(self):
        self.file.write_text(SETTINGS.replace('Fira Mono,15,', 'Fira Mono,7.5,'))
        studiosettings.set_script_font(self.root, True)
        self.assertEqual(self.size(), studiosettings.SCRIPT_FONT_MOBILE)

    def test_only_the_script_editor_font_changes(self):
        studiosettings.set_script_font(self.root, True)
        text = self.file.read_text()
        self.assertIn('CommandBarFont">Fira Mono,10,', text)
        self.assertIn('Output Font">Fira Mono,10,', text)

    def test_tablet_uses_tablet_default_font(self):
        studiosettings.set_script_font(self.root, True, studiosettings.SCRIPT_FONT_TABLET)
        self.assertEqual(self.size(), studiosettings.SCRIPT_FONT_TABLET)
        self.assertEqual(studiosettings.SCRIPT_FONT_TABLET, 10)
        self.assertEqual(studiosettings.SCRIPT_FONT_MOBILE, 8)


if __name__ == '__main__':
    unittest.main()

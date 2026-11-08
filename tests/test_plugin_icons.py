"""The Plugins bar's icons, read from the plugins' own code and matched to Studio's Plugins menu."""
import importlib.util
from pathlib import Path
import tempfile
import unittest

SCRIPTS = Path(__file__).resolve().parents[1] / 'studio/src/main/assets/scripts'
spec = importlib.util.spec_from_file_location('pluginicons', SCRIPTS / 'pluginicons.py')
icons = importlib.util.module_from_spec(spec)
spec.loader.exec_module(icons)


def buttons(code):
    with tempfile.NamedTemporaryFile('w', suffix='.lua', delete=False) as f:
        f.write(code)
    return icons.plugin_buttons(f.name)


def menu(toolbar, *names):
    return [{'name': toolbar, 'submenu': True, 'items': [{'name': n} for n in names]}]


class PluginIconTests(unittest.TestCase):
    def test_literal_icons(self):
        found = icons.match(menu('Tools', 'Resize', 'Move'), [buttons('''
            local bar = plugin:CreateToolbar("Tools")
            bar:CreateButton("Resize", "Scale it", "rbxassetid://111")
            bar:CreateButton("Move", "Move it", "http://www.roblox.com/asset/?id=222")''')])
        self.assertEqual(found, {'Tools': {'Resize': 'rbxassetid://111',
                                           'Move': 'http://www.roblox.com/asset/?id=222'}})

    def test_names_set_elsewhere(self):
        found = icons.match(menu("Flub's toolbox", 'Studio Essentials'), [buttons('''
            local name, hint, icon = "Studio Essentials", "Tools", "rbxassetid://333"
            local bar = plugin:CreateToolbar("Flub's toolbox") local button = bar:CreateButton(name, hint, icon)''')])
        self.assertEqual(found, {"Flub's toolbox": {'Studio Essentials': 'rbxassetid://333'}})

    def test_icon_beside_its_buttons_name(self):
        found = icons.match(menu('Celestial Body Dragger', 'Drag Sun', 'Drag Moon'), [buttons('''
            local bodies = {
                {Name = "Sun"; Icon = "rbxassetid://444"};
                {Name = "Moon"; Icon = "rbxassetid://555"};
            }
            local toolbar = plugin:CreateToolbar("Celestial Body Dragger")
            for _, body in bodies do toolbar:CreateButton("Drag " .. body.Name, "", body.Icon) end''')])
        self.assertEqual(found, {'Celestial Body Dragger': {'Drag Sun': 'rbxassetid://444',
                                                            'Drag Moon': 'rbxassetid://555'}})

    def test_caption_with_rule_and_theme_table(self):
        found = icons.match(menu('Moon Animator 2', 'Moon\nAnimator\n------------', 'Convert'), [buttons('''
            local icons = {convert = {dark = "rbxassetid://777", light = "rbxassetid://666"}}
            local bar = plugin:CreateToolbar("Moon Animator 2")
            bar:CreateButton("", "Moon\\nAnimator\\n------------", "rbxassetid://888")
            bar:CreateButton("Convert", "", icons.convert[theme])''')])
        self.assertEqual(found, {'Moon Animator 2': {'Moon Animator': 'rbxassetid://888',
                                                     'Convert': 'rbxassetid://666'}})

    def test_lz4_block(self):
        # "abcabcabcabc": 3 literals, then a 9-byte match at offset 3; then the 0-length last literal run.
        self.assertEqual(icons.lz4_block(bytes([0x35]) + b'abc' + bytes([3, 0])), b'abcabcabcabc')


if __name__ == '__main__':
    unittest.main()

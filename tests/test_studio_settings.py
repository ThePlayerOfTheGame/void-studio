import importlib.util
import json
from pathlib import Path
import tempfile
import unittest
from trim_arms import kept_by_default, trim_arm

ROOT = Path(__file__).resolve().parents[1]
SOURCE = ROOT / 'studio/src/main/assets/scripts/studiosettings.py'
spec = importlib.util.spec_from_file_location('studio_settings', SOURCE)
settings = importlib.util.module_from_spec(spec)
spec.loader.exec_module(settings)


class StudioSettingsTests(unittest.TestCase):
    def test_enables_default_and_every_known_account_without_losing_preferences(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            (root / '123').mkdir()
            assistant = root / 'AssistantSettings'
            assistant.mkdir()
            existing = {'mcp-server': {'enabled': False, 'other': 7}, 'unrelated': ['keep']}
            (assistant / '456.json').write_text(json.dumps(existing))
            self.assertEqual(settings.enable_mcp(root), ['0', '123', '456'])
            updated = json.loads((assistant / '456.json').read_text())
            self.assertEqual(updated, {**existing, 'mcp-server': {'enabled': True, 'other': 7}})
            self.assertEqual(settings.enable_mcp(root), [])
            self.assertFalse(list(assistant.glob('*.part')))

    def test_damaged_settings_are_not_overwritten(self):
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / 'AssistantSettings'
            path.mkdir()
            for user, text in [('1', '{broken'), ('2', '[]'), ('3', '{"mcp-server": []}')]:
                file = path / (user + '.json')
                file.write_text(text)
            settings.enable_mcp(directory)
            self.assertEqual((path / '1.json').read_text(), '{broken')
            self.assertEqual((path / '2.json').read_text(), '[]')
            self.assertEqual((path / '3.json').read_text(), '{"mcp-server": []}')

    def test_mobile_profile_keeps_the_mcp_integration(self):
        script = (ROOT / 'studio/src/main/assets/scripts/studio.sh').read_text()
        self.assertTrue(kept_by_default(trim_arm(script, 'Assistant.rbxm')))
        self.assertRegex(script, r'profile="1[2-9]-')

    def test_mobile_profile_keeps_the_avatar_tools(self):
        # The Animation and Accessory tabs are the built-in Clip Editor and Accessory Fitting Tool panels.
        script = (ROOT / 'studio/src/main/assets/scripts/studio.sh').read_text()
        self.assertTrue(kept_by_default(trim_arm(script, 'AnimationClipEditor.rbxm')))
        self.assertTrue(kept_by_default(trim_arm(script, 'LayeredClothingEditor.rbxm')))
        lean = script[script.index("LEAN_KEEP='"):script.index("'", script.index("LEAN_KEEP='") + 11)]
        self.assertIn('AnimationClipEditor', lean)
        self.assertIn('LayeredClothingEditor', lean)

    def test_mobile_profile_keeps_the_explorer_plugin(self):
        # The EXPLORER tab is Studio's own Explorer in a window (fill.py tool_window_step).
        script = (ROOT / 'studio/src/main/assets/scripts/studio.sh').read_text()
        self.assertRegex(script, r'ExplorerPlugin\.rbxm[|)]')

    def test_edit_quality_is_inserted_into_render_settings_when_the_token_is_absent(self):
        text = (
            '<roblox>\n'
            '\t<Item class="UserGameSettings" referent="RBX1">\n'
            '\t\t<Properties>\n'
            '\t\t\t<token name="SavedQualityLevel">0</token>\n'
            '\t\t</Properties>\n'
            '\t</Item>\n'
            '\t<Item class="RenderSettings" referent="RBX2">\n'
            '\t\t<Properties>\n'
            '\t\t\t<int name="AutoFRMLevel">0</int>\n'
            '\t\t</Properties>\n'
            '\t</Item>\n'
            '</roblox>\n'
        )
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            path = root / 'GlobalSettings_13.xml'
            path.write_text(text)
            self.assertEqual(settings.cap_edit_quality(root, 10), [str(path)])
            updated = path.read_text()
            render = updated[updated.index('class="RenderSettings"'):]
            self.assertIn('<token name="EditQualityLevel">10</token>', render)
            self.assertNotIn('EditQualityLevel', updated[:updated.index('class="RenderSettings"')])
            self.assertIn('<token name="SavedQualityLevel">0</token>', updated)
            self.assertEqual(settings.cap_edit_quality(root, 10), [])
            self.assertEqual(list(root.glob('*.part')), [])

    def test_edit_quality_is_not_inserted_into_user_game_settings(self):
        text = (
            '<roblox>\n'
            '\t<Item class="UserGameSettings" referent="RBX1">\n'
            '\t\t<Properties>\n'
            '\t\t\t<token name="SavedQualityLevel">0</token>\n'
            '\t\t</Properties>\n'
            '\t</Item>\n'
            '</roblox>\n'
        )
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            path = root / 'GlobalBasicSettings_13_Studio.xml'
            path.write_text(text)
            self.assertEqual(settings.cap_edit_quality(root, 10), [])
            self.assertEqual(path.read_text(), text)

    def test_automatic_edit_quality_counts_as_above_the_cap(self):
        text = (
            '<roblox>\n'
            '\t<Item class="RenderSettings" referent="RBX1">\n'
            '\t\t<Properties>\n'
            '\t\t\t<token name="EditQualityLevel">0</token>\n'
            '\t\t</Properties>\n'
            '\t</Item>\n'
            '</roblox>\n'
        )
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            path = root / 'GlobalSettings_13.xml'
            path.write_text(text)
            self.assertEqual(settings.cap_edit_quality(root, 3), [str(path)])
            self.assertIn('<token name="EditQualityLevel">3</token>', path.read_text())
            # A lower setting the user chose is kept.
            self.assertEqual(settings.cap_edit_quality(root, 10), [])
            self.assertIn('<token name="EditQualityLevel">3</token>', path.read_text())

    def test_edit_quality_lowers_an_existing_token(self):
        text = (
            '<roblox>\n'
            '\t<Item class="UserGameSettings" referent="RBX1">\n'
            '\t\t<Properties>\n'
            '\t\t\t<token name="EditQualityLevel">21</token>\n'
            '\t\t</Properties>\n'
            '\t</Item>\n'
            '</roblox>\n'
        )
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            path = root / 'GlobalSettings_13.xml'
            path.write_text(text)
            self.assertEqual(settings.cap_edit_quality(root, 10), [str(path)])
            self.assertIn('<token name="EditQualityLevel">10</token>', path.read_text())
            self.assertNotIn('>21<', path.read_text())


class DraggerGridTests(unittest.TestCase):
    TEXT = ('<roblox>\n\t<Item class="Studio" referent="RBX1">\n\t\t<Properties>\n'
            '\t\t\t<bool name="DraggerShowHoverRuler">true</bool>\n'
            '\t\t\t<bool name="DraggerShowTargetSnap">false</bool>\n'
            '\t\t</Properties>\n\t</Item>\n</roblox>\n')

    def test_mobile_turns_the_grids_off_and_desktop_restores_the_users_values(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            path = root / 'GlobalSettings_13.xml'
            path.write_text(self.TEXT)
            self.assertEqual(settings.set_dragger_grids(root, True), {'DraggerShowHoverRuler': 'false'})
            self.assertIn('"DraggerShowHoverRuler">false<', path.read_text())
            # A second mobile launch keeps the remembered value, not the forced one.
            self.assertEqual(settings.set_dragger_grids(root, True), {})
            self.assertEqual(settings.set_dragger_grids(root, False), {'DraggerShowHoverRuler': 'true'})
            self.assertEqual(path.read_text(), self.TEXT)
            self.assertFalse((root / settings.DRAGGER_GRIDS_SAVED).exists())

    def test_mobile_reloads_local_plugins_on_change_and_desktop_restores(self):
        text = self.TEXT.replace('\t\t</Properties>',
                                 '\t\t\t<bool name="ReloadLocalPluginsOnChange">false</bool>\n\t\t</Properties>')
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            path = root / 'GlobalSettings_13.xml'
            path.write_text(text)
            self.assertEqual(settings.set_plugin_reload(root, True), {'ReloadLocalPluginsOnChange': 'true'})
            self.assertIn('"ReloadLocalPluginsOnChange">true<', path.read_text())
            self.assertEqual(settings.set_plugin_reload(root, False), {'ReloadLocalPluginsOnChange': 'false'})
            self.assertEqual(path.read_text(), text)

    def test_missing_settings_file_is_left_alone(self):
        with tempfile.TemporaryDirectory() as directory:
            self.assertEqual(settings.set_dragger_grids(Path(directory), True), {})
            self.assertEqual(list(Path(directory).iterdir()), [])

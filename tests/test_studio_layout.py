import importlib.util
import os
import tempfile
import unittest
from pathlib import Path

SCRIPTS = Path(__file__).resolve().parents[1] / 'studio/src/main/assets/scripts'
spec = importlib.util.spec_from_file_location('studiolayout', SCRIPTS / 'studiolayout.py')
layout = importlib.util.module_from_spec(spec)
spec.loader.exec_module(layout)

HEAD = 'WINE REGISTRY Version 2\n\n[Software\\\\Before] 1\n"a"="\\"x\\""\n\n'
TAIL = '[Software\\\\Roblox\\\\RobloxStudio\\\\Themes] 3\n"CurrentTheme"="Dark"\n'
NAMES = ('rplg_sabuiltin_ExplorerPlugin.rbxm_ExplorerPlugin', 'propertiesWidgetPanel', 'outputWidgetPanel')


def docking(floating=(), left=100, note=''):
    """A Docking block as Studio saves it: FLOATING panels each in a window at LEFT, the others in Layout0."""
    def group(name, panels):
        return ('<Panel ID="%s" Type="2" DockCX="1">\n<Panels Count="%d">\n%s</Panels>\n</Panel>\n'
                % (name, len(panels), ''.join('<Panel ID="%s"/>\n' % p for p in panels)))
    xml = '<DockPanelLayouts note="%s">\n<Panels Count="9">\n' % note
    xml += group('Layout0', [n for n in NAMES if n not in floating])
    xml += ''.join(group('W%d' % i, ['L%d' % i]) + group('L%d' % i, [n]) for i, n in enumerate(floating))
    xml += '</Panels>\n<Windows Count="%d">\n' % len(floating)
    xml += ''.join('<Panel Type="Qtitan::DockWindow" WindowRectLeft="%d">\n<TopLayout ID="W%d"/>\n</Panel>\n' % (left, i)
                   for i in range(len(floating)))
    xml += '</Windows>\n<TopLayout ID="Layout0"/>\n</DockPanelLayouts>'
    value = xml.replace('"', '\\"').replace('\n', '\\n')
    return ('[Software\\\\Roblox\\\\RobloxStudio\\\\LayoutSettings\\\\Docking] 5\n"Revision"=dword:00000003\n\n'
            '[Software\\\\Roblox\\\\RobloxStudio\\\\LayoutSettings\\\\Docking\\\\3] 5\n"edit_"="@ByteArray(%s)"\n\n' % value)


class StudioLayoutTest(unittest.TestCase):
    def setUp(self):
        folder = tempfile.TemporaryDirectory()
        self.addCleanup(folder.cleanup)
        self.prefix = folder.name

    def reg(self, block=None):
        path = Path(self.prefix, 'user.reg')
        if block is not None:
            path.write_text(HEAD + block + TAIL)
        return path.read_text()

    def blocks(self):
        return ''.join(layout.BLOCK.findall(self.reg()))

    def test_what_mobile_mode_made(self):
        self.assertFalse(layout.made_by_mobile(docking()))
        self.assertFalse(layout.made_by_mobile(docking(NAMES[:1])))
        self.assertTrue(layout.made_by_mobile(docking(NAMES)))
        self.assertTrue(layout.made_by_mobile(docking(NAMES[2:], left=-26787)))

    def test_first_desktop_start_after_mobile_gets_studios_own_layout(self):
        self.reg(docking(NAMES, left=-26787))
        self.assertEqual(layout.switch('desktop', self.prefix), 'default')
        self.assertEqual(self.blocks(), '')
        self.assertIn('"a"="\\"x\\""', self.reg())
        self.assertIn('"CurrentTheme"="Dark"', self.reg())

    def test_each_mode_gets_its_own_back(self):
        mine = docking(NAMES[:1], note='mine')
        self.reg(mine)
        self.assertIsNone(layout.switch('desktop', self.prefix))
        self.assertIsNone(layout.switch('mobile', self.prefix))
        parked = docking(NAMES, left=-26787, note='parked')
        self.reg(parked)
        self.assertEqual(layout.switch('desktop', self.prefix), 'saved')
        self.assertEqual(self.blocks().strip(), mine.strip())
        self.assertEqual(layout.switch('mobile', self.prefix), 'saved')
        self.assertEqual(self.blocks().strip(), parked.strip())
        self.assertIn('"CurrentTheme"="Dark"', self.reg())

    def test_a_desktop_session_shown_in_mobile_mode_is_not_kept(self):
        self.reg(docking(note='mine'))
        layout.switch('desktop', self.prefix)
        layout.switch('mobile', self.prefix)
        layout.switch('desktop', self.prefix)
        self.reg(docking(NAMES, left=-26787))
        self.assertEqual(layout.switch('desktop', self.prefix), 'saved')
        self.assertIn('mine', self.blocks())

    def test_same_mode_leaves_the_registry_alone(self):
        self.reg(docking(note='mine'))
        layout.switch('desktop', self.prefix)
        before = os.stat(Path(self.prefix, 'user.reg')).st_mtime_ns
        self.assertIsNone(layout.switch('desktop', self.prefix))
        self.assertEqual(os.stat(Path(self.prefix, 'user.reg')).st_mtime_ns, before)


if __name__ == '__main__':
    unittest.main()

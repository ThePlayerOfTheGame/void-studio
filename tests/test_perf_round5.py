"""Performance round 5: batched plugin stash/restore in studio.sh (avoiding ~400+ PRoot forks)."""
from pathlib import Path
import subprocess
import tempfile
import unittest

ROOT = Path(__file__).resolve().parent.parent
STUDIO_SH = ROOT / 'studio/src/main/assets/scripts/studio.sh'


def _extract_functions():
    """Extract the plugin stash/restore functions from studio.sh without sourcing env.sh."""
    lines = STUDIO_SH.read_text().splitlines()
    start = next(i for i, l in enumerate(lines) if l.startswith('restore_mobile_plugins()'))
    end = next(i for i in range(start, len(lines)) if l_match(lines[i]))
    return '\n'.join(lines[start:end])


def l_match(line):
    return line.startswith('install_touch()')


class BatchedPluginStashTests(unittest.TestCase):
    def test_studio_sh_syntax_is_valid(self):
        res = subprocess.run(['bash', '-n', str(STUDIO_SH)], capture_output=True, text=True)
        self.assertEqual(res.returncode, 0, res.stderr)

    def test_trim_and_restore_mobile_plugins_batch_and_nested(self):
        funcs = _extract_functions()
        with tempfile.TemporaryDirectory() as tmp:
            t = Path(tmp)
            vdir = t / 'prefix/drive_c/users/user/AppData/Local/Roblox/Versions/version-1'
            b1 = vdir / 'BuiltInPlugins/Optimized_Embedded_Signature'
            b2 = vdir / 'BuiltInStandalonePlugins/Optimized_Embedded_Signature'
            nested = b1 / 'SubFolder'
            b1.mkdir(parents=True)
            b2.mkdir(parents=True)
            nested.mkdir(parents=True)
            # Kept plugins
            (b1 / 'ExplorerPlugin.rbxm').write_bytes(b'keep1')
            (b2 / 'Toolbox.rbxm').write_bytes(b'keep2')
            # Stashed plugins (top-level, space in name, and nested)
            (b1 / 'FooPlugin.rbxm').write_bytes(b'drop1')
            (b1 / 'Bar Plugin.rbxm').write_bytes(b'drop2')
            (b2 / 'Ribbon.rbxm').write_bytes(b'drop3')
            (nested / 'NestedUnused.rbxm').write_bytes(b'drop4')

            script = f"""
set -u
WINEPREFIX={t / 'prefix'}
USER=user
say() {{ :; }}
{funcs}
trim_mobile_plugins "{vdir}"
"""
            res = subprocess.run(['bash', '-c', script], capture_output=True, text=True)
            self.assertEqual(res.returncode, 0, res.stderr)
            self.assertTrue((b1 / 'ExplorerPlugin.rbxm').is_file())
            self.assertTrue((b2 / 'Toolbox.rbxm').is_file())
            self.assertFalse((b1 / 'FooPlugin.rbxm').exists())
            self.assertFalse((b1 / 'Bar Plugin.rbxm').exists())
            self.assertFalse((b2 / 'Ribbon.rbxm').exists())
            self.assertFalse((nested / 'NestedUnused.rbxm').exists())

            restore_script = f"""
set -u
WINEPREFIX={t / 'prefix'}
USER=user
say() {{ :; }}
{funcs}
restore_mobile_plugins "{vdir}"
"""
            res2 = subprocess.run(['bash', '-c', restore_script], capture_output=True, text=True)
            self.assertEqual(res2.returncode, 0, res2.stderr)
            for p in (b1 / 'FooPlugin.rbxm', b1 / 'Bar Plugin.rbxm', b2 / 'Ribbon.rbxm', nested / 'NestedUnused.rbxm'):
                self.assertTrue(p.is_file(), f'missing restored {p}')

    def test_lean_plugins_batches_moves(self):
        funcs = _extract_functions()
        with tempfile.TemporaryDirectory() as tmp:
            t = Path(tmp)
            vdir = t / 'prefix/drive_c/users/user/AppData/Local/Roblox/Versions/version-1'
            b1 = vdir / 'BuiltInPlugins/Optimized_Embedded_Signature'
            b1.mkdir(parents=True)
            (b1 / 'Ribbon.rbxm').write_bytes(b'keep')
            (b1 / 'UnusedA.rbxm').write_bytes(b'dropA')
            (b1 / 'UnusedB.rbxm').write_bytes(b'dropB')

            script = f"""
set -u
WINEPREFIX={t / 'prefix'}
USER=user
SD_LOW_MEMORY=2
say() {{ echo "$*"; }}
{funcs}
lean_plugins "{vdir}"
"""
            res = subprocess.run(['bash', '-c', script], capture_output=True, text=True)
            self.assertEqual(res.returncode, 0, res.stderr)
            self.assertTrue((b1 / 'Ribbon.rbxm').is_file())
            self.assertFalse((b1 / 'UnusedA.rbxm').exists())
            self.assertFalse((b1 / 'UnusedB.rbxm').exists())
            self.assertIn('2 built-in plugins set aside', res.stdout)

    def test_desktop_trims_only_when_asked_and_mobile_mode_trims_again_after(self):
        # Play loads every plugin again for its client and server: desktop mode filled the POCO F1's swap.
        funcs = _extract_functions()
        text = STUDIO_SH.read_text()
        start_at = text.index('        # (What desktop mode set aside goes back first')
        arms = text[start_at:text.index('    esac', start_at)]
        with tempfile.TemporaryDirectory() as tmp:
            t = Path(tmp)
            roblox = t / 'prefix/drive_c/users/user/AppData/Local/Roblox'
            vdir = roblox / 'Versions/version-1'
            b1 = vdir / 'BuiltInPlugins/Optimized_Embedded_Signature'
            ota = roblox / 'OTAPlugins/Deployed/BuiltInPlugins'
            b1.mkdir(parents=True)
            ota.mkdir(parents=True)
            every = {'Ribbon', 'ExplorerPlugin', 'FindReplaceAll', 'Debugger'}
            for name in every:
                (b1 / f'{name}.rbxm').write_text(name)
            (ota / 'Debugger_123.rbxm').write_text('ota')

            def start(mode, trim, level=1):
                res = subprocess.run(['bash', '-c', f'set -u\nWINEPREFIX={t}/prefix\nUSER=user\nSD_LOW_MEMORY={level}\n'
                                      f'SD_OPT_TRIM_PLUGINS={trim}\nsay() {{ echo "$*"; }}\n{funcs}\ndir="{vdir}"\n'
                                      f'case "{mode}" in\n{arms}\nesac\n'], capture_output=True, text=True)
                self.assertEqual((res.returncode, res.stderr), (0, ''))
                return {p.stem for p in b1.iterdir()}, len(list(ota.iterdir()))
            self.assertEqual(start('desktop', 0), (every, 1))
            self.assertEqual(start('desktop', 1), ({'Ribbon', 'ExplorerPlugin'}, 0))
            self.assertEqual(start('mobile 1 1', 1)[0], {'ExplorerPlugin'})
            self.assertEqual(start('desktop', 1), ({'Ribbon', 'ExplorerPlugin'}, 0))
            self.assertEqual(start('mobile 1 1', 0)[0], {'ExplorerPlugin'})     # switched off: not all of them back
            self.assertEqual(start('mobile 1 1', 0)[0], {'ExplorerPlugin'})
            self.assertEqual(start('desktop', 0, 2), ({'Ribbon', 'ExplorerPlugin'}, 0))  # Memory saver
            self.assertEqual(start('mobile 1 1', 0)[0], {'ExplorerPlugin'})
            self.assertEqual(start('desktop', 0), (every, 1))


class TouchPluginInstallTests(unittest.TestCase):
    def test_a_new_plugin_drops_the_old_ones_file_menu_rows(self):
        # After an app update FILE showed the old version's names until the new plugin had loaded.
        text = STUDIO_SH.read_text()
        func = 'install_touch() {' + text.split('\ninstall_touch() {', 1)[1].split('\n}\n', 1)[0] + '\n}'
        with tempfile.TemporaryDirectory() as tmp:
            t = Path(tmp)
            (t / 'scripts').mkdir()
            (t / 'version-1').mkdir()
            (t / 'scripts/classindex.py').write_text('import sys; sys.stdout.write(sys.stdin.read())')
            plugin, rows = t / 'scripts/StudioDroidTouch.luau', t / 'studio-droid-filemenu.json'
            func = (func.replace('/opt/studio-droid/scripts', str(t / 'scripts'))
                    .replace('/opt/webstudio', str(t / 'none')).replace('/tmp/studio-droid', str(t / 'studio-droid')))

            def start(source):
                plugin.write_text(source)
                rows.write_text('[]')
                res = subprocess.run(['bash', '-c', f'set -u\nWINEPREFIX={t}/prefix\nUSER=user\n{func}\n'
                                      f'install_touch "{t}/version-1"'], capture_output=True, text=True)
                self.assertEqual(res.returncode, 0, res.stderr)
                return rows.exists()
            self.assertFalse(start('return 1'))
            self.assertTrue(start('return 1'))    # the same plugin: its rows still hold
            self.assertFalse(start('return 12'))


if __name__ == '__main__':
    unittest.main()

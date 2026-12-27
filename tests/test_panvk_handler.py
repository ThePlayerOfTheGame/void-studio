"""Exercise the Studio CrashHandler timer block without touching real processes."""
import subprocess
import tempfile
import unittest
from pathlib import Path


SCRIPTS = Path(__file__).resolve().parents[1] / 'studio/src/main/assets/scripts'
BEGIN = '    # Studio starts RobloxCrashHandler.exe beside itself only to upload crash reports to Roblox.'
END = '    install_classic "$dir"'


def handler_block(source):
    begin = source.index(BEGIN)
    end = source.index(END, begin)
    return source[begin:end]


class PanVkCrashHandlerTimer(unittest.TestCase):
    def run_block(self, panvk):
        with tempfile.TemporaryDirectory() as tmp:
            d = Path(tmp)
            bindir = d / 'bin'
            bindir.mkdir()
            calls = d / 'calls.log'
            sleep = bindir / 'sleep'
            sleep.write_text('#!/bin/sh\nprintf "sleep:%s\\n" "$*" >> "$FAKE_CALL_LOG"\n')
            pkill = bindir / 'pkill'
            pkill.write_text('#!/bin/sh\nprintf "pkill:%s\\n" "$*" >> "$FAKE_CALL_LOG"\nexit 0\n')
            sleep.chmod(0o755)
            pkill.chmod(0o755)
            (d / 'RobloxCrashHandler.exe.studio-droid-off').write_text('handler')
            env = {
                'PATH': f'{bindir}:/usr/bin:/bin',
                'FAKE_CALL_LOG': str(calls),
                'dir': str(d),
            }
            if panvk is not None:
                env['SD_PANVK_ACTIVE'] = panvk
            block = handler_block((SCRIPTS / 'studio.sh').read_text())
            # Join the fake timer before inspecting its output, including the no-timer case.
            subprocess.run(['bash', '-c', block + '\nwait'], cwd=d, env=env, check=True, timeout=5)
            recorded = calls.read_text().splitlines() if calls.exists() else []
            handler = (d / 'RobloxCrashHandler.exe').read_text() if (d / 'RobloxCrashHandler.exe').exists() else None
            return recorded, handler, (d / 'RobloxCrashHandler.exe.studio-droid-off').exists()

    def test_selected_panvk_keeps_handler_alive(self):
        recorded, handler, stashed = self.run_block('1')
        self.assertEqual(recorded, [])
        self.assertEqual(handler, 'handler')
        self.assertFalse(stashed)

    def test_baseline_timer_runs_on_software_and_other_gpus(self):
        for panvk in (None, '0'):
            with self.subTest(SD_PANVK_ACTIVE=panvk):
                recorded, handler, stashed = self.run_block(panvk)
                self.assertEqual(recorded, ['sleep:30', 'pkill:-f [R]obloxCrashHandler.exe'])
                self.assertEqual(handler, 'handler')
                self.assertFalse(stashed)


if __name__ == '__main__':
    unittest.main()

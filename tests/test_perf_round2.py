"""Performance round 2 (after 05859db): the /tmp inotify watch, the touch plugin's long polls, perealign's overlay
guard and multi-file mode, the extra FEX host features, the play-test quality cap, the Wine sync probe and env.sh's
choices from it, and the static parts of the plugin/script changes."""
import importlib.util
import os
from pathlib import Path
import re
import struct
import subprocess
import sys
import tempfile
import threading
import time
import types
import unittest
from unittest import mock
from urllib.request import Request, urlopen

ROOT = Path(__file__).resolve().parents[1]
SCRIPTS = ROOT / 'studio/src/main/assets/scripts'


def load(name, file, modules=None):
    spec = importlib.util.spec_from_file_location(name, SCRIPTS / file)
    module = importlib.util.module_from_spec(spec)
    with mock.patch.dict(sys.modules, modules or {}), mock.patch.object(sys, 'path', [str(SCRIPTS)] + sys.path):
        spec.loader.exec_module(module)
    return module


tmpwatch = load('tmpwatch_round2', 'tmpwatch.py')
perealign = load('perealign_round2', 'perealign.py')
cpufeatures = load('cpufeatures_round2', 'cpufeatures.py')
studiosettings = load('studiosettings_round2', 'studiosettings.py')
winesync = load('winesync_round2', 'winesync.py')
fill = load('fill_round2', 'fill.py', {'xlib': types.ModuleType('xlib')})


class TmpWatchTests(unittest.TestCase):
    def test_counts_changes_by_name_and_wakes_waiters_and_callbacks(self):
        with tempfile.TemporaryDirectory() as directory:
            watch = tmpwatch.TmpWatch(directory)
            heard = []
            watch.on_change(('studio-droid-command',), lambda: heard.append(1))
            if not watch.start():
                self.skipTest('no inotify here')
            self.assertEqual(watch.count('studio-droid-command'), 0)
            have = watch.count('studio-droid-command')

            def write():
                time.sleep(0.1)
                part = os.path.join(directory, 'studio-droid-command.part')
                Path(part).write_text('tool:move')
                os.replace(part, os.path.join(directory, 'studio-droid-command'))
            threading.Thread(target=write).start()
            started = time.monotonic()
            now = watch.wait_for('studio-droid-command', have, 3)
            self.assertGreater(now, have)
            self.assertLess(time.monotonic() - started, 2)
            deadline = time.monotonic() + 2
            while not heard and time.monotonic() < deadline:
                time.sleep(0.01)
            self.assertTrue(heard)
            # Another file's changes leave this name's count alone.
            count = watch.count('studio-droid-command')
            Path(directory, 'studio-droid-crop').write_text('x')
            time.sleep(0.2)
            self.assertEqual(watch.count('studio-droid-command'), count)
            self.assertGreater(watch.count('studio-droid-crop'), 0)

    def test_wait_times_out_without_a_change(self):
        with tempfile.TemporaryDirectory() as directory:
            watch = tmpwatch.TmpWatch(directory)
            started = time.monotonic()
            self.assertEqual(watch.wait_for('nothing', 0, 0.2), 0)
            self.assertGreaterEqual(time.monotonic() - started, 0.15)

    def test_a_directory_that_cannot_be_watched_leaves_it_inactive(self):
        watch = tmpwatch.TmpWatch('/nonexistent/studio-droid')
        self.assertFalse(watch.start())
        self.assertFalse(watch.active)


class PluginLongPollTests(unittest.TestCase):
    """/plugincmd?wait=S&have=T,C waits for something new; without wait it answers at once (older plugins)."""

    def serve(self):
        server = fill.ThreadingHTTPServer(('127.0.0.1', 0), fill.ModeHandler)
        thread = threading.Thread(target=server.serve_forever, daemon=True)
        thread.start()
        self.addCleanup(thread.join)
        self.addCleanup(server.server_close)
        self.addCleanup(server.shutdown)
        return 'http://127.0.0.1:%d' % server.server_port

    def setUp(self):
        self.command = ['']
        def take():
            command, self.command[0] = self.command[0], ''
            return command

        for p in (mock.patch.object(fill, 'CAMERA_ZOOM', 0.0),
                  mock.patch.object(fill, 'read_command', lambda: self.command[0]),
                  mock.patch.object(fill, 'take_command', take),
                  mock.patch.object(fill, 'comment_cursor', lambda: 0),
                  mock.patch.object(fill, 'text_size_now', lambda now: 0),
                  mock.patch.object(fill.WATCH, 'active', False)):
            p.start()
            self.addCleanup(p.stop)

    def test_nothing_new_waits_until_the_deadline(self):
        url = self.serve()
        started = time.monotonic()
        with urlopen(url + '/plugincmd?wait=0.6&have=0,0', timeout=5) as response:
            self.assertEqual(response.read(), b'\nzoom 0.000000000\ntextsize 0\ncommentcursor 0\n')
        self.assertGreaterEqual(time.monotonic() - started, 0.5)

    def test_a_command_ends_the_wait(self):
        url = self.serve()

        def later():
            time.sleep(0.2)
            self.command[0] = 'tool:move'
        threading.Thread(target=later).start()
        started = time.monotonic()
        with urlopen(url + '/plugincmd?wait=5&have=0,0', timeout=8) as response:
            self.assertTrue(response.read().startswith(b'tool:move\n'))
        self.assertEqual(self.command[0], '')
        self.assertLess(time.monotonic() - started, 2)

    def test_a_camera_zoom_ends_the_wait(self):
        url = self.serve()

        def later():
            time.sleep(0.2)
            urlopen(Request(url + '/camera/zoom', data=b'0.5', method='POST'), timeout=2).close()
        threading.Thread(target=later).start()
        started = time.monotonic()
        with urlopen(url + '/plugincmd?wait=5&have=0,0', timeout=8) as response:
            self.assertIn(b'zoom 0.500000000', response.read())
        self.assertLess(time.monotonic() - started, 2)

    def test_a_different_text_size_or_cursor_answers_at_once(self):
        url = self.serve()
        started = time.monotonic()
        with urlopen(url + '/plugincmd?wait=5&have=1,0', timeout=8) as response:
            self.assertIn(b'textsize 0', response.read())
        self.assertLess(time.monotonic() - started, 1)

    def test_the_wait_is_bounded(self):
        url = self.serve()
        with mock.patch.object(fill, 'PLUGIN_WAIT_MAX', 0.3):
            started = time.monotonic()
            urlopen(url + '/plugincmd?wait=60&have=0,0', timeout=5).close()
            self.assertLess(time.monotonic() - started, 2)


class ModeLongPollTests(unittest.TestCase):
    def test_mode_waits_up_to_the_longer_bound_and_answers_a_change_at_once(self):
        with tempfile.TemporaryDirectory() as directory:
            mode, theme = Path(directory) / 'mode', Path(directory) / 'theme'
            mode.write_text('desktop')
            with mock.patch.object(fill, 'MODE', str(mode)), mock.patch.object(fill, 'THEME', str(theme)), \
                    mock.patch.object(fill, 'MODE_WAIT_MAX', 0.6), mock.patch.object(fill.WATCH, 'active', False):
                server = fill.ThreadingHTTPServer(('127.0.0.1', 0), fill.ModeHandler)
                thread = threading.Thread(target=server.serve_forever, daemon=True)
                thread.start()
                url = 'http://127.0.0.1:%d/mode?' % server.server_port
                try:
                    have = 'desktop\ntheme dark auto\n'
                    started = time.monotonic()
                    with urlopen(url + have.replace('\n', '%0A').replace(' ', '%20'), timeout=5) as r:
                        self.assertEqual(r.read().decode(), have)
                    self.assertGreaterEqual(time.monotonic() - started, 0.5)
                    started = time.monotonic()
                    with urlopen(url + 'mobile%201%202', timeout=5) as r:
                        self.assertEqual(r.read().decode(), have)
                    self.assertLess(time.monotonic() - started, 0.4)
                finally:
                    server.shutdown()
                    server.server_close()
                    thread.join()


def make_pe(sections, trailing=b'', cert=None):
    """A PE32+ with FileAlignment 0x200 (see test_perealign), optionally with bytes after its sections and a
    certificate table (its file offset and size) there."""
    pe, opt_size, page = 0x80, 240, 0x1000
    sec0 = pe + 24 + opt_size
    raw = 0x400
    headers = bytearray(raw)
    headers[0:2] = b'MZ'
    struct.pack_into('<I', headers, 0x3c, pe)
    headers[pe:pe + 4] = b'PE\0\0'
    struct.pack_into('<HH', headers, pe + 4, 0x8664, len(sections))
    struct.pack_into('<H', headers, pe + 20, opt_size)
    opt = pe + 24
    struct.pack_into('<H', headers, opt, 0x20b)
    struct.pack_into('<II', headers, opt + 32, page, 0x200)
    struct.pack_into('<I', headers, opt + 60, raw)
    struct.pack_into('<I', headers, opt + 108, 16)
    body = bytearray()
    for i, (name, rva, data) in enumerate(sections):
        o = sec0 + 40 * i
        size = (len(data) + 0x1ff) & ~0x1ff
        headers[o:o + 8] = name.ljust(8, b'\0')
        struct.pack_into('<IIII', headers, o + 8, len(data), rva, size, raw + len(body))
        body += data + bytes(size - len(data))
    image = headers + body
    if cert is not None:
        struct.pack_into('<II', image, opt + 112 + 8 * 4, len(image), len(cert))
        image += cert
    return bytes(image + trailing)


class PeOverlayTests(unittest.TestCase):
    def setUp(self):
        self.sections = [(b'.text', 0x1000, bytes(range(256)) * 20), (b'.rdata', 0x3000, b'void' * 300)]

    def test_data_past_the_sections_is_never_dropped(self):
        self.assertIsNone(perealign.realign(make_pe(self.sections, trailing=b'payload' * 100)))

    def test_a_signature_at_the_end_is_not_an_overlay(self):
        out = perealign.realign(make_pe(self.sections, cert=b'\x01' * 512))
        self.assertIsNotNone(out)

    def test_data_after_the_signature_is_an_overlay(self):
        self.assertIsNone(perealign.realign(make_pe(self.sections, cert=b'\x01' * 512, trailing=b'zip' * 50)))

    def test_a_little_zero_padding_is_not_an_overlay(self):
        self.assertIsNotNone(perealign.realign(make_pe(self.sections, trailing=bytes(64))))

    def test_several_files_with_a_minimum_size(self):
        with tempfile.TemporaryDirectory() as tmp:
            big, small, odd = (os.path.join(tmp, n) for n in ('Qt5Core.dll', 'tiny.dll', 'setup.exe'))
            Path(big).write_bytes(make_pe(self.sections))
            Path(small).write_bytes(make_pe(self.sections[:1]))
            Path(odd).write_bytes(make_pe(self.sections, trailing=b'payload' * 100))
            size = os.path.getsize(small) + 1
            run = [sys.executable, str(SCRIPTS / 'perealign.py'), '--in-place', '--min-size', str(size), big, small, odd,
                   os.path.join(tmp, 'missing.dll')]
            first = subprocess.run(run, capture_output=True, text=True)
            self.assertEqual(first.returncode, 0)
            self.assertEqual(first.stdout.splitlines(), ['realigned ' + big, 'unchanged ' + odd])
            second = subprocess.run(run, capture_output=True, text=True)
            self.assertEqual(second.stdout.splitlines(), ['unchanged ' + big, 'unchanged ' + odd])
            self.assertEqual(sorted(os.listdir(tmp)), ['Qt5Core.dll', 'setup.exe', 'tiny.dll'])


class HostFeatureTests(unittest.TestCase):
    def features(self, flags, runs=False):
        with mock.patch.object(cpufeatures, 'cpu_flags', return_value=set(flags)), \
                mock.patch.object(cpufeatures, 'runs_on_all_cores', return_value=runs), \
                mock.patch.object(cpufeatures.os, 'uname', return_value=types.SimpleNamespace(machine='aarch64')):
            return cpufeatures.main().split(',')

    def test_newer_extensions_come_from_the_kernel_list(self):
        got = self.features({'atomics', 'lrcpc', 'ilrcpc', 'asimddp', 'flagm', 'flagm2', 'frint', 'afp', 'rpres',
                             'fcma', 'pmull', 'aes', 'sha1', 'sha2', 'crc32'})
        for name in ('enableatomics', 'enablelrcpc', 'enablelrcpc2', 'enabledotprod', 'enableflagm', 'enableflagm2',
                     'enablefrintts', 'enableafp', 'enablerpres', 'enablefcma', 'enablepmull128', 'enablecrypto'):
            self.assertIn(name, got)

    def test_an_old_kernel_list_gets_dotprod_from_the_probe(self):
        # A 4.9 kernel on a Kryo 385: no asimddp/ilrcpc in the list; the cores run UDOT.
        got = self.features({'aes', 'pmull', 'sha1', 'sha2', 'crc32'}, runs=True)
        self.assertIn('enabledotprod', got)
        self.assertIn('enablelrcpc2', got)   # (the probe said LDAPUR runs too)
        self.assertNotIn('enableflagm', got)

    def test_nothing_new_is_claimed_without_evidence(self):
        got = self.features(set(), runs=False)
        self.assertEqual(got, [''])

    def test_env_sh_probe_version_was_bumped(self):
        self.assertRegex((SCRIPTS / 'env.sh').read_text(), r'probe_version=3\b')


class PlayQualityTests(unittest.TestCase):
    XML = ('<roblox>\n'
           '\t<Item class="UserGameSettings" referent="RBX1">\n'
           '\t\t<Properties>\n'
           '\t\t\t<token name="SavedQualityLevel">0</token>\n'
           '\t\t</Properties>\n'
           '\t</Item>\n'
           '\t<Item class="RenderSettings" referent="RBX2">\n'
           '\t\t<Properties>\n'
           '\t\t\t<token name="EditQualityLevel">10</token>\n'
           '\t\t</Properties>\n'
           '\t</Item>\n'
           '</roblox>\n')

    def test_cap_follows_low_memory_and_the_override(self):
        self.assertEqual(studiosettings.play_quality({}), 0)
        self.assertEqual(studiosettings.play_quality({'SD_LOW_MEMORY': '2'}), 3)
        self.assertEqual(studiosettings.play_quality({'SD_LOW_MEMORY': '2', 'SD_PLAY_QUALITY': '0'}), 0)
        self.assertEqual(studiosettings.play_quality({'SD_PLAY_QUALITY': '5'}), 5)
        self.assertEqual(studiosettings.play_quality({'SD_PLAY_QUALITY': '99'}), 10)

    def test_automatic_is_capped_and_the_render_level_inserted(self):
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / 'GlobalBasicSettings_13_Studio.xml'
            path.write_text(self.XML)
            self.assertEqual(len(studiosettings.cap_play_quality(directory, 3)), 2)
            text = path.read_text()
            self.assertIn('<token name="SavedQualityLevel">3</token>', text)
            render = text[text.index('class="RenderSettings"'):]
            self.assertIn('<token name="QualityLevel">6</token>', render)
            self.assertIn('<token name="EditQualityLevel">10</token>', render)   # the editor's cap untouched
            self.assertEqual(studiosettings.cap_play_quality(directory, 3), [])   # nothing to do again
            self.assertEqual(studiosettings.cap_play_quality(directory, 0), [])


class WineSyncTests(unittest.TestCase):
    def test_probe_answers_one_of_three(self):
        result = subprocess.run([sys.executable, str(SCRIPTS / 'winesync.py')], capture_output=True, text=True,
                                timeout=20)
        self.assertIn(result.stdout.strip(), ('none', 'fsync', 'ntsync'))

    def test_a_missing_shm_directory_is_no_fsync(self):
        lib = winesync.libc()
        self.assertFalse(winesync.shared_futex_works(lib, '/nonexistent/studio-droid-shm'))

    def sync_env(self, env, knob=None, probe='none'):
        """env.sh's Wine sync choice in a copy that reads its knob and cache from a temporary folder, with the
        probe replaced by one that answers PROBE."""
        with tempfile.TemporaryDirectory() as tmp:
            probe_script = Path(tmp) / 'probe.py'
            probe_script.write_text('print(%r)\n' % probe)
            if knob is not None:
                Path(tmp, 'knob').write_text(knob + '\n')
            text = (SCRIPTS / 'env.sh').read_text()
            text = text.replace('/root/.cache', tmp + '/cache').replace('/root/.studio-droid-winesync', tmp + '/knob')
            text = text.replace('/opt/studio-droid/scripts/winesync.py', str(probe_script))
            Path(tmp, 'env.sh').write_text(text)
            full = dict(os.environ, **dict({'SD_ENGINE': 'native'}, **env))
            for name in ('SD_WINEFSYNC', 'SD_WINENTSYNC'):
                if name not in env:
                    full.pop(name, None)
            out = subprocess.run(['bash', '-c', '. "$1" >/dev/null 2>&1; echo "$WINEFSYNC $WINENTSYNC"', 'env',
                                  str(Path(tmp, 'env.sh'))], capture_output=True, text=True, env=full, timeout=60)
            return out.stdout.strip()

    def test_env_sh_follows_the_probe_the_knob_and_the_override(self):
        if not shutil_which('bash'):
            self.skipTest('no bash')
        self.assertEqual(self.sync_env({}, probe='none'), '0 0')
        self.assertEqual(self.sync_env({}, probe='fsync'), '1 0')
        self.assertEqual(self.sync_env({}, probe='ntsync'), '0 1')
        self.assertEqual(self.sync_env({}, knob='none', probe='fsync'), '0 0')
        self.assertEqual(self.sync_env({}, knob='fsync', probe='none'), '1 0')
        self.assertEqual(self.sync_env({'SD_WINEFSYNC': '0'}, probe='fsync'), '0 0')
        self.assertEqual(self.sync_env({'SD_ENGINE': 'box64'}, probe='fsync'), '0 0')
        self.assertEqual(self.sync_env({}, probe='garbage'), '0 0')


def shutil_which(name):
    import shutil
    return shutil.which(name)


class EnvDefaultsTests(unittest.TestCase):
    def env(self, extra):
        with tempfile.TemporaryDirectory() as tmp:
            text = (SCRIPTS / 'env.sh').read_text().replace('/root/', tmp + '/root/')
            Path(tmp, 'env.sh').write_text(text)
            full = dict(os.environ, **dict({'SD_ENGINE': 'native', 'SD_WINEFSYNC': '0'}, **extra))
            out = subprocess.run(['bash', '-c', '. "$1" >/dev/null 2>&1; printf "%s\\n%s\\n%s\\n" "$DXVK_CONFIG" '
                                  '"$WINEDLLOVERRIDES" "$WEBVIEW2_ADDITIONAL_BROWSER_ARGUMENTS"', 'env',
                                  str(Path(tmp, 'env.sh'))], capture_output=True, text=True, env=full, timeout=60)
            return out.stdout.splitlines()

    def test_tabtip_webview2_and_lavapipe_defaults_on_every_tier(self):
        if not shutil_which('bash'):
            self.skipTest('no bash')
        for tier in ('0', '1', '2'):
            dxvk, dlls, webview = self.env({'SD_LOW_MEMORY': tier})
            self.assertIn('tabtip.exe=d', dlls)
            self.assertIn('--in-process-gpu', webview)
            self.assertIn('AudioServiceOutOfProcess,StorageServiceOutOfProcess', webview)
            # (No /dev/kgsl-3d0 here: lavapipe, so no pipeline libraries, once.)
            self.assertEqual(dxvk.count('dxvk.enableGraphicsPipelineLibrary=False'), 1)


class StaticChangeTests(unittest.TestCase):
    """The parts that run only inside Studio or on the phone, checked in their source."""

    def test_touch_plugin_long_polls_and_drops_identical_reposts(self):
        plugin = (SCRIPTS / 'StudioDroidTouch.luau').read_text()
        self.assertIn('/plugincmd" .. (have and "?wait=5&have=" .. have', plugin)
        self.assertNotIn('os.clock() - sentAt > 2', plugin)
        self.assertIn('if dragPartsCache and os.clock() - dragPartsAt < DRAG_PARTS_KEEP', plugin)
        self.assertIn('on(Selection.SelectionChanged, function() dragPartsCache = nil end)', plugin)
        self.assertRegex(plugin, r'APP_SCRIPT_EDITOR = false\s+if APP_SCRIPT_EDITOR then task\.spawn')

    def test_studio_sh_stamps_realign_and_the_fex_cache(self):
        script = (SCRIPTS / 'studio.sh').read_text()
        self.assertIn('.studio-droid-realigned', script)
        self.assertIn('.studio-droid-diskcache-studio', script)
        self.assertIn('EPOCHREALTIME', script)
        self.assertNotRegex(script, r'mark\(\) \{[^\n]*awk')
        self.assertIn("os.path.join(version_dir, '.studio-droid-mobile-plugins')", script)

    def test_studiomenu_has_the_fast_paths(self):
        source = (ROOT / 'tools/studiowin/studiomenu.c').read_text()
        self.assertIn('"qchecked "', source)
        self.assertIn('getAndRef@ExternalRefCountData', source)
        self.assertIn('cap_pace(self)', source)
        self.assertNotIn('recv(c, line + got, 1, 0)', source)
        self.assertIn('main_window_kept()', source)

    def test_set_flags_disables_ota_for_every_stashed_plugin(self):
        script = (SCRIPTS / 'studio.sh').read_text()
        body = re.search(r"set_flags\(\) \{\n    python3 - \"\$1/ClientSettings/ClientAppSettings.json\" <<'PY'\n(.*?)\nPY\n",
                         script, re.S).group(1)
        with tempfile.TemporaryDirectory() as tmp:
            version = Path(tmp, 'Roblox', 'Versions', 'version-1')
            stash = version / '.studio-droid-mobile-plugins' / 'BuiltInPlugins' / 'Optimized_Embedded_Signature'
            stash.mkdir(parents=True)
            (stash / 'Terrain.rbxm').write_text('')
            (stash / 'Nested').mkdir()
            (stash / 'Nested' / 'Animator.rbxm').write_text('')
            mode = Path(tmp, 'mode')
            mode.write_text('mobile 1 2')
            body = body.replace("'/tmp/studio-droid-mode'", repr(str(mode)))
            target = version / 'ClientSettings' / 'ClientAppSettings.json'
            subprocess.run([sys.executable, '-c', body, str(target)], check=True, capture_output=True, timeout=30)
            import json
            flags = json.loads(target.read_text())
            names = flags['FStringDisableOTAForPlugins'].split(',')
            for name in ('Toolbox', 'AssetManager', 'SuperTemplate', 'DeviceSimulatorToolbar', 'Terrain', 'Animator'):
                self.assertIn(name, names)


if __name__ == '__main__':
    unittest.main()

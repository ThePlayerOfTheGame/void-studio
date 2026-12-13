"""Memory and runtime performance optimizations across Wine/DXVK, Python helpers, Luau plugins,
native Lorie C/C++, and Android Java."""
import importlib.util
import io
import os
from pathlib import Path
import re
import shutil
import socket
import subprocess
import sys
import tempfile
import threading
import time
import types
import unittest
from unittest import mock

ROOT = Path(__file__).resolve().parents[1]
SCRIPTS = ROOT / 'studio/src/main/assets/scripts'
JAVA = ROOT / 'studio/src/main/java/player/studiodroid'
LORIE_JAVA = ROOT / 'lorie/src/main/java/com/termux/x11'
LORIE_CPP = ROOT / 'lorie/src/main/cpp/lorie'


def load(name, file, modules=None):
    spec = importlib.util.spec_from_file_location(name, SCRIPTS / file)
    module = importlib.util.module_from_spec(spec)
    with mock.patch.dict(sys.modules, modules or {}), mock.patch.object(sys, 'path', [str(SCRIPTS)] + sys.path):
        spec.loader.exec_module(module)
    return module


offline = load('offline_mem', 'offline.py')
tmpwatch = load('tmpwatch_mem', 'tmpwatch.py')
bridge = load('controlbridge_mem', 'controlbridge.py')
studiomcp = load('studiomcp_mem', 'studiomcp.py')
fill = load('fill_mem', 'fill.py', {'xlib': types.ModuleType('xlib')})


class EnvMemoryDefaultsTests(unittest.TestCase):
    def env(self, extra):
        with tempfile.TemporaryDirectory() as tmp:
            text = (SCRIPTS / 'env.sh').read_text().replace('/root/', tmp + '/root/')
            Path(tmp, 'env.sh').write_text(text)
            full = dict(os.environ, **dict({'SD_ENGINE': 'native', 'SD_WINEFSYNC': '0'}, **extra))
            for k in ('DXVK_LOG_LEVEL', 'DXVK_LOG_PATH', 'MESA_SHADER_CACHE_MAX_SIZE', 'LP_NUM_THREADS'):
                full.pop(k, None)
            out = subprocess.run(
                ['bash', '-c',
                 '. "$1" >/dev/null 2>&1; printf "%s\\n%s\\n%s\\n%s\\n%s\\n%s\\n%s\\n" '
                 '"$DXVK_CONFIG" "$WINEDLLOVERRIDES" "$WEBVIEW2_ADDITIONAL_BROWSER_ARGUMENTS" '
                 '"$DXVK_LOG_LEVEL" "$DXVK_LOG_PATH" "$MESA_SHADER_CACHE_MAX_SIZE" "$LP_NUM_THREADS"',
                 'env', str(Path(tmp, 'env.sh'))],
                capture_output=True, text=True, env=full, timeout=60, check=True)
            return out.stdout.splitlines()

    def test_dxvk_mesa_wine_webview_and_lavapipe_memory_knobs(self):
        if not shutil.which('bash'):
            self.skipTest('no bash')
        for tier in ('0', '1', '2'):
            dxvk, dlls, webview, log_lvl, log_path, cache_max, lp_threads = self.env({'SD_LOW_MEMORY': tier})
            self.assertIn('dxvk.trackPipelineLifetime=True', dxvk)
            self.assertIn('dxvk.enableMemoryDefrag=True', dxvk)
            self.assertIn('winemenubuilder.exe=d', dlls)
            self.assertEqual(log_lvl, 'none')
            self.assertEqual(log_path, 'none')
            self.assertEqual(cache_max, '128M')
            # No /dev/kgsl-3d0 in host tests -> lavapipe capped to 4 threads; 1 with the memory saver (tier 2).
            self.assertEqual(lp_threads, '1' if tier == '2' else '4')
            if tier in ('1', '2'):
                self.assertIn('--renderer-process-limit=1', webview)
                self.assertIn('NetworkServiceInProcess', webview)
                self.assertIn('--max-old-space-size=128', webview)


class TmpWatchFilterTests(unittest.TestCase):
    def test_unrelated_tmp_files_are_ignored_while_studio_and_registered_files_are_tracked(self):
        with tempfile.TemporaryDirectory() as tmp:
            watch = tmpwatch.TmpWatch(tmp)
            if not watch.start():
                self.skipTest('inotify unavailable')
            try:
                called = threading.Event()
                watch.on_change(('custom-registered',), called.set)
                # Write unrelated noise and a .part temp file: neither should enter self.counts.
                Path(tmp, 'wine-noise-1234').write_text('x')
                Path(tmp, 'studio-droid-crop.part').write_text('x')
                Path(tmp, 'custom-registered').write_text('ok')
                Path(tmp, 'studio-droid-mode').write_text('mobile')
                self.assertTrue(called.wait(1.0))
                deadline = time.monotonic() + 1.0
                while watch.count('studio-droid-mode') == 0 and time.monotonic() < deadline:
                    time.sleep(0.02)
                self.assertGreater(watch.count('studio-droid-mode'), 0)
                self.assertGreater(watch.count('custom-registered'), 0)
                self.assertNotIn('wine-noise-1234', watch.counts)
                self.assertNotIn('studio-droid-crop.part', watch.counts)
            finally:
                if watch.fd >= 0:
                    os.close(watch.fd)


class OfflineMemoryTests(unittest.TestCase):
    def test_cache_asset_ids_peeks_header_without_reading_binary_blobs(self):
        with tempfile.TemporaryDirectory() as tmp:
            assets_dir = Path(tmp) / 'assets'
            assets_dir.mkdir()
            # Asset 10001: large non-XML binary asset (PNG): only the first 16 bytes should be read.
            blob = assets_dir / '10001.bin'
            blob.write_bytes(b'\x89PNG\r\n\x1a\n' + b'A' * 65536)
            (assets_dir / '10001.json').write_text('{"id": 10001}')
            # Asset 10002: cached XML asset pointing to nested asset 10003 (also cached binary).
            xml_blob = assets_dir / '10002.bin'
            xml_blob.write_bytes(b'<roblox><url>rbxassetid://10003</url></roblox>')
            (assets_dir / '10002.json').write_text('{"id": 10002}')
            nested_blob = assets_dir / '10003.bin'
            nested_blob.write_bytes(b'\x89PNG\r\n\x1a\n' + b'B' * 16384)
            (assets_dir / '10003.json').write_text('{"id": 10003}')

            real_open = open
            reads = {}

            class TrackingFile:
                def __init__(self, f, path):
                    self._f, self._path = f, str(path)

                def read(self, n=-1):
                    data = self._f.read(n)
                    reads[self._path] = reads.get(self._path, 0) + len(data)
                    return data

                def __enter__(self):
                    return self

                def __exit__(self, *a):
                    self._f.close()

            def wrapped_open(path, mode='r', *a, **kw):
                f = real_open(path, mode, *a, **kw)
                return TrackingFile(f, path) if 'b' in mode else f

            with mock.patch.object(offline, '_assets_dir', return_value=str(assets_dir)), \
                 mock.patch('builtins.open', side_effect=wrapped_open):
                res = offline.cache_asset_ids([10001, 10002])
            self.assertEqual(res['alreadyCached'], 3)
            self.assertEqual(res['downloaded'], 0)
            self.assertLessEqual(reads[str(blob)], 16)
            self.assertLessEqual(reads[str(nested_blob)], 16)
            self.assertGreater(reads[str(xml_blob)], 16)

    def test_read_http_assembles_chunks_with_buffered_list(self):
        a, b = socket.socketpair()
        try:
            payload = b'x' * 50000
            raw = (b'POST /upload HTTP/1.1\r\nContent-Length: %d\r\n\r\n' % len(payload)) + payload

            def sender():
                for i in range(0, len(raw), 1024):
                    a.sendall(raw[i:i + 1024])
                a.shutdown(socket.SHUT_WR)

            t = threading.Thread(target=sender)
            t.start()
            method, target, _headers, body = offline.OfflineProxy._read_http(b)
            t.join()
            self.assertEqual((method, target), ('POST', '/upload'))
            self.assertEqual(body, payload)
        finally:
            a.close()
            b.close()

    def test_read_http_chunked_transfer_encoding(self):
        a, b = socket.socketpair()
        try:
            part1 = b'hello ' * 200
            part2 = b'world!' * 200
            raw = (b'POST /chunked HTTP/1.1\r\nTransfer-Encoding: chunked\r\n\r\n'
                   + (b'%x\r\n' % len(part1)) + part1 + b'\r\n'
                   + (b'%x\r\n' % len(part2)) + part2 + b'\r\n0\r\n\r\n')

            def sender():
                for i in range(0, len(raw), 137):
                    a.sendall(raw[i:i + 137])
                a.shutdown(socket.SHUT_WR)

            t = threading.Thread(target=sender)
            t.start()
            method, target, _headers, body = offline.OfflineProxy._read_http(b)
            t.join()
            self.assertEqual((method, target), ('POST', '/chunked'))
            self.assertEqual(body, part1 + part2)
        finally:
            a.close()
            b.close()


class ControlBridgeAndMcpCloseTests(unittest.TestCase):
    def test_single_studio_mcp_connection_is_reused_across_play_sessions(self):
        created = []

        class FakeStudio:
            timeout = 20

            def __init__(self):
                created.append(self)

        with tempfile.TemporaryDirectory() as tmp:
            controls = bridge.Controls(Path(tmp) / 'input', factory=FakeStudio, threads=False)
            controls.mode_changed(True)
            first = controls.connection()
            controls.mode_changed(False)
            controls.mode_changed(True)
            second = controls.connection()
            self.assertIs(first, second)
            self.assertEqual(len(created), 1)

    def test_studiomcp_close_escalates_to_kill_and_clears_buffer(self):
        mcp = studiomcp.StudioMCP()
        mcp.buffer = b'leftover'
        mcp.studio_id = 's1'
        proc = mock.MagicMock()
        proc.wait.side_effect = [
            subprocess.TimeoutExpired('mcp', 2),
            subprocess.TimeoutExpired('mcp', 2),
            0,
        ]
        mcp.proc = proc
        mcp.close()
        proc.terminate.assert_called_once()
        proc.kill.assert_called_once()
        self.assertIsNone(mcp.proc)
        self.assertIsNone(mcp.studio_id)
        self.assertEqual(mcp.buffer, b'')


class FillAwayAndMenuCacheTests(unittest.TestCase):
    def test_tool_window_step_skips_floaters_and_park_while_away(self):
        with tempfile.TemporaryDirectory() as tmp:
            away = Path(tmp) / 'away'
            away.write_text('1')
            with mock.patch.object(fill, 'AWAY', str(away)), \
                 mock.patch.object(fill, 'SIGNIN', str(Path(tmp) / 'nosignin')), \
                 mock.patch.object(fill, 'assistant_size_step'), \
                 mock.patch.object(fill, 'strip_layout', return_value=(400, 200, 600, 1.5, 300, 500)), \
                 mock.patch.object(fill.threading, 'Thread') as thread_cls:
                fill.FLOATER[:] = ['', 0.0, False]
                fill.TOOL_WINDOW['busy'] = False
                fill.TOOL_WINDOW['park_at'] = 0.0
                fill.tool_window_step(['mobile', '648', '1323', '1080', '2205'], (1920, 1080))
            thread_cls.assert_not_called()

    def test_studiomenu_caches_panel_manager_per_main_window(self):
        src = (ROOT / 'tools/studiowin/studiomenu.c').read_text()
        self.assertIn('cached_manager_win', src)
        self.assertIn('cached_manager_root', src)
        self.assertIn('cached_manager', src)


class StaticMemoryOptTests(unittest.TestCase):
    def test_studio_sh_prunes_stale_tmp_icons_models_and_crashpad(self):
        src = (SCRIPTS / 'studio.sh').read_text()
        self.assertIn('studio-droid-icons', src)
        self.assertIn("model-*.zip", src)
        self.assertIn('Crashpad', src)

    def test_touch_and_animators_luau_memory_hygiene(self):
        touch = (SCRIPTS / 'StudioDroidTouch.luau').read_text()
        self.assertIn('setmetatable({}, { __mode = "k" })', touch)
        self.assertIn('if not APP_SCRIPT_EDITOR then return end', touch)
        self.assertIn('if not PLAY_DM then', touch)
        self.assertIn('el.AncestryChanged:Connect', touch)

        anim = (SCRIPTS / 'StudioDroidAnimators.luau').read_text()
        self.assertIn('boostedRoots = setmetatable({}, { __mode = "k" })', anim)
        self.assertIn('root.DescendantAdded:Connect', anim)
        self.assertIn('now - eclipseStyleAt < 2.0', anim)
        self.assertIn('table.clear(boostedRoots)', anim)

    def test_native_lorie_leak_and_fastnative_fixes(self):
        buf = (LORIE_CPP / 'buffer.c').read_text()
        # refcount reset must happen after read() so the wire struct doesn't overwrite it.
        read_pos = buf.index('read(socketFd, &buffer, sizeof(buffer))')
        reset_pos = buf.index('buffer.refcount = 1;')
        self.assertGreater(reset_pos, read_pos)
        self.assertIn('munmap(buffer.desc.data, mappedSize)', buf)
        self.assertNotIn('if (outBuffer)\n            outBuffer = NULL;', buf)

        ren = (LORIE_CPP / 'renderer.cpp').read_text()
        self.assertIn('AImageReader_delete((AImageReader*) defaultReader)', ren)
        self.assertIn('glDeleteFramebuffers(1, &gpuCopyFbo)', ren)
        self.assertIn('rendererEnv->DeleteGlobalRef(thiz)', ren)
        self.assertIn('rendererEnv->DeleteGlobalRef(lorieViewClass)', ren)
        self.assertIn('pthread_cond_destroy(&stateChangeFinishCond)', ren)
        self.assertIn('glDeleteShader(vertexShader);', ren)

        lv = (LORIE_JAVA / 'LorieView.java').read_text()
        self.assertNotIn('@FastNative private native void nativeDestroy', lv)
        self.assertNotIn('@FastNative private native void surfaceChanged', lv)

    def test_android_java_trim_memory_detach_and_allocation_fixes(self):
        app = (LORIE_JAVA / 'LorieApp.java').read_text()
        self.assertIn('public static java.util.function.IntConsumer trimMemoryHook;', app)
        self.assertIn('public void onTrimMemory(int level)', app)

        main = (LORIE_JAVA / 'MainActivity.java').read_text()
        self.assertIn('public static java.util.function.Consumer<MainActivity> destroyHook;', main)
        self.assertIn('preferencesChangedRunner', main)

        tih = (LORIE_JAVA / 'input/TouchInputHandler.java').read_text()
        self.assertIn('mActivity.getApplicationContext().getSystemService(Context.DISPLAY_SERVICE)', tih)

        ov = (JAVA / 'overlay/MobileOverlay.java').read_text()
        self.assertIn('MainActivity.destroyHook = MobileOverlay::detach;', ov)
        self.assertIn('LorieApp.trimMemoryHook = MobileOverlay::onTrimMemory;', ov)
        self.assertIn('PlacesActivity.clearIconCache();', ov)
        self.assertIn('StudioLook.clearCache();', ov)

        si = (JAVA / 'input/StudioInput.java').read_text()
        self.assertIn('public void detach()', si)
        self.assertIn('scrollVelocity.recycle()', si)
        self.assertIn('float[] lastMap = new float[15];', si)

        pm = (JAVA / 'overlay/PluginMenus.java').read_text()
        self.assertIn('LruCache<String, Bitmap>', pm)
        self.assertIn('ASK_BUF', pm)
        self.assertIn('static void clearCache()', pm)
        self.assertIn('static void detach()', pm)

        ntc = (JAVA / 'input/NativeTouchClient.java').read_text()
        self.assertIn('EMPTY_POINTS', ntc)
        self.assertIn('encodeInto', ntc)


class MergedStrayWatcherAndSafeRamTests(unittest.TestCase):
    def test_studio_sh_runs_only_fill_py_not_separate_hide_stray_windows(self):
        script = (SCRIPTS / 'studio.sh').read_text()
        start_fill = script[script.index('start_fill() {'):script.index('launch_audio_bg() {')]
        self.assertIn('fill.py $WINE', start_fill)
        self.assertNotIn('hide-stray-windows.py --watch', start_fill)

    def test_watch_accepts_wine_and_stop_event_and_releases_lock(self):
        hsw = load('hsw_merged_test', 'hide-stray-windows.py')
        with tempfile.TemporaryDirectory() as tmp:
            spawned = []

            class FakeProc:
                def __init__(self, cmd):
                    spawned.append(cmd)
                    self.stdout = iter([])
                    self._rc = None

                def poll(self):
                    return self._rc

                def terminate(self):
                    self._rc = 0

                def wait(self, timeout=None):
                    self._rc = 0
                    return 0

                def kill(self):
                    self._rc = -9

            stop = threading.Event()

            def fake_scan(display, styles=None):
                stop.set()
                return ([], [])

            with mock.patch.dict(os.environ, {'XDG_RUNTIME_DIR': tmp}), \
                    mock.patch.object(hsw, 'scan', side_effect=fake_scan), \
                    mock.patch.object(hsw.subprocess, 'Popen', side_effect=lambda cmd, **kw: FakeProc(cmd)), \
                    mock.patch.object(hsw.os.path, 'exists', return_value=False):
                rc = hsw.watch(1, wine=['/opt/custom/wine'], stop_event=stop)
                self.assertEqual(rc, 0)
                self.assertEqual(len(spawned), 1)
                self.assertEqual(spawned[0][0], '/opt/custom/wine')
                self.assertIn('visibility-watch', spawned[0])
                log_text = (Path(tmp) / 'studiowin-watch.log').read_text()
                self.assertIn('helper exited with 0', log_text)

                # Lock was released on exit so a second watch() call acquires it cleanly.
                stop2 = threading.Event()
                stop2.set()
                self.assertEqual(hsw.watch(1, wine=['/opt/custom/wine'], stop_event=stop2), 0)

    def test_watch_starts_the_helper_at_sign_in_only_to_refill_the_window(self):
        hsw = load('hsw_signin_test', 'hide-stray-windows.py')
        for asked, expected in ((False, 0), (True, 1)):
            with self.subTest(asked=asked), tempfile.TemporaryDirectory() as tmp:
                spawned, stop, resize = [], threading.Event(), threading.Event()
                if asked:
                    resize.set()

                def fake_popen(cmd, **kw):
                    spawned.append(cmd)
                    return types.SimpleNamespace(stdout=iter([]), poll=lambda: 0)

                def fake_scan(display, styles=None):
                    stop.set()
                    return ([], [])

                with mock.patch.dict(os.environ, {'XDG_RUNTIME_DIR': tmp}), \
                        mock.patch.object(hsw, 'scan', side_effect=fake_scan), \
                        mock.patch.object(hsw.subprocess, 'Popen', side_effect=fake_popen), \
                        mock.patch.object(hsw.os.path, 'exists', return_value=True):   # signing in
                    self.assertEqual(hsw.watch(1, wine=['wine'], stop_event=stop, resize=resize), 0)
                self.assertEqual(len(spawned), expected)

    def test_fill_start_stray_watcher_opens_own_display_and_restarts(self):
        opened, closed, watched = [], [], []
        stop = threading.Event()

        class FakeX:
            def XOpenDisplay(self, name):
                val = 100 + len(opened)
                opened.append(val)
                return val

            def XCloseDisplay(self, disp):
                closed.append(disp.value)

        fake_hsw = types.SimpleNamespace(X=FakeX())

        def fake_watch(disp, wine=None, stop_event=None, resize=None):
            self.assertIs(resize, fill.REFILL_WANTED)
            watched.append((disp.value, list(wine or [])))
            if len(watched) >= 2:
                stop_event.set()
            return 0

        fake_hsw.watch = fake_watch
        with mock.patch.object(fill, '_load_stray_watcher', return_value=fake_hsw), \
                mock.patch.object(fill, 'studio_running', return_value=True):
            t = fill.start_stray_watcher(['/opt/soda/bin/wine'], stop)
            t.join(timeout=5)
            self.assertFalse(t.is_alive())
        self.assertEqual(len(watched), 2)
        self.assertEqual(watched[0][1], ['/opt/soda/bin/wine'])
        self.assertEqual(opened, closed)

    def test_env_malloc_arena_max_and_spoolsv_and_box64_daemons(self):
        if not shutil.which('bash'):
            self.skipTest('no bash')
        with tempfile.TemporaryDirectory() as tmp:
            text = (SCRIPTS / 'env.sh').read_text().replace('/root/', tmp + '/root/')
            Path(tmp, 'env.sh').write_text(text)
            for tier, expected_arena in (('0', '4'), ('1', '2'), ('2', '1')):
                full = dict(os.environ, SD_ENGINE='native', SD_WINEFSYNC='0', SD_LOW_MEMORY=tier)
                full.pop('MALLOC_ARENA_MAX', None)
                out = subprocess.run(
                    ['bash', '-c', '. "$1" >/dev/null 2>&1; printf "%s\\n%s\\n" "$MALLOC_ARENA_MAX" "$WINEDLLOVERRIDES"',
                     'env', str(Path(tmp, 'env.sh'))],
                    capture_output=True, text=True, env=full, timeout=60, check=True)
                arena, dlls = out.stdout.splitlines()
                self.assertEqual(arena, expected_arena)
                self.assertIn('spoolsv.exe=d', dlls)
                self.assertIn('winemenubuilder.exe=d', dlls)

        rc = (SCRIPTS / 'box64-daemons.rc').read_text()
        for helper in ('spoolsv.exe', 'termsv.exe', 'tabtip.exe', 'winemenubuilder.exe',
                       'winedbg.exe', 'winebrowser.exe', 'regedit.exe'):
            self.assertIn(f'[{helper}]\nBOX64_DYNAREC=0', rc)
        self.assertNotIn('[RobloxStudioBeta.exe]', rc)
        self.assertNotIn('[wineserver]', rc)

    def test_env_box64_low_memory_jit_knobs_only_on_tier2(self):
        if not shutil.which('bash'):
            self.skipTest('no bash')
        with tempfile.TemporaryDirectory() as tmp:
            text = (SCRIPTS / 'env.sh').read_text().replace('/root/', tmp + '/root/')
            Path(tmp, 'env.sh').write_text(text)
            for tier in ('0', '1', '2'):
                full = dict(os.environ, SD_ENGINE='box64', SD_WINEFSYNC='0', SD_LOW_MEMORY=tier)
                for k in ('BOX64_DYNAREC_BIGBLOCK', 'BOX64_DYNAREC_FORWARD', 'BOX64_DYNAREC_CALLRET',
                          'BOX64_DYNAREC_STRONGMEM', 'BOX64_DYNAREC_WEAKBARRIER', 'BOX64_DYNAREC_SAFEFLAGS',
                          'BOX64_DYNAREC_FASTNAN', 'BOX64_DYNAREC_FASTROUND', 'BOX64_DYNAREC_X87DOUBLE',
                          'BOX64_DYNAREC_PURGE', 'BOX64_DYNAREC_PURGE_AGE', 'BOX64_DYNACACHE', 'BOX64_AVX'):
                    full.pop(k, None)
                out = subprocess.run(
                    ['bash', '-c', '. "$1" >/dev/null 2>&1; printf "%s|%s|%s|%s|%s|%s|%s|%s|%s|%s|%s|%s|%s\\n" '
                     '"$BOX64_DYNAREC_BIGBLOCK" "$BOX64_DYNAREC_FORWARD" "$BOX64_DYNAREC_CALLRET" '
                     '"$BOX64_DYNAREC_STRONGMEM" "$BOX64_DYNAREC_WEAKBARRIER" "$BOX64_DYNAREC_SAFEFLAGS" '
                     '"$BOX64_DYNAREC_FASTNAN" "$BOX64_DYNAREC_FASTROUND" "$BOX64_DYNAREC_X87DOUBLE" '
                     '"$BOX64_DYNAREC_PURGE" "$BOX64_DYNAREC_PURGE_AGE" "$BOX64_DYNACACHE" "$BOX64_AVX"',
                     'env', str(Path(tmp, 'env.sh'))],
                    capture_output=True, text=True, env=full, timeout=60, check=True)
                line = out.stdout.strip()
                if tier == '2':
                    self.assertEqual(line, '1|64|1|0|2|1|1|1|0|1|10|0|0')
                else:
                    self.assertEqual(line, '||||||||||||')

    def test_studiotheme_parses_split_64_foundation_tokens(self):
        import tarfile
        tgz = ROOT / 'studio/src/main/assets/webstudio.tgz'
        with tempfile.TemporaryDirectory() as tmp:
            with tarfile.open(tgz, 'r:gz') as tf:
                tf.extract('./studiotheme.py', tmp)
            # Build a minimal 6.4+ split RbxDesignFoundations layout
            rdf = Path(tmp) / 'RbxDesignFoundations'
            (rdf / 'Default').mkdir(parents=True)
            (rdf / 'Default' / 'Dark.lua').write_text(
                'return function(scale)\n'
                '  local shared = Shared.Tokens(scale)\n'
                '  return {\n'
                '    Assets = { App = { BackgroundImage = nil :: string? } },\n'
                '    Color = Shared.withExtended(Colors.Dark()),\n'
                '    Radius = shared.Radius,\n'
                '  }\n'
                'end\n'
            )
            (rdf / 'Default' / 'Colors.lua').write_text(
                'local function createDark()\n'
                '  return { Surface = { Surface_0 = { Color3 = Color3.fromRGB(18, 18, 21), Transparency = 0 } } }\n'
                'end\n'
            )
            (rdf / 'Shared.lua').write_text(
                'local function createTokens(scale)\n'
                '  return { Radius = { Small = 4 * scale } }\n'
                'end\n'
                'local function createTypography(scale)\n'
                '  return {}\n'
                'end\n'
            )
            spec = importlib.util.spec_from_file_location('studiotheme_test64', Path(tmp) / 'studiotheme.py')
            mod = importlib.util.module_from_spec(spec)
            with mock.patch.dict(sys.modules, {'places': types.ModuleType('places')}):
                spec.loader.exec_module(mod)
            parsed = mod.parse_theme(rdf / 'Default' / 'Dark.lua')
            self.assertEqual(parsed['Color']['Surface']['Surface_0']['Color3'], ('rgb', 18, 18, 21))
            self.assertEqual(parsed['Radius']['Small'], 4.0)


if __name__ == '__main__':
    unittest.main()

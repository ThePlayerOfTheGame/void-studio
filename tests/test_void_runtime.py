import os
from pathlib import Path
import re
import subprocess
import tempfile
import unittest


ROOT = Path(__file__).resolve().parents[1]
SCRIPTS = ROOT / 'studio/src/main/assets/scripts'
JAVA = ROOT / 'studio/src/main/java/player/studiodroid'


class VoidRuntimeTests(unittest.TestCase):
    def run_packages(self, arch='aarch64', engine='fex', distro='void', fail_update=False):
        temporary = tempfile.TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        root = Path(temporary.name)
        for directory in ('etc', 'opt/studio-droid/scripts', 'usr/local/bin', 'usr/share/man', 'var/db/xbps/keys', 'mockbin'):
            (root / directory).mkdir(parents=True, exist_ok=True)
        (root / 'etc/os-release').write_text(f'ID={distro}\n')
        (root / 'var/db/xbps/keys/trusted.plist').write_text('test key')
        (root / 'opt/studio-droid/scripts/env.sh').write_text('say() { echo "$*"; }\n')
        (root / 'opt/studio-droid/scripts/xdg-open').write_text('#!/bin/sh\nexit 0\n')
        command = root / 'mockbin/xbps-install'
        command.write_text(
            '#!/bin/sh\n'
            'printf "%s|%s|%s\\n" "$XBPS_ARCH" "$XBPS_TARGET_ARCH" "$*" >> "$COMMAND_LOG"\n'
            '[ "$FAIL_UPDATE" != 1 ] || exit 9\n'
        )
        command.chmod(0o755)
        source = (SCRIPTS / 'setup.sh').read_text()
        # Run the actual package orchestration against a temporary fake filesystem,
        # never the host's /etc, /usr or /opt. Only XBPS/network operations are mocked.
        # (/usr/share too: setup clears docs and translations there, which must never reach the host's.)
        source = re.sub(r'(?<![A-Za-z0-9_/.])/(?:etc|opt|usr/local|usr/share|var)/',
                        lambda match: str(root) + match.group(0), source)
        script = root / 'setup.sh'
        script.write_text(source)
        env = dict(os.environ, SD_ARCH=arch, SD_ENGINE=engine,
                   PATH=f'{root}/mockbin:{os.environ["PATH"]}',
                   COMMAND_LOG=str(root / 'commands'), FAIL_UPDATE='1' if fail_update else '0')
        result = subprocess.run(['bash', str(script), 'packages'], env=env, capture_output=True, text=True)
        commands = (root / 'commands').read_text().splitlines() if (root / 'commands').exists() else []
        return root, result, commands

    def test_arm_uses_void_repository_and_updates_xbps_first(self):
        root, result, commands = self.run_packages()
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
        self.assertEqual(commands[:2], ['aarch64||-Syu xbps', 'aarch64||-Syu'])
        self.assertEqual((root / 'etc/xbps.d/00-repository-main.conf').read_text(),
                         'repository=https://repo-default.voidlinux.org/current/aarch64\n')
        self.assertIn('python3', commands[-1])
        self.assertIn('vulkan-loader', commands[-1])
        self.assertIn('SPIRV-Tools', commands[-1])
        self.assertIn('eudev-libudev', commands[-1])
        self.assertTrue((root / 'usr/local/bin/xdg-open').is_file())
        self.assertNotIn('base-system', ' '.join(commands))
        self.assertNotIn('SSL_NO_VERIFY', (SCRIPTS / 'setup.sh').read_text())

    def test_native_x86_uses_void_multilib_naming(self):
        root, result, commands = self.run_packages(arch='x86_64', engine='native')
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
        self.assertIn('current/multilib', (root / 'etc/xbps.d/10-repository-multilib.conf').read_text())
        self.assertIn('glibc-32bit', commands[-1])
        self.assertIn('libX11-32bit', commands[-1])
        self.assertIn('mesa-vulkan-lavapipe', commands[-1])
        self.assertNotIn('lib32-', commands[-1])

    def test_box64_sysroot_uses_foreign_arch_without_running_hooks(self):
        root, result, commands = self.run_packages(engine='box64')
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
        self.assertTrue(commands[-1].startswith('x86_64|x86_64|-r '))
        self.assertIn('/opt/x86_64 -Syu glibc', commands[-1])
        self.assertTrue((root / 'opt/x86_64/var/db/xbps/keys/trusted.plist').exists())
        self.assertIn('current\n', (root / 'opt/x86_64/etc/xbps.d/00-repository-main.conf').read_text())

    def test_non_void_filesystems_are_not_modified(self):
        root, result, commands = self.run_packages(distro='arch')
        self.assertNotEqual(result.returncode, 0)
        self.assertEqual(commands, [])
        self.assertFalse((root / 'etc/xbps.d').exists())

    def test_failed_package_manager_update_stops_setup(self):
        _, result, commands = self.run_packages(fail_update=True)
        self.assertEqual(result.returncode, 9)
        self.assertEqual(len(commands), 1)

    def test_images_are_pinned_glibc_and_do_not_share_arch_state(self):
        service = (JAVA / 'runtime/RuntimeService.java').read_text()
        runtime = (JAVA / 'runtime/Runtime.java').read_text()
        self.assertIn('rootfs-void', runtime)
        self.assertIn('https://repo-default.voidlinux.org/live/20250202/', service)
        self.assertIn('new XZInputStream(raw, 128 * 1024)', service)
        self.assertIn('new TarExtractor(root, 0)', service)
        self.assertIn('ROOTFS_ID.equals', service)
        self.assertEqual(len(re.findall(r'VOID_(?:AARCH64|X86_64)_SHA = "[0-9a-f]{64}"', service)), 2)
        self.assertNotIn('ALARM_URLS', service)
        self.assertNotIn('MD5', service)

    def test_runtime_only_setup_cannot_start_the_studio_installer(self):
        service = (JAVA / 'runtime/RuntimeService.java').read_text()
        self.assertRegex(service, r'ACTION_SETUP_RUNTIME\.equals\(action\)\)\s+startSetup\(false\)')
        self.assertIn('if (installStudio && (!studioInstalled(root)', service)
        home = (JAVA / 'home/HomeActivity.java').read_text()
        self.assertIn('action("Set up Void Linux runtime", 0, v -> service(RuntimeService.ACTION_SETUP_RUNTIME))', home)
        self.assertIn('action("Install Roblox Studio", 0, v -> service(RuntimeService.ACTION_SETUP))', home)

    def test_void_build_does_not_ship_legacy_native_extras_or_host_bytecode(self):
        gradle = (ROOT / 'studio/build.gradle').read_text()
        service = (JAVA / 'runtime/RuntimeService.java').read_text()
        self.assertIn("androidResources.ignoreAssetsPatterns.addAll(['rootfs-extra-aarch64.tgz'", gradle)
        self.assertIn("'__pycache__'", gradle)
        self.assertIn('rootfs-extra-void-aarch64.tgz', service)
        self.assertNotIn('open("rootfs-extra-aarch64.tgz")', service)

    def test_prefix_recovery_clears_update_timestamp_and_repairs_skeleton_registry(self):
        setup = (SCRIPTS / 'setup.sh').read_text()
        syntax = subprocess.run(['bash', '-n', str(SCRIPTS / 'setup.sh')], capture_output=True, text=True)
        self.assertEqual(syntax.returncode, 0, syntax.stderr)
        switch = setup[setup.index('engine_changed=1'):setup.index('rm -rf /opt/soda')]
        self.assertIn('rm -f /opt/studio-droid/.ready', switch)
        self.assertIn(': > "$pending"', switch)
        # Both reset paths (engine switch and interrupted wineboot) must remove drive_c/windows
        # (so stale ARM64EC/x86_64 builtins like kernel32.dll don't fail wineboot with c000007b),
        # plus .update-timestamp and .studio-droid-dpi so wineboot -i runs wine.inf and studio.sh
        # re-applies DPI/X11 settings.
        self.assertGreaterEqual(setup.count('rm -rf "$WINEPREFIX/drive_c/windows"'), 2)
        self.assertGreaterEqual(setup.count('"$WINEPREFIX/.update-timestamp" "$WINEPREFIX/.studio-droid-dpi"'), 2)
        # Existing skeleton registries missing CryptoAPI Provider Types must be detected and verified after wineboot.
        marker = r'[Software\\Microsoft\\Cryptography\\Defaults\\Provider Types\\Type 001]'
        self.assertGreaterEqual(setup.count(marker), 2)

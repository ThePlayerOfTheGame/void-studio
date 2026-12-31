"""Tests for automatic Roblox cloud plugin loading and the low-memory Places popup."""

from pathlib import Path
import json
import os
import subprocess
import tempfile
import unittest

REPO = Path(__file__).resolve().parents[1]
STUDIO_SH = REPO / "studio/src/main/assets/scripts/studio.sh"
RUNTIME_JAVA = REPO / "studio/src/main/java/player/studiodroid/runtime/Runtime.java"
HOME_JAVA = REPO / "studio/src/main/java/player/studiodroid/home/HomeActivity.java"
PLACES_JAVA = REPO / "studio/src/main/java/player/studiodroid/places/PlacesActivity.java"
SETTINGS_JAVA = REPO / "studio/src/main/java/player/studiodroid/settings/StudioSettingsActivity.java"


def _extract_func(src: str, name: str) -> str:
    start = src.index(f"{name}() {{")
    depth = 0
    for i in range(start, len(src)):
        if src[i] == "{":
            depth += 1
        elif src[i] == "}":
            depth -= 1
            if depth == 0:
                return src[start : i + 1]
    raise AssertionError(f"Could not find closing brace for {name}")


class CloudPluginsSettingTests(unittest.TestCase):
    def test_studio_sh_set_flags_toggles_cloud_deny_list(self):
        sh = STUDIO_SH.read_text()
        set_flags_fn = _extract_func(sh, "set_flags")
        with tempfile.TemporaryDirectory() as td:
            root = Path(td)
            prefix = root / "prefix"
            local_app = prefix / "drive_c" / "users" / "user" / "AppData" / "Local"
            exe_dir = local_app / "Roblox" / "Versions" / "version-test"
            (local_app / "Roblox" / "12345" / "InstalledPlugins" / "987654321" / "111").mkdir(parents=True)
            (local_app / "Roblox" / "12345" / "InstalledPlugins" / "0").mkdir(parents=True)
            exe_dir.mkdir(parents=True)

            # Seed an existing deny list containing both a Roblox default entry and an old cloud_ entry.
            cs_dir = exe_dir / "ClientSettings"
            cs_dir.mkdir()
            (cs_dir / "ClientAppSettings.json").write_text(json.dumps({
                "FStringExternalUserPluginLoadDenyList": "213659337,cloud_987654321,cloud_111111"
            }))

            def run_set_flags(cloud_flag: str):
                script = (
                    f"WINEPREFIX='{prefix}'\n"
                    f"USER=user\n"
                    f"export SD_MOBILE=1\n"
                    f"export SD_LOW_MEMORY=1\n"
                    f"export SD_CLOUD_PLUGINS={cloud_flag}\n"
                    f"{set_flags_fn}\n"
                    f"set_flags '{exe_dir}'\n"
                )
                res = subprocess.run(["bash", "-c", script], capture_output=True, text=True)
                self.assertEqual(res.returncode, 0, res.stderr)
                return json.loads((cs_dir / "ClientAppSettings.json").read_text())

            # With SD_CLOUD_PLUGINS=1, cloud_* entries are stripped while Roblox defaults remain.
            on_flags = run_set_flags("1")
            deny_on = set(on_flags["FStringExternalUserPluginLoadDenyList"].split(","))
            self.assertIn("DeveloperStorybook.rbxm", deny_on)
            self.assertFalse(any(x.startswith("cloud_") for x in deny_on), deny_on)

            # With SD_CLOUD_PLUGINS=0, cloud_987654321 is added back (and placeholder dir "0" is ignored).
            off_flags = run_set_flags("0")
            deny_off = set(off_flags["FStringExternalUserPluginLoadDenyList"].split(","))
            self.assertIn("cloud_987654321", deny_off)
            self.assertNotIn("cloud_0", deny_off)
            self.assertIn("DeveloperStorybook.rbxm", deny_off)

    def test_studio_sh_trim_and_restore_cloud_plugins(self):
        sh = STUDIO_SH.read_text()
        installed_fn = _extract_func(sh, "installed_plugin_dirs")
        restore_mobile_fn = _extract_func(sh, "restore_mobile_plugins")
        restore_cloud_fn = _extract_func(sh, "restore_cloud_plugins")
        stash_cloud_fn = _extract_func(sh, "stash_cloud_plugins")
        trim_fn = _extract_func(sh, "trim_mobile_plugins")
        with tempfile.TemporaryDirectory() as td:
            root = Path(td)
            exe_dir = root / "Studio"
            prefix = root / "prefix"
            local_app = prefix / "drive_c" / "users" / "user" / "AppData" / "Local"
            builtins = exe_dir / "BuiltInPlugins" / "Optimized_Embedded_Signature"
            builtins.mkdir(parents=True)
            (builtins / "UnusedPlugin.rbxm").write_text("dummy")
            cloud_dir = local_app / "Roblox" / "12345" / "InstalledPlugins" / "0" / "555666"
            cloud_dir.mkdir(parents=True)
            plugin = cloud_dir / "Plugin.rbxm"
            original = "<roblox!" + "x" * 64   # a real plugin: files of 32 bytes or less are taken for stubs
            plugin.write_text(original)

            def run_trim(cloud_flag: str):
                script = (
                    f"WINEPREFIX='{prefix}'\n"
                    f"USER=user\n"
                    f"export SD_MOBILE=1\n"
                    f"export SD_LOW_MEMORY=1\n"
                    f"export SD_CLOUD_PLUGINS={cloud_flag}\n"
                    f"{installed_fn}\n"
                    f"{restore_mobile_fn}\n"
                    f"{restore_cloud_fn}\n"
                    f"{stash_cloud_fn}\n"
                    f"{trim_fn}\n"
                    f"trim_mobile_plugins '{exe_dir}'\n"
                )
                res = subprocess.run(["bash", "-c", script], capture_output=True, text=True)
                self.assertEqual(res.returncode, 0, res.stderr)

            # First run with cloud plugins ON leaves cloud plugins in place and writes cached profile.
            run_trim("1")
            self.assertEqual(plugin.read_text(), original)

            # Toggling cloud plugins OFF stashes them even on the cached-profile fast path, leaving an
            # empty model in their place so that Studio doesn't download them again.
            run_trim("0")
            stash_dir = exe_dir / ".studio-droid-mobile-cloud" / "12345" / "InstalledPlugins" / "0" / "555666"
            self.assertEqual(plugin.read_text(), "<roblox></roblox>")
            self.assertEqual((stash_dir / "Plugin.rbxm").read_text(), original)

            # Toggling cloud plugins back ON restores them on the cached-profile fast path.
            run_trim("1")
            self.assertEqual(plugin.read_text(), original)
            self.assertFalse(stash_dir.exists())

    def test_java_wiring_for_cloud_plugins_and_places_popup(self):
        rt = RUNTIME_JAVA.read_text()
        self.assertIn("public static boolean cloudPlugins(Context ctx)", rt)
        self.assertIn("public static void setCloudPlugins(Context ctx, boolean on)", rt)
        self.assertIn("public static boolean allMemoryOptsEnabled(Context ctx)", rt)
        self.assertIn("public static void setAllMemoryOpts(Context ctx, boolean on)", rt)
        self.assertIn('"SD_CLOUD_PLUGINS=" + (cloudPlugins(ctx) ? "1" : "0")', rt)
        self.assertIn('"SD_OPT_DXVK_SLABS=" + (optDxvkSlabs(ctx) ? "1" : "0")', rt)
        self.assertIn('"SD_OPT_TRIM_PLUGINS=" + (optTrimPlugins(ctx) || desktopShort ? "1" : "0")', rt)
        self.assertIn('"SD_OPT_SMALL_SHADER_CACHE=" + (optSmallShaderCache(ctx) ? "1" : "0")', rt)

        home = HOME_JAVA.read_text()
        self.assertIn("Runtime.unsupportedRam(this)", home)
        self.assertIn("may or may not work on devices with under 4 GB of RAM", home)
        self.assertNotIn("maybeWarnUnsupportedRam", home)

        places = PLACES_JAVA.read_text()
        self.assertIn("maybeShowLowMemoryPopup()", places)
        self.assertIn("Memory optimizations", places)
        self.assertIn("Load cloud plugins", places)
        self.assertLess(places.index("Memory optimizations"), places.index("Load cloud plugins"))
        self.assertIn("optDropdown", places)
        self.assertIn("dotsExpander", places)
        self.assertIn("Runtime.setAllMemoryOpts(this, on)", places)
        self.assertIn("Runtime.cloudPlugins(this)", places)
        self.assertIn("Runtime.setCloudPlugins(this, on)", places)
        self.assertIn("may use more memory", places)

        settings = SETTINGS_JAVA.read_text()
        self.assertIn('MEMORY_OPTS = "Memory optimizations"', settings)
        self.assertIn('s.tag.equals("memoryopts")', settings)
        self.assertIn("Apply all memory optimizations", settings)
        self.assertIn('CLOUD_PLUGINS = "Load cloud plugins"', settings)
        self.assertIn('s.tag.equals("cloudplugins")', settings)
        self.assertIn("Runtime.setCloudPlugins(this, on)", settings)


if __name__ == "__main__":
    unittest.main()

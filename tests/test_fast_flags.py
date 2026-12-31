"""File > Fast Flags: the described list, and set_flags laying your choices over the app's own flags."""

from pathlib import Path
import json
import os
import re
import subprocess
import tempfile
import unittest

MAIN = Path(__file__).resolve().parents[1] / "studio/src/main"
STUDIO_SH = MAIN / "assets/scripts/studio.sh"
CATALOG = json.loads((MAIN / "assets/fflags.json").read_text(encoding="utf-8"))
LISTED = [flag for group in CATALOG["groups"] for flag in group["flags"]]


def set_flags_source() -> str:
    sh = STUDIO_SH.read_text()
    start = sh.index("set_flags() {")
    return sh[start:sh.index("\nPY\n}", start) + len("\nPY\n}")]


class SetFlagsTests(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.roblox = Path(tmp.name) / "Roblox"
        self.version = self.roblox / "Versions" / "version-test"
        self.version.mkdir(parents=True)
        self.choices = Path(tmp.name) / "choices.json"

    def run_set_flags(self, low="1", offline="", catalog="", res_scale="0", display_w="1080", display_h="2246"):
        env = dict(
            os.environ,
            SD_LOW_MEMORY=low,
            SD_USER_FLAGS=str(self.choices),
            SD_OFFLINE_PROXY_PORT=offline,
            SD_FFLAGS_CATALOG=catalog,
            SD_RES_SCALE=res_scale,
            SD_DISPLAY_W=display_w,
            SD_DISPLAY_H=display_h,
        )
        script = f"{set_flags_source()}\nset_flags '{self.version}'\n"
        res = subprocess.run(["bash", "-c", script], capture_output=True, text=True, env=env)
        self.assertEqual(res.returncode, 0, res.stderr)
        versioned = json.loads((self.version / "ClientSettings/ClientAppSettings.json").read_text())
        preferred = json.loads((self.roblox / "ClientSettings/ClientAppSettings.json").read_text())
        self.assertEqual(versioned, preferred)
        return versioned

    def choose(self, choices):
        self.choices.write_text(json.dumps(choices))

    def test_your_choices_win_and_can_be_taken_back(self):
        self.choose({"FIntDebugForceMSAASamples": 4, "FFlagDisablePostFx": None, "FFlagMyOwn": True})
        flags = self.run_set_flags(low="2")
        self.assertEqual(flags["FIntDebugForceMSAASamples"], 4)
        self.assertNotIn("FFlagDisablePostFx", flags)
        self.assertIs(flags["FFlagMyOwn"], True)

        self.choose({})
        flags = self.run_set_flags(low="2")
        self.assertEqual(flags["FIntDebugForceMSAASamples"], 1)
        self.assertIs(flags["FFlagDisablePostFx"], True)
        self.assertNotIn("FFlagMyOwn", flags)

    def test_a_removed_choice_leaves_no_trace_without_memory_saver(self):
        self.choose({"FIntDebugForceMSAASamples": 2})
        self.assertEqual(self.run_set_flags()["FIntDebugForceMSAASamples"], 2)
        self.choices.unlink()
        self.assertNotIn("FIntDebugForceMSAASamples", self.run_set_flags())

    def test_the_desktop_toolbox_makes_no_browser_on_phones_short_of_memory(self):
        # Studio's default layout opens the Toolbox; its web view (~1.5 GB) got Studio killed on a 6 GB phone.
        for low in ("1", "2"):
            flags = self.run_set_flags(low=low)
            self.assertIs(flags["FFlagDebugWebViewMockUnsupported"], True)
            self.assertIs(flags["FFlagWebBrowserMultiPreload"], False)
        flags = self.run_set_flags(low="0")       # and nothing is left behind where there is room for it
        self.assertNotIn("FFlagDebugWebViewMockUnsupported", flags)
        self.assertNotIn("FFlagWebBrowserMultiPreload", flags)

    def test_a_damaged_choices_file_is_ignored(self):
        self.choices.write_text("not json")
        self.assertEqual(self.run_set_flags()["FIntStudioLoginPageRolloutPercent4"], 100)

    def test_offline_copy_of_studio_settings_gets_them_too(self):
        remote = self.roblox / "ClientSettings/StudioAppSettings.json"
        remote.parent.mkdir(parents=True)
        remote.write_text(json.dumps({"FIntDebugForceMSAASamples": "8", "FFlagDisablePostFx": "False"}))
        self.choose({"FIntDebugForceMSAASamples": 2, "FFlagDisablePostFx": None})
        self.run_set_flags(low="2", offline="8799")
        offline = json.loads(remote.read_text())
        self.assertEqual(offline["FIntDebugForceMSAASamples"], "2")
        self.assertEqual(offline["FFlagDisablePostFx"], "False")   # Studio's own value, not the app's

    def test_the_3gb_preset_is_what_memory_saver_does(self):
        saver = self.run_set_flags(low="2")
        normal = self.run_set_flags(low="1")
        for flag in LISTED:
            name = flag["name"]
            self.assertEqual((type(saver.get(name)), saver.get(name)), (type(flag["low"]), flag["low"]), name)
            self.assertNotIn(name, normal, name)
            self.assertIsNone(flag["high"], name)
        self.assertEqual(set(saver) - set(normal), {flag["name"] for flag in LISTED})

    def test_app_managed_flags_are_protected_from_old_saved_overrides(self):
        # Seed stale files as if an older version had written app-managed overrides before protection existed.
        settings_dir = self.version / "ClientSettings"
        settings_dir.mkdir(parents=True, exist_ok=True)
        (settings_dir / "ClientAppSettings.json").write_text(json.dumps({
            "FIntStudioLoginPageRolloutPercent4": 0,
            "FIntStudioRenderThrottleFocusLossDelaySeconds": 99,
            "DFStringHttpCurlProxyHostAndPort": "10.0.0.1:1234",
            "FFlagStaleCustom": True,
        }))
        (settings_dir / ".studio-droid-user-flags.json").write_text(json.dumps([
            "FIntStudioLoginPageRolloutPercent4",
            "FIntStudioRenderThrottleFocusLossDelaySeconds",
            "DFStringHttpCurlProxyHostAndPort",
            "FFlagStaleCustom",
        ]))
        self.choose({
            "FIntStudioLoginPageRolloutPercent4": 0,
            "DFIntUserHttpRequestsPerMinuteLimit": None,
            "FIntStudioRenderThrottleFocusLossDelaySeconds": 99,
            "FFlagFoundationPopoverOverlayShadow": True,
            "DFStringHttpCurlProxyHostAndPort": "10.0.0.1:1234",
            "FIntDebugForceMSAASamples": 4,
            "FFlagMyOwn": True,
            "FIntMyCustom": 7,
            "FStringMyTag": "ok",
        })
        flags = self.run_set_flags(low="2")
        self.assertEqual(flags["FIntStudioLoginPageRolloutPercent4"], 100)
        self.assertEqual(flags["DFIntUserHttpRequestsPerMinuteLimit"], 20000)
        self.assertIs(flags["FFlagFoundationPopoverOverlayShadow"], False)
        self.assertNotIn("FIntStudioRenderThrottleFocusLossDelaySeconds", flags)
        self.assertNotIn("DFStringHttpCurlProxyHostAndPort", flags)
        self.assertNotIn("FFlagStaleCustom", flags)
        self.assertEqual(flags["FIntDebugForceMSAASamples"], 4)
        self.assertIs(flags["FFlagMyOwn"], True)
        self.assertEqual(flags["FIntMyCustom"], 7)
        self.assertEqual(flags["FStringMyTag"], "ok")

        applied = json.loads((settings_dir / ".studio-droid-user-flags.json").read_text())
        self.assertEqual(set(applied), {"FIntDebugForceMSAASamples", "FFlagMyOwn", "FIntMyCustom", "FStringMyTag"})

        offline_flags = self.run_set_flags(low="2", offline="8799")
        self.assertEqual(offline_flags["DFStringHttpCurlProxyHostAndPort"], "127.0.0.1:8799")
        self.assertIs(offline_flags["FFlagMyOwn"], True)

    def test_catalog_env_extends_protected_app_managed_flags(self):
        extra_catalog = self.choices.parent / "fflags-extra.json"
        extra_catalog.write_text(json.dumps({
            "app": [{"name": "FFlagExtraAppProtected", "title": "Extra", "about": "App owned"}]
        }))
        self.choose({"FFlagExtraAppProtected": True, "FFlagNormalCustom": True})
        flags = self.run_set_flags(catalog=str(extra_catalog))
        self.assertNotIn("FFlagExtraAppProtected", flags)
        self.assertIs(flags["FFlagNormalCustom"], True)

    def test_resolution_scale_controls_3d_kilopixels_and_user_flag_overrides(self):
        # Auto (0) on normal device leaves DFIntDebugDynamicRenderKiloPixels unset.
        self.assertNotIn("DFIntDebugDynamicRenderKiloPixels", self.run_set_flags(low="1", res_scale="0"))
        # 50% on 1080x2246 computes a scaled 3D kilopixel budget (~394 KP).
        scaled50 = self.run_set_flags(low="1", res_scale="50")
        scaled75 = self.run_set_flags(low="1", res_scale="75")
        self.assertIn("DFIntDebugDynamicRenderKiloPixels", scaled50)
        self.assertGreaterEqual(scaled50["DFIntDebugDynamicRenderKiloPixels"], 120)
        self.assertLess(scaled50["DFIntDebugDynamicRenderKiloPixels"], scaled75["DFIntDebugDynamicRenderKiloPixels"])
        # Custom percentages in 10..99 scale the same way, including values outside the old 40..60 presets.
        custom35 = self.run_set_flags(low="1", res_scale="35")
        self.assertIn("DFIntDebugDynamicRenderKiloPixels", custom35)
        self.assertGreaterEqual(custom35["DFIntDebugDynamicRenderKiloPixels"], 120)
        self.assertLess(custom35["DFIntDebugDynamicRenderKiloPixels"], scaled50["DFIntDebugDynamicRenderKiloPixels"])
        custom90 = self.run_set_flags(low="1", res_scale="90")
        self.assertLess(scaled75["DFIntDebugDynamicRenderKiloPixels"], custom90["DFIntDebugDynamicRenderKiloPixels"])
        # 10% is not clamped to the old 120 KP floor: it gets ~16 KP, well below 35%.
        custom10 = self.run_set_flags(low="1", res_scale="10")
        self.assertEqual(custom10["DFIntDebugDynamicRenderKiloPixels"], 16)
        self.assertLess(custom10["DFIntDebugDynamicRenderKiloPixels"], custom35["DFIntDebugDynamicRenderKiloPixels"])
        # It also overrides the stricter memory-saver pixel budget (300 KP).
        self.assertEqual(self.run_set_flags(low="2", res_scale="10")["DFIntDebugDynamicRenderKiloPixels"], 16)
        # 100% clears it even with Memory saver on.
        self.assertNotIn("DFIntDebugDynamicRenderKiloPixels", self.run_set_flags(low="2", res_scale="100"))
        # Manual Render resolution overrides a saved Fast Flag for the same setting; Auto/100% let it win.
        self.choose({"DFIntDebugDynamicRenderKiloPixels": 180})
        overridden = self.run_set_flags(low="1", res_scale="75")
        self.assertNotEqual(overridden["DFIntDebugDynamicRenderKiloPixels"], 180)
        self.assertGreater(overridden["DFIntDebugDynamicRenderKiloPixels"], 180)
        self.assertEqual(self.run_set_flags(low="1", res_scale="10")["DFIntDebugDynamicRenderKiloPixels"], 16)
        self.assertEqual(self.run_set_flags(low="1", res_scale="0")["DFIntDebugDynamicRenderKiloPixels"], 180)
        self.assertEqual(self.run_set_flags(low="1", res_scale="100")["DFIntDebugDynamicRenderKiloPixels"], 180)


class CatalogTests(unittest.TestCase):
    def test_every_flag_the_app_touches_is_described(self):
        touched = set(re.findall(r"'((?:DF|SF|F)(?:Flag|Int|String|Log)[A-Za-z0-9_]+)'", set_flags_source()))
        described = [flag["name"] for flag in LISTED + CATALOG["app"]]
        self.assertEqual(len(described), len(set(described)))
        self.assertEqual(set(described), touched)
        for flag in LISTED + CATALOG["app"]:
            self.assertTrue(flag["title"].strip() and flag["about"].strip(), flag["name"])

    def test_every_listed_flag_has_all_three_presets(self):
        self.assertEqual([p["id"] for p in CATALOG["presets"]], ["low", "mid", "high"])
        for flag in LISTED:
            self.assertTrue({"low", "mid", "high"} <= set(flag), flag["name"])

    def test_studio_sh_app_managed_set_matches_catalog(self):
        block = re.search(r"app_managed\s*=\s*\{(.*?)\}", set_flags_source(), re.S)
        self.assertIsNotNone(block)
        protected = set(re.findall(r"'((?:DF|SF|F)(?:Flag|Int|String|Log)[A-Za-z0-9_]+)'", block.group(1)))
        self.assertEqual(protected, {flag["name"] for flag in CATALOG["app"]})

    def test_preset_ranges_do_not_overlap(self):
        labels = [p["label"] for p in CATALOG["presets"]]
        self.assertEqual(labels, ["3 GB", "4–7 GB", "8 GB+"])

    def test_unverified_settings_are_individually_labeled(self):
        expected = {
            "Choose picture sharpness",
            "Picture sharpness",
            "Simple lighting",
            "Fancy lighting by default",
            "Shadow darkness",
            "Turn off screen effects",
            "No glow on low quality",
            "Swaying grass and trees",
            "Grass blades",
            "Stop quick tallies",
            "Stop quick measurements",
            "Stop activity notes",
            "Stop single readings",
            "Stop tallies (newer system)",
            "Stop activity notes (newer system)",
            "Stop measurements (newer system)",
            "Timing reports",
            "How often timing is sent",
        }
        flagged_bool = {flag["title"] for flag in LISTED if flag.get("unverified") is True}
        flagged_copy = {flag["title"] for flag in LISTED if "unverified" in flag["about"].lower()}
        self.assertEqual(flagged_bool, expected)
        self.assertEqual(flagged_copy, expected)

    def test_copy_avoids_performance_and_stop_all_reports_promises(self):
        texts = [p["about"] for p in CATALOG["presets"]] + [f["about"] for f in LISTED + CATALOG["app"]]
        forbidden = (
            "stops the reports to roblox",
            "plainest and fastest",
            "nicest and slowest",
            "saves memory",
            "saves a little speed",
            "keeps the phone cooler",
            "much easier on the phone",
            "gives the phone less to do",
            "0 means never",
            "cuts everything that costs memory",
        )
        for text in texts:
            low = text.lower()
            for phrase in forbidden:
                self.assertNotIn(phrase, low, text)


class WiringTests(unittest.TestCase):
    def read(self, path):
        return (MAIN / path).read_text(encoding="utf-8")

    def test_both_file_menus_open_the_editor(self):
        self.assertIn(".settings.FastFlagsActivity", self.read("AndroidManifest.xml"))
        for path in ("java/player/studiodroid/places/PlacesActivity.java",
                     "java/player/studiodroid/overlay/MobileOverlay.java"):
            self.assertIn('"Fast Flags"', self.read(path))

    def test_closing_the_editor_from_a_place_goes_back_to_studio(self):
        # Studio's activity is singleInstance: without its affinity the editor lands in the home screen's task,
        # and Studio's own save prompt, after Close Studio, is left behind unseen.
        entry = re.search(r'<activity\s[^>]*?FastFlagsActivity"[^>]*?/>', self.read("AndroidManifest.xml"), re.S)
        self.assertIn('android:taskAffinity=".MainActivity"', entry.group(0))

    def test_the_editor_writes_the_file_studio_sh_reads(self):
        editor = self.read("java/player/studiodroid/settings/FastFlagsActivity.java")
        self.assertIn('"root/.studio-droid-fflags.json"', editor)
        self.assertIn("'/root/.studio-droid-fflags.json'", STUDIO_SH.read_text())

    def test_editor_protects_app_managed_flags_and_shows_unverified_labels(self):
        editor = self.read("java/player/studiodroid/settings/FastFlagsActivity.java")
        self.assertIn("isAppManaged(", editor)
        self.assertNotIn("Yours replaces it.", editor)
        self.assertIn('flag.optBoolean("unverified"', editor)
        self.assertIn('"Unverified"', editor)

    def test_boolean_flags_use_inline_picker_and_numbers_have_deduplicated_options(self):
        editor = self.read("java/player/studiodroid/settings/FastFlagsActivity.java")
        self.assertIn("boolPicker(", editor)
        # Old redundant RAM-preset dropdown rows are gone.
        self.assertNotIn('p.optString("title") + "  ·  " + show(value)', editor)
        for flag in LISTED:
            kind = re.match(r"(?:DF|SF|F)(Flag|Int|String|Log)", flag["name"]).group(1)
            if kind == "Int":
                opts = flag.get("options")
                self.assertTrue(isinstance(opts, list) and len(opts) >= 2, flag["name"])
                vals = [o["value"] for o in opts]
                self.assertEqual(len(vals), len(set(vals)), flag["name"])

    def test_render_resolution_setting_wired_through_settings_runtime_and_touch_plugin(self):
        settings = self.read("java/player/studiodroid/settings/StudioSettingsActivity.java")
        runtime = self.read("java/player/studiodroid/runtime/Runtime.java")
        touch = self.read("assets/scripts/StudioDroidTouch.luau")
        self.assertIn('RESOLUTION_SCALE = "Render resolution"', settings)
        self.assertIn("Runtime.RESOLUTION_SCALES", settings)
        self.assertIn("Runtime.setResolutionScale(", settings)
        self.assertIn("Runtime.MIN_RESOLUTION_SCALE", settings)
        self.assertIn("Runtime.MAX_RESOLUTION_SCALE", settings)
        self.assertIn("Custom", settings)
        self.assertIn("editResolutionScale", settings)
        self.assertIn("MIN_RESOLUTION_SCALE = 10", runtime)
        self.assertIn("MAX_RESOLUTION_SCALE = 100", runtime)
        self.assertIn('"SD_RES_SCALE=" + startResolutionScale(ctx)', runtime)
        self.assertIn("scale *= renderScale(area)", touch)
        self.assertNotIn("SetResolutionAsync", touch)
        self.assertIn("if 10 <= _res_scale < 100:", STUDIO_SH.read_text())


if __name__ == "__main__":
    unittest.main()

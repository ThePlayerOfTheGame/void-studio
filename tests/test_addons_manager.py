import json
import os
import subprocess
import tempfile
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
SCRIPTS = ROOT / "studio" / "src" / "main" / "assets" / "scripts"
JAVA = ROOT / "studio" / "src" / "main" / "java" / "player" / "studiodroid"


class AddonsManagerAndEclipseTests(unittest.TestCase):
    def test_touch_exposes_standard_form_factor_api(self):
        src = (SCRIPTS / "StudioDroidTouch.luau").read_text(encoding="utf-8")
        for token in (
            'formFactor = isTablet and "tablet" or "phone"',
            "phone = not isTablet",
            "function addonReg.supportsFormFactor",
            "function addonReg.widgetScaleExcluded",
            "getFormFactor = function()",
            "isTablet = function()",
            "isPhone = function()",
            "matchesFormFactor = function(",
            "addonReg.widgetScaleExcluded(g)",
        ):
            self.assertIn(token, src, f"Missing {token!r} in StudioDroidTouch.luau")

    def test_builtin_addons_declare_form_factors(self):
        for fname in ("StudioDroidAnimators.luau", "StudioDroidSBS.luau", "StudioDroidRojo.luau"):
            src = (SCRIPTS / fname).read_text(encoding="utf-8")
            self.assertIn("formFactors", src, f"{fname} should declare formFactors")

    def test_eclipse_dock_widget_fix_and_toggles(self):
        src = (SCRIPTS / "StudioDroidAnimators.luau").read_text(encoding="utf-8")
        for token in (
            'local PluginGuiService = game:GetService("PluginGuiService")',
            "local function isEclipseDockWidget",
            "local function fitEclipseDockWidget",
            'widget:FindFirstChild("StudioDroidScale")',
            'excludeWidgetScale = { "Eclipse Animator", "Eclipse Editor" }',
            'return "allow-noscale"',
            "if s.AnchorPoint ~= nil then frame.AnchorPoint = s.AnchorPoint end",
        ):
            self.assertIn(token, src, f"Missing {token!r} in StudioDroidAnimators.luau")

    def test_registry_json_schema(self):
        reg = json.loads((ROOT / "addons" / "registry.json").read_text(encoding="utf-8"))
        self.assertEqual(reg.get("schemaVersion"), 1)
        self.assertIsInstance(reg.get("addons"), list)

    def test_studio_sh_addon_disabled_check(self):
        sh = (SCRIPTS / "studio.sh").read_text(encoding="utf-8")
        self.assertIn("load_disabled_addons()", sh)
        self.assertIn("addon_is_disabled()", sh)
        self.assertIn('if addon_is_disabled "StudioDroidAnimators.lua"', sh)
        self.assertIn('if addon_is_disabled "StudioDroidSBS.lua"', sh)

    def test_addon_store_security_and_update_guards(self):
        store = (JAVA / "settings" / "AddonStore.java").read_text(encoding="utf-8")
        for token in (
            'stem.startsWith("studiodroid")',
            "ensureNotUnmanagedPluginConflict(",
            "findCaseInsensitiveMatch(",
            "boolean allowReplace",
            "cleanupSiblingSource(",
            "if (!e.custom)",
            "installFromUrl(ctx, url, filename, remote, entry.updateSha256, true)",
        ):
            self.assertIn(token, store, f"Missing {token!r} in AddonStore.java")

        with tempfile.TemporaryDirectory() as td:
            cfg = os.path.join(td, "addons.json")
            with open(cfg, "w", encoding="utf-8") as f:
                json.dump({"disabled": ["StudioDroidRojo.lua", "MyCustom"]}, f)

            script = """
import json, sys
data = json.load(open(sys.argv[1], encoding="utf-8"))
disabled = set(data.get("disabled") or [])
target = sys.argv[2]
stem = target[:-4] if target.endswith(".lua") else target
sys.exit(0 if (target in disabled or stem in disabled) else 1)
"""
            r1 = subprocess.run(["python3", "-c", script, cfg, "StudioDroidRojo.lua"])
            r2 = subprocess.run(["python3", "-c", script, cfg, "MyCustom.lua"])
            r3 = subprocess.run(["python3", "-c", script, cfg, "StudioDroidAnimators.lua"])
            self.assertEqual(r1.returncode, 0)
            self.assertEqual(r2.returncode, 0)
            self.assertEqual(r3.returncode, 1)

    def test_community_addons_ui_wired(self):
        manifest = (ROOT / "studio" / "src" / "main" / "AndroidManifest.xml").read_text(encoding="utf-8")
        self.assertIn(".settings.AddonsActivity", manifest)
        pm = (JAVA / "overlay" / "PluginMenus.java").read_text(encoding="utf-8")
        self.assertIn("Community Add-ons", pm)
        self.assertIn('MobileOverlay.togglePanelTab(activity, "addons")', pm)
        self.assertIn("AddonIcon.bitmap", pm)
        mo = (JAVA / "overlay" / "MobileOverlay.java").read_text(encoding="utf-8")
        self.assertIn("Community Add-ons", mo)
        self.assertIn("syncAddonsPanel(", mo)
        self.assertIn('if ("addons".equals(tab)) return "Add-ons";', mo)
        self.assertIn("AddonIcon.bitmap", mo)
        pa = (JAVA / "places" / "PlacesActivity.java").read_text(encoding="utf-8")
        self.assertIn("Community Add-ons", pa)
        self.assertIn("AddonsActivity.class", pa)

    def test_addon_options_and_moon_tools_fixes(self):
        touch = (SCRIPTS / "StudioDroidTouch.luau").read_text(encoding="utf-8")
        for token in ("isEdgeSnapEnabled", "getOption", "getOptions", "addons ([^\\n]+)", "SD_TABLET = --[[SD_TABLET]] nil"):
            self.assertIn(token, touch)
        sbs = (SCRIPTS / "StudioDroidSBS.luau").read_text(encoding="utf-8")
        self.assertIn("preCollapsePos", sbs)
        self.assertIn("floatBasePos", sbs)
        anim = (SCRIPTS / "StudioDroidAnimators.luau").read_text(encoding="utf-8")
        for token in (
            "local function edgeSnapFor",
            "local function controlsEdgeFor",
            "local function isEclipseFocusSink",
            "local function neutralizeEclipseFocusSinks",
            "local function findMoonPresetsView",
            "StudioDroidPresetScrollOverlay",
            "local function insertMoonPresetAt",
            "local function watchFloatingFrame",
            "layoutFloatingDock = function(",
            "local function activateMoonScrollShield",
            "local function releaseMoonScrollShield",
            "StudioDroidScrollShield",
            'string.find(lowerName, "weld", 1, true)',
        ):
            self.assertIn(token, anim)
        fill = (SCRIPTS / "fill.py").read_text(encoding="utf-8")
        self.assertIn("def addon_options_json():", fill)
        self.assertIn("elif cmd == 'addonopts':", fill)
        panel = (JAVA / "settings" / "AddonsPanelView.java").read_text(encoding="utf-8")
        self.assertIn("circularResetButton(", panel)
        self.assertIn("\\u21ba", panel)
        self.assertIn("buildOptionRow(", panel)
        self.assertIn("opt.isOnOff()", panel)
        self.assertIn("new StudioSwitch()", panel)
        store = (JAVA / "settings" / "AddonStore.java").read_text(encoding="utf-8")
        self.assertIn("public boolean isOnOff()", store)
        self.assertIn('"moonControlsEdge"', store)
        self.assertIn('"eclipseControlsEdge"', store)
        self.assertIn('{"right", "left", "top", "bottom"}', store)
        icon = (JAVA / "ui" / "AddonIcon.java").read_text(encoding="utf-8")
        self.assertIn("public static Bitmap bitmap(", icon)


if __name__ == "__main__":
    unittest.main()

package player.studiodroid.settings;

import player.studiodroid.R;
import player.studiodroid.overlay.MobileOverlay;
import player.studiodroid.places.PlacesActivity;
import player.studiodroid.runtime.Runtime;
import player.studiodroid.runtime.RuntimeService;
import player.studiodroid.ui.StudioTheme;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.Editable;
import android.text.InputType;
import android.text.TextWatcher;
import android.util.Log;
import android.view.Gravity;
import android.view.View;
import android.view.Window;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.PopupMenu;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import javax.xml.parsers.DocumentBuilderFactory;

/**
 * File > Studio Settings without a place open: Studio's settings (settings().Studio, Rendering, Physics...) as
 * a native screen. Studio keeps them in %LOCALAPPDATA%\Roblox\GlobalSettings_*.xml, read when it starts and
 * written when it exits, so this screen edits that file. A running Studio would write its own copy over the
 * changes when it exits: saving closes it first. Which settings exist, their categories and their enums' names
 * come from scripts/settings_api.json (Roblox's API dump, tools/settings-api).
 * The theme is not in that file: Studio keeps it in the registry (HKCU\Software\Roblox\RobloxStudio\Themes),
 * written through scripts/places.py ("settheme").
 */
public class StudioSettingsActivity extends Activity {
    private static final String TAG = "StudioDroid";

    // Studio's dark colours (as PlacesActivity).
    /** Studio's Start page colours, dark or light (StudioTheme; set in onCreate). */
    private static int NAV, PANEL, RAISE, LINE, TEXT, TEXT2, DIM, ACCENT, WASH, FIELD, BAD;
    private boolean builtDark;
    /** The settings() sections, in Studio's order: the XML item's class and the name Studio shows. */
    private static final String[][] SECTIONS = {{"Studio", "Studio"}, {"RenderSettings", "Rendering"},
            {"PhysicsSettings", "Physics"}, {"NetworkSettings", "Network"}, {"DebugSettings", "Diagnostics"},
            {"LuaSettings", "Lua"}};

    /** One setting: its XML element ("bool", "token", "Color3"...), category, enum and value as stored. */
    private static final class Setting {
        String section, name, tag, cat, enumName, value;
    }

    private final Handler handler = new Handler(Looper.getMainLooper());
    private ExecutorService pool;
    private volatile boolean dead;
    private float dp;
    private File file;
    /** Per section, the settings that can be changed, by name; and the edits ("section\nname" -> value). */
    private final Map<String, List<Setting>> settings = new LinkedHashMap<>();
    private final Map<String, String> edits = new LinkedHashMap<>();
    private JSONObject enums = new JSONObject();
    private String filter = "", error;
    private boolean loaded, saving;
    /** The sections opened downward; search results ignore it and show every match. */
    private final Set<String> expanded = new LinkedHashSet<>();

    private LinearLayout body;
    private ScrollView scroll;
    /** The section headers and their settings, rebuilt when a section opens or the filter changes. */
    private LinearLayout settingsList;
    private TextView title, save, cancel;
    /** Apply and Cancel, along the bottom while something is changed. */
    private LinearLayout actions;

    private void applyTheme() {
        builtDark = StudioTheme.dark(this);
        NAV = StudioTheme.pick(this, 0xff1f2024, 0xfff2f2f4);
        PANEL = StudioTheme.pick(this, 0xff1f2024, 0xffffffff);
        RAISE = StudioTheme.pick(this, 0xff2b2d33, 0xffeeeff1);
        LINE = StudioTheme.pick(this, 0xff303136, 0xffdcdde1);
        TEXT = StudioTheme.pick(this, 0xffffffff, 0xff202227);
        TEXT2 = StudioTheme.pick(this, 0xffd5d7dd, 0xff494d5a);
        DIM = StudioTheme.pick(this, 0xffa2a4ab, 0xff6a6f81);
        ACCENT = StudioTheme.pick(this, 0xff335fff, 0xff335fff);
        WASH = StudioTheme.pick(this, 0xff3a3c44, 0xffdfe3f2);
        FIELD = StudioTheme.pick(this, 0xff16171a, 0xfff7f7f8);
        BAD = StudioTheme.pick(this, 0xffff6b6b, 0xffd0302a);
    }

    @Override
    protected void onResume() {
        super.onResume();
        StudioTheme.syncPending(this);
        // The theme was changed elsewhere (the touch layout's File menu / Studio Settings) while this screen was behind.
        if (builtDark != StudioTheme.dark(this))
            recreate();
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        if (Runtime.isTablet(this))
            setRequestedOrientation(android.content.pm.ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE);
        StudioTheme.syncPending(this);
        applyTheme();
        requestWindowFeature(Window.FEATURE_NO_TITLE);
        StudioTheme.systemBars(this, NAV);
        dp = getResources().getDisplayMetrics().density;
        pool = Executors.newSingleThreadExecutor();

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(PANEL);

        LinearLayout bar = new LinearLayout(this);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setBackgroundColor(NAV);
        bar.setPadding(px(4), px(6), px(10), px(6));
        TextView back = text("←", 22, TEXT, false);
        back.setGravity(Gravity.CENTER);
        back.setBackground(pressable());
        back.setContentDescription("Back");
        back.setOnClickListener(v -> onBackPressed());
        bar.addView(back, new LinearLayout.LayoutParams(px(48), px(48)));
        title = text("Studio Settings", 20, TEXT, true);
        title.setSingleLine(true);
        title.setEllipsize(android.text.TextUtils.TruncateAt.END);
        title.setPadding(px(6), 0, px(8), 0);
        bar.addView(title, new LinearLayout.LayoutParams(0, -2, 1));
        root.addView(bar);
        root.addView(line());

        scroll = new ScrollView(this);
        body = new LinearLayout(this);
        body.setOrientation(LinearLayout.VERTICAL);
        body.setPadding(px(16), px(8), px(16), px(40));
        scroll.addView(body);
        root.addView(scroll, new LinearLayout.LayoutParams(-1, 0, 1));

        actions = new LinearLayout(this);
        actions.setBackgroundColor(NAV);
        actions.setPadding(px(16), px(10), px(16), px(12));
        actions.setVisibility(View.GONE);
        cancel = text("Cancel", 15, TEXT, true);
        cancel.setGravity(Gravity.CENTER);
        cancel.setBackground(round(RAISE, px(10), 0));
        cancel.setOnClickListener(v -> {
            edits.clear();
            draw();
        });
        actions.addView(cancel, new LinearLayout.LayoutParams(0, px(48), 1));
        save = text("Apply", 15, Color.WHITE, true);
        save.setGravity(Gravity.CENTER);
        save.setBackground(round(ACCENT, px(10), 0));
        save.setOnClickListener(v -> save(false));
        LinearLayout.LayoutParams action = new LinearLayout.LayoutParams(0, px(48), 1);
        action.leftMargin = px(10);
        actions.addView(save, action);
        root.addView(line());
        root.addView(actions);
        setContentView(root);

        draw();
        pool.execute(this::load);
    }

    @Override
    public void onBackPressed() {
        if (!filter.isEmpty()) {
            filter = "";
            draw();
            return;
        }
        if (!edits.isEmpty() && !saving) {
            new AlertDialog.Builder(this)
                    .setTitle("Unsaved changes")
                    .setMessage("Apply your changes before leaving Studio Settings?")
                    .setPositiveButton("Apply", (d, w) -> save(true))
                    .setNegativeButton("Discard", (d, w) -> finish())
                    .setNeutralButton("Cancel", null)
                    .show();
            return;
        }
        finish();
    }

    @Override
    protected void onDestroy() {
        dead = true;
        handler.removeCallbacksAndMessages(null);
        pool.shutdownNow();
        super.onDestroy();
    }

    // ---------------------------------------------------------------- GlobalSettings_*.xml

    /** The newest GlobalSettings_N.xml Studio has written, or null before Studio's first run. */
    private File settingsFile() {
        File dir = new File(Runtime.rootfs(this), "root/prefix/drive_c/users/user/AppData/Local/Roblox");
        File[] found = dir.listFiles((d, n) -> n.matches("GlobalSettings_\\d+\\.xml"));
        File best = null;
        for (File f : found == null ? new File[0] : found)
            if (best == null || number(f) > number(best)) best = f;
        return best;
    }

    private static int number(File f) {
        return Integer.parseInt(f.getName().replaceAll("\\D", ""));
    }

    private void load() {
        Map<String, List<Setting>> got = new LinkedHashMap<>();
        String problem = null;
        File found = settingsFile();
        JSONObject api = null;
        try (InputStream in = getAssets().open("scripts/settings_api.json")) {
            api = new JSONObject(new String(readAll(in), StandardCharsets.UTF_8));
        } catch (IOException | JSONException e) {
            Log.e(TAG, "settings_api.json", e);
        }
        if (found == null) {
            problem = "Studio hasn't saved its settings yet. Open Studio once, then come back.";
        } else if (api == null) {
            problem = "The list of Studio's settings is missing from the app.";
        } else {
            try {
                Element doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(found).getDocumentElement();
                NodeList items = doc.getElementsByTagName("Item");
                for (String[] s : SECTIONS) {
                    JSONArray known = api.optJSONArray(s[0]);
                    Element item = null;
                    for (int i = 0; i < items.getLength() && item == null; i++)
                        if (s[0].equals(((Element) items.item(i)).getAttribute("class"))) item = (Element) items.item(i);
                    if (known == null || item == null)
                        continue;
                    Map<String, Element> stored = new LinkedHashMap<>();
                    NodeList props = item.getElementsByTagName("Properties");
                    if (props.getLength() > 0)
                        for (Node n = props.item(0).getFirstChild(); n != null; n = n.getNextSibling())
                            if (n instanceof Element) stored.put(((Element) n).getAttribute("name"), (Element) n);
                    List<Setting> list = new ArrayList<>();
                    for (int i = 0; i < known.length(); i++) {
                        JSONObject d = known.getJSONObject(i);
                        Element e = stored.get(d.optString("name"));
                        if (e == null || !d.optBoolean("write"))
                            continue;
                        Setting st = new Setting();
                        st.section = s[0];
                        st.name = d.optString("name");
                        st.tag = e.getTagName();
                        st.cat = d.optString("cat", "General");
                        st.enumName = d.optString("enum", null);
                        st.value = value(e);
                        if (st.value != null && editable(st)) list.add(st);
                    }
                    if ("Studio".equals(s[0])) {
                        // Not in the API dump's writable list (RobloxScriptSecurity), but Studio keeps
                        // it in the same XML: AI completion's HTTP requests are a real hitch on a phone.
                        Element e = stored.get("Automatically trigger AI Code Completion");
                        if (e != null && "bool".equals(e.getTagName())) {
                            Setting st = new Setting();
                            st.section = s[0];
                            st.name = "Automatically trigger AI Code Completion";
                            st.tag = "bool";
                            st.cat = "Script Editor";
                            st.value = value(e);
                            if (st.value != null) list.add(st);
                        }
                    }
                    if (!list.isEmpty()) got.put(s[0], list);
                }
            } catch (Exception e) {
                Log.e(TAG, "cannot read " + found, e);
                problem = "Couldn't read Studio's settings.";
            }
        }
        if (found != null && problem == null) {
            Setting theme = new Setting();
            theme.section = "Studio";
            theme.name = "Theme";
            theme.tag = "theme";
            theme.cat = "General";
            theme.value = theme();
            got.computeIfAbsent("Studio", k -> new ArrayList<>()).add(0, theme);
            // Low-RAM memory optimizations (default ON for <= 3 GB, optional for 4-5 GB, normal for 6 GB+).
            Setting memOpts = new Setting();
            memOpts.section = "Studio";
            memOpts.name = MEMORY_OPTS;
            memOpts.tag = "memoryopts";
            memOpts.cat = "Performance";
            memOpts.value = String.valueOf(Runtime.allMemoryOptsEnabled(this));
            got.get("Studio").add(1, memOpts);
            // Render resolution scale for lower-end devices (Auto, 40%, 50%, 60%, 75%, 100%).
            Setting resScale = new Setting();
            resScale.section = "Studio";
            resScale.name = RESOLUTION_SCALE;
            resScale.tag = "resscale";
            resScale.cat = "Performance";
            resScale.value = String.valueOf(Runtime.resolutionScale(this));
            got.get("Studio").add(2, resScale);
            // Automatic Roblox cloud plugin loading in mobile mode (Runtime.cloudPlugins).
            Setting cloudPlugins = new Setting();
            cloudPlugins.section = "Studio";
            cloudPlugins.name = CLOUD_PLUGINS;
            cloudPlugins.tag = "cloudplugins";
            cloudPlugins.cat = "Performance";
            cloudPlugins.value = String.valueOf(Runtime.cloudPlugins(this));
            got.get("Studio").add(3, cloudPlugins);
            // The app's low-battery frame cap (BatteryFrameCap): live, so its switch saves at once.
            Setting cap = new Setting();
            cap.section = "Studio";
            cap.name = FPS_CAP;
            cap.tag = "fpscap";
            cap.cat = "Performance";
            cap.value = String.valueOf(player.studiodroid.overlay.BatteryFrameCap.enabled(this));
            got.get("Studio").add(4, cap);
            // Offline mode (local files only) & offline asset cache controls.
            Setting offline = new Setting();
            offline.section = "Studio";
            offline.name = OFFLINE_MODE;
            offline.tag = "offline";
            offline.cat = "Offline";
            offline.value = String.valueOf(Runtime.offlineMode(this));
            got.get("Studio").add(5, offline);
            Setting offlineCache = new Setting();
            offlineCache.section = "Studio";
            offlineCache.name = OFFLINE_CACHE;
            offlineCache.tag = "offlinecache";
            offlineCache.cat = "Offline";
            offlineCache.value = "";
            got.get("Studio").add(6, offlineCache);
            if (Runtime.hasMaliNode()) {
                Setting gpu = new Setting();
                gpu.section = "Studio";
                gpu.name = "Mali GPU acceleration (experimental)";
                gpu.tag = "panvk";
                gpu.cat = "Performance";
                gpu.value = String.valueOf(Runtime.panVkEnabled(this));
                got.get("Studio").add(5, gpu);
            }
        }
        JSONObject names = api != null && api.optJSONObject("enums") != null ? api.optJSONObject("enums") : new JSONObject();
        String failed = problem;
        handler.post(() -> {
            if (dead) return;
            file = found;
            settings.clear();
            settings.putAll(got);
            enums = names;
            error = failed;
            loaded = true;
            draw();
        });
    }

    private static final String MEMORY_OPTS = "Memory optimizations";
    private static final String RESOLUTION_SCALE = "Render resolution";
    private static final String CLOUD_PLUGINS = "Load cloud plugins";
    private boolean memoryOptsExpanded;
    private static final String FPS_CAP = "Cap at " + player.studiodroid.overlay.BatteryFrameCap.CAP_FPS
            + " FPS below " + player.studiodroid.overlay.BatteryFrameCap.LOW_PERCENT + "% battery";
    private static final String OFFLINE_MODE = "Offline mode (local files only)";
    private static final String OFFLINE_CACHE = "Offline asset cache";
    private volatile boolean offlineCacheBusy;
    private JSONObject offlineCacheStats;

    /** Studio's theme synced with StudioTheme.choice(this) ("Default", "Light", or "Dark"). */
    private String theme() {
        String choice = StudioTheme.choice(this);
        if (StudioTheme.LIGHT.equals(choice)) return "Light";
        if (StudioTheme.DARK.equals(choice)) return "Dark";
        return "Default";
    }

    /** The stored value as text: "true", "3", "0.5", the text, or "r g b" (0..1) for a colour. */
    private static String value(Element e) {
        if (e.getTagName().equals("Color3")) {
            String[] rgb = new String[3];
            String[] parts = {"R", "G", "B"};
            for (int i = 0; i < 3; i++) {
                NodeList c = e.getElementsByTagName(parts[i]);
                if (c.getLength() == 0) return null;
                rgb[i] = c.item(0).getTextContent().trim();
            }
            return String.join(" ", rgb);
        }
        return e.getTextContent().trim();
    }

    private boolean editable(Setting s) {
        switch (s.tag) {
            case "bool": case "int": case "int64": case "float": case "double": case "string": case "Color3":
                return true;
            case "token":
                return s.enumName != null;
            case "theme": case "memory": case "resscale": case "panvk": case "fpscap": case "offline": case "offlinecache":
                return true;
            default:
                return false;   // folders (QDir), fonts (QFont) and binary data stay as Studio has them
        }
    }

    private String current(Setting s) {
        String edited = edits.get(s.section + "\n" + s.name);
        return edited != null ? edited : s.value;
    }

    private void set(Setting s, String v) {
        String key = s.section + "\n" + s.name;
        if (v.equals(s.value)) edits.remove(key);
        else edits.put(key, v);
        updateSave();
    }

    private void save(boolean finishAfter) {
        if (saving || edits.isEmpty() || file == null)
            return;
        if (RuntimeService.studioRunning() && !MobileOverlay.atHome) {
            // A place is open: closing Studio could stop on its unsaved-changes prompt, which this screen hides.
            Toast.makeText(this, "A place is open in Studio. Close it (File > Close Place), then save.",
                    Toast.LENGTH_LONG).show();
            return;
        }
        if (RuntimeService.studioRunning()) {
            new AlertDialog.Builder(this)
                    .setTitle("Close Roblox Studio to apply?")
                    .setMessage("Studio rewrites its settings when it closes, so it has to close first.")
                    .setPositiveButton("Close Studio and apply", (d, w) -> write(true, finishAfter))
                    .setNegativeButton("Cancel", null)
                    .show();
            return;
        }
        write(false, finishAfter);
    }

    private void write(boolean closeStudio, boolean finishAfter) {
        saving = true;
        updateSave();
        Map<String, String> changes = new LinkedHashMap<>(edits);
        Map<String, String> tags = new LinkedHashMap<>();
        for (List<Setting> list : settings.values())
            for (Setting s : list) tags.put(s.section + "\n" + s.name, s.tag);
        File target = file;
        pool.execute(() -> {
            String problem = null;
            boolean themeChanged = false;
            try {
                if (closeStudio) {
                    startForegroundService(new Intent(this, RuntimeService.class).setAction(RuntimeService.ACTION_CLOSE));
                    long end = System.currentTimeMillis() + 30_000;
                    while (RuntimeService.studioRunning() && System.currentTimeMillis() < end) Thread.sleep(300);
                    if (RuntimeService.studioRunning()) throw new IOException("Studio didn't close");
                }
                String theme = changes.remove("Studio\nTheme");
                if (theme != null) {
                    themeChanged = true;
                    String choice = "Light".equals(theme) ? player.studiodroid.ui.StudioTheme.LIGHT
                            : "Dark".equals(theme) ? player.studiodroid.ui.StudioTheme.DARK : player.studiodroid.ui.StudioTheme.AUTO;
                    // The app's theme with it (Places > Theme sets Studio's when it starts: both stay the same).
                    player.studiodroid.ui.StudioTheme.choose(this, choice, false);
                    setTheme(player.studiodroid.ui.StudioTheme.studioThemeName(this));
                }
                String xml = new String(Files.readAllBytes(target.toPath()), StandardCharsets.UTF_8);
                for (Map.Entry<String, String> c : changes.entrySet()) {
                    String[] key = c.getKey().split("\n", 2);
                    xml = replace(xml, key[0], tags.get(c.getKey()), key[1], c.getValue());
                }
                File part = new File(target.getPath() + ".part");
                Files.write(part.toPath(), xml.getBytes(StandardCharsets.UTF_8));
                if (!part.renameTo(target)) throw new IOException("cannot replace " + target);
            } catch (IOException | InterruptedException e) {
                Log.e(TAG, "cannot save Studio's settings", e);
                problem = e.getMessage();
            }
            String failed = problem;
            boolean didTheme = themeChanged;
            handler.post(() -> {
                if (dead) return;
                saving = false;
                if (failed != null) {
                    Toast.makeText(this, "Couldn't save the settings: " + failed, Toast.LENGTH_LONG).show();
                    updateSave();
                    return;
                }
                edits.clear();
                Toast.makeText(this, "Applied. Studio uses them the next time it opens.", Toast.LENGTH_SHORT).show();
                if (finishAfter) {
                    finish();
                    return;
                }
                if (didTheme) {
                    recreate();
                    return;
                }
                pool.execute(this::load);
            });
        });
    }

    /** The theme through Wine's reg.exe (scripts/places.py), which owns user.reg while its server runs. */
    private void setTheme(String name) throws IOException, InterruptedException {
        RuntimeService.installAssets(this, Runtime.rootfs(this));   // places.py may be newer than the rootfs
        Process p = Runtime.script(this, false, "places.sh", "settheme", name).redirectErrorStream(true).start();
        String out;
        try (InputStream in = p.getInputStream()) {
            out = new String(readAll(in), StandardCharsets.UTF_8).trim();
        }
        p.waitFor();
        try {
            JSONObject got = new JSONObject(out.substring(Math.max(0, out.lastIndexOf('{'))));
            if (!got.optBoolean("ok")) throw new IOException("theme: " + got.optString("error"));
        } catch (JSONException e) {
            throw new IOException("theme: " + out);
        }
    }

    private static String formatOfflineCache(JSONObject stats) {
        if (stats == null)
            return "Checking cached offline assets…";
        int assets = stats.optInt("assets", 0);
        int localFiles = stats.optInt("localFiles", 0);
        long totalMb = Math.round(stats.optLong("totalBytes", 0) / (1024.0 * 1024.0));
        long assetMb = Math.round(stats.optLong("assetsBytes", 0) / (1024.0 * 1024.0));
        return assets + " cached assets (" + assetMb + " MB) • " + localFiles
                + " local files • " + totalMb + " MB total cache";
    }

    private JSONObject runOfflineScript(String... args) {
        try {
            RuntimeService.installAssets(this, Runtime.rootfs(this));
            Process p = Runtime.script(this, false, "offline.sh", args).redirectErrorStream(false).start();
            String out;
            try (InputStream in = p.getInputStream()) {
                out = new String(readAll(in), StandardCharsets.UTF_8).trim();
            }
            p.waitFor();
            int start = out.lastIndexOf('{');
            if (start >= 0) return new JSONObject(out.substring(start));
        } catch (Exception e) {
            Log.w(TAG, "offline.sh " + String.join(" ", args), e);
        }
        return null;
    }

    private void refreshOfflineCache(TextView summary) {
        pool.execute(() -> {
            JSONObject got = runOfflineScript("status");
            handler.post(() -> {
                if (dead) return;
                if (got != null) offlineCacheStats = got;
                summary.setText(formatOfflineCache(offlineCacheStats));
            });
        });
    }

    private void runOfflineCacheAction(String action, TextView summary, TextView cacheBtn, TextView clearBtn) {
        if (offlineCacheBusy) return;
        offlineCacheBusy = true;
        cacheBtn.setEnabled(false);
        clearBtn.setEnabled(false);
        cacheBtn.setText("cache".equals(action) ? "Caching…" : "Cache local files");
        summary.setText("cache".equals(action)
                ? "Scanning local .rbxl/.rbxlx files and caching assets…"
                : "Clearing offline cache…");
        pool.execute(() -> {
            JSONObject res = runOfflineScript(action);
            handler.post(() -> {
                if (dead) return;
                offlineCacheBusy = false;
                cacheBtn.setEnabled(true);
                clearBtn.setEnabled(true);
                cacheBtn.setText("Cache local files");
                if (res != null) {
                    JSONObject st = res.optJSONObject("status");
                    if (st != null) offlineCacheStats = st;
                    if ("cache".equals(action)) {
                        int dl = res.optInt("downloaded", 0);
                        int have = res.optInt("alreadyCached", 0);
                        int fail = res.optInt("failed", 0);
                        String msg = "Cached " + (dl + have) + " assets (" + dl + " new"
                                + (fail > 0 ? ", " + fail + " unavailable" : "") + ").";
                        Toast.makeText(this, msg, Toast.LENGTH_LONG).show();
                    } else {
                        Toast.makeText(this, "Cleared offline asset cache.", Toast.LENGTH_SHORT).show();
                    }
                } else {
                    Toast.makeText(this, "Couldn't update offline cache.", Toast.LENGTH_LONG).show();
                }
                summary.setText(formatOfflineCache(offlineCacheStats));
            });
        });
    }

    /** One setting's value changed in the file's text, inside its section's item; everything else kept as it is. */
    private static String replace(String xml, String section, String tag, String name, String value) throws IOException {
        Matcher item = Pattern.compile("<Item class=\"" + Pattern.quote(section) + "\"[^>]*>").matcher(xml);
        if (!item.find()) throw new IOException("no " + section + " section");
        int start = item.end(), end = xml.indexOf("</Properties>", start);
        if (end < 0) throw new IOException("bad " + section + " section");
        String props = xml.substring(start, end);
        String open = "<" + tag + " name=\"" + escape(name) + "\">";
        int at = props.indexOf(open);
        if (at < 0) throw new IOException("no " + name);
        int close = props.indexOf("</" + tag + ">", at);
        if (close < 0) throw new IOException("bad " + name);
        String inner;
        if (tag.equals("Color3")) {
            String[] rgb = value.split(" ");
            inner = props.substring(at + open.length(), close);
            String[] parts = {"R", "G", "B"};
            for (int i = 0; i < 3; i++)
                inner = inner.replaceFirst("<" + parts[i] + ">[^<]*</" + parts[i] + ">",
                        Matcher.quoteReplacement("<" + parts[i] + ">" + rgb[i] + "</" + parts[i] + ">"));
        } else {
            inner = escape(value);
        }
        props = props.substring(0, at + open.length()) + inner + props.substring(close);
        return xml.substring(0, start) + props + xml.substring(end);
    }

    private static String escape(String s) {
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;");
    }

    // ---------------------------------------------------------------- screen

    private void updateSave() {
        actions.setVisibility(!edits.isEmpty() || saving ? View.VISIBLE : View.GONE);
        save.setText(saving ? "Applying…" : "Apply");
        save.setEnabled(!saving);
        cancel.setEnabled(!saving);
        cancel.setTextColor(saving ? DIM : TEXT);
    }

    private void draw() {
        body.removeAllViews();
        updateSave();
        title.setText("Studio Settings");
        if (!loaded) {
            body.addView(note("Loading Studio's settings…", DIM));
            return;
        }
        if (error != null) {
            body.addView(note(error, BAD));
            return;
        }
        if (RuntimeService.studioRunning())
            body.addView(note(MobileOverlay.atHome
                    ? "Studio is open. Saving closes it, because it rewrites these settings when it exits."
                    : "A place is open in Studio. Close it before saving: Studio rewrites these settings when it exits.", DIM));
        EditText search = field(filter, false);
        search.setHint("Search all settings");
        search.setHintTextColor(DIM);
        search.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) {}
            @Override public void onTextChanged(CharSequence s, int a, int b, int c) {}
            @Override public void afterTextChanged(Editable s) {
                filter = s.toString().trim().toLowerCase(Locale.ROOT);
                drawList();
            }
        });
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, px(44));
        lp.topMargin = px(6);
        body.addView(search, lp);
        settingsList = new LinearLayout(this);
        settingsList.setOrientation(LinearLayout.VERTICAL);
        body.addView(settingsList);
        drawList();
    }

    /** All sections on one page: a header opens its settings downward; a search shows matches everywhere. */
    private void drawList() {
        settingsList.removeAllViews();
        if (!filter.isEmpty()) {
            int found = 0;
            for (String[] sec : SECTIONS) {
                List<Setting> list = settings.get(sec[0]);
                List<Setting> matches = new ArrayList<>();
                for (Setting s : list == null ? new ArrayList<Setting>() : list)
                    if (matches(s, filter)) matches.add(s);
                if (matches.isEmpty()) continue;
                found += matches.size();
                TextView summary = text(sec[1] + " · " + matches.size()
                        + (matches.size() == 1 ? " match" : " matches"), 18, TEXT, true);
                summary.setPadding(0, px(20), 0, px(4));
                settingsList.addView(summary);
                addGroups(matches);
            }
            if (found == 0)
                settingsList.addView(note("No settings match.", DIM));
            return;
        }
        for (String[] sec : SECTIONS) {
            List<Setting> list = settings.get(sec[0]);
            if (list == null) continue;
            settingsList.addView(sectionRow(sec, list));
            settingsList.addView(line());
            if (expanded.contains(sec[0])) addGroups(list);
        }
    }

    /** A setting matches by its name, its category or its section ("Script Editor" finds that group). */
    private boolean matches(Setting s, String query) {
        return s.name.toLowerCase(Locale.ROOT).contains(query)
                || s.cat.toLowerCase(Locale.ROOT).contains(query)
                || label(s.section).toLowerCase(Locale.ROOT).contains(query);
    }

    private View sectionRow(String[] sec, List<Setting> list) {
        LinearLayout row = new LinearLayout(this);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setMinimumHeight(px(56));
        row.setBackground(pressable());
        row.setPadding(px(4), 0, px(4), 0);
        row.addView(text(sec[1], 16, TEXT, true), new LinearLayout.LayoutParams(0, -2, 1));
        int changed = 0;
        for (Setting st : list) if (edits.containsKey(st.section + "\n" + st.name)) changed++;
        row.addView(text((changed > 0 ? changed + " changed · " : "") + list.size()
                + (list.size() == 1 ? " setting" : " settings"), 13, changed > 0 ? TEXT2 : DIM, false));
        row.addView(text(expanded.contains(sec[0]) ? "  ⌄" : "  ›", 20, DIM, false));
        row.setOnClickListener(v -> {
            if (!expanded.remove(sec[0])) expanded.add(sec[0]);
            drawList();
        });
        return row;
    }

    /** Settings under their category headings (Studio's Properties-style grouping). */
    private void addGroups(List<Setting> list) {
        Map<String, List<Setting>> groups = new LinkedHashMap<>();
        for (Setting s : list) groups.computeIfAbsent(s.cat, k -> new ArrayList<>()).add(s);
        List<String> cats = new ArrayList<>(groups.keySet());
        cats.sort(String::compareTo);
        for (String cat : cats) {
            settingsList.addView(heading(cat));
            for (Setting s : groups.get(cat)) {
                settingsList.addView(row(s));
                settingsList.addView(line());
            }
        }
    }

    private View row(Setting s) {
        String v = current(s);
        if (s.tag.equals("offline")) {
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.VERTICAL);
            row.setPadding(0, px(8), 0, px(10));
            LinearLayout top = new LinearLayout(this);
            top.setGravity(Gravity.CENTER_VERTICAL);
            top.addView(text(s.name, 15, TEXT, false), new LinearLayout.LayoutParams(0, -2, 1));
            Switch sw = new Switch(this);
            sw.setChecked(Runtime.offlineMode(this));
            sw.setOnCheckedChangeListener((b, on) -> {
                Runtime.setOfflineMode(this, on);
                Toast.makeText(this, "Offline mode updated", Toast.LENGTH_SHORT).show();
            });
            top.addView(sw);
            row.addView(top);
            TextView hint = text("Opens local .rbxl/.rbxlx files without internet using cached assets.", 12, DIM, false);
            hint.setPadding(0, px(5), 0, 0);
            row.addView(hint);
            row.setOnClickListener(x -> sw.toggle());
            return row;
        }
        if (s.tag.equals("offlinecache")) {
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.VERTICAL);
            row.setPadding(0, px(8), 0, px(12));
            row.addView(text(s.name, 15, TEXT, false));
            TextView summary = text(formatOfflineCache(offlineCacheStats), 12, DIM, false);
            summary.setPadding(0, px(4), 0, px(10));
            row.addView(summary);
            if (offlineCacheStats == null && !offlineCacheBusy)
                refreshOfflineCache(summary);
            LinearLayout btns = new LinearLayout(this);
            btns.setOrientation(LinearLayout.HORIZONTAL);
            TextView cacheBtn = text(offlineCacheBusy ? "Caching…" : "Cache local files", 13.5f, 0xffffffff, true);
            cacheBtn.setGravity(Gravity.CENTER);
            cacheBtn.setPadding(px(14), px(9), px(14), px(9));
            cacheBtn.setBackground(round(ACCENT, px(8), 0));
            cacheBtn.setEnabled(!offlineCacheBusy);
            TextView clearBtn = text("Clear cache", 13.5f, TEXT2, false);
            clearBtn.setGravity(Gravity.CENTER);
            clearBtn.setPadding(px(14), px(9), px(14), px(9));
            clearBtn.setBackground(round(FIELD, px(8), LINE));
            clearBtn.setEnabled(!offlineCacheBusy);
            cacheBtn.setOnClickListener(x -> runOfflineCacheAction("cache", summary, cacheBtn, clearBtn));
            clearBtn.setOnClickListener(x -> runOfflineCacheAction("clear", summary, cacheBtn, clearBtn));
            btns.addView(cacheBtn, new LinearLayout.LayoutParams(-2, -2));
            LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(-2, -2);
            clp.leftMargin = px(10);
            btns.addView(clearBtn, clp);
            row.addView(btns);
            return row;
        }
        if (s.tag.equals("fpscap") || s.tag.equals("panvk")) {
            boolean gpu = s.tag.equals("panvk");
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.VERTICAL);
            row.setPadding(0, px(8), 0, px(10));
            LinearLayout top = new LinearLayout(this);
            top.setGravity(Gravity.CENTER_VERTICAL);
            top.addView(text(s.name, 15, TEXT, false), new LinearLayout.LayoutParams(0, -2, 1));
            Switch sw = new Switch(this);
            sw.setChecked(gpu ? Runtime.panVkEnabled(this) : player.studiodroid.overlay.BatteryFrameCap.enabled(this));
            sw.setOnCheckedChangeListener((b, on) -> {
                if (gpu) Runtime.setPanVkEnabled(this, on);
                else player.studiodroid.overlay.BatteryFrameCap.setEnabled(this, on);
            });
            top.addView(sw);
            row.addView(top);
            TextView hint = text(gpu
                    ? "Automatic on compatible MediaTek phones with Mali-G52, G57, G68 or G76 graphics. Turn off and restart Studio to use software rendering."
                    : "Saves battery and CPU while not charging. Takes effect right away.", 12, DIM, false);
            hint.setPadding(0, px(5), 0, 0);
            row.addView(hint);
            row.setOnClickListener(x -> sw.toggle());
            return row;
        }
        if (s.tag.equals("memoryopts")) {
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.VERTICAL);
            row.setPadding(0, px(8), 0, px(10));

            LinearLayout top = new LinearLayout(this);
            top.setGravity(Gravity.CENTER_VERTICAL);
            LinearLayout titleBox = new LinearLayout(this);
            titleBox.setOrientation(LinearLayout.VERTICAL);
            titleBox.addView(text(s.name, 15, TEXT, false));
            TextView summary = text("", 12, DIM, false);
            summary.setPadding(0, px(2), 0, 0);
            titleBox.addView(summary);
            top.addView(titleBox, new LinearLayout.LayoutParams(0, -2, 1));

            TextView dropBtn = text(memoryOptsExpanded ? "\u25b4" : "\u25be", 16, TEXT2, true);
            dropBtn.setGravity(Gravity.CENTER);
            dropBtn.setPadding(px(10), px(6), px(10), px(6));
            dropBtn.setBackground(round(RAISE, px(8), LINE));
            LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(px(36), px(34));
            dlp.rightMargin = px(10);
            top.addView(dropBtn, dlp);

            Switch master = new Switch(this);
            top.addView(master);
            row.addView(top);

            String tierNote = Runtime.unsupportedRam(this)
                    ? "Default ON for 3 GB or less. Applies the next time Studio starts."
                    : Runtime.veryLowMemoryDevice(this)
                    ? "Optional on 4\u20135 GB devices. Applies the next time Studio starts."
                    : "6 GB+ devices run normal settings by default. Applies the next time Studio starts.";
            TextView hint = text(tierNote, 12, DIM, false);
            hint.setPadding(0, px(5), 0, 0);
            row.addView(hint);

            LinearLayout dropdown = new LinearLayout(this);
            dropdown.setOrientation(LinearLayout.VERTICAL);
            dropdown.setPadding(px(12), px(8), px(12), px(10));
            dropdown.setBackground(round(RAISE, px(10), LINE));
            LinearLayout.LayoutParams ddLp = new LinearLayout.LayoutParams(-1, -2);
            ddLp.topMargin = px(8);
            dropdown.setVisibility(memoryOptsExpanded ? View.VISIBLE : View.GONE);

            final boolean[] syncing = {false};
            Switch[] childSwitches = new Switch[6];
            Runnable updateSummary = () -> {
                int count = (Runtime.memorySaver(this) ? 1 : 0)
                        + (Runtime.optDxvkSlabs(this) ? 1 : 0)
                        + (Runtime.optTrimPlugins(this) ? 1 : 0)
                        + (!Runtime.cloudPlugins(this) ? 1 : 0)
                        + (Runtime.optSmallShaderCache(this) ? 1 : 0);
                summary.setText(count == 5 ? "All 5 optimizations active"
                        : count == 0 ? "Normal settings (0 of 5 active)"
                        : count + " of 5 optimizations active");
                syncing[0] = true;
                master.setChecked(count == 5);
                if (childSwitches[0] != null) childSwitches[0].setChecked(Runtime.memorySaver(this));
                if (childSwitches[1] != null) childSwitches[1].setChecked(Runtime.optDxvkSlabs(this));
                if (childSwitches[2] != null) childSwitches[2].setChecked(Runtime.optTrimPlugins(this));
                if (childSwitches[3] != null) childSwitches[3].setChecked(!Runtime.cloudPlugins(this));
                if (childSwitches[4] != null) childSwitches[4].setChecked(Runtime.optSmallShaderCache(this));
                if (childSwitches[5] != null) childSwitches[5].setChecked(Runtime.autoTrimDesktop(this));
                syncing[0] = false;
            };

            String[][] items = {
                    {"Memory saver (low-VRAM mode)", "Tighter texture/VRAM budget, edit quality 3, and single malloc arena."},
                    {"Tight DXVK memory slabs (16 MB)", "Prevents 128 MB Vulkan slab over-allocation (192 MB cap)."},
                    {"Trim optional built-in plugins", "Mobile mode skips Assistant, Clothing, Comments and more; desktop mode skips Find All, Debugger, Material Manager and more."},
                    {"Disable cloud plugins", "Stops auto-loading Roblox cloud plugins (~88\u2013139 MB saved)."},
                    {"Smaller shader cache (64 MB)", "Caps Mesa shader cache at 64 MB instead of 128 MB."},
                    // (Not one of the five: it only acts when it has to.)
                    {"Trim automatically in desktop mode", "Skips the optional built-in plugins when memory is low as desktop mode starts."},
            };
            for (int i = 0; i < items.length; i++) {
                final int idx = i;
                LinearLayout itemRow = new LinearLayout(this);
                itemRow.setOrientation(LinearLayout.VERTICAL);
                itemRow.setPadding(0, i == 0 ? px(2) : px(8), 0, px(6));
                LinearLayout itemTop = new LinearLayout(this);
                itemTop.setGravity(Gravity.CENTER_VERTICAL);
                itemTop.addView(text(items[i][0], 14, TEXT, false), new LinearLayout.LayoutParams(0, -2, 1));
                Switch sw = new Switch(this);
                childSwitches[i] = sw;
                sw.setOnCheckedChangeListener((b, on) -> {
                    if (syncing[0]) return;
                    if (idx == 0) Runtime.setMemorySaver(this, on);
                    else if (idx == 1) Runtime.setOptDxvkSlabs(this, on);
                    else if (idx == 2) Runtime.setOptTrimPlugins(this, on);
                    else if (idx == 3) Runtime.setCloudPlugins(this, !on);
                    else if (idx == 4) Runtime.setOptSmallShaderCache(this, on);
                    else if (idx == 5) Runtime.setAutoTrimDesktop(this, on);
                    updateSummary.run();
                    if (idx == 3) draw();
                    Toast.makeText(this, "Memory setting updated. Applies the next time Studio starts.", Toast.LENGTH_SHORT).show();
                });
                itemTop.addView(sw);
                itemRow.addView(itemTop);
                TextView sub = text(items[i][1], 11.5f, DIM, false);
                sub.setPadding(0, px(2), 0, 0);
                itemRow.addView(sub);
                itemRow.setOnClickListener(x -> sw.toggle());
                dropdown.addView(itemRow);
            }

            TextView applyAllBtn = text(Runtime.allMemoryOptsEnabled(this) ? "Reset to normal settings" : "Apply all memory optimizations", 13.5f, Color.WHITE, true);
            applyAllBtn.setGravity(Gravity.CENTER);
            applyAllBtn.setPadding(px(12), px(10), px(12), px(10));
            applyAllBtn.setBackground(round(ACCENT, px(8), 0));
            LinearLayout.LayoutParams btnLp = new LinearLayout.LayoutParams(-1, -2);
            btnLp.topMargin = px(8);
            applyAllBtn.setOnClickListener(x -> {
                boolean enableAll = !Runtime.allMemoryOptsEnabled(this);
                Runtime.setAllMemoryOpts(this, enableAll);
                draw();
                Toast.makeText(this, enableAll
                        ? "All memory optimizations enabled. Applies the next time Studio starts."
                        : "Normal settings restored. Applies the next time Studio starts.", Toast.LENGTH_SHORT).show();
            });
            dropdown.addView(applyAllBtn, btnLp);
            row.addView(dropdown, ddLp);

            updateSummary.run();

            master.setOnCheckedChangeListener((b, on) -> {
                if (syncing[0]) return;
                Runtime.setAllMemoryOpts(this, on);
                draw();
                Toast.makeText(this, on
                        ? "All memory optimizations enabled. Applies the next time Studio starts."
                        : "Normal settings restored. Applies the next time Studio starts.", Toast.LENGTH_SHORT).show();
            });

            View.OnClickListener toggleDrop = x -> {
                memoryOptsExpanded = !memoryOptsExpanded;
                dropdown.setVisibility(memoryOptsExpanded ? View.VISIBLE : View.GONE);
                dropBtn.setText(memoryOptsExpanded ? "\u25b4" : "\u25be");
            };
            dropBtn.setOnClickListener(toggleDrop);
            titleBox.setOnClickListener(toggleDrop);
            return row;
        }
        if (s.tag.equals("resscale")) {
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.VERTICAL);
            row.setPadding(0, px(8), 0, px(12));
            int cur = Runtime.resolutionScale(this);
            int autoPct = Runtime.autoResolutionScalePercent(this);
            LinearLayout top = new LinearLayout(this);
            top.setGravity(Gravity.CENTER_VERTICAL);
            top.addView(text(s.name, 15, TEXT, false), new LinearLayout.LayoutParams(0, -2, 1));
            TextView badge = text(cur == 0 ? "Auto (" + autoPct + "%)" : cur + "%", 13, cur == 0 ? DIM : TEXT, cur != 0);
            top.addView(badge);
            row.addView(top);

            LinearLayout bar = new LinearLayout(this);
            bar.setPadding(px(3), px(3), px(3), px(3));
            bar.setBackground(round(FIELD, px(9), LINE));
            int[] scales = Runtime.RESOLUTION_SCALES;
            TextView[] tabs = new TextView[scales.length + 1];
            Runnable paintTabs = () -> {
                int active = Runtime.resolutionScale(this);
                boolean chosen = active != 0;
                boolean preset = false;
                for (int scale : scales) if (scale == active) preset = true;
                badge.setText(active == 0 ? "Auto (" + autoPct + "%)" : active + "%");
                badge.setTextColor(active == 0 ? DIM : TEXT);
                for (int i = 0; i < scales.length; i++) {
                    boolean on = scales[i] == active;
                    tabs[i].setTextColor(on ? (chosen ? Color.WHITE : TEXT) : DIM);
                    tabs[i].setTypeface(Typeface.create(on ? "sans-serif" : "sans-serif-medium",
                            on ? Typeface.BOLD : Typeface.NORMAL));
                    tabs[i].setBackground(on ? round(chosen ? ACCENT : RAISE, px(7), chosen ? 0 : LINE) : pressable());
                }
                boolean onCustom = chosen && !preset;
                tabs[scales.length].setTextColor(onCustom ? Color.WHITE : DIM);
                tabs[scales.length].setTypeface(Typeface.create(onCustom ? "sans-serif" : "sans-serif-medium",
                        onCustom ? Typeface.BOLD : Typeface.NORMAL));
                tabs[scales.length].setBackground(onCustom ? round(ACCENT, px(7), 0) : pressable());
            };
            for (int i = 0; i < scales.length; i++) {
                final int pct = scales[i];
                TextView btn = text(pct == 0 ? "Auto" : pct + "%", 12.5f, DIM, false);
                btn.setGravity(Gravity.CENTER);
                btn.setSingleLine(true);
                btn.setOnClickListener(x -> {
                    Runtime.setResolutionScale(this, pct);
                    paintTabs.run();
                    Toast.makeText(this, pct == 0
                            ? "Resolution set to Auto (" + autoPct + "%). Applies on next Studio start."
                            : "Resolution set to " + pct + "%. Applies on next Studio start.", Toast.LENGTH_SHORT).show();
                });
                tabs[i] = btn;
                bar.addView(btn, new LinearLayout.LayoutParams(0, px(34), pct == 0 ? 1.15f : 1f));
            }
            TextView custom = text("Custom", 12f, DIM, false);
            custom.setGravity(Gravity.CENTER);
            custom.setSingleLine(true);
            custom.setOnClickListener(x -> editResolutionScale(paintTabs));
            tabs[scales.length] = custom;
            bar.addView(custom, new LinearLayout.LayoutParams(0, px(34), 1.1f));
            paintTabs.run();
            LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(-1, -2);
            blp.topMargin = px(8);
            row.addView(bar, blp);

            TextView hint = text("Auto uses " + autoPct + "% on this device. Choose " + Runtime.MIN_RESOLUTION_SCALE
                    + "–" + Runtime.MAX_RESOLUTION_SCALE + "% or type a custom value. Studio may limit how low "
                    + "the 3D view can go. Applies the next time Studio starts.", 12, DIM, false);
            hint.setPadding(0, px(6), 0, 0);
            row.addView(hint);
            return row;
        }
        if (s.tag.equals("cloudplugins")) {
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.VERTICAL);
            row.setPadding(0, px(8), 0, px(10));
            LinearLayout top = new LinearLayout(this);
            top.setGravity(Gravity.CENTER_VERTICAL);
            top.addView(text(s.name, 15, TEXT, false), new LinearLayout.LayoutParams(0, -2, 1));
            Switch sw = new Switch(this);
            sw.setChecked(Runtime.cloudPlugins(this));
            sw.setOnCheckedChangeListener((b, on) -> {
                Runtime.setCloudPlugins(this, on);
                Toast.makeText(this, "Cloud plugins updated. Applies the next time Studio starts.", Toast.LENGTH_SHORT).show();
            });
            top.addView(sw);
            row.addView(top);
            TextView hint = text("Loads Roblox cloud plugins automatically when Studio starts. May use more memory.", 12, DIM, false);
            hint.setPadding(0, px(5), 0, 0);
            row.addView(hint);
            row.setOnClickListener(x -> sw.toggle());
            return row;
        }
        if (s.tag.equals("bool")) {
            LinearLayout row = new LinearLayout(this);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setMinimumHeight(px(50));
            row.addView(text(s.name, 15, TEXT, false), new LinearLayout.LayoutParams(0, -2, 1));
            Switch sw = new Switch(this);
            sw.setChecked(v.equals("true"));
            sw.setOnCheckedChangeListener((b, on) -> set(s, on ? "true" : "false"));
            row.addView(sw);
            row.setOnClickListener(x -> sw.toggle());
            return row;
        }
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.VERTICAL);
        row.setPadding(0, px(8), 0, px(10));
        TextView name = text(s.name, 15, TEXT, false);
        name.setPadding(0, 0, 0, px(6));
        row.addView(name);
        if (s.tag.equals("theme")) {
            String[] themes = {"Default", "Light", "Dark"};
            String[] labels = {"Default (follows the system)", "Light", "Dark"};
            TextView pick = text(labels[Math.max(0, java.util.Arrays.asList(themes).indexOf(v))] + "  ▾", 15, TEXT2, false);
            pick.setGravity(Gravity.CENTER_VERTICAL);
            pick.setPadding(px(12), 0, px(12), 0);
            pick.setBackground(round(FIELD, px(8), LINE));
            pick.setOnClickListener(x -> {
                PopupMenu menu = new PopupMenu(this, pick);
                for (int i = 0; i < themes.length; i++) menu.getMenu().add(0, i, i, labels[i]);
                menu.setOnMenuItemClickListener(m -> {
                    set(s, themes[m.getItemId()]);
                    pick.setText(labels[m.getItemId()] + "  ▾");
                    return true;
                });
                menu.show();
            });
            row.addView(pick, new LinearLayout.LayoutParams(-1, px(44)));
            TextView hint = text("Studio reads this when it starts.", 12, DIM, false);
            hint.setPadding(0, px(5), 0, 0);
            row.addView(hint);
        } else if (s.tag.equals("token")) {
            TextView pick = text(enumLabel(s, v) + "  ▾", 15, TEXT2, false);
            pick.setGravity(Gravity.CENTER_VERTICAL);
            pick.setPadding(px(12), 0, px(12), 0);
            pick.setBackground(round(FIELD, px(8), LINE));
            pick.setOnClickListener(x -> {
                PopupMenu menu = new PopupMenu(this, pick);
                JSONArray items = enums.optJSONArray(s.enumName);
                for (int i = 0; items != null && i < items.length(); i++) {
                    JSONArray it = items.optJSONArray(i);
                    menu.getMenu().add(0, i, i, spaced(it.optString(0)));
                }
                menu.setOnMenuItemClickListener(m -> {
                    JSONArray it = items.optJSONArray(m.getItemId());
                    set(s, String.valueOf(it.optInt(1)));
                    pick.setText(enumLabel(s, current(s)) + "  ▾");
                    return true;
                });
                menu.show();
            });
            row.addView(pick, new LinearLayout.LayoutParams(-1, px(44)));
        } else if (s.tag.equals("Color3")) {
            LinearLayout line = new LinearLayout(this);
            line.setGravity(Gravity.CENTER_VERTICAL);
            View swatch = new View(this);
            swatch.setBackground(round(color(v), px(6), LINE));
            line.addView(swatch, new LinearLayout.LayoutParams(px(36), px(36)));
            EditText hex = field(hex(v), false);
            hex.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
            hex.addTextChangedListener(new TextWatcher() {
                @Override public void beforeTextChanged(CharSequence t, int a, int b, int c) {}
                @Override public void onTextChanged(CharSequence t, int a, int b, int c) {}
                @Override public void afterTextChanged(Editable t) {
                    String h = t.toString().trim().replace("#", "");
                    if (!h.matches("[0-9a-fA-F]{6}")) return;
                    int c = Integer.parseInt(h, 16);
                    set(s, String.format(Locale.ROOT, "%s %s %s", unit(c >> 16), unit(c >> 8), unit(c)));
                    swatch.setBackground(round(0xff000000 | c, px(6), LINE));
                }
            });
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, px(44), 1);
            lp.leftMargin = px(10);
            line.addView(hex, lp);
            row.addView(line);
        } else {
            boolean number = !s.tag.equals("string");
            EditText f = field(number ? plain(v) : v, number);
            if (number && (s.tag.equals("int") || s.tag.equals("int64")))
                f.setInputType(InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_FLAG_SIGNED);
            f.addTextChangedListener(new TextWatcher() {
                @Override public void beforeTextChanged(CharSequence t, int a, int b, int c) {}
                @Override public void onTextChanged(CharSequence t, int a, int b, int c) {}
                @Override public void afterTextChanged(Editable t) {
                    String text = t.toString().trim();
                    if (number) {
                        try {
                            if (s.tag.startsWith("int")) Long.parseLong(text);
                            else Double.parseDouble(text);
                        } catch (NumberFormatException e) {
                            return;   // half-typed: kept as it was until it is a number
                        }
                        if (plain(s.value).equals(text)) text = s.value;
                    }
                    set(s, text);
                }
            });
            row.addView(f, new LinearLayout.LayoutParams(-1, px(44)));
        }
        return row;
    }

    private String label(String cls) {
        for (String[] s : SECTIONS) if (s[0].equals(cls)) return s[1];
        return cls;
    }

    /** An enum value's item name as Studio shows it ("AutoIndentRule" 1 -> "Absolute"). */
    private String enumLabel(Setting s, String v) {
        JSONArray items = enums.optJSONArray(s.enumName);
        for (int i = 0; items != null && i < items.length(); i++) {
            JSONArray it = items.optJSONArray(i);
            if (String.valueOf(it.optInt(1)).equals(v)) return spaced(it.optString(0));
        }
        return v;
    }

    /** "KeepLocalFiles" -> "Keep Local Files". */
    private static String spaced(String s) {
        return s.replaceAll("(?<=[a-z])(?=[A-Z])", " ");
    }

    /** "1.000000" -> "1", for a number field. */
    private static String plain(String v) {
        try {
            double d = Double.parseDouble(v);
            if (d == Math.rint(d) && Math.abs(d) < 1e15) return String.valueOf((long) d);
            return String.valueOf(d);
        } catch (NumberFormatException e) {
            return v;
        }
    }

    private static int color(String rgb) {
        String[] p = rgb.split(" ");
        try {
            return Color.rgb(channel(p[0]), channel(p[1]), channel(p[2]));
        } catch (RuntimeException e) {
            return Color.BLACK;
        }
    }

    private static int channel(String v) {
        return Math.max(0, Math.min(255, Math.round(Float.parseFloat(v) * 255)));
    }

    private static String hex(String rgb) {
        return String.format(Locale.ROOT, "#%06X", color(rgb) & 0xffffff);
    }

    private static String unit(int c) {
        float v = (c & 0xff) / 255f;
        return v == 0 || v == 1 ? String.valueOf((int) v) : String.valueOf(v);
    }

    /** Ask for a custom render resolution percent; the value is saved and AFTER refreshes the row. */
    private void editResolutionScale(Runnable after) {
        int cur = Runtime.resolutionScale(this);
        int shown = cur != 0 ? cur : Runtime.autoResolutionScalePercent(this);
        EditText f = field(String.valueOf(shown), false);
        f.setInputType(InputType.TYPE_CLASS_NUMBER);
        f.setHint(Runtime.MIN_RESOLUTION_SCALE + "–" + Runtime.MAX_RESOLUTION_SCALE);
        f.setSelectAllOnFocus(true);
        LinearLayout box = new LinearLayout(this);
        box.setPadding(px(20), px(8), px(20), 0);
        box.addView(f, new LinearLayout.LayoutParams(-1, px(46)));
        AlertDialog d = new AlertDialog.Builder(this, builtDark ? android.R.style.Theme_Material_Dialog_Alert
                : android.R.style.Theme_Material_Light_Dialog_Alert)
                .setTitle("Custom render resolution")
                .setView(box)
                .setPositiveButton("Set", null)
                .setNegativeButton("Cancel", null)
                .show();
        d.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            String text = f.getText().toString().trim();
            int pct;
            try {
                pct = Integer.parseInt(text);
            } catch (NumberFormatException e) {
                pct = -1;
            }
            if (pct < Runtime.MIN_RESOLUTION_SCALE || pct > Runtime.MAX_RESOLUTION_SCALE) {
                Toast.makeText(this, "Enter a whole number from " + Runtime.MIN_RESOLUTION_SCALE + " to "
                        + Runtime.MAX_RESOLUTION_SCALE, Toast.LENGTH_SHORT).show();
                return;
            }
            Runtime.setResolutionScale(this, pct);
            d.dismiss();
            after.run();
            Toast.makeText(this, "Resolution set to " + pct + "%. Applies on next Studio start.",
                    Toast.LENGTH_SHORT).show();
        });
    }

    private EditText field(String value, boolean number) {
        EditText f = new EditText(this);
        f.setText(value);
        f.setSingleLine(true);
        f.setTextSize(15);
        f.setTextColor(TEXT);
        f.setPadding(px(12), 0, px(12), 0);
        f.setBackground(round(FIELD, px(8), LINE));
        if (number)
            f.setInputType(InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_FLAG_DECIMAL | InputType.TYPE_NUMBER_FLAG_SIGNED);
        return f;
    }

    private TextView heading(String s) {
        TextView t = text(s, 17, TEXT, true);
        t.setPadding(0, px(18), 0, px(6));
        return t;
    }

    private TextView note(String s, int color) {
        TextView t = text(s, 14, color, false);
        t.setPadding(0, px(14), 0, px(6));
        return t;
    }

    // ---------------------------------------------------------------- bits

    private static byte[] readAll(InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        for (int n; (n = in.read(buf)) > 0; )
            out.write(buf, 0, n);
        return out.toByteArray();
    }

    private TextView text(String s, float size, int color, boolean bold) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(size);
        t.setTextColor(color);
        t.setTypeface(bold ? Typeface.create("sans-serif", Typeface.BOLD) : Typeface.create("sans-serif-medium", Typeface.NORMAL));
        return t;
    }

    private View line() {
        View v = new View(this);
        v.setBackgroundColor(LINE);
        v.setLayoutParams(new LinearLayout.LayoutParams(-1, Math.max(1, px(1) / 2)));
        return v;
    }

    private GradientDrawable round(int fill, int radius, int stroke) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(fill);
        d.setCornerRadius(radius);
        if (stroke != 0)
            d.setStroke(Math.max(1, px(1)), stroke);
        return d;
    }

    private android.graphics.drawable.Drawable pressable() {
        android.graphics.drawable.StateListDrawable s = new android.graphics.drawable.StateListDrawable();
        s.addState(new int[] {android.R.attr.state_pressed}, round(WASH, px(6), 0));
        s.addState(new int[] {}, round(Color.TRANSPARENT, px(6), 0));
        return s;
    }

    private int px(float v) {
        return Math.round(v * dp);
    }
}

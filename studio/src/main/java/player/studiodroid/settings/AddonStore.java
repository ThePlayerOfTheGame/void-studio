package player.studiodroid.settings;

import android.content.Context;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import player.studiodroid.runtime.Runtime;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Storage, metadata parsing, toggle sync, and remote registry updates for Void Studio add-ons.
 *
 * Built-in add-ons ship in APK assets (scripts/StudioDroid*.luau). Community and custom add-ons
 * live in AppData/Local/Roblox/Void/Addons/ and are mirrored into Studio's Plugins/ folder as .lua
 * when enabled. Enabled/disabled state and installed metadata persist in
 * /root/.studio-droid-addons.json, which studio.sh also honors on every launch.
 */
public final class AddonStore {
    public static final String DEFAULT_REGISTRY_URL =
            "https://raw.githubusercontent.com/ThePlayerOfTheGame/void-studio/studio/addons/registry.json";
    private static final String STATE_REL = "root/.studio-droid-addons.json";
    private static final String PLUGINS_REL =
            "root/prefix/drive_c/users/user/AppData/Local/Roblox/Plugins";
    private static final String COMMUNITY_REL =
            "root/prefix/drive_c/users/user/AppData/Local/Roblox/Void/Addons";
    private static final int MAX_ADDON_BYTES = 2 * 1024 * 1024;
    private static final int CONNECT_TIMEOUT_MS = 10_000;
    private static final int READ_TIMEOUT_MS = 15_000;

    private static final Pattern TAG_NAME = Pattern.compile("(?m)^--\\s*@name\\s+(.+)$");
    private static final Pattern TAG_VERSION = Pattern.compile("(?m)^--\\s*@version\\s+(.+)$");
    private static final Pattern TAG_AUTHOR = Pattern.compile("(?m)^--\\s*@author\\s+(.+)$");
    private static final Pattern TAG_DESC = Pattern.compile("(?m)^--\\s*@description\\s+(.+)$");
    private static final Pattern TAG_FORM = Pattern.compile("(?m)^--\\s*@form-?factors?\\s+(.+)$");
    private static final Pattern TAG_SOURCE = Pattern.compile("(?m)^--\\s*@source\\s+(.+)$");
    private static final Pattern LUA_NAME = Pattern.compile("\\bname\\s*=\\s*\"([^\"]+)\"");
    private static final Pattern LUA_VERSION = Pattern.compile("\\bversion\\s*=\\s*\"([^\"]+)\"");
    private static final Pattern LUA_FORM_STR = Pattern.compile("\\bformFactors?\\s*=\\s*\"([^\"]+)\"");
    private static final Pattern LUA_FORM_TBL = Pattern.compile("\\bformFactors\\s*=\\s*\\{([^}]*)\\}");

    public static final class OptionDef {
        public final String key;
        public final String label;
        public final String description;
        public final String defaultValue;
        public final String[] values;
        public final String[] labels;

        public OptionDef(String key, String label, String description,
                         String defaultValue, String[] values, String[] labels) {
            this.key = key;
            this.label = label;
            this.description = description;
            this.defaultValue = defaultValue;
            this.values = values;
            this.labels = labels;
        }

        public String labelFor(String value) {
            String target = value == null ? defaultValue : value;
            for (int i = 0; i < values.length; i++) {
                if (values[i].equals(target)) return labels[i];
            }
            return labels.length > 0 ? labels[0] : target;
        }

        public boolean isOnOff() {
            return values != null && values.length == 2
                    && (("on".equals(values[0]) && "off".equals(values[1]))
                    || ("off".equals(values[0]) && "on".equals(values[1])));
        }
    }

    private static final String[] ON_OFF_VALUES = {"on", "off"};
    private static final String[] ON_OFF_LABELS = {"On", "Off"};
    private static final String[] EDGE_VALUES = {"right", "left", "top", "bottom"};
    private static final String[] EDGE_LABELS = {"Right", "Left", "Top", "Bottom"};

    public static final class BuiltinDef {
        public final String id;
        public final String name;
        public final String version;
        public final String description;
        public final String formFactors;
        public final String assetPath;
        public final String pluginFilename;
        public final List<OptionDef> options;

        BuiltinDef(String id, String name, String version, String description,
                   String formFactors, String assetPath, String pluginFilename, List<OptionDef> options) {
            this.id = id;
            this.name = name;
            this.version = version;
            this.description = description;
            this.formFactors = formFactors;
            this.assetPath = assetPath;
            this.pluginFilename = pluginFilename;
            this.options = options == null ? Collections.emptyList() : Collections.unmodifiableList(options);
        }
    }

    private static List<BuiltinDef> builtins(boolean tablet) {
        String snapDefault = tablet ? "off" : "on";
        return Arrays.asList(
                new BuiltinDef(
                        "animators",
                        "Moon & Eclipse Animators",
                        "1.3",
                        "Adjust edge snapping, attached transport controls, DockWidget sizing, and touch scrolling for Moon Animator 2 and Eclipse Animator.",
                        "all",
                        "scripts/StudioDroidAnimators.luau",
                        "StudioDroidAnimators.lua",
                        Arrays.asList(
                                new OptionDef("moonEdgeSnap", "Moon Animator edge snap",
                                        "Dock Moon Animator timeline flush to the top edge",
                                        snapDefault, ON_OFF_VALUES, ON_OFF_LABELS),
                                new OptionDef("eclipseEdgeSnap", "Eclipse Animator edge snap",
                                        "Dock Eclipse Animator timeline & Home flush to the top edge",
                                        snapDefault, ON_OFF_VALUES, ON_OFF_LABELS),
                                new OptionDef("moonControlsEdge", "Moon controls edge",
                                        "Attach Moon Animator transport buttons to this edge",
                                        "right", EDGE_VALUES, EDGE_LABELS),
                                new OptionDef("eclipseControlsEdge", "Eclipse controls edge",
                                        "Attach Eclipse Animator transport buttons to this edge",
                                        "right", EDGE_VALUES, EDGE_LABELS),
                                new OptionDef("transportBar", "Transport control buttons",
                                        "Show the 5-button Play/Step/Snap/Mode control bar",
                                        "on", ON_OFF_VALUES, ON_OFF_LABELS),
                                new OptionDef("dockWidgetFit", "Fit Eclipse DockWidget",
                                        "Prevent 1.4x tablet clipping inside Eclipse's DockWidget window",
                                        "on", ON_OFF_VALUES, ON_OFF_LABELS)
                        )
                ),
                new BuiltinDef(
                        "sbs",
                        "Studio Build Suite",
                        "1.0",
                        "Scaled touch toolbar, collapse pill, and scroll controls for Studio Build Suite.",
                        "all",
                        "scripts/StudioDroidSBS.luau",
                        "StudioDroidSBS.lua",
                        Arrays.asList(
                                new OptionDef("edgeSnap", "Anchor toolbar below tab strip",
                                        "Snap SBS toolbar to the top edge under the tab strip",
                                        snapDefault, ON_OFF_VALUES, ON_OFF_LABELS)
                        )
                ),
                new BuiltinDef(
                        "rojo",
                        "Rojo",
                        "1.0",
                        "Rojo v7 multi-widget DockWidgetPluginGui support and Connect toast handling.",
                        "all",
                        "scripts/StudioDroidRojo.luau",
                        "StudioDroidRojo.lua",
                        Arrays.asList(
                                new OptionDef("ignoreHelpers", "Ignore helper UUID widgets",
                                        "Prevent Roact tooltip widgets from closing the main Rojo panel",
                                        "on", ON_OFF_VALUES, ON_OFF_LABELS),
                                new OptionDef("connectToast", "Auto-allow Connect toast",
                                        "Allow Rojo sync confirmation modals opened from in-viewport toasts",
                                        "on", ON_OFF_VALUES, ON_OFF_LABELS)
                        )
                )
        );
    }

    public static final class AddonEntry {
        public String id;
        public String name;
        public String version;
        public String author;
        public String description;
        public String formFactors; // "all", "phone", "tablet"
        public String pluginFilename; // e.g. MyAddon.lua
        public String sourcePath; // asset path for built-in, absolute path for community/custom
        public String sourceUrl;
        public String sha256;
        public boolean builtin;
        public boolean custom;
        public boolean enabled;
        public boolean updateAvailable;
        public String latestVersion;
        public String updateUrl;
        public String updateSha256;
        public RegistryAddon updateRemote;
        public List<OptionDef> optionDefs = Collections.emptyList();
        public Map<String, String> optionValues = new LinkedHashMap<>();
    }

    public static final class RegistryAddon {
        public String id;
        public String name;
        public String version;
        public String author;
        public String description;
        public String formFactors;
        public String filename;
        public String url;
        public String sha256;
    }

    private static final Object STATE_LOCK = new Object();

    private AddonStore() {}

    public static File pluginsDir(Context ctx) {
        return new File(Runtime.rootfs(ctx), PLUGINS_REL);
    }

    public static File communityDir(Context ctx) {
        return new File(Runtime.rootfs(ctx), COMMUNITY_REL);
    }

    public static File stateFile(Context ctx) {
        return new File(Runtime.rootfs(ctx), STATE_REL);
    }

    public static JSONObject loadState(Context ctx) {
        File f = stateFile(ctx);
        if (!f.isFile()) return new JSONObject();
        try {
            byte[] raw = readFileBytes(f);
            return new JSONObject(new String(raw, StandardCharsets.UTF_8));
        } catch (Exception e) {
            return new JSONObject();
        }
    }

    public static void saveState(Context ctx, JSONObject state) throws IOException {
        File f = stateFile(ctx);
        File parent = f.getParentFile();
        if (parent != null && !parent.isDirectory()) parent.mkdirs();
        String json;
        try {
            json = state.toString(2);
        } catch (JSONException e) {
            json = state.toString();
        }
        byte[] data = json.getBytes(StandardCharsets.UTF_8);
        File tmp = new File(parent, f.getName() + ".part");
        writeFileBytes(tmp, data);
        if (!tmp.renameTo(f)) {
            writeFileBytes(f, data);
            tmp.delete();
        }
    }

    public static String getRegistryUrl(Context ctx) {
        String url = loadState(ctx).optString("registryUrl", "").trim();
        return url.isEmpty() ? DEFAULT_REGISTRY_URL : url;
    }

    public static void setRegistryUrl(Context ctx, String url) throws IOException {
        synchronized (STATE_LOCK) {
            JSONObject state = loadState(ctx);
            try {
                String trimmed = url == null ? "" : url.trim();
                if (trimmed.isEmpty() || DEFAULT_REGISTRY_URL.equals(trimmed)) {
                    state.remove("registryUrl");
                } else {
                    state.put("registryUrl", trimmed);
                }
            } catch (JSONException ignored) {}
            saveState(ctx, state);
        }
    }

    public static Set<String> getDisabledSet(JSONObject state) {
        Set<String> out = new HashSet<>();
        JSONArray arr = state.optJSONArray("disabled");
        if (arr != null) {
            for (int i = 0; i < arr.length(); i++) {
                String v = arr.optString(i, "").trim();
                if (!v.isEmpty()) out.add(v);
            }
        }
        return out;
    }

    public static List<AddonEntry> listInstalled(Context ctx) {
        JSONObject state = loadState(ctx);
        Set<String> disabled = getDisabledSet(state);
        JSONObject metaMap = state.optJSONObject("installed");
        if (metaMap == null) metaMap = new JSONObject();
        File pDir = pluginsDir(ctx);
        File cDir = communityDir(ctx);

        List<AddonEntry> list = new ArrayList<>();
        Set<String> seenFilenames = new HashSet<>();

        boolean tablet = Runtime.isTablet(ctx);
        for (BuiltinDef b : builtins(tablet)) {
            AddonEntry e = new AddonEntry();
            e.id = b.id;
            e.name = b.name;
            e.version = b.version;
            e.author = "Void Studio";
            e.description = b.description;
            e.formFactors = normalizeFormFactor(b.formFactors);
            e.pluginFilename = b.pluginFilename;
            e.sourcePath = b.assetPath;
            e.builtin = true;
            e.custom = false;
            e.optionDefs = b.options;
            e.optionValues = readOptionValues(state, b.id, b.options, tablet);
            String stem = stripExt(b.pluginFilename);
            e.enabled = !disabled.contains(b.pluginFilename) && !disabled.contains(stem);
            File installedCopy = new File(pDir, b.pluginFilename);
            if (installedCopy.isFile()) {
                try {
                    e.sha256 = sha256Hex(readFileBytes(installedCopy));
                } catch (IOException ignored) {}
            }
            seenFilenames.add(b.pluginFilename.toLowerCase(Locale.ROOT));
            list.add(e);
        }

        File[] communityFiles = cDir.listFiles();
        if (communityFiles != null) {
            Arrays.sort(communityFiles, (a, b) -> a.getName().compareToIgnoreCase(b.getName()));
            for (File f : communityFiles) {
                if (!f.isFile()) continue;
                String fn = f.getName();
                String lower = fn.toLowerCase(Locale.ROOT);
                if (!lower.endsWith(".lua") && !lower.endsWith(".luau")) continue;
                String pluginFn = stripExt(fn) + ".lua";
                if (seenFilenames.contains(pluginFn.toLowerCase(Locale.ROOT))) continue;
                seenFilenames.add(pluginFn.toLowerCase(Locale.ROOT));

                AddonEntry e = new AddonEntry();
                e.pluginFilename = pluginFn;
                e.sourcePath = f.getAbsolutePath();
                e.builtin = false;
                String stem = stripExt(pluginFn);
                e.enabled = !disabled.contains(pluginFn) && !disabled.contains(stem);

                String text = "";
                try {
                    byte[] bytes = readFileBytes(f);
                    e.sha256 = sha256Hex(bytes);
                    text = new String(bytes, StandardCharsets.UTF_8);
                } catch (IOException ignored) {}

                JSONObject meta = metaMap.optJSONObject(pluginFn);
                if (meta == null) meta = metaMap.optJSONObject(stem);

                e.id = meta != null && !meta.optString("id", "").isEmpty()
                        ? meta.optString("id") : stem.toLowerCase(Locale.ROOT);
                e.name = firstNonEmpty(
                        meta != null ? meta.optString("name", "") : "",
                        matchGroup(TAG_NAME, text),
                        matchGroup(LUA_NAME, text),
                        stem);
                e.version = firstNonEmpty(
                        meta != null ? meta.optString("version", "") : "",
                        matchGroup(TAG_VERSION, text),
                        matchGroup(LUA_VERSION, text),
                        "1.0");
                e.author = firstNonEmpty(
                        meta != null ? meta.optString("author", "") : "",
                        matchGroup(TAG_AUTHOR, text),
                        "Community");
                e.description = firstNonEmpty(
                        meta != null ? meta.optString("description", "") : "",
                        matchGroup(TAG_DESC, text),
                        "Custom Lua add-on");
                e.formFactors = normalizeFormFactor(firstNonEmpty(
                        meta != null ? meta.optString("formFactors", "") : "",
                        matchGroup(TAG_FORM, text),
                        parseLuaFormFactor(text),
                        "all"));
                e.sourceUrl = firstNonEmpty(
                        meta != null ? meta.optString("sourceUrl", "") : "",
                        matchGroup(TAG_SOURCE, text),
                        "");
                e.custom = meta == null || meta.optBoolean("custom", e.sourceUrl.isEmpty());
                list.add(e);
            }
        }
        return list;
    }

    public static void setEnabled(Context ctx, AddonEntry entry, boolean enabled) throws IOException {
        synchronized (STATE_LOCK) {
            JSONObject state = loadState(ctx);
            Set<String> disabled = getDisabledSet(state);
            String stem = stripExt(entry.pluginFilename);
            if (enabled) {
                disabled.remove(entry.pluginFilename);
                disabled.remove(stem);
            } else {
                disabled.add(entry.pluginFilename);
            }
            try {
                JSONArray arr = new JSONArray();
                List<String> sorted = new ArrayList<>(disabled);
                Collections.sort(sorted);
                for (String s : sorted) arr.put(s);
                state.put("disabled", arr);
            } catch (JSONException ignored) {}
            saveState(ctx, state);

            File pDir = pluginsDir(ctx);
            if (!pDir.isDirectory()) pDir.mkdirs();
            File pluginFile = new File(pDir, entry.pluginFilename);
            if (enabled) {
                byte[] content = readEntrySource(ctx, entry);
                if (content != null) {
                    writeFileBytes(pluginFile, content);
                    entry.sha256 = sha256Hex(content);
                }
            } else {
                if (pluginFile.exists()) pluginFile.delete();
            }
            entry.enabled = enabled;
        }
    }

    private static Map<String, String> readOptionValues(JSONObject state, String addonId, List<OptionDef> defs, boolean tablet) {
        Map<String, String> out = new LinkedHashMap<>();
        JSONObject allOpts = state.optJSONObject("options");
        JSONObject mine = allOpts != null ? allOpts.optJSONObject(addonId) : null;
        for (OptionDef def : defs) {
            String saved = mine != null ? mine.optString(def.key, "") : "";
            // Resolve legacy edge-snap modes the same way as StudioDroidTouch.isEdgeSnapEnabled.
            if ("phone".equals(saved)) saved = tablet ? "off" : "on";
            if ("tablet".equals(saved)) saved = tablet ? "on" : "off";
            out.put(def.key, Arrays.asList(def.values).contains(saved) ? saved : def.defaultValue);
        }
        return out;
    }

    public static void setAddonOption(Context ctx, AddonEntry entry, String key, String value) throws IOException {
        synchronized (STATE_LOCK) {
            JSONObject state = loadState(ctx);
            try {
                JSONObject allOpts = state.optJSONObject("options");
                if (allOpts == null) allOpts = new JSONObject();
                JSONObject mine = allOpts.optJSONObject(entry.id);
                if (mine == null) mine = new JSONObject();
                String defVal = null;
                for (OptionDef d : entry.optionDefs) {
                    if (d.key.equals(key)) {
                        defVal = d.defaultValue;
                        break;
                    }
                }
                if (value == null || value.equals(defVal)) {
                    mine.remove(key);
                } else {
                    mine.put(key, value);
                }
                if (mine.length() == 0) allOpts.remove(entry.id);
                else allOpts.put(entry.id, mine);
                if (allOpts.length() == 0) state.remove("options");
                else state.put("options", allOpts);
            } catch (JSONException ignored) {}
            saveState(ctx, state);
            entry.optionValues.put(key, value);
        }
    }

    public static void resetAddonOptions(Context ctx, AddonEntry entry) throws IOException {
        synchronized (STATE_LOCK) {
            JSONObject state = loadState(ctx);
            JSONObject allOpts = state.optJSONObject("options");
            if (allOpts != null) {
                allOpts.remove(entry.id);
                if (allOpts.length() == 0) state.remove("options");
            }
            saveState(ctx, state);
            for (OptionDef d : entry.optionDefs) {
                entry.optionValues.put(d.key, d.defaultValue);
            }
        }
    }

    public static boolean hasCustomOptions(AddonEntry entry) {
        if (entry == null || entry.optionDefs == null) return false;
        for (OptionDef d : entry.optionDefs) {
            String cur = entry.optionValues.get(d.key);
            if (cur != null && !cur.equals(d.defaultValue)) return true;
        }
        return false;
    }

    public static AddonEntry installCustomFile(Context ctx, String displayName, byte[] content) throws IOException {
        if (content == null || content.length == 0)
            throw new IOException("Selected file is empty");
        if (content.length > MAX_ADDON_BYTES)
            throw new IOException("Add-on file exceeds 2 MiB limit");
        String safeName = sanitizeAddonFilename(displayName);
        if (safeName == null)
            throw new IOException("Add-on must be a .lua or .luau file and cannot use a reserved StudioDroid* name");

        String stem = stripExt(safeName);
        String canonicalName = stem + ".luau";
        String pluginFn = stem + ".lua";
        synchronized (STATE_LOCK) {
            JSONObject state = loadState(ctx);
            ensureNotUnmanagedPluginConflict(ctx, state, pluginFn, stem, false);

            File cDir = communityDir(ctx);
            if (!cDir.isDirectory()) cDir.mkdirs();
            File stored = new File(cDir, canonicalName);
            writeFileBytes(stored, content);
            cleanupSiblingSource(cDir, stem, canonicalName);

            String text = new String(content, StandardCharsets.UTF_8);
            String sha = sha256Hex(content);
            Set<String> disabled = getDisabledSet(state);
            disabled.remove(pluginFn);
            disabled.remove(stem);
            try {
                JSONArray arr = new JSONArray();
                for (String s : disabled) arr.put(s);
                state.put("disabled", arr);

                JSONObject installed = state.optJSONObject("installed");
                if (installed == null) installed = new JSONObject();
                JSONObject meta = new JSONObject();
                meta.put("id", stem.toLowerCase(Locale.ROOT));
                meta.put("name", firstNonEmpty(matchGroup(TAG_NAME, text), matchGroup(LUA_NAME, text), stem));
                meta.put("version", firstNonEmpty(matchGroup(TAG_VERSION, text), matchGroup(LUA_VERSION, text), "1.0"));
                meta.put("author", firstNonEmpty(matchGroup(TAG_AUTHOR, text), "Custom"));
                meta.put("description", firstNonEmpty(matchGroup(TAG_DESC, text), "Custom uploaded add-on"));
                meta.put("formFactors", normalizeFormFactor(firstNonEmpty(matchGroup(TAG_FORM, text), parseLuaFormFactor(text), "all")));
                String srcUrl = matchGroup(TAG_SOURCE, text);
                if (!srcUrl.isEmpty()) meta.put("sourceUrl", srcUrl);
                meta.put("sha256", sha);
                meta.put("custom", true);
                meta.put("installedAt", System.currentTimeMillis());
                installed.put(pluginFn, meta);
                state.put("installed", installed);
            } catch (JSONException ignored) {}
            saveState(ctx, state);

            File pDir = pluginsDir(ctx);
            if (!pDir.isDirectory()) pDir.mkdirs();
            writeFileBytes(new File(pDir, pluginFn), content);
        }

        for (AddonEntry e : listInstalled(ctx)) {
            if (pluginFn.equalsIgnoreCase(e.pluginFilename)) return e;
        }
        return null;
    }

    public static AddonEntry installFromUrl(Context ctx, String url, String suggestedFilename,
                                            RegistryAddon regMeta) throws IOException {
        return installFromUrl(ctx, url, suggestedFilename, regMeta, null);
    }

    public static AddonEntry installFromUrl(Context ctx, String url, String suggestedFilename,
                                            RegistryAddon regMeta, String expectedSha256) throws IOException {
        return installFromUrl(ctx, url, suggestedFilename, regMeta, expectedSha256, false);
    }

    private static AddonEntry installFromUrl(Context ctx, String url, String suggestedFilename,
                                             RegistryAddon regMeta, String expectedSha256,
                                             boolean allowReplace) throws IOException {
        validateHttpsUrl(url);
        byte[] content = downloadBytes(url, MAX_ADDON_BYTES);
        if (content.length == 0) throw new IOException("Downloaded add-on is empty");
        String sha = sha256Hex(content);
        String requiredSha = firstNonEmpty(
                regMeta != null ? regMeta.sha256 : "",
                expectedSha256 != null ? expectedSha256 : "");
        if (!requiredSha.isEmpty() && !sha.equalsIgnoreCase(requiredSha)) {
            throw new IOException("SHA-256 verification failed");
        }
        String name = suggestedFilename;
        if (name == null || name.trim().isEmpty()) {
            String path = new URL(url).getPath();
            int slash = path.lastIndexOf('/');
            name = slash >= 0 ? path.substring(slash + 1) : path;
        }
        if (!name.toLowerCase(Locale.ROOT).endsWith(".lua") && !name.toLowerCase(Locale.ROOT).endsWith(".luau")) {
            name = name + ".luau";
        }
        String safeName = sanitizeAddonFilename(name);
        if (safeName == null) throw new IOException("Invalid or reserved add-on filename: " + name);
        String stem = stripExt(safeName);
        String canonicalName = stem + ".luau";
        String pluginFn = stem + ".lua";

        synchronized (STATE_LOCK) {
            JSONObject state = loadState(ctx);
            ensureNotUnmanagedPluginConflict(ctx, state, pluginFn, stem, allowReplace);

            File cDir = communityDir(ctx);
            if (!cDir.isDirectory()) cDir.mkdirs();
            File stored = new File(cDir, canonicalName);
            writeFileBytes(stored, content);
            cleanupSiblingSource(cDir, stem, canonicalName);

            String text = new String(content, StandardCharsets.UTF_8);
            boolean wasDisabled = getDisabledSet(state).contains(pluginFn);
            try {
                JSONObject installed = state.optJSONObject("installed");
                if (installed == null) installed = new JSONObject();
                JSONObject meta = new JSONObject();
                meta.put("id", regMeta != null && !regMeta.id.isEmpty() ? regMeta.id : stem.toLowerCase(Locale.ROOT));
                meta.put("name", firstNonEmpty(
                        regMeta != null ? regMeta.name : "",
                        matchGroup(TAG_NAME, text),
                        matchGroup(LUA_NAME, text),
                        stem));
                meta.put("version", firstNonEmpty(
                        regMeta != null ? regMeta.version : "",
                        matchGroup(TAG_VERSION, text),
                        matchGroup(LUA_VERSION, text),
                        "1.0"));
                meta.put("author", firstNonEmpty(
                        regMeta != null ? regMeta.author : "",
                        matchGroup(TAG_AUTHOR, text),
                        "Community"));
                meta.put("description", firstNonEmpty(
                        regMeta != null ? regMeta.description : "",
                        matchGroup(TAG_DESC, text),
                        "Community add-on"));
                meta.put("formFactors", normalizeFormFactor(firstNonEmpty(
                        regMeta != null ? regMeta.formFactors : "",
                        matchGroup(TAG_FORM, text),
                        parseLuaFormFactor(text),
                        "all")));
                meta.put("sourceUrl", url);
                meta.put("sha256", sha);
                meta.put("custom", regMeta == null);
                meta.put("installedAt", System.currentTimeMillis());
                installed.put(pluginFn, meta);
                state.put("installed", installed);
            } catch (JSONException ignored) {}
            saveState(ctx, state);

            if (!wasDisabled) {
                File pDir = pluginsDir(ctx);
                if (!pDir.isDirectory()) pDir.mkdirs();
                writeFileBytes(new File(pDir, pluginFn), content);
            }
        }

        for (AddonEntry e : listInstalled(ctx)) {
            if (pluginFn.equalsIgnoreCase(e.pluginFilename)) return e;
        }
        return null;
    }

    public static void removeAddon(Context ctx, AddonEntry entry) throws IOException {
        if (entry.builtin) throw new IOException("Built-in add-ons cannot be deleted; toggle them off instead.");
        synchronized (STATE_LOCK) {
            String stem = stripExt(entry.pluginFilename);
            if (entry.sourcePath != null) {
                File src = new File(entry.sourcePath);
                if (src.exists()) src.delete();
            }
            File cDir = communityDir(ctx);
            for (String ext : new String[]{".luau", ".lua"}) {
                File f = new File(cDir, stem + ext);
                if (f.exists()) f.delete();
            }
            File pluginFile = new File(pluginsDir(ctx), entry.pluginFilename);
            if (pluginFile.exists()) pluginFile.delete();

            JSONObject state = loadState(ctx);
            Set<String> disabled = getDisabledSet(state);
            disabled.remove(entry.pluginFilename);
            disabled.remove(stem);
            try {
                JSONArray arr = new JSONArray();
                for (String s : disabled) arr.put(s);
                state.put("disabled", arr);
                JSONObject installed = state.optJSONObject("installed");
                if (installed != null) {
                    installed.remove(entry.pluginFilename);
                    installed.remove(stem);
                }
            } catch (JSONException ignored) {}
            saveState(ctx, state);
        }
    }

    public static List<RegistryAddon> fetchRegistry(Context ctx) throws IOException {
        String url = getRegistryUrl(ctx);
        validateHttpsUrl(url);
        byte[] raw = downloadBytes(url, 512 * 1024);
        List<RegistryAddon> out = new ArrayList<>();
        try {
            JSONObject root = new JSONObject(new String(raw, StandardCharsets.UTF_8));
            JSONArray arr = root.optJSONArray("addons");
            if (arr == null) return out;
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o == null) continue;
                String itemUrl = o.optString("url", "").trim();
                if (!itemUrl.startsWith("https://")) continue;
                RegistryAddon r = new RegistryAddon();
                r.id = o.optString("id", "").trim();
                r.name = o.optString("name", r.id).trim();
                r.version = o.optString("version", "1.0").trim();
                r.author = o.optString("author", "Community").trim();
                r.description = o.optString("description", "").trim();
                r.formFactors = normalizeFormFactor(o.optString("formFactors",
                        o.optString("formFactor", "all")));
                r.filename = o.optString("filename", "").trim();
                r.url = itemUrl;
                r.sha256 = o.optString("sha256", "").trim();
                if (r.filename.isEmpty()) {
                    r.filename = (r.id.isEmpty() ? "addon" : r.id) + ".luau";
                }
                if (r.id.isEmpty()) r.id = stripExt(r.filename).toLowerCase(Locale.ROOT);
                out.add(r);
            }
        } catch (JSONException e) {
            throw new IOException("Invalid add-on registry JSON", e);
        }
        return out;
    }

    /**
     * Checks for updates across built-in add-ons (APK asset vs Plugins/), registry-backed add-ons,
     * and URL-installed custom add-ons.
     */
    public static int checkUpdates(Context ctx, List<AddonEntry> installed, List<RegistryAddon> remote) {
        Map<String, RegistryAddon> byId = new HashMap<>();
        Map<String, RegistryAddon> byFile = new HashMap<>();
        if (remote != null) {
            for (RegistryAddon r : remote) {
                byId.put(r.id.toLowerCase(Locale.ROOT), r);
                byFile.put((stripExt(r.filename) + ".lua").toLowerCase(Locale.ROOT), r);
            }
        }
        int updates = 0;
        for (AddonEntry e : installed) {
            e.updateAvailable = false;
            e.latestVersion = null;
            e.updateUrl = null;
            e.updateSha256 = null;
            e.updateRemote = null;
            if (e.builtin) {
                if (!e.enabled) continue;
                byte[] asset = readAssetBytes(ctx, e.sourcePath);
                if (asset != null) {
                    String assetSha = sha256Hex(asset);
                    if (e.sha256 == null || !assetSha.equalsIgnoreCase(e.sha256)) {
                        e.updateAvailable = true;
                        e.latestVersion = e.version;
                        e.updateSha256 = assetSha;
                        updates++;
                    }
                }
                continue;
            }
            if (!e.custom) {
                RegistryAddon match = byId.get(e.id.toLowerCase(Locale.ROOT));
                if (match == null) match = byFile.get(e.pluginFilename.toLowerCase(Locale.ROOT));
                if (match != null) {
                    boolean shaDiff = !match.sha256.isEmpty() && e.sha256 != null
                            && !match.sha256.equalsIgnoreCase(e.sha256);
                    boolean verDiff = !match.version.isEmpty() && !match.version.equals(e.version);
                    if (shaDiff || verDiff) {
                        e.updateAvailable = true;
                        e.latestVersion = match.version;
                        e.updateUrl = match.url;
                        e.updateSha256 = match.sha256;
                        e.updateRemote = match;
                        updates++;
                    }
                }
            } else if (e.sourceUrl != null && e.sourceUrl.startsWith("https://")) {
                try {
                    byte[] fresh = downloadBytes(e.sourceUrl, MAX_ADDON_BYTES);
                    String freshSha = sha256Hex(fresh);
                    if (e.sha256 == null || !freshSha.equalsIgnoreCase(e.sha256)) {
                        String txt = new String(fresh, StandardCharsets.UTF_8);
                        e.updateAvailable = true;
                        e.latestVersion = firstNonEmpty(matchGroup(TAG_VERSION, txt), matchGroup(LUA_VERSION, txt), "updated");
                        e.updateUrl = e.sourceUrl;
                        e.updateSha256 = freshSha;
                        updates++;
                    }
                } catch (IOException ignored) {}
            }
        }
        return updates;
    }

    public static void updateAddon(Context ctx, AddonEntry entry, RegistryAddon fallbackRemote) throws IOException {
        if (entry.builtin) {
            byte[] asset = readAssetBytes(ctx, entry.sourcePath);
            if (asset == null) throw new IOException("Built-in add-on asset missing: " + entry.sourcePath);
            if (entry.enabled) {
                File pDir = pluginsDir(ctx);
                if (!pDir.isDirectory()) pDir.mkdirs();
                writeFileBytes(new File(pDir, entry.pluginFilename), asset);
            }
            entry.sha256 = sha256Hex(asset);
            entry.updateAvailable = false;
            return;
        }
        RegistryAddon remote = entry.updateRemote != null ? entry.updateRemote : (entry.custom ? null : fallbackRemote);
        String url = entry.updateUrl != null ? entry.updateUrl : entry.sourceUrl;
        if (remote != null && remote.url != null && !remote.url.isEmpty()) url = remote.url;
        if (url == null || !url.startsWith("https://"))
            throw new IOException("No update URL available for " + entry.name);
        String filename = entry.sourcePath != null ? new File(entry.sourcePath).getName() : entry.pluginFilename;
        installFromUrl(ctx, url, filename, remote, entry.updateSha256, true);
        entry.updateAvailable = false;
    }

    public static String readSourceText(Context ctx, AddonEntry entry) throws IOException {
        byte[] b = readEntrySource(ctx, entry);
        return b == null ? "" : new String(b, StandardCharsets.UTF_8);
    }

    static String sanitizeAddonFilename(String raw) {
        if (raw == null) return null;
        String base = raw.trim();
        int slash = Math.max(base.lastIndexOf('/'), base.lastIndexOf('\\'));
        if (slash >= 0) base = base.substring(slash + 1);
        base = base.replaceAll("[^A-Za-z0-9._-]", "_");
        if (base.isEmpty() || base.startsWith(".")) return null;
        String lower = base.toLowerCase(Locale.ROOT);
        if (!lower.endsWith(".lua") && !lower.endsWith(".luau")) return null;
        String stem = stripExt(base).toLowerCase(Locale.ROOT);
        if (stem.isEmpty() || stem.startsWith("studiodroid")
                || stem.endsWith(".lua") || stem.endsWith(".luau")) return null;
        return base;
    }

    private static File findCaseInsensitiveMatch(File dir, String targetName) {
        if (dir == null || !dir.isDirectory() || targetName == null) return null;
        File[] files = dir.listFiles();
        if (files == null) return null;
        for (File f : files) {
            if (f.isFile() && f.getName().equalsIgnoreCase(targetName)) return f;
        }
        return null;
    }

    private static boolean hasCaseInsensitiveKey(JSONObject obj, String key) {
        if (obj == null || key == null) return false;
        java.util.Iterator<String> it = obj.keys();
        while (it.hasNext()) {
            if (it.next().equalsIgnoreCase(key)) return true;
        }
        return false;
    }

    private static void ensureNotUnmanagedPluginConflict(Context ctx, JSONObject state,
                                                         String pluginFn, String stem,
                                                         boolean allowReplace) throws IOException {
        File cDir = communityDir(ctx);
        File pDir = pluginsDir(ctx);
        File existingLuau = findCaseInsensitiveMatch(cDir, stem + ".luau");
        File existingLua = findCaseInsensitiveMatch(cDir, stem + ".lua");
        File existingPlugin = findCaseInsensitiveMatch(pDir, pluginFn);
        JSONObject installed = state.optJSONObject("installed");
        boolean ownedInDir = existingLuau != null || existingLua != null;
        boolean ownedInState = hasCaseInsensitiveKey(installed, pluginFn) || hasCaseInsensitiveKey(installed, stem);
        if (existingPlugin != null && !ownedInDir && !ownedInState) {
            throw new IOException("Plugins/" + existingPlugin.getName() + " already exists and is not managed by Add-on Manager; rename the file or remove the existing plugin first.");
        }
        if (!allowReplace && (ownedInDir || ownedInState)) {
            String conflict = existingLuau != null ? existingLuau.getName()
                    : (existingLua != null ? existingLua.getName() : pluginFn);
            throw new IOException("An add-on named '" + conflict + "' is already installed; remove it first or use a different filename.");
        }
        if (allowReplace && existingPlugin != null && !existingPlugin.getName().equals(pluginFn)) {
            existingPlugin.delete();
        }
    }

    private static void cleanupSiblingSource(File cDir, String stem, String keepName) {
        if (cDir == null || !cDir.isDirectory()) return;
        File[] files = cDir.listFiles();
        if (files == null) return;
        for (File f : files) {
            if (!f.isFile()) continue;
            String n = f.getName();
            if (n.equals(keepName)) continue;
            if (n.equalsIgnoreCase(stem + ".lua") || n.equalsIgnoreCase(stem + ".luau")) {
                f.delete();
            }
        }
    }

    public static String normalizeFormFactor(String raw) {
        if (raw == null) return "all";
        String v = raw.trim().toLowerCase(Locale.ROOT);
        if (v.isEmpty() || v.equals("all") || v.equals("both") || (v.contains("phone") && v.contains("tablet"))) {
            return "all";
        }
        if (v.contains("tablet")) return "tablet";
        if (v.contains("phone")) return "phone";
        return "all";
    }

    public static String formFactorLabel(String ff) {
        String n = normalizeFormFactor(ff);
        if ("tablet".equals(n)) return "Tablet";
        if ("phone".equals(n)) return "Phone";
        return "Phone & Tablet";
    }

    private static String parseLuaFormFactor(String text) {
        if (text == null || text.isEmpty()) return "";
        String s = matchGroup(LUA_FORM_STR, text);
        if (!s.isEmpty()) return s;
        String tbl = matchGroup(LUA_FORM_TBL, text);
        if (!tbl.isEmpty()) {
            String low = tbl.toLowerCase(Locale.ROOT);
            boolean hasPhone = low.contains("phone = true") || low.contains("phone=true") || low.contains("\"phone\"");
            boolean hasTablet = low.contains("tablet = true") || low.contains("tablet=true") || low.contains("\"tablet\"");
            if (hasPhone && hasTablet) return "all";
            if (hasTablet) return "tablet";
            if (hasPhone) return "phone";
        }
        return "";
    }

    private static byte[] readEntrySource(Context ctx, AddonEntry entry) throws IOException {
        if (entry.builtin) {
            return readAssetBytes(ctx, entry.sourcePath);
        }
        if (entry.sourcePath == null) return null;
        File f = new File(entry.sourcePath);
        return f.isFile() ? readFileBytes(f) : null;
    }

    private static byte[] readAssetBytes(Context ctx, String assetPath) {
        try (InputStream in = ctx.getAssets().open(assetPath)) {
            return readStreamBytes(in, MAX_ADDON_BYTES);
        } catch (IOException e) {
            return null;
        }
    }

    private static void validateHttpsUrl(String url) throws IOException {
        if (url == null || !url.trim().startsWith("https://")) {
            throw new IOException("Only https:// URLs are supported");
        }
    }

    private static byte[] downloadBytes(String urlStr, int maxBytes) throws IOException {
        HttpURLConnection conn = (HttpURLConnection) new URL(urlStr).openConnection();
        conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
        conn.setReadTimeout(READ_TIMEOUT_MS);
        conn.setInstanceFollowRedirects(true);
        conn.setRequestProperty("User-Agent", "VoidStudio-AddonManager/1.0");
        try {
            int code = conn.getResponseCode();
            if (code < 200 || code >= 300) {
                throw new IOException("HTTP " + code + " fetching " + urlStr);
            }
            try (InputStream in = conn.getInputStream()) {
                return readStreamBytes(in, maxBytes);
            }
        } finally {
            conn.disconnect();
        }
    }

    private static byte[] readStreamBytes(InputStream in, int maxBytes) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int total = 0, n;
        while ((n = in.read(buf)) >= 0) {
            total += n;
            if (total > maxBytes) throw new IOException("File exceeds maximum allowed size");
            out.write(buf, 0, n);
        }
        return out.toByteArray();
    }

    private static byte[] readFileBytes(File f) throws IOException {
        try (FileInputStream in = new FileInputStream(f)) {
            return readStreamBytes(in, MAX_ADDON_BYTES);
        }
    }

    private static void writeFileBytes(File f, byte[] data) throws IOException {
        try (FileOutputStream out = new FileOutputStream(f)) {
            out.write(data);
        }
    }

    private static String sha256Hex(byte[] data) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] dig = md.digest(data);
            StringBuilder sb = new StringBuilder(dig.length * 2);
            for (byte b : dig) sb.append(String.format(Locale.ROOT, "%02x", b & 0xff));
            return sb.toString();
        } catch (NoSuchAlgorithmException e) {
            return "";
        }
    }

    private static String stripExt(String name) {
        int dot = name.lastIndexOf('.');
        return dot > 0 ? name.substring(0, dot) : name;
    }

    private static String matchGroup(Pattern p, String text) {
        if (text == null || text.isEmpty()) return "";
        Matcher m = p.matcher(text);
        return m.find() ? m.group(1).trim() : "";
    }

    private static String firstNonEmpty(String... vals) {
        for (String v : vals) {
            if (v != null && !v.trim().isEmpty()) return v.trim();
        }
        return "";
    }
}

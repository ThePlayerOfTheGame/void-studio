package player.studiodroid.settings;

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
import android.text.InputType;
import android.util.Log;
import android.view.ContextThemeWrapper;
import android.view.Gravity;
import android.view.View;
import android.view.Window;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.PopupMenu;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * File > Fast Flags: the switches Studio reads as it starts. assets/fflags.json has each one's plain description and
 * what each memory preset sets it to. Your choices are kept in /root/.studio-droid-fflags.json, which studio.sh
 * (set_flags) lays over the app's own flags on every start: a value, or null for "leave it to Studio". A flag with
 * no entry is the app's to decide ("Auto").
 */
public class FastFlagsActivity extends Activity {
    /** Opened over the running place (MobileOverlay's File menu): finishing returns to it. */
    public static final String EXTRA_FROM_STUDIO = "fromStudio";
    private static final String TAG = "StudioDroid";
    /** set_flags reads this as /root/.studio-droid-fflags.json: the same file, seen from inside the rootfs. */
    private static final String CHOICES = "root/.studio-droid-fflags.json";
    /** A flag's name: the kind of value it takes, then the name Studio knows it by. */
    private static final Pattern NAME = Pattern.compile("(?:DF|SF|F)(Flag|Int|String|Log)[A-Za-z0-9_]+");

    private static int NAV, PANEL, RAISE, LINE, TEXT, TEXT2, DIM, ACCENT, WASH, FIELD;
    private boolean builtDark, appShown;
    private float dp;
    private JSONObject catalog = new JSONObject();
    /** Choices by flag name: Boolean, Number, String, or JSONObject.NULL for "Studio default". */
    private final Map<String, Object> choices = new LinkedHashMap<>(), saved = new LinkedHashMap<>();
    private LinearLayout body, actions;

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        if (Runtime.isTablet(this))
            setRequestedOrientation(android.content.pm.ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE);
        StudioTheme.syncPending(this);
        applyTheme();
        requestWindowFeature(Window.FEATURE_NO_TITLE);
        StudioTheme.systemBars(this, NAV);
        dp = getResources().getDisplayMetrics().density;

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
        TextView title = text("Fast Flags", 20, TEXT, true);
        title.setPadding(px(6), 0, px(8), 0);
        bar.addView(title, new LinearLayout.LayoutParams(0, -2, 1));
        root.addView(bar);
        root.addView(line());

        ScrollView scroll = new ScrollView(this);
        body = new LinearLayout(this);
        body.setOrientation(LinearLayout.VERTICAL);
        body.setPadding(px(10), px(6), px(10), px(40));
        scroll.addView(body);
        root.addView(scroll, new LinearLayout.LayoutParams(-1, 0, 1));

        actions = new LinearLayout(this);
        actions.setBackgroundColor(NAV);
        actions.setPadding(px(16), px(10), px(16), px(12));
        TextView cancel = button("Cancel", RAISE, TEXT);
        cancel.setOnClickListener(v -> {
            choices.clear();
            choices.putAll(saved);
            draw();
        });
        actions.addView(cancel, new LinearLayout.LayoutParams(0, px(48), 1));
        TextView save = button("Save", ACCENT, Color.WHITE);
        save.setOnClickListener(v -> save(false));
        LinearLayout.LayoutParams beside = new LinearLayout.LayoutParams(0, px(48), 1);
        beside.leftMargin = px(10);
        actions.addView(save, beside);
        root.addView(line());
        root.addView(actions);
        setContentView(root);

        load();
        draw();
    }

    @Override
    protected void onResume() {
        super.onResume();
        StudioTheme.syncPending(this);
        if (builtDark != StudioTheme.dark(this))
            recreate();
    }

    @Override
    public void onBackPressed() {
        if (!changed()) {
            finish();
            return;
        }
        dialog().setTitle("Unsaved changes")
                .setMessage("Save your flags before leaving?")
                .setPositiveButton("Save", (d, w) -> save(true))
                .setNegativeButton("Discard", (d, w) -> finish())
                .setNeutralButton("Cancel", null)
                .show();
    }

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
    }

    // ---------------------------------------------------------------- the list and your choices

    private File file() {
        return new File(Runtime.rootfs(this), CHOICES);
    }

    private void load() {
        try (InputStream in = getAssets().open("fflags.json")) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            for (int n; (n = in.read(buf)) > 0; )
                out.write(buf, 0, n);
            catalog = new JSONObject(new String(out.toByteArray(), StandardCharsets.UTF_8));
        } catch (IOException | JSONException e) {
            Log.e(TAG, "fflags.json", e);
        }
        File f = file();
        if (f.isFile()) {
            try {
                JSONObject o = new JSONObject(new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8));
                for (Iterator<String> it = o.keys(); it.hasNext(); ) {
                    String name = it.next();
                    if (isAppManaged(name)) {
                        Log.w(TAG, "ignoring app-managed flag override: " + name);
                        continue;
                    }
                    saved.put(name, o.get(name));
                }
            } catch (IOException | JSONException e) {
                Log.e(TAG, "cannot read your flags", e);
            }
        }
        choices.putAll(saved);
    }

    private static List<JSONObject> objects(JSONArray array) {
        List<JSONObject> list = new ArrayList<>();
        for (int i = 0; array != null && i < array.length(); i++)
            if (array.optJSONObject(i) != null) list.add(array.optJSONObject(i));
        return list;
    }

    private List<JSONObject> presets() {
        return objects(catalog.optJSONArray("presets"));
    }

    /** The flags with presets, in the order shown. */
    private List<JSONObject> listed() {
        List<JSONObject> all = new ArrayList<>();
        for (JSONObject group : objects(catalog.optJSONArray("groups")))
            all.addAll(objects(group.optJSONArray("flags")));
        return all;
    }

    private List<JSONObject> appFlags() {
        return objects(catalog.optJSONArray("app"));
    }

    private boolean isAppManaged(String name) {
        return name != null && named(appFlags(), name);
    }

    private static boolean named(List<JSONObject> flags, String name) {
        for (JSONObject flag : flags)
            if (name.equals(flag.optString("name"))) return true;
        return false;
    }

    /** What the app itself does with a listed flag here: the 3 GB preset's value with Memory saver on. */
    private Object auto(JSONObject flag) {
        return Runtime.memorySaver(this) ? flag.opt("low") : JSONObject.NULL;
    }

    private static boolean same(Object a, Object b) {
        return String.valueOf(a).equals(String.valueOf(b));
    }

    private boolean changed() {
        if (choices.size() != saved.size()) return true;
        for (Map.Entry<String, Object> e : choices.entrySet())
            if (!saved.containsKey(e.getKey()) || !same(e.getValue(), saved.get(e.getKey()))) return true;
        return false;
    }

    /** The preset your choices match, "auto" when no listed flag is set, or null for your own mix. */
    private String preset() {
        boolean any = false;
        for (JSONObject flag : listed())
            any |= choices.containsKey(flag.optString("name"));
        if (!any) return "auto";
        for (JSONObject p : presets()) {
            boolean match = true;
            for (JSONObject flag : listed()) {
                String name = flag.optString("name");
                match &= choices.containsKey(name) && same(choices.get(name), flag.opt(p.optString("id")));
            }
            if (match) return p.optString("id");
        }
        return null;
    }

    private void usePreset(String id) {
        for (JSONObject flag : listed()) {
            if ("auto".equals(id)) choices.remove(flag.optString("name"));
            else choices.put(flag.optString("name"), flag.opt(id));
        }
        draw();
    }

    /** NAME set to VALUE, or handed back to the app (null). */
    private void choose(String name, Object value) {
        if (isAppManaged(name)) return;
        if (value == null) choices.remove(name);
        else choices.put(name, value);
        draw();
    }

    private static String show(Object value) {
        if (value == null || value == JSONObject.NULL) return "Studio default";
        if (value instanceof Boolean) return (Boolean) value ? "On" : "Off";
        return String.valueOf(value);
    }

    /** Friendly display text for VALUE using the flag's catalog options when one matches. */
    private static String showOption(JSONObject flag, Object value) {
        if (value == null || value == JSONObject.NULL) return "Default";
        if (value instanceof Boolean) return (Boolean) value ? "On" : "Off";
        JSONArray opts = flag.optJSONArray("options");
        if (opts != null) {
            for (int i = 0; i < opts.length(); i++) {
                JSONObject opt = opts.optJSONObject(i);
                if (opt != null && same(opt.opt("value"), value))
                    return opt.optString("label", String.valueOf(value));
            }
        }
        return String.valueOf(value);
    }

    private static boolean isBoolFlag(String name) {
        Matcher m = NAME.matcher(name);
        return m.matches() && "Flag".equals(m.group(1));
    }

    // ---------------------------------------------------------------- the screen

    private void draw() {
        body.removeAllViews();
        note("Settings Studio reads when it starts. Settings labeled Unverified have not been confirmed in this "
                + "version of Studio, and changing flags does not guarantee faster performance or stop all reports to Roblox.", DIM);
        note("This phone has " + Runtime.totalRamGb(this) + " GB of memory. Memory saver is " + (Runtime.memorySaver(this)
                ? "on, so Auto uses the 3 GB preset." : "off, so Auto leaves these to Studio."), TEXT2);

        String current = preset();
        LinearLayout bar = new LinearLayout(this);
        bar.setPadding(px(3), px(3), px(3), px(3));
        bar.setBackground(round(FIELD, px(10), LINE));
        bar.addView(segment("Auto", "auto", current), new LinearLayout.LayoutParams(0, px(40), 1));
        String about = "The app decides for this phone.";
        for (JSONObject p : presets()) {
            bar.addView(segment(p.optString("label"), p.optString("id"), current),
                    new LinearLayout.LayoutParams(0, px(40), 1));
            if (p.optString("id").equals(current)) about = p.optString("about");
        }
        LinearLayout.LayoutParams inset = new LinearLayout.LayoutParams(-1, -2);
        inset.setMargins(px(6), px(6), px(6), 0);
        body.addView(bar, inset);
        note(current == null ? "Your own mix. Tap a preset to start over, or change flags one at a time." : about, DIM);

        for (JSONObject group : objects(catalog.optJSONArray("groups"))) {
            body.addView(heading(group.optString("title")));
            for (JSONObject flag : objects(group.optJSONArray("flags")))
                body.addView(flagRow(flag));
        }

        List<JSONObject> listed = listed(), app = appFlags();
        body.addView(heading("Your own flags"));
        for (Map.Entry<String, Object> e : choices.entrySet())
            if (!named(listed, e.getKey()) && !isAppManaged(e.getKey()))
                body.addView(ownRow(e.getKey(), e.getValue()));
        TextView add = button("+ Add a flag", RAISE, TEXT);
        add.setOnClickListener(v -> addFlag());
        LinearLayout.LayoutParams wide = new LinearLayout.LayoutParams(-1, px(46));
        wide.setMargins(px(6), px(6), px(6), 0);
        body.addView(add, wide);

        TextView more = heading((appShown ? "▾  " : "▸  ") + "Set by the app (" + app.size() + ")");
        more.setOnClickListener(v -> {
            appShown = !appShown;
            draw();
        });
        body.addView(more);
        if (appShown) {
            note("The app needs these to run Studio on a phone, so they can't be changed here.", DIM);
            for (JSONObject flag : app) {
                LinearLayout row = column();
                row.addView(text(flag.optString("title"), 15, TEXT, false));
                row.addView(mono(flag.optString("name")));
                row.addView(about(flag.optString("about")));
                body.addView(row);
            }
        }
        actions.setVisibility(changed() ? View.VISIBLE : View.GONE);
    }

    private TextView segment(String label, String id, String current) {
        boolean on = id.equals(current);
        TextView t = text(label, 14, on ? Color.WHITE : TEXT2, on);
        t.setGravity(Gravity.CENTER);
        t.setBackground(on ? round(ACCENT, px(8), 0) : pressable());
        t.setOnClickListener(v -> usePreset(id));
        return t;
    }

    private View flagRow(JSONObject flag) {
        String name = flag.optString("name");
        boolean unverified = flag.optBoolean("unverified", false);
        boolean boolFlag = isBoolFlag(name);
        boolean chosen = choices.containsKey(name);
        Object autoVal = auto(flag);
        LinearLayout row = column();
        LinearLayout top = new LinearLayout(this);
        top.setGravity(Gravity.CENTER_VERTICAL);
        top.addView(text(flag.optString("title"), 15, TEXT, false), new LinearLayout.LayoutParams(0, -2, 1));
        TextView valueChip = null;
        if (!boolFlag) {
            String label = chosen ? showOption(flag, choices.get(name))
                    : (autoVal == JSONObject.NULL ? "Auto" : "Auto · " + showOption(flag, autoVal));
            valueChip = chip(label + "  ▾", chosen);
            top.addView(valueChip);
        }
        row.addView(top);
        if (unverified) {
            LinearLayout meta = new LinearLayout(this);
            meta.setGravity(Gravity.CENTER_VERTICAL);
            meta.addView(mono(name), new LinearLayout.LayoutParams(0, -2, 1));
            TextView badge = text("Unverified", 11, DIM, true);
            badge.setPadding(px(7), px(2), px(7), px(2));
            badge.setBackground(round(RAISE, px(6), LINE));
            LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(-2, -2);
            blp.leftMargin = px(8);
            meta.addView(badge, blp);
            row.addView(meta);
        } else {
            row.addView(mono(name));
        }
        String desc = flag.optString("about");
        if (unverified && desc.startsWith("Unverified. "))
            desc = desc.substring("Unverified. ".length());
        row.addView(about(desc));
        if (boolFlag) {
            row.addView(boolPicker(name, autoVal, chosen ? choices.get(name) : null, chosen));
        } else {
            final View anchor = valueChip;
            row.setBackground(pressable());
            row.setOnClickListener(v -> pick(flag, anchor));
        }
        return row;
    }

    /** Direct inline Auto / (Default) / On / Off pill bar for boolean flags—no confusing dropdown needed. */
    private View boolPicker(String name, Object autoVal, Object current, boolean chosen) {
        LinearLayout bar = new LinearLayout(this);
        bar.setPadding(px(3), px(3), px(3), px(3));
        bar.setBackground(round(FIELD, px(9), LINE));
        boolean autoIsDefault = autoVal == JSONObject.NULL;
        boolean explicitDefault = chosen && current == JSONObject.NULL;
        if (autoIsDefault) {
            bar.addView(boolSegment(explicitDefault ? "Default" : "Auto", !chosen || explicitDefault,
                    explicitDefault, () -> choose(name, null)), new LinearLayout.LayoutParams(0, px(34), 1));
        } else {
            String autoLabel = "Auto (" + show(autoVal) + ")";
            bar.addView(boolSegment(autoLabel, !chosen, false, () -> choose(name, null)),
                    new LinearLayout.LayoutParams(0, px(34), 1.35f));
            bar.addView(boolSegment("Default", explicitDefault, true, () -> choose(name, JSONObject.NULL)),
                    new LinearLayout.LayoutParams(0, px(34), 1));
        }
        bar.addView(boolSegment("On", chosen && Boolean.TRUE.equals(current), true, () -> choose(name, true)),
                new LinearLayout.LayoutParams(0, px(34), 1));
        bar.addView(boolSegment("Off", chosen && Boolean.FALSE.equals(current), true, () -> choose(name, false)),
                new LinearLayout.LayoutParams(0, px(34), 1));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
        lp.topMargin = px(8);
        bar.setLayoutParams(lp);
        return bar;
    }

    private TextView boolSegment(String label, boolean active, boolean custom, Runnable onClick) {
        int color = active ? (custom ? Color.WHITE : TEXT) : DIM;
        TextView t = text(label, 13, color, active);
        t.setGravity(Gravity.CENTER);
        t.setSingleLine(true);
        t.setBackground(active ? round(custom ? ACCENT : RAISE, px(7), custom ? 0 : LINE) : pressable());
        t.setOnClickListener(v -> onClick.run());
        return t;
    }

    private View ownRow(String name, Object value) {
        LinearLayout row = column();
        LinearLayout top = new LinearLayout(this);
        top.setGravity(Gravity.CENTER_VERTICAL);
        top.addView(mono(name), new LinearLayout.LayoutParams(0, -2, 1));
        top.addView(chip(show(value), true));
        TextView remove = text("✕", 16, DIM, false);
        remove.setGravity(Gravity.CENTER);
        remove.setBackground(pressable());
        remove.setContentDescription("Remove " + name);
        remove.setOnClickListener(v -> choose(name, null));
        top.addView(remove, new LinearLayout.LayoutParams(px(40), px(40)));
        row.addView(top);
        return row;
    }

    /** Clean, deduplicated choices for number flags: Auto, Studio default (only if different), friendly values, Custom. */
    private void pick(JSONObject flag, View anchor) {
        String name = flag.optString("name");
        boolean chosen = choices.containsKey(name);
        Object current = chosen ? choices.get(name) : null;
        Object autoVal = auto(flag);
        PopupMenu menu = new PopupMenu(new ContextThemeWrapper(this, builtDark ? android.R.style.Theme_Material
                : android.R.style.Theme_Material_Light), anchor);
        List<Runnable> picks = new ArrayList<>();
        String autoText = autoVal == JSONObject.NULL ? "Auto (Studio default)"
                : "Auto (" + showOption(flag, autoVal) + ")";
        boolean autoSelected = !chosen || (autoVal == JSONObject.NULL && current == JSONObject.NULL);
        offer(menu, picks, (autoSelected ? "✓  " : "") + autoText, () -> choose(name, null));
        if (autoVal != JSONObject.NULL) {
            boolean isDef = chosen && current == JSONObject.NULL;
            offer(menu, picks, (isDef ? "✓  " : "") + "Studio default", () -> choose(name, JSONObject.NULL));
        }
        List<String> seen = new ArrayList<>();
        JSONArray opts = flag.optJSONArray("options");
        if (opts != null) {
            for (int i = 0; i < opts.length(); i++) {
                JSONObject opt = opts.optJSONObject(i);
                if (opt == null) continue;
                Object val = opt.opt("value");
                String key = String.valueOf(val);
                if (seen.contains(key)) continue;
                seen.add(key);
                boolean active = chosen && current != JSONObject.NULL && same(current, val);
                offer(menu, picks, (active ? "✓  " : "") + opt.optString("label", key), () -> choose(name, val));
            }
        }
        // Include any non-null preset value not already covered by options (deduplicated).
        for (JSONObject p : presets()) {
            Object val = flag.opt(p.optString("id"));
            if (val == null || val == JSONObject.NULL) continue;
            String key = String.valueOf(val);
            if (seen.contains(key)) continue;
            seen.add(key);
            boolean active = chosen && current != JSONObject.NULL && same(current, val);
            offer(menu, picks, (active ? "✓  " : "") + showOption(flag, val), () -> choose(name, val));
        }
        boolean customVal = chosen && current != JSONObject.NULL && !seen.contains(String.valueOf(current));
        offer(menu, picks, customVal ? "✓  Custom (" + current + ")…" : "Custom number…",
                () -> type(name, flag.optString("title")));
        menu.setOnMenuItemClickListener(item -> {
            picks.get(item.getItemId()).run();
            return true;
        });
        menu.show();
    }

    private static void offer(PopupMenu menu, List<Runnable> picks, String label, Runnable action) {
        menu.getMenu().add(0, picks.size(), picks.size(), label);
        picks.add(action);
    }

    private void type(String name, String title) {
        Object now = choices.get(name);
        EditText f = field(now instanceof Number ? now.toString() : "", "A whole number");
        f.setInputType(InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_FLAG_SIGNED);
        dialog().setTitle(title)
                .setView(form(f))
                .setPositiveButton("OK", (d, w) -> {
                    try {
                        choose(name, Integer.valueOf(f.getText().toString().trim()));
                    } catch (NumberFormatException e) {
                        Toast.makeText(this, "That isn't a whole number", Toast.LENGTH_SHORT).show();
                    }
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    private void addFlag() {
        EditText name = field("", "Name, such as FIntDebugForceMSAASamples");
        name.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        EditText value = field("", "Value: true, false, a number or text");
        value.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        AlertDialog d = dialog().setTitle("Add a flag")
                .setView(form(name, value))
                .setPositiveButton("Add", null)
                .setNegativeButton("Cancel", null)
                .show();
        // (Set after show(): a button's own handler would close the dialog over a mistake.)
        d.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            String n = name.getText().toString().trim();
            if (isAppManaged(n)) {
                Toast.makeText(this, "This setting is managed by the app and can't be changed", Toast.LENGTH_LONG).show();
                return;
            }
            Matcher m = NAME.matcher(n);
            boolean good = m.matches();
            Object parsed = good ? parse(m.group(1), value.getText().toString().trim()) : null;
            if (parsed == null) {
                Toast.makeText(this, good ? "That value doesn't suit this flag"
                        : "A flag's name starts with FFlag, FInt, FString or FLog", Toast.LENGTH_LONG).show();
                return;
            }
            d.dismiss();
            choose(n, parsed);
        });
    }

    /** TEXT as a value of KIND (Flag: true or false; Int and Log: a whole number; String: as typed), or null. */
    private static Object parse(String kind, String text) {
        if ("String".equals(kind))
            return text;
        if ("Flag".equals(kind)) {
            if (text.equalsIgnoreCase("true") || text.equalsIgnoreCase("on")) return true;
            if (text.equalsIgnoreCase("false") || text.equalsIgnoreCase("off")) return false;
            return null;
        }
        try {
            return Integer.valueOf(text);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    // ---------------------------------------------------------------- saving

    private void save(boolean finishAfter) {
        try {
            File f = file();
            JSONObject o = new JSONObject();
            for (Map.Entry<String, Object> e : choices.entrySet())
                if (!isAppManaged(e.getKey()))
                    o.put(e.getKey(), e.getValue());
            File part = new File(f.getPath() + ".part");
            Files.write(part.toPath(), o.toString(1).getBytes(StandardCharsets.UTF_8));
            if (!part.renameTo(f)) throw new IOException("cannot replace " + f);
        } catch (IOException | JSONException e) {
            Log.e(TAG, "cannot save your flags", e);
            Toast.makeText(this, "Couldn't save: " + e.getMessage(), Toast.LENGTH_LONG).show();
            return;
        }
        saved.clear();
        saved.putAll(choices);
        draw();
        if (!RuntimeService.studioRunning()) {
            Toast.makeText(this, "Saved. Studio uses them the next time it starts.", Toast.LENGTH_SHORT).show();
            if (finishAfter) finish();
            return;
        }
        dialog().setTitle("Saved")
                .setMessage("Studio only reads flags as it starts, and it is running now. Close it? "
                        + "If your place has unsaved changes, Studio asks you first.")
                .setPositiveButton("Close Studio", (d, w) -> closeStudio())
                .setNegativeButton("Later", (d, w) -> {
                    if (finishAfter) finish();
                })
                .show();
    }

    private void closeStudio() {
        // Studio's own close, which never throws work away. Its save prompt shows on Studio's screen.
        startForegroundService(new Intent(this, RuntimeService.class).setAction(RuntimeService.ACTION_CLOSE_PLACE));
        if (!getIntent().getBooleanExtra(EXTRA_FROM_STUDIO, false))
            startActivity(new Intent(this, com.termux.x11.MainActivity.class)
                    .addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT));
        finish();
    }

    // ---------------------------------------------------------------- bits

    private AlertDialog.Builder dialog() {
        return new AlertDialog.Builder(this, builtDark ? android.R.style.Theme_Material_Dialog_Alert
                : android.R.style.Theme_Material_Light_Dialog_Alert);
    }

    private LinearLayout form(View... fields) {
        LinearLayout form = new LinearLayout(this);
        form.setOrientation(LinearLayout.VERTICAL);
        form.setPadding(px(20), px(8), px(20), 0);
        for (View f : fields) {
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, px(46));
            lp.topMargin = px(6);
            form.addView(f, lp);
        }
        return form;
    }

    private EditText field(String value, String hint) {
        EditText f = new EditText(this);
        f.setText(value);
        f.setHint(hint);
        f.setSingleLine(true);
        f.setTextSize(15);
        f.setTextColor(TEXT);
        f.setHintTextColor(DIM);
        f.setPadding(px(12), 0, px(12), 0);
        f.setBackground(round(FIELD, px(8), LINE));
        return f;
    }

    private LinearLayout column() {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.VERTICAL);
        row.setPadding(px(6), px(10), px(6), px(10));
        return row;
    }

    private void note(String s, int color) {
        TextView t = text(s, 13, color, false);
        t.setPadding(px(6), px(8), px(6), px(2));
        body.addView(t);
    }

    private TextView heading(String s) {
        TextView t = text(s, 17, TEXT, true);
        t.setPadding(px(6), px(18), px(6), px(4));
        return t;
    }

    /** A flag's own name, small and in a fixed-width face: it is what Studio and other people call it. */
    private TextView mono(String s) {
        TextView t = text(s, 11, DIM, false);
        t.setTypeface(Typeface.MONOSPACE);
        t.setPadding(0, px(2), 0, 0);
        return t;
    }

    private TextView about(String s) {
        TextView t = text(s, 13, TEXT2, false);
        t.setTypeface(Typeface.DEFAULT);
        t.setPadding(0, px(3), 0, 0);
        return t;
    }

    /** A value on the right of a row, outlined in blue when it is your choice. */
    private TextView chip(String s, boolean yours) {
        TextView t = text(s, 13, yours ? TEXT : DIM, false);
        t.setPadding(px(10), px(5), px(10), px(5));
        t.setBackground(round(RAISE, px(8), yours ? ACCENT : 0));
        return t;
    }

    private TextView button(String s, int fill, int color) {
        TextView t = text(s, 15, color, true);
        t.setGravity(Gravity.CENTER);
        t.setBackground(round(fill, px(10), 0));
        return t;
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

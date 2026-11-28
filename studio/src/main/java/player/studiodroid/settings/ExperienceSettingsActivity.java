package player.studiodroid.settings;

import player.studiodroid.R;
import player.studiodroid.places.PlacesActivity;
import player.studiodroid.runtime.Runtime;
import player.studiodroid.runtime.RuntimeService;
import player.studiodroid.ui.StudioTheme;

import android.app.Activity;
import android.app.AlertDialog;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.util.Log;
import android.view.Gravity;
import android.view.View;
import android.view.Window;
import android.view.inputmethod.InputMethodManager;
import android.widget.EditText;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.PopupMenu;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Studio's Experience Settings, Avatar Settings and Manage Audience as one native screen with tabs
 * (Basic Info, Audience, Avatar, Places). The touch plugin's File menu asks for it with the open
 * experience's universe id; scripts/places.py reads ("settings") and writes ("setsettings", only the
 * changed fields) the experience through Roblox's web APIs with the account Studio signed in with.
 */
public class ExperienceSettingsActivity extends Activity {
    private static final String TAG = "StudioDroid";
    public static final String EXTRA_UNIVERSE = "universe";
    /** The tab to open on: basic, audience, avatar or places. */
    public static final String EXTRA_TAB = "tab";

    // Studio's dark colours (as PlacesActivity).
    /** Studio's Start page colours, dark or light (StudioTheme; set in onCreate). */
    private static int NAV, PANEL, RAISE, LINE, TEXT, TEXT2, DIM, ACCENT, WASH, FIELD, BAD, CHOSEN;
    private boolean builtDark;

    private static final String[] GENRES = {"All", "Adventure", "Tutorial", "Funny", "Ninja", "FPS", "Scary",
            "Fantasy", "War", "Pirate", "RPG", "SciFi", "Sports", "TownAndCity", "WildWest"};
    private static final String[] DEVICES = {"Computer", "Phone", "Tablet", "Console", "VR"};
    private static final String[][] AUDIENCES = {
            {"Public", "Public", "Anyone can find and play the experience."},
            {"Friends", "Friends", "Only your Roblox friends (or group members) can play."},
            {"Private", "Private", "Only you and collaborators can play."}};
    /** Avatar settings: key, label, then value / label pairs. */
    private static final String[][] AVATAR = {
            {"universeAvatarType", "Avatar Type", "MorphToR6", "R6", "MorphToR15", "R15", "PlayerChoice", "Player Choice"},
            {"universeAnimationType", "Animation", "Standard", "Standard", "PlayerChoice", "Player Choice"},
            {"universeCollisionType", "Collision", "InnerBox", "Inner Box", "OuterBox", "Outer Box"},
            {"universeScaleType", "Body Scales", "NoScales", "Standard", "AllScales", "Player Choice"},
            {"universeBodyType", "Body Parts", "Standard", "Standard", "PlayerChoice", "Player Choice"},
            {"universeJointPositioningType", "Joint Positioning", "Standard", "Standard", "ArtistIntent", "Artist Intent"}};

    private final Handler handler = new Handler(Looper.getMainLooper());
    private ExecutorService pool;
    private volatile boolean dead;
    private float dp;
    private long universe;
    private String tab = "basic";
    /** As Roblox has it, and as edited here; Save sends the difference. */
    private JSONObject original, edited;
    private String error;
    private boolean saving;

    private LinearLayout body, tabs;
    private ScrollView scroll;
    private TextView title, save;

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
        CHOSEN = StudioTheme.pick(this, 0xff23284a, 0xffe3e9ff);
    }

    @Override
    protected void onResume() {
        super.onResume();
        // The theme was changed elsewhere (the touch layout's File menu) while this screen was behind.
        if (builtDark != StudioTheme.dark(this))
            recreate();
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        applyTheme();
        requestWindowFeature(Window.FEATURE_NO_TITLE);
        StudioTheme.systemBars(this, NAV);
        dp = getResources().getDisplayMetrics().density;
        pool = Executors.newSingleThreadExecutor();
        universe = getIntent().getLongExtra(EXTRA_UNIVERSE, 0);
        String wanted = getIntent().getStringExtra(EXTRA_TAB);
        if (wanted != null)
            tab = wanted;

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
        title = text("Experience Settings", 20, TEXT, true);
        title.setSingleLine(true);
        title.setEllipsize(android.text.TextUtils.TruncateAt.END);
        title.setPadding(px(6), 0, px(8), 0);
        bar.addView(title, new LinearLayout.LayoutParams(0, -2, 1));
        save = text("Save", 14, TEXT, true);
        save.setGravity(Gravity.CENTER);
        save.setPadding(px(18), 0, px(18), 0);
        save.setOnClickListener(v -> save());
        bar.addView(save, new LinearLayout.LayoutParams(-2, px(38)));
        root.addView(bar);

        HorizontalScrollView tabScroll = new HorizontalScrollView(this);
        tabScroll.setHorizontalScrollBarEnabled(false);
        tabs = new LinearLayout(this);
        tabs.setPadding(px(10), px(2), px(10), px(8));
        tabScroll.addView(tabs);
        root.addView(tabScroll);
        root.addView(line());

        scroll = new ScrollView(this);
        body = new LinearLayout(this);
        body.setOrientation(LinearLayout.VERTICAL);
        body.setPadding(px(16), px(8), px(16), px(40));
        scroll.addView(body);
        root.addView(scroll, new LinearLayout.LayoutParams(-1, 0, 1));
        setContentView(root);

        draw();
        load();
    }

    private void returnToStudio() {
        startActivity(new android.content.Intent(this, com.termux.x11.MainActivity.class)
                .addFlags(android.content.Intent.FLAG_ACTIVITY_REORDER_TO_FRONT
                        | android.content.Intent.FLAG_ACTIVITY_SINGLE_TOP));
        finish();
    }

    @Override
    public void onBackPressed() {
        if (dirty() && !saving) {
            new AlertDialog.Builder(this)
                    .setTitle("Unsaved changes")
                    .setMessage("Save your changes before leaving?")
                    .setPositiveButton("Save", (d, w) -> save(true))
                    .setNegativeButton("Discard", (d, w) -> returnToStudio())
                    .setNeutralButton("Cancel", null)
                    .show();
            return;
        }
        returnToStudio();
    }

    @Override
    protected void onDestroy() {
        dead = true;
        handler.removeCallbacksAndMessages(null);
        pool.shutdownNow();
        super.onDestroy();
    }

    // ---------------------------------------------------------------- places.py

    private void load() {
        if (universe <= 0) {
            error = "This place isn't published to Roblox yet. Publish it to edit its experience settings.";
            draw();
            return;
        }
        original = edited = null;
        error = null;
        draw();
        pool.execute(() -> {
            try {
                RuntimeService.installAssets(this, Runtime.rootfs(this));   // places.py may be newer than the rootfs
            } catch (IOException e) {
                Log.e(TAG, "cannot update the scripts", e);
            }
            String json = run("settings", String.valueOf(universe));
            handler.post(() -> {
                if (dead) return;
                try {
                    JSONObject got = new JSONObject(json);
                    if (got.has("error")) {
                        error = "Couldn't load the experience settings: " + got.optString("error");
                    } else {
                        original = got;
                        edited = new JSONObject(json);
                    }
                } catch (JSONException e) {
                    error = "Couldn't load the experience settings. Check the connection and try again.";
                }
                draw();
            });
        });
    }

    private void save() {
        save(false);
    }

    private void save(boolean finishAfter) {
        if (saving || edited == null)
            return;
        JSONObject changes = changes();
        if (changes.length() == 0) {
            Toast.makeText(this, "No changes to save", Toast.LENGTH_SHORT).show();
            return;
        }
        hideKeyboard();
        try {
            changes.put("rootPlaceId", original.optLong("rootPlaceId"));
        } catch (JSONException ignored) {
        }
        saving = true;
        drawSave();
        pool.execute(() -> {
            String json = run("setsettings", String.valueOf(universe), changes.toString());
            handler.post(() -> {
                if (dead) return;
                saving = false;
                String problem;
                try {
                    JSONObject result = new JSONObject(json);
                    JSONObject now = result.optJSONObject("settings");
                    if (now != null && !now.has("error")) {
                        // Keep edits that failed so they can be fixed and saved again.
                        JSONObject kept = changes();
                        original = now;
                        edited = new JSONObject(now.toString());
                        if (!result.optBoolean("ok"))
                            for (Iterator<String> k = kept.keys(); k.hasNext(); ) {
                                String key = k.next();
                                edited.put(key, kept.get(key));
                            }
                    }
                    JSONArray errors = result.optJSONArray("errors");
                    List<String> lines = new ArrayList<>();
                    for (int i = 0; errors != null && i < errors.length(); i++)
                        lines.add(errors.optString(i));
                    problem = result.optBoolean("ok") ? null : (lines.isEmpty() ? "Couldn't save" : String.join("\n", lines));
                } catch (JSONException e) {
                    problem = "Couldn't save. Check the connection and try again.";
                }
                if (problem == null) {
                    Toast.makeText(this, "Saved", Toast.LENGTH_SHORT).show();
                    if (finishAfter) {
                        finish();
                        return;
                    }
                } else {
                    Toast.makeText(this, problem, Toast.LENGTH_LONG).show();
                }
                draw();
            });
        });
    }

    /** The edited fields that differ from what Roblox has. */
    private JSONObject changes() {
        JSONObject out = new JSONObject();
        if (original == null || edited == null)
            return out;
        for (Iterator<String> k = edited.keys(); k.hasNext(); ) {
            String key = k.next();
            if (key.equals("places") || key.equals("universeId") || key.equals("rootPlaceId") || key.equals("creator"))
                continue;
            Object now = edited.opt(key), was = original.opt(key);
            if (!same(now, was)) {
                try {
                    out.put(key, now);
                } catch (JSONException ignored) {
                }
            }
        }
        return out;
    }

    private static boolean same(Object a, Object b) {
        boolean aEmpty = a == null || a == JSONObject.NULL || "".equals(a);
        boolean bEmpty = b == null || b == JSONObject.NULL || "".equals(b);
        if (aEmpty || bEmpty) return aEmpty && bEmpty;
        if (a instanceof Number && b instanceof Number) return ((Number) a).doubleValue() == ((Number) b).doubleValue();
        return Objects.equals(String.valueOf(a), String.valueOf(b));
    }

    private boolean dirty() {
        return changes().length() > 0;
    }

    /** scripts/places.sh in the rootfs; its JSON output (as PlacesActivity runs it). */
    private String run(String... args) {
        try {
            Process p = Runtime.script(this, false, "places.sh", args).redirectErrorStream(false).start();
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            try (InputStream in = p.getInputStream()) {
                byte[] buf = new byte[8192];
                for (int n; (n = in.read(buf)) > 0; )
                    out.write(buf, 0, n);
            }
            p.waitFor();
            return out.toString().trim();
        } catch (IOException | InterruptedException e) {
            Log.e(TAG, "places.sh " + args[0], e);
            return "";
        }
    }

    // ---------------------------------------------------------------- drawing

    private void draw() {
        if (dead)
            return;
        drawTabs();
        drawSave();
        body.removeAllViews();
        if (error != null) {
            body.addView(note(error, TEXT2));
            if (universe > 0) {
                TextView retry = button("Try again", true);
                retry.setOnClickListener(v -> load());
                body.addView(retry, buttonParams());
            }
            return;
        }
        if (edited == null) {
            body.addView(note("Loading the experience settings…", DIM));
            return;
        }
        String expName = edited.optString("name", "").trim();
        title.setText(expName.isEmpty() || "null".equals(expName) ? "Experience Settings" : edited.optString("name"));
        switch (tab) {
            case "audience": drawAudience(); break;
            case "avatar": drawAvatar(); break;
            case "places": drawPlaces(); break;
            default: drawBasic(); break;
        }
    }

    private void drawTabs() {
        tabs.removeAllViews();
        String[][] all = {{"basic", "Basic Info"}, {"audience", "Audience"}, {"avatar", "Avatar"}, {"places", "Places"}};
        for (String[] t : all) {
            boolean on = t[0].equals(tab);
            TextView b = text(t[1], 13.5f, on ? TEXT : TEXT2, on);
            b.setGravity(Gravity.CENTER);
            b.setPadding(px(14), 0, px(14), 0);
            b.setBackground(on ? round(WASH, px(16), 0) : pressable());
            b.setOnClickListener(v -> {
                hideKeyboard();
                tab = t[0];
                draw();
                scroll.scrollTo(0, 0);
            });
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-2, px(34));
            lp.rightMargin = px(6);
            tabs.addView(b, lp);
        }
    }

    private void drawSave() {
        boolean can = edited != null && !saving && dirty();
        save.setText(saving ? "Saving…" : "Save");
        save.setEnabled(can);
        save.setAlpha(can || saving ? 1f : 0.6f);
        save.setTextColor(can ? Color.WHITE : DIM);
        save.setBackground(round(can ? ACCENT : RAISE, px(8), 0));
    }

    private void drawBasic() {
        body.addView(heading("Basic Info"));
        body.addView(label("Name"));
        body.addView(field("name", false, 50));
        body.addView(label("Description"));
        body.addView(field("description", true, 1000));
        body.addView(label("Genre"));
        body.addView(chooser("genre", GENRES, GENRES));

        body.addView(heading("Playable Devices"));
        JSONArray devices = edited.optJSONArray("playableDevices");
        for (String device : DEVICES) {
            boolean on = contains(devices, device);
            body.addView(toggle(device, null, on, checked -> {
                JSONArray now = edited.optJSONArray("playableDevices");
                JSONArray next = new JSONArray();
                for (String d : DEVICES)
                    if (d.equals(device) ? checked : contains(now, d))
                        next.put(d);
                put("playableDevices", next);
            }));
        }

        body.addView(heading("Places"));
        body.addView(label("Max Players (start place)"));
        body.addView(numberField("maxPlayers"));

        body.addView(heading("Private Servers"));
        boolean allow = edited.optBoolean("allowPrivateServers");
        body.addView(toggle("Allow private servers", "Players can buy a server just for them and their friends.",
                allow, checked -> {
                    put("allowPrivateServers", checked);
                    draw();
                }));
        if (allow) {
            body.addView(label("Price (Robux, 0 for free)"));
            body.addView(numberField("privateServerPrice"));
        }
    }

    private void drawAudience() {
        body.addView(heading("Who can play"));
        String now = edited.optString("audience");
        for (String[] a : AUDIENCES) {
            LinearLayout row = choiceRow(a[1], a[2], a[0].equals(now));
            row.setOnClickListener(v -> {
                put("audience", a[0]);
                draw();
            });
            body.addView(row);
        }
        body.addView(note("Changes to the audience apply as soon as you save.", DIM));

        body.addView(heading("Permissions"));
        body.addView(toggle("Enable Studio access to API services",
                "Lets Studio's playtests use DataStores and other web services.",
                edited.optBoolean("studioAccessToApisAllowed"), checked -> put("studioAccessToApisAllowed", checked)));
    }

    private void drawAvatar() {
        body.addView(heading("Avatar"));
        for (String[] a : AVATAR) {
            body.addView(label(a[1]));
            String[] values = new String[(a.length - 2) / 2], labels = new String[values.length];
            for (int i = 0; i < values.length; i++) {
                values[i] = a[2 + i * 2];
                labels[i] = a[3 + i * 2];
            }
            body.addView(segments(a[0], values, labels));
        }
        JSONArray overrides = edited.optJSONArray("universeAvatarAssetOverrides");
        int fixed = 0;
        for (int i = 0; overrides != null && i < overrides.length(); i++)
            if (!overrides.optJSONObject(i).optBoolean("isPlayerChoice", true)) fixed++;
        if (fixed > 0)
            body.addView(note(fixed + " body part or clothing override" + (fixed == 1 ? " is" : "s are")
                    + " set; edit those in desktop mode.", DIM));
    }

    private void drawPlaces() {
        body.addView(heading("Places"));
        JSONArray places = edited.optJSONArray("places");
        long start = edited.optLong("rootPlaceId");
        if (places == null || places.length() == 0) {
            body.addView(note("No places found.", DIM));
            return;
        }
        for (int i = 0; i < places.length(); i++) {
            JSONObject p = places.optJSONObject(i);
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.VERTICAL);
            row.setPadding(px(14), px(10), px(14), px(10));
            row.setBackground(round(RAISE, px(8), 0));
            row.addView(text(p.optString("name"), 15, TEXT, true));
            row.addView(text((p.optLong("id") == start ? "Start place  ·  " : "") + "ID " + p.optLong("id"), 12.5f, DIM, false));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
            lp.bottomMargin = px(8);
            body.addView(row, lp);
        }
    }

    // ---------------------------------------------------------------- controls

    private interface Checked {
        void changed(boolean on);
    }

    private void put(String key, Object value) {
        try {
            edited.put(key, value);
        } catch (JSONException ignored) {
        }
        if ("name".equals(key)) {
            String n = value == null ? "" : String.valueOf(value).trim();
            title.setText(n.isEmpty() || "null".equals(n) ? "Experience Settings" : String.valueOf(value));
        }
        drawSave();
    }

    private static boolean contains(JSONArray a, String s) {
        for (int i = 0; a != null && i < a.length(); i++)
            if (s.equals(a.optString(i))) return true;
        return false;
    }

    private EditText input(String value, boolean multi) {
        EditText e = new EditText(this);
        e.setText(value);
        e.setTextColor(TEXT);
        e.setHintTextColor(DIM);
        e.setTextSize(15);
        e.setBackground(round(FIELD, px(8), LINE));
        e.setPadding(px(12), px(10), px(12), px(10));
        if (multi) {
            e.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);
            e.setMinLines(3);
            e.setGravity(Gravity.TOP | Gravity.START);
        } else {
            e.setSingleLine(true);
        }
        e.setLayoutParams(new LinearLayout.LayoutParams(-1, -2));
        return e;
    }

    private View field(String key, boolean multi, int limit) {
        String value = edited.optString(key);
        if (value.equals("null")) value = "";
        EditText e = input(value, multi);
        e.setFilters(new android.text.InputFilter[] {new android.text.InputFilter.LengthFilter(limit)});
        e.addTextChangedListener(new Watcher(s -> put(key, s)));
        return e;
    }

    private View numberField(String key) {
        Object v = edited.opt(key);
        EditText e = input(v == null || v == JSONObject.NULL ? "" : String.valueOf(edited.optLong(key)), false);
        e.setInputType(InputType.TYPE_CLASS_NUMBER);
        e.addTextChangedListener(new Watcher(s -> {
            try {
                put(key, Long.parseLong(s.trim()));
            } catch (NumberFormatException ex) {
                put(key, s.trim());   // places.py rejects it with a message on Save
            }
        }));
        return e;
    }

    private static final class Watcher implements android.text.TextWatcher {
        private final java.util.function.Consumer<String> then;
        Watcher(java.util.function.Consumer<String> then) { this.then = then; }
        public void beforeTextChanged(CharSequence s, int a, int b, int c) {}
        public void onTextChanged(CharSequence s, int a, int b, int c) {}
        public void afterTextChanged(android.text.Editable s) { then.accept(s.toString()); }
    }

    /** A dropdown row (PopupMenu). */
    private View chooser(String key, String[] values, String[] labels) {
        TextView t = text(labelOf(edited.optString(key), values, labels) + "  ▾", 15, TEXT, false);
        t.setGravity(Gravity.CENTER_VERTICAL);
        t.setPadding(px(12), 0, px(12), 0);
        t.setBackground(round(FIELD, px(8), LINE));
        t.setLayoutParams(new LinearLayout.LayoutParams(-1, px(44)));
        t.setOnClickListener(v -> {
            PopupMenu menu = new PopupMenu(this, v);
            for (int i = 0; i < values.length; i++)
                menu.getMenu().add(0, i, i, labels[i]);
            menu.setOnMenuItemClickListener(m -> {
                put(key, values[m.getItemId()]);
                draw();
                return true;
            });
            menu.show();
        });
        return t;
    }

    private static String labelOf(String value, String[] values, String[] labels) {
        for (int i = 0; i < values.length; i++)
            if (values[i].equals(value)) return labels[i];
        return value;
    }

    /** A row of buttons, one per value (Studio's radio groups). */
    private View segments(String key, String[] values, String[] labels) {
        LinearLayout row = new LinearLayout(this);
        row.setBackground(round(FIELD, px(8), LINE));
        row.setPadding(px(3), px(3), px(3), px(3));
        String now = edited.optString(key);
        for (int i = 0; i < values.length; i++) {
            boolean on = values[i].equals(now);
            TextView b = text(labels[i], 13.5f, on ? Color.WHITE : TEXT2, on);
            b.setGravity(Gravity.CENTER);
            b.setBackground(on ? round(ACCENT, px(6), 0) : pressable());
            String value = values[i];
            b.setOnClickListener(v -> {
                put(key, value);
                draw();
            });
            row.addView(b, new LinearLayout.LayoutParams(0, px(38), 1));
        }
        row.setLayoutParams(new LinearLayout.LayoutParams(-1, -2));
        return row;
    }

    private View toggle(String main, String sub, boolean on, Checked then) {
        LinearLayout row = new LinearLayout(this);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setMinimumHeight(px(50));
        LinearLayout words = new LinearLayout(this);
        words.setOrientation(LinearLayout.VERTICAL);
        words.addView(text(main, 15, TEXT, false));
        if (sub != null) words.addView(text(sub, 12.5f, DIM, false));
        row.addView(words, new LinearLayout.LayoutParams(0, -2, 1));
        Switch s = new Switch(this);
        s.setChecked(on);
        s.setOnCheckedChangeListener((b, checked) -> then.changed(checked));
        row.addView(s);
        row.setOnClickListener(v -> s.toggle());
        return row;
    }

    private LinearLayout choiceRow(String main, String sub, boolean on) {
        LinearLayout row = new LinearLayout(this);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(px(12), px(10), px(12), px(10));
        row.setBackground(round(on ? CHOSEN : RAISE, px(8), on ? ACCENT : 0));
        TextView dot = text(on ? "◉" : "○", 18, on ? ACCENT : TEXT2, false);
        row.addView(dot, new LinearLayout.LayoutParams(px(30), -2));
        LinearLayout words = new LinearLayout(this);
        words.setOrientation(LinearLayout.VERTICAL);
        words.addView(text(main, 15, TEXT, true));
        words.addView(text(sub, 12.5f, DIM, false));
        row.addView(words, new LinearLayout.LayoutParams(0, -2, 1));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
        lp.bottomMargin = px(8);
        row.setLayoutParams(lp);
        return row;
    }

    private TextView heading(String s) {
        TextView t = text(s, 17, TEXT, true);
        t.setPadding(0, px(18), 0, px(6));
        return t;
    }

    private TextView label(String s) {
        TextView t = text(s, 12.5f, TEXT2, true);
        t.setPadding(0, px(10), 0, px(4));
        return t;
    }

    private TextView note(String s, int color) {
        TextView t = text(s, 14, color, false);
        t.setPadding(0, px(14), 0, px(6));
        return t;
    }

    private TextView button(String s, boolean primary) {
        TextView b = text(s, 15, primary ? Color.WHITE : TEXT, true);
        b.setGravity(Gravity.CENTER);
        b.setBackground(round(primary ? ACCENT : RAISE, px(10), 0));
        return b;
    }

    private LinearLayout.LayoutParams buttonParams() {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, px(48));
        lp.topMargin = px(10);
        return lp;
    }

    private void hideKeyboard() {
        View focus = getCurrentFocus();
        if (focus != null) {
            InputMethodManager imm = getSystemService(InputMethodManager.class);
            if (imm != null) imm.hideSoftInputFromWindow(focus.getWindowToken(), 0);
            focus.clearFocus();
        }
    }

    // ---------------------------------------------------------------- bits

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

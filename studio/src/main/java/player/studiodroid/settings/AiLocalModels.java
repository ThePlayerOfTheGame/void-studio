package player.studiodroid.settings;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.content.Context;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.text.TextUtils;
import android.util.Log;
import android.view.Gravity;
import android.view.View;
import android.view.inputmethod.EditorInfo;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import player.studiodroid.runtime.Runtime;
import player.studiodroid.runtime.RuntimeService;

/** Models from a server of the user's own, on a computer or this device: its address, then which of its models OpenCode
 *  offers. Asking and saving is local-models.py's, over the same network OpenCode has. Covers its parent. */
@SuppressLint("ViewConstructor")
final class AiLocalModels extends FrameLayout {
    /** The provider's name in OpenCode, as in local-models.py. */
    private static final String PROVIDER = "local-server/";
    /** What an assistant sends before the first word of an answer, with Studio's tools, and some room to work. */
    private static final int LEAST_CONTEXT = 48000;
    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    private final Activity activity;
    private final AiChat chat;
    private final Runnable close;
    private final AiUi ui;
    private final LinearLayout panel, list;
    private final EditText address, key;
    private final TextView find, say, save, remove;
    private final Map<String, JSONObject> chosen = new LinkedHashMap<>();
    private JSONArray models = new JSONArray();
    /** The address the models on screen are from, as it was typed and as the server's API has it. */
    private String typed = "", url = "", withKey = "";
    private int asked;
    private boolean busy, had, warned;

    static boolean takes(AiAssistantCatalog.Assistant a) {
        return a.id.equals("opencode");
    }

    static boolean isOne(AiModels.Model m) {
        return m.values.get(0).startsWith(PROVIDER);
    }

    static AiAssistantCatalog.Assistant assistant() {
        return AiAssistantCatalog.byId("opencode");
    }

    static String label(Context ctx) {
        return file(ctx).length() > 0 ? "Change local models" : "Add a local model";
    }

    private static File file(Context ctx) {
        return new File(Runtime.rootfs(ctx), "root/.config/void-studio/local-models.json");
    }

    AiLocalModels(Activity activity, AiChat chat, Runnable close) {
        super(activity);
        this.activity = activity;
        this.chat = chat;
        this.close = close;
        ui = new AiUi(activity);
        setBackgroundColor(0x66000000);
        setOnClickListener(v -> close.run());

        panel = new LinearLayout(activity);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setClickable(true);
        GradientDrawable d = ui.round(ui.panel, 14);
        d.setStroke(Math.max(1, ui.px(1)), ui.line);
        panel.setBackground(d);
        panel.setClipToOutline(true);
        LayoutParams pp = new LayoutParams(-1, -2, Gravity.BOTTOM | Gravity.START);
        pp.setMargins(ui.px(10), ui.px(10), ui.px(10), ui.px(10));
        addView(panel, pp);

        // All of it scrolls but the buttons: with the keyboard open there isn't much room.
        ScrollView scroll = new ScrollView(activity);
        scroll.setVerticalScrollBarEnabled(false);
        LinearLayout in = new LinearLayout(activity);
        in.setOrientation(LinearLayout.VERTICAL);
        in.setPadding(ui.px(16), ui.px(14), ui.px(16), ui.px(8));
        scroll.addView(in);
        panel.addView(scroll, new LinearLayout.LayoutParams(-1, -2, 1));

        TextView title = ui.text("Local models", 16, ui.text, true);
        title.setAccessibilityHeading(true);
        in.addView(title);
        TextView what = ui.text("Use a model that runs on your computer or this device. Works with llama.cpp, LM Studio, Ollama, "
                + "vLLM and other servers like them.", 13, ui.dim, false);
        what.setPadding(0, ui.px(4), 0, 0);
        in.addView(what);
        address = field(in, "Server address", "192.168.1.20:8080", InputType.TYPE_TEXT_VARIATION_URI);
        key = field(in, "API key", "Only if the server needs one", InputType.TYPE_TEXT_VARIATION_PASSWORD);
        TextView.OnEditorActionListener enter = (v, action, e) -> {
            if (e == null || e.getAction() == android.view.KeyEvent.ACTION_DOWN) find();
            return true;
        };
        address.setOnEditorActionListener(enter);
        key.setOnEditorActionListener(enter);
        find = ui.button("Find models", ui.text, ui.raise, v -> find());
        in.addView(find, below(12));
        say = ui.text("", 13, ui.dim, false);
        say.setAccessibilityLiveRegion(ACCESSIBILITY_LIVE_REGION_POLITE);
        in.addView(say, below(10));
        list = new LinearLayout(activity);
        list.setOrientation(LinearLayout.VERTICAL);
        in.addView(list, below(4));

        panel.addView(ui.line());
        LinearLayout row = new LinearLayout(activity);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(ui.px(8), ui.px(8), ui.px(12), ui.px(8));
        remove = ui.button("Remove", ui.bad, Color.TRANSPARENT, v -> store(true));
        row.addView(remove);
        row.addView(new View(activity), new LinearLayout.LayoutParams(0, 1, 1));
        row.addView(ui.button("Cancel", ui.dim, Color.TRANSPARENT, v -> close.run()));
        save = ui.primary("Save", v -> store(false));
        LinearLayout.LayoutParams sp = new LinearLayout.LayoutParams(-2, -2);
        sp.leftMargin = ui.px(8);
        row.addView(save, sp);
        panel.addView(row);

        had = file(activity).length() > 0;
        say("", false);
        draw();
        if (had) ask("saved", null, r -> {
            if (typed.isEmpty() && address.length() == 0) {
                address.setText(r.optString("url"));
                key.setText(r.optString("key"));
                show(r, true);
            }
        });
    }

    @Override
    protected void onMeasure(int w, int h) {
        panel.getLayoutParams().width = Math.min(MeasureSpec.getSize(w) - ui.px(20), ui.px(440));
        super.onMeasure(w, h);
    }

    private EditText field(LinearLayout in, String label, String hint, int variation) {
        TextView t = ui.text(label, 13, ui.text, true);
        in.addView(t, below(14));
        EditText e = new EditText(activity);
        e.setInputType(InputType.TYPE_CLASS_TEXT | variation);
        e.setTypeface(android.graphics.Typeface.DEFAULT);   // (a password's is another one)
        e.setImeOptions(EditorInfo.IME_FLAG_NO_EXTRACT_UI | EditorInfo.IME_ACTION_SEARCH);
        e.setSingleLine(true);
        e.setHint(hint);
        e.setContentDescription(label);
        e.setTextColor(ui.text);
        e.setHintTextColor(ui.dim);
        e.setTextSize(15);
        e.setBackground(ui.round(ui.raise, 10));
        e.setPadding(ui.px(12), ui.px(10), ui.px(12), ui.px(10));
        in.addView(e, below(6));
        return e;
    }

    private LinearLayout.LayoutParams below(int gap) {
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(-1, -2);
        p.topMargin = ui.px(gap);
        return p;
    }

    // ---------------------------------------------------------------- the server's list
    private void find() {
        String a = address.getText().toString().trim(), k = key.getText().toString().trim();
        if (a.isEmpty() || busy) return;
        AiUi.hideKeyboard(this);
        busy = true;
        say("Looking for models…", false);
        draw();
        ask("find", json("url", a, "key", k), r -> {
            busy = false;
            if (r.has("error")) {
                say(r.optString("error"), true);
                models = new JSONArray();
                draw();
                return;
            }
            typed = a;
            withKey = k;
            show(r, false);
        });
    }

    /** SAVED: what OpenCode has now, not what the server has. */
    private void show(JSONObject r, boolean saved) {
        JSONArray all = r.optJSONArray("models");
        models = all == null ? new JSONArray() : all;
        if (saved) {
            typed = address.getText().toString().trim();
            withKey = key.getText().toString().trim();
        } else if (!r.optString("url").equals(url)) {
            chosen.clear();
        }
        url = r.optString("url");
        Map<String, JSONObject> before = new LinkedHashMap<>(chosen);
        chosen.clear();
        for (int i = 0; i < models.length(); i++) {
            JSONObject m = models.optJSONObject(i);
            // Those there were; for a new server the one it is running.
            if (saved || before.containsKey(m.optString("id"))
                    || before.isEmpty() && (models.length() == 1 || m.optBoolean("loaded") && chosen.isEmpty()))
                chosen.put(m.optString("id"), m);
        }
        say(saved ? "In OpenCode now. Tap Find models for the others the server has."
                : models.length() == 1 ? "1 model found" : models.length() + " models found. Choose the ones to use.", false);
        draw();
    }

    private void say(String s, boolean bad) {
        say.setText(s);
        say.setTextColor(bad ? ui.bad : ui.dim);
        say.setVisibility(s.isEmpty() ? GONE : VISIBLE);
    }

    private void draw() {
        find.setEnabled(!busy);
        find.setAlpha(busy ? 0.5f : 1);
        boolean can = !busy && !chosen.isEmpty() && models.length() > 0;   // (none: looking again failed)
        save.setEnabled(can);
        save.setAlpha(can ? 1 : 0.4f);
        remove.setVisibility(had ? VISIBLE : INVISIBLE);
        remove.setEnabled(!busy);
        list.removeAllViews();
        for (int i = 0; i < models.length(); i++) list.addView(row(models.optJSONObject(i)));
    }

    private View row(JSONObject m) {
        String id = m.optString("id");
        boolean on = chosen.containsKey(id);
        int context = m.optInt("context");
        LinearLayout row = new LinearLayout(activity);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(ui.px(10), ui.px(6), ui.px(10), ui.px(6));
        row.setMinimumHeight(ui.px(48));
        row.setBackground(ui.pressable(on ? ui.raise : Color.TRANSPARENT));
        LinearLayout words = new LinearLayout(activity);
        words.setOrientation(LinearLayout.VERTICAL);
        TextView name = ui.text(m.optString("name", id), 15, ui.text, false);
        name.setSingleLine(true);
        name.setEllipsize(TextUtils.TruncateAt.MIDDLE);
        words.addView(name);
        String note = "";
        if (m.optBoolean("loaded")) note += " · Running";
        if (m.optBoolean("failed")) note += " · Didn't start last time";
        if (context > 0) note += " · " + context / 1024 + "K context";
        if (m.optBoolean("images")) note += " · Images";
        boolean small = context > 0 && context < LEAST_CONTEXT;
        if (small) note += " · Too small for Studio's tools";
        if (!note.isEmpty()) {
            TextView t = ui.text(note.substring(3), 12.5f, small || m.optBoolean("failed") ? ui.bad : ui.dim, false);
            t.setPadding(0, ui.px(1), 0, 0);
            words.addView(t);
        }
        row.addView(words, new LinearLayout.LayoutParams(0, -2, 1));
        TextView mark = ui.text(on ? "✓" : "", 15, ui.text, true);
        mark.setGravity(Gravity.END);
        mark.setMinWidth(ui.px(26));
        row.addView(mark);
        row.setContentDescription(name.getText() + (note.isEmpty() ? "" : ", " + note.substring(3)) + (on ? ", chosen" : ""));
        row.setOnClickListener(v -> {
            if (busy) return;
            if (chosen.remove(id) == null) chosen.put(id, m);
            draw();
        });
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(-1, -2);
        p.topMargin = ui.px(2);
        row.setLayoutParams(p);
        return row;
    }

    // ---------------------------------------------------------------- saving
    private void store(boolean none) {
        if (busy) return;
        if (!none && !(address.getText().toString().trim().equals(typed) && key.getText().toString().trim().equals(withKey))) {
            find();   // (another address than the models are from)
            return;
        }
        if (chat.state == AiChat.State.WORKING && !warned) {   // (it reads them when it starts)
            warned = true;
            say(chat.assistant.chatName + " is still working and would be stopped. Tap again to do it anyway.", true);
            return;
        }
        busy = true;
        draw();
        JSONArray list = new JSONArray();
        if (!none) for (int i = 0; i < models.length(); i++) {
            JSONObject m = models.optJSONObject(i);
            if (chosen.containsKey(m.optString("id"))) list.put(m);
        }
        ask("save", json("url", url, "key", withKey, "models", list), r -> {
            busy = false;
            if (r.has("error")) {
                say(r.optString("error"), true);
                draw();
                return;
            }
            // The one in use stays if it still is there; else the first of these.
            String now = AiChat.prefs(activity).getString("model." + chat.assistant.id, "");
            boolean ours = now.startsWith(PROVIDER);
            if (none) {
                if (ours) AiChat.prefs(activity).edit().remove("model." + chat.assistant.id).apply();
            } else if (!ours || !chosen.containsKey(now.substring(PROVIDER.length()))) {
                chat.pickModel(PROVIDER + list.optJSONObject(0).optString("id"));
            }
            AiOpenCodeLimits.forget();
            chat.restart();
            close.run();
        });
    }

    // ---------------------------------------------------------------- local-models.py
    /** THEN: on the main thread, if this is still on screen or was saving, with its answer or an "error". */
    private void ask(String what, JSONObject question, Consumer<JSONObject> then) {
        int mine = ++asked;
        Context app = activity.getApplicationContext();
        new Thread(() -> {
            JSONObject answer = null;
            Process p = null;
            try {
                RuntimeService.installAssets(app, Runtime.rootfs(app));
                p = Runtime.script(app, false, "assistants.sh", "local", what).redirectErrorStream(false).start();
                Process running = p;
                new Thread(() -> {
                    try {   // (it has its own time limits: this is for a PRoot that hangs)
                        if (!running.waitFor(40, TimeUnit.SECONDS)) AiAssistantJobs.kill(running);
                    } catch (InterruptedException ignored) {
                    }
                }).start();
                Thread errors = new Thread(() -> {
                    try {
                        String s = read(running.getErrorStream()).trim();
                        if (!s.isEmpty()) Log.w("StudioDroid", "local-models.py: " + s);
                    } catch (java.io.IOException ignored) {
                    }
                });
                errors.start();
                try (OutputStream out = p.getOutputStream()) {
                    if (question != null) out.write(question.toString().getBytes(StandardCharsets.UTF_8));
                }
                answer = new JSONObject(read(p.getInputStream()));
            } catch (Exception e) {
                Log.e("StudioDroid", "local models", e);
                if (p != null) AiAssistantJobs.kill(p);
            }
            JSONObject r = answer != null ? answer : json("error", "That didn't work. Try again.");
            MAIN.post(() -> {
                if (mine == asked && (isAttachedToWindow() || what.equals("save"))) then.accept(r);
            });
        }).start();
    }

    private static String read(InputStream in) throws java.io.IOException {
        ByteArrayOutputStream all = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        for (int n; (n = in.read(buf)) > 0; ) all.write(buf, 0, n);
        return all.toString("UTF-8");
    }

    private static JSONObject json(Object... pairs) {
        JSONObject o = new JSONObject();
        try {
            for (int i = 0; i < pairs.length; i += 2) o.put((String) pairs[i], pairs[i + 1]);
        } catch (JSONException e) {
            throw new IllegalStateException(e);
        }
        return o;
    }
}

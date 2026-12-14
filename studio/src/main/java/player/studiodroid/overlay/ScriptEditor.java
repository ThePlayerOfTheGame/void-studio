package player.studiodroid.overlay;

import player.studiodroid.runtime.XServerService;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Rect;
import android.graphics.Typeface;
import android.os.Handler;
import android.os.Looper;
import android.text.Editable;
import android.text.InputType;
import android.text.Layout;
import android.text.Spannable;
import android.text.TextWatcher;
import android.text.style.ForegroundColorSpan;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.TextView;
import com.termux.x11.MainActivity;
import org.json.JSONException;
import org.json.JSONObject;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The app's own script editor, over Studio's (which stays open behind it, so Studio still knows the script is
 * being edited). The touch plugin sends the open script's text (fill.py writes it to tmp/studio-droid-script.json)
 * and takes the edits made here (tmp/studio-droid-script-edit.json), putting them in through ScriptEditorService:
 * Studio's collaborative editing, so in Team Create everyone sees them, and their edits come back here.
 *
 * An edit is sent as the text it started from and the text now ("base" and "source"); the plugin applies that
 * one change to the script's current text, so edits made by others in the meantime stay. Each edit has a number
 * ("seq"); the plugin's answers say which it has taken ("ack"), and text from before the latest edit was taken
 * is not shown (it would undo what was just typed).
 */
public final class ScriptEditor {
    private static final String DOC = "studio-droid-script.json", EDIT = "studio-droid-script-edit.json";
    /** Studio's script editor colours, dark or light (applyTheme, from MobileOverlay's). */
    private static int C_BG = 0xff1e1e1e, C_BAR = 0xff2b2b2b, C_TEXT = 0xffd4d4d4, C_DIM = 0xff858585,
            C_KEY = 0xff569cd6, C_STRING = 0xffce9178, C_COMMENT = 0xff6a9955, C_NUMBER = 0xffb5cea8,
            C_GLOBAL = 0xff4ec9b0, C_CHIP = 0xff3a3a3a, C_SELECTION = 0x66264f78;

    static void applyTheme(boolean dark) {
        C_BG = dark ? 0xff1e1e1e : 0xffffffff;
        C_BAR = dark ? 0xff2b2b2b : 0xfff3f3f3;
        C_TEXT = dark ? 0xffd4d4d4 : 0xff000000;
        C_DIM = dark ? 0xff858585 : 0xff8a8a8a;
        C_KEY = dark ? 0xff569cd6 : 0xff0000ff;
        C_STRING = dark ? 0xffce9178 : 0xffa31515;
        C_COMMENT = dark ? 0xff6a9955 : 0xff008000;
        C_NUMBER = dark ? 0xffb5cea8 : 0xff098658;
        C_GLOBAL = dark ? 0xff4ec9b0 : 0xff267f99;
        C_CHIP = dark ? 0xff3a3a3a : 0xffe4e4e4;
        C_SELECTION = dark ? 0x66264f78 : 0x66add6ff;
        if (Looper.myLooper() == Looper.getMainLooper()) restyle();
        else ui.post(ScriptEditor::restyle);
    }

    private static void restyle() {
        if (panel != null) panel.setBackgroundColor(C_BG);
        if (header != null) header.setBackgroundColor(C_BAR);
        if (title != null) title.setTextColor(C_TEXT);
        if (status != null) status.setTextColor(C_DIM);
        if (studioChip != null) styleChip(studioChip);
        if (code != null) {
            code.setTextColor(C_TEXT);
            code.setBackgroundColor(C_BG);
            code.setHighlightColor(C_SELECTION);
            code.numbers.setColor(C_DIM);
            code.invalidate();
            highlight();
        }
        if (keysScroll != null) keysScroll.setBackgroundColor(C_BAR);
        if (keysRow != null) {
            for (int i = 0; i < keysRow.getChildCount(); i++) {
                View child = keysRow.getChildAt(i);
                if (child instanceof TextView) styleChip((TextView) child);
            }
        }
        if (switchBack != null) styleChip(switchBack);
    }
    private static final Pattern TOKENS = Pattern.compile(
            "--\\[(=*)\\[[\\s\\S]*?(?:\\]\\1\\]|\\z)|--[^\\n]*"                        // comments
            + "|\\[(=*)\\[[\\s\\S]*?(?:\\]\\2\\]|\\z)|\"(?:\\\\.|[^\"\\\\\\n])*\"?|'(?:\\\\.|[^'\\\\\\n])*'?|`(?:\\\\.|[^`\\\\])*`?" // strings
            + "|\\b(?:0[xX][0-9a-fA-F_]+|0[bB][01_]+|\\d[\\d_]*(?:\\.[\\d_]*)?(?:[eE][+-]?\\d+)?)\\b"   // numbers
            + "|\\b(?:and|break|continue|do|else|elseif|end|false|for|function|if|in|local|nil|not|or|repeat"
            + "|return|then|true|until|while|export|type|typeof)\\b"                                   // keywords
            + "|\\b(?:game|workspace|script|plugin|self|task|math|string|table|Instance|Vector3|Vector2|CFrame"
            + "|Color3|UDim2|UDim|Enum|print|warn|error|pcall|require|tostring|tonumber|pairs|ipairs)\\b");
    private static final String[] KEYS = {"Tab", "(", ")", "{", "}", "[", "]", "\"", "'", "=", ".", ":", ",",
            "#", "+", "-", "*", "/", "<", ">", "~", "end", "local", "function", "then", "do", "return"};

    private static final Handler ui = new Handler(Looper.getMainLooper());
    private static final ExecutorService io = Executors.newSingleThreadExecutor();

    private static LinearLayout panel, header, keysRow;
    private static HorizontalScrollView keysScroll;
    private static CodeView code;
    private static TextView title, status, studioChip;
    private static String docId, base = "";
    private static long docModified, seq, sentSeq;
    private static boolean applying;
    private static Runnable poll, send;
    private static Rect area;

    private ScriptEditor() {
    }

    /** The native editor is used (else Studio's, shown on the phone as before). */
    static boolean wanted(Context ctx) {
        return ctx.getSharedPreferences("runtime", Context.MODE_PRIVATE).getBoolean("nativeScriptEditor", true);
    }

    private static void setWanted(MainActivity activity, boolean on) {
        activity.getSharedPreferences("runtime", Context.MODE_PRIVATE).edit().putBoolean("nativeScriptEditor", on).apply();
    }

    public static boolean shown() {
        return panel != null && panel.getParent() != null && panel.getVisibility() == View.VISIBLE;
    }

    /** Release views, runnables, and activity-scoped references when MainActivity is destroyed. */
    public static void detach() {
        if (poll != null) { ui.removeCallbacks(poll); poll = null; }
        if (send != null) { ui.removeCallbacks(send); send = null; }
        if (highlight != null) { ui.removeCallbacks(highlight); highlight = null; }
        if (panel != null && panel.getParent() instanceof android.view.ViewGroup)
            ((android.view.ViewGroup) panel.getParent()).removeView(panel);
        if (switchBack != null && switchBack.getParent() instanceof android.view.ViewGroup)
            ((android.view.ViewGroup) switchBack.getParent()).removeView(switchBack);
        panel = null;
        header = null;
        title = null;
        status = null;
        studioChip = null;
        code = null;
        keysScroll = null;
        keysRow = null;
        switchBack = null;
        area = null;
        docId = null;
        base = "";
        docModified = 0;
        seq = 0;
        sentSeq = 0;
        applying = false;
    }

    /** Shows the editor over area (the space between the app's bars), or hides it (area null). */
    static void show(MainActivity activity, FrameLayout root, Rect area) {
        if (area == null || root == null) {
            hide(activity);
            return;
        }
        player.studiodroid.input.TextFieldKeyboard.cancel();
        if (panel == null || panel.getContext() != activity)
            build(activity);
        if (panel.getParent() != root) {
            if (panel.getParent() != null) ((FrameLayout) panel.getParent()).removeView(panel);
            root.addView(panel);
        }
        ScriptEditor.area = new Rect(area);
        fit(root);
        if (panel.getVisibility() != View.VISIBLE) {
            panel.setVisibility(View.VISIBLE);
            docModified = 0;   // read the script again
        }
        if (poll == null) {
            poll = new Runnable() {
                @Override public void run() {
                    if (!shown()) { poll = null; return; }
                    if (panel.getParent() instanceof FrameLayout) fit((FrameLayout) panel.getParent());
                    readDoc(activity);
                    ui.postDelayed(this, 250);
                }
            };
            ui.post(poll);
        }
    }

    private static TextView switchBack;

    /** While Studio's editor is used: a switch to the app's (area null hides it). */
    static void showSwitch(MainActivity activity, FrameLayout root, Rect area) {
        if (area == null || root == null) {
            if (switchBack != null) switchBack.setVisibility(View.GONE);
            return;
        }
        if (switchBack == null || switchBack.getContext() != activity) {
            switchBack = chip(activity, "App editor");
            switchBack.setOnClickListener(v -> {
                setWanted(activity, true);
                switchBack.setVisibility(View.GONE);
                MobileOverlay.refreshEditor(activity);
            });
        }
        if (switchBack.getParent() != root) {
            if (switchBack.getParent() != null) ((FrameLayout) switchBack.getParent()).removeView(switchBack);
            root.addView(switchBack);
        }
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(-2, dp(activity, 32), Gravity.TOP | Gravity.END);
        lp.topMargin = area.top + dp(activity, 8);
        lp.rightMargin = root.getWidth() - area.right + dp(activity, 8);
        if (!sameLayout(switchBack.getLayoutParams(), lp)) switchBack.setLayoutParams(lp);
        switchBack.setVisibility(View.VISIBLE);
    }

    /** The panel over the area, ending above Android's keyboard while it is up (the key row stays in reach). */
    private static void fit(FrameLayout root) {
        int bottom = area.bottom;
        android.view.WindowInsets insets = root.getRootWindowInsets();
        if (insets != null && android.os.Build.VERSION.SDK_INT >= 30) {
            int ime = insets.getInsets(android.view.WindowInsets.Type.ime()).bottom;
            if (ime > 0) {
                int[] at = new int[2];
                root.getLocationInWindow(at);
                bottom = Math.min(bottom, root.getRootView().getHeight() - ime - at[1]);
            }
        }
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(area.width(), Math.max(0, bottom - area.top));
        lp.leftMargin = area.left;
        lp.topMargin = area.top;
        if (!sameLayout(panel.getLayoutParams(), lp))
            panel.setLayoutParams(lp);
    }

    static void hide(MainActivity activity) {
        if (panel == null || panel.getVisibility() != View.VISIBLE)
            return;
        flush(activity);
        InputMethodManager imm = (InputMethodManager) activity.getSystemService(Context.INPUT_METHOD_SERVICE);
        imm.hideSoftInputFromWindow(code.getWindowToken(), 0);
        code.clearFocus();
        panel.setVisibility(View.GONE);
    }

    private static boolean sameLayout(Object a, FrameLayout.LayoutParams b) {
        if (!(a instanceof FrameLayout.LayoutParams)) return false;
        FrameLayout.LayoutParams l = (FrameLayout.LayoutParams) a;
        return l.width == b.width && l.height == b.height && l.leftMargin == b.leftMargin && l.topMargin == b.topMargin
                && l.rightMargin == b.rightMargin && l.gravity == b.gravity;
    }

    private static int dp(Context ctx, float v) {
        return Math.round(v * ctx.getResources().getDisplayMetrics().density);
    }

    private static void build(MainActivity activity) {
        panel = new LinearLayout(activity);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setBackgroundColor(C_BG);
        panel.setClickable(true);   // touches stay here, not on Studio's picture behind

        header = new LinearLayout(activity);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setBackgroundColor(C_BAR);
        header.setPadding(dp(activity, 12), 0, dp(activity, 6), 0);
        title = new TextView(activity);
        title.setTextColor(C_TEXT);
        title.setTextSize(13);
        title.setSingleLine(true);
        title.setEllipsize(android.text.TextUtils.TruncateAt.START);
        header.addView(title, new LinearLayout.LayoutParams(0, -2, 1));
        status = new TextView(activity);
        status.setTextColor(C_DIM);
        status.setTextSize(11);
        status.setPadding(dp(activity, 8), 0, dp(activity, 8), 0);
        header.addView(status);
        studioChip = chip(activity, "Studio editor");
        studioChip.setOnClickListener(v -> {
            setWanted(activity, false);
            hide(activity);
            MobileOverlay.refreshEditor(activity);
        });
        header.addView(studioChip);
        panel.addView(header, new LinearLayout.LayoutParams(-1, dp(activity, 36)));

        code = new CodeView(activity);
        panel.addView(code, new LinearLayout.LayoutParams(-1, 0, 1));

        keysScroll = new HorizontalScrollView(activity);
        keysScroll.setHorizontalScrollBarEnabled(false);
        keysScroll.setBackgroundColor(C_BAR);
        keysRow = new LinearLayout(activity);
        keysRow.setPadding(dp(activity, 4), dp(activity, 4), dp(activity, 4), dp(activity, 4));
        for (String k : KEYS) {
            TextView key = chip(activity, k);
            key.setTypeface(Typeface.MONOSPACE);
            key.setMinWidth(dp(activity, 36));
            key.setGravity(Gravity.CENTER);
            key.setOnClickListener(v -> type(k.equals("Tab") ? "\t" : k));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-2, -1);
            lp.rightMargin = dp(activity, 4);
            keysRow.addView(key, lp);
        }
        keysScroll.addView(keysRow);
        panel.addView(keysScroll, new LinearLayout.LayoutParams(-1, dp(activity, 44)));

        code.addTextChangedListener(new TextWatcher() {
            private int at, added;
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) { }
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {
                at = start;
                added = count;
            }
            @Override public void afterTextChanged(Editable s) {
                if (applying) return;
                autoIndent(s, at, added);
                highlightSoon();
                sendSoon(activity);
            }
        });
    }

    private static TextView chip(Context ctx, String text) {
        TextView t = new TextView(ctx);
        t.setText(text);
        t.setTextSize(13);
        t.setGravity(Gravity.CENTER);
        t.setPadding(dp(ctx, 10), 0, dp(ctx, 10), 0);
        t.setMinHeight(dp(ctx, 28));
        styleChip(t);
        return t;
    }

    private static void styleChip(TextView t) {
        t.setTextColor(C_TEXT);
        if (t.getBackground() instanceof android.graphics.drawable.GradientDrawable) {
            ((android.graphics.drawable.GradientDrawable) t.getBackground()).setColor(C_CHIP);
        } else {
            android.graphics.drawable.GradientDrawable bg = new android.graphics.drawable.GradientDrawable();
            bg.setColor(C_CHIP);
            bg.setCornerRadius(dp(t.getContext(), 6));
            t.setBackground(bg);
        }
    }

    private static void type(String text) {
        int a = Math.max(0, code.getSelectionStart()), b = Math.max(0, code.getSelectionEnd());
        code.getText().replace(Math.min(a, b), Math.max(a, b), text);
        code.requestFocus();
    }

    /** A new line starts at the previous one's indent, one deeper after a line that opens a block. */
    private static void autoIndent(Editable s, int at, int added) {
        if (added != 1 || at < 0 || at >= s.length() || s.charAt(at) != '\n') return;
        int lineStart = at;
        while (lineStart > 0 && s.charAt(lineStart - 1) != '\n') lineStart--;
        int ws = lineStart;
        while (ws < at && (s.charAt(ws) == ' ' || s.charAt(ws) == '\t')) ws++;
        String line = s.subSequence(ws, at).toString().replaceAll("--.*$", "").trim();
        String indent = s.subSequence(lineStart, ws).toString();
        if (line.matches(".*\\b(then|do|else|repeat)$") || line.matches(".*\\bfunction\\b.*\\)$") || line.endsWith("{")
                || line.endsWith("("))
            indent += "\t";
        if (!indent.isEmpty()) {
            applying = true;
            s.insert(at + 1, indent);
            applying = false;
        }
    }

    private static Runnable highlight;

    private static void highlightSoon() {
        if (highlight != null) ui.removeCallbacks(highlight);
        highlight = ScriptEditor::highlight;
        ui.postDelayed(highlight, 120);
    }

    private static void highlight() {
        Editable s = code.getText();
        for (ForegroundColorSpan span : s.getSpans(0, s.length(), ForegroundColorSpan.class))
            s.removeSpan(span);
        if (s.length() > 200_000) return;   // too long to colour on every keystroke
        Matcher m = TOKENS.matcher(s);
        while (m.find()) {
            String t = m.group();
            int color = t.startsWith("--") ? C_COMMENT
                    : t.startsWith("\"") || t.startsWith("'") || t.startsWith("`") || t.startsWith("[") ? C_STRING
                    : Character.isDigit(t.charAt(0)) ? C_NUMBER
                    : Character.isUpperCase(t.charAt(0)) || t.matches("game|workspace|script|plugin|self|task|math|string|table|print|warn|error|pcall|require|tostring|tonumber|pairs|ipairs") ? C_GLOBAL
                    : C_KEY;
            s.setSpan(new ForegroundColorSpan(color), m.start(), m.end(), Spannable.SPAN_EXCLUSIVE_EXCLUSIVE);
        }
    }

    // ---- sync with Studio --------------------------------------------------------------------------------

    private static void sendSoon(MainActivity activity) {
        if (send != null) ui.removeCallbacks(send);
        send = () -> flush(activity);
        ui.postDelayed(send, 300);
    }

    /** Sends the edit made since the last one (if any). */
    private static void flush(MainActivity activity) {
        if (send != null) ui.removeCallbacks(send);
        send = null;
        if (docId == null || code == null) return;
        String now = code.getText().toString();
        if (now.equals(base)) return;
        JSONObject e = new JSONObject();
        try {
            e.put("id", docId).put("seq", ++seq).put("base", base).put("source", now);
        } catch (JSONException ignored) {
            return;
        }
        sentSeq = seq;
        base = now;   // what the script will be once it is taken
        status.setText("Saving…");
        File tmp = XServerService.tmpDir(activity);
        byte[] bytes = e.toString().getBytes(StandardCharsets.UTF_8);
        io.execute(() -> {
            try {
                File part = new File(tmp, EDIT + ".part");
                Files.write(part.toPath(), bytes);
                if (!part.renameTo(new File(tmp, EDIT)))
                    part.delete();
            } catch (IOException ignored) {
            }
        });
    }

    private static void readDoc(MainActivity activity) {
        File f = new File(XServerService.tmpDir(activity), DOC);
        long modified = f.lastModified();
        if (modified == 0 || modified == docModified) return;
        docModified = modified;
        io.execute(() -> {
            JSONObject doc;
            try {
                doc = new JSONObject(new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8));
            } catch (IOException | JSONException e) {
                return;
            }
            ui.post(() -> takeDoc(doc));
        });
    }

    private static void takeDoc(JSONObject doc) {
        if (code == null) return;
        String id = doc.isNull("id") ? null : doc.optString("id", null);
        String source = doc.isNull("source") ? null : doc.optString("source", null);
        if (id == null || source == null) {
            docId = null;
            base = "";
            replaceText("");
            title.setText("No script open");
            status.setText("");
            return;
        }
        long ack = doc.optLong("ack");
        if (ack == 0 && sentSeq > 0 && id.equals(docId)) seq = sentSeq = 0;   // Studio restarted
        if (ack > seq) seq = sentSeq = ack;   // the app restarted, the plugin did not
        int people = doc.optInt("people");
        title.setText(doc.optString("path", doc.optString("name")));
        if (!id.equals(docId)) {
            // Another script: its text as it is.
            docId = id;
            base = source;
            replaceText(source);
            highlight();
        } else if (ack < sentSeq) {
            return;   // from before the last edit was taken: showing it would undo that edit
        } else if (!source.equals(base)) {
            // Someone else's edit (Team Create): made to the text here too, keeping what is still being typed.
            String now = code.getText().toString();
            String merged = merge(now, base, source);
            base = source;
            replaceText(merged != null ? merged : source);
            highlightSoon();
        }
        status.setText(send != null ? "Saving…" : people > 1 ? "Team Create · " + people + " here" : "Saved");
    }

    /** The text replaced, keeping the cursor where it was relative to the text around it. */
    private static void replaceText(String text) {
        Editable s = code.getText();
        String old = s.toString();
        if (old.equals(text)) return;
        int p = 0, n = Math.min(old.length(), text.length());
        while (p < n && old.charAt(p) == text.charAt(p)) p++;
        int q = 0;
        while (q < old.length() - p && q < text.length() - p
                && old.charAt(old.length() - 1 - q) == text.charAt(text.length() - 1 - q)) q++;
        int cursor = code.getSelectionStart();
        applying = true;
        s.replace(p, old.length() - q, text.substring(p, text.length() - q));
        applying = false;
        if (cursor >= old.length() - q) cursor += text.length() - old.length();
        else if (cursor > p) cursor = text.length() - q;
        code.setSelection(Math.max(0, Math.min(cursor, s.length())));
    }

    /** Text with the change base -> next (one replaced stretch) made to it, where that stretch still is. */
    static String merge(String text, String base, String next) {
        if (text.equals(base)) return next;
        int nb = base.length(), nn = next.length(), p = 0, s = 0;
        while (p < nb && p < nn && base.charAt(p) == next.charAt(p)) p++;
        while (s < nb - p && s < nn - p && base.charAt(nb - 1 - s) == next.charAt(nn - 1 - s)) s++;
        String cut = base.substring(p, nb - s), put = next.substring(p, nn - s);
        String before = base.substring(Math.max(0, p - 40), p), after = base.substring(nb - s, Math.min(nb, nb - s + 40));
        int at = text.indexOf(before + cut + after);
        if (at < 0) return null;
        at += before.length();
        return text.substring(0, at) + put + text.substring(at + cut.length());
    }

    /** Monospaced code with line numbers in a gutter, scrolled both ways (lines are not wrapped). */
    private static final class CodeView extends EditText {
        private final Paint numbers = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final int gutter;

        CodeView(Context ctx) {
            super(ctx);
            setTypeface(Typeface.MONOSPACE);
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
            setTextColor(C_TEXT);
            setBackgroundColor(C_BG);
            setGravity(Gravity.TOP | Gravity.START);
            setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE
                    | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS | InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD);
            // Must be set AFTER setInputType(...MULTI_LINE), which resets horizontallyScrolling to false.
            setHorizontallyScrolling(true);
            setHorizontalScrollBarEnabled(true);
            setImeOptions(EditorInfo.IME_FLAG_NO_EXTRACT_UI | EditorInfo.IME_FLAG_NO_FULLSCREEN);
            setHighlightColor(C_SELECTION);
            numbers.setTypeface(Typeface.MONOSPACE);
            numbers.setTextSize(getTextSize() * 0.9f);
            numbers.setColor(C_DIM);
            numbers.setTextAlign(Paint.Align.RIGHT);
            gutter = Math.round(numbers.measureText("00000")) + dp(ctx, 8);
            setPadding(gutter + dp(ctx, 6), dp(ctx, 6), dp(ctx, 12), dp(ctx, 6));
        }

        @Override
        protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            Layout layout = getLayout();
            if (layout == null) return;
            int top = getScrollY(), bottom = top + getHeight();
            int first = layout.getLineForVertical(Math.max(0, top - getExtendedPaddingTop()));
            int last = layout.getLineForVertical(Math.max(0, bottom - getExtendedPaddingTop()));
            float x = getScrollX() + gutter - dp(getContext(), 4);
            for (int line = first; line <= last; line++)   // lines are not wrapped: one per line of code
                canvas.drawText(String.valueOf(line + 1), x, layout.getLineBaseline(line) + getExtendedPaddingTop(), numbers);
        }
    }
}

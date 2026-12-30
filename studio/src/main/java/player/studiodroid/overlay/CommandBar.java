package player.studiodroid.overlay;

import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.graphics.drawable.BitmapDrawable;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.LayerDrawable;
import android.graphics.drawable.StateListDrawable;
import android.os.Handler;
import android.os.Looper;
import android.text.Editable;
import android.text.InputType;
import android.text.Layout;
import android.text.Spanned;
import android.text.TextWatcher;
import android.text.style.TabStopSpan;
import android.util.Log;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import com.termux.x11.LorieView;
import com.termux.x11.MainActivity;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import player.studiodroid.places.FilePickerActivity;
import player.studiodroid.ui.StudioMenu;
import player.studiodroid.ui.StudioTheme;

/**
 * Studio's Command Bar for the mobile layout: a small code editor along the bottom with line numbers, the current line
 * lit, Luau colours, and Studio's tools in its top right corner (save, history, import, Run).
 * - One line tall until the text has more; it then grows upwards over the view, up to MAX_LINES, and scrolls.
 * - Runs Luau inside Studio through fill.py's /cmdbar and the touch plugin; output goes to Studio's Output panel.
 * - A keyboard's Enter runs and Shift+Enter adds a line; the on-screen keyboard's Enter adds a line (Run runs).
 *   Ctrl+` shows/focuses it, Up/Down goes through the history, Tab indents, Esc leaves.
 */
public final class CommandBar {
    private static final String TAG = "StudioDroid";
    private static final String PREFS = "studiodroid_cmdbar";
    private static final String KEY_HISTORY = "history";
    private static final int MAX_HISTORY = 30;
    private static final String KEY_SAVED = "saved";
    /** fill.py's /cmdbar takes no more than this (UTF-8 bytes). */
    public static final int MAX_BYTES = 256 * 1024;
    /** Longer commands (a big imported script) run, but are not kept in the history or saved. */
    private static final int MAX_KEPT_CHARS = 32 * 1024;
    private static final int MAX_LINES = 8, MAX_LINES_LOW = 4;
    static final int BAR_DP = 36;

    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final ExecutorService RUNNER = Executors.newSingleThreadExecutor();

    private static boolean open;
    private static boolean running;
    private static FrameLayout container;
    private static CodeField input;
    private static LinearLayout tools;
    private static ImageView saveBtn, historyBtn, importBtn;
    private static TextView runBtn;
    /** What was typed, kept while the bar's views are rebuilt (a turn, a theme change). */
    private static String keptText = "";
    private static final List<String> saved = new ArrayList<>();
    private static final List<String> history = new ArrayList<>();
    private static boolean historyLoaded;
    private static int historyIndex = -1;
    private static String draft = "";
    private static Runnable onLayoutChanged;

    private CommandBar() {}

    static boolean isOpen() {
        return open;
    }

    static boolean hasFocus() {
        return input != null && input.isFocused();
    }

    /** The room kept for the bar below the viewport: one line. Further lines are drawn over the view instead, as every
     *  new height would resize Studio's whole screen. */
    static int heightPx(Context ctx) {
        if (!open || container == null || container.getVisibility() != View.VISIBLE) return 0;
        return dp(ctx, BAR_DP);
    }

    /** Its top edge in the overlay (it grows upwards with its lines), or FALLBACK while it isn't up. */
    static int top(int fallback) {
        return open && container != null && container.getVisibility() == View.VISIBLE && container.getHeight() > 0
                ? container.getTop() : fallback;
    }

    private static float textPx, charPx;   // as Output is drawn on screen now (0: not up yet, its usual size)

    /** The code in the same size as Output's text right above it: PX high and CHAR wide on screen, 0 for the usual. */
    static void matchOutput(float px, float charWidth) {
        if (Math.abs(px - textPx) < 0.1f && Math.abs(charWidth - charPx) < 0.02f) return;
        textPx = px;
        charPx = charWidth;
        if (input != null) input.fitText();
    }

    static void setLayoutCallback(Runnable cb) {
        onLayoutChanged = cb;
    }

    static View attach(MainActivity activity, FrameLayout root) {
        loadHistory(activity);
        if (container != null) detachViews();

        container = new FrameLayout(activity);
        container.setVisibility(open ? View.VISIBLE : View.GONE);
        container.setClickable(true);

        input = new CodeField(activity);
        input.setHint("Run a command");
        input.setContentDescription("Command Bar");
        input.setText(keptText);
        input.setOnFocusChangeListener((v, hasFocus) -> {
            v.invalidate();
            if (!hasFocus) hideIme(activity);
        });
        input.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {}
            @Override public void afterTextChanged(Editable s) {
                input.fitGutter();
                recolour();
                updateButtons(activity);
            }
        });
        input.setOnKeyListener((v, keyCode, event) -> handleInputKey(activity, keyCode, event));
        container.addView(input, new FrameLayout.LayoutParams(-1, -2));

        tools = new LinearLayout(activity);
        tools.setOrientation(LinearLayout.HORIZONTAL);
        tools.setGravity(Gravity.CENTER_VERTICAL);
        saveBtn = toolButton(activity, "Save command", v -> toggleSaved(activity, v));
        historyBtn = toolButton(activity, "Command history", v -> showHistoryMenu(activity, v));
        importBtn = toolButton(activity, "Import script", v -> importScript(activity));
        runBtn = new TextView(activity);
        runBtn.setText("Run");
        runBtn.setTextSize(14);
        runBtn.setTypeface(MobileOverlay.uiFont(activity));
        runBtn.setGravity(Gravity.CENTER);
        runBtn.setPadding(dp(activity, 9), 0, dp(activity, 11), 0);
        runBtn.setCompoundDrawablePadding(dp(activity, 4));
        runBtn.setContentDescription("Run command");
        runBtn.setOnClickListener(v -> executeCurrent(activity));
        LinearLayout.LayoutParams run = new LinearLayout.LayoutParams(-2, dp(activity, 26));
        run.setMargins(dp(activity, 6), 0, dp(activity, 3), 0);
        tools.addView(runBtn, run);
        FrameLayout.LayoutParams corner = new FrameLayout.LayoutParams(-2, dp(activity, BAR_DP - 3),
                Gravity.TOP | Gravity.END);
        corner.topMargin = dp(activity, 2);
        corner.rightMargin = dp(activity, 3);
        container.addView(tools, corner);

        root.addView(container, new FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM));
        container.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> {
            if (t != ot || b != ob) MAIN.post(() -> MobileOverlay.commandBarMoved(activity));
        });
        applyTheme(activity);
        // The code ends where the tools begin, so no line runs underneath them.
        tools.measure(View.MeasureSpec.UNSPECIFIED, View.MeasureSpec.UNSPECIFIED);
        input.toolsWidth = tools.getMeasuredWidth() + dp(activity, 8);
        input.fitGutter();
        return container;
    }

    static void detach() {
        detachViews();
        onLayoutChanged = null;
    }

    private static void detachViews() {
        MAIN.removeCallbacks(RECOLOUR);
        if (input != null) keptText = input.getText().toString();
        if (container != null && container.getParent() instanceof ViewGroup)
            ((ViewGroup) container.getParent()).removeView(container);
        container = null;
        input = null;
        tools = null;
        saveBtn = historyBtn = importBtn = null;
        runBtn = null;
    }

    /** The ribbon's Cmd Bar button: shows or hides the bar. */
    static void showOrHide(MainActivity activity) {
        if (open) close(activity);
        else open(activity, true);
    }

    /** Ctrl+`: also brings the keyboard back to a bar already open. */
    static void toggle(MainActivity activity, boolean focus) {
        if (open) {
            if (focus && input != null && !input.isFocused()) {
                focusInput(activity);
            } else {
                close(activity);
            }
        } else {
            open(activity, focus);
        }
    }

    static void open(MainActivity activity, boolean focus) {
        open = true;
        if (container != null) {
            container.setVisibility(View.VISIBLE);
            container.bringToFront();
        }
        if (onLayoutChanged != null) onLayoutChanged.run();
        if (focus) focusInput(activity);
    }

    static void close(MainActivity activity) {
        open = false;
        if (input != null) input.clearFocus();
        hideIme(activity);
        if (container != null) container.setVisibility(View.GONE);
        LorieView lv = activity != null ? activity.getLorieView() : null;
        if (lv != null) lv.requestFocus();
        if (onLayoutChanged != null) onLayoutChanged.run();
    }

    /** Positions the Command Bar above the bottom tools bar and/or soft keyboard, and between the side rails (RAIL_PX). */
    static void updatePosition(MainActivity activity, int bottomBarPx, int imeHeightPx, int railPx, boolean visible) {
        if (container == null) return;
        boolean show = open && visible;
        container.setVisibility(show ? View.VISIBLE : View.GONE);
        if (!show) return;
        FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) container.getLayoutParams();
        int margin = imeHeightPx > 0 ? imeHeightPx : bottomBarPx;
        if (lp.bottomMargin != margin || lp.leftMargin != railPx || lp.rightMargin != railPx) {
            lp.bottomMargin = margin;
            lp.leftMargin = lp.rightMargin = railPx;
            container.setLayoutParams(lp);
        }
        container.bringToFront();
    }

    static void applyTheme(Context ctx) {
        if (container == null || input == null) return;
        boolean dark = StudioTheme.dark(ctx);
        // Studio's own panel colours (body, divider, button), as Output right above it: read off its picture.
        LayerDrawable edge = new LayerDrawable(new android.graphics.drawable.Drawable[] {
                new ColorDrawable(dark ? 0xFF282A32 : MobileOverlay.C_BORDER), new ColorDrawable(dark ? 0xFF191A1F : 0xFFFFFFFF)});
        edge.setLayerInset(1, 0, dp(ctx, 1), 0, 0);
        container.setBackground(edge);
        input.setColors(dark);
        recolour();

        int icon = MobileOverlay.C_TEXT, pressed = dark ? 0xFF4A4D5A : 0xFFDBDBDB;
        historyBtn.setImageBitmap(toolIcon(ctx, "history", icon, false));
        importBtn.setImageBitmap(toolIcon(ctx, "import", icon, false));
        runBtn.setTextColor(icon);
        runBtn.setBackground(pressable(dark ? 0xFF353741 : 0xFFE5E5E5, pressed, dp(ctx, 2)));
        runBtn.setCompoundDrawablesWithIntrinsicBounds(new BitmapDrawable(ctx.getResources(),
                toolIcon(ctx, "run", icon, false)), null, null, null);
        for (View b : new View[] {saveBtn, historyBtn, importBtn})
            b.setBackground(pressable(0, pressed, dp(ctx, 2)));
        updateButtons(ctx);
    }

    private static void updateButtons(Context ctx) {
        if (runBtn == null || input == null) return;
        String code = input.getText().toString().trim();
        runBtn.setAlpha(!code.isEmpty() && !running ? 1f : 0.5f);
        boolean kept = saved.contains(code);
        String look = kept + "/" + StudioTheme.dark(ctx);
        if (!look.equals(saveBtn.getTag())) {
            saveBtn.setTag(look);
            saveBtn.setImageBitmap(toolIcon(ctx, "save", kept ? MobileOverlay.C_TAB_TOPBAR
                    : MobileOverlay.C_TEXT, kept));
            saveBtn.setContentDescription(kept ? "Remove saved command" : "Save command");
        }
    }

    private static final Runnable RECOLOUR = () -> {
        if (input == null) return;
        input.setTabs();
        LuauColors.apply(input.getText(), input.dark);
    };

    /** Coalesced: a paste or a fast typist gets one pass, right after the text settles. */
    private static void recolour() {
        MAIN.removeCallbacks(RECOLOUR);
        MAIN.postDelayed(RECOLOUR, 30);
    }

    /** Handles global hardware keyboard shortcuts (Ctrl+` toggles/focuses Command Bar). */
    static boolean handleGlobalKey(MainActivity activity, KeyEvent event) {
        if (event == null || event.getAction() != KeyEvent.ACTION_DOWN) return false;
        if (event.getKeyCode() == KeyEvent.KEYCODE_GRAVE && event.isCtrlPressed() && !event.isAltPressed()) {
            toggle(activity, true);
            return true;
        }
        return false;
    }

    private static boolean handleInputKey(MainActivity activity, int keyCode, KeyEvent event) {
        if (event.getAction() != KeyEvent.ACTION_DOWN) return false;
        if (keyCode == KeyEvent.KEYCODE_ENTER || keyCode == KeyEvent.KEYCODE_NUMPAD_ENTER) {
            if ((event.getFlags() & KeyEvent.FLAG_SOFT_KEYBOARD) != 0) return false;   // (adds a line: Run runs)
            if (event.isShiftPressed()) {
                insertAtCursor("\n");
                return true;
            }
            executeCurrent(activity);
            return true;
        }
        if (keyCode == KeyEvent.KEYCODE_TAB && !event.isCtrlPressed() && !event.isAltPressed()) {
            insertAtCursor("  ");
            return true;
        }
        if (keyCode == KeyEvent.KEYCODE_ESCAPE) {
            if (input != null && input.getText().length() == 0) {
                close(activity);
            } else if (input != null) {
                input.clearFocus();
                LorieView lv = activity.getLorieView();
                if (lv != null) lv.requestFocus();
            }
            return true;
        }
        if (keyCode == KeyEvent.KEYCODE_DPAD_UP && !event.isShiftPressed() && cursorOnFirstLine()) {
            navigateHistory(1);
            return true;
        }
        if (keyCode == KeyEvent.KEYCODE_DPAD_DOWN && !event.isShiftPressed() && cursorOnLastLine()) {
            navigateHistory(-1);
            return true;
        }
        return false;
    }

    private static void insertAtCursor(String s) {
        if (input == null) return;
        int start = Math.max(0, input.getSelectionStart());
        int end = Math.max(0, input.getSelectionEnd());
        if (start > end) { int t = start; start = end; end = t; }
        input.getText().replace(start, end, s);
    }

    private static boolean cursorOnFirstLine() {
        if (input == null) return true;
        int pos = Math.max(0, input.getSelectionStart());
        String text = input.getText().toString();
        int nl = text.indexOf('\n');
        return nl < 0 || pos <= nl;
    }

    private static boolean cursorOnLastLine() {
        if (input == null) return true;
        int pos = Math.max(0, input.getSelectionEnd());
        String text = input.getText().toString();
        int nl = text.lastIndexOf('\n');
        return nl < 0 || pos > nl;
    }

    /** dir = +1 goes older in history, -1 goes newer back toward the current draft. */
    private static void navigateHistory(int dir) {
        if (input == null || history.isEmpty()) return;
        if (dir > 0) {
            if (historyIndex == -1) draft = input.getText().toString();
            if (historyIndex + 1 < history.size()) {
                historyIndex++;
                setInputText(history.get(historyIndex));
            }
        } else {
            if (historyIndex > 0) {
                historyIndex--;
                setInputText(history.get(historyIndex));
            } else if (historyIndex == 0) {
                historyIndex = -1;
                setInputText(draft);
            }
        }
    }

    private static void setInputText(String s) {
        if (input == null) return;
        input.setText(s);
        input.setSelection(s.length());
    }

    private static void focusInput(MainActivity activity) {
        if (input == null) return;
        input.requestFocus();
        input.setSelection(input.getText().length());
        if (!activity.isExternalKeyboardConnected()) {
            MAIN.post(() -> {
                if (input != null && input.isFocused()) {
                    InputMethodManager imm = (InputMethodManager) activity.getSystemService(Context.INPUT_METHOD_SERVICE);
                    if (imm != null) imm.showSoftInput(input, InputMethodManager.SHOW_IMPLICIT);
                }
            });
        }
    }

    private static void hideIme(MainActivity activity) {
        if (activity == null || input == null) return;
        InputMethodManager imm = (InputMethodManager) activity.getSystemService(Context.INPUT_METHOD_SERVICE);
        if (imm != null) imm.hideSoftInputFromWindow(input.getWindowToken(), 0);
    }

    private static StudioMenu.Colors menuColors(Context ctx) {
        boolean dark = StudioTheme.dark(ctx);
        StudioMenu.Colors c = new StudioMenu.Colors();
        c.panel = MobileOverlay.C_MAIN;
        c.edge = dark ? 0xFF454545 : MobileOverlay.C_BORDER;
        c.text = MobileOverlay.C_TEXT;
        c.dim = MobileOverlay.C_TAB_TEXT;
        c.press = dark ? 0xFF404040 : 0xFFDBDBDB;
        c.track = dark ? 0xFF1C1C1C : 0xFFE5E5E5;
        c.picked = MobileOverlay.C_TAB_TOPBAR;
        return c;
    }

    private static void showHistoryMenu(MainActivity activity, View anchor) {
        loadHistory(activity);
        StudioMenu menu = new StudioMenu(activity, menuColors(activity));
        if (!saved.isEmpty()) {
            menu.caption("Saved");
            for (String cmd : saved) commandItem(activity, menu, cmd);
            menu.caption("Recent");
        }
        if (history.isEmpty()) {
            menu.item("No recent commands", null, () -> {});
        } else {
            int limit = Math.min(history.size(), 15);
            for (int i = 0; i < limit; i++) {
                commandItem(activity, menu, history.get(i));
            }
            menu.separator().item("Clear History", null, () -> {
                history.clear();
                historyIndex = -1;
                saveHistory(activity);
            });
        }
        menu.show(anchor);
    }

    private static void commandItem(MainActivity activity, StudioMenu menu, String cmd) {
        String label = cmd.substring(0, Math.min(cmd.length(), 200)).replaceAll("\\s+", " ").trim();
        if (label.length() > 54) label = label.substring(0, 51) + "…";
        menu.item(label, null, () -> {
            historyIndex = -1;
            setInputText(cmd);
            focusInput(activity);
        });
    }

    /** The bookmark: saves what is typed, or takes it out again. With nothing typed, the saved commands. */
    private static void toggleSaved(MainActivity activity, View anchor) {
        if (input == null) return;
        String code = input.getText().toString().trim();
        if (code.isEmpty()) {
            showHistoryMenu(activity, anchor);
            return;
        }
        if (saved.remove(code)) {
            Toast.makeText(activity, "Removed from saved commands", Toast.LENGTH_SHORT).show();
        } else if (code.length() > MAX_KEPT_CHARS) {
            Toast.makeText(activity, "Too long to save", Toast.LENGTH_SHORT).show();
        } else {
            saved.add(0, code);
            Toast.makeText(activity, "Command saved. Find it under history.", Toast.LENGTH_SHORT).show();
        }
        saveHistory(activity);
        updateButtons(activity);
    }

    private static void importScript(MainActivity activity) {
        activity.startActivity(new Intent(activity, FilePickerActivity.class)
                .putExtra(FilePickerActivity.EXTRA_ACTION, "importcommand")
                .putExtra(FilePickerActivity.EXTRA_FROM_PLACE, true));
    }

    /** A picked script's text, put in at the cursor (over the selection), like File > Import into Script. UI thread. */
    public static void importText(String text) {
        if (input == null) {   // (the bar is being rebuilt: attach() shows it)
            keptText = keptText.isEmpty() ? text : keptText + "\n" + text;
            return;
        }
        historyIndex = -1;
        insertAtCursor(text);
        input.requestFocus();
    }

    private static void executeCurrent(MainActivity activity) {
        if (input == null || running) return;
        String code = input.getText().toString().trim();
        if (code.isEmpty()) return;
        if (code.getBytes(StandardCharsets.UTF_8).length > MAX_BYTES) {
            Toast.makeText(activity, "Too long to run here (256 KB at most)", Toast.LENGTH_LONG).show();
            return;
        }

        recordHistory(activity, code);
        historyIndex = -1;
        draft = "";
        input.setText("");
        running = true;
        updateButtons(activity);

        RUNNER.execute(() -> {
            JSONObject res = postCommand(code);
            MAIN.post(() -> {
                running = false;
                if (activity.isDestroyed()) return;
                boolean failed = res == null || !res.optBoolean("ok", true);
                if (failed && input != null && input.length() == 0) setInputText(code);   // back, to be corrected
                updateButtons(activity);
                if (failed) {
                    String err = res == null ? "Couldn't reach Studio" : res.optString("error", "Command failed");
                    Toast.makeText(activity, err, Toast.LENGTH_SHORT).show();
                }
            });
        });
    }

    private static JSONObject postCommand(String code) {
        byte[] body = code.getBytes(StandardCharsets.UTF_8);
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) new URL("http://127.0.0.1:8791/cmdbar").openConnection();
            c.setConnectTimeout(1500);
            c.setReadTimeout(6500);
            c.setDoOutput(true);
            c.setRequestMethod("POST");
            c.setRequestProperty("Content-Type", "text/plain; charset=utf-8");
            c.setFixedLengthStreamingMode(body.length);
            try (OutputStream out = c.getOutputStream()) {
                out.write(body);
            }
            int status = c.getResponseCode();
            InputStream in = status >= 400 ? c.getErrorStream() : c.getInputStream();
            if (in == null) return null;
            ByteArrayOutputStream buf = new ByteArrayOutputStream();
            byte[] tmp = new byte[4096];
            int n;
            while ((n = in.read(tmp)) >= 0) buf.write(tmp, 0, n);
            String text = buf.toString("UTF-8").trim();
            return text.isEmpty() ? null : new JSONObject(text);
        } catch (IOException | JSONException e) {
            Log.w(TAG, "cmdbar request failed", e);
            return null;
        } finally {
            if (c != null) c.disconnect();
        }
    }

    private static void loadHistory(Context ctx) {
        if (historyLoaded) return;
        historyLoaded = true;
        SharedPreferences prefs = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        readList(prefs.getString(KEY_HISTORY, null), history, MAX_HISTORY);
        readList(prefs.getString(KEY_SAVED, null), saved, Integer.MAX_VALUE);
    }

    private static void readList(String raw, List<String> into, int max) {
        into.clear();
        if (raw == null || raw.isEmpty()) return;
        try {
            JSONArray arr = new JSONArray(raw);
            for (int i = 0; i < arr.length() && into.size() < max; i++) {
                String s = arr.optString(i, "");
                if (!s.isEmpty()) into.add(s);
            }
        } catch (JSONException ignored) {}
    }

    private static void recordHistory(Context ctx, String code) {
        if (code.length() > MAX_KEPT_CHARS) return;
        loadHistory(ctx);
        history.remove(code);
        history.add(0, code);
        while (history.size() > MAX_HISTORY) history.remove(history.size() - 1);
        saveHistory(ctx);
    }

    private static void saveHistory(Context ctx) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putString(KEY_HISTORY, new JSONArray(history).toString())
                .putString(KEY_SAVED, new JSONArray(saved).toString()).apply();
    }

    private static ImageView toolButton(Context ctx, String desc, View.OnClickListener onClick) {
        ImageView b = new ImageView(ctx);
        b.setScaleType(ImageView.ScaleType.CENTER);
        b.setContentDescription(desc);
        b.setOnClickListener(onClick);
        tools.addView(b, new LinearLayout.LayoutParams(dp(ctx, 33), dp(ctx, 28)));
        return b;
    }

    private static StateListDrawable pressable(int color, int pressed, int radius) {
        StateListDrawable d = new StateListDrawable();
        GradientDrawable down = new GradientDrawable(), up = new GradientDrawable();
        down.setColor(pressed);
        down.setCornerRadius(radius);
        up.setColor(color);
        up.setCornerRadius(radius);
        d.addState(new int[] {android.R.attr.state_pressed}, down);
        d.addState(new int[0], up);
        return d;
    }

    /** The tools' line icons: "save" (a bookmark), "history" (a clock turning back), "import" (an arrow into a tray)
     *  and "run" (a play triangle). */
    private static Bitmap toolIcon(Context ctx, String kind, int color, boolean filled) {
        float u = ctx.getResources().getDisplayMetrics().density * ("run".equals(kind) ? 12 : 18) / 24f;   // drawn on a 24 grid
        int size = Math.round(24 * u);
        Bitmap bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(bmp);
        c.scale(u, u);
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        p.setColor(color);
        p.setStyle(Paint.Style.STROKE);
        p.setStrokeWidth(1.8f);
        p.setStrokeCap(Paint.Cap.ROUND);
        p.setStrokeJoin(Paint.Join.ROUND);
        Path path = new Path();
        switch (kind) {
            case "save":
                path.moveTo(6, 3); path.lineTo(18, 3); path.lineTo(18, 21); path.lineTo(12, 16); path.lineTo(6, 21);
                path.close();
                if (filled) p.setStyle(Paint.Style.FILL_AND_STROKE);
                break;
            case "history":
                path.addArc(new RectF(3, 3, 21, 21), 200, 320);
                path.moveTo(3, 4); path.lineTo(3, 9); path.lineTo(8, 9);
                path.moveTo(12, 7.5f); path.lineTo(12, 12.5f); path.lineTo(15.5f, 14.5f);
                break;
            case "import":
                path.moveTo(12, 3); path.lineTo(12, 15);
                path.moveTo(7, 10.5f); path.lineTo(12, 15.5f); path.lineTo(17, 10.5f);
                path.moveTo(3, 16); path.lineTo(3, 21); path.lineTo(21, 21); path.lineTo(21, 16);
                break;
            default:
                path.moveTo(5, 3); path.lineTo(21, 12); path.lineTo(5, 21); path.close();
                p.setStyle(Paint.Style.FILL_AND_STROKE);
        }
        c.drawPath(path, p);
        return bmp;
    }

    /** The code itself: line numbers down the left and the current line lit, both drawn behind the text. Lines do not
     *  wrap (they scroll sideways, as in Studio), so a line on screen is always a line of the script. */
    private static final class CodeField extends EditText {
        private final Paint fill = new Paint();
        private final Paint number = new Paint(Paint.ANTI_ALIAS_FLAG);
        private int lineColor, numberColor, currentColor;
        private int gutter;
        int toolsWidth;
        boolean dark;

        CodeField(Context ctx) {
            super(ctx);
            getPaint().setSubpixelText(true);   // (whole-pixel characters can't be as wide as Output's enlarged ones)
            number.setSubpixelText(true);
            setGravity(Gravity.TOP | Gravity.START);
            setBackground(null);
            setIncludeFontPadding(false);
            setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE
                    | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
            setTypeface(MobileOverlay.codeFont(ctx));
            setImeOptions(EditorInfo.IME_FLAG_NO_ENTER_ACTION | EditorInfo.IME_FLAG_NO_EXTRACT_UI
                    | EditorInfo.IME_FLAG_NO_FULLSCREEN);
            setHorizontallyScrolling(true);
            setMinHeight(dp(ctx, BAR_DP));
            setMaxLines(ctx.getResources().getConfiguration().screenHeightDp < 500 ? MAX_LINES_LOW : MAX_LINES);
            number.setTypeface(MobileOverlay.codeFont(ctx));
            number.setTextAlign(Paint.Align.RIGHT);
            fitText();
        }

        /** Output's text size and character width (matchOutput). */
        void fitText() {
            float px = textPx > 0 ? textPx : MobileOverlay.OUTPUT_DP * getResources().getDisplayMetrics().density;
            setTextSize(TypedValue.COMPLEX_UNIT_PX, px);
            number.setTextSize(px);
            setLetterSpacing(charPx > 0 ? (charPx - number.measureText("0")) / px : 0);
            Editable text = getText();
            if (text != null) {
                for (TabStopSpan span : text.getSpans(0, text.length(), TabStopSpan.class)) text.removeSpan(span);
                setTabs();
            }
            fitGutter();
        }

        void setColors(boolean dark) {
            this.dark = dark;
            lineColor = dark ? 0xFF282A32 : 0xFFF0F0F0;
            numberColor = dark ? 0xFF7A7A7A : 0xFF8A8A8A;
            currentColor = MobileOverlay.C_TEXT;
            setTextColor(dark ? 0xFFCCCCCC : 0xFF1B1B1B);
            setHintTextColor(dark ? 0xFF7A7A7A : 0xFF8A8A8A);
            invalidate();
        }

        /** Tabs four characters wide, as in Studio (Android's own are 20 px: an imported script lost its indents). */
        void setTabs() {
            Editable text = getText();
            if (text.toString().indexOf('\t') < 0 || text.getSpans(0, text.length(), TabStopSpan.class).length > 0) return;
            int tab = Math.round(getPaint().measureText("0000"));
            for (int i = 1; i <= 16; i++)
                text.setSpan(new TabStopSpan.Standard(tab * i), 0, text.length(), Spanned.SPAN_INCLUSIVE_INCLUSIVE);
        }

        /** The gutter fits the widest line number; one line stands in the middle of the bar. */
        void fitGutter() {
            Context ctx = getContext();
            int digits = Math.max(2, String.valueOf(Math.max(1, getLineCount())).length());
            gutter = Math.round(number.measureText("0") * digits) + dp(ctx, 14);
            int v = Math.max(0, (dp(ctx, BAR_DP) - getLineHeight()) / 2);
            int left = gutter + dp(ctx, 6);
            if (getPaddingLeft() != left || getPaddingRight() != toolsWidth || getPaddingTop() != v)
                setPadding(left, v, toolsWidth, v);
        }

        @Override
        public boolean onTextContextMenuItem(int id) {   // pasted code comes without its page's fonts and colours
            return super.onTextContextMenuItem(id == android.R.id.paste ? android.R.id.pasteAsPlainText : id);
        }

        @Override
        protected void onSelectionChanged(int start, int end) {
            super.onSelectionChanged(start, end);
            invalidate();   // (another line may be the current one)
        }

        @Override
        protected void onDraw(Canvas canvas) {
            Layout layout = getLayout();
            int x = getScrollX(), y = getScrollY();
            if (layout != null) {
                int top = getPaddingTop();
                int current = layout.getLineForOffset(Math.max(0, getSelectionEnd()));
                if (isFocused() && getLineCount() > 1) {   // (one line needs no telling apart)
                    fill.setColor(lineColor);
                    canvas.drawRect(x + gutter, top + layout.getLineTop(current), x + getWidth(),
                            top + layout.getLineBottom(current), fill);
                }
                int last = layout.getLineForVertical(y + getHeight() - top);
                for (int i = layout.getLineForVertical(Math.max(0, y - top)); i <= last; i++) {
                    boolean on = i == current && isFocused();
                    number.setColor(on ? currentColor : numberColor);
                    number.setFakeBoldText(on);
                    canvas.drawText(String.valueOf(i + 1), x + gutter - dp(getContext(), 6),
                            top + layout.getLineBaseline(i), number);
                }
            }
            super.onDraw(canvas);
        }
    }

    /** Crisp '>_' ribbon icon matching Studio's dark/light theme. */
    static Bitmap iconBitmap(Context ctx, int sizePx, boolean dark) {
        Bitmap bmp = Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(bmp);
        Paint stroke = new Paint(Paint.ANTI_ALIAS_FLAG);
        stroke.setStyle(Paint.Style.STROKE);
        stroke.setStrokeWidth(Math.max(1.5f, sizePx * 0.085f));
        stroke.setStrokeCap(Paint.Cap.ROUND);
        stroke.setStrokeJoin(Paint.Join.ROUND);
        int fg = dark ? 0xFFE6E9F0 : 0xFF2B2F38;
        stroke.setColor(fg);
        float pad = sizePx * 0.12f;
        float r = sizePx * 0.14f;
        c.drawRoundRect(new RectF(pad, sizePx * 0.18f, sizePx - pad, sizePx * 0.82f), r, r, stroke);
        float cx = sizePx * 0.30f, cy = sizePx * 0.50f, d = sizePx * 0.12f;
        c.drawLine(cx, cy - d, cx + d, cy, stroke);
        c.drawLine(cx + d, cy, cx, cy + d, stroke);
        stroke.setColor(0xFF335FFF);
        c.drawLine(sizePx * 0.50f, sizePx * 0.60f, sizePx * 0.72f, sizePx * 0.60f, stroke);
        return bmp;
    }

    private static int dp(Context ctx, float dp) {
        return Math.round(dp * ctx.getResources().getDisplayMetrics().density);
    }
}

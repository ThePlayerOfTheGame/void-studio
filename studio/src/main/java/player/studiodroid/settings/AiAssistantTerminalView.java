package player.studiodroid.settings;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Rect;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.util.Log;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewTreeObserver;
import android.view.WindowInsets;
import android.view.inputmethod.InputMethodManager;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import com.termux.terminal.KeyHandler;
import com.termux.terminal.TerminalColors;
import com.termux.terminal.TerminalEmulator;
import com.termux.terminal.TerminalSession;
import com.termux.terminal.TerminalSessionClient;
import com.termux.terminal.TextStyle;
import com.termux.view.TerminalView;
import com.termux.view.TerminalViewClient;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

import player.studiodroid.R;
import player.studiodroid.runtime.RuntimeService;
import player.studiodroid.runtime.Runtime;

/** One assistant on a real terminal (Termux's), with the keys a phone keyboard doesn't have. */
final class AiAssistantTerminalView extends LinearLayout implements TerminalViewClient, TerminalSessionClient {
    /** The terminal itself is dark in both themes: that is what the assistants' colours are made for. */
    static final int BG = 0xff16171a;

    private final Activity activity;
    private final Runnable ended;
    private final AiUi ui;
    private final float dp = getResources().getDisplayMetrics().density;
    private final TerminalView terminal;
    private final TextView ctrlKey;
    private TerminalSession session;
    private boolean ctrl;
    private float textSize;
    private final FrameLayout screen;
    private final GradientDrawable frame;
    private final LinearLayout actions;
    private int background = BG;
    private final ViewTreeObserver.OnGlobalLayoutListener layout = this::keyboardMoved;

    /** LOGIN: only its sign-in. ENDED: it was quit, stopped or removed, or is signed in. */
    AiAssistantTerminalView(Activity activity, AiAssistantCatalog.Assistant a, boolean login, Runnable ended) {
        super(activity);
        this.activity = activity;
        this.ended = ended;
        ui = new AiUi(activity);
        setClickable(true);
        setOrientation(VERTICAL);
        setBackgroundColor(ui.panel);

        TerminalColors.COLOR_SCHEME.mDefaultColors[TextStyle.COLOR_INDEX_BACKGROUND] = BG;
        terminal = new TerminalView(activity, null);
        terminal.setBackgroundColor(BG);
        terminal.setTerminalViewClient(this);
        textSize = AiChat.prefs(activity).getFloat("terminal.text", 12);
        terminal.setTextSize(px(textSize));
        terminal.setTypeface(Typeface.MONOSPACE);
        terminal.setFocusable(true);
        terminal.setFocusableInTouchMode(true);
        terminal.setKeepScreenOn(true);
        // Where the chat has its messages, and the keys where it has its box to write in.
        screen = new FrameLayout(activity);
        frame = ui.round(BG, 14);
        frame.setStroke(Math.max(1, px(1)), ui.line);
        screen.setBackground(frame);
        screen.setPadding(px(8), px(8), px(8), px(6));
        screen.addView(terminal, new FrameLayout.LayoutParams(-1, -1));
        LayoutParams tp = new LayoutParams(-1, 0, 1);
        tp.setMargins(px(10), px(4), px(10), 0);
        addView(screen, tp);

        LinearLayout under = new LinearLayout(activity);
        under.setOrientation(VERTICAL);
        under.setBackground(ui.round(ui.raise, 14));
        under.setPadding(px(4), px(4), px(4), px(4));
        // Only without the keyboard: with it there is little room as it is.
        actions = new LinearLayout(activity);
        if (!login) {
            TextView model = text("Model ▾", 13);
            model.setPadding(px(12), 0, px(12), 0);
            model.setBackground(ui.pressable(Color.TRANSPARENT));
            model.setContentDescription("Choose the model");
            model.setOnClickListener(v -> chooseModel(a));
            actions.addView(model, new LayoutParams(-2, px(40)));
        }
        TextView paste = text("Paste", 13);
        paste.setPadding(px(12), 0, px(12), 0);
        paste.setBackground(ui.pressable(Color.TRANSPARENT));
        paste.setOnClickListener(v -> onPasteTextFromClipboard(session));
        actions.addView(paste, new LayoutParams(-2, px(40)));
        actions.addView(new View(activity), new LayoutParams(0, 1, 1));
        ImageView keyboard = new ImageView(activity);
        keyboard.setImageResource(R.drawable.ic_ai_keyboard);
        keyboard.setImageTintList(ColorStateList.valueOf(ui.text));
        keyboard.setPadding(px(14), px(9), px(14), px(9));
        keyboard.setBackground(ui.pressable(Color.TRANSPARENT));
        keyboard.setContentDescription("Keyboard");
        keyboard.setOnClickListener(v -> showKeyboard());
        actions.addView(keyboard, new LayoutParams(px(50), px(40)));
        under.addView(actions);
        LinearLayout keys = new LinearLayout(activity);
        under.addView(keys);
        key(keys, "Esc", KeyEvent.KEYCODE_ESCAPE);
        key(keys, "Tab", KeyEvent.KEYCODE_TAB);
        ctrlKey = key(keys, "Ctrl", 0);
        ctrlKey.setOnClickListener(v -> setCtrl(!ctrl));
        repeat(key(keys, "←", KeyEvent.KEYCODE_DPAD_LEFT)).setContentDescription("Left");
        repeat(key(keys, "↑", KeyEvent.KEYCODE_DPAD_UP)).setContentDescription("Up");
        repeat(key(keys, "↓", KeyEvent.KEYCODE_DPAD_DOWN)).setContentDescription("Down");
        repeat(key(keys, "→", KeyEvent.KEYCODE_DPAD_RIGHT)).setContentDescription("Right");
        key(keys, "Enter", KeyEvent.KEYCODE_ENTER);
        LayoutParams kp = new LayoutParams(-1, -2);
        kp.setMargins(px(10), px(8), px(10), px(10));
        addView(under, kp);

        // The scripts this build ships, before one of them runs.
        new Thread(() -> {
            try {
                RuntimeService.installAssets(activity.getApplicationContext(), Runtime.rootfs(activity));
            } catch (Exception e) {
                Log.e("StudioDroid", "assistant assets", e);
            }
            post(() -> {
                if (activity.isDestroyed() || !isAttachedToWindow()) return;
                session = login ? AiAssistantSessions.login(activity, a, this) : AiAssistantSessions.open(activity, a, this);
                AiAssistantSessions.shown(session, isShown());
                terminal.attachSession(session);
                terminal.requestFocus();
                terminal.onScreenUpdated();
                matchFrame();
            });
        }).start();
    }

    private boolean over;

    /** Shown (again): the session draws on this view, not on one another screen left behind. */
    @Override
    public void onVisibilityAggregated(boolean visible) {
        super.onVisibilityAggregated(visible);
        if (session != null) AiAssistantSessions.shown(session, visible);
        if (visible && over) {
            over = false;
            post(ended);
            return;
        }
        if (!visible || session == null) return;
        session.updateTerminalSessionClient(this);
        terminal.updateSize();
        terminal.onScreenUpdated();
    }

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        getViewTreeObserver().addOnGlobalLayoutListener(layout);
    }

    @Override
    protected void onDetachedFromWindow() {
        getViewTreeObserver().removeOnGlobalLayoutListener(layout);
        super.onDetachedFromWindow();
    }

    private void keyboardMoved() {
        int want = keyboardShown() ? GONE : VISIBLE;
        if (actions.getVisibility() != want) actions.setVisibility(want);
    }

    private boolean keyboardShown() {
        WindowInsets insets = getRootWindowInsets();
        if (Build.VERSION.SDK_INT >= 30) return insets != null && insets.isVisible(WindowInsets.Type.ime());
        Rect seen = new Rect();
        getWindowVisibleDisplayFrame(seen);
        int all = getRootView().getHeight();
        return all - seen.bottom > all / 6;
    }

    private void showKeyboard() {
        terminal.requestFocus();
        InputMethodManager imm = (InputMethodManager) activity.getSystemService(Context.INPUT_METHOD_SERVICE);
        if (imm != null) imm.showSoftInput(terminal, 0);
    }

    // ---------------------------------------------------------------- the model
    /** The assistant's own list, with the whole height for it. */
    private void chooseModel(AiAssistantCatalog.Assistant a) {
        TerminalSession s = session;
        TerminalEmulator em = s != null ? s.getEmulator() : null;
        if (em == null || !s.isRunning()) return;
        String keys = AiAssistantCatalog.modelKeys(a);
        if (!keys.startsWith("/")) {
            // Another list of its own is open (they say "esc" in the corner): that would take the keys as a search.
            boolean list = false;
            for (int r = 0; r < em.mRows && !list; r++) list = line(em, r).matches("\\s+\\S.*\\s{3,}esc");
            if (list) s.write("\u001b");
            postDelayed(() -> {
                if (s == session && s.isRunning()) s.write(keys);
            }, list ? 250 : 0);
            return;
        }
        // It is a message like any other: not at the end of one that is being written.
        String before = em.getCursorCol() == 0 ? "" : em.getScreen().getSelectedText(0, em.getCursorRow(), em.getCursorCol() - 1, em.getCursorRow());
        if (before != null && !before.replaceAll("[\\s\\p{Punct}│┃▌❯›→]+", "").isEmpty()) {
            Toast.makeText(activity, "Finish what is on the screen first.", Toast.LENGTH_SHORT).show();
            return;
        }
        int had = count(em, keys);   // (Qwen Code's heading mentions it)
        s.write(keys);
        // (Enter in the same moment counts as part of a pasted text.)
        postDelayed(() -> {
            if (s != session || !s.isRunning()) return;
            // Not taken: a question is open (signing in, for example), and Enter would answer it.
            if (count(em, keys) > had) s.write("\r");
            else Toast.makeText(activity, "Finish what is on the screen first.", Toast.LENGTH_SHORT).show();
        }, 500);
    }

    private static int count(TerminalEmulator em, String what) {
        int n = 0;
        for (int r = 0; r < em.mRows; r++) if (line(em, r).contains(what)) n++;
        return n;
    }

    // ---------------------------------------------------------------- the frame
    /** The frame has the colour the assistant fills the screen with, instead of a border round it. */
    private void matchFrame() {
        TerminalEmulator em = session != null ? session.getEmulator() : null;
        if (em == null) return;
        int c = TextStyle.decodeBackColor(em.getScreen().getStyleAt(0, 0));
        if ((c & 0xff000000) != 0xff000000) c = em.mColors.mCurrentColors[c];
        if (c == background) return;
        background = c;
        frame.setColor(c);
        terminal.setBackgroundColor(c);
    }

    private static final Pattern LINK = Pattern.compile("https?://[^\\s\"'<>|│]+");

    /** The link under the finger. Assistants break long ones over several full lines themselves: joined again. */
    private String linkAt(MotionEvent e) {
        TerminalEmulator em = session != null ? session.getEmulator() : null;
        if (em == null) return null;
        int row = terminal.getColumnAndRow(e, true)[1], column = terminal.getColumnAndRow(e, true)[0];
        int first = -em.getScreen().getActiveTranscriptRows(), last = em.mRows - 1;
        if (row < first || row > last) return null;
        int from = row, to = row;
        while (from > first && continues(em, from - 1)) from--;
        while (to < last && continues(em, to)) to++;
        StringBuilder all = new StringBuilder();
        int at = 0;
        for (int r = from; r <= to; r++) {
            String line = line(em, r);
            String text = r == from ? line : line.trim();
            if (r == row) at = all.length() + Math.max(0, column - (r == from ? 0 : indent(line)));
            all.append(text);
        }
        Matcher m = LINK.matcher(all);
        while (m.find())
            if (at >= m.start() && at < m.end()) return m.group().replaceAll("[).,;:]+$", "");
        return null;
    }

    private static String line(TerminalEmulator em, int row) {
        String s = em.getScreen().getSelectedText(0, row, em.mColumns, row);
        return s == null ? "" : s.replaceAll("\\s+$", "");
    }

    private static int indent(String s) {
        int i = 0;
        while (i < s.length() && s.charAt(i) == ' ') i++;
        return i;
    }

    /** ROW runs on into the next: filled to the right edge (give or take a margin), one word on both sides. */
    private static boolean continues(TerminalEmulator em, int row) {
        String here = line(em, row), next = line(em, row + 1).trim();
        return here.length() >= em.mColumns - 4 && !next.isEmpty() && !next.contains("://") && !next.contains(" ");
    }

    private void setCtrl(boolean on) {
        ctrl = on;
        ctrlKey.setBackground(ui.pressable(on ? ui.accent : Color.TRANSPARENT));
        ctrlKey.setTextColor(on ? Color.WHITE : ui.text);
    }

    private TextView key(LinearLayout row, String label, int code) {
        TextView t = text(label, 13);
        t.setBackground(ui.pressable(Color.TRANSPARENT));
        if (code != 0) t.setOnClickListener(v -> {
            if (session == null || session.getEmulator() == null) return;
            if (code == KeyEvent.KEYCODE_ENTER && closeEnded(session)) return;
            terminal.handleKeyCode(code, readControlKey() ? KeyHandler.KEYMOD_CTRL : 0);
        });
        LayoutParams p = new LayoutParams(0, px(40), label.length() > 3 ? 1.4f : 1);
        row.addView(t, p);
        return t;
    }

    /** Again and again while it is held. */
    @SuppressLint("ClickableViewAccessibility")
    private TextView repeat(TextView key) {
        Runnable again = new Runnable() {
            @Override
            public void run() {
                if (!key.isPressed()) return;
                key.performClick();
                key.postDelayed(this, 60);
            }
        };
        key.setOnLongClickListener(v -> {
            again.run();
            return true;
        });
        return key;
    }

    private TextView text(String s, float size) {
        TextView t = new TextView(activity);
        t.setText(s);
        t.setTextSize(size);
        t.setTextColor(ui.text);
        t.setSingleLine(true);
        t.setGravity(Gravity.CENTER);
        t.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        return t;
    }

    private int px(float v) {
        return Math.round(v * dp);
    }

    // ---------------------------------------------------------------- the view's side
    @Override
    public float onScale(float scale) {
        if (scale > 0.9f && scale < 1.1f) return scale;
        textSize = Math.max(7, Math.min(22, textSize + (scale > 1 ? 1 : -1)));
        terminal.setTextSize(px(textSize));
        AiChat.prefs(activity).edit().putFloat("terminal.text", textSize).apply();
        return 1;
    }

    @Override
    public void onSingleTapUp(MotionEvent e) {
        String url = linkAt(e);
        if (url != null) {
            AiAssistantHubView.openUrl(activity, url);
            return;
        }
        // An assistant that takes taps gets this one as a click, on a model in a list for example. The keyboard would
        // halve the screen and move that list: only where one writes, at the cursor.
        TerminalEmulator em = session != null ? session.getEmulator() : null;
        if (em != null && em.isMouseTrackingActive()
                && Math.abs(terminal.getColumnAndRow(e, false)[1] - em.getCursorRow()) > 1) return;
        showKeyboard();
    }

    @Override
    public boolean readControlKey() {
        boolean was = ctrl;
        if (was) setCtrl(false);   // for one key
        return was;
    }

    @Override public boolean shouldBackButtonBeMappedToEscape() { return false; }
    // Suggestions would hold back what is typed until the word is finished.
    @Override public boolean shouldEnforceCharBasedInput() { return true; }
    @Override public boolean shouldUseCtrlSpaceWorkaround() { return false; }
    @Override public boolean isTerminalViewSelected() { return true; }
    @Override public void copyModeChanged(boolean copyMode) {}
    @Override
    public boolean onKeyDown(int keyCode, KeyEvent e, TerminalSession s) {
        return keyCode == KeyEvent.KEYCODE_ENTER && closeEnded(s);
    }

    private boolean closeEnded(TerminalSession s) {
        if (s == null || s.getEmulator() == null || s.isRunning()) return false;
        post(ended);
        return true;
    }

    @Override public boolean onKeyUp(int keyCode, KeyEvent e) { return false; }
    @Override public boolean onLongPress(MotionEvent event) { return false; }
    @Override public boolean readAltKey() { return false; }
    @Override public boolean readShiftKey() { return false; }
    @Override public boolean readFnKey() { return false; }
    @Override
    public boolean onCodePoint(int codePoint, boolean ctrlDown, TerminalSession s) {
        return (codePoint == '\r' || codePoint == '\n') && closeEnded(s);
    }

    @Override public void onEmulatorSet() {}

    // ---------------------------------------------------------------- the session's side
    @Override
    public void onTextChanged(TerminalSession s) {
        terminal.onScreenUpdated();
        matchFrame();
    }

    @Override public void onTitleChanged(TerminalSession s) {}
    
    @Override
    public void onSessionFinished(TerminalSession s) {
        terminal.onScreenUpdated();
        if (s != session) return;
        // After an error of its own it stays, to be read: Enter closes it then.
        if (s.getExitStatus() != 0 && AiAssistantSessions.has(s)) return;
        if (isShown()) ended.run();
        else over = true;   // (unloaded meanwhile: the chat starts once the user is back)
    }


    @Override
    public void onCopyTextToClipboard(TerminalSession s, String text) {
        ClipboardManager c = (ClipboardManager) activity.getSystemService(Context.CLIPBOARD_SERVICE);
        if (c != null) c.setPrimaryClip(ClipData.newPlainText("terminal", text));
    }

    @Override
    public void onPasteTextFromClipboard(TerminalSession s) {
        ClipboardManager c = (ClipboardManager) activity.getSystemService(Context.CLIPBOARD_SERVICE);
        ClipData clip = c != null ? c.getPrimaryClip() : null;
        if (clip == null || clip.getItemCount() == 0 || session == null || session.getEmulator() == null) return;
        CharSequence text = clip.getItemAt(0).coerceToText(activity);
        if (text.length() > 0) session.getEmulator().paste(text.toString());
    }

    @Override public void onBell(TerminalSession s) {}
    @Override public void onColorsChanged(TerminalSession s) {}
    @Override public void onTerminalCursorStateChange(boolean state) {}
    @Override public Integer getTerminalCursorStyle() { return null; }

    // Both sides.
    @Override public void logError(String tag, String message) { Log.e(tag, message); }
    @Override public void logWarn(String tag, String message) { Log.w(tag, message); }
    @Override public void logInfo(String tag, String message) {}
    @Override public void logDebug(String tag, String message) {}
    @Override public void logVerbose(String tag, String message) {}
    @Override public void logStackTraceWithMessage(String tag, String message, Exception e) { Log.e(tag, message, e); }
    @Override public void logStackTrace(String tag, Exception e) { Log.e(tag, "", e); }
}

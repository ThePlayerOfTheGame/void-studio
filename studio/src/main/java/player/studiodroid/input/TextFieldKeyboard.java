package player.studiodroid.input;

import android.content.Context;
import android.view.inputmethod.InputMethodManager;
import com.termux.x11.LorieView;
import com.termux.x11.MainActivity;
import org.json.JSONArray;
import org.json.JSONObject;
import player.studiodroid.overlay.MobileOverlay;
import player.studiodroid.overlay.PluginMenus;

/** Android's keyboard for Studio's text fields: after a tap, studiomenu.dll's "imfocus" tells whether the focus is
 * now on something that takes typed text (Qt's focus object answers Qt::ImEnabled: a Luau TextBox such as the
 * Assistant's chat box, a field in a Lua-drawn dialog). Shown then; hidden again when a later tap leaves the field,
 * if this is what showed it. Typing reaches Studio as X key events through LorieView, as in the script editor. */
public final class TextFieldKeyboard {
    private static final Object lock = new Object();
    private static int generation;
    private static volatile boolean shownByUs;
    private static final long SETTLE_MS = 500, POLL_MS = 60;

    private TextFieldKeyboard() {}

    /** Discard any pending delayed check and clear tracked IME ownership. */
    public static void cancel() {
        MobileOverlay.forgetField();
        synchronized (lock) {
            generation++;
            shownByUs = false;
        }
    }

    /**
     * The keyboard's Enter (LorieView.enterHook): some fields close on it (a Properties value is committed and its
     * editor goes), and the keyboard stayed up over the panel (POCO, 2026-11-29). Asked shortly after whether the
     * focus is still on something that takes text (studiomenu.dll "imfocus"); hidden if not. Whoever showed it: a
     * Properties tap shows it directly (StudioInput). Never with the app's script editor up, and not while Studio's
     * script editor has the focus (it takes text: imfocus says so).
     */
    public static void afterEnter() {
        MainActivity activity = MainActivity.getFocusedOrAnyInstance();
        if (activity == null || MobileOverlay.scriptInFront()) return;
        new Thread(() -> {
            try {
                Thread.sleep(250);
            } catch (InterruptedException e) {
                return;
            }
            JSONObject answer = PluginMenus.ask("imfocus");
            if (answer == null || answer.optInt("enabled", -1) != 0) return;
            activity.runOnUiThread(() -> {
                if (activity.isDestroyed() || player.studiodroid.overlay.ScriptEditor.shown()) return;
                LorieView view = activity.getLorieView();
                InputMethodManager imm = (InputMethodManager) activity.getSystemService(Context.INPUT_METHOD_SERVICE);
                if (view == null || imm == null) return;
                MobileOverlay.forgetField();
                imm.hideSoftInputFromWindow(view.getWindowToken(), 0);
                shownByUs = false;
            });
        }, "keyboard after enter").start();
    }

    /** Look DELAY_MS after a tap (Studio takes the click and moves the focus first). The latest tap wins. */
    public static void checkAfterTap(MainActivity activity, long delayMs) {
        final int mine;
        synchronized (lock) {
            mine = ++generation;
        }
        new Thread(() -> {
            try {
                Thread.sleep(delayMs);
            } catch (InterruptedException e) {
                return;
            }
            // Studio moves its focus a little after the click (0.15-0.35 s on the emulator): read once at 150 ms, a
            // tap back into the field still read "not a field" and closed the keyboard, a tap away read "field". So it
            // is read until it changes (in or out of a field: acted on at once), or, not changing, until SETTLE_MS
            // after the tap (the tap left the focus as it was).
            long start = android.os.SystemClock.uptimeMillis() - delayMs;
            int enabled, first = -2;
            int[] rect = null;
            while (true) {
                JSONObject answer = PluginMenus.ask("imfocus");
                enabled = answer != null ? answer.optInt("enabled", -1) : -1;
                if (enabled < 0) return;   // an older studiomenu.dll, or not loaded: leave the keyboard alone
                JSONArray r = answer.optJSONArray("rect");
                if (r != null && r.length() == 4 && r.optInt(2) > 0 && r.optInt(3) > 0)
                    rect = new int[] {r.optInt(0), r.optInt(1), r.optInt(2), r.optInt(3)};
                if (first == -2) first = enabled;
                if (enabled != first || android.os.SystemClock.uptimeMillis() - start >= SETTLE_MS) break;
                synchronized (lock) {
                    if (mine != generation) return;   // another tap came since: its own check decides
                }
                try {
                    Thread.sleep(POLL_MS);
                } catch (InterruptedException e) {
                    return;
                }
            }
            android.util.Log.i("StudioDroid", "text field check: enabled " + enabled + " after "
                    + (android.os.SystemClock.uptimeMillis() - start) + " ms");
            final int found = enabled;
            final int[] focusRect = rect;
            activity.runOnUiThread(() -> {
                synchronized (lock) {
                    if (mine != generation) return;   // another tap came since
                }
                if (activity.isDestroyed() || player.studiodroid.overlay.ScriptEditor.shown()) return;
                LorieView view = activity.getLorieView();
                InputMethodManager imm = (InputMethodManager) activity.getSystemService(Context.INPUT_METHOD_SERVICE);
                if (view == null || imm == null) return;
                if (found == 1) {
                    MobileOverlay.setImeFocusRect(activity, focusRect);
                    view.requestFocus();
                    imm.showSoftInput(view, 0);
                    shownByUs = true;
                } else if (shownByUs) {
                    MobileOverlay.forgetField();
                    imm.hideSoftInputFromWindow(view.getWindowToken(), 0);
                    shownByUs = false;
                }
            });
        }, "text field keyboard").start();
    }
}

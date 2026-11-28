package player.studiodroid.overlay;

import android.graphics.Rect;
import android.graphics.RectF;
import android.view.MotionEvent;

import com.termux.x11.LorieView;
import com.termux.x11.MainActivity;

/**
 * Touches on one of Studio's own dialogs, drawn by the renderer over the dimmed place (MobileOverlay.applyCrop).
 * Left to the X view's touch emulation, taps on it never reached Studio (POCO F1, 2026-11-12). While a dialog is
 * shown this way, StudioInput hands every finger here first: a tap on the dialog goes to fill.py ("dialog click
 * X Y"), which clicks there with XTest, paced the way Studio's Qt under Wine takes a click (xlib.click_paced).
 * Touches outside it do nothing, as on a desktop behind a modal dialog. A drag on it scrolls what is under the
 * finger by as many pixels (studiomenu.dll "scrollby": the list follows the finger), or, where the DLL finds no
 * list to scroll, a wheel notch per LINE_X of Studio's pixels (Studio Settings is a long list).
 *
 * The finger is mapped like every other touch (StudioInput.point): through the X view's input rectangle, which
 * applyCrop points at the dialog (LorieView.setInputMap). A view of its own laid over the dialog sat a status
 * bar's height off on the emulator, as the X view's coordinates are not its parent's.
 */
public final class DialogTaps {
    /** A dialog is up and drawn over the place: touches are this class's. */
    private static volatile boolean active;
    private static float downX, downY, lastY, scrollAcc;
    private static boolean moved;
    /** Studio's pixels of finger travel per wheel notch (StudioInput's script scrolling: one line a notch). */
    private static final float LINE_X = 18f;
    /** Pixel scrolling ("scrollby") for this drag; false once the DLL found nothing to scroll (wheel notches then). */
    private static volatile boolean pixelScroll;
    /** Finger travel not sent yet (X pixels), and where the finger is: one request in flight at a time, the travel
     *  meanwhile added up, so a slow answer never queues a backlog of scrolls behind the finger. */
    private static float pendingDy, scrollX, scrollY;
    private static boolean scrollBusy;
    private static final Object SCROLL_LOCK = new Object();
    private static final java.util.concurrent.ExecutorService SCROLLER = java.util.concurrent.Executors.newSingleThreadExecutor();

    static void show() {
        active = true;
    }

    static void hide() {
        active = false;
    }

    public static boolean active() {
        return active;
    }

    /** A finger while a dialog is shown (from StudioInput.onTouch): always taken. */
    public static boolean onTouch(MainActivity activity, MotionEvent event) {
        float slop = 12 * activity.getResources().getDisplayMetrics().density;
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                downX = event.getX();
                downY = lastY = event.getY();
                moved = false;
                scrollAcc = 0;
                pixelScroll = true;
                synchronized (SCROLL_LOCK) { pendingDy = 0; }
                break;
            case MotionEvent.ACTION_MOVE: {
                moved |= Math.hypot(event.getX() - downX, event.getY() - downY) > slop;
                if (!moved) break;
                LorieView view = activity.getLorieView();
                Rect viewport = view.getInputViewport();
                RectF source = view.getInputSourceRect();
                float[] p = toX(view, event.getX(), event.getY());
                if (p == null) break;
                float dy = (event.getY() - lastY) * source.height() / Math.max(1, viewport.height());
                lastY = event.getY();
                if (pixelScroll) {
                    scrollBy(p[0], p[1], dy);
                    break;
                }
                view.sendMouseEvent(p[0], p[1], com.termux.x11.input.InputStub.BUTTON_UNDEFINED, false, false);
                scrollAcc += dy;
                while (scrollAcc > LINE_X) { view.sendMouseWheelEvent(0, -120); scrollAcc -= LINE_X; }
                while (scrollAcc < -LINE_X) { view.sendMouseWheelEvent(0, 120); scrollAcc += LINE_X; }
                break;
            }
            case MotionEvent.ACTION_UP: {
                if (moved) break;
                LorieView view = activity.getLorieView();
                float[] p = toX(view, event.getX(), event.getY());
                if (p == null) break;
                float x = p[0], y = p[1];
                String click = "dialog click " + Math.round(x) + " " + Math.round(y);
                android.util.Log.i("StudioDroid", "dialog tap " + Math.round(event.getX()) + "," + Math.round(event.getY())
                        + " -> " + click);
                // Studio awake first: resting, Qt takes it for inactive and the click would only activate it.
                new Thread(() -> {
                    StudioIdle.wakeNow();
                    activity.runOnUiThread(() -> {
                        if (activity.isDestroyed()) return;
                        MobileOverlay.sendCommand(activity, click);
                        // A field in the dialog tapped: Android's keyboard (fill.py's dialog tap holds the button a third
                        // of a second for dropdowns, so look a little after that).
                        player.studiodroid.input.TextFieldKeyboard.checkAfterTap(activity, 650);
                    });
                }, "dialog tap").start();
                break;
            }
            default:
                break;
        }
        return true;
    }

    /** DY more of finger travel at X, Y (X screen) for the list there: sent now, or with the request after this one. */
    private static void scrollBy(float x, float y, float dy) {
        synchronized (SCROLL_LOCK) {
            pendingDy += dy;
            scrollX = x;
            scrollY = y;
            if (scrollBusy) return;
            scrollBusy = true;
        }
        SCROLLER.execute(() -> {
            while (true) {
                int send;
                float sx, sy;
                synchronized (SCROLL_LOCK) {
                    send = Math.round(pendingDy);
                    if (send == 0 || !pixelScroll) { scrollBusy = false; return; }
                    pendingDy -= send;
                    sx = scrollX;
                    sy = scrollY;
                }
                org.json.JSONObject r = PluginMenus.ask("scrollby " + Math.round(sx) + " " + Math.round(sy) + " " + send);
                if (r == null || !r.optBoolean("ok")) pixelScroll = false;   // nothing found: the wheel from now on
            }
        });
    }

    /** The finger at X, Y on the X screen (through the input rectangle applyCrop points at the dialog), or null
     * off the dialog. */
    private static float[] toX(LorieView view, float fx, float fy) {
        Rect viewport = view.getInputViewport();
        if (!viewport.contains(Math.round(fx), Math.round(fy))) return null;
        RectF source = view.getInputSourceRect();
        return new float[] {source.left + (fx - viewport.left) * source.width() / Math.max(1, viewport.width()),
                source.top + (fy - viewport.top) * source.height() / Math.max(1, viewport.height())};
    }

    private DialogTaps() {
    }
}

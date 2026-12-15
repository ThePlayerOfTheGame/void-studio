package player.studiodroid.overlay;

import android.graphics.Rect;
import android.graphics.RectF;
import android.view.MotionEvent;
import android.view.VelocityTracker;
import android.view.ViewConfiguration;
import android.widget.OverScroller;

import com.termux.x11.LorieView;
import com.termux.x11.MainActivity;
import com.termux.x11.input.InputStub;

/**
 * Touches on one of Studio's own dialogs, drawn by the renderer over the dimmed place (MobileOverlay.applyCrop).
 * Left to the X view's touch emulation, taps on it never reached Studio (POCO F1, 2026-11-12). While a dialog is
 * shown this way, StudioInput hands every finger here first: a tap on the dialog goes to fill.py ("dialog click
 * X Y"), which clicks there with XTest, paced the way Studio's Qt under Wine takes a click (xlib.click_paced).
 * Touches outside it do nothing, as on a desktop behind a modal dialog. A drag on it scrolls what is under the
 * finger by as many pixels (studiomenu.dll "scrollby": the list follows the finger), or, where the DLL finds no
 * list to scroll, a wheel notch per LINE_X of Studio's pixels (Studio Settings is a long list). The list is the one
 * the drag began on, wherever the finger goes after; in a settings tab, one let go while moving coasts on.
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

    private static volatile int[] colorRegions;

    /** A list let go while moving carries on and slows (show). */
    private static boolean glides;
    private static VelocityTracker velocity;
    /** The frame callback moving a coasting list; null when the list is still. */
    private static volatile Runnable coasting;
    private static boolean stoppedCoast;   // this finger came down on a coasting list: it stops it, and is no tap

    private static LorieView dragView;
    private static float dragX, dragY;

    private static void releaseColor() {
        if (dragView == null) return;
        dragView.sendMouseEvent(dragX, dragY, InputStub.BUTTON_LEFT, false, false);
        dragView = null;
    }

    static void show(int[] regions, boolean glide) {
        if (regions == null) releaseColor();
        colorRegions = regions;
        glides = glide;
        active = true;
    }

    static void hide() {
        UploadTab.clear();
        releaseColor();
        coasting = null;
        active = false;
        colorRegions = null;
    }

    public static boolean active() {
        return active;
    }

    /** A finger while a dialog is shown (from StudioInput.onTouch): always taken. */
    public static boolean onTouch(MainActivity activity, MotionEvent event) {
        // Qt grabs the mouse on press. Keep the gesture in the plane/brightness
        // region even when the finger crosses over a button or a docked pane.
        int action = event.getActionMasked();
        if (action == MotionEvent.ACTION_DOWN) releaseColor();
        int[] regions = colorRegions;
        if (regions != null && (dragView != null || action == MotionEvent.ACTION_DOWN)) {
            float[] point = ColorTab.planePoint(regions, event.getX(), event.getY(), dragView != null);
            if (point != null) {
                if (action == MotionEvent.ACTION_DOWN) dragView = activity.getLorieView();
                if (action == MotionEvent.ACTION_DOWN || action == MotionEvent.ACTION_MOVE || action == MotionEvent.ACTION_UP) {
                    dragX = point[0];
                    dragY = point[1];
                    dragView.sendMouseEvent(dragX, dragY, InputStub.BUTTON_UNDEFINED, false, false);
                    if (action == MotionEvent.ACTION_DOWN)
                        dragView.sendMouseEvent(dragX, dragY, InputStub.BUTTON_LEFT, true, false);
                }
                if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) releaseColor();
                return true;
            }
        }
        float slop = 12 * activity.getResources().getDisplayMetrics().density;
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                stoppedCoast = coasting != null;
                coasting = null;
                if (velocity == null) velocity = VelocityTracker.obtain();
                else velocity.clear();
                velocity.addMovement(event);
                downX = event.getX();
                downY = lastY = event.getY();
                moved = false;
                scrollAcc = 0;
                pixelScroll = true;
                synchronized (SCROLL_LOCK) { pendingDy = 0; }
                break;
            case MotionEvent.ACTION_MOVE: {
                if (velocity != null) velocity.addMovement(event);
                moved |= Math.hypot(event.getX() - downX, event.getY() - downY) > slop;
                if (!moved || colorRegions != null) break;
                LorieView view = activity.getLorieView();
                if (UploadTab.pan(view, downX, downY, event.getY() - lastY)) {
                    lastY = event.getY();
                    return true;
                }
                Rect viewport = view.getInputViewport();
                RectF source = view.getInputSourceRect();
                float dy = (event.getY() - lastY) * source.height() / Math.max(1, viewport.height());
                if (pixelScroll) {
                    // Aimed where the finger came down: aimed where it is, a swipe that left a short list (Beta
                    // Features with the phone on its side) stopped scrolling there.
                    float[] from = toX(view, downX, downY);
                    if (from == null) break;
                    lastY = event.getY();
                    scrollBy(from[0], from[1], dy);
                    break;
                }
                float[] p = toX(view, event.getX(), event.getY());
                if (p == null) break;
                lastY = event.getY();
                view.sendMouseEvent(p[0], p[1], com.termux.x11.input.InputStub.BUTTON_UNDEFINED, false, false);
                scrollAcc += dy;
                while (scrollAcc > LINE_X) { view.sendMouseWheelEvent(0, -120); scrollAcc -= LINE_X; }
                while (scrollAcc < -LINE_X) { view.sendMouseWheelEvent(0, 120); scrollAcc += LINE_X; }
                break;
            }
            case MotionEvent.ACTION_UP: {
                if (moved && glides && !UploadTab.active() && pixelScroll && colorRegions == null && velocity != null) {
                    velocity.addMovement(event);
                    coast(activity, event.getY());
                }
                if (moved || stoppedCoast) break;
                LorieView view = activity.getLorieView();
                float[] p = toX(view, event.getX(), event.getY());
                if (p == null) break;
                float x = p[0], y = p[1];
                MobileOverlay.rememberDialogField(Math.round(y));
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

    /** The drag just let go at UP_Y, still moving: the list goes on at the finger's speed and slows, as a phone's do. */
    private static void coast(MainActivity activity, float upY) {
        LorieView view = activity.getLorieView();
        float[] from = toX(view, downX, downY);
        if (from == null) return;
        float scale = view.getInputSourceRect().height() / Math.max(1, view.getInputViewport().height());
        if (upY != lastY) scrollBy(from[0], from[1], (upY - lastY) * scale);   // what came after the last move
        ViewConfiguration config = ViewConfiguration.get(activity);
        velocity.computeCurrentVelocity(1000, config.getScaledMaximumFlingVelocity());
        float speed = velocity.getYVelocity();
        if (Math.abs(speed) < config.getScaledMinimumFlingVelocity()) return;
        OverScroller path = new OverScroller(activity);
        path.fling(0, 0, 0, Math.round(speed), 0, 0, Integer.MIN_VALUE, Integer.MAX_VALUE);
        Runnable step = new Runnable() {
            private int at;

            @Override
            public void run() {
                if (coasting != this) return;
                if (!path.computeScrollOffset() || !pixelScroll) {
                    coasting = null;
                    return;
                }
                scrollBy(from[0], from[1], (path.getCurrY() - at) * scale);
                at = path.getCurrY();
                view.postOnAnimation(this);
            }
        };
        coasting = step;
        view.postOnAnimation(step);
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
                else if (r.optInt("moved") == 0) coasting = null;             // the list's end
            }
        });
    }

    /** The finger at X, Y on the X screen (through the input rectangle applyCrop points at the dialog), or null
     * off the dialog. */
    private static float[] toX(LorieView view, float fx, float fy) {
        Rect viewport = view.getInputViewport();
        int[] regions = colorRegions;
        if (UploadTab.active()) return UploadTab.map(fx, fy);
        if (regions != null) return ColorTab.map(regions, fx, fy);
        if (!viewport.contains(Math.round(fx), Math.round(fy))) return null;
        RectF source = view.getInputSourceRect();
        return new float[] {source.left + (fx - viewport.left) * source.width() / Math.max(1, viewport.width()),
                source.top + (fy - viewport.top) * source.height() / Math.max(1, viewport.height())};
    }

    private DialogTaps() {
    }
}

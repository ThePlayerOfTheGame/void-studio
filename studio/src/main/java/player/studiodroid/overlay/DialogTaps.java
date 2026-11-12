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
 * Touches outside it do nothing, as on a desktop behind a modal dialog.
 *
 * The finger is mapped like every other touch (StudioInput.point): through the X view's input rectangle, which
 * applyCrop points at the dialog (LorieView.setInputMap). A view of its own laid over the dialog sat a status
 * bar's height off on the emulator, as the X view's coordinates are not its parent's.
 */
public final class DialogTaps {
    /** A dialog is up and drawn over the place: touches are this class's. */
    private static volatile boolean active;
    private static float downX, downY;
    private static boolean moved;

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
                downY = event.getY();
                moved = false;
                break;
            case MotionEvent.ACTION_MOVE:
                moved |= Math.hypot(event.getX() - downX, event.getY() - downY) > slop;
                break;
            case MotionEvent.ACTION_UP:
                if (moved) break;
                LorieView view = activity.getLorieView();
                Rect viewport = view.getInputViewport();
                if (!viewport.contains(Math.round(event.getX()), Math.round(event.getY()))) break;
                RectF source = view.getInputSourceRect();
                float x = source.left + (event.getX() - viewport.left) * source.width() / Math.max(1, viewport.width());
                float y = source.top + (event.getY() - viewport.top) * source.height() / Math.max(1, viewport.height());
                MobileOverlay.sendCommand(activity, "dialog click " + Math.round(x) + " " + Math.round(y));
                break;
            default:
                break;
        }
        return true;
    }

    private DialogTaps() {
    }
}

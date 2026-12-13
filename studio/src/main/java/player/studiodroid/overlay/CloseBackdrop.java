package player.studiodroid.overlay;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Path;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.drawable.BitmapDrawable;
import android.os.Handler;
import android.view.PixelCopy;

import com.termux.x11.LorieView;

/** Studio paints its prompt into the same surface as the place. Keep the last unobstructed
 * editor frame (panes included) around a cutout for the live dialog. Nothing is written to disk. */
final class CloseBackdrop extends BitmapDrawable {
    private final LorieView view;
    private final Path hole = new Path();
    private boolean showing;
    private static CloseBackdrop pending;

    private CloseBackdrop(LorieView view, Bitmap frame) {
        super(view.getResources(), frame);
        this.view = view;
        setBounds(0, 0, view.getWidth(), view.getHeight());
    }

    static void capture(LorieView view, Handler handler) {
        clear();
        if (view == null || !view.isShown() || !view.getHolder().getSurface().isValid()
                || view.getWidth() <= 0 || view.getHeight() <= 0) return;
        try {
            Bitmap frame = Bitmap.createBitmap(view.getWidth(), view.getHeight(), Bitmap.Config.ARGB_8888);
            CloseBackdrop next = new CloseBackdrop(view, frame);
            pending = next;
            PixelCopy.request(view, frame, result -> {
                if (pending != next) return;
                if (result != PixelCopy.SUCCESS) clear();
                else next.ready = true;
            }, handler);
            // A clean place can exit without ever presenting a prompt.
            handler.postDelayed(() -> {
                if (pending == next && !next.showing) clear();
            }, 12000);
        } catch (IllegalArgumentException | OutOfMemoryError unavailable) {
            clear(); // The original dialog is still usable without a backdrop.
        }
    }

    private boolean ready;

    static void show(LorieView view, Rect dst, int radius) {
        CloseBackdrop frame = pending;
        if (frame == null || !frame.ready || frame.view != view) return;
        if (frame.getBounds().width() != view.getWidth() || frame.getBounds().height() != view.getHeight()) {
            clear();
            return;
        }
        frame.hole.rewind();
        frame.hole.addRoundRect(new RectF(dst), radius, radius, Path.Direction.CW);
        if (!frame.showing) {
            view.getOverlay().add(frame);
            frame.showing = true;
        }
        frame.invalidateSelf();
    }

    static void hideIfShown() {
        if (pending != null && pending.showing) clear();
    }

    static void clear() {
        if (pending != null && pending.showing) pending.view.getOverlay().remove(pending);
        pending = null;
    }

    @Override public void draw(Canvas canvas) {
        int save = canvas.save();
        canvas.clipOutPath(hole);
        super.draw(canvas);
        canvas.restoreToCount(save);
    }
}

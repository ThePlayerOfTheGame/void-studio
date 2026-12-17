package player.studiodroid.overlay;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Path;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.drawable.BitmapDrawable;
import android.os.Handler;
import android.view.PixelCopy;
import android.view.View;
import android.view.ViewGroup;

import com.termux.x11.LorieView;

/** Studio paints its prompt into the same surface as the place. Keep the last unobstructed
 * editor frame (panes included) around a cutout for the live dialog. Nothing is written to disk. */
final class CloseBackdrop extends BitmapDrawable {
    private final LorieView view;
    private final Path hole = new Path();
    private View host;
    private Bitmap tabSample;
    private Rect sampleArea;
    private static CloseBackdrop pending;

    private CloseBackdrop(LorieView view, Bitmap frame) {
        super(view.getResources(), frame);
        this.view = view;
        setBounds(0, 0, view.getWidth(), view.getHeight());
    }

    static void capture(LorieView view, Handler handler) {
        capture(view, handler, null);
    }

    /** Keep the current tab in place until Wine has removed its window from the shared surface. */
    static void holdTab(LorieView view, Handler handler, ViewGroup root) {
        if (root != null) capture(view, handler, root);
    }

    private static void capture(LorieView view, Handler handler, ViewGroup root) {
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
                else if (root == null) next.ready = true;
                else {
                    try {
                        next.showTab(root);
                    } catch (IllegalArgumentException | IllegalStateException | OutOfMemoryError unavailable) {
                        // The activity detached or a hardware-only view cannot draw to a software bitmap.
                        clear();
                    }
                }
            }, handler);
            if (root != null) return;
            // A clean place can exit without ever presenting a prompt.
            handler.postDelayed(() -> {
                if (pending == next && next.host == null) clear();
            }, 12000);
        } catch (IllegalArgumentException | OutOfMemoryError unavailable) {
            clear(); // The original dialog is still usable without a backdrop.
        }
    }

    // The tab strip and Assistant header are Android views over the X surface. Include them
    // in the same still so the editor toolbar cannot appear above the old Settings contents.
    private void showTab(ViewGroup root) {
        // Remember the surface before drawing the Android header on top. A
        // stale Settings frame has real colours, so a blank check alone passes.
        sampleArea = view.getAvailableRect();
        sampleArea.inset(sampleArea.width() / 4, sampleArea.height() / 4);
        if (sampleArea.intersect(0, 0, view.getWidth(), view.getHeight())) {
            tabSample = TurnCover.sampleBitmap(sampleArea);
            new Canvas(tabSample).drawBitmap(getBitmap(), sampleArea,
                    new Rect(0, 0, tabSample.getWidth(), tabSample.getHeight()), null);
        }
        Rect bounds = new Rect(getBounds());
        root.offsetDescendantRectToMyCoords(view, bounds);
        setBounds(bounds);
        Canvas canvas = new Canvas(getBitmap());
        for (int i = 0; i < root.getChildCount(); i++) {
            View child = root.getChildAt(i);
            if (child == view.getParent() || child.getVisibility() != View.VISIBLE
                    || !bounds.intersects(child.getLeft(), child.getTop(), child.getRight(), child.getBottom())) continue;
            int save = canvas.save();
            canvas.translate(child.getX() - bounds.left, child.getY() - bounds.top);
            canvas.clipRect(0, 0, child.getWidth(), child.getHeight());
            child.draw(canvas);
            canvas.restoreToCount(save);
        }
        host = root;
        root.getOverlay().add(this);
    }

    // The new crop can arrive one frame before its pixels. Check the actual surface behind
    // the still. A genuinely black scene or a detached view must never leave the still up.
    static void releaseTab(Handler handler) {
        CloseBackdrop frame = pending;
        if (frame == null || frame.ready) return;
        if (frame.host == null) {
            clear();
            return;
        }
        handler.postDelayed(() -> { if (pending == frame) clear(); }, 500);
        frame.view.postOnAnimation(() -> frame.checkPaint(handler));
    }

    private void checkPaint(Handler handler) {
        if (pending != this) return;
        TurnCover.drawn(view, sampleArea, tabSample, handler, drawn -> {
            if (pending != this) return;
            if (drawn) clear();
            else view.postOnAnimation(() -> checkPaint(handler));
        });
    }

    private boolean ready;   // available as a prompt backdrop, never set for a held settings tab

    static void show(LorieView view, Rect dst, int radius) {
        CloseBackdrop frame = pending;
        if (frame == null || !frame.ready || frame.view != view) return;
        if (frame.getBounds().width() != view.getWidth() || frame.getBounds().height() != view.getHeight()) {
            clear();
            return;
        }
        frame.hole.rewind();
        frame.hole.addRoundRect(new RectF(dst), radius, radius, Path.Direction.CW);
        if (frame.host == null) {
            view.getOverlay().add(frame);
            frame.host = view;
        }
        frame.invalidateSelf();
    }

    static void hideIfShown() {
        if (pending != null && pending.ready && pending.host != null) clear();
    }

    static void clear() {
        if (pending != null && pending.host != null) pending.host.getOverlay().remove(pending);
        pending = null;
    }

    @Override public void draw(Canvas canvas) {
        int save = canvas.save();
        canvas.clipOutPath(hole);
        super.draw(canvas);
        canvas.restoreToCount(save);
    }
}

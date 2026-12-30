package player.studiodroid.overlay;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.ColorFilter;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.drawable.Drawable;
import android.os.Handler;
import android.os.SystemClock;
import android.view.PixelCopy;

import com.termux.x11.LorieView;

import java.util.Arrays;
import java.util.function.Consumer;

/**
 * The device turned. Android lays the app out again at once; Studio takes a second or so to reshape its 3D view and
 * paint it, and until then what it has not drawn yet is black (a strip down one side, at times the whole view), or
 * the renderer waits for a resized screen with a half-laid-out frame up. A still of the view as it was before the
 * turn covers it until Studio's new picture is in. Touches pass through it. Also tells whether a part of Studio's
 * screen is drawn yet (the panes' and band's loading marks).
 */
final class TurnCover {
    private static final long SETTLED_MS = 300;       // the view's new size reported, then left alone this long
    private static final long MOST_MS = 5000;         // shown anyway (no new size came, or a place really is black)
    private static final long AGAIN_MS = 60;

    private static volatile LorieView view;    // being covered
    private static Handler handler;
    private static Rect area;         // where the 3D view is drawn (null: it is not shown)
    private static Rect room;         // and the room it has: all of it covered
    private static int[] crop;        // fill.py's, as last drawn
    private static int[] from;        // and as it was before the turn
    private static Bitmap kept;       // the 3D view before the turn
    private static boolean copying;   // and asked for, not yet in
    private static Still still;
    private static long started, changed;
    private static int turn;
    private static String openingPanel;
    private static boolean panelTransition;

    // A newly floated Qt panel briefly paints a black window over the scene
    // before its first placement. Keep only the scene covered during that move.
    static void opening(LorieView lorie, Handler main, String panel) {
        keep(lorie, main);
        start(lorie, main);
        if (view != null) {
            openingPanel = panel;
            panelTransition = true;
        }
    }

    static void placed(String panel) {
        if (panel.equals(openingPanel)) {
            openingPanel = null;
            changed = SystemClock.uptimeMillis();
        }
    }

    private TurnCover() { }

    /** Whether Studio's picture is still being waited for (any thread: the recording leaves those frames out). */
    static boolean up() {
        return view != null;
    }

    /** The 3D view (SHOWN) was just drawn in DST, within ROOM_NOW. (A tablet held upright is shown Studio's old wide
     *  picture across the top of its room until the new one is in: dark below it.) */
    static void shows(Rect roomNow, Rect dst, int[] shown) {
        boolean moved = !roomNow.equals(room);
        room = new Rect(roomNow);
        area = new Rect(dst);
        if (!Arrays.equals(shown, crop)) {
            crop = shown.clone();
            changed = SystemClock.uptimeMillis();
        }
        if (view == null) return;
        if (still == null) {
            cover();
        } else if (moved) {
            still.setBounds(room);
            still.invalidateSelf();   // (an overlay is not drawn again for new bounds alone)
        }
    }

    /** The kept picture put over the view's place, once there are both. */
    private static void cover() {
        if (view == null || still != null || kept == null || room == null) return;
        still = new Still(kept);
        still.setBounds(room);
        view.getOverlay().add(still);
    }

    /** Something other than the 3D view is shown. */
    static void hidden() {
        area = room = null;
        clear();
    }

    /** A turn is coming: the screen still holds the old layout's frame, and PixelCopy copies as it is asked. */
    static void keep(LorieView lorie, Handler main) {
        clear();
        if (lorie == null || area == null || crop == null || !lorie.getHolder().getSurface().isValid()) return;
        Rect at = new Rect(area);
        if (!at.intersect(0, 0, lorie.getWidth(), lorie.getHeight())) return;
        int asked = turn;
        from = crop;
        try {
            Bitmap frame = Bitmap.createBitmap(at.width(), at.height(), Bitmap.Config.ARGB_8888);
            copying = true;
            PixelCopy.request(lorie, at, frame, result -> {
                if (asked != turn) return;
                copying = false;
                if (result != PixelCopy.SUCCESS || blank(Bitmap.createScaledBitmap(frame,
                        Math.max(1, at.width() / 6), Math.max(1, at.height() / 6), true)))
                    return;
                kept = frame;
                cover();   // (it came after the new layout was put up: emulator, 2026-12-14)
            }, main);
        } catch (IllegalArgumentException | OutOfMemoryError unavailable) {
            copying = false;   // (no cover: the live view is still usable)
        }
    }

    /** The new layout is being put up: the kept picture covers the 3D view from its next drawing on. */
    static void start(LorieView lorie, Handler main) {
        if (lorie == null || (kept == null && !copying)) return;
        view = lorie;
        handler = main;
        area = room = null;
        started = changed = SystemClock.uptimeMillis();
        handler.postDelayed(TICK, AGAIN_MS);
    }

    /** Over: Studio's picture is in, a finger wants the live view, or the app is closing. */
    static void clear() {
        turn++;
        openingPanel = null;
        panelTransition = false;
        kept = null;
        copying = false;
        if (view == null) return;
        if (still != null) view.getOverlay().remove(still);
        handler.removeCallbacks(TICK);
        view = null;
        still = null;
    }

    private static final Runnable TICK = new Runnable() {
        @Override public void run() {
            if (view == null) return;
            long now = SystemClock.uptimeMillis();
            if (now - started >= MOST_MS) {
                clear();
                return;
            }
            boolean reshaped = panelTransition ? openingPanel == null : crop[2] != from[2] || crop[3] != from[3];
            // Only once the new size is in: the old one is still reported while Studio redraws, at times in black
            // (seen arriving up to 2.5 s after the turn).
            if (area == null || !reshaped || now - changed < SETTLED_MS) {
                handler.postDelayed(this, AGAIN_MS);
                return;
            }
            int asked = turn;
            drawn(view, area, handler, ok -> {
                if (asked != turn) return;
                if (ok) clear();
                else handler.postDelayed(this, AGAIN_MS);
            });
        }
    };

    /** Whether AREA (LorieView pixels) of Studio's screen is drawn, told to DONE (true too where it cannot be read). */
    static void drawn(LorieView lorie, Rect area, Handler main, Consumer<Boolean> done) {
        drawn(lorie, area, null, main, done);
    }

    static Bitmap sampleBitmap(Rect at) {
        return Bitmap.createBitmap(Math.max(1, at.width() / 6), Math.max(1, at.height() / 6),
                Bitmap.Config.ARGB_8888);
    }

    static void drawn(LorieView lorie, Rect area, Bitmap previous, Handler main, Consumer<Boolean> done) {
        Rect at = new Rect(area);
        if (lorie == null || !lorie.getHolder().getSurface().isValid()
                || !at.intersect(0, 0, lorie.getWidth(), lorie.getHeight())) {
            done.accept(true);
            return;
        }
        try {
            Bitmap small = sampleBitmap(at);
            PixelCopy.request(lorie, at, small, result ->
                    done.accept(result != PixelCopy.SUCCESS || (!blank(small) && changed(previous, small))), main);
        } catch (IllegalArgumentException | OutOfMemoryError unavailable) {
            done.accept(true);
        }
    }

    private static boolean changed(Bitmap before, Bitmap after) {
        int w = after.getWidth(), h = after.getHeight();
        if (before == null || before.getWidth() != w || before.getHeight() != h) return true;
        // Ignore a blinking caret and small resampling differences. CloseBackdrop
        // has a 500 ms deadline for genuinely similar pages.
        int changed = 0, samples = 0;
        for (int y = 0; y < h; y += Math.max(1, h / 24)) {
            for (int x = 0; x < w; x += Math.max(1, w / 32)) {
                int a = before.getPixel(x, y), b = after.getPixel(x, y);
                if (Math.abs(((a >> 16) & 255) - ((b >> 16) & 255))
                        + Math.abs(((a >> 8) & 255) - ((b >> 8) & 255))
                        + Math.abs((a & 255) - (b & 255)) > 24) changed++;
                samples++;
            }
        }
        return changed * 50 > samples;
    }

    /** Whether P has a band Wine has not drawn: rows or columns black from end to end, which Studio's darkest
     *  backgrounds are not. */
    private static boolean blank(Bitmap p) {
        int w = p.getWidth(), h = p.getHeight();
        int[] px = new int[w * h];
        p.getPixels(px, 0, w, 0, 0, w, h);
        return band(px, w, h, w, 1) || band(px, h, w, 1, w);   // (columns, rows)
    }

    /** Whether two neighbouring lines out of COUNT are nine tenths black: each LENGTH pixels, ALONG apart in PX,
     *  the lines STEP apart. */
    private static boolean band(int[] px, int count, int length, int along, int step) {
        int run = 0;
        for (int i = 0; i < count; i++) {
            int black = 0;
            for (int j = 0; j < length; j++) {
                int c = px[i * step + j * along];
                if (((c >> 16) & 255) <= 3 && ((c >> 8) & 255) <= 3 && (c & 255) <= 3) black++;
            }
            run = black * 10 >= length * 9 ? run + 1 : 0;
            if (run == 2) return true;
        }
        return false;
    }

    /** The picture, its middle cut to the room it is given (a bar coming or going changes that room's shape). */
    private static final class Still extends Drawable {
        private final Bitmap frame;
        private final Paint paint = new Paint(Paint.FILTER_BITMAP_FLAG);
        private final Rect part = new Rect();

        Still(Bitmap frame) {
            this.frame = frame;
        }

        @Override public void draw(Canvas canvas) {
            Rect to = getBounds();
            if (to.isEmpty()) return;
            float k = Math.max(to.width() / (float) frame.getWidth(), to.height() / (float) frame.getHeight());
            int w = Math.round(to.width() / k), h = Math.round(to.height() / k);
            part.set((frame.getWidth() - w) / 2, (frame.getHeight() - h) / 2,
                    (frame.getWidth() + w) / 2, (frame.getHeight() + h) / 2);
            canvas.drawBitmap(frame, part, to, paint);
        }

        @Override public void setAlpha(int alpha) { }
        @Override public void setColorFilter(ColorFilter filter) { }
        @Override public int getOpacity() { return PixelFormat.OPAQUE; }
    }
}

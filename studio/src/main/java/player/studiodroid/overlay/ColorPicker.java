package player.studiodroid.overlay;

import android.annotation.SuppressLint;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Handler;
import android.os.Looper;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.PixelCopy;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.termux.x11.LorieView;
import com.termux.x11.MainActivity;

import java.util.Locale;

/**
 * Select Color's "Pick Screen Color" on a touch screen. Qt's own picker follows the mouse and takes the colour where
 * the button is let go, so a finger's tap on the button picked the button's own grey and ended. fill.py takes that tap
 * instead (the "colorpick" request) and this picker runs over the place, its Select Color tab behind it:
 *
 * <ul>
 *   <li>a finger anywhere on the 3D view aims there (the picker is modal: nothing reaches Studio meanwhile);</li>
 *   <li>a pill above the finger: its round end a loupe, Studio's own pixels around the aim, each a square (the
 *       renderer draws it, LorieView.setLoupe), the centre one outlined; then that pixel's colour as hex and RGB; then
 *       Done (the user asked for a pill, not a card, 2026-12-12);</li>
 *   <li>dragging the pill moves the loupe directly over the pixel being sampled.</li>
 * </ul>
 *
 * Done sends "colorpick X Y": fill.py reads that pixel off the X screen and gives it to the dialog
 * (studiomenu.dll "setcolor"), then brings its tab back in front. Back sends "colorpick cancel"; the dialog's own
 * Cancel still undoes a pick.
 */
public final class ColorPicker {
    /** The pill's height (the loupe is its round end) and how many of Studio's pixels the loupe shows across
     *  (odd: one is the centre). */
    private static final int PILL_DP = 52, SOURCE = 9;
    /** Between the finger and the pill. */
    private static final int GAP_DP = 26;
    private static final int FILL = 0xf2202226, EDGE = 0x40ffffff, TEXT = 0xffffffff, TEXT2 = 0xb3ffffff;
    private static final int ACCENT = 0xff335fff;

    private static volatile boolean active;
    private static MainActivity owner;
    private static FrameLayout blocker;
    private static Pill pill;
    private static TextView hexText, rgbText;
    /** The aim, on the X screen. */
    private static float aimX = -1, aimY = -1;
    // Keep the same point of the pill under the finger as the pill itself moves.
    private static float grabX, grabY;
    private static boolean direct;
    private static final Handler HANDLER = new Handler(Looper.getMainLooper());
    private static final Runnable TICK = new Runnable() {
        @Override public void run() {
            if (!active) return;
            if (!MobileOverlay.settingsOpenNow()) {   // Select Color closed meanwhile (Studio closed it): nothing to pick for
                end();
                return;
            }
            layout();   // the place's picture can move under the picker (fill.py's next report, a rotation)
            HANDLER.postDelayed(this, 400);
        }
    };
    private static final Runnable READ = ColorPicker::readColor;
    private static boolean reading, readPending;
    /** The loupe's centre, in the X view's pixels (where its centre pixel is drawn, as large as a loupe square). */
    private static final int[] loupeAt = new int[2];

    private ColorPicker() { }

    public static boolean active() {
        return active;
    }

    /** fill.py's "colorpick": Pick Screen Color tapped in the Select Color tab. */
    @SuppressLint("ClickableViewAccessibility")
    static void start(MainActivity activity, FrameLayout root) {
        if (active || root == null) return;
        active = true;
        owner = activity;
        aimX = aimY = -1;
        direct = true;
        MobileOverlay.pickerLeave(activity);   // the place in front, the Select Color tab behind it

        float density = activity.getResources().getDisplayMetrics().density;
        blocker = new FrameLayout(activity);
        blocker.setOnTouchListener((v, e) -> {
            int action = e.getActionMasked();
            if (action == MotionEvent.ACTION_DOWN || action == MotionEvent.ACTION_MOVE || action == MotionEvent.ACTION_UP) {
                direct = false;
                aimAt(e.getX(), e.getY());
            }
            return true;
        });
        root.addView(blocker, new FrameLayout.LayoutParams(-1, -1));

        int height = Math.round(PILL_DP * density);
        pill = new Pill(activity, density);
        // Above the pane dividers, with no shadow over the sampled pixel.
        pill.setOutlineProvider(null);
        pill.setElevation(6 * density);
        pill.setOrientation(LinearLayout.HORIZONTAL);
        pill.setGravity(Gravity.CENTER_VERTICAL);
        pill.setPaddingRelative(0, 0, Math.round(8 * density), 0);
        pill.setOnTouchListener((v, e) -> {
            switch (e.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    grabX = e.getRawX() - v.getTranslationX() - pill.ringCenter(v.getWidth(), v.getHeight());
                    grabY = e.getRawY() - v.getTranslationY() - v.getHeight() / 2f;
                    break;
                case MotionEvent.ACTION_MOVE:
                case MotionEvent.ACTION_UP:
                    direct = true;
                    aimAt(e.getRawX() - grabX, e.getRawY() - grabY);
                    break;
            }
            return true;
        });

        Ring ring = new Ring(activity, density);
        pill.addView(ring, new LinearLayout.LayoutParams(height, height));

        LinearLayout texts = new LinearLayout(activity);
        texts.setOrientation(LinearLayout.VERTICAL);
        hexText = text(activity, "#––––––", 14, TEXT, true);
        rgbText = text(activity, "R –  G –  B –", 10.5f, TEXT2, false);
        rgbText.setPadding(0, Math.round(3 * density), 0, 0);
        // As wide as the widest reading: the pill kept its width, not jumping as the numbers changed.
        rgbText.setMinWidth((int) Math.ceil(rgbText.getPaint().measureText("R 255  G 255  B 255")));
        texts.addView(hexText);
        texts.addView(rgbText);
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(-2, -2);
        tlp.leftMargin = Math.round(10 * density);
        tlp.rightMargin = Math.round(12 * density);
        pill.addView(texts, tlp);

        int bh = Math.round(34 * density);
        TextView done = text(activity, "Done", 14, TEXT, true);
        done.setGravity(Gravity.CENTER);
        done.setPadding(Math.round(16 * density), 0, Math.round(16 * density), 0);
        done.setBackground(round(ACCENT, bh / 2f));
        done.setOnClickListener(v -> finish(true));
        pill.addView(done, new LinearLayout.LayoutParams(-2, bh));

        pill.setVisibility(View.INVISIBLE);   // until the place is in front and the pill is placed (layout)
        root.addView(pill, new FrameLayout.LayoutParams(-2, height));
        // After leaveSettings' post and the crop it applies: the place's picture is where touches map then.
        HANDLER.postDelayed(TICK, 120);
    }

    /** Back, while picking: left without a colour. */
    static boolean back() {
        if (!active) return false;
        finish(false);
        return true;
    }

    /** The picker gone without a word to fill.py (the Select Color tab tapped, or closed, meanwhile). */
    static void dismiss() {
        if (active) end();
    }

    private static void finish(boolean done) {
        MainActivity activity = owner;
        if (!active || activity == null) return;
        // (The loupe's centre pixel, as layout() chose it: rounded on its own, the aim picked its neighbour now and then.)
        String command = done && aimX >= 0 ? "colorpick " + (int) Math.floor(aimX) + " " + (int) Math.floor(aimY)
                : "colorpick cancel";
        end();
        MobileOverlay.pickerReturn(activity, command);
    }

    private static void end() {
        active = false;
        HANDLER.removeCallbacks(TICK);
        HANDLER.removeCallbacks(READ);
        readPending = false;
        MainActivity activity = owner;
        if (activity != null && activity.getLorieView() != null) activity.getLorieView().setLoupe(null, 0);
        if (blocker != null && blocker.getParent() instanceof FrameLayout) ((FrameLayout) blocker.getParent()).removeView(blocker);
        if (pill != null && pill.getParent() instanceof FrameLayout) ((FrameLayout) pill.getParent()).removeView(pill);
        blocker = null;
        pill = null;
        owner = null;
    }

    /** A finger at X, Y of the blocker (the chrome's root): the aim there, inside the place's picture. */
    private static void aimAt(float x, float y) {
        LorieView view = owner != null ? owner.getLorieView() : null;
        if (view == null) return;
        int[] off = offset(view);
        Rect viewport = view.getInputViewport();
        RectF source = view.getInputSourceRect();
        if (viewport.isEmpty() || source.isEmpty()) return;
        aimX = Math.max(source.left, source.left + (x - off[0] - viewport.left) * source.width() / viewport.width());
        aimY = source.top + (y - off[1] - viewport.top) * source.height() / viewport.height();
        layout();
    }

    private static void layout() {
        MainActivity activity = owner;
        LorieView view = activity != null ? activity.getLorieView() : null;
        if (!active || view == null || pill == null) return;
        Rect viewport = view.getInputViewport();
        RectF source = view.getInputSourceRect();
        if (viewport.width() <= 0 || source.width() <= 0 || source.height() <= 0) return;
        // The aim inside the place's picture, far enough in for the loupe's pixels around it.
        float half = SOURCE / 2f;
        if (aimX < 0) {
            aimX = source.centerX();
            aimY = source.centerY();
        }
        aimX = Math.max(source.left + half, Math.min(source.right - half - 1, aimX));
        aimY = Math.max(source.top + half, Math.min(source.bottom - half - 1, aimY));
        float[] at = new float[2];
        if (!view.screenToView(aimX, aimY, at)) return;

        float density = activity.getResources().getDisplayMetrics().density;
        int w = pill.getWidth(), h = pill.getHeight();
        if (w <= 0 || h <= 0) {   // not laid out yet
            pill.measure(View.MeasureSpec.UNSPECIFIED, View.MeasureSpec.makeMeasureSpec(Math.round(PILL_DP * density),
                    View.MeasureSpec.EXACTLY));
            w = pill.getMeasuredWidth();
            h = pill.getMeasuredHeight();
        }
        // Only touches on the place need an offset to keep the sample visible.
        // While dragging the pill, never flip it across the finger or constrain
        // the entire readout to the viewport (which may be narrower than it).
        float x = at[0] - h / 2f;
        float y = at[1] - h / 2f;
        if (!direct) {
            int gap = Math.round(GAP_DP * density);
            y = at[1] - gap - h;
            if (y < viewport.top) y = at[1] + gap + Math.round(16 * density);
        }
        // Move the readout to the other side when it runs out of room.
        // Leave it there until the opposite edge to avoid flipping back and forth.
        boolean reverse = pill.getLayoutDirection() == View.LAYOUT_DIRECTION_RTL;
        if (at[0] < w - h / 2f && x + w <= view.getWidth()) reverse = false;
        else if (x + w > view.getWidth() && at[0] >= w - h / 2f) reverse = true;
        pill.setLayoutDirection(reverse ? View.LAYOUT_DIRECTION_RTL : View.LAYOUT_DIRECTION_LTR);
        if (reverse) x -= w - h;
        x = Math.max(0, Math.min(view.getWidth() - w, x));
        y = Math.max(0, Math.min(view.getHeight() - h, y));

        int[] off = offset(view);
        pill.setTranslationX(x + off[0]);
        pill.setTranslationY(y + off[1]);
        pill.setVisibility(View.VISIBLE);

        // The loupe exactly under the ring: the pill's round end, as high as the pill.
        int rx = Math.round(x) + (reverse ? w - h : 0), ry = Math.round(y);
        int sx = (int) Math.floor(aimX) - SOURCE / 2, sy = (int) Math.floor(aimY) - SOURCE / 2;   // centre: the aim's pixel
        view.setLoupe(new int[] {sx, sy, SOURCE, SOURCE, rx, ry, h, h}, h / 2);
        loupeAt[0] = rx + h / 2;
        loupeAt[1] = ry + h / 2;
        // Throttle instead of postponing every read until the finger stops.
        if (!readPending) {
            readPending = true;
            HANDLER.postDelayed(READ, 48);
        }
    }

    /** The colour under the loupe's centre, read back from the X view's surface (PixelCopy): Studio's pixel itself,
     *  drawn as a square many pixels wide, at full brightness. */
    private static void readColor() {
        readPending = false;
        MainActivity activity = owner;
        LorieView view = activity != null ? activity.getLorieView() : null;
        if (!active || view == null || reading) return;
        int x = loupeAt[0], y = loupeAt[1];
        if (x <= 0 || y <= 0 || x >= view.getWidth() || y >= view.getHeight()) return;
        Bitmap one = Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888);
        reading = true;
        try {
            PixelCopy.request(view, new Rect(x, y, x + 1, y + 1), one, result -> {
                reading = false;
                if (!active || result != PixelCopy.SUCCESS) return;
                show(one.getPixel(0, 0));
            }, HANDLER);
        } catch (IllegalArgumentException e) {   // (no surface yet)
            reading = false;
        }
    }

    private static void show(int color) {
        if (hexText == null) return;
        int r = Color.red(color), g = Color.green(color), b = Color.blue(color);
        hexText.setText(String.format(Locale.US, "#%02X%02X%02X", r, g, b));
        rgbText.setText(String.format(Locale.US, "R %d  G %d  B %d", r, g, b));
    }

    /** Where the X view is in the chrome's root (their coordinates differ by a status bar's height on the emulator). */
    private static int[] offset(LorieView view) {
        int[] a = new int[2], b = new int[2];
        view.getLocationInWindow(a);
        View root = pill != null && pill.getParent() instanceof View ? (View) pill.getParent() : null;
        if (root != null) root.getLocationInWindow(b);
        return new int[] {a[0] - b[0], a[1] - b[1]};
    }

    private static TextView text(MainActivity activity, String s, float sp, int color, boolean bold) {
        TextView t = new TextView(activity);
        t.setText(s);
        t.setTextColor(color);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        t.setSingleLine(true);
        t.setIncludeFontPadding(false);
        if (bold) t.setTypeface(Typeface.create(Typeface.DEFAULT, Typeface.BOLD));
        return t;
    }

    private static GradientDrawable round(int color, float radius) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(color);
        d.setCornerRadius(radius);
        return d;
    }

    /** The pill: filled except its round end, where the renderer's loupe shows through (a background there hid
     *  it), with a thin light edge. No shadow: it darkened the loupe through that hole. */
    private static final class Pill extends LinearLayout {
        private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG), edge = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path shape = new Path(), hole = new Path();

        Pill(MainActivity activity, float density) {
            super(activity);
            setWillNotDraw(false);
            fill.setColor(FILL);
            edge.setStyle(Paint.Style.STROKE);
            edge.setColor(EDGE);
            edge.setStrokeWidth(Math.max(1f, density));
        }

        float ringCenter(float w, float h) {
            return getLayoutDirection() == View.LAYOUT_DIRECTION_RTL ? w - h / 2f : h / 2f;
        }

        @Override protected void onDraw(Canvas c) {
            float w = getWidth(), h = getHeight(), r = h / 2f;
            shape.reset();
            shape.addRoundRect(new RectF(0, 0, w, h), r, r, Path.Direction.CW);
            hole.reset();
            hole.addCircle(ringCenter(w, h), r, r, Path.Direction.CW);
            Path body = new Path(shape);
            body.op(hole, Path.Op.DIFFERENCE);
            c.drawPath(body, fill);
            float e = edge.getStrokeWidth() / 2f;
            c.drawRoundRect(new RectF(e, e, w - e, h - e), r - e, r - e, edge);
        }
    }

    /** The loupe's frame, over the renderer's picture of it: a light ring with a dark edge, and the centre pixel's
     *  square outlined the same way. Clear inside (the X view shows through: the loupe is the renderer's). */
    private static final class Ring extends View {
        private final Paint light = new Paint(Paint.ANTI_ALIAS_FLAG), dark = new Paint(Paint.ANTI_ALIAS_FLAG),
                mark = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final float density;

        Ring(MainActivity activity, float density) {
            super(activity);
            this.density = density;
            light.setStyle(Paint.Style.STROKE);
            light.setColor(0xffffffff);
            light.setStrokeWidth(2f * density);
            dark.setStyle(Paint.Style.STROKE);
            dark.setColor(0x99000000);
            dark.setStrokeWidth(1f * density);
            mark.setStyle(Paint.Style.STROKE);
            mark.setColor(0xffffffff);
            mark.setStrokeWidth(1.25f * density);
        }

        @Override protected void onDraw(Canvas c) {
            float w = getWidth(), h = getHeight(), r = Math.min(w, h) / 2f;
            c.drawCircle(w / 2f, h / 2f, r - light.getStrokeWidth() / 2f, light);
            c.drawCircle(w / 2f, h / 2f, r - light.getStrokeWidth() - 0.5f * density, dark);
            // The centre pixel: the renderer draws pixel k of SOURCE over [k w / SOURCE, (k + 1) w / SOURCE].
            int k = SOURCE / 2;
            float x0 = k * w / SOURCE, x1 = (k + 1) * w / SOURCE, y0 = k * h / SOURCE, y1 = (k + 1) * h / SOURCE;
            float o = mark.getStrokeWidth() / 2f;
            c.drawRect(x0 - o - density, y0 - o - density, x1 + o + density, y1 + o + density, dark);
            c.drawRect(x0 - o, y0 - o, x1 + o, y1 + o, mark);
        }
    }
}

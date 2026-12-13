package player.studiodroid.overlay;

import player.studiodroid.BuildConfig;
import player.studiodroid.runtime.XServerService;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Rect;
import android.graphics.Shader;
import android.graphics.Typeface;
import android.util.TypedValue;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import com.termux.x11.LorieView;
import com.termux.x11.MainActivity;
import com.termux.x11.input.InputStub;

/**
 * Studio's sign-in page for a phone held upright. The page is one card with two columns (the Roblox Studio
 * logo, "Sign in" and its links on the left; "Use another device" with the QR code and quick sign-in code on
 * the right), made for a landscape desktop. The renderer draws the live page's pieces stacked and centred, all
 * at one size, on the card's own colour: the left column's logo, heading and subtitle (left-aligned on the
 * page) each centred on their own, its button and links (already centred) as they are, then the right column.
 * This view draws an "── or ──" divider between the columns and turns taps on any piece into one mouse click
 * at the same point of Studio's page (Sign in, Create one, Terms...).
 * Everything shown is still Studio's page: the QR code refreshes and the code is the real one.
 */
public final class SignInLayer extends View {
    /** The page's card colour (Studio's sign-in card), used around the columns so they read as one page. */
    static final int CARD = 0x121215;
    /** The smallest X screen while signing in on a phone with memory to spare: landscape. */
    private static final int SCREEN_W = 1920, SCREEN_H = 1080;

    /**
     * Sign-in X screen size ("WxH"): at least 1200x600 at Studio's DPI, wide enough (>= 1140) for its two-column
     * 880x494 card. On low-RAM phones just that, cutting framebuffer/llvmpipe memory; elsewhere never under
     * 1920x1080. A fixed 1920x1080 was too small for the card from 216 DPI up: "Loading sign-in…" for good.
     */
    static String screenSize(Context ctx) {
        int dpi = player.studiodroid.runtime.Runtime.studioDpi(ctx);
        int w = (Math.round(1200f * dpi / 96f) + 7) & ~7;
        int h = (Math.round(600f * dpi / 96f) + 7) & ~7;
        if (!player.studiodroid.runtime.Runtime.lowMemoryDevice(ctx)) {
            w = Math.max(w, SCREEN_W);
            h = Math.max(h, SCREEN_H);
        }
        return w + "x" + h;
    }
    private static final String TAG = "studio-droid-signin-layer";

    // The card's layout at 96 DPI (880 x 494), in card units {x, y, w, h}: the left column's logo, heading,
    // subtitle, and its centred rest (button, account line, Terms/Privacy); the right column's bordered box
    // with a margin around it. COLUMN is the left column's vertical extent.
    private static final float[][] PIECES = {
            {46, 38, 254, 48},      // ROBLOX Studio logo
            {44, 164, 98, 36},      // "Sign in"
            {44, 200, 257, 26},     // "Jump back into your experiences"
            {24, 238, 368, 224},    // Sign in button, "Don't have an account? Create one", Terms, Privacy
    };
    private static final float[] RIGHT = {391, 24, 466, 446}, COLUMN = {24, 470};
    private static final float BOX_INSET = 24, BOX_WIDTH = 418;

    private final Rect[] src = new Rect[PIECES.length + 1], dst = new Rect[PIECES.length + 1];
    private final Rect leftDst = new Rect();   // the left column's area on screen (empty: not laid out)
    private float dividerTop, dividerBottom, lineLeft, lineRight;
    private final Paint text = new Paint(Paint.ANTI_ALIAS_FLAG), line = new Paint(Paint.ANTI_ALIAS_FLAG);
    private float downX, downY;
    private boolean tapping;

    private SignInLayer(Context ctx) {
        super(ctx);
        setTag(TAG);
        setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        text.setColor(0xF0FFFFFF);
        text.setTextAlign(Paint.Align.CENTER);
        text.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        text.setTextSize(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 15, ctx.getResources().getDisplayMetrics()));
        text.setLetterSpacing(0.04f);
        line.setStrokeWidth(Math.max(1f, ctx.getResources().getDisplayMetrics().density));
    }

    /** Lays the page out for {@code card} ("signin X Y W H" from fill.py), or shows the whole screen without it. */
    static void apply(MainActivity activity, int[] card) {
        LorieView view = activity.getLorieView();
        if (!(view.getParent() instanceof ViewGroup))
            return;
        ViewGroup parent = (ViewGroup) view.getParent();
        SignInLayer layer = parent.findViewWithTag(TAG);
        Rect area = view.getAvailableRect();
        // Debug builds: "X Y" in tmp/studio-droid-signin-debug shows the X screen 1:1 from that point instead
        // (for measuring Studio's page).
        if (BuildConfig.DEBUG) {
            try {
                String[] at = new String(java.nio.file.Files.readAllBytes(new java.io.File(
                        XServerService.tmpDir(activity), "studio-droid-signin-debug").toPath())).trim().split("\\s+");
                view.setRegions(null);
                int x = Integer.parseInt(at[0]), y = Integer.parseInt(at[1]);
                String[] size = screenSize(activity).split("x");
                int w = Math.min(area.width(), Integer.parseInt(size[0]) - x);
                int h = Math.min(area.height(), Integer.parseInt(size[1]) - y);
                view.setCrop(x, y, w, h, new Rect(area.left, area.top, area.left + w, area.top + h));
                return;
            } catch (Exception ignored) {
            }
        }
        if (card == null || card[2] <= 0 || card[3] <= 0 || area.width() < 1 || area.height() < 1) {
            // Until fill.py has found the page: Studio's desktop picture, whole.
            view.setRegions(null);
            view.setCrop(0, 0, 0, 0, new Rect());
            view.setClearColor(CARD);
            if (layer != null)
                layer.leftDst.setEmpty();
            return;
        }
        if (layer == null) {
            layer = new SignInLayer(activity);
            parent.addView(layer, parent.indexOfChild(view) + 1, view.getLayoutParams());
        }
        layer.layout(view, card, area);
    }

    /** Back to the normal single picture (leaving sign-in). */
    static void clear(MainActivity activity) {
        LorieView view = activity.getLorieView();
        view.setRegions(null);
        view.setClearColor(0);
        if (view.getParent() instanceof ViewGroup) {
            ViewGroup parent = (ViewGroup) view.getParent();
            View layer = parent.findViewWithTag(TAG);
            if (layer != null)
                parent.removeView(layer);
        }
    }

    /** Removes a lingering sign-in overlay if still attached outside sign-in mode. */
    static void clearIfPresent(MainActivity activity) {
        LorieView view = activity.getLorieView();
        if (view != null && view.getParent() instanceof ViewGroup
                && ((ViewGroup) view.getParent()).findViewWithTag(TAG) != null)
            clear(activity);
    }

    private void layout(LorieView view, int[] card, Rect area) {
        // On a tablet in landscape, Studio's two-column sign-in card fits naturally side-by-side; stacking it
        // vertically overflows the short height and cuts off the title. (Phones keep the stacked layout.)
        if (area.width() > area.height() && player.studiodroid.runtime.Runtime.isTablet(getContext())) {
            float margin = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, 24, getResources().getDisplayMetrics());
            float k = Math.min((area.width() - 2 * margin) / Math.max(1f, (float) card[2]),
                    (area.height() - 2 * margin) / Math.max(1f, (float) card[3]));
            int w = Math.max(1, Math.round(card[2] * k)), h = Math.max(1, Math.round(card[3] * k));
            int left = Math.round(area.left + (area.width() - w) / 2f);
            int top = Math.round(area.top + (area.height() - h) / 2f);
            src[0] = new Rect(card[0], card[1], card[0] + card[2], card[1] + card[3]);
            dst[0] = new Rect(left, top, left + w, top + h);
            for (int i = 1; i < dst.length; i++) {
                src[i] = null;
                dst[i] = null;
            }
            leftDst.setEmpty();
            view.setClearColor(CARD);
            view.setRegions(null);
            view.setCrop(card[0], card[1], card[2], card[3], dst[0]);
            view.setCursorHidden(true);
            invalidate();
            return;
        }
        float u = card[2] / 880f;   // X pixels per card unit
        float column = COLUMN[1] - COLUMN[0];
        float gap = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, 52, getResources().getDisplayMetrics());
        float margin = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, 8, getResources().getDisplayMetrics());
        // One scale for both columns (the same text size), as large as the space allows.
        float k = Math.min((area.width() - 2 * margin) / (RIGHT[2] * u),
                (area.height() - 2 * margin - gap) / ((column + RIGHT[3]) * u));
        float width = RIGHT[2] * u * k, total = (column + RIGHT[3]) * u * k + gap;
        float cx = area.left + area.width() / 2f;
        int x = Math.round(cx - width / 2);
        int y = Math.round(area.top + (area.height() - total) / 2);
        // The left column's pieces keep the page's spacing, each centred on the screen.
        for (int i = 0; i < PIECES.length; i++) {
            float[] r = PIECES[i];
            src[i] = src(card, u, r);
            int w = Math.round(r[2] * u * k), top = Math.round(y + (r[1] - COLUMN[0]) * u * k);
            int left = Math.round(cx - w / 2f);
            dst[i] = new Rect(left, top, left + w, top + Math.round(r[3] * u * k));
        }
        leftDst.set(x, y, x + Math.round(width), y + Math.round(column * u * k));
        dividerTop = leftDst.bottom;
        dividerBottom = leftDst.bottom + gap;
        int n = PIECES.length;
        src[n] = src(card, u, RIGHT);
        dst[n] = new Rect(x, Math.round(dividerBottom), x + Math.round(width), Math.round(dividerBottom + RIGHT[3] * u * k));
        // The divider spans the QR code's box.
        lineLeft = x + BOX_INSET * u * k;
        lineRight = x + (BOX_INSET + BOX_WIDTH) * u * k;
        view.setClearColor(CARD);
        // The renderer's crop is the button's piece (the main tap target); the rest are extra regions.
        Rect main = src[3];
        view.setCrop(main.left, main.top, main.width(), main.height(), dst[3]);
        int[] regions = new int[n * 8];
        int at = 0;
        for (int i = 0; i <= n; i++) {
            if (i == 3)
                continue;
            int[] g = {src[i].left, src[i].top, src[i].width(), src[i].height(),
                    dst[i].left, dst[i].top, dst[i].width(), dst[i].height()};
            System.arraycopy(g, 0, regions, at, 8);
            at += 8;
        }
        view.setRegions(regions);
        view.setCursorHidden(true);
        invalidate();
    }

    private static Rect src(int[] card, float u, float[] r) {
        return new Rect(Math.round(card[0] + r[0] * u), Math.round(card[1] + r[1] * u),
                Math.round(card[0] + (r[0] + r[2]) * u), Math.round(card[1] + (r[1] + r[3]) * u));
    }

    @Override
    protected void onDraw(Canvas c) {
        if (leftDst.isEmpty())
            return;
        float cy = (dividerTop + dividerBottom) / 2, cx = (lineLeft + lineRight) / 2;
        float half = text.measureText("or") / 2 + TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, 14,
                getResources().getDisplayMetrics());
        // Thin grey lines that fade out towards their outer ends.
        line.setShader(new LinearGradient(lineLeft, cy, cx - half, cy, 0x00FFFFFF, 0x47FFFFFF, Shader.TileMode.CLAMP));
        c.drawLine(lineLeft, cy, cx - half, cy, line);
        line.setShader(new LinearGradient(cx + half, cy, lineRight, cy, 0x47FFFFFF, 0x00FFFFFF, Shader.TileMode.CLAMP));
        c.drawLine(cx + half, cy, lineRight, cy, line);
        Paint.FontMetrics m = text.getFontMetrics();
        c.drawText("or", cx, cy - (m.ascent + m.descent) / 2, text);
    }

    @Override
    public boolean onTouchEvent(MotionEvent e) {
        float slop = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, 10, getResources().getDisplayMetrics());
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                downX = e.getX();
                downY = e.getY();
                tapping = true;
                return true;
            case MotionEvent.ACTION_MOVE:
                if (Math.hypot(e.getX() - downX, e.getY() - downY) > slop)
                    tapping = false;
                return true;
            case MotionEvent.ACTION_UP:
                if (tapping)
                    click(downX, downY);
                tapping = false;
                return true;
            case MotionEvent.ACTION_CANCEL:
                tapping = false;
                return true;
        }
        return true;
    }

    /** One left click on Studio's page where the finger tapped (a mouse click, so it is never doubled). */
    private void click(float x, float y) {
        int hit = -1;
        for (int i = 0; i < dst.length; i++)
            if (dst[i] != null && dst[i].contains((int) x, (int) y)) { hit = i; break; }
        if (hit < 0)
            return;
        Rect from = src[hit], to = dst[hit];
        float sx = from.left + (x - to.left) * from.width() / (float) to.width();
        float sy = from.top + (y - to.top) * from.height() / (float) to.height();
        if (!(getContext() instanceof MainActivity))
            return;
        LorieView view = ((MainActivity) getContext()).getLorieView();
        view.sendMouseEvent(sx, sy, InputStub.BUTTON_UNDEFINED, false, false);
        view.sendMouseEvent(sx, sy, InputStub.BUTTON_LEFT, true, false);
        view.sendMouseEvent(sx, sy, InputStub.BUTTON_LEFT, false, false);
    }
}

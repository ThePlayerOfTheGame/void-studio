package player.studiodroid.overlay;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.view.MotionEvent;
import android.view.View;
import player.studiodroid.ui.StudioTheme;

/**
 * The thin handle between Explorer and Properties while they share a window (combined): dragged up or down it moves
 * Studio's own splitter between them (the app presses and moves the mouse on it, as on a desktop). Separating them is
 * done by dragging a tab out of the group. Drawn thin (a 2 dp line and a grip) over a touch strip a finger can find.
 */
public class SplitHandle extends View {
    public interface Listener {
        /** A drag on the handle began (true), moved by DY phone pixels from where it began, or ended (false). */
        void drag(boolean down, float dy, boolean up);
    }

    private final Paint barBgPaint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.DITHER_FLAG);
    private final Paint topBorderPaint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.DITHER_FLAG);
    private final Paint bottomBorderPaint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.DITHER_FLAG);
    private final Paint gripPaint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.DITHER_FLAG);
    private final Paint gripActivePaint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.DITHER_FLAG);
    private final Paint press = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.DITHER_FLAG);
    private final RectF r = new RectF();
    private final float density;
    private Listener listener;
    private float startY;
    private float lineFraction = 0.5f;
    private float barThicknessDp = 8f;
    private boolean dragging;
    private boolean dark = true;

    public SplitHandle(Context context) {
        super(context);
        density = context.getResources().getDisplayMetrics().density;
        dark = StudioTheme.dark(context);
        updateThemeColors();
        setWillNotDraw(false);
        setContentDescription("Explorer and Properties divider");
    }

    public void setListener(Listener listener) {
        this.listener = listener;
    }

    public void setDark(boolean dark) {
        if (this.dark != dark) {
            this.dark = dark;
            updateThemeColors();
            invalidate();
        }
    }

    public void setBarThickness(float dp) {
        if (barThicknessDp != dp) {
            barThicknessDp = dp;
            invalidate();
        }
    }

    private void updateThemeColors() {
        if (dark) {
            // Sleek Studio dark neutral grey (bg3 / raised tone)
            barBgPaint.setColor(0xFF282A32);
            topBorderPaint.setColor(0xFF383B46);
            bottomBorderPaint.setColor(0xFF191A1F);
            gripPaint.setColor(0xFF6A6F81);          // Studio Gray_600 dimmed mark
            gripActivePaint.setColor(0xFF9EA5BA);    // Lit up on drag/touch
            press.setColor(0x2235B5FF);              // Subtle Studio accent blue wash
        } else {
            // Sleek Studio light neutral grey
            barBgPaint.setColor(0xFFE8E9EC);
            topBorderPaint.setColor(0xFFD6D8DE);
            bottomBorderPaint.setColor(0xFFCCD0D7);
            gripPaint.setColor(0xFF8E929E);          // Studio light dimmed grip
            gripActivePaint.setColor(0xFF5A5E6B);    // Lit up on drag/touch
            press.setColor(0x18000000);              // Subtle wash
        }
    }

    /** Vertical position of the drawn line and pill inside this view (0.5 = centred; higher keeps touches above a toolbar). */
    public void setLineFraction(float fraction) {
        if (lineFraction != fraction) {
            lineFraction = fraction;
            invalidate();
        }
    }

    @Override
    protected void onDraw(Canvas c) {
        float w = getWidth(), h = getHeight();
        if (w <= 0 || h <= 0) return;
        float mid = h * lineFraction;
        float barTop, barBottom;
        if (lineFraction > 0.75f) {
            // Pinned to the bottom of the view (e.g. outputHandle sitting right above Output's toolbar)
            barBottom = h;
            barTop = h - Math.round(barThicknessDp * density);
            mid = (barTop + barBottom) / 2f;
        } else {
            // Centered around mid
            float half = Math.round(barThicknessDp * density) / 2f;
            barTop = mid - half;
            barBottom = mid + half;
        }

        // 1. Draw smooth grey bar background
        c.drawRect(0, barTop, w, barBottom, barBgPaint);

        // 2. Draw subtle top border hairline (1 dp)
        c.drawRect(0, barTop, w, barTop + density, topBorderPaint);

        // 3. Draw subtle bottom border hairline (1 dp)
        c.drawRect(0, barBottom - density, w, barBottom, bottomBorderPaint);

        // 4. Interactive highlight wash when dragging
        if (dragging) {
            c.drawRect(0, barTop, w, barBottom, press);
        }

        // 5. The grip in the middle: a smooth rounded pill.
        float pillW = 36 * density;
        float pillH = 4 * density;
        r.set(w / 2f - pillW / 2f, mid - pillH / 2f, w / 2f + pillW / 2f, mid + pillH / 2f);
        c.drawRoundRect(r, pillH / 2f, pillH / 2f, dragging ? gripActivePaint : gripPaint);
    }

    @Override
    public boolean onTouchEvent(MotionEvent e) {
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                startY = e.getRawY();
                dragging = true;
                if (listener != null) listener.drag(true, 0, false);
                invalidate();
                return true;
            case MotionEvent.ACTION_MOVE:
                if (dragging && listener != null) listener.drag(false, e.getRawY() - startY, false);
                return true;
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL:
                if (dragging && listener != null) listener.drag(false, e.getRawY() - startY, true);
                dragging = false;
                invalidate();
                return true;
        }
        return true;
    }
}

package player.studiodroid.overlay;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.view.View;

/**
 * Studio's drop preview while a panel is dragged over another (Qtitan's docking, as Studio 0.746-0.748 draws it: it
 * shows no dock markers, its arrow markers are off): where the panel would go, outlined in a solid 5 px #989898 band
 * over a dark (15, 16, 19) fill that hides what is under it. Dropped as a tab, the outline has a tab at its bottom left
 * (85 x 18 px, the band around it). Measured on the emulator (2026-11-21) from a real drag of one floating panel over
 * another (studiomenu.dll "tool docking" turned Qtitan's drag docking on for it): the band at x 65-69 / y 5-9, the tab
 * from x 65 to 150 and 18 px below the outline's bottom edge.
 *
 * Sizes are Studio's pixels; {@link #show} takes the scale the panels are drawn at (phone pixels per Studio pixel).
 */
public class DockPreview extends View {
    private static final float BAND = 5f, TAB_W = 85f, TAB_H = 18f;
    private static final int OUTLINE = 0xFF989898, FILL = 0xFF0F1013;

    private final Paint band = new Paint(Paint.ANTI_ALIAS_FLAG), fill = new Paint();
    private final RectF area = new RectF();
    private final Path path = new Path();
    private boolean tab;
    private float scale = 1f;

    public DockPreview(Context context) {
        super(context);
        band.setStyle(Paint.Style.STROKE);
        band.setColor(OUTLINE);
        band.setStrokeJoin(Paint.Join.MITER);
        fill.setColor(FILL);
        setWillNotDraw(false);
        setClickable(false);
    }

    /** The preview at LEFT, TOP, RIGHT, BOTTOM (this view's pixels), as a tab (TAB) or as a docked area. */
    public void show(float left, float top, float right, float bottom, boolean tab, float scale) {
        area.set(left, top, right, bottom);
        this.tab = tab;
        this.scale = scale > 0.1f ? scale : 1f;
        setVisibility(VISIBLE);
        invalidate();
    }

    public void hide() {
        if (getVisibility() != GONE) setVisibility(GONE);
    }

    @Override
    protected void onDraw(Canvas canvas) {
        if (area.isEmpty()) return;
        float b = BAND * scale, half = b / 2f;
        float l = area.left + half, t = area.top + half, r = area.right - half, bt = area.bottom - half;
        path.reset();
        if (tab) {
            // The outline's bottom edge stops short of the left: the tab hangs below it there.
            float tabBottom = bt, edge = bt - TAB_H * scale, tabRight = Math.min(r, l + TAB_W * scale - b);
            path.moveTo(l, t);
            path.lineTo(r, t);
            path.lineTo(r, edge);
            path.lineTo(tabRight, edge);
            path.lineTo(tabRight, tabBottom);
            path.lineTo(l, tabBottom);
            path.close();
        } else {
            path.addRect(l, t, r, bt, Path.Direction.CW);
        }
        canvas.drawPath(path, fill);
        band.setStrokeWidth(b);
        canvas.drawPath(path, band);
    }
}

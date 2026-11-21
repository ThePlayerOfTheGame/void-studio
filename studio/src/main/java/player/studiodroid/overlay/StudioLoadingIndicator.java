package player.studiodroid.overlay;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.os.SystemClock;
import android.view.View;

/**
 * Studio's own "loading" mark: DeveloperFramework's UI/Components/LoadingIndicator, the three squares a widget shows
 * while it waits on the network, drawn the same way. Read from the Toolbox plugin's bytecode (Studio 0.748, Luau
 * bytecode version 14; DeveloperFramework/UI/Components/LoadingIndicator and its style, Style/Themes/DarkTheme and
 * LightTheme, Style/Colors, Style/ColorSystem, Style/Themes/FoundationDark):
 * <ul>
 * <li>box 92 x 24 (style Size), three Frames in a centred horizontal UIListLayout, Padding 3/13 of the box's width;
 * <li>each block 2/13 of the width wide and 0.6 of the height tall; the animating one
 *     0.6 + (1 - 0.6) * |sinTime| tall and StartColor:Lerp(EndColor, |sinTime|);
 * <li>state starts at time = pi/2, sinTime = 1, block 1; each RenderStepped time += dt, sinTime = sin(time * 5),
 *     and the next block (index % 3 + 1) takes over when sinTime crosses zero;
 * <li>StartColor = DimmedText, EndColor = DialogMainButtonSelected (Blue_700 #335FFF).
 * </ul>
 * Checked against Studio's own, drawn in the Toolbox's sections on the POCO F1 (2026-11-21): blocks 36 px wide with
 * 53 px gaps at the panel's 2.54x (2/13 and 3/13 of 92), idle ones 46 px tall (0.6 of a 30 px box: the Toolbox gives
 * it 92 x 30, not the style's 24) in Gray_600 #6A6F81 in the dark theme too (the Foundation theme's DimmedText, not
 * the legacy DarkTheme's lightened black), the animating one (56, 96, 243) at 90% towards #335FFF.
 * The app shows it over a panel's tab while Studio is still making that panel (the Toolbox took 4-5 s in a new
 * Studio on the POCO F1), so the tab is never an empty black screen.
 */
public class StudioLoadingIndicator extends View {
    private static final float BOX_W = 92f, BOX_H = 30f;
    private static final int DIM_DARK = 0xFF6A6F81, DIM_LIGHT = 0xFF6A6F81, SELECTED = 0xFF335FFF;

    private final Paint paint = new Paint();
    private float time = (float) (Math.PI / 2), sinTime = 1f;
    private int block = 1;   // 1..3, as the Luau component counts
    private long last;
    private boolean dark = true;
    private int background = 0xFF191A1F;
    /** Phone pixels per Studio (X) pixel: the scale the app draws the panel at. */
    private float scale = 2.5f;

    public StudioLoadingIndicator(Context context) {
        super(context);
        paint.setAntiAlias(false);
    }

    /** The theme's colours and the scale the panel is drawn at (phone pixels per Studio pixel). */
    public void configure(boolean dark, int background, float scale) {
        this.dark = dark;
        this.background = background;
        if (scale > 0.5f) this.scale = scale;
        invalidate();
    }

    @Override
    protected void onVisibilityChanged(View changedView, int visibility) {
        super.onVisibilityChanged(changedView, visibility);
        if (visibility == VISIBLE) {   // from the start each time it comes up, as a newly mounted component
            time = (float) (Math.PI / 2);
            sinTime = 1f;
            block = 1;
            last = 0;
            postInvalidateOnAnimation();
        }
    }

    private void step() {
        long now = SystemClock.uptimeMillis();
        float dt = last == 0 ? 0f : Math.min(0.1f, (now - last) / 1000f);
        last = now;
        time += dt;
        float next = (float) Math.sin(time * 5);
        // updateAnimation: the next block when the sine crosses zero, either way.
        if ((sinTime >= 0 && next < 0) || (sinTime < 0 && next >= 0)) block = block % 3 + 1;
        sinTime = next;
    }

    private static int lerp(int a, int b, float t) {
        int r = Math.round(((a >> 16) & 255) + (((b >> 16) & 255) - ((a >> 16) & 255)) * t);
        int g = Math.round(((a >> 8) & 255) + (((b >> 8) & 255) - ((a >> 8) & 255)) * t);
        int bl = Math.round((a & 255) + ((b & 255) - (a & 255)) * t);
        return 0xFF000000 | (r << 16) | (g << 8) | bl;
    }

    @Override
    protected void onDraw(Canvas canvas) {
        canvas.drawColor(background);
        if (getVisibility() != VISIBLE) return;
        step();
        float w = BOX_W * scale, h = BOX_H * scale;
        float left = (getWidth() - w) / 2f, top = (getHeight() - h) / 2f;
        float blockW = w * 2f / 13f, gap = w * 3f / 13f;
        float x = left + (w - (3 * blockW + 2 * gap)) / 2f;   // the layout's content, centred in the box
        float alpha = Math.abs(sinTime);
        int start = dark ? DIM_DARK : DIM_LIGHT;
        for (int i = 1; i <= 3; i++) {
            float size = 0.6f;
            int color = start;
            if (i == block) {
                size += (1f - size) * alpha;
                color = lerp(start, SELECTED, alpha);
            }
            float bh = h * size, y = top + (h - bh) / 2f;   // VerticalAlignment Center
            paint.setColor(color);
            canvas.drawRect(Math.round(x), Math.round(y), Math.round(x + blockW), Math.round(y + bh), paint);
            x += blockW + gap;
        }
        postInvalidateOnAnimation();   // RenderStepped
    }
}

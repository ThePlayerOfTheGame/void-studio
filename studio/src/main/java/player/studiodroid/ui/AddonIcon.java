package player.studiodroid.ui;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;

/**
 * Draws the Community Add-ons icon: a clean jigsaw puzzle piece with a "+" badge
 * in the bottom-right corner. Used in both the Plugins ribbon and the in-Studio Add-ons tab.
 */
public final class AddonIcon {
    private AddonIcon() {}

    public static Bitmap bitmap(Context ctx, int sizePx, boolean dark) {
        int s = Math.max(24, sizePx);
        Bitmap bmp = Bitmap.createBitmap(s, s, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(bmp);
        float f = s / 48f;

        int pieceColor = dark ? 0xffe4e6eb : 0xff2f343d;
        int badgeColor = 0xff39c582;
        int plusColor = Color.WHITE;

        Paint piecePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        piecePaint.setStyle(Paint.Style.FILL);
        piecePaint.setColor(pieceColor);

        // Main puzzle body (shifted slightly up-left to leave crisp room for the bottom-right "+" badge).
        float l = 6f * f, t = 12f * f, r = 32f * f, b = 38f * f;
        float rad = 3.5f * f;
        Path p = new Path();
        p.addRoundRect(new RectF(l, t, r, b), rad, rad, Path.Direction.CW);
        // Top outward puzzle knob
        p.addCircle(19f * f, 10.5f * f, 4.6f * f, Path.Direction.CW);
        // Right outward puzzle knob
        p.addCircle(33.5f * f, 24.5f * f, 4.6f * f, Path.Direction.CW);
        c.drawPath(p, piecePaint);

        // Subtle left-side inward notch cutout for unmistakable puzzle silhouette
        Paint notchPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        notchPaint.setStyle(Paint.Style.FILL);
        notchPaint.setColor(Color.TRANSPARENT);
        notchPaint.setXfermode(new android.graphics.PorterDuffXfermode(android.graphics.PorterDuff.Mode.CLEAR));
        c.drawCircle(6.2f * f, 25f * f, 3.8f * f, notchPaint);

        // Clear halo behind the bottom-right "+" badge so it reads cleanly against the puzzle piece
        float cx = 36f * f, cy = 36f * f, br = 9.5f * f;
        c.drawCircle(cx, cy, br + 2.2f * f, notchPaint);

        // Solid green/accent circular badge with crisp white "+"
        Paint badgePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        badgePaint.setStyle(Paint.Style.FILL);
        badgePaint.setColor(badgeColor);
        c.drawCircle(cx, cy, br, badgePaint);

        Paint plusPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        plusPaint.setStyle(Paint.Style.STROKE);
        plusPaint.setStrokeCap(Paint.Cap.ROUND);
        plusPaint.setStrokeWidth(2.8f * f);
        plusPaint.setColor(plusColor);
        float arm = 4.5f * f;
        c.drawLine(cx - arm, cy, cx + arm, cy, plusPaint);
        c.drawLine(cx, cy - arm, cx, cy + arm, plusPaint);

        return bmp;
    }
}

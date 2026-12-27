package player.studiodroid.settings;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.PorterDuff;
import android.graphics.PorterDuffColorFilter;
import android.graphics.drawable.Drawable;
import android.view.View;

import org.json.JSONArray;
import org.json.JSONException;

/** The little figures that stand for the assistants in Studio's 3D view. Made of rounded boxes only, so that Studio can
 *  draw the same ones without a picture (StudioDroidTouch.luau, sdAvatars): the shape itself is sent there. */
final class AiAvatar {
    /** Each box: middle X and Y, width, height, corner radius, degrees; in a square of 100. */
    private static final float[][][] SHAPES = {
            {{50, 50, 92, 92, 46, 0}},                                                                   // ball
            {{50, 50, 86, 86, 27, 0}},                                                                   // block
            {{50, 50, 100, 62, 31, 0}},                                                                  // pill
            {{50, 50, 72, 72, 17, 45}},                                                                  // diamond
            {{50, 50, 50, 86.6f, 2, 0}, {50, 50, 50, 86.6f, 2, 60}, {50, 50, 50, 86.6f, 2, 120}},                 // hexagon
            {{50, 61, 74, 74, 37, 0}, {50, 34.8f, 37, 37, 6, 45}},                                       // drop
            {{50, 66, 98, 44, 22, 0}, {36, 48, 46, 46, 23, 0}, {63, 42, 52, 52, 26, 0}},                 // cloud
            {{28, 28, 50, 50, 25, 0}, {72, 28, 50, 50, 25, 0}, {28, 72, 50, 50, 25, 0}, {72, 72, 50, 50, 25, 0},
                    {50, 50, 46, 46, 0, 0}},                                                             // clover
            {{50, 18, 36, 36, 18, 0}, {78, 34, 36, 36, 18, 0}, {78, 66, 36, 36, 18, 0}, {50, 82, 36, 36, 18, 0},
                    {22, 66, 36, 36, 18, 0}, {22, 34, 36, 36, 18, 0}, {50, 50, 62, 62, 31, 0}},          // flower
            {{50, 56, 54, 54, 6, 45}, {31, 37, 54, 54, 27, 0}, {69, 37, 54, 54, 27, 0}},                 // heart
            {},                                                                                          // its own logo
            {},                                                                                          // the same, with a face
    };
    static final String[] NAMES = {"Ball", "Block", "Pill", "Diamond", "Hexagon", "Drop", "Cloud", "Clover", "Flower", "Heart", "Logo", "Logo with eyes, hands and feet"};
    /** Not a figure: the assistant's logo itself. Studio gets it as a picture (AiAvatars.picture). */
    static final int ICON = SHAPES.length - 2, FACE = SHAPES.length - 1;
    /** Where the eyes are, from the middle. */
    static final float EYE_X = 11, EYE_Y = 0, EYE_W = 10, EYE_H = 25;

    private AiAvatar() {}

    /** The one the user gave it, or its own. */
    static int shape(Context ctx, AiAssistantCatalog.Assistant a) {
        int s = AiChat.prefs(ctx).getInt("avatar." + a.id, -1);
        if (s >= 0 && s < SHAPES.length) return s;
        switch (a.id) {
            case "claude": return 8;
            case "codex": return 6;
            case "agy": return 5;
            case "opencode": return 1;
            case "omp": return 4;
            case "copilot": return 2;
            case "grok": return 3;
            case "kimi": return 0;
            case "qwen": return 4;
            case "hermes": return 7;
            default: return 9;
        }
    }

    static int color(AiAssistantCatalog.Assistant a) {
        switch (a.id) {
            case "claude": return 0xffd97757;
            case "codex": return 0xff10a37f;
            case "agy": return 0xff2f7cf6;
            case "opencode": return 0xff8b5cf6;
            case "omp": return 0xfff08c00;
            case "copilot": return 0xff6e7bff;
            case "grok": return 0xff64748b;
            case "kimi": return 0xff1f9bd1;
            case "qwen": return 0xff7c4dff;
            case "hermes": return 0xffd4a017;
            default: return 0xfff0326e;
        }
    }

    static boolean isLogo(int shape) {
        return shape == ICON || shape == FACE;
    }

    static JSONArray json(int shape) throws JSONException {
        JSONArray all = new JSONArray();
        for (float[] box : SHAPES[shape]) {
            JSONArray b = new JSONArray();
            for (float v : box) b.put((double) v);
            all.put(b);
        }
        return all;
    }

    static void draw(Canvas c, Paint p, int shape, int color, float x, float y, float size) {
        c.save();
        c.translate(x, y);
        c.scale(size / 100, size / 100);
        p.setStyle(Paint.Style.FILL);
        p.setColor(color);
        for (float[] b : SHAPES[shape]) {
            c.save();
            c.rotate(b[5], b[0], b[1]);
            c.drawRoundRect(b[0] - b[2] / 2, b[1] - b[3] / 2, b[0] + b[2] / 2, b[1] + b[3] / 2, b[4], b[4], p);
            c.restore();
        }
        p.setColor(Color.WHITE);
        for (int side = -1; side <= 1; side += 2) {
            float ex = 50 + side * EYE_X, ey = 52 + EYE_Y;
            c.drawRoundRect(ex - EYE_W / 2, ey - EYE_H / 2, ex + EYE_W / 2, ey + EYE_H / 2, EYE_W / 2, EYE_W / 2, p);
        }
        c.restore();
    }

    /** The logo with a light or dark edge all round, so that it stands out on anything in the 3D view. */
    static Bitmap logo(Context ctx, AiAssistantCatalog.Assistant a, int size) {
        Bitmap plain = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888);
        Drawable d = ctx.getDrawable(a.icon).mutate();
        if (a.tinted) d.setTint(Color.WHITE);
        int edge = Math.round(size * 0.06f), in = Math.round(size * 0.09f);
        d.setBounds(in, in, size - in, size - in);
        d.draw(new Canvas(plain));
        Bitmap out = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(out);
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
        p.setColorFilter(new PorterDuffColorFilter(a.tinted ? 0xff18191c : Color.WHITE, PorterDuff.Mode.SRC_IN));
        for (int i = 0; i < 32; i++) {
            double way = Math.PI * 2 * i / 32;
            c.drawBitmap(plain, (float) Math.cos(way) * edge, (float) Math.sin(way) * edge, p);
        }
        c.drawBitmap(plain, 0, 0, null);
        plain.recycle();
        return out;
    }

    /** One of them, as a button. */
    static final class Picture extends View {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final float inset;
        private int shape, color;
        private Drawable logo;

        Picture(Context ctx, float insetPx) {
            super(ctx);
            inset = insetPx;
        }

        void show(int shape, int color, Drawable logo) {
            this.logo = logo;
            this.shape = shape;
            this.color = color;
            invalidate();
        }

        private void dot(Canvas c, float x, float y, float r) {
            paint.setColor(Color.WHITE);
            c.drawCircle(x, y, r * 1.4f, paint);
            paint.setColor(color);
            c.drawCircle(x, y, r, paint);
        }

        @Override
        protected void onDraw(Canvas c) {
            float size = Math.min(getWidth(), getHeight()) - 2 * inset;
            if (isLogo(shape) && logo != null) {
                float mid = getWidth() / 2f, half = getHeight() / 2f, k = size / 46;   // (Studio's measure: StudioDroidTouch.luau)
                if (shape == FACE) for (int side = -1; side <= 1; side += 2) dot(c, mid + side * 8 * k, half + 22 * k, 4 * k);
                int left = Math.round(mid - size / 2), top = Math.round(half - size / 2), s = Math.round(size);
                logo.setBounds(left, top, left + s, top + s);
                logo.draw(c);
                if (shape == FACE) for (int side = -1; side <= 1; side += 2) {
                    dot(c, mid + side * 23 * k, half + 4 * k, 4 * k);
                    float x = mid + side * 5 * k, y = half + k;
                    paint.setColor(0xff18191c);
                    c.drawRoundRect(x - 4 * k, y - 7.5f * k, x + 4 * k, y + 7.5f * k, 4 * k, 4 * k, paint);
                    paint.setColor(Color.WHITE);
                    c.drawRoundRect(x - 2.3f * k, y - 5.8f * k, x + 2.3f * k, y + 5.8f * k, 2.3f * k, 2.3f * k, paint);
                }
                return;
            }
            AiAvatar.draw(c, paint, shape, color, (getWidth() - size) / 2, (getHeight() - size) / 2, size);
        }
    }
}

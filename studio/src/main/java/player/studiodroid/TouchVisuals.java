package player.studiodroid;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.view.View;
import com.termux.x11.input.StudioControls;
import java.io.File;

/**
 * The game's thumbstick and jump button, drawn by the app in Play. They are driven by keys (Wine gives
 * Studio one finger), so the game's own never react; these follow the fingers at once, with Roblox's
 * own images (the installed Studio's ui/Input/TouchControlsSheetV2.png) and PlayerModule's behaviour:
 * a dynamic stick rests faintly bottom-left and jumps under the thumb, its knob follows within the
 * ring with a trail of dots; the jump button shows its pressed image while held. Touches pass through.
 */
final class TouchVisuals extends View {
    interface Mapper { float[] toView(float x, float y); }

    private final StudioControls controls;
    private final Mapper mapper;
    private Bitmap sheet;
    private final Paint paint = new Paint(Paint.FILTER_BITMAP_FLAG | Paint.ANTI_ALIAS_FLAG);
    private final RectF dst = new RectF();
    private final android.graphics.Rect src = new android.graphics.Rect();
    // Sprites on TouchControlsSheetV2 (x, y, w, h): ring, knob, trail dot, jump, jump pressed.
    private static final int[] RING = {1, 1, 144, 144}, KNOB = {146, 2, 120, 120}, DOT = {267, 1, 18, 18},
            JUMP = {1, 146, 144, 144}, JUMP_DOWN = {146, 146, 144, 144};

    TouchVisuals(Context ctx, StudioControls controls, Mapper mapper) {
        super(ctx);
        this.controls = controls;
        this.mapper = mapper;
        setClickable(false);
        setFocusable(false);
        setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        File versions = new File(Runtime.rootfs(ctx), "root/prefix/drive_c/users/user/AppData/Local/Roblox/Versions");
        File[] dirs = versions.listFiles(f -> f.isDirectory() && f.getName().startsWith("version-"));
        if (dirs != null) {
            java.util.Arrays.sort(dirs, (a, b) -> Long.compare(b.lastModified(), a.lastModified()));
            for (File dir : dirs) {
                sheet = BitmapFactory.decodeFile(new File(dir, "content/textures/ui/Input/TouchControlsSheetV2.png").getPath());
                if (sheet != null) break;
            }
        }
    }

    private void sprite(Canvas c, int[] r, float cx, float cy, float diameter, int alpha) {
        src.set(r[0], r[1], r[0] + r[2], r[1] + r[3]);
        dst.set(cx - diameter / 2, cy - diameter / 2, cx + diameter / 2, cy + diameter / 2);
        paint.setAlpha(alpha);
        c.drawBitmap(sheet, src, dst, paint);
    }

    /** A game-space length in this view's pixels. */
    private float length(float x, float y, float d) {
        float[] a = mapper.toView(x, y), b = mapper.toView(x + d, y);
        return Math.abs(b[0] - a[0]);
    }

    @Override
    protected void onDraw(Canvas c) {
        if (sheet == null) return;
        StudioControls.Rect stick = controls.stickRect(), jump = controls.jumpRect();
        float[] touch = controls.stickTouch();
        if (stick != null && stick.w > 0) {
            float[] at = touch != null ? touch : controls.stickRest();
            float cx = at[0], cy = at[1];
            float[] centre = mapper.toView(cx, cy);
            float ring = length(cx, cy, at[touch != null ? 4 : 2]);
            float knobSize = length(cx, cy, at[touch != null ? 5 : 3]);
            int idle = touch == null ? 90 : 255;
            sprite(c, RING, centre[0], centre[1], ring, idle);
            if (touch != null) {
                float[] knob = mapper.toView(touch[2], touch[3]);
                if (controls.dynamicStick()) {
                    // DynamicThumbstick's middle images: 10-unit dots between the ring and the knob.
                    for (int k = 1; k <= 6; k++) {
                        float t = k / 7f;
                        sprite(c, DOT, centre[0] + (knob[0] - centre[0]) * t,
                                centre[1] + (knob[1] - centre[1]) * t, ring * 10 / 74f, 200);
                    }
                }
                sprite(c, KNOB, knob[0], knob[1], knobSize, 255);
            } else {
                sprite(c, KNOB, centre[0], centre[1], knobSize, idle);
            }
        }
        if (jump != null && jump.w > 0) {
            float[] centre = mapper.toView(jump.x + jump.w / 2, jump.y + jump.h / 2);
            float size = length(jump.x, jump.y, jump.w);
            sprite(c, controls.jumpDown() ? JUMP_DOWN : JUMP, centre[0], centre[1], size, 255);
        }
    }
}

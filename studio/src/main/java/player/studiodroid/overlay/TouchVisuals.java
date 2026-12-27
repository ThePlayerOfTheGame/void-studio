package player.studiodroid.overlay;

import player.studiodroid.runtime.Runtime;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.LightingColorFilter;
import android.graphics.Paint;
import android.graphics.RectF;
import android.os.SystemClock;
import android.view.View;
import com.termux.x11.input.StudioControls;
import java.io.File;

/**
 * The dynamic thumbstick (and any jump button laid out with it) drawn by the app with Roblox's own images
 * (the installed Studio's ui/Input/TouchControlsSheetV2.png). The dynamic stick is PlayerModule's
 * DynamicThumbstick.lua (legacy style) 1:1: the same sprite, tints, sizes, middle-image layout, tweens and
 * background fade, in game units. The editor's camera stick is drawn this way; in Play the game draws its
 * own. Touches pass through.
 */
public final class TouchVisuals extends View {
    /** Game coordinates to this view's pixels, written into OUT ({x, y}). */
    public interface Mapper { void toView(float x, float y, float[] out); }

    private final StudioControls controls;
    private final Mapper mapper;
    private java.util.function.Supplier<android.graphics.Rect> clipProvider;
    private Bitmap sheet;

    public void setClipProvider(java.util.function.Supplier<android.graphics.Rect> clipProvider) {
        this.clipProvider = clipProvider;
    }
    private final Paint paint = new Paint(Paint.FILTER_BITMAP_FLAG | Paint.ANTI_ALIAS_FLAG);
    private final Paint shade = new Paint();
    private final RectF dst = new RectF();
    private final android.graphics.Rect src = new android.graphics.Rect();
    // Reused every frame: mapped points, and one tint filter per grey level (each is a native Skia object).
    private final float[] pa = new float[2], pb = new float[2], start = new float[2], end = new float[2];
    private final LightingColorFilter[] tints = new LightingColorFilter[256];
    // Sprites on TouchControlsSheetV2 (x, y, w, h): ring, knob, jump, jump pressed. DynamicThumbstick draws
    // its start, end and middle images all from RING (ImageRectOffset 1,1, ImageRectSize 144,144).
    private static final int[] RING = {1, 1, 144, 144}, KNOB = {146, 2, 120, 120},
            JUMP = {1, 146, 144, 144}, JUMP_DOWN = {146, 146, 144, 144};

    // DynamicThumbstick.lua constants.
    private static final float[] MIDDLE_TRANSPARENCIES = {1 - 0.89f, 1 - 0.70f, 1 - 0.60f, 1 - 0.50f,
            1 - 0.40f, 1 - 0.30f, 1 - 0.25f};
    private static final int NUM_MIDDLE_IMAGES = MIDDLE_TRANSPARENCIES.length;
    private static final float FADE_IN_OUT_MAX_ALPHA = 0.35f, SAFE_AREA_INSET_MAX = 100;
    private static final float FADE_TWEEN = 0.15f, FIRST_TOUCH_TWEEN = 0.5f;
    /** Fade the untouched resting thumbstick out after 5 seconds so it never sits over plugin panels like SBS. */
    private static final long IDLE_FADE_MS = 5000L;
    private static final float IDLE_FADE_SEC = 0.4f;

    /** A TweenService tween of one number: Quad Out (the first-touch tweens) or Quad InOut (the fades). */
    private static final class Tween {
        float from, to, duration;
        long start;
        boolean inOut, running;
        float value;

        Tween(float v) { value = v; }

        void play(float target, float seconds, boolean quadInOut) {
            from = value(); to = target; duration = seconds; inOut = quadInOut;
            start = SystemClock.uptimeMillis(); running = true;
        }

        void set(float v) { value = v; running = false; }

        float value() {
            if (!running) return value;
            float t = Math.min(1, (SystemClock.uptimeMillis() - start) / 1000f / duration);
            float e = inOut ? (t < 0.5f ? 2 * t * t : 1 - (-2 * t + 2) * (-2 * t + 2) / 2) : 1 - (1 - t) * (1 - t);
            value = from + (to - from) * e;
            if (t >= 1) running = false;
            return value;
        }
    }

    // The thumbstick's state, as DynamicThumbstick keeps it.
    private boolean isFirstTouch = true, isTouchActive, moveTouchFirstChanged;
    private int lastTouch;
    private float startX, startY, endX, endY;   // the start/end images' centres, game units
    private boolean placed;                     // positions set from a touch (else the resting corner)
    private final Tween startSize = new Tween(-1), endSize = new Tween(-1), endColor = new Tween(1),
            startT = new Tween(0), endT = new Tween(0), idleFade = new Tween(0);
    private final Tween[] middleT = new Tween[NUM_MIDDLE_IMAGES];
    private final boolean[] middleVisible = new boolean[NUM_MIDDLE_IMAGES];
    private final float[] middleX = new float[NUM_MIDDLE_IMAGES], middleY = new float[NUM_MIDDLE_IMAGES],
            middleSize = new float[NUM_MIDDLE_IMAGES];
    private boolean classicActive;
    private boolean lastJumpDown;
    private final Runnable idleFadeTask = this::onIdleFadeTimeout;

    private void onIdleFadeTimeout() {
        if (controls.stickTouch() != null || isTouchActive) return;
        idleFade.play(1, IDLE_FADE_SEC, true);
        postInvalidateOnAnimation();
    }

    private void scheduleIdleFade() {
        removeCallbacks(idleFadeTask);
        if (idleFade.value() < 1 && !idleFade.running)
            postDelayed(idleFadeTask, IDLE_FADE_MS);
    }

    private void wakeFromIdle() {
        removeCallbacks(idleFadeTask);
        idleFade.set(0);
    }

    @Override protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        if (getVisibility() == VISIBLE && controls.stickTouch() == null) scheduleIdleFade();
    }

    @Override protected void onDetachedFromWindow() {
        removeCallbacks(idleFadeTask);
        super.onDetachedFromWindow();
    }

    @Override protected void onVisibilityChanged(View changedView, int visibility) {
        super.onVisibilityChanged(changedView, visibility);
        if (visibility == VISIBLE) {
            if (controls.stickTouch() == null) scheduleIdleFade();
        } else {
            removeCallbacks(idleFadeTask);
        }
    }
    // The thumbstick frame's black background fade (longShowBackground / DoFadeInBackground).
    private long tweenInAlphaStart = -1, tweenOutAlphaStart = -1;
    private float fadeHalf, fadeBalance, frameTransparency = 1;
    private boolean fadedLandscape, fadedPortrait;

    public TouchVisuals(Context ctx, StudioControls controls, Mapper mapper) {
        super(ctx);
        this.controls = controls;
        this.mapper = mapper;
        setClickable(false);
        setFocusable(false);
        setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        shade.setColor(0xff000000);
        for (int i = 0; i < NUM_MIDDLE_IMAGES; i++) middleT[i] = new Tween(MIDDLE_TRANSPARENCIES[i]);
        File versions = new File(Runtime.rootfs(ctx), "root/prefix/drive_c/users/user/AppData/Local/Roblox/Versions");
        File[] dirs = versions.listFiles(f -> f.isDirectory() && f.getName().startsWith("version-"));
        if (dirs != null) {
            java.util.Arrays.sort(dirs, (a, b) -> Long.compare(b.lastModified(), a.lastModified()));
            for (File dir : dirs) {
                sheet = BitmapFactory.decodeFile(new File(dir, "content/textures/ui/Input/TouchControlsSheetV2.png").getPath());
                if (sheet != null) break;
            }
        }
        // (Not DynamicThumbstick's longShowBackground(), its dark area shown for 5 s as it is created: over the editor's
        // view, just as the loading cover lifted, it was a grey box that meant nothing. The first touch still shows it.)
    }

    private void sprite(Canvas c, int[] r, float cx, float cy, float diameter, int alpha) {
        sprite(c, r, cx, cy, diameter, alpha, 1);
    }

    /** One ImageLabel: {@code tint} is ImageColor3 as a grey level (it multiplies the image). */
    private void sprite(Canvas c, int[] r, float cx, float cy, float diameter, int alpha, float tint) {
        if (diameter <= 0 || alpha <= 0) return;
        src.set(r[0], r[1], r[0] + r[2], r[1] + r[3]);
        dst.set(cx - diameter / 2, cy - diameter / 2, cx + diameter / 2, cy + diameter / 2);
        paint.setAlpha(alpha);
        int g = Math.round(Math.max(0, Math.min(1, tint)) * 255);
        LightingColorFilter tintFilter = null;
        if (g != 255) {
            tintFilter = tints[g];
            if (tintFilter == null)
                tints[g] = tintFilter = new LightingColorFilter(0xff000000 | g << 16 | g << 8 | g, 0);
        }
        paint.setColorFilter(tintFilter);
        c.drawBitmap(sheet, src, dst, paint);
        paint.setColorFilter(null);
    }

    private static int alpha(float transparency) { return Math.round(255 * Math.max(0, Math.min(1, 1 - transparency))); }

    /** A game-space length in this view's pixels. */
    private float length(float x, float y, float d) {
        mapper.toView(x, y, pa);
        mapper.toView(x + d, y, pb);
        return Math.abs(pb[0] - pa[0]);
    }

    private void fadeFrame(float halfDuration, float balance) {
        fadeHalf = halfDuration;
        fadeBalance = balance;
        tweenInAlphaStart = SystemClock.uptimeMillis();
        tweenOutAlphaStart = -1;
    }

    /** DynamicThumbstick:FadeThumbstick: start 0, end 0.2, middles their transparencies, or all 1. */
    private void fadeThumbstick(boolean visible) {
        if (!visible && isTouchActive) return;
        if (isFirstTouch) return;
        startT.play(visible ? 0 : 1, FADE_TWEEN, true);
        endT.play(visible ? 0.2f : 1, FADE_TWEEN, true);
        for (int i = 0; i < NUM_MIDDLE_IMAGES; i++) middleT[i].play(visible ? MIDDLE_TRANSPARENCIES[i] : 1, FADE_TWEEN, true);
    }

    /** DynamicThumbstick:LayoutMiddleImages, in game units. */
    private void layoutMiddleImages(float sx, float sy, float ex, float ey, float s) {
        float thumbstickSize = 45 * s, thumbstickRingSize = 20 * s, size = 10 * s, spacing = (10 + 4) * s;
        float startDist = thumbstickSize / 2 + size;
        float vx = ex - sx, vy = ey - sy, length = (float) Math.hypot(vx, vy);
        float distAvailable = length - thumbstickRingSize / 2 - size;
        float dx = length > 0 ? vx / length : Float.NaN, dy = length > 0 ? vy / length : Float.NaN;
        if (spacing * NUM_MIDDLE_IMAGES < distAvailable) spacing = distAvailable / NUM_MIDDLE_IMAGES;
        for (int i = 0; i < NUM_MIDDLE_IMAGES; i++) {
            float distWithout = startDist + spacing * (i - 1), currentDist = startDist + spacing * i;
            if (distWithout < distAvailable && length > 0) {
                float exposed = Math.max(0, Math.min(1, 1 - (currentDist - distAvailable) / spacing));
                middleVisible[i] = true;
                middleX[i] = ex - dx * currentDist;
                middleY[i] = ey - dy * currentDist;
                middleSize[i] = size * exposed;
            } else {
                middleVisible[i] = false;
            }
        }
    }

    /** Follows the stick finger the way DynamicThumbstick's onStateChanged does. */
    private void track(float s, float frameW, float frameH) {
        float[] touch = controls.stickTouch();
        int touches = controls.stickTouches();
        if (touch != null && (!isTouchActive || touches != lastTouch)) {
            wakeFromIdle();
            lastTouch = touches;
            isTouchActive = true;
            if (isFirstTouch) {
                isFirstTouch = false;
                startSize.play(0, FIRST_TOUCH_TWEEN, false);
                endSize.play(45 * s, FIRST_TOUCH_TWEEN, false);
                endColor.play(0, FIRST_TOUCH_TWEEN, false);
            }
            moveTouchFirstChanged = true;
            // DoFadeInBackground: once per orientation.
            boolean landscape = frameW >= frameH;
            boolean faded = landscape ? fadedLandscape : fadedPortrait;
            if (landscape) fadedLandscape = true; else fadedPortrait = true;
            if (!faded) fadeFrame(0.3f, 0.5f);
        } else if (touch != null) {
            if (moveTouchFirstChanged && (touch[2] != touch[0] || touch[3] != touch[1])) {
                moveTouchFirstChanged = false;
                startX = endX = touch[0];
                startY = endY = touch[1];
                placed = true;
                fadeThumbstick(true);
                layoutMiddleImages(touch[0], touch[1], touch[0], touch[1], s);
            }
            // MoveStick only when the finger is off its start (direction.Magnitude > 0).
            if (!moveTouchFirstChanged && (touch[2] != touch[0] || touch[3] != touch[1])) {
                endX = touch[2];
                endY = touch[3];
                layoutMiddleImages(startX, startY, endX, endY, s);
            }
        } else if (isTouchActive) {
            isTouchActive = false;   // OnInputEnded
            fadeThumbstick(false);
            scheduleIdleFade();
        }
    }

    private boolean animating() {
        if (tweenInAlphaStart >= 0 || tweenOutAlphaStart >= 0) return true;
        if (startSize.running || endSize.running || endColor.running || startT.running || endT.running || idleFade.running)
            return true;
        for (Tween t : middleT) if (t.running) return true;
        return false;
    }

    /** Invalidates only when thumbstick or jump-button visuals could actually change. */
    public void invalidateIfChanged() {
        if (controls.stickTouch() != null || isTouchActive || classicActive
                || controls.stickTouches() != lastTouch
                || controls.jumpDown() != lastJumpDown
                || animating()) {
            invalidate();
        }
    }

    /** The unit startSize and endSize were last sized for. */
    private float sizedUnit = -1;

    /** A plugin's window is up (Plugins > Manage Plugins...): the stick's resting ring is not drawn over it. A finger
     *  on the stick still shows it. */
    private boolean restHidden;
    public void setRestHidden(boolean hidden) {
        if (hidden == restHidden) return;
        restHidden = hidden;
        postInvalidate();   // (asked from the overlay's thread)
    }

    private void drawDynamic(Canvas c) {
        float s = controls.unit(), w = controls.screenWidth(), h = controls.screenHeight();
        float[] rest = controls.stickRest();
        if (rest == null) return;
        if (restHidden && controls.stickTouch() == null) return;
        track(s, w, h);
        // ResizeThumbstick: the start image rests at the corner, 74 units, the end image 0.8 of 45 on it. Again when
        // the unit changes (DynamicThumbstick resizes on the screen's size too): first drawn while a place was opening,
        // when Studio's view was still small (296 x 114, a small-screen unit of 1), the stick kept half its size for
        // the whole session (POCO F1, 2026-11-21).
        if (startSize.value < 0 || (s != sizedUnit && !startSize.running)) startSize.set(isFirstTouch ? 74 * s : 0);
        if (endSize.value < 0 || (s != sizedUnit && !endSize.running)) endSize.set(45 * s * (isFirstTouch ? 0.8f : 1));
        sizedUnit = s;
        float sx = placed ? startX : rest[0], sy = placed ? startY : rest[1];
        float ex = placed ? endX : rest[0], ey = placed ? endY : rest[1];

        // The thumbstick frame: black, 0.4 of the width (landscape) from the left edge minus the safe-area
        // inset, from a third of the height down past the bottom; its transparency is the background fade.
        long now = SystemClock.uptimeMillis();
        if (tweenInAlphaStart >= 0) {
            float delta = (now - tweenInAlphaStart) / 1000f, fadeIn = fadeHalf * 2 * fadeBalance;
            frameTransparency = 1 - FADE_IN_OUT_MAX_ALPHA * Math.min(delta / fadeIn, 1);
            if (delta > fadeIn) { tweenOutAlphaStart = now; tweenInAlphaStart = -1; }
        } else if (tweenOutAlphaStart >= 0) {
            float delta = (now - tweenOutAlphaStart) / 1000f, fadeOut = fadeHalf * 2 - fadeHalf * 2 * fadeBalance;
            frameTransparency = 1 - FADE_IN_OUT_MAX_ALPHA + FADE_IN_OUT_MAX_ALPHA * Math.min(delta / fadeOut, 1);
            if (delta > fadeOut) tweenOutAlphaStart = -1;
        }
        if (frameTransparency < 1 && w > 0 && h > 0) {
            boolean portrait = w < h;
            float fx = -SAFE_AREA_INSET_MAX, fy = portrait ? h * 0.6f : h / 3;
            float fw = (portrait ? w : w * 0.4f) + SAFE_AREA_INSET_MAX, fh = (portrait ? h * 0.4f : h * 2 / 3f) + SAFE_AREA_INSET_MAX;
            mapper.toView(fx, fy, pa);
            mapper.toView(fx + fw, fy + fh, pb);
            shade.setAlpha(alpha(frameTransparency));
            c.drawRect(pa[0], pa[1], pb[0], pb[1], shade);
        }

        // ZIndex 9: the middle images (white), then ZIndex 10: start (black) and end, in creation order.
        for (int i = 0; i < NUM_MIDDLE_IMAGES; i++) {
            // Advance hidden dots' tweens too: a tween only stops running when read, and an unread one
            // kept animating() true, redrawing every display frame forever.
            int a = alpha(middleT[i].value());
            if (!middleVisible[i]) continue;
            float size = length(middleX[i], middleY[i], middleSize[i]);
            mapper.toView(middleX[i], middleY[i], pa);
            sprite(c, RING, pa[0], pa[1], size, a);
        }
        mapper.toView(sx, sy, start);
        mapper.toView(ex, ey, end);
        if (!placed && w > 0 && h > 0) {
            // At rest, all of the ring inside the picture: Roblox's corner is measured for a taller screen, and on a
            // phone on its side the low view cut the ring off at the left and bottom.
            float room = length(sx, sy, startSize.value()) / 2 + 8 * getResources().getDisplayMetrics().density;
            mapper.toView(0, 0, pa);
            mapper.toView(w, h, pb);
            float dx = Math.max(0, pa[0] + room - start[0]), dy = Math.min(0, pb[1] - room - start[1]);
            start[0] += dx; end[0] += dx;
            start[1] += dy; end[1] += dy;
        }
        float idleVis = 1 - idleFade.value();
        sprite(c, RING, start[0], start[1], length(sx, sy, startSize.value()), Math.round(alpha(startT.value()) * idleVis), 0);
        sprite(c, RING, end[0], end[1], length(ex, ey, endSize.value()), Math.round(alpha(endT.value()) * idleVis), endColor.value());
        if (animating()) postInvalidateOnAnimation();
    }

    @Override
    protected void onDraw(Canvas c) {
        if (sheet == null) return;
        android.graphics.Rect clip = clipProvider != null ? clipProvider.get() : null;
        int save = 0;
        if (clip != null && clip.width() > 0 && clip.height() > 0) {
            save = c.save();
            c.clipRect(clip);
        }
        try {
            StudioControls.Rect stick = controls.stickRect(), jump = controls.jumpRect();
            if (stick != null && stick.w > 0 && controls.dynamicStick()) {
                drawDynamic(c);
            } else if (stick != null && stick.w > 0) {
                // The classic TouchThumbstick: its ring, and the knob held within half its size.
                float[] touch = controls.stickTouch();
                if (touch != null) {
                    wakeFromIdle();
                    classicActive = true;
                } else if (classicActive) {
                    classicActive = false;
                    scheduleIdleFade();
                }
                float[] at = touch != null ? touch : controls.stickRest();
                float ring = length(at[0], at[1], at[touch != null ? 4 : 2]);
                float knobSize = length(at[0], at[1], at[touch != null ? 5 : 3]);
                mapper.toView(at[0], at[1], start);
                float idleVis = 1 - idleFade.value();
                int idle = Math.round((touch == null ? 90 : 255) * idleVis);
                sprite(c, RING, start[0], start[1], ring, idle);
                if (touch != null) mapper.toView(touch[2], touch[3], end);
                else { end[0] = start[0]; end[1] = start[1]; }
                sprite(c, KNOB, end[0], end[1], knobSize, touch != null ? 255 : idle);
                if (idleFade.running) postInvalidateOnAnimation();
            }
            boolean jumpDown = controls.jumpDown();
            lastJumpDown = jumpDown;
            if (jump != null && jump.w > 0) {
                float size = length(jump.x, jump.y, jump.w);
                mapper.toView(jump.x + jump.w / 2, jump.y + jump.h / 2, start);
                sprite(c, jumpDown ? JUMP_DOWN : JUMP, start[0], start[1], size, 255);
            }
        } finally {
            if (save != 0) c.restoreToCount(save);
        }
    }
}

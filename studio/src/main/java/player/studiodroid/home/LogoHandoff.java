package player.studiodroid.home;

import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.animation.ArgbEvaluator;
import android.animation.ValueAnimator;
import android.app.Activity;
import android.app.ActivityOptions;
import android.content.Intent;
import android.graphics.Canvas;
import android.graphics.Path;
import android.os.Bundle;
import android.os.SystemClock;
import android.provider.Settings;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.animation.LinearInterpolator;
import android.widget.FrameLayout;
import android.widget.ImageView;

import java.util.function.BooleanSupplier;

import player.studiodroid.R;
import player.studiodroid.ui.StudioTheme;

/**
 * The logo hand-off from the home screen to the Places screen.
 *
 * <p>Timeline: the home screen fades while its mark makes one quick hop from the corner to the middle
 * ({@link #HOP_MS}), then braces on landing, shrinking back a little while it swivels forward
 * ({@link #BRACE_MS}). Places is started as the mark lands and opens without a window animation behind
 * a cover with the same mark in the same place ({@link #arrive}); the cover finishes the brace, then
 * the mark punches through its ring ({@link #PUNCH_MS}) while Places shows through the ring's hole.
 *
 * <p>Both screens draw the mark with {@link #pose}, so the switch between them happens mid-motion.
 * The timings and shapes are all here; HomeActivity and PlacesActivity only call {@link #leave} and
 * {@link #arrive}.
 */
public final class LogoHandoff {
    private LogoHandoff() {}

    /** How much the mark grows on its way to the middle of the screen. */
    static final float SCALE = 1.25f;
    /** The timeline (ms): the hop, the brace on landing, and the punch through the ring. */
    static final long HOP_MS = 380, BRACE_MS = 110, TRIP_MS = HOP_MS + BRACE_MS, PUNCH_MS = 280;
    /** The hop's height (in mark heights), its squash, the brace's shrink and the swivel (degrees). */
    private static final float HOP = 0.6f, SQUASH = 0.28f, SHRINK = 0.16f, SWIVEL = 30f;
    /** The ring's hole, as a fraction of the mark's drawing (void_studio_foreground: 9.6 of 108). */
    private static final float RING_HOLE = 9.6f / 108f;

    // What the home screen hands to Places.
    private static final String EXTRA_BG = "splashBg", EXTRA_SIZE = "splashSize", EXTRA_T0 = "splashT0",
            EXTRA_MS = "splashMs", EXTRA_PATH = "splashPath";

    /**
     * The home screen's half: fades everything in SCREEN but MARK, sends the mark on its hop, and
     * starts PLACES as it lands (with BELOW under it, in one call, when given). BG is the home screen's
     * background; LEAVING says whether the hand-off is still wanted (false once the user is back).
     * Returns the running animation, for cancelling.
     */
    public static ValueAnimator leave(Activity home, ImageView mark, ViewGroup screen, int bg, Intent places,
                                      Intent below, BooleanSupplier leaving) {
        View content = home.findViewById(android.R.id.content);
        int[] at = new int[2];
        content.getLocationOnScreen(at);
        float cx = at[0] + content.getWidth() / 2f, cy = at[1] + content.getHeight() / 2f;
        mark.getLocationOnScreen(at);
        float mx = at[0] + mark.getWidth() / 2f, my = at[1] + mark.getHeight() / 2f;
        for (int i = 0; i < screen.getChildCount(); i++)
            if (screen.getChildAt(i) != mark)
                screen.getChildAt(i).animate().alpha(0).setDuration(130).start();
        float dx = cx - mx, dy = cy - my, hop = mark.getHeight();
        // Places is started as the mark lands: building it holds the UI thread briefly, which then falls
        // on the landing, and its cover carries on the same timeline from the same moment, so the switch
        // happens mid-motion instead of adding a pause.
        float scale = Settings.Global.getFloat(home.getContentResolver(), Settings.Global.ANIMATOR_DURATION_SCALE, 1f);
        places.putExtra(EXTRA_BG, bg)
                .putExtra(EXTRA_SIZE, Math.round(mark.getWidth() * SCALE))
                .putExtra(EXTRA_T0, SystemClock.uptimeMillis())
                .putExtra(EXTRA_MS, Math.round(TRIP_MS * scale))
                .putExtra(EXTRA_PATH, new float[] {dx, dy, hop});
        boolean[] launched = {false};
        Runnable launch = () -> {
            if (launched[0])
                return;
            launched[0] = true;
            Bundle quiet = ActivityOptions.makeCustomAnimation(home, 0, 0).toBundle();
            // Mobile mode puts Places above the display. Both go in one call: Android creates only the
            // top one now, so the display's grey never shows between the two screens (started one after
            // the other it did, for about 250 ms).
            if (below != null)
                home.startActivities(new Intent[] {below, places}, quiet);
            else
                home.startActivity(places, quiet);
        };
        ValueAnimator trip = ValueAnimator.ofFloat(0f, TRIP_MS);
        trip.setDuration(TRIP_MS);
        trip.setInterpolator(new LinearInterpolator());
        trip.addUpdateListener(a -> {
            float ms = (float) a.getAnimatedValue();
            pose(mark, ms, dx, dy, hop, 1f, 0f);
            if (ms >= HOP_MS && leaving.getAsBoolean())
                mark.post(launch);
        });
        trip.addListener(new AnimatorListenerAdapter() {
            @Override
            public void onAnimationEnd(Animator a) {
                if (leaving.getAsBoolean())
                    launch.run();   // animations off: the update above may never have reached the landing
            }
        });
        trip.start();
        return trip;
    }

    /** The home screen as it was before {@link #leave}: SCREEN's views shown, MARK in its place. */
    public static void reset(ImageView mark, ViewGroup screen) {
        for (int i = 0; i < screen.getChildCount(); i++) {
            screen.getChildAt(i).animate().cancel();
            screen.getChildAt(i).setAlpha(1);
        }
        mark.setTranslationX(0);
        mark.setTranslationY(0);
        mark.setScaleX(1);
        mark.setScaleY(1);
        mark.setRotation(0);
    }

    /**
     * The Places screen's half, called once its views are in FRAME: a cover in the home screen's colour
     * with the mark where the home screen left it. It finishes the timeline (the hop's end and the
     * brace), then punches through the ring with Places showing through the hole. NAV is Places' bar
     * colour, FALLBACK its background. Does nothing when Places was not opened by {@link #leave}.
     */
    public static void arrive(Activity places, FrameLayout frame, int fallback, int nav) {
        Intent intent = places.getIntent();
        int size = intent.getIntExtra(EXTRA_SIZE, 0);
        int bg = intent.getIntExtra(EXTRA_BG, fallback);
        intent.removeExtra(EXTRA_SIZE);   // not again after a rotation or theme change
        if (size <= 0)
            return;
        float[] hole = {0};   // the ring's hole in the cover, in px from its centre (0: no hole yet)
        Path holePath = new Path();
        FrameLayout cover = new FrameLayout(places) {
            @Override
            protected void dispatchDraw(Canvas c) {
                if (hole[0] > 0) {
                    c.save();
                    holePath.rewind();
                    holePath.addCircle(getWidth() / 2f, getHeight() / 2f, hole[0], Path.Direction.CW);
                    c.clipOutPath(holePath);
                    c.drawColor(bg);
                    c.restore();
                } else {
                    c.drawColor(bg);
                }
                super.dispatchDraw(c);
            }
        };
        cover.setClickable(true);   // nothing underneath is pressed by mistake while it plays
        ImageView mark = new ImageView(places);
        mark.setImageResource(R.drawable.void_studio_foreground);
        cover.addView(mark, new FrameLayout.LayoutParams(size, size, Gravity.CENTER));
        frame.addView(cover, new FrameLayout.LayoutParams(-1, -1));
        Window w = places.getWindow();
        w.setStatusBarColor(bg);
        w.setNavigationBarColor(bg);
        float[] path = intent.getFloatArrayExtra(EXTRA_PATH);
        long ms = intent.getLongExtra(EXTRA_MS, 0);
        float at = ms <= 0 || path == null ? TRIP_MS
                : Math.min(1f, (SystemClock.uptimeMillis() - intent.getLongExtra(EXTRA_T0, 0)) / (float) ms) * TRIP_MS;
        // The brace always plays in full here: creating this screen takes about as long as the brace (it
        // starts as the mark lands), so joining at the exact moment made the swivel jump instead of
        // turning. The landing holds for that moment instead, like a hard landing.
        if (path == null)
            path = new float[] {0, 0, 0};
        else
            at = Math.min(at, HOP_MS);
        float[] p = path;
        float inv = 1f / SCALE;
        pose(mark, at, p[0], p[1], p[2], inv, -1f);
        ValueAnimator rest = ValueAnimator.ofFloat(at, TRIP_MS);
        rest.setDuration(Math.max(1, Math.round(TRIP_MS - at)));
        rest.setInterpolator(new LinearInterpolator());
        rest.addUpdateListener(a -> pose(mark, (float) a.getAnimatedValue(), p[0], p[1], p[2], inv, -1f));
        rest.addListener(new AnimatorListenerAdapter() {
            @Override
            public void onAnimationEnd(Animator a) {
                punch(places, frame, cover, mark, hole, bg, nav);
            }
        });
        rest.start();
    }

    /**
     * The mark punches through its ring (growing past the screen, eased in hard) while it turns back
     * upright from its swivel (eased out, so it starts at once). Places shows through the ring's hole,
     * which grows with it, and the bar colours follow. With Android's animations off it takes no time.
     */
    private static void punch(Activity places, FrameLayout frame, FrameLayout cover, ImageView mark, float[] hole,
                              int bg, int nav) {
        float from = mark.getScaleX(), turn = mark.getRotation(), size = mark.getWidth();
        Window w = places.getWindow();
        ArgbEvaluator argb = new ArgbEvaluator();
        ValueAnimator go = ValueAnimator.ofFloat(0f, 1f);
        go.setDuration(PUNCH_MS);
        go.setInterpolator(new LinearInterpolator());
        go.addUpdateListener(a -> {
            float q = (float) a.getAnimatedValue();
            float scale = from + (14f - from) * (float) Math.pow(q, 2.8);
            float upright = Math.min(1f, q / 0.8f);
            mark.setScaleX(scale);
            mark.setScaleY(scale);
            mark.setRotation(turn * (float) Math.pow(1 - upright, 1.6));
            mark.setAlpha(1 - Math.max(0f, Math.min(1f, (q - 0.55f) / 0.4f)));
            hole[0] = RING_HOLE * size * scale * 1.7f;
            cover.invalidate();
            int bar = (int) argb.evaluate(q, bg, nav);
            w.setStatusBarColor(bar);
            w.setNavigationBarColor(bar);
        });
        go.addListener(new AnimatorListenerAdapter() {
            @Override
            public void onAnimationEnd(Animator a) {
                frame.removeView(cover);
                StudioTheme.systemBars(places, nav);
            }
        });
        go.start();
    }

    /**
     * The mark's pose MS into the trip, shared by both screens. D (dx, dy) is the whole trip; OFFSET 0
     * moves from the start (home screen), -1 arrives at the view's own spot (the Places cover's mark,
     * which sits in the middle). HOP is the mark's height. SIZE scales the result (the cover's mark is
     * already drawn SCALE larger).
     */
    static void pose(View v, float ms, float dx, float dy, float hop, float size, float offset) {
        if (ms >= HOP_MS) {
            // The brace: in the middle, shrinking back a little while it swivels forward.
            float k = Math.min(1f, (ms - HOP_MS) / BRACE_MS);
            k = 1 - (1 - k) * (1 - k);
            float s = SCALE * (1 - SHRINK * k) * size;
            v.setTranslationX(dx * (1 + offset));
            v.setTranslationY(dy * (1 + offset));
            v.setRotation(SWIVEL * k);
            v.setScaleX(s);
            v.setScaleY(s);
            return;
        }
        float t = Math.max(0f, ms / HOP_MS);
        float travel = 1 - (float) Math.pow(1 - t, 1.5);       // along the path, slowing a little at the end
        float air = (float) Math.sin(Math.PI * t);
        // Squash at take-off and landing, stretch a little in the air.
        float contact = Math.max(0f, 1f - air * 6f);
        float grow = (1 + (SCALE - 1) * travel) * size;
        float stretch = SQUASH / 0.18f;
        v.setTranslationX(dx * (travel + offset));
        v.setTranslationY(dy * (travel + offset) - hop * HOP * air);
        // Leans forward rising, back falling.
        v.setRotation(14f * HOP * (float) Math.sin(2 * Math.PI * t));
        v.setScaleX(grow * (1 + SQUASH * contact - 0.05f * stretch * air * HOP));
        v.setScaleY(grow * (1 - SQUASH * contact + 0.08f * stretch * air * HOP));
    }
}

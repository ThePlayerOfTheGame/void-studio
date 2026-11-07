package player.studiodroid;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.provider.Settings;
import android.view.Gravity;
import android.view.View;
import android.animation.ValueAnimator;
import android.content.res.ColorStateList;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.text.TextUtils;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.io.File;
import java.io.RandomAccessFile;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Launcher screen: set up the runtime, install Studio, and open it in desktop or mobile mode. */
public class HomeActivity extends Activity {
    private final Handler handler = new Handler(Looper.getMainLooper());

    // Void Linux's colours (from its logo) on its black, or on white in the light theme (StudioTheme).
    private static final int GREEN = 0xff478061;
    private static int BG, CARD, CARD_EDGE, LIGHT, TEXT, DIM, TRACK, DANGER, LOG, TONAL, DANGER_TONAL;
    private boolean builtDark;

    private void applyTheme() {
        builtDark = StudioTheme.dark(this);
        // Surfaces carry a little of the green instead of neutral greys, so the screen reads as Void's.
        BG = StudioTheme.pick(this, 0xff0b110e, 0xffedf2ee);
        CARD = StudioTheme.pick(this, 0xff141c17, 0xffffffff);
        CARD_EDGE = StudioTheme.pick(this, 0xff213028, 0xffd3ddd5);
        LIGHT = StudioTheme.pick(this, 0xffabc2ab, 0xff2f5c43);
        TEXT = StudioTheme.pick(this, 0xffe8efe9, 0xff15201a);
        DIM = StudioTheme.pick(this, 0xff879a8d, 0xff56675d);
        TRACK = StudioTheme.pick(this, 0xff1d2a23, 0xffd3dfd6);
        DANGER = StudioTheme.pick(this, 0xffd9786a, 0xffb0433a);
        LOG = StudioTheme.pick(this, 0xff7f9187, 0xff6b7a71);
        TONAL = StudioTheme.pick(this, 0xff17271e, 0xffd9e7dc);          // secondary buttons
        DANGER_TONAL = StudioTheme.pick(this, 0xff2a1a17, 0xfff6e1dd);
    }

    /** Setup's steps, recognised by the lines setup.sh / RuntimeService / studioinstall.py print. */
    private static final String[][] STEPS = {
            {"downloading https://repo-default.voidlinux.org", "Downloading Void Linux"},
            {"unpacking the Void Linux runtime", "Unpacking Void Linux"},
            {"unpacking box64, Turnip and FEX", "Adding the GPU driver and FEX"},
            {"setup.sh packages", "Installing Void packages"},
            {"downloading soda.tar.xz", "Downloading Wine"},
            {"unpacking Soda", "Unpacking Wine"},
            {"downloading dxvk.tar.gz", "Downloading DXVK"},
            {"creating the Wine prefix", "Preparing Windows (Wine)"},
            {"downloading webview2.cab", "Downloading the sign-in component"},
            {"unpacking WebView2", "Unpacking the sign-in component"},
            {"installing Roblox Studio", "Installing Roblox Studio"},
    };
    private static final Pattern MB = Pattern.compile("(\\d+) / (\\d+) MB"),
            CURL = Pattern.compile("^\\s*(\\d{1,3})\\s+[\\d.]+[kMG]?\\s+\\d{1,3}\\s");

    private TextView status, stepLine, percent, detail, log, detailsToggle;
    private View bar, barFill, logBox;
    private LinearLayout actions;
    private LinearLayout box;
    private ImageView mark;
    private boolean leaving;   // the mark is on its way to the Places screen
    private float shownFraction = -1;
    private boolean showLog, openedForSignIn;
    private String lastActionsKey = "";

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        applyTheme();
        MobileOverlay.install();
        StudioAudio.install(this);   // installs set up before Studio had sound
        // A sign-in left over from a killed app process must not disable stray-window cleanup forever.
        //noinspection ResultOfMethodCallIgnored
        new File(XServerService.tmpDir(this), "studio-droid-signin").delete();
        StudioTheme.systemBars(this, BG);

        box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(24), dp(40), dp(24), dp(20));

        // Header: the mark itself, large and without the launcher icon's black disc, then the name.
        // The icon's vector draws the mark in the middle 40 of its 108 units, so the view is sized
        // up and pulled back by the empty margin to line the mark up with the text.
        mark = new ImageView(this);
        mark.setImageResource(R.drawable.void_studio_foreground);
        // (The tilted square's corners reach out to about 29 units, so pull back 28 and let it draw
        // into the padding.)
        int markView = dp(200), markInset = Math.round(markView * 28f / 108);
        box.setClipToPadding(false);
        box.setClipChildren(false);
        LinearLayout.LayoutParams markLp = new LinearLayout.LayoutParams(markView, markView);
        markLp.leftMargin = -markInset;
        markLp.topMargin = -markInset;
        markLp.bottomMargin = -markInset + dp(4);
        box.addView(mark, markLp);
        TextView name = text(getString(R.string.lorie_app_name), 38, TEXT, true);
        name.setLetterSpacing(-0.02f);
        box.addView(name);
        TextView tagline = text("Roblox Studio on Void Linux", 16, DIM, false);
        tagline.setPadding(0, dp(2), 0, 0);
        box.addView(tagline);

        // 3 GB phones and smaller: a standing warning (see Runtime.unsupportedRam). Nothing is blocked.
        if (Runtime.unsupportedRam(this)) {
            LinearLayout warn = new LinearLayout(this);
            warn.setOrientation(LinearLayout.VERTICAL);
            warn.setPadding(dp(16), dp(14), dp(16), dp(14));
            warn.setBackground(rounded(CARD, dp(16), DANGER));
            warn.addView(text("Unsupported RAM size", 16, DANGER, true));
            TextView why = text(RAM_WARNING_TEXT.replace("%s", Runtime.totalRamGb(this)), 13, DIM, false);
            why.setPadding(0, dp(4), 0, 0);
            warn.addView(why);
            LinearLayout.LayoutParams warnLp = new LinearLayout.LayoutParams(-1, -2);
            warnLp.topMargin = dp(24);
            box.addView(warn, warnLp);
        }

        // Status: what is happening and how far along, as plain text under the name (no box), with a
        // slim bar while something is in progress.
        LinearLayout statusBlock = new LinearLayout(this);
        statusBlock.setOrientation(LinearLayout.VERTICAL);
        status = text("", 22, TEXT, true);
        statusBlock.addView(status);
        stepLine = text("", 15, LIGHT, false);
        stepLine.setPadding(0, dp(4), 0, 0);
        stepLine.setLineSpacing(0, 1.15f);
        statusBlock.addView(stepLine);
        LinearLayout barRow = new LinearLayout(this);
        barRow.setGravity(Gravity.CENTER_VERTICAL);
        barRow.setPadding(0, dp(16), 0, 0);
        FrameLayout track = new FrameLayout(this);
        track.setBackground(rounded(TRACK, dp(3), 0));
        barFill = new View(this);
        barFill.setBackground(rounded(GREEN, dp(3), 0));
        track.addView(barFill, new FrameLayout.LayoutParams(0, -1));
        barRow.addView(track, new LinearLayout.LayoutParams(0, dp(6), 1));
        percent = text("", 14, TEXT, true);
        percent.setPadding(dp(12), 0, 0, 0);
        percent.setMinWidth(dp(48));
        percent.setGravity(Gravity.END);
        barRow.addView(percent);
        bar = barRow;
        statusBlock.addView(barRow);
        detail = text("", 12, DIM, false);
        detail.setTypeface(Typeface.MONOSPACE);
        detail.setSingleLine(true);
        detail.setEllipsize(TextUtils.TruncateAt.END);
        detail.setPadding(0, dp(8), 0, 0);
        statusBlock.addView(detail);
        LinearLayout.LayoutParams statusLp = new LinearLayout.LayoutParams(-1, -2);
        statusLp.topMargin = dp(36);
        box.addView(statusBlock, statusLp);

        // The buttons sit at the bottom, where a thumb reaches them; the space above them grows.
        box.addView(new View(this), new LinearLayout.LayoutParams(-1, 0, 1));
        actions = new LinearLayout(this);
        actions.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams actionsLp = new LinearLayout.LayoutParams(-1, -2);
        actionsLp.topMargin = dp(28);
        box.addView(actions, actionsLp);

        // The raw log, folded away.
        detailsToggle = text("Show details", 14, DIM, false);
        detailsToggle.setGravity(Gravity.CENTER);
        detailsToggle.setPadding(0, dp(10), 0, dp(6));
        detailsToggle.setOnClickListener(v -> { showLog = !showLog; refresh(); });
        box.addView(detailsToggle);
        log = text("", 11, LOG, false);
        log.setTypeface(Typeface.MONOSPACE);
        log.setTextIsSelectable(true);
        // The log scrolls inside the page, which scrolls too. On Android 11 (a Galaxy A20) the page took
        // every drag, so the log never moved. While a finger is on the log and the log can scroll, keep
        // the page from intercepting. This is done where the touch enters the box: the selectable text
        // takes the touch itself, so an OnTouchListener on the box never saw it.
        ScrollView logScroll = new ScrollView(this) {
            @Override
            public boolean dispatchTouchEvent(android.view.MotionEvent e) {
                int a = e.getActionMasked();
                if (a == android.view.MotionEvent.ACTION_DOWN || a == android.view.MotionEvent.ACTION_MOVE)
                    getParent().requestDisallowInterceptTouchEvent(canScrollVertically(1) || canScrollVertically(-1));
                return super.dispatchTouchEvent(e);
            }
        };
        logScroll.setPadding(dp(12), dp(10), dp(12), dp(10));
        logScroll.setBackground(rounded(CARD, dp(14), CARD_EDGE));
        logScroll.addView(log);
        logBox = logScroll;
        box.addView(logScroll, new LinearLayout.LayoutParams(-1, dp(300)));

        ScrollView page = new ScrollView(this);
        page.setBackgroundColor(BG);
        page.setFillViewport(true);
        page.addView(box, new FrameLayout.LayoutParams(-1, -1));
        setContentView(page);

        // Studio is a mouse program: a tap should click where the finger is (Termux:X11's default is
        // a trackpad, where taps click at the cursor). Only the first run; the user can change it.
        android.content.SharedPreferences prefs = android.preference.PreferenceManager.getDefaultSharedPreferences(this);
        if (!prefs.contains("touchMode"))
            prefs.edit().putString("touchMode", "2").apply();

        startForegroundService(new Intent(this, XServerService.class));
        maybeWarnUnsupportedRam();
    }

    private static final String RAM_WARNING_TEXT = "This phone has %s GB of RAM. Void Studio needs at least 4 GB: "
            + "Roblox Studio may load very slowly or be closed by Android. You can still use it, "
            + "but problems on phones with 3 GB or less will not be fixed.";

    private AlertDialog ramDialog;

    /** Once per install on a 3 GB phone or smaller; the card above stays as the reminder. */
    private void maybeWarnUnsupportedRam() {
        SharedPreferences prefs = getSharedPreferences("runtime", MODE_PRIVATE);
        if (!Runtime.unsupportedRam(this) || prefs.getBoolean("ramWarningShown", false))
            return;
        prefs.edit().putBoolean("ramWarningShown", true).apply();
        ramDialog = new AlertDialog.Builder(this)
                .setTitle("Unsupported RAM size")
                .setMessage(RAM_WARNING_TEXT.replace("%s", Runtime.totalRamGb(this)))
                .setPositiveButton("Continue anyway", null)
                .show();
    }

    private int dp(float v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    private TextView text(String s, float size, int color, boolean bold) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(size);
        t.setTextColor(color);
        if (bold)
            t.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        return t;
    }

    private static GradientDrawable rounded(int color, int radius, int edge) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(color);
        d.setCornerRadius(radius);
        if (edge != 0)
            d.setStroke(2, edge);
        return d;
    }

    /** kind: 0 primary (solid green), 1 secondary (tonal green), 2 quiet (text), 3 danger (tonal red). */
    private void action(String label, int kind, View.OnClickListener l) {
        TextView b = text(label, kind == 2 ? 15 : 17, kind == 0 ? Color.WHITE : kind == 3 ? DANGER : kind == 1 ? LIGHT : DIM, kind != 2);
        b.setGravity(Gravity.CENTER);
        b.setClickable(true);
        b.setFocusable(true);
        GradientDrawable shape = new GradientDrawable();
        shape.setColor(kind == 0 ? GREEN : kind == 1 ? TONAL : kind == 3 ? DANGER_TONAL : 0x00000000);
        shape.setCornerRadius(dp(18));
        GradientDrawable mask = new GradientDrawable();
        mask.setColor(Color.WHITE);
        mask.setCornerRadius(dp(18));
        int ripple = kind == 0 ? 0x40ffffff : (LIGHT & 0x00ffffff) | 0x30000000;
        b.setBackground(new RippleDrawable(ColorStateList.valueOf(ripple), shape, mask));
        b.setOnClickListener(l);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, dp(kind == 0 ? 60 : kind == 2 ? 44 : 54));
        lp.topMargin = actions.getChildCount() == 0 ? 0 : dp(kind == 2 ? 4 : 10);
        actions.addView(b, lp);
    }

    private void service(String action) {
        if (RuntimeService.ACTION_SETUP.equals(action) || RuntimeService.ACTION_SETUP_RUNTIME.equals(action))
            getSharedPreferences("runtime", MODE_PRIVATE).edit().putString("lastSetupAction", action).apply();
        startForegroundService(new Intent(this, RuntimeService.class).setAction(action));
        handler.postDelayed(this::refresh, 300);
    }

    private void openDisplay() {
        startActivity(displayIntent());
    }

    private Intent displayIntent() {
        return new Intent(this, com.termux.x11.MainActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT | Intent.FLAG_ACTIVITY_SINGLE_TOP);
    }

    /** How much the mark grows on its way to the middle of the screen. */
    static final float SPLASH_SCALE = 1.25f;

    /**
     * The hand-off's timeline (ms): one quick hop from the corner to the middle, then a brace on landing
     * (the mark shrinks back a little while it swivels forward); Places then punches through the ring
     * (PlacesActivity.punch).
     */
    static final long SPLASH_HOP_MS = 380, SPLASH_BRACE_MS = 110, SPLASH_MS = SPLASH_HOP_MS + SPLASH_BRACE_MS;
    /** The hop's height (in mark heights), its squash, the brace's shrink and the swivel (degrees). */
    private static final float SPLASH_HOP = 0.6f, SPLASH_SQUASH = 0.28f, SPLASH_SHRINK = 0.16f;
    static final float SPLASH_SWIVEL = 30f;
    private ValueAnimator glide;

    /**
     * The hand-off to the Places screen: everything but the mark fades while it hops to the middle of
     * the screen and braces with a swivel. Places opens without a window animation behind a cover with
     * the same mark in the same place (PlacesActivity.playSplash), and the mark punches through its ring
     * with the list showing through the hole.
     */
    private void toPlaces(Intent places, Intent below) {
        if (leaving)
            return;
        leaving = true;
        View content = findViewById(android.R.id.content);
        int[] at = new int[2];
        content.getLocationOnScreen(at);
        float cx = at[0] + content.getWidth() / 2f, cy = at[1] + content.getHeight() / 2f;
        mark.getLocationOnScreen(at);
        float mx = at[0] + mark.getWidth() / 2f, my = at[1] + mark.getHeight() / 2f;
        for (int i = 0; i < box.getChildCount(); i++)
            if (box.getChildAt(i) != mark)
                box.getChildAt(i).animate().alpha(0).setDuration(130).start();
        float dx = cx - mx, dy = cy - my, hop = mark.getHeight();
        // Places is started as the mark lands: building it holds the UI thread briefly, which then falls
        // in the brace, and its cover carries on the same timeline from the same moment (splashPose with
        // SPLASH_T0), so the switch happens mid-motion instead of adding a pause.
        long t0 = android.os.SystemClock.uptimeMillis();
        float scale = android.provider.Settings.Global.getFloat(getContentResolver(),
                android.provider.Settings.Global.ANIMATOR_DURATION_SCALE, 1f);
        places.putExtra(PlacesActivity.EXTRA_SPLASH_BG, BG)
                .putExtra(PlacesActivity.EXTRA_SPLASH_SIZE, Math.round(mark.getWidth() * SPLASH_SCALE))
                .putExtra(PlacesActivity.EXTRA_SPLASH_T0, t0)
                .putExtra(PlacesActivity.EXTRA_SPLASH_MS, Math.round(SPLASH_MS * scale))
                .putExtra(PlacesActivity.EXTRA_SPLASH_PATH, new float[] {dx, dy, hop});
        boolean[] launched = {false};
        Runnable launch = () -> {
            if (launched[0])
                return;
            launched[0] = true;
            Bundle quiet = android.app.ActivityOptions.makeCustomAnimation(this, 0, 0).toBundle();
            // Mobile mode puts Places above the display. Both go in one call: Android creates only the
            // top one now, so the display's grey never shows between the two screens (started one after
            // the other it did, for about 250 ms).
            if (below != null)
                startActivities(new Intent[] {below, places}, quiet);
            else
                startActivity(places, quiet);
        };
        glide = ValueAnimator.ofFloat(0f, SPLASH_MS);
        glide.setDuration(SPLASH_MS);
        glide.setInterpolator(new android.view.animation.LinearInterpolator());
        glide.addUpdateListener(an -> {
            float ms = (float) an.getAnimatedValue();
            splashPose(mark, ms, dx, dy, hop, 1f, 0f);
            if (ms >= SPLASH_HOP_MS && leaving)
                mark.post(launch);
        });
        glide.addListener(new android.animation.AnimatorListenerAdapter() {
            @Override
            public void onAnimationEnd(android.animation.Animator a) {
                if (leaving)
                    launch.run();   // animations off: the update above may never have reached the landing
            }
        });
        glide.start();
    }

    /**
     * The mark's pose MS into the hand-off, shared by both screens so the switch can happen mid-motion.
     * D (dx, dy) is the whole trip; OFFSET 0 moves from the start (home screen), -1 arrives at the
     * view's own spot (the Places cover's mark, which sits in the middle). HOP is the mark's height.
     * SIZE scales the result (the cover's mark is already drawn SPLASH_SCALE larger).
     */
    static void splashPose(View v, float ms, float dx, float dy, float hop, float size, float offset) {
        if (ms >= SPLASH_HOP_MS) {
            // The brace: in the middle, shrinking back a little while it swivels forward.
            float k = Math.min(1f, (ms - SPLASH_HOP_MS) / SPLASH_BRACE_MS);
            k = 1 - (1 - k) * (1 - k);
            float s = SPLASH_SCALE * (1 - SPLASH_SHRINK * k) * size;
            v.setTranslationX(dx * (1 + offset));
            v.setTranslationY(dy * (1 + offset));
            v.setRotation(SPLASH_SWIVEL * k);
            v.setScaleX(s);
            v.setScaleY(s);
            return;
        }
        float t = Math.max(0f, ms / SPLASH_HOP_MS);
        float travel = 1 - (float) Math.pow(1 - t, 1.5);       // along the path, slowing a little at the end
        float air = (float) Math.sin(Math.PI * t);
        // Squash at take-off and landing, stretch a little in the air.
        float contact = Math.max(0f, 1f - air * 6f);
        float grow = (1 + (SPLASH_SCALE - 1) * travel) * size;
        float stretch = SPLASH_SQUASH / 0.18f;
        v.setTranslationX(dx * (travel + offset));
        v.setTranslationY(dy * (travel + offset) - hop * SPLASH_HOP * air);
        // Leans forward rising, back falling.
        v.setRotation(14f * SPLASH_HOP * (float) Math.sin(2 * Math.PI * t));
        v.setScaleX(grow * (1 + SPLASH_SQUASH * contact - 0.05f * stretch * air * SPLASH_HOP));
        v.setScaleY(grow * (1 - SPLASH_SQUASH * contact + 0.08f * stretch * air * SPLASH_HOP));
    }

    /** Back from Places: the screen as it was. */
    private void resetSplash() {
        leaving = false;
        if (glide != null)
            glide.cancel();
        if (box == null)
            return;
        for (int i = 0; i < box.getChildCount(); i++)
            box.getChildAt(i).animate().cancel();
        for (int i = 0; i < box.getChildCount(); i++)
            box.getChildAt(i).setAlpha(1);
        mark.setTranslationX(0);
        mark.setTranslationY(0);
        mark.setScaleX(1);
        mark.setScaleY(1);
        mark.setRotation(0);
    }

    private void openDesktop() {
        MobileOverlay.useDesktopMode(this);
        MobileOverlay.keepAwake(this, 5 * 60_000);
        // On a constrained phone Studio's own start page (WebView2) spends most of the headroom before
        // a place is even chosen. Use the app's picker and start Studio with the selected place.
        if (Runtime.lowMemoryDevice(this) && !RuntimeService.studioRunning()) {
            toPlaces(new Intent(this, PlacesActivity.class).putExtra(PlacesActivity.EXTRA_DESKTOP, true), null);
            return;
        }
        service(RuntimeService.ACTION_STUDIO);
        openDisplay();
    }

    /** Mobile mode warms Studio while the place picker shows the cached list. */
    private void openMobile() {
        MobileOverlay.enabled = true;
        MobileOverlay.uiReady = false;
        MobileOverlay.keepAwake(this, 5 * 60_000);
        // The empty start page creates WebView2 before the user has chosen a place. Avoid that
        // multi-process memory spike on constrained phones; the selected place starts directly.
        if (!Runtime.lowMemoryDevice(this) && !RuntimeService.studioRunning())
            startForegroundService(new Intent(this, RuntimeService.class).setAction(RuntimeService.ACTION_STUDIO));
        toPlaces(new Intent(this, PlacesActivity.class), displayIntent());
    }

    private final Runnable tick = new Runnable() {
        @Override
        public void run() {
            refresh();
            handler.postDelayed(this, 1000);
        }
    };

    /** Which step the log says setup is on (index into STEPS, -1 before the first) and how far in. */
    private static float[] progress(String text) {
        int step = -1, at = -1;
        for (int i = 0; i < STEPS.length; i++) {
            int p = text.lastIndexOf(STEPS[i][0]);
            if (p >= 0 && p >= at) { step = i; at = p; }
        }
        float frac = 0;
        if (step >= 0) {
            String[] lines = text.substring(at).split("[\r\n]+");
            for (int i = lines.length - 1; i > 0; i--) {
                Matcher m = MB.matcher(lines[i]);
                if (m.find() && Long.parseLong(m.group(2)) > 0) {
                    frac = Math.min(1f, Long.parseLong(m.group(1)) / (float) Long.parseLong(m.group(2)));
                    break;
                }
                Matcher c = CURL.matcher(lines[i]);
                if (c.find()) { frac = Math.min(1f, Integer.parseInt(c.group(1)) / 100f); break; }
            }
        }
        return new float[] {step, frac};
    }

    private static String lastLine(String text) {
        String[] lines = text.split("[\r\n]+");
        for (int i = lines.length - 1; i >= 0; i--) {
            String l = lines[i].trim();
            if (!l.isEmpty() && !CURL.matcher(lines[i]).find() && !l.startsWith("%") && !l.startsWith("Dload"))
                return l.replace("[studio-droid] ", "");
        }
        return "";
    }

    private void refresh() {
        boolean ready = RuntimeService.ready(this);
        boolean installed = RuntimeService.studioInstalled(Runtime.rootfs(this));
        boolean busy = RuntimeService.busy();
        boolean running = RuntimeService.studioRunning();
        boolean installing = running && !installed;
        if (busy || installing)   // the progress is what the user is watching; don't let the screen sleep on it
            MobileOverlay.keepAwake(this, 60_000);
        String setupLog = tail(Runtime.logFile(this, "setup"), 60000);
        String studioLog = tail(Runtime.logFile(this, "studio"), 60000);
        boolean failed = !busy && !installing && setupLog.contains("setup failed");
        String failure = failed ? setupLog.substring(setupLog.lastIndexOf("setup failed")) : "";
        boolean network = failure.matches("(?s).*(interrupted|onnection|resolve|timed out|imeout|UnknownHost|reset|refused|No route|Network|SSL).*");
        String lastAction = getSharedPreferences("runtime", MODE_PRIVATE)
                .getString("lastSetupAction", RuntimeService.ACTION_SETUP_RUNTIME);
        boolean withStudio = RuntimeService.ACTION_SETUP.equals(lastAction) || installing;
        int total = withStudio ? STEPS.length : STEPS.length - 1;

        float fraction;
        if (busy || installing) {
            float[] p = progress(installing ? setupLog + "\n" + studioLog : setupLog);
            int step = Math.max(0, (int) p[0]);
            String label = p[0] < 0 ? "Getting ready" : STEPS[step][1];
            status.setText(installing ? "Installing Roblox Studio" : "Setting up Void Linux");
            stepLine.setText(label + " (step " + (step + 1) + " of " + total + ")");
            fraction = Math.min(1f, (step + p[1]) / total);
            detail.setText(lastLine(installing ? studioLog : setupLog));
        } else if (failed) {
            status.setText(network ? "Connection lost" : "Setup stopped");
            float[] p = progress(setupLog);
            int step = Math.max(0, (int) p[0]);
            stepLine.setText(network ? "Downloads so far are kept. Continue when you're back online."
                    : "Stopped while " + Character.toLowerCase(STEPS[step][1].charAt(0)) + STEPS[step][1].substring(1) + " (step " + (step + 1) + " of " + total + ")");
            fraction = Math.min(1f, (step + p[1]) / total);
            detail.setText(failure.replace("setup failed: ", "").split("\n")[0]);
        } else {
            status.setText(!ready ? "Welcome" : !installed ? "Void Linux is ready" : running ? "Roblox Studio is running" : "Ready to create");
            stepLine.setText(!ready ? "Set up the Void Linux runtime to get started."
                    : !installed ? "Next: install Roblox Studio from Roblox's servers."
                    : "Open Studio to edit your places.");
            fraction = !ready ? 0 : !installed ? (float) (total - 1) / total : 1;
            detail.setText("");
        }
        detail.setVisibility(detail.getText().length() > 0 ? View.VISIBLE : View.GONE);
        bar.setVisibility(ready && installed && !busy && !failed ? View.GONE : View.VISIBLE);
        percent.setText(Math.round(fraction * 100) + "%");
        setFraction(fraction);

        // The buttons for this state (rebuilt only when the state changes, so presses aren't lost).
        String key = busy + "/" + installing + "/" + failed + "/" + ready + "/" + installed + "/" + running;
        if (!key.equals(lastActionsKey)) {
            lastActionsKey = key;
            actions.removeAllViews();
            if (busy || installing) {
                // Nothing to press while it works; the progress says what is happening.
            } else if (failed) {
                action("Continue setup", 0, v -> service(lastAction));
            } else if (!ready) {
                action("Set up Void Linux runtime", 0, v -> service(RuntimeService.ACTION_SETUP_RUNTIME));
            } else if (!installed) {
                action("Install Roblox Studio", 0, v -> service(RuntimeService.ACTION_SETUP));
                action("Repair Void Linux runtime", 2, v -> service(RuntimeService.ACTION_SETUP_RUNTIME));
            } else {
                action("Open Studio", 0, v -> openMobile());
                action("Desktop mode", 1, v -> openDesktop());
                if (running)
                    action("Close Roblox Studio", 3, v -> { service(RuntimeService.ACTION_CLOSE); refresh(); });
                action("Repair Void Linux runtime", 2, v -> service(RuntimeService.ACTION_SETUP_RUNTIME));
            }
        }

        // After the install Studio starts for the sign-in: show it.
        if (installing && studioLog.contains(" installed") && !openedForSignIn) {
            openedForSignIn = true;
            openDisplay();
        }

        detailsToggle.setText(showLog ? "Hide details" : "Show details");
        logBox.setVisibility(showLog ? View.VISIBLE : View.GONE);
        if (showLog)
            showLogText(tail(Runtime.logFile(this, busy || !installed || failed ? "setup" : "studio"), 6000));
        if (ready && installed && !busy)
            maybeAskBatteryOptimization();
    }

    /**
     * Only when the log changed: replacing the text every second stopped flings and cleared any
     * selection. New lines are followed only if the log was already scrolled to its end.
     */
    private void showLogText(String text) {
        if (text.contentEquals(log.getText()))
            return;
        ScrollView scroll = (ScrollView) logBox;
        boolean atEnd = !scroll.canScrollVertically(1);
        log.setText(text);
        if (atEnd)
            scroll.post(() -> scroll.fullScroll(View.FOCUS_DOWN));
    }

    /** Moves the bar's fill to FRACTION, animated. */
    private void setFraction(float fraction) {
        View track = (View) barFill.getParent();
        int width = track.getWidth();
        if (width == 0) {
            track.post(() -> setFraction(fraction));
            return;
        }
        int target = Math.round(width * fraction);
        ViewGroup.LayoutParams lp = barFill.getLayoutParams();
        if (shownFraction < 0 || Math.abs(fraction - shownFraction) > 0.5f) {
            lp.width = target;
            barFill.setLayoutParams(lp);
        } else if (lp.width != target) {
            ValueAnimator a = ValueAnimator.ofInt(lp.width, target);
            a.setDuration(450);
            a.addUpdateListener(an -> {
                lp.width = (int) an.getAnimatedValue();
                barFill.setLayoutParams(lp);
            });
            a.start();
        }
        shownFraction = fraction;
    }

    /**
     * Ask once to be exempt from battery optimization. This is the strongest background protection a
     * normal app can request, and it complements the foreground services; it does not change LMK
     * priority or make Studio unkillable. Never ask again after the first answer.
     */
    private void maybeAskBatteryOptimization() {
        if (isFinishing() || isDestroyed() || (ramDialog != null && ramDialog.isShowing()))
            return;
        SharedPreferences prefs = getSharedPreferences("runtime", MODE_PRIVATE);
        if (prefs.getBoolean("batteryPromptShown", false))
            return;
        PowerManager pm = getSystemService(PowerManager.class);
        if (pm == null || pm.isIgnoringBatteryOptimizations(getPackageName()))
            return;
        prefs.edit().putBoolean("batteryPromptShown", true).apply();
        new AlertDialog.Builder(this)
                .setTitle("Keep Studio running")
                .setMessage("Android can stop Void Studio while a place is loading. Allow it to run without battery restrictions?")
                .setPositiveButton("Allow", (dialog, which) -> requestBatteryExemption())
                .setNegativeButton("Not now", null)
                .show();
    }

    private void requestBatteryExemption() {
        try {
            startActivity(new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                    Uri.parse("package:" + getPackageName())));
        } catch (ActivityNotFoundException | SecurityException e) {
            startActivity(new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS));
        }
    }

    private static String tail(File f, int bytes) {
        try (RandomAccessFile r = new RandomAccessFile(f, "r")) {
            long start = Math.max(0, r.length() - bytes);
            r.seek(start);
            byte[] buf = new byte[(int) (r.length() - start)];
            r.readFully(buf);
            return new String(buf);
        } catch (Exception e) {
            return "";
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (builtDark != StudioTheme.dark(this)) {
            recreate();
            return;
        }
        resetSplash();
        handler.post(tick);
    }

    @Override
    protected void onPause() {
        handler.removeCallbacks(tick);
        super.onPause();
    }
}

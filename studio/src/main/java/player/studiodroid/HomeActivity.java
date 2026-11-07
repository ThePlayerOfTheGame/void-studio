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
    private static int BG, CARD, CARD_EDGE, LIGHT, TEXT, DIM, TRACK, DANGER, LOG;
    private boolean builtDark;

    private void applyTheme() {
        builtDark = StudioTheme.dark(this);
        BG = StudioTheme.pick(this, 0xff0d0e0f, 0xfff4f6f4);
        CARD = StudioTheme.pick(this, 0xff16181a, 0xffffffff);
        CARD_EDGE = StudioTheme.pick(this, 0xff23272a, 0xffdde3de);
        LIGHT = StudioTheme.pick(this, 0xffabc2ab, 0xff2f5c43);
        TEXT = StudioTheme.pick(this, 0xffeef2ee, 0xff1b211d);
        DIM = StudioTheme.pick(this, 0xff8d9a90, 0xff5f6b63);
        TRACK = StudioTheme.pick(this, 0xff242b27, 0xffdfe6e1);
        DANGER = StudioTheme.pick(this, 0xffd06a5c, 0xffb8483a);
        LOG = StudioTheme.pick(this, 0xff7f9187, 0xff6b7a71);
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

        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(22), dp(36), dp(22), dp(24));

        // Header: the icon, the name, what it is.
        LinearLayout header = new LinearLayout(this);
        header.setGravity(Gravity.CENTER_VERTICAL);
        ImageView icon = new ImageView(this);
        icon.setImageResource(R.mipmap.void_studio);
        header.addView(icon, new LinearLayout.LayoutParams(dp(64), dp(64)));
        LinearLayout names = new LinearLayout(this);
        names.setOrientation(LinearLayout.VERTICAL);
        names.setPadding(dp(14), 0, 0, 0);
        names.addView(text(getString(R.string.lorie_app_name), 28, TEXT, true));
        names.addView(text("Roblox Studio on Void Linux", 14, DIM, false));
        header.addView(names);
        box.addView(header);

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
            warnLp.topMargin = dp(20);
            box.addView(warn, warnLp);
        }

        // Status card: what is happening, step N of M, a progress bar.
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(dp(18), dp(18), dp(18), dp(18));
        card.setBackground(rounded(CARD, dp(20), CARD_EDGE));
        status = text("", 20, TEXT, true);
        card.addView(status);
        stepLine = text("", 14, LIGHT, false);
        stepLine.setPadding(0, dp(4), 0, 0);
        card.addView(stepLine);
        LinearLayout barRow = new LinearLayout(this);
        barRow.setGravity(Gravity.CENTER_VERTICAL);
        barRow.setPadding(0, dp(14), 0, 0);
        FrameLayout track = new FrameLayout(this);
        track.setBackground(rounded(TRACK, dp(5), 0));
        barFill = new View(this);
        GradientDrawable fill = new GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT, new int[] {GREEN, LIGHT});
        fill.setCornerRadius(dp(5));
        barFill.setBackground(fill);
        track.addView(barFill, new FrameLayout.LayoutParams(0, -1));
        barRow.addView(track, new LinearLayout.LayoutParams(0, dp(10), 1));
        percent = text("", 14, TEXT, true);
        percent.setPadding(dp(12), 0, 0, 0);
        percent.setMinWidth(dp(52));
        percent.setGravity(Gravity.END);
        barRow.addView(percent);
        bar = barRow;
        card.addView(barRow);
        detail = text("", 12, DIM, false);
        detail.setTypeface(Typeface.MONOSPACE);
        detail.setSingleLine(true);
        detail.setEllipsize(TextUtils.TruncateAt.END);
        detail.setPadding(0, dp(10), 0, 0);
        card.addView(detail);
        LinearLayout.LayoutParams cardLp = new LinearLayout.LayoutParams(-1, -2);
        cardLp.topMargin = dp(26);
        box.addView(card, cardLp);

        // The buttons for the current state.
        actions = new LinearLayout(this);
        actions.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams actionsLp = new LinearLayout.LayoutParams(-1, -2);
        actionsLp.topMargin = dp(20);
        box.addView(actions, actionsLp);

        // The raw log, folded away.
        detailsToggle = text("Show details", 14, DIM, false);
        detailsToggle.setPadding(0, dp(18), 0, dp(8));
        detailsToggle.setOnClickListener(v -> { showLog = !showLog; refresh(); });
        box.addView(detailsToggle);
        log = text("", 11, LOG, false);
        log.setTypeface(Typeface.MONOSPACE);
        log.setTextIsSelectable(true);
        ScrollView logScroll = new ScrollView(this);
        logScroll.setPadding(dp(12), dp(10), dp(12), dp(10));
        logScroll.setBackground(rounded(CARD, dp(14), CARD_EDGE));
        logScroll.addView(log);
        logBox = logScroll;
        box.addView(logScroll, new LinearLayout.LayoutParams(-1, dp(300)));

        ScrollView page = new ScrollView(this);
        page.setBackgroundColor(BG);
        page.setFillViewport(true);
        page.addView(box);
        setContentView(page);

        // Studio is a mouse program: a tap should click where the finger is (Termux:X11's default is
        // a trackpad, where taps click at the cursor). Only the first run; the user can change it.
        android.content.SharedPreferences prefs = android.preference.PreferenceManager.getDefaultSharedPreferences(this);
        if (!prefs.contains("touchMode"))
            prefs.edit().putString("touchMode", "2").apply();

        startForegroundService(new Intent(this, XServerService.class));
        maybeWarnUnsupportedRam();
    }

    private static final String RAM_WARNING_TEXT = "This phone has %s GB of RAM. Void-Studio needs at least 4 GB: "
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

    /** kind: 0 primary (filled green), 1 secondary (outlined), 2 quiet (text), 3 danger (outlined red). */
    private void action(String label, int kind, View.OnClickListener l) {
        TextView b = text(label, kind == 2 ? 15 : 17, kind == 0 ? Color.WHITE : kind == 3 ? DANGER : kind == 1 ? LIGHT : DIM, kind != 2);
        b.setGravity(Gravity.CENTER);
        b.setClickable(true);
        b.setFocusable(true);
        GradientDrawable shape = new GradientDrawable();
        shape.setColor(kind == 0 ? GREEN : 0x00000000);
        shape.setCornerRadius(dp(16));
        int edge = kind == 1 ? LIGHT : kind == 3 ? DANGER : 0;
        if (edge != 0)
            shape.setStroke(dp(1.5f), edge);
        GradientDrawable mask = new GradientDrawable();
        mask.setColor(Color.WHITE);
        mask.setCornerRadius(dp(16));
        b.setBackground(new RippleDrawable(ColorStateList.valueOf(0x40ffffff), shape, mask));
        if (kind == 0)
            b.setElevation(dp(3));
        b.setOnClickListener(l);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, dp(kind == 2 ? 44 : 58));
        lp.topMargin = actions.getChildCount() == 0 ? 0 : dp(10);
        actions.addView(b, lp);
    }

    private void service(String action) {
        if (RuntimeService.ACTION_SETUP.equals(action) || RuntimeService.ACTION_SETUP_RUNTIME.equals(action))
            getSharedPreferences("runtime", MODE_PRIVATE).edit().putString("lastSetupAction", action).apply();
        startForegroundService(new Intent(this, RuntimeService.class).setAction(action));
        handler.postDelayed(this::refresh, 300);
    }

    private void openDisplay() {
        startActivity(new Intent(this, com.termux.x11.MainActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT | Intent.FLAG_ACTIVITY_SINGLE_TOP));
    }

    private void openDesktop() {
        MobileOverlay.useDesktopMode(this);
        MobileOverlay.keepAwake(this, 5 * 60_000);
        // On a constrained phone Studio's own start page (WebView2) spends most of the headroom before
        // a place is even chosen. Use the app's picker and start Studio with the selected place.
        if (Runtime.lowMemoryDevice(this) && !RuntimeService.studioRunning()) {
            startActivity(new Intent(this, PlacesActivity.class).putExtra(PlacesActivity.EXTRA_DESKTOP, true));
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
        openDisplay();
        startActivity(new Intent(this, PlacesActivity.class));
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
            stepLine.setText("Step " + (step + 1) + " of " + total + "  ·  " + label);
            fraction = Math.min(1f, (step + p[1]) / total);
            detail.setText(lastLine(installing ? studioLog : setupLog));
        } else if (failed) {
            status.setText(network ? "Connection lost" : "Setup stopped");
            float[] p = progress(setupLog);
            int step = Math.max(0, (int) p[0]);
            stepLine.setText(network ? "Downloads so far are kept. Continue when you're back online."
                    : "Stopped at step " + (step + 1) + " of " + total + "  ·  " + STEPS[step][1]);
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
            log.setText(tail(Runtime.logFile(this, busy || !installed || failed ? "setup" : "studio"), 6000));
        if (ready && installed && !busy)
            maybeAskBatteryOptimization();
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
                .setMessage("Android can stop Void-Studio while a place is loading. Allow it to run without battery restrictions?")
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
        handler.post(tick);
    }

    @Override
    protected void onPause() {
        handler.removeCallbacks(tick);
        super.onPause();
    }
}

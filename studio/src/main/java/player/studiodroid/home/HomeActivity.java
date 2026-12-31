package player.studiodroid.home;

import player.studiodroid.R;
import player.studiodroid.overlay.MobileOverlay;
import player.studiodroid.places.FilePickerActivity;
import player.studiodroid.places.PlacesActivity;
import player.studiodroid.runtime.Runtime;
import player.studiodroid.runtime.RuntimeService;
import player.studiodroid.runtime.SignInReport;
import player.studiodroid.runtime.StudioAudio;
import player.studiodroid.runtime.XServerService;
import player.studiodroid.ui.StudioTheme;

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
import android.text.Selection;
import android.text.Spannable;
import android.text.TextUtils;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;

import java.io.File;
import java.io.RandomAccessFile;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Launcher screen: set up the runtime, install Studio, and open it in desktop or mobile mode. */
public class HomeActivity extends Activity {
    private final Handler handler = new Handler(Looper.getMainLooper());

    // Void Linux's colours (from its logo) on its deep void black, or on soft green-white in the light theme.
    private static final int GREEN = 0xff478061;
    private static final int GREEN_TOP = 0xff52916e, GREEN_BOT = 0xff3f7356;
    private static int BG, CARD, CARD_EDGE, LIGHT, TEXT, DIM, TRACK, DANGER, LOG, TONAL, DANGER_TONAL, CHIP_BG, CHIP_EDGE;
    private boolean builtDark;

    private void applyTheme() {
        builtDark = StudioTheme.dark(this);
        // Deep void dark (#070b09, 1D palette) or airy green-tinted light theme.
        BG = StudioTheme.pick(this, 0xff070b09, 0xffedf2ee);
        CARD = StudioTheme.pick(this, 0xff101813, 0xffffffff);
        CARD_EDGE = StudioTheme.pick(this, 0xff203127, 0xffd3ddd5);
        LIGHT = StudioTheme.pick(this, 0xffb8dcc4, 0xff2f5c43);
        TEXT = StudioTheme.pick(this, 0xffeef5ef, 0xff15201a);
        DIM = StudioTheme.pick(this, 0xff869a8d, 0xff56675d);
        TRACK = StudioTheme.pick(this, 0xff1b2821, 0xffd3dfd6);
        DANGER = StudioTheme.pick(this, 0xffd9786a, 0xffb0433a);
        LOG = StudioTheme.pick(this, 0xff7f9187, 0xff6b7a71);
        TONAL = StudioTheme.pick(this, 0xff121e17, 0xffd9e7dc);
        DANGER_TONAL = StudioTheme.pick(this, 0xff2a1a17, 0xfff6e1dd);
        CHIP_BG = StudioTheme.pick(this, 0xff121e17, 0xffe1ece4);
        CHIP_EDGE = StudioTheme.pick(this, 0xff36634a, 0xff8db39b);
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
    private View bar, barFill, logBox, ambientBg;
    private LinearLayout actions, footerLinks;
    private LinearLayout box;
    private ImageView mark;
    private boolean leaving;   // the mark is on its way to the Places screen
    private float shownFraction = -1;
    /** The last fraction asked for, drawn once the track has a width. */
    private float pendingFraction;
    private boolean waitingForTrack;
    private final View.OnLayoutChangeListener trackLaidOut = new View.OnLayoutChangeListener() {
        @Override
        public void onLayoutChange(View v, int l, int t, int r, int b, int ol, int ot, int or, int ob) {
            if (r - l == 0) return;
            v.removeOnLayoutChangeListener(this);
            waitingForTrack = false;
            setFraction(pendingFraction);
        }
    };
    private boolean showLog, openedForSignIn, wasInstalling;
    private String lastActionsKey = "";

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        if (Runtime.isTablet(this))
            setRequestedOrientation(android.content.pm.ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE);
        applyTheme();
        MobileOverlay.install();
        StudioAudio.install(this);   // installs set up before Studio had sound
        // A sign-in left over from a killed app process must not disable stray-window cleanup forever.
        MobileOverlay.syncModeFromPrefs(this);
        if (!MobileOverlay.isSigningIn())
            //noinspection ResultOfMethodCallIgnored
            new File(XServerService.tmpDir(this), "studio-droid-signin").delete();
        StudioTheme.systemBars(this, BG);

        box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setGravity(Gravity.CENTER_HORIZONTAL);
        box.setPadding(dp(26), dp(24), dp(26), dp(20));
        box.setClipToPadding(false);
        box.setClipChildren(false);

        // Devices under 4 GB of RAM: a standing low-memory warning (see Runtime.unsupportedRam). Nothing is blocked.
        if (Runtime.unsupportedRam(this)) {
            LinearLayout warn = new LinearLayout(this);
            warn.setOrientation(LinearLayout.VERTICAL);
            warn.setPadding(dp(16), dp(14), dp(16), dp(14));
            warn.setBackground(rounded(CARD, dp(16), DANGER));
            warn.addView(text("Low device memory", 15, DANGER, true));
            TextView why = text("This device has " + Runtime.totalRamGb(this) + " GB of RAM. "
                    + "Void Studio may or may not work on devices with under 4 GB of RAM: "
                    + "Roblox Studio may load slowly or be closed by Android.", 13, DIM, false);
            why.setPadding(0, dp(4), 0, 0);
            warn.addView(why);
            LinearLayout.LayoutParams warnLp = new LinearLayout.LayoutParams(-1, -2);
            warnLp.topMargin = dp(8);
            box.addView(warn, warnLp);
        }

        // Top breathing spacer so the hero mark & title float serenely in the upper-middle.
        View topSpacer = new View(this);
        topSpacer.setMinimumHeight(dp(44));
        box.addView(topSpacer, new LinearLayout.LayoutParams(-1, 0, 1f));

        // Centered Void Studio mark (void_studio_foreground draws in the middle ~40 of 108 units).
        mark = new ImageView(this);
        mark.setImageResource(R.drawable.void_studio_foreground);
        int markView = dp(228), markTrim = Math.round(markView * 28f / 108);
        LinearLayout.LayoutParams markLp = new LinearLayout.LayoutParams(markView, markView);
        markLp.gravity = Gravity.CENTER_HORIZONTAL;
        markLp.topMargin = -markTrim;
        markLp.bottomMargin = -markTrim + dp(8);
        box.addView(mark, markLp);

        TextView name = text(getString(R.string.lorie_app_name), 36, TEXT, true);
        name.setLetterSpacing(-0.025f);
        name.setGravity(Gravity.CENTER);
        box.addView(name, new LinearLayout.LayoutParams(-2, -2));

        // Status block: serene single line when ready ("Ready to create · v0.746"), or bold step + progress bar
        // while setting up / installing / recovering.
        LinearLayout statusBlock = new LinearLayout(this);
        statusBlock.setOrientation(LinearLayout.VERTICAL);
        statusBlock.setGravity(Gravity.CENTER_HORIZONTAL);
        status = text("", 15, DIM, false);
        status.setGravity(Gravity.CENTER);
        statusBlock.addView(status, new LinearLayout.LayoutParams(-1, -2));
        stepLine = text("", 14, LIGHT, false);
        stepLine.setGravity(Gravity.CENTER);
        stepLine.setPadding(0, dp(4), 0, 0);
        stepLine.setLineSpacing(0, 1.15f);
        statusBlock.addView(stepLine, new LinearLayout.LayoutParams(-1, -2));
        LinearLayout barBox = new LinearLayout(this);
        barBox.setOrientation(LinearLayout.VERTICAL);
        barBox.setGravity(Gravity.CENTER_HORIZONTAL);
        barBox.setPadding(0, dp(16), 0, 0);
        FrameLayout track = new FrameLayout(this);
        track.setBackground(rounded(TRACK, dp(3), 0));
        barFill = new View(this);
        barFill.setBackground(rounded(GREEN, dp(3), 0));
        track.addView(barFill, new FrameLayout.LayoutParams(0, -1));
        barBox.addView(track, new LinearLayout.LayoutParams(-1, dp(6)));
        percent = text("", 13, TEXT, true);
        percent.setPadding(0, dp(8), 0, 0);
        percent.setGravity(Gravity.CENTER);
        barBox.addView(percent, new LinearLayout.LayoutParams(-1, -2));
        bar = barBox;
        statusBlock.addView(barBox, new LinearLayout.LayoutParams(-1, -2));
        detail = text("", 12, DIM, false);
        detail.setTypeface(Typeface.MONOSPACE);
        detail.setSingleLine(true);
        detail.setEllipsize(TextUtils.TruncateAt.END);
        detail.setGravity(Gravity.CENTER);
        detail.setPadding(0, dp(8), 0, 0);
        statusBlock.addView(detail, new LinearLayout.LayoutParams(-1, -2));
        LinearLayout.LayoutParams statusLp = new LinearLayout.LayoutParams(-1, -2);
        statusLp.topMargin = dp(6);
        box.addView(statusBlock, statusLp);

        // Void Studio app update chip / card (from GitHub Releases).
        appUpdateCard = new LinearLayout(this);
        appUpdateCard.setOrientation(LinearLayout.VERTICAL);
        appUpdateCard.setGravity(Gravity.CENTER_HORIZONTAL);
        appUpdateCard.setVisibility(View.GONE);
        LinearLayout.LayoutParams appUpdateLp = new LinearLayout.LayoutParams(-1, -2);
        appUpdateLp.topMargin = dp(14);
        box.addView(appUpdateCard, appUpdateLp);

        // Update chip / compact card (1I hairline pill when available; expands cleanly while downloading/building).
        updateCard = new LinearLayout(this);
        updateCard.setOrientation(LinearLayout.VERTICAL);
        updateCard.setGravity(Gravity.CENTER_HORIZONTAL);
        updateCard.setVisibility(View.GONE);
        LinearLayout.LayoutParams updateLp = new LinearLayout.LayoutParams(-1, -2);
        updateLp.topMargin = dp(18);
        box.addView(updateCard, updateLp);

        // Bottom breathing spacer pushing primary launch button to easy thumb reach.
        View bottomSpacer = new View(this);
        bottomSpacer.setMinimumHeight(dp(32));
        box.addView(bottomSpacer, new LinearLayout.LayoutParams(-1, 0, 1.25f));

        actions = new LinearLayout(this);
        actions.setOrientation(LinearLayout.VERTICAL);
        actions.setGravity(Gravity.CENTER_HORIZONTAL);
        int actionsW = Runtime.isTablet(this) ? dp(440) : -1;
        LinearLayout.LayoutParams actionsLp = new LinearLayout.LayoutParams(actionsW, -2);
        actionsLp.gravity = Gravity.CENTER_HORIZONTAL;
        actionsLp.topMargin = dp(12);
        box.addView(actions, actionsLp);

        // Quiet footer links under the action area.
        footerLinks = new LinearLayout(this);
        footerLinks.setGravity(Gravity.CENTER);
        detailsToggle = text("Show details", 12.5f, DIM, false);
        detailsToggle.setAlpha(0.75f);
        detailsToggle.setPadding(dp(12), dp(10), dp(12), dp(6));
        detailsToggle.setOnClickListener(v -> toggleDetails());
        footerLinks.addView(detailsToggle);
        TextView dot2 = text("·", 12.5f, DIM, false);
        dot2.setAlpha(0.55f);
        dot2.setPadding(0, dp(10), 0, dp(6));
        footerLinks.addView(dot2);
        TextView aiLink = text("AI Assistants", 12.5f, DIM, false);
        aiLink.setAlpha(0.85f);
        aiLink.setPadding(dp(12), dp(10), dp(12), dp(6));
        aiLink.setOnClickListener(v -> openAiAssistants());
        footerLinks.addView(aiLink);
        TextView dot = text("·", 12.5f, DIM, false);
        dot.setAlpha(0.55f);
        dot.setPadding(0, dp(10), 0, dp(6));
        footerLinks.addView(dot);
        TextView credits = text("Credits", 12.5f, DIM, false);
        credits.setAlpha(0.75f);
        credits.setPadding(dp(12), dp(10), dp(12), dp(6));
        credits.setOnClickListener(v -> startActivity(new Intent(this, CreditsActivity.class)));
        footerLinks.addView(credits);
        LinearLayout.LayoutParams linksLp = new LinearLayout.LayoutParams(-1, -2);
        linksLp.topMargin = dp(4);
        box.addView(footerLinks, linksLp);
        if (player.studiodroid.BuildConfig.DEBUG && getIntent() != null
                && getIntent().getBooleanExtra("openAiAssistants", false)) {
            handler.post(this::openAiAssistants);
        }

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
        logScroll.setVisibility(View.GONE);
        box.addView(logScroll, new LinearLayout.LayoutParams(-1, 0));

        // Layered root: 1D's deep void radial glow + dot-matrix halo behind a transparent ScrollView,
        // anchored directly to `mark` so it stays centered on the logo as it moves or scrolls.
        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(BG);
        ambientBg = new AmbientVoidBackground(this, builtDark, mark);
        root.addView(ambientBg, new FrameLayout.LayoutParams(-1, -1));
        page = new ScrollView(this);
        page.setBackgroundColor(Color.TRANSPARENT);
        page.setFillViewport(true);
        page.addView(box, new FrameLayout.LayoutParams(-1, -1));
        page.setOnScrollChangeListener((v, sx, sy, osx, osy) -> ambientBg.invalidate());
        mark.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> ambientBg.invalidate());
        root.addView(page, new FrameLayout.LayoutParams(-1, -1));

        // Top-right settings gear (app updates, auto-update, and future home settings).
        FrameLayout gearWrap = new FrameLayout(this);
        gearWrap.setClickable(true);
        gearWrap.setFocusable(true);
        gearWrap.setContentDescription("Settings");
        GradientDrawable gearMask = new GradientDrawable();
        gearMask.setShape(GradientDrawable.OVAL);
        gearMask.setColor(Color.WHITE);
        gearWrap.setBackground(new RippleDrawable(
                ColorStateList.valueOf((LIGHT & 0x00ffffff) | 0x33000000), null, gearMask));
        settingsGearIcon = new ImageView(this);
        settingsGearIcon.setImageResource(R.drawable.ic_settings_gear);
        settingsGearIcon.setColorFilter(DIM);
        settingsGearIcon.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        gearWrap.addView(settingsGearIcon, new FrameLayout.LayoutParams(dp(22), dp(22), Gravity.CENTER));
        settingsBadge = new View(this);
        GradientDrawable dotBg = new GradientDrawable();
        dotBg.setShape(GradientDrawable.OVAL);
        dotBg.setColor(GREEN);
        settingsBadge.setBackground(dotBg);
        settingsBadge.setVisibility(View.GONE);
        FrameLayout.LayoutParams badgeLp = new FrameLayout.LayoutParams(dp(8), dp(8), Gravity.TOP | Gravity.END);
        badgeLp.topMargin = dp(8);
        badgeLp.rightMargin = dp(8);
        gearWrap.addView(settingsBadge, badgeLp);
        gearWrap.setOnClickListener(v -> showAppSettingsDialog());
        FrameLayout.LayoutParams gearLp = new FrameLayout.LayoutParams(dp(44), dp(44), Gravity.TOP | Gravity.END);
        gearLp.topMargin = dp(12);
        gearLp.rightMargin = dp(16);
        root.addView(gearWrap, gearLp);

        setContentView(root);

        // Studio is a mouse program: a tap should click where the finger is (Termux:X11's default is
        // a trackpad, where taps click at the cursor). Only the first run; the user can change it.
        android.content.SharedPreferences prefs = android.preference.PreferenceManager.getDefaultSharedPreferences(this);
        if (!prefs.contains("touchMode"))
            prefs.edit().putString("touchMode", "2").apply();

        startForegroundService(new Intent(this, XServerService.class));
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
        place(button(label, kind, l), kind);
    }

    /** An action of KIND with a square terminal button on its right: the Void Linux shell (TerminalActivity). */
    private void actionWithTerminal(String label, int kind, View.OnClickListener l) {
        LinearLayout row = new LinearLayout(this);
        row.addView(button(label, kind, l), new LinearLayout.LayoutParams(0, -1, 1));
        ImageView terminal = new ImageView(this);
        terminal.setImageResource(R.drawable.ic_terminal);
        terminal.setColorFilter(LIGHT);
        terminal.setScaleType(ImageView.ScaleType.CENTER);
        terminal.setBackground(pill(kind == 0 ? 1 : kind));
        terminal.setClickable(true);
        terminal.setFocusable(true);
        terminal.setContentDescription("Void Linux terminal");
        terminal.setOnClickListener(v -> startActivity(new Intent(this, TerminalActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT | Intent.FLAG_ACTIVITY_SINGLE_TOP)));
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(dp(kind == 0 ? 60 : 54), -1);
        tlp.leftMargin = dp(10);
        row.addView(terminal, tlp);
        place(row, kind);
    }

    private TextView button(String label, int kind, View.OnClickListener l) {
        TextView b = text(label, kind == 2 ? 15 : 17, kind == 0 ? Color.WHITE : kind == 3 ? DANGER : kind == 1 ? LIGHT : DIM, kind != 2);
        b.setGravity(Gravity.CENTER);
        b.setClickable(true);
        b.setFocusable(true);
        b.setBackground(pill(kind));
        b.setOnClickListener(l);
        return b;
    }

    /** A button's rounded face for KIND (0 primary gradient, 1 tonal, 2 plain, 3 danger), with its ripple. */
    private RippleDrawable pill(int kind) {
        GradientDrawable shape;
        if (kind == 0) {
            shape = new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, new int[] {GREEN_TOP, GREEN_BOT});
        } else {
            shape = new GradientDrawable();
            shape.setColor(kind == 1 ? TONAL : kind == 3 ? DANGER_TONAL : 0x00000000);
        }
        int r = dp(kind == 0 ? 20 : 18);
        shape.setCornerRadius(r);
        GradientDrawable mask = new GradientDrawable();
        mask.setColor(Color.WHITE);
        mask.setCornerRadius(r);
        int ripple = kind == 0 ? 0x40ffffff : (LIGHT & 0x00ffffff) | 0x30000000;
        return new RippleDrawable(ColorStateList.valueOf(ripple), shape, mask);
    }

    private void openTerminal() {
        startActivity(new Intent(this, TerminalActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT | Intent.FLAG_ACTIVITY_SINGLE_TOP));
    }

    private void openAiAssistants() {
        startActivity(new Intent(this, player.studiodroid.settings.AiAssistantsActivity.class));
    }

    private void toggleDetails() {
        showLog = !showLog;
        refresh();
        slideLog(showLog);
    }

    /** 1I minimalist secondary text-link row below the primary CTA ("Desktop mode · Terminal · More"). */
    private void secondaryRow(String[] labels, int[] colors, View.OnClickListener[] clicks) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER);
        for (int i = 0; i < labels.length; i++) {
            if (i > 0) {
                TextView dot = text("·", 13.5f, DIM, false);
                dot.setAlpha(0.5f);
                dot.setPadding(dp(4), 0, dp(4), 0);
                row.addView(dot);
            }
            TextView item = text(labels[i], 13.5f, colors[i], true);
            item.setPadding(dp(10), dp(12), dp(10), dp(12));
            item.setClickable(true);
            item.setFocusable(true);
            GradientDrawable mask = new GradientDrawable();
            mask.setColor(Color.WHITE);
            mask.setCornerRadius(dp(12));
            item.setBackground(new RippleDrawable(
                    ColorStateList.valueOf((LIGHT & 0x00ffffff) | 0x26000000), null, mask));
            item.setOnClickListener(clicks[i]);
            row.addView(item);
        }
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
        lp.topMargin = dp(10);
        actions.addView(row, lp);
    }

    private void place(View v, int kind) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, dp(kind == 0 ? 60 : kind == 2 ? 44 : 54));
        lp.topMargin = actions.getChildCount() == 0 ? 0 : dp(kind == 2 ? 4 : 10);
        actions.addView(v, lp);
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

    private ValueAnimator glide;

    /** The hand-off to the Places screen (LogoHandoff): the mark hops to the middle and punches through. */
    private void toPlaces(Intent places, Intent below) {
        if (leaving)
            return;
        leaving = true;
        if (ambientBg != null) ambientBg.animate().alpha(0f).setDuration(130).start();
        glide = LogoHandoff.leave(this, mark, box, BG, places, below, () -> leaving);
    }

    /** Back from Places: the screen as it was. */
    private void resetSplash() {
        leaving = false;
        if (glide != null)
            glide.cancel();
        if (ambientBg != null) {
            ambientBg.animate().cancel();
            ambientBg.setAlpha(1f);
        }
        if (box != null)
            LogoHandoff.reset(mark, box);
    }

    private void openDesktop() {
        boolean pickFirst = Runtime.lowMemoryDevice(this) || Runtime.offlineMode(this);
        // (With no place open where one is picked first, opening the picked one restarts Studio anyway.)
        if ((MobileOverlay.hasActivePlace() || !pickFirst) && MobileOverlay.restartInDesktop(this)) {
            openDisplay();
            return;
        }
        boolean restart = RuntimeService.desktopNeedsRestart();
        MobileOverlay.useDesktopMode(this);
        MobileOverlay.keepAwake(this, 5 * 60_000);
        // On a constrained phone Studio's own start page (WebView2) spends most of the headroom before
        // a place is even chosen. Use the app's picker and start Studio with the selected place.
        if (pickFirst && (restart || !RuntimeService.studioRunning())) {
            toPlaces(new Intent(this, PlacesActivity.class).putExtra(PlacesActivity.EXTRA_DESKTOP, true), null);
            return;
        }
        service(RuntimeService.ACTION_STUDIO);
        openDisplay();
    }

    /** Mobile mode warms Studio while the place picker shows the cached list. */
    private void openMobile() {
        if (!RuntimeService.studioRunning())
            MobileOverlay.prepareMobileMode(this);
        else {
            MobileOverlay.setMobileMode(this, true);
            MobileOverlay.uiReady = false;
        }
        MobileOverlay.keepAwake(this, 5 * 60_000);
        // The empty start page creates WebView2 before the user has chosen a place. Avoid that
        // multi-process memory spike on constrained phones (and in offline mode); the selected place starts directly.
        if (!Runtime.lowMemoryDevice(this) && !Runtime.offlineMode(this) && !RuntimeService.studioRunning())
            startForegroundService(new Intent(this, RuntimeService.class).setAction(RuntimeService.ACTION_STUDIO));
        toPlaces(new Intent(this, PlacesActivity.class), null);
    }

    /** Returns to the running Studio display, or to Places when mobile mode has no active place or sign-in. */
    private void returnToStudio() {
        if (MobileOverlay.enabled && !MobileOverlay.isSigningIn() && !MobileOverlay.hasActivePlace()
                && !RuntimeService.placePending()) {
            toPlaces(new Intent(this, PlacesActivity.class), null);
            return;
        }
        openDisplay();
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
        // With no step's line in what was read (at < 0), all of it is one step's output.
        String[] lines = text.substring(Math.max(0, at)).split("[\r\n]+");
        for (int i = lines.length - 1; i > 0; i--) {
            Matcher m = MB.matcher(lines[i]);
            if (m.find() && Long.parseLong(m.group(2)) > 0) {
                frac = Math.min(1f, Long.parseLong(m.group(1)) / (float) Long.parseLong(m.group(2)));
                break;
            }
            Matcher c = CURL.matcher(lines[i]);
            if (c.find()) { frac = Math.min(1f, Integer.parseInt(c.group(1)) / 100f); break; }
        }
        return new float[] {step, frac};
    }

    /** The furthest step of the setup run on screen (see reached). */
    private static int reachedRun, reachedStep = -1;
    private static float reachedPart;

    /** progress(), never going back within a run. Only the end of the log is read, and a long step (installing
     *  packages) prints enough to push its own first line out of that, which showed "Getting ready" again. */
    private static float[] reached(float[] now) {
        if (reachedRun != RuntimeService.setupRun()) {
            reachedRun = RuntimeService.setupRun();
            reachedStep = -1;
            reachedPart = 0;
        }
        if (now[0] >= reachedStep) {
            reachedStep = (int) now[0];
            reachedPart = now[1];
        } else if (now[0] < 0 && now[1] > 0) {
            reachedPart = now[1];
        }
        return new float[] {reachedStep, reachedPart};
    }

    private static String lastLine(String text) {
        String[] lines = text.split("[\r\n]+");
        for (int i = lines.length - 1; i >= 0; i--) {
            String l = lines[i].trim();
            if (!l.isEmpty() && !CURL.matcher(lines[i]).find() && !l.startsWith("%") && !l.startsWith("Dload")
                    && !SignInReport.isLoadingNoise(l))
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
        if (installing)
            wasInstalling = true;
        else if (!busy && !running) {
            wasInstalling = false;
            openedForSignIn = false;
        }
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
        if (busy && withStudio)
            wasInstalling = true;
        int total = withStudio ? STEPS.length : STEPS.length - 1;

        boolean zen = !busy && !installing && !failed && ready && installed;
        status.setTextSize(zen ? 15f : 20f);
        status.setTextColor(zen ? DIM : TEXT);
        status.setTypeface(zen ? Typeface.DEFAULT : Typeface.create("sans-serif-medium", Typeface.NORMAL));

        float fraction;
        if (busy || installing) {
            float[] p = reached(progress(installing ? setupLog + "\n" + studioLog : setupLog));
            int step = Math.max(0, (int) p[0]);
            String label = p[0] < 0 ? "Getting ready" : STEPS[step][1];
            status.setText(installing ? "Installing Roblox Studio" : "Setting up Void Linux");
            stepLine.setText(label + " (step " + (step + 1) + " of " + total + ")");
            fraction = Math.min(1f, (step + p[1]) / total);
            detail.setText(lastLine(installing ? studioLog : setupLog));
        } else if (failed) {
            // Killed by Android for memory (exit 137; setup.sh says so): nothing is wrong with the setup itself.
            boolean memory = !network && (failure.contains("(137)") || setupLog.contains("Android stopped setup to free memory"));
            status.setText(network ? "Connection lost" : memory ? "Android needed the memory" : "Setup stopped");
            float[] p = reached(progress(setupLog));
            int step = Math.max(0, (int) p[0]);
            stepLine.setText(network ? "Downloads so far are kept. Continue when you're back online."
                    : memory ? "Close other apps (swipe them away in Recents), then continue. What's done so far is kept."
                    : "Stopped while " + Character.toLowerCase(STEPS[step][1].charAt(0)) + STEPS[step][1].substring(1) + " (step " + (step + 1) + " of " + total + ")");
            fraction = Math.min(1f, (step + p[1]) / total);
            detail.setText(failure.replace("setup failed: ", "").split("\n")[0]);
        } else if (zen) {
            String ver = Update.installedName != null && !Update.installedName.isEmpty()
                    ? "  ·  v" + shortVersion(Update.installedName) : "";
            status.setText((running ? "Roblox Studio is running" : "Ready to create") + ver);
            stepLine.setText("");
            fraction = 1;
            detail.setText("");
        } else {
            status.setText(!ready ? "Welcome" : "Void Linux is ready");
            stepLine.setText(!ready ? "Set up the Void Linux runtime to get started."
                    : "Next: install Roblox Studio from Roblox's servers.");
            fraction = !ready ? 0 : (float) (total - 1) / total;
            detail.setText("");
        }
        stepLine.setVisibility(stepLine.getText().length() > 0 ? View.VISIBLE : View.GONE);
        detail.setVisibility(detail.getText().length() > 0 ? View.VISIBLE : View.GONE);
        bar.setVisibility(zen ? View.GONE : View.VISIBLE);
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
            } else if (running) {
                // Back in the Studio display comes here with Studio still running (MobileOverlay.goHome):
                // the display is one tap away (or Recents), closing it is a separate, confirmed choice.
                action("Return to Studio", 0, v -> returnToStudio());
                secondaryRow(
                        new String[] {"Terminal", "Close Studio", "Repair Void"},
                        new int[] {DIM, DANGER, DIM},
                        new View.OnClickListener[] {v -> openTerminal(), v -> confirmCloseStudio(),
                                v -> confirmRepairVoid()}
                );
            } else {
                action("Open Studio", 0, v -> openMobile());
                secondaryRow(
                        new String[] {"Desktop mode", "Terminal", "Repair Void"},
                        new int[] {DIM, DIM, DIM},
                        new View.OnClickListener[] {v -> openDesktop(), v -> openTerminal(),
                                v -> service(RuntimeService.ACTION_SETUP_RUNTIME)}
                );
            }
        }

        // After the install Studio starts in mobile sign-in mode (or mobile Places if already signed in).
        if (wasInstalling && installed && running && !openedForSignIn) {
            openedForSignIn = true;
            wasInstalling = false;
            if (MobileOverlay.isSigningIn())
                openDisplay();
            else
                toPlaces(new Intent(this, PlacesActivity.class), null);
        }

        detailsToggle.setText(showLog ? "Hide details" : "Show details");
        if (showLog)
            showLogText(SignInReport.filterLogForDisplay(
                    tail(Runtime.logFile(this, busy || !installed || failed ? "setup" : "studio"), 6000)));
        if (ready && installed && !busy)
            maybeAskBatteryOptimization();
    }

    /**
     * Only when the log changed: replacing the text every second stopped flings and cleared any
     * selection. New lines are shown only while the log is at its end: scrolled up to read, or with
     * text selected to copy, it stays as it is.
     */
    private void showLogText(String text) {
        ScrollView scroll = (ScrollView) logBox;
        if (text.contentEquals(log.getText()) || log.hasSelection()
                || log.length() > 0 && scroll.canScrollVertically(1))
            return;
        log.setText(text);
        // Selectable text puts its cursor at the start of new text and, once touched, scrolls to it:
        // the log jumped back to the top with every new line.
        if (log.getText() instanceof Spannable)
            Selection.removeSelection((Spannable) log.getText());
        scroll.post(() -> scroll.scrollTo(0, log.getHeight()));
    }

    private ScrollView page;
    private ValueAnimator logSlide;

    /** The log under "Show details" slides open (and the page follows it down) or closed, instead of popping. */
    private void slideLog(boolean open) {
        if (logSlide != null) logSlide.cancel();
        ViewGroup.LayoutParams lp = logBox.getLayoutParams();
        int from = logBox.getVisibility() == View.VISIBLE ? lp.height : 0, to = open ? dp(300) : 0;
        logBox.setVisibility(View.VISIBLE);
        logSlide = ValueAnimator.ofInt(from, to);
        logSlide.setDuration(280);
        logSlide.setInterpolator(new android.view.animation.DecelerateInterpolator(1.6f));
        logSlide.addUpdateListener(a -> {
            lp.height = (int) a.getAnimatedValue();
            logBox.setLayoutParams(lp);
            logBox.setAlpha(Math.min(1f, lp.height / (float) dp(120)));
            if (ambientBg != null) ambientBg.invalidate();
            if (open) page.post(() -> {
                page.scrollTo(0, box.getHeight());
                if (ambientBg != null) ambientBg.invalidate();
            });
        });
        logSlide.addListener(new android.animation.AnimatorListenerAdapter() {
            private boolean cancelled;
            @Override public void onAnimationCancel(android.animation.Animator a) { cancelled = true; }
            @Override public void onAnimationEnd(android.animation.Animator a) {
                if (!open && !cancelled) logBox.setVisibility(View.GONE);
            }
        });
        logSlide.start();
    }

    /** Moves the bar's fill to FRACTION, animated. */
    private void setFraction(float fraction) {
        pendingFraction = fraction;
        // A hidden bar has no width: drawing it would only re-queue itself forever (a 0 ms loop on
        // the main thread). Wait for one layout pass instead, and only while the bar is shown.
        if (bar.getVisibility() != View.VISIBLE) return;
        View track = (View) barFill.getParent();
        int width = track.getWidth();
        if (width == 0) {
            if (!waitingForTrack) {
                waitingForTrack = true;
                track.addOnLayoutChangeListener(trackLaidOut);
            }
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
        if (isFinishing() || isDestroyed())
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

    private void confirmCloseStudio() {
        new AlertDialog.Builder(this)
                .setTitle("Close Roblox Studio?")
                .setMessage("Studio is asked to close; if it does not respond it is stopped. Unsaved changes may be lost.")
                .setPositiveButton("Close Studio", (dialog, which) -> { service(RuntimeService.ACTION_CLOSE); refresh(); })
                .setNegativeButton("Cancel", null)
                .show();
    }

    private void confirmRepairVoid() {
        new AlertDialog.Builder(this)
                .setTitle("Close Roblox Studio and repair Void Linux runtime?")
                .setMessage("Studio is asked to close; if it does not respond it is stopped. Unsaved changes may be lost.")
                .setPositiveButton("Close & repair", (dialog, which) -> {
                    service(RuntimeService.ACTION_CLOSE);
                    new Thread(() -> {
                        long end = System.currentTimeMillis() + 50_000;
                        while (RuntimeService.studioRunning() && System.currentTimeMillis() < end) {
                            try { Thread.sleep(300); } catch (InterruptedException e) { return; }
                        }
                        handler.post(() -> {
                            if (!RuntimeService.studioRunning() && !isFinishing() && !isDestroyed())
                                service(RuntimeService.ACTION_SETUP_RUNTIME);
                        });
                    }, "repair after close").start();
                })
                .setNegativeButton("Cancel", null)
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

    // ---- Void Studio app updates (GitHub Releases) & top-right Settings gear ----------------------------------

    private LinearLayout appUpdateCard;
    private String appUpdateCardKey = "";
    private ImageView settingsGearIcon;
    private View settingsBadge;
    private AlertDialog settingsDialog;
    private TextView settingsUpdateStatus;
    private TextView settingsUpdateAction;
    private final AppUpdater.Listener appUpdateListener = () -> {
        if (isFinishing() || isDestroyed()) return;
        showAppUpdateCard();
        refreshSettingsDialog();
        if ("ready".equals(AppUpdater.state) && AppUpdater.autoInstallPending) {
            tryInstallAppUpdate();
        }
    };

    private void showAppUpdateCard() {
        if (appUpdateCard == null) return;
        String state = AppUpdater.state;
        AppUpdater.ReleaseInfo rel = AppUpdater.release;
        String ver = rel != null ? rel.displayVersion() : "";
        boolean hasUpdate = ("available".equals(state) || "ready".equals(state)) && rel != null;
        if (settingsBadge != null) settingsBadge.setVisibility(hasUpdate ? View.VISIBLE : View.GONE);
        if (settingsGearIcon != null) settingsGearIcon.setColorFilter(hasUpdate ? LIGHT : DIM);

        boolean show = !AppUpdater.dismissed
                && ("available".equals(state) || "downloading".equals(state) || "ready".equals(state)
                || ("error".equals(state) && (AppUpdater.wasManualCheck() || rel != null)));
        String key = show + "|" + state + "|" + ver + "|" + AppUpdater.progress + "|" + AppUpdater.error;
        if (key.equals(appUpdateCardKey)) return;
        appUpdateCardKey = key;
        appUpdateCard.removeAllViews();
        appUpdateCard.setVisibility(show ? View.VISIBLE : View.GONE);
        if (!show) return;

        if ("available".equals(state) && rel != null) {
            appUpdateCard.setBackground(null);
            appUpdateCard.setPadding(0, 0, 0, 0);
            TextView chip = text("Void Studio " + ver + " available  →", 13, LIGHT, true);
            chip.setGravity(Gravity.CENTER);
            chip.setPadding(dp(20), dp(9), dp(20), dp(9));
            GradientDrawable bg = rounded(CHIP_BG, dp(20), CHIP_EDGE);
            GradientDrawable mask = new GradientDrawable();
            mask.setColor(Color.WHITE);
            mask.setCornerRadius(dp(20));
            chip.setBackground(new RippleDrawable(ColorStateList.valueOf((LIGHT & 0x00ffffff) | 0x33000000), bg, mask));
            chip.setClickable(true);
            chip.setFocusable(true);
            chip.setOnClickListener(v -> new AlertDialog.Builder(this)
                    .setTitle("Update Void Studio to " + ver + "?")
                    .setMessage("A new release is available on GitHub (" + ver + "). "
                            + "Download and install it now? You can also enable auto-update in Settings.")
                    .setPositiveButton("Update", (d, w) -> AppUpdater.startDownload(this, true))
                    .setNeutralButton("Settings", (d, w) -> showAppSettingsDialog())
                    .setNegativeButton("Not now", null)
                    .show());
            appUpdateCard.addView(chip, new LinearLayout.LayoutParams(-2, -2));
            return;
        }

        boolean bad = "error".equals(state);
        appUpdateCard.setPadding(dp(16), dp(14), dp(16), dp(16));
        appUpdateCard.setBackground(rounded(CARD, dp(16), bad ? DANGER : CARD_EDGE));
        String title, body;
        if ("downloading".equals(state)) {
            title = "Downloading Void Studio " + ver;
            body = AppUpdater.progress.isEmpty() ? "Starting the download…" : AppUpdater.progress;
        } else if ("ready".equals(state)) {
            title = "Void Studio " + ver + " ready";
            body = "The update is downloaded and verified. Tap below to install it.";
        } else {
            title = "App update didn't finish";
            body = AppUpdater.error.isEmpty() ? "Could not download the release from GitHub." : AppUpdater.error;
        }
        appUpdateCard.addView(text(title, 15, bad ? DANGER : TEXT, true));
        TextView why = text(body, 13, DIM, false);
        why.setPadding(0, dp(4), 0, 0);
        appUpdateCard.addView(why);

        if ("downloading".equals(state) && AppUpdater.fraction >= 0) {
            FrameLayout track = new FrameLayout(this);
            track.setBackground(rounded(TRACK, dp(3), 0));
            View fill = new View(this);
            fill.setBackground(rounded(GREEN, dp(3), 0));
            track.addView(fill, new FrameLayout.LayoutParams(0, -1));
            track.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> {
                ViewGroup.LayoutParams lp = fill.getLayoutParams();
                int w = Math.round((r - l) * AppUpdater.fraction);
                if (lp.width != w) { lp.width = w; fill.setLayoutParams(lp); }
            });
            LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(-1, dp(6));
            tlp.topMargin = dp(12);
            appUpdateCard.addView(track, tlp);
            MobileOverlay.keepAwake(this, 60_000);
        }

        TextView btn = null;
        if ("ready".equals(state)) {
            btn = button("Install update", 0, v -> tryInstallAppUpdate());
        } else if ("error".equals(state)) {
            btn = button(rel != null ? "Try again" : "Check again", 1, v -> {
                if (rel != null) AppUpdater.startDownload(this, true);
                else AppUpdater.check(this, true);
            });
        }
        if (btn != null) {
            LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(-1, dp(48));
            blp.topMargin = dp(12);
            appUpdateCard.addView(btn, blp);
        }
    }

    private AlertDialog installPermissionDialog;

    private void tryInstallAppUpdate() {
        // Only a missing permission is asked about; launchInstaller says so through waitingForInstallPermission.
        if (AppUpdater.launchInstaller(this) || !AppUpdater.waitingForInstallPermission) return;
        if (installPermissionDialog != null && installPermissionDialog.isShowing()) return;
        installPermissionDialog = new AlertDialog.Builder(this)
                .setTitle("Allow app updates")
                .setMessage("Android needs permission for Void Studio to install downloaded updates. "
                        + "Enable \"Allow from this source\" and return here to continue.")
                .setPositiveButton("Open Settings", (d, w) -> {
                    try {
                        startActivity(new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                                Uri.parse("package:" + getPackageName())));
                    } catch (ActivityNotFoundException ignored) {
                    }
                })
                .setNegativeButton("Cancel", (d, w) -> {
                    AppUpdater.waitingForInstallPermission = false;
                    AppUpdater.autoInstallPending = false;
                })
                .show();
    }

    private boolean exportingLogs;
    private TextView exportButton;

    private void exportLogs() {
        if (exportingLogs) return;
        if (!RuntimeService.ready(this)) {
            android.widget.Toast.makeText(this, "Finish setup before exporting logs.",
                    android.widget.Toast.LENGTH_LONG).show();
            return;
        }
        exportingLogs = true;
        updateExportButton();
        new Thread(() -> {
            String report = null;
            try {
                RuntimeService.installAssets(getApplicationContext(), Runtime.rootfs(this));
                player.studiodroid.runtime.AppExits.write(this);
                Process process = Runtime.script(this, false, "debug-void-studio.sh").start();
                try (java.io.BufferedReader reader = new java.io.BufferedReader(
                        new java.io.InputStreamReader(process.getInputStream(), java.nio.charset.StandardCharsets.UTF_8))) {
                    String marker = "[void-studio] export: ";
                    String path = null;
                    for (String line; (line = reader.readLine()) != null; )
                        if (line.startsWith(marker)) path = line.substring(marker.length()).trim();
                    if (process.waitFor() == 0 && FilePickerActivity.checkedExport(this, path, true) != null)
                        report = path;
                } finally {
                    process.destroy();
                }
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            } catch (java.io.IOException | RuntimeException error) {
                android.util.Log.w("StudioDroid", "Could not generate diagnostic report", error);
            }
            String file = report;
            handler.post(() -> {
                exportingLogs = false;
                if (isFinishing() || isDestroyed()) return;
                updateExportButton();
                if (settingsDialog == null || !settingsDialog.isShowing()) return;
                if (file == null) {
                    android.widget.Toast.makeText(this, "Could not export logs. Try again from the Terminal.",
                            android.widget.Toast.LENGTH_LONG).show();
                    return;
                }
                startActivity(new Intent(this, FilePickerActivity.class)
                        .putExtra(FilePickerActivity.EXTRA_ACTION, "export")
                        .putExtra(FilePickerActivity.EXTRA_FILE, file)
                        .putExtra(FilePickerActivity.EXTRA_RETURN_ONLY, true));
            });
        }, "debug-report").start();
    }

    private void updateExportButton() {
        if (exportButton == null) return;
        exportButton.setEnabled(!exportingLogs);
        exportButton.setText(exportingLogs ? "Preparing logs…" : "Export logs");
    }

    private void showAppSettingsDialog() {
        if (settingsDialog != null && settingsDialog.isShowing()) {
            refreshSettingsDialog();
            return;
        }
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(rounded(CARD, dp(20), CARD_EDGE));

        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setPadding(dp(22), dp(20), dp(22), dp(14));
        LinearLayout titleCol = new LinearLayout(this);
        titleCol.setOrientation(LinearLayout.VERTICAL);
        titleCol.addView(text("Settings", 20, TEXT, true));
        TextView verLine = text("Void Studio " + AppUpdater.currentVersionLabel(this), 12.5f, DIM, false);
        verLine.setPadding(0, dp(2), 0, 0);
        titleCol.addView(verLine);
        header.addView(titleCol, new LinearLayout.LayoutParams(0, -2, 1f));

        TextView closeX = text("✕", 16, DIM, false);
        closeX.setGravity(Gravity.CENTER);
        closeX.setContentDescription("Close settings");
        GradientDrawable xMask = new GradientDrawable();
        xMask.setShape(GradientDrawable.OVAL);
        xMask.setColor(Color.WHITE);
        closeX.setBackground(new RippleDrawable(
                ColorStateList.valueOf((LIGHT & 0x00ffffff) | 0x33000000), null, xMask));
        closeX.setClickable(true);
        closeX.setFocusable(true);
        header.addView(closeX, new LinearLayout.LayoutParams(dp(36), dp(36)));
        card.addView(header, new LinearLayout.LayoutParams(-1, -2));

        View divider = new View(this);
        divider.setBackgroundColor(CARD_EDGE);
        LinearLayout.LayoutParams divLp = new LinearLayout.LayoutParams(-1, Math.max(1, dp(1)));
        divLp.leftMargin = dp(22);
        divLp.rightMargin = dp(22);
        card.addView(divider, divLp);

        ScrollView scroll = new ScrollView(this);
        LinearLayout content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setPadding(dp(22), dp(14), dp(22), dp(20));

        content.addView(text("App Updates", 13.5f, LIGHT, true));
        settingsUpdateStatus = text("", 13, DIM, false);
        settingsUpdateStatus.setPadding(0, dp(4), 0, dp(10));
        content.addView(settingsUpdateStatus);

        content.addView(settingsSwitchRow(
                "Auto-update",
                "Download and install new GitHub releases automatically",
                AppUpdater.isAutoUpdate(this),
                checked -> AppUpdater.setAutoUpdate(this, checked)));

        content.addView(settingsSwitchRow(
                "Include pre-releases",
                "Also check pre-release builds on GitHub",
                AppUpdater.includePrereleases(this),
                checked -> AppUpdater.setIncludePrereleases(this, checked)));

        settingsUpdateAction = button("Check for updates", 0, v -> {
            String s = AppUpdater.state;
            if ("ready".equals(s)) {
                tryInstallAppUpdate();
            } else if ("available".equals(s) && AppUpdater.release != null) {
                AppUpdater.startDownload(this, true);
            } else if (!"checking".equals(s) && !"downloading".equals(s)) {
                AppUpdater.check(this, true);
            }
        });
        LinearLayout.LayoutParams actLp = new LinearLayout.LayoutParams(-1, dp(48));
        actLp.topMargin = dp(14);
        content.addView(settingsUpdateAction, actLp);

        TextView ghLink = text("View releases on GitHub  →", 13, LIGHT, false);
        ghLink.setGravity(Gravity.CENTER);
        ghLink.setPadding(dp(8), dp(14), dp(8), dp(2));
        ghLink.setOnClickListener(v -> {
            try {
                startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(AppUpdater.RELEASES_PAGE_URL)));
            } catch (ActivityNotFoundException ignored) {
            }
        });
        content.addView(ghLink, new LinearLayout.LayoutParams(-1, -2));

        View divider2 = new View(this);
        divider2.setBackgroundColor(CARD_EDGE);
        LinearLayout.LayoutParams div2Lp = new LinearLayout.LayoutParams(-1, Math.max(1, dp(1)));
        div2Lp.topMargin = dp(14);
        div2Lp.bottomMargin = dp(14);
        content.addView(divider2, div2Lp);
        content.addView(text("Troubleshooting", 13.5f, LIGHT, true));
        content.addView(settingsSwitchRow(
                "Compatibility display",
                "For a black or frozen Studio screen. Slower; used the next time Studio starts",
                getSharedPreferences("runtime", MODE_PRIVATE).getBoolean("legacyDrawing", false),
                this::setCompatibilityDisplay));

        exportButton = button("Export logs", 1, v -> exportLogs());
        updateExportButton();
        content.addView(exportButton, new LinearLayout.LayoutParams(-1, dp(48)));
        TextView review = text("Save a diagnostic report as a text file. Review it before sharing.", 13, DIM, false);
        review.setPadding(0, dp(6), 0, 0);
        content.addView(review);
        scroll.addView(content);
        card.addView(scroll, new LinearLayout.LayoutParams(-1, 0, 1f));
        AlertDialog dialog = new AlertDialog.Builder(this)
                .setView(card)
                .create();
        closeX.setOnClickListener(v -> dialog.dismiss());
        dialog.setOnDismissListener(d -> {
            settingsDialog = null;
            exportButton = null;
            settingsUpdateStatus = null;
            settingsUpdateAction = null;
        });
        settingsDialog = dialog;
        refreshSettingsDialog();
        dialog.show();
        if (dialog.getWindow() != null) {
            dialog.getWindow().setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(Color.TRANSPARENT));
        }
    }

    /** The X server's legacy drawing (XServerService): for a GPU driver that cannot share screen buffers safely.
     *  The server reads it when it starts, so an idle one is stopped here. */
    private void setCompatibilityDisplay(boolean on) {
        getSharedPreferences("runtime", MODE_PRIVATE).edit().putBoolean("legacyDrawing", on).apply();
        if (RuntimeService.studioRunning() || RuntimeService.studioStarting())   // not under a Studio's feet
            android.widget.Toast.makeText(this, "Close Studio from its notification for this to apply.",
                    android.widget.Toast.LENGTH_LONG).show();
        else
            stopService(new Intent(this, XServerService.class));
    }

    private LinearLayout settingsSwitchRow(String title, String subtitle, boolean initial,
                                           java.util.function.Consumer<Boolean> onToggle) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(0, dp(8), 0, dp(8));

        LinearLayout labels = new LinearLayout(this);
        labels.setOrientation(LinearLayout.VERTICAL);
        labels.addView(text(title, 14.5f, TEXT, true));
        TextView sub = text(subtitle, 12, DIM, false);
        sub.setPadding(0, dp(2), dp(12), 0);
        labels.addView(sub);
        row.addView(labels, new LinearLayout.LayoutParams(0, -2, 1f));

        Switch sw = new Switch(this);
        sw.setChecked(initial);
        int[][] states = new int[][] {new int[] {android.R.attr.state_checked}, new int[0]};
        sw.setThumbTintList(new ColorStateList(states, new int[] {LIGHT, DIM}));
        sw.setTrackTintList(new ColorStateList(states, new int[] {GREEN, 0xff465249}));
        sw.setOnCheckedChangeListener((b, checked) -> onToggle.accept(checked));
        row.addView(sw, new LinearLayout.LayoutParams(-2, -2));
        row.setOnClickListener(v -> sw.toggle());
        return row;
    }

    private void refreshSettingsDialog() {
        if (settingsUpdateStatus == null || settingsUpdateAction == null) return;
        String s = AppUpdater.state;
        AppUpdater.ReleaseInfo rel = AppUpdater.release;
        String ver = rel != null ? rel.displayVersion() : "";
        switch (s) {
            case "checking":
                settingsUpdateStatus.setText("Checking GitHub for releases…");
                settingsUpdateStatus.setTextColor(DIM);
                settingsUpdateAction.setText("Checking…");
                settingsUpdateAction.setEnabled(false);
                settingsUpdateAction.setAlpha(0.6f);
                break;
            case "downloading":
                settingsUpdateStatus.setText("Downloading " + ver
                        + (AppUpdater.progress.isEmpty() ? "…" : " (" + AppUpdater.progress + ")"));
                settingsUpdateStatus.setTextColor(LIGHT);
                settingsUpdateAction.setText("Downloading…");
                settingsUpdateAction.setEnabled(false);
                settingsUpdateAction.setAlpha(0.6f);
                break;
            case "ready":
                settingsUpdateStatus.setText("Void Studio " + ver + " is downloaded and ready to install.");
                settingsUpdateStatus.setTextColor(LIGHT);
                settingsUpdateAction.setText("Install " + ver);
                settingsUpdateAction.setEnabled(true);
                settingsUpdateAction.setAlpha(1f);
                break;
            case "available":
                settingsUpdateStatus.setText("Update available: " + ver);
                settingsUpdateStatus.setTextColor(LIGHT);
                settingsUpdateAction.setText("Download & install " + ver);
                settingsUpdateAction.setEnabled(true);
                settingsUpdateAction.setAlpha(1f);
                break;
            case "up_to_date":
                settingsUpdateStatus.setText("You're up to date.");
                settingsUpdateStatus.setTextColor(DIM);
                settingsUpdateAction.setText("Check for updates");
                settingsUpdateAction.setEnabled(true);
                settingsUpdateAction.setAlpha(1f);
                break;
            case "error":
                settingsUpdateStatus.setText(AppUpdater.error.isEmpty()
                        ? "Couldn't check for updates." : AppUpdater.error);
                settingsUpdateStatus.setTextColor(DANGER);
                settingsUpdateAction.setText("Try again");
                settingsUpdateAction.setEnabled(true);
                settingsUpdateAction.setAlpha(1f);
                break;
            default:
                settingsUpdateStatus.setText("Updates come from GitHub Releases (void-studio).");
                settingsUpdateStatus.setTextColor(DIM);
                settingsUpdateAction.setText("Check for updates");
                settingsUpdateAction.setEnabled(true);
                settingsUpdateAction.setAlpha(1f);
                break;
        }
    }

    // ---- Roblox Studio updates -------------------------------------------------------------------------------

    /** Where a Studio build Void Studio can't wire multi-touch into sends people: the project's releases. */
    static final String GITHUB_URL = AppUpdater.RELEASES_PAGE_URL;
    private static final long UPDATE_CHECK_EVERY = 30 * 60_000L;

    /** The update's state, kept across this screen being made again (a theme change) while it downloads. */
    private static final class Update {
        static volatile String state = "idle";   // idle checking available updating building updated failed error
        static volatile String installedName = "", latestName = "", reason = "", progress = "";
        static volatile float fraction = -1;
        static volatile long checkedAt;
        static volatile boolean dismissed;
    }

    private LinearLayout updateCard;
    private String updateCardKey = "";

    private String appVersion() {
        try {
            android.content.pm.PackageInfo info = getPackageManager().getPackageInfo(getPackageName(), 0);
            return info.versionName + "-" + androidx.core.content.pm.PackageInfoCompat.getLongVersionCode(info);
        } catch (Exception e) {
            return "0";
        }
    }

    /** "0.749.0.7491234" → "0.749" (what Studio's own About shows first). */
    private static String shortVersion(String name) {
        if (name == null || name.isEmpty()) return "the new version";
        String[] parts = name.split("\\.");
        return parts.length >= 2 ? parts[0] + "." + parts[1] : name;
    }

    /** Asks Roblox for its current Studio build (studio.sh update-check) at most every UPDATE_CHECK_EVERY. */
    private void maybeCheckForUpdate() {
        long now = System.currentTimeMillis();
        String state = Update.state;
        if (state.equals("checking") || state.equals("updating") || state.equals("building")) return;
        if (now - Update.checkedAt < UPDATE_CHECK_EVERY) return;
        if (!RuntimeService.ready(this) || !RuntimeService.studioInstalled(Runtime.rootfs(this)) || RuntimeService.busy())
            return;
        Update.checkedAt = now;
        Update.state = "checking";
        String version = appVersion();
        new Thread(() -> runUpdateScript("update-check", version), "studio update check").start();
    }

    private static boolean updateWanted, refused;   // (refused: Roblox no longer lets the installed build in)

    /** "Update now" on the open place's out-of-date notice: the update starts as this screen comes up. */
    public static void updateWhenShown() {
        updateWanted = refused = true;
    }

    private void startUpdate() {
        Update.state = "updating";
        Update.progress = "";
        Update.fraction = -1;
        Update.dismissed = false;
        showUpdateCard();
        String version = appVersion();
        new Thread(() -> runUpdateScript("update", version), "studio update").start();
    }

    /** Runs studio.sh COMMAND and follows its lines: download progress, the build, then its RESULT. */
    private void runUpdateScript(String command, String version) {
        String before = Update.state;
        org.json.JSONObject result = null;
        try {
            // The scripts of this app build in the rootfs first (they are refreshed as Studio starts, and the home
            // screen checks before that: just after an app update the old studio.sh had no update command).
            RuntimeService.installAssets(getApplicationContext(), Runtime.rootfs(this));
            Process p = Runtime.script(getApplicationContext(), false, "studio.sh", command, version).start();
            java.io.BufferedReader in = new java.io.BufferedReader(new java.io.InputStreamReader(p.getInputStream()));
            Pattern mb = Pattern.compile("(\\d+) / (\\d+) MB");
            for (String line; (line = in.readLine()) != null; ) {
                Matcher m = mb.matcher(line);
                if (m.find()) {
                    long done = Long.parseLong(m.group(1)), total = Math.max(1, Long.parseLong(m.group(2)));
                    Update.fraction = Math.min(1f, done / (float) total);
                    Update.progress = done + " / " + total + " MB";
                } else if (line.contains("building:")) {
                    Update.state = "building";
                    Update.fraction = -1;
                } else if (line.startsWith("RESULT ")) {
                    result = new org.json.JSONObject(line.substring(7));
                }
                handler.post(this::showUpdateCard);
            }
            p.waitFor();
        } catch (Exception e) {
            Update.reason = String.valueOf(e.getMessage());
        }
        String state = result != null ? result.optString("state", "error") : "error";
        if (result != null) {
            Update.installedName = result.optString("installedName", Update.installedName);
            Update.latestName = result.optString("latestName", Update.latestName);
            Update.reason = result.optString("reason", result.optString("error", ""));
        }
        if (command.equals("update-check")) {
            // A failed check (no network, Roblox down) is no news: nothing is shown.
            Update.state = state.equals("available") || state.equals("failed") ? state : "idle";
        } else {
            Update.state = state.equals("updated") || state.equals("failed") ? state
                    : state.equals("current") ? "idle" : "error";
            if (state.equals("busy")) Update.state = before;
            if (state.equals("updated")) refused = false;
        }
        handler.post(this::showUpdateCard);
    }

    /** The update chip (1I hairline pill when available) or compact status card while updating/building/failed. */
    private void showUpdateCard() {
        if (updateCard == null) return;
        String state = Update.state;
        String key = state + "|" + Update.progress + "|" + Update.latestName + "|" + Update.reason + "|" + Update.dismissed;
        if (key.equals(updateCardKey)) return;
        updateCardKey = key;
        updateCard.removeAllViews();
        boolean show = !Update.dismissed && !state.equals("idle") && !state.equals("checking");
        updateCard.setVisibility(show ? View.VISIBLE : View.GONE);
        if (!show) return;
        String have = shortVersion(Update.installedName), next = shortVersion(Update.latestName);
        if (state.equals("available")) {
            // 1I Minimalist Zen hairline pill chip under the subtitle; tapping explains the safe build & confirms.
            updateCard.setBackground(null);
            updateCard.setPadding(0, 0, 0, 0);
            boolean patch = next.equals(have);   // Roblox also ships newer builds under the same number
            TextView chip = text((patch ? "Update Roblox Studio" : "Update to " + next) + "  →", 13, LIGHT, true);
            chip.setGravity(Gravity.CENTER);
            chip.setPadding(dp(20), dp(9), dp(20), dp(9));
            GradientDrawable bg = rounded(CHIP_BG, dp(20), CHIP_EDGE);
            GradientDrawable mask = new GradientDrawable();
            mask.setColor(Color.WHITE);
            mask.setCornerRadius(dp(20));
            chip.setBackground(new RippleDrawable(ColorStateList.valueOf((LIGHT & 0x00ffffff) | 0x33000000), bg, mask));
            chip.setClickable(true);
            chip.setFocusable(true);
            chip.setOnClickListener(v -> new AlertDialog.Builder(this)
                    .setTitle(patch ? "Update Roblox Studio?" : "Update Roblox Studio to " + next + "?")
                    .setMessage((patch ? "A newer build of Roblox Studio " + next + " is out."
                            : "Roblox Studio " + next + " is out (you have " + have + ").")
                            + " Void Studio builds it first: if multi-touch can't be wired into it, you stay on "
                            + (patch ? "the one you have." : have + "."))
                    .setPositiveButton("Update", (d, w) -> startUpdate())
                    .setNegativeButton("Not now", null)
                    .show());
            updateCard.addView(chip, new LinearLayout.LayoutParams(-2, -2));
            return;
        }
        boolean bad = state.equals("failed") || state.equals("error");
        updateCard.setPadding(dp(16), dp(14), dp(16), dp(16));
        updateCard.setBackground(rounded(CARD, dp(16), bad ? DANGER : CARD_EDGE));
        String title, body;
        switch (state) {
            case "updating":
                title = "Downloading Roblox Studio " + next;
                body = Update.progress.isEmpty() ? "Starting the download…" : Update.progress
                        + (refused ? "" : ". Studio " + have + " keeps working meanwhile.");
                break;
            case "building":
                title = "Building Roblox Studio " + next;
                body = "Wiring multi-touch into the new build…";
                break;
            case "updated":
                title = "Roblox Studio updated";
                body = "Now on " + shortVersion(Update.installedName) + ". It starts the next time you open Studio.";
                break;
            case "failed":
                title = "Build failed";
                body = "Roblox Studio " + next + " changed too much for Void Studio to wire up multi-touch, so it"
                        + " wasn't installed. You're still on " + have
                        + (refused ? ", which Roblox no longer accepts" : ", which keeps working") + ". Wait for a Void"
                        + " Studio update.";
                break;
            default:
                title = "Update didn't finish";
                body = Update.reason.isEmpty() ? "Something went wrong. Studio " + have + " is unchanged."
                        : Update.reason + ". Studio " + have + " is unchanged.";
        }
        updateCard.addView(text(title, 15, bad ? DANGER : TEXT, true));
        TextView why = text(body, 13, DIM, false);
        why.setPadding(0, dp(4), 0, 0);
        updateCard.addView(why);
        if (state.equals("updating") && Update.fraction >= 0) {
            FrameLayout track = new FrameLayout(this);
            track.setBackground(rounded(TRACK, dp(3), 0));
            View fill = new View(this);
            fill.setBackground(rounded(GREEN, dp(3), 0));
            track.addView(fill, new FrameLayout.LayoutParams(0, -1));
            track.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> {
                ViewGroup.LayoutParams lp = fill.getLayoutParams();
                int w = Math.round((r - l) * Update.fraction);
                if (lp.width != w) { lp.width = w; fill.setLayoutParams(lp); }
            });
            LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(-1, dp(6));
            tlp.topMargin = dp(12);
            updateCard.addView(track, tlp);
        }
        TextView button = null;
        if (state.equals("failed")) button = button("Check GitHub for a Void Studio update", 1, v -> {
            try {
                startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(GITHUB_URL)));
            } catch (ActivityNotFoundException ignored) {
            }
        });
        else if (state.equals("error")) button = button("Try again", 1, v -> startUpdate());
        else if (state.equals("updated")) button = button("OK", 2, v -> {
            Update.dismissed = true;
            showUpdateCard();
        });
        if (button != null) {
            LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(-1, dp(state.equals("updated") ? 44 : 50));
            blp.topMargin = dp(12);
            updateCard.addView(button, blp);
        }
        if (state.equals("updating") || state.equals("building"))
            MobileOverlay.keepAwake(this, 60_000);   // a download the user is watching
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (builtDark != StudioTheme.dark(this)) {
            recreate();
            return;
        }
        if (!XServerService.isServerAlive())
            startForegroundService(new Intent(this, XServerService.class));
        resetSplash();
        handler.post(tick);
        showUpdateCard();
        if (updateWanted) {
            updateWanted = false;
            if (!Update.state.equals("updating") && !Update.state.equals("building")) startUpdate();
        }
        maybeCheckForUpdate();
        AppUpdater.addListener(appUpdateListener);
        AppUpdater.cleanupCache(this);
        showAppUpdateCard();
        AppUpdater.maybeCheck(this);
        if ("ready".equals(AppUpdater.state)) {
            // An auto-update that finished while this screen was away opens now. Once the install permission
            // has been asked for, only granting it opens the installer: coming back without it asks nothing.
            if (AppUpdater.autoInstallPending && !AppUpdater.waitingForInstallPermission)
                tryInstallAppUpdate();
            else if (AppUpdater.waitingForInstallPermission && getPackageManager().canRequestPackageInstalls())
                AppUpdater.launchInstaller(this);
        }
    }

    @Override
    protected void onPause() {
        AppUpdater.removeListener(appUpdateListener);
        handler.removeCallbacks(tick);
        if (waitingForTrack) {
            waitingForTrack = false;
            ((View) barFill.getParent()).removeOnLayoutChangeListener(trackLaidOut);
        }
        super.onPause();
    }

    /** 1D ambient background: smooth Gaussian-eased radial emerald glow + radial dot-matrix halo, centered directly
     *  on the Void logo mark and tracking it smoothly as the layout shifts or scrolls (e.g. when details open). */
    private static final class AmbientVoidBackground extends View {
        private final boolean dark;
        private final View anchor;
        private final android.graphics.Paint glowPaint = new android.graphics.Paint(
                android.graphics.Paint.ANTI_ALIAS_FLAG | android.graphics.Paint.DITHER_FLAG);
        private final android.graphics.Paint dotPaint = new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG);
        private final android.graphics.Matrix shaderMatrix = new android.graphics.Matrix();
        private final int[] anchorLoc = new int[2], selfLoc = new int[2];
        private android.graphics.RadialGradient glowShader;
        private float shaderRadius;

        AmbientVoidBackground(android.content.Context ctx, boolean dark, View anchor) {
            super(ctx);
            this.dark = dark;
            this.anchor = anchor;
            dotPaint.setColor(GREEN);
        }

        private static float smoothstep(float edge0, float edge1, float x) {
            float t = Math.max(0f, Math.min(1f, (x - edge0) / (edge1 - edge0)));
            return t * t * (3f - 2f * t);
        }

        @Override
        protected void onDraw(android.graphics.Canvas canvas) {
            int w = getWidth(), h = getHeight();
            if (w <= 0 || h <= 0) return;
            float d = getResources().getDisplayMetrics().density;
            float cx = w * 0.5f;
            float cy = Math.min(h * 0.31f, 260 * d);
            if (anchor != null && anchor.getWidth() > 0 && anchor.getHeight() > 0) {
                anchor.getLocationInWindow(anchorLoc);
                getLocationInWindow(selfLoc);
                cx = anchorLoc[0] - selfLoc[0] + anchor.getWidth() * 0.5f;
                cy = anchorLoc[1] - selfLoc[1] + anchor.getHeight() * 0.5f;
            }
            float radius = Math.min(w * 0.78f, 270 * d);
            if (glowShader == null || Math.abs(radius - shaderRadius) > 1f) {
                shaderRadius = radius;
                // Smooth multi-stop Gaussian-like falloff (no visible ring seam or banding).
                float peak = dark ? 0.30f : 0.14f;
                float[] stops = {0f, 0.16f, 0.34f, 0.54f, 0.74f, 0.90f, 1f};
                float[] curve = {1f, 0.82f, 0.52f, 0.25f, 0.09f, 0.02f, 0f};
                int[] colors = new int[stops.length];
                for (int i = 0; i < stops.length; i++) {
                    int a = Math.round(peak * curve[i] * 255f);
                    colors[i] = (a << 24) | (GREEN & 0x00ffffff);
                }
                glowShader = new android.graphics.RadialGradient(
                        0f, 0f, radius, colors, stops, android.graphics.Shader.TileMode.CLAMP);
                glowPaint.setShader(glowShader);
            }
            shaderMatrix.setTranslate(cx, cy);
            glowShader.setLocalMatrix(shaderMatrix);
            canvas.drawCircle(cx, cy, radius, glowPaint);

            // Subtle radial dot-matrix halo centered on the logo, with smooth inner & outer feathering.
            float step = 22f * d;
            float innerFadeStart = 28f * d, innerFadeEnd = 52f * d;
            float outerFadeStart = 88f * d, outerFadeEnd = 156f * d;
            float dotR = 1.45f * d;
            int maxAlpha = dark ? 110 : 62;
            int count = (int) Math.ceil(outerFadeEnd / step);
            for (int row = -count; row <= count; row++) {
                float dy = row * step;
                for (int col = -count; col <= count; col++) {
                    float dx = col * step;
                    float dist = (float) Math.hypot(dx, dy);
                    if (dist <= innerFadeStart || dist >= outerFadeEnd) continue;
                    float alphaFactor = smoothstep(innerFadeStart, innerFadeEnd, dist)
                            * (1f - smoothstep(outerFadeStart, outerFadeEnd, dist));
                    int alpha = Math.round(alphaFactor * maxAlpha);
                    if (alpha < 4) continue;
                    dotPaint.setAlpha(alpha);
                    canvas.drawCircle(cx + dx, cy + dy, dotR, dotPaint);
                }
            }
        }
    }
}

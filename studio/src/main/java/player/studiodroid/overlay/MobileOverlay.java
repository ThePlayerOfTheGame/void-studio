package player.studiodroid.overlay;

import player.studiodroid.R;
import player.studiodroid.home.HomeActivity;
import player.studiodroid.input.StudioInput;
import player.studiodroid.places.FilePickerActivity;
import player.studiodroid.places.PlacesActivity;
import player.studiodroid.runtime.Runtime;
import player.studiodroid.runtime.RuntimeService;
import player.studiodroid.runtime.XServerService;
import player.studiodroid.settings.ExperienceSettingsActivity;
import player.studiodroid.ui.StudioTheme;

import android.animation.ObjectAnimator;
import android.animation.ValueAnimator;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.res.ColorStateList;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Rect;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.os.FileObserver;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.animation.LinearInterpolator;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.PopupMenu;
import android.widget.TextView;

import com.termux.x11.LorieView;
import com.termux.x11.MainActivity;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.file.Files;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Desktop and mobile mode on the display.
 *
 * Desktop mode shows Studio's whole window, fitted to the screen by fill.py. Mobile mode shows only
 * Studio's 3D view, scaled to fill the display, with Studio's touch layout plugin
 * (scripts/StudioDroidTouch.luau) drawing the controls inside it:
 *
 * - the app writes the view's size into /tmp/studio-droid-mode ("mobile W H");
 * - fill.py fits the X screen within a pixel budget (Studio's panels and ribbon still exist around it)
 *   and reports the actual 3D view's rectangle in /tmp/studio-droid-crop;
 * - the app sets that X screen size (a custom resolution) and has the renderer draw only the rectangle
 *   (LorieView.setCrop); touches map through the same rectangle. While a Studio dialog is open the crop
 *   is lifted so the dialog can be reached.
 *
 * Studio's own UI is never shown in mobile mode: until the 3D view is cropped (Studio starting, a place
 * opening) a cover stands in front, and the app's place picker (PlacesActivity) replaces Studio's start
 * page (fill.py reports "page home" with the crop) and opens when the touch layout's place name is
 * tapped (fill.py writes "places" to /tmp/studio-droid-request).
 */
public final class MobileOverlay {
    private static final String TAG = "StudioDroid";
    private static final String PILL = "studiodroid-pill";
    private static final String CROP = "studio-droid-crop", REQUEST = "studio-droid-request", COVER = "studiodroid-cover",
            COVER_STATUS = "studiodroid-cover-status", SIGNIN = "studio-droid-signin";

    /** The place being opened, for the cover ("Opening MIC [DEV]…"). */
    public static volatile String opening;
    private static long openingSince;
    /** The place being opened (last seen), whether Studio has left the previous place for it (its start page
     * or the touch layout going away), and since when its view has been ready (it settles before the cover
     * lifts). Without these the cover lifted at once on the old place's state, showing Studio's splash and
     * blank panels between the tab bars, then came back over them. */
    private static String lastOpening;
    private static boolean openingLeft;
    private static long openingReadySince;
    private static final long OPENING_SETTLE = 2500;
    /** Studio is on its start page (no place open): nothing to go back to from the place picker. */
    public static volatile boolean atHome;
    private static final long OPENING_TIMEOUT = 360_000;   // a big cloud place takes minutes on a phone
    private static long homeSince;

    /** Mobile mode (only Studio's 3D view, with the touch layout) instead of the whole Studio window. */
    public static volatile boolean enabled;

    /** Showing Studio's own sign-in page until the account is authenticated. */
    static volatile boolean signingIn;
    /** A script is open in Studio's editor: it is on screen instead of the 3D view. */
    private static boolean scriptOpen;
    private static TextView chromeScript;
    /** Studio's script editor on the X screen (the focused editable text, from studiomenu.dll), or null. */
    private static volatile int[] editorCrop;
    private static Runnable editorWatch;
    /** A plugin's panel opened from the Plugins ribbon (its title, from fill.py), shown as its own screen like the
     *  script editor: where Studio docked it, found by its title (studiomenu.dll "find"). */
    private static String pluginPanel;
    private static volatile int[] pluginCrop;
    /** The EXPLORER and PROPERTIES tabs are Studio's own Explorer and Properties, each kept open in a window of
     * its own the app's shape (studiomenu.dll "tool"): a tab shows its window and hides the other at the
     * Win32 level, at once, without Studio closing, reopening or docking anything. toolCrop is the shown
     * panel; toolSize the windows' size (fill.py's "toolsize" line, with no line: the plugin's own panels). */
    /** The app's own script editor over Studio's (and its "App editor" switch). Off for now: it got in the way;
     * scripts are Studio's editor in its window. */
    static final boolean APP_SCRIPT_EDITOR = false;
    private static volatile int[] toolCrop, toolSize;
    /** A document tab just tapped: what it shows (the script window or the 3D view), at once, until fill.py reports
     * Studio caught up and 1.5 s more (or 3 s). The script window lives in the panel strip, so neither has to wait
     * for Studio. */
    private static Boolean scriptShownNow;
    private static long scriptShownUntil;
    /** A document tab just tapped (a script's id, or "" for the place): raised at once, before Studio reports it
     * (through its log and fill.py), until it does or 3 s pass. */
    private static String tabTapped;
    private static long tabTappedUntil;
    /** The script the script window last showed (the active tab then): tapping its tab again shows it at once. */
    private static String lastScriptTab;
    private static String toolWanted, toolShown;
    /** Each panel's rectangle as studiomenu.dll last reported it, by "name W H X SLOT": the panels do not move, so
     * a tab shows one at once and the DLL only confirms it. */
    private static final java.util.Map<String, int[]> toolRects = new java.util.concurrent.ConcurrentHashMap<>();
    private static final java.util.concurrent.ExecutorService TOOL_WINDOWS =
            java.util.concurrent.Executors.newSingleThreadExecutor();
    private static Runnable pluginWatch;
    /** The sign-in went through: the cover stays up until the places screen opens. */
    private static boolean signInComplete;
    /** Studio dropped the account itself: user.reg keeps the deleted cookie until Wine writes it out, so only
     *  Studio's log ("signin done") says the new sign-in went through. */
    private static boolean signInByLog;

    /** The touch plugin has reported its layout on screen (fill.py's "ui 1"). */
    public static volatile boolean uiReady;
    /** The play client reported that the game and local character are loaded. */
    static volatile boolean playReady;
    private static boolean playStarting;
    private static int[] lastViewportCrop;
    /** Studio's dialog is drawn as a region over the dimmed place (applyCrop); undone on the next crop. */
    private static boolean dialogRegion;

    /** The part of a dialog Studio draws (studiomenu.dll's "client": no Wine title bar or frame), else the dialog's
     *  own rectangle, else its crop (which has a margin of the screen around it). */
    private static int[] dialogClient(String json, int[] crop) {
        if (json != null) {
            try {
                org.json.JSONObject info = new org.json.JSONObject(json);
                for (String key : new String[] {"client", "rect"}) {   // without Wine's frame, else the window itself
                    org.json.JSONArray c = info.optJSONArray(key);
                    if (c != null && c.length() == 4 && c.getInt(2) > 40 && c.getInt(3) > 30)
                        return new int[] {c.getInt(0), c.getInt(1), c.getInt(2), c.getInt(3)};
                }
            } catch (org.json.JSONException ignored) {
            }
        }
        return crop;
    }
    private static final int EDGE_TRIM = 2;
    private static long layoutSettlingUntil;

    /** A new place must not reuse the previous place's crop/readiness. */
    public static void beginPlace() {
        lastViewportCrop = null;
        layoutSettlingUntil = 0;
        uiReady = playReady = playStarting = false;
    }

    /** The place's icon and creator, for the loading cover's art (from the place picker). */
    public static volatile String openingIcon, openingCreator;
    /** The place's name for the top bar; it stays after the place has opened. */
    public static volatile String placeName;

    /** The native top bar (play controls, Client/Server) and bottom bar (the four transform tools). */
    private static final int TOP_DP = 52, TOOLS_DP = 56, TABS_DP = 56, STRIP_DP = 34;
    /** Studio's open script tabs (fill.py's "tabs" line, from the touch plugin) and the strip showing them with
     * the place's own tab first, like Studio's document tabs; only while a script is open in a tab. */
    private static String scriptTabsText, tabStripKey;
    private static android.widget.HorizontalScrollView tabStrip;
    private static final String[] TOOLS = {"select", "move", "scale", "rotate"};
    private static final String[] TOOL_GLYPHS = {"\u2196", "\u2725", "\u2922", "\u21bb"};
    private static final String[] TOOL_LABELS = {"Select", "Move", "Scale", "Rotate"};
    /** The plugin's tabs: View is the 3D view itself, the others open panels over it. */
    private static final String[] TABS = {"view", "explorer", "properties", "output"};
    private static final String[] TAB_GLYPHS = {"\u25c8", "\u2261", "\u24d8", "\u25a4"};
    private static final String[] TAB_LABELS = {"View", "Explorer", "Properties", "Output"};
    private static String chromeTab = "view";
    private static int lastToolsInset = -1;
    private static View chromePluginsBar;
    /** Explorer, Properties and Output as tabs of the top strip, in the order opened: their buttons open one (and
     * select it), and close it again when it is the one shown; so do the tabs' close buttons. */
    private static final java.util.LinkedHashSet<String> openPanels = new java.util.LinkedHashSet<>();
    private static final View[] chromeTabCells = new View[TABS.length];
    private static View chromeToolsRow;
    private static final int ACCENT = 0xff335fff, PLAY_GREEN = 0xff39c582, PLAY_AMBER = 0xffffb02e,
            STOP_RED = 0xffdf281f;
    /** Light or dark (StudioTheme), set by applyTheme: Foundation's tokens, as the plugin uses. */
    private static int NAV, TEXT, TEXT2, DIM, RAISE, LINE, RIPPLE;
    /** Classic Studio (2019-2021) bars, from that era's DarkTheme.json / LightTheme.json (Ribbon/Colors). */
    private static int C_TITLEBAR, C_MAIN, C_TABBAR, C_TAB_SELECTED, C_TAB_TOPBAR, C_TAB_TEXT,
            C_TAB_TEXT_SELECTED, C_BUTTON_SELECTED, C_BUTTON_BORDER, C_BUTTON_TEXT, C_TEXT, C_TITLE_TEXT, C_BORDER;
    /** The theme the colours above are for; null before the first attach. */
    private static Boolean themeDark;
    private static MainActivity themeActivity;
    private static boolean themeWatching;
    /** Ribbon icons that are drawn at 30% when unavailable (Ribbon/disabledIconOpacity). */
    private static final float C_DISABLED = 0.3f;
    private static final String COMMAND_FILE = "studio-droid-command";
    private static final String INPUT_FILE = "studio-droid-input";
    private static final StudioInput controls = new StudioInput();
    private static View chromeTop, chromeBottom;
    private static TextView chromeTitle;
    private static ImageView chromeView;
    private static ImageView chromePlay;
    private static final Map<String, Bitmap> studioIcons = new HashMap<>();
    private static View chromeUndo, chromeRedo, chromeStop, chromeSegment;
    private static TextView chromeToggle;
    private static final View[] chromeTools = new View[TOOLS.length];
    private static String chromeTool;
    /** The four transform tools' bar is shown; hidden, the camera gets the whole space to pan and zoom. */
    private static boolean toolsShown = true;
    /** The last chrome refresh was inside a play test, so the editor can be restored whole. */
    private static boolean chromeTesting;
    private static boolean chromeClient = true, chromePaused, touchDirect;
    /** Play: the tabs and tools are off when a test starts; the Tools button brings them back. */
    private static boolean playBarsShown;

    private static final Handler handler = new Handler(Looper.getMainLooper());
    private static final ExecutorService cameraInput = Executors.newSingleThreadExecutor();
    private static final Object cameraInputLock = new Object();
    private static double pendingCameraZoom;
    private static boolean sendingCameraZoom;
    private static FileObserver cropWatch;
    private static View.OnLayoutChangeListener sizeWatch;
    private static Runnable pendingLayout;
    private static Runnable studioWatch;
    private static String lastMode = "";
    private static android.os.PowerManager.WakeLock loading;
    private static ObjectAnimator coverLine;
    private static Runnable signInCheck;
    private static boolean signInPolling;

    /**
     * Keep the display on (and wake it if it already dimmed) while Studio starts or a place loads: that
     * takes minutes on a phone, longer than the usual screen timeout, and a sleeping screen makes it
     * look stuck. Each call extends the timeout; {@link #awakeDone()} releases it as soon as the 3D
     * view is up. The time limit means a lock is never held indefinitely if that moment never comes.
     */
    public static void keepAwake(Context ctx, long millis) {
        if (loading == null) {
            android.os.PowerManager pm = (android.os.PowerManager)
                    ctx.getApplicationContext().getSystemService(Context.POWER_SERVICE);
            loading = pm.newWakeLock(android.os.PowerManager.SCREEN_BRIGHT_WAKE_LOCK
                    | android.os.PowerManager.ACQUIRE_CAUSES_WAKEUP, "StudioDroid:loading");
            loading.setReferenceCounted(false);
        }
        loading.acquire(millis);
    }

    static void awakeDone() {
        if (loading != null && loading.isHeld())
            loading.release();
    }

    /**
     * Desktop mode has no crop/cover to report a dead Studio. If its process is killed (usually by
     * Android's low-memory killer), return to Home instead of leaving a black display behind.
     */
    private static void startStudioWatch(MainActivity activity) {
        stopStudioWatch();
        if (signingIn)
            return;
        studioWatch = () -> {
            if (activity.isFinishing() || activity.isDestroyed() || signingIn)
                return;
            if (!RuntimeService.studioRunning() && !RuntimeService.placePending()) {
                Intent next = new Intent(activity, enabled ? PlacesActivity.class : HomeActivity.class);
                next.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP);
                activity.startActivity(next);
                return;
            }
            handler.postDelayed(studioWatch, 2000);
        };
        handler.postDelayed(studioWatch, 8000);
    }

    private static void stopStudioWatch() {
        if (studioWatch != null)
            handler.removeCallbacks(studioWatch);
        studioWatch = null;
    }

    public static void install() {
        MainActivity.cameraPinchMode = () -> enabled && !signingIn && !playReady && !playStarting
                && uiReady && "view".equals(chromeTab);   // (with a tool too: a pinch is never a tool drag)
        MainActivity.cameraZoomHook = MobileOverlay::sendCameraZoom;
        MainActivity.touchControlsHook = controls;
        MainActivity.overlayHook = MobileOverlay::attach;
        MainActivity.userActivityHook = StudioIdle::touched;
        MainActivity.foregroundHook = StudioIdle::foreground;
        // Never while one of Studio's dialogs is up: resting tells Qt the app is inactive, and the first click on
        // an inactive app only activates it, so a tap on the dialog did nothing (POCO F1, 2026-11-12).
        StudioIdle.editing = () -> enabled && !signingIn && uiReady && !playReady && !playStarting
                && !DialogTaps.active();
    }

    /** Set the colours for the current theme and tell the plugin (StudioTheme.record). True when it changed. */
    private static boolean applyTheme(Context ctx) {
        boolean dark = StudioTheme.dark(ctx);
        StudioTheme.record(ctx);
        if (themeDark != null && themeDark == dark)
            return false;
        themeDark = dark;
        NAV = dark ? 0xff121215 : 0xffffffff;
        TEXT = dark ? 0xfff7f7f8 : 0xff202227;
        TEXT2 = dark ? 0xffd5d7dd : 0xff494d5a;
        DIM = dark ? 0xff8a8c95 : 0xff6a6f81;
        RAISE = dark ? 0xff202227 : 0xffeeeff1;
        LINE = dark ? 0x1fd0d9fb : 0x1f1b254b;
        RIPPLE = dark ? 0x33ffffff : 0x22000000;
        C_TITLEBAR = dark ? 0xff353535 : 0xfff3f3f3;
        C_MAIN = dark ? 0xff2e2e2e : 0xffffffff;
        C_TABBAR = dark ? 0xff353535 : 0xfff3f3f3;
        C_TAB_SELECTED = dark ? 0xff2e2e2e : 0xffffffff;
        C_TAB_TOPBAR = dark ? 0xff35b5ff : 0xff00a2ff;
        C_TAB_TEXT = dark ? 0xffaaaaaa : 0xff555555;
        C_TAB_TEXT_SELECTED = dark ? 0xffe5e5e5 : 0xff1b1b1b;
        C_BUTTON_SELECTED = dark ? 0xff1c1c1c : 0xffdbdbdb;
        C_BUTTON_BORDER = dark ? 0xff353535 : 0xffb6b6b6;
        C_BUTTON_TEXT = dark ? 0xffffffff : 0xff000000;
        C_TEXT = dark ? 0xffcccccc : 0xff1b1b1b;
        C_TITLE_TEXT = dark ? 0xffaaaaaa : 0xff555555;
        C_BORDER = dark ? 0xff222222 : 0xffb6b6b6;
        PluginMenus.applyTheme(dark);
        ScriptEditor.applyTheme(dark);
        return true;
    }

    /** Automatic follows the phone: Termux:X11's activity handles uiMode itself, so it is not recreated. */
    private static void watchTheme(Context ctx) {
        if (themeWatching)
            return;
        themeWatching = true;
        ctx.getApplicationContext().registerComponentCallbacks(new android.content.ComponentCallbacks() {
            @Override
            public void onConfigurationChanged(android.content.res.Configuration config) {
                handler.post(MobileOverlay::rethemeChrome);
            }

            @Override
            public void onLowMemory() {}
        });
    }

    /** Rebuild the bars in the new colours; the plugin follows through fill.py's /mode. */
    private static void rethemeChrome() {
        MainActivity activity = themeActivity;
        if (activity == null || activity.isDestroyed() || !applyTheme(activity))
            return;
        StudioTheme.systemBars(activity, C_TITLEBAR);
        removeChrome();
        if (enabled && !signingIn)
            updateChrome(activity);
    }

    private static void attach(MainActivity activity, FrameLayout root) {
        themeActivity = activity;
        applyTheme(activity);
        StudioTheme.systemBars(activity, C_TITLEBAR);
        watchTheme(activity);
        View old = root.findViewWithTag(PILL);
        if (old != null)
            root.removeView(old);
        View oldCover = root.findViewWithTag(COVER);
        if (oldCover != null) {
            root.removeView(oldCover);
            if (coverLine != null) {
                coverLine.cancel();
                coverLine = null;
            }
        }
        removeChrome();
        LorieView view = activity.getLorieView();
        view.setCursorHidden(enabled && !signingIn);
        if (sizeWatch != null)
            view.removeOnLayoutChangeListener(sizeWatch);
        if (cropWatch != null)
            cropWatch.stopWatching();
        sizeWatch = null;
        cropWatch = null;
        if (pendingLayout != null)
            handler.removeCallbacks(pendingLayout);

        if (enabled) {
            // Put the cover in the decor before changing X11's resolution. The preference change can
            // trigger a relayout immediately, so the first intermediate Studio frame must already be masked.
            addCover(activity, root);
            // The view's size decides the 3D view's size; rotation changes it.
            pendingLayout = () -> {
                if (!enabled || activity.isDestroyed())
                    return;
                applyMode(activity);
                applyCrop(activity);
            };
            sizeWatch = (v, l, t, r, b, ol, ot, or, ob) -> {
                handler.removeCallbacks(pendingLayout);
                handler.postDelayed(pendingLayout, 250);
            };
            view.addOnLayoutChangeListener(sizeWatch);
            File tmp = XServerService.tmpDir(activity);
            // A report from before (another Studio window, another size) would put the crop anywhere.
            //noinspection ResultOfMethodCallIgnored
            new File(tmp, CROP).delete();
            // Keep the existing framebuffer until fill.py supplies a bounded replacement. Resetting
            // to native here allocates an unnecessary full-size buffer during the mode transition.
            //noinspection ResultOfMethodCallIgnored
            new File(tmp, REQUEST).delete();
            cropWatch = new FileObserver(tmp.getPath(), FileObserver.CLOSE_WRITE | FileObserver.MOVED_TO) {
                @Override
                public void onEvent(int event, String path) {
                    if (CROP.equals(path) || INPUT_FILE.equals(path))
                        handler.post(() -> applyCrop(activity));
                    else if (REQUEST.equals(path))
                        handler.post(() -> handleRequest(activity, tmp));
                }
            };
            cropWatch.startWatching();
            handler.post(() -> applyCrop(activity));
        } else {
            controls.cancel();
            view.setCursorHidden(false);
            view.setCrop(0, 0, 0, 0, new android.graphics.Rect());
            setResolution(activity, null);
            if (touchDirect) {
                touchDirect = false;
                activity.setTouchMode("2");
            }
        }
        applyMode(activity);
        if (enabled && !signingIn)
            updateChrome(activity);
        else
            setLorieMargins(activity, 0, 0);
        if (!enabled || signingIn)
            addPill(activity, root);
        if (signingIn)
            startSignInWatch(activity);
        else {
            stopSignInWatch();
            SignInLayer.clear(activity);
        }
        if (enabled && !signingIn)
            PluginMenus.startWatching(activity);
        else
            PluginMenus.stopWatching();
        if (!enabled || opening != null)
            startStudioWatch(activity);
        else
            stopStudioWatch();
    }

    /** Routes touch-plugin file actions to Android's native picker. */
    private static void handleRequest(MainActivity activity, File tmp) {
        File request = new File(tmp, REQUEST);
        String action = "";
        try {
            action = new String(Files.readAllBytes(request.toPath())).trim();
        } catch (IOException e) {
            Log.e(TAG, "cannot read Studio request", e);
        }
        //noinspection ResultOfMethodCallIgnored
        request.delete();
        if ("desktop".equals(action)) {
            enabled = false;
            uiReady = false;
            playReady = false;
            FrameLayout content = activity.findViewById(android.R.id.content);
            attach(activity, (FrameLayout) content.getChildAt(0));
        } else if ("keyboard show".equals(action) || "keyboard hide".equals(action)) {
            // A property, filter or snap field in the touch layout took or lost focus.
            activity.getLorieView().setKeyboardVisible("keyboard show".equals(action));
        } else if (action.matches("theme (auto|light|dark)")) {
            // The touch layout's File > Theme.
            StudioTheme.choose(activity, action.substring(6));
            rethemeChrome();
        } else if ("places".equals(action)) {
            activity.startActivity(new Intent(activity, PlacesActivity.class));
        } else if ("newplace".equals(action) || "recentplaces".equals(action)) {
            // File > New / File > Recent: the place list, making a new place or on its Recents page.
            activity.startActivity(new Intent(activity, PlacesActivity.class)
                    .putExtra(PlacesActivity.EXTRA_START, "newplace".equals(action) ? "new" : "recent"));
        } else if (action.startsWith("export /tmp/") && !action.contains("..")) {
            // File > Export as .obj / glTF / Download a Copy: Studio wrote it; save it on the phone.
            activity.startActivity(new Intent(activity, FilePickerActivity.class)
                    .putExtra(FilePickerActivity.EXTRA_ACTION, "export")
                    .putExtra(FilePickerActivity.EXTRA_FILE, action.substring(7)));
        } else if (action.startsWith("toast ")) {
            android.widget.Toast.makeText(activity, action.substring(6), android.widget.Toast.LENGTH_LONG).show();
        } else if ("closeplace".equals(action)) {
            // Keep the editor visible for Studio's save/discard/cancel dialog. Only go to the picker
            // after Studio actually exits; Cancel leaves the current place and its edits untouched.
            activity.startForegroundService(new Intent(activity, RuntimeService.class).setAction(RuntimeService.ACTION_CLOSE_PLACE));
            startStudioWatch(activity);
        } else if ("openfile".equals(action) || "import".equals(action) || "importmodel".equals(action)) {
            activity.startActivity(new Intent(activity, FilePickerActivity.class)
                    .putExtra(FilePickerActivity.EXTRA_ACTION, action));
        } else if (action.matches("(experiencesettings|avatarsettings|audience) \\d{1,18}")) {
            // File > Experience Settings / Avatar Settings / Manage Audience, with the place's game.GameId.
            String[] words = action.split(" ");
            String tab = words[0].equals("avatarsettings") ? "avatar" : words[0].equals("audience") ? "audience" : "basic";
            activity.startActivity(new Intent(activity, ExperienceSettingsActivity.class)
                    .putExtra(ExperienceSettingsActivity.EXTRA_UNIVERSE, Long.parseLong(words[1]))
                    .putExtra(ExperienceSettingsActivity.EXTRA_TAB, tab));
        }
    }

    private static final String DIALOG_SHEET = "studio-droid-dialog-sheet", DIALOG_WAIT = "studio-droid-dialog-wait";

    /**
     * The sheet's place while a File item is on its way to its dialog, or the dialog is being read: Studio's own
     * menu (opened and put out of sight) and its dialog as Studio drew it were seen first, then the app's sheet
     * for the same thing.
     */
    private static void showDialogWait(MainActivity activity, boolean show) {
        FrameLayout root = chromeRoot(activity);
        if (root == null) return;
        View old = root.findViewWithTag(DIALOG_WAIT);
        if (!show) {
            if (old != null) root.removeView(old);
            return;
        }
        if (old != null) return;
        float density = activity.getResources().getDisplayMetrics().density;
        FrameLayout wait = new FrameLayout(activity);
        wait.setTag(DIALOG_WAIT);
        wait.setBackgroundColor(0x73000000);   // the sheet's scrim
        wait.setClickable(true);
        LinearLayout card = new LinearLayout(activity);
        card.setOrientation(LinearLayout.HORIZONTAL);
        card.setGravity(Gravity.CENTER_VERTICAL);
        int pad = (int) (20 * density);
        card.setPadding(pad, pad, pad + (int) (8 * density), pad);
        card.setBackground(round(themeDark ? 0xff202227 : 0xffffffff, (int) (20 * density), LINE, (int) density));
        card.setElevation(16 * density);
        android.widget.ProgressBar spin = new android.widget.ProgressBar(activity);
        spin.setIndeterminateTintList(ColorStateList.valueOf(ACCENT));
        card.addView(spin, new LinearLayout.LayoutParams((int) (28 * density), (int) (28 * density)));
        TextView label = coverText(activity, "Opening\u2026", 15, TEXT, false);
        label.setPadding((int) (14 * density), 0, 0, 0);
        card.addView(label);
        // As wide and about as tall as the sheet that follows, so Studio's own dialog, drawn behind meanwhile, is not
        // seen around it.
        card.setGravity(Gravity.CENTER);
        card.setMinimumHeight((int) (300 * density));
        int width = Math.min(root.getWidth() > 0 ? root.getWidth() - 2 * pad : (int) (360 * density), (int) (400 * density));
        wait.addView(card, new FrameLayout.LayoutParams(width, -2, Gravity.CENTER));
        root.addView(wait, new FrameLayout.LayoutParams(-1, -1));
        wait.setElevation(999f);   // (under the sheet, 1000, over everything else)
        wait.bringToFront();
    }
    /** The dialog the sheet shows, and one the user answered or sent back to Studio's own window. */
    private static String sheetKey, dismissedKey;

    /**
     * Studio's dialog (Save changes?, Auto-Recovery...) as the app's own sheet: its title, texts,
     * checkboxes and buttons, read by fill.py. A button presses Studio's real one (its Invoke
     * pattern), so Studio does exactly what its dialog would. Studio's window stays zoomed behind it;
     * "Show Studio's dialog" falls back to it. {@code json} null: no readable dialog, no sheet.
     */
    private static void showDialogSheet(MainActivity activity, String json) {
        FrameLayout content = activity.findViewById(android.R.id.content);
        if (content == null || content.getChildCount() == 0 || !(content.getChildAt(0) instanceof FrameLayout))
            return;
        FrameLayout root = (FrameLayout) content.getChildAt(0);
        View old = root.findViewWithTag(DIALOG_SHEET);
        org.json.JSONObject info = null;
        String key = null;
        if (json != null) {
            try {
                info = new org.json.JSONObject(json);
                key = info.optLong("window") + "|" + info.optString("title") + "|" + info.optJSONArray("text")
                        + "|" + info.optJSONArray("buttons").length();
            } catch (org.json.JSONException | NullPointerException e) {
                info = null;
            }
        }
        if (info == null || key.equals(dismissedKey)) {
            if (old != null)
                root.removeView(old);
            sheetKey = null;
            if (info == null)
                dismissedKey = null;
            return;
        }
        String full = key + "|" + info.optJSONArray("checks");
        if (old != null && full.equals(sheetKey))
            return;
        if (old != null)
            root.removeView(old);
        sheetKey = full;
        final String answeredKey = key;
        float density = activity.getResources().getDisplayMetrics().density;
        int pad = (int) (20 * density);

        FrameLayout sheet = new FrameLayout(activity);
        sheet.setTag(DIALOG_SHEET);
        // A light scrim: the editor (or the place's loading screen) stays visible around the card.
        sheet.setBackgroundColor(0x73000000);
        sheet.setClickable(true);   // Studio's dialog behind it isn't touched by accident
        LinearLayout card = new LinearLayout(activity);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(pad + (int) (4 * density), pad + (int) (4 * density), pad, (int) (16 * density));
        card.setBackground(round(themeDark ? 0xff202227 : 0xffffffff, (int) (20 * density), LINE, (int) density));
        card.setElevation(16 * density);

        String title = info.optString("title").replace(" - Roblox Studio", "");
        TextView heading = coverText(activity, title.isEmpty() ? "Roblox Studio" : title, 19, TEXT, true);
        heading.setGravity(Gravity.START);
        card.addView(heading);
        org.json.JSONArray texts = info.optJSONArray("text");
        for (int i = 0; texts != null && i < texts.length(); i++) {
            String t = texts.optString(i).trim();
            if (t.isEmpty() || t.equals(title))
                continue;
            TextView line = coverText(activity, t, 14.5f, TEXT2, false);
            line.setGravity(Gravity.START);
            line.setLineSpacing(0, 1.15f);
            line.setPadding(0, (int) ((i == 0 ? 10 : 8) * density), 0, 0);
            card.addView(line);
        }
        org.json.JSONArray checks = info.optJSONArray("checks");
        for (int i = 0; checks != null && i < checks.length(); i++) {
            org.json.JSONObject c = checks.optJSONObject(i);
            if (c == null)
                continue;
            android.widget.CheckBox box = new android.widget.CheckBox(activity);
            box.setText(c.optString("name"));
            box.setTextColor(TEXT2);
            box.setTextSize(14.5f);
            box.setChecked(c.optBoolean("on"));
            box.setButtonTintList(ColorStateList.valueOf(ACCENT));
            box.setEnabled(c.optBoolean("enabled", true));
            final int index = i;
            box.setOnClickListener(v -> sendCommand(activity, "dialog toggle " + index));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
            lp.topMargin = (int) (10 * density);
            card.addView(box, lp);
        }
        // Up to two buttons side by side, Studio's default (its first) on the right; more stack, default on top.
        org.json.JSONArray buttons = info.optJSONArray("buttons");
        int count = buttons == null ? 0 : buttons.length();
        boolean row = count <= 2;
        LinearLayout actions = new LinearLayout(activity);
        actions.setOrientation(row ? LinearLayout.HORIZONTAL : LinearLayout.VERTICAL);
        LinearLayout.LayoutParams actionsLp = new LinearLayout.LayoutParams(-1, -2);
        actionsLp.topMargin = (int) (22 * density);
        card.addView(actions, actionsLp);
        for (int n = 0; n < count; n++) {
            int i = row ? count - 1 - n : n;
            org.json.JSONObject b = buttons.optJSONObject(i);
            if (b == null)
                continue;
            boolean primary = i == 0;
            TextView button = coverText(activity, b.optString("name").replace("&", ""), 15,
                    primary ? 0xffffffff : TEXT, true);
            GradientDrawable shape = round(primary ? ACCENT : (themeDark ? 0xff2d3037 : 0xffeceef2),
                    (int) (12 * density), 0, 0);
            GradientDrawable mask = round(0xffffffff, (int) (12 * density), 0, 0);
            button.setBackground(new RippleDrawable(ColorStateList.valueOf(primary ? 0x40ffffff : RIPPLE), shape, mask));
            button.setEnabled(b.optBoolean("enabled", true));
            button.setAlpha(button.isEnabled() ? 1f : 0.45f);
            final int index = i;
            button.setOnClickListener(v -> {
                sendCommand(activity, "dialog press " + index);
                dismissedKey = answeredKey;
                root.removeView(sheet);
                sheetKey = null;
            });
            LinearLayout.LayoutParams lp = row ? new LinearLayout.LayoutParams(0, (int) (46 * density), 1)
                    : new LinearLayout.LayoutParams(-1, (int) (46 * density));
            if (n > 0) {
                if (row) lp.leftMargin = (int) (10 * density);
                else lp.topMargin = (int) (8 * density);
            }
            actions.addView(button, lp);
        }
        TextView studio = coverText(activity, "Use Studio's dialog instead", 12.5f, DIM, false);
        studio.setPadding(0, (int) (14 * density), 0, (int) (2 * density));
        studio.setOnClickListener(v -> {
            dismissedKey = answeredKey;
            root.removeView(sheet);
            sheetKey = null;
            applyCrop(activity);   // Studio's dialog, zoomed, in place of the sheet
        });
        card.addView(studio, new LinearLayout.LayoutParams(-1, -2));

        int width = Math.min(root.getWidth() > 0 ? root.getWidth() - 2 * pad : (int) (360 * density), (int) (400 * density));
        FrameLayout.LayoutParams cardLp = new FrameLayout.LayoutParams(width, -2, Gravity.CENTER);
        sheet.addView(card, cardLp);
        root.addView(sheet, new FrameLayout.LayoutParams(-1, -1));
        sheet.setElevation(1000f);
        sheet.bringToFront();
    }

    /** Mobile mode's stand-in while Studio has no ready 3D view: a Studio-branded loading screen. */
    private static void addCover(MainActivity activity, FrameLayout root) {
        float density = activity.getResources().getDisplayMetrics().density;
        FrameLayout cover = new FrameLayout(activity);
        cover.setTag(COVER);
        cover.setBackgroundColor(NAV);
        cover.setClickable(true);    // nothing reaches Studio through it

        // The place's own icon, enlarged and softened behind a dark scrim, like Roblox's loading screen.
        ImageView art = new ImageView(activity);
        art.setScaleType(ImageView.ScaleType.CENTER_CROP);
        cover.addView(art, new FrameLayout.LayoutParams(-1, -1));
        View scrim = new View(activity);
        scrim.setBackgroundColor(0xb8000000 | (NAV & 0xffffff));
        cover.addView(scrim, new FrameLayout.LayoutParams(-1, -1));

        int pad = (int) (22 * density);
        int cardWidth = Math.min((int) (activity.getResources().getDisplayMetrics().widthPixels * 0.88f),
                (int) (420 * density));
        LinearLayout card = new LinearLayout(activity);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setGravity(Gravity.CENTER_HORIZONTAL);
        card.setPadding(pad, pad, pad, pad);
        // No panel behind it: the logo, name and progress sit straight on the (scrimmed) backdrop.
        cover.addView(card, new FrameLayout.LayoutParams(cardWidth, -2, Gravity.CENTER));

        int iconSize = (int) (96 * density);
        ImageView icon = new ImageView(activity);
        icon.setBackground(round(RAISE, (int) (10 * density), 0, 0));
        icon.setClipToOutline(true);
        icon.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        icon.setImageResource(R.drawable.studio_logo);
        card.addView(icon, new LinearLayout.LayoutParams(iconSize, iconSize));

        String name = signingIn ? "Roblox Studio" : opening != null ? opening : placeName != null ? placeName : "Roblox Studio";
        TextView title = coverText(activity, name, 20, TEXT, true);
        title.setSingleLine(true);
        title.setEllipsize(android.text.TextUtils.TruncateAt.END);
        title.setPadding(0, (int) (14 * density), 0, 0);
        card.addView(title);

        String creator = signingIn ? null : openingCreator;
        if (creator != null && !creator.isEmpty()) {
            TextView by = coverText(activity, creator, 14, TEXT2, false);
            by.setSingleLine(true);
            by.setEllipsize(android.text.TextUtils.TruncateAt.END);
            by.setPadding(0, (int) (4 * density), 0, 0);
            card.addView(by);
        }

        TextView label = coverText(activity, loadingText(), 13, DIM, false);
        label.setTag(COVER_STATUS);
        label.setPadding(0, (int) (16 * density), 0, 0);
        card.addView(label);

        // Studio's updater uses a thin blue line; a darker track makes the moving segment readable.
        int lineHeight = Math.max(2, (int) (3 * density + 0.5f));
        FrameLayout track = new FrameLayout(activity);
        GradientDrawable trackBg = new GradientDrawable();
        trackBg.setColor(0x2e335fff);
        trackBg.setCornerRadius(lineHeight);
        track.setBackground(trackBg);
        View segment = new View(activity);
        GradientDrawable segmentBg = new GradientDrawable();
        segmentBg.setColor(0xff335fff);
        segmentBg.setCornerRadius(lineHeight);
        segment.setBackground(segmentBg);
        int segmentWidth = (int) (72 * density + 0.5f);
        track.addView(segment, new FrameLayout.LayoutParams(segmentWidth, -1));
        int trackWidth = cardWidth - 2 * pad;
        LinearLayout.LayoutParams lineParams = new LinearLayout.LayoutParams(trackWidth, lineHeight);
        lineParams.topMargin = (int) (14 * density + 0.5f);
        card.addView(track, lineParams);
        if (coverLine != null)
            coverLine.cancel();
        coverLine = ObjectAnimator.ofFloat(segment, "translationX", -segmentWidth, trackWidth);
        coverLine.setDuration(1300);
        coverLine.setRepeatCount(ValueAnimator.INFINITE);
        coverLine.setInterpolator(new LinearInterpolator());
        coverLine.start();

        root.addView(cover, new FrameLayout.LayoutParams(-1, -1));
        cover.setElevation(999f);
        cover.bringToFront();
        if (!signingIn)
            loadCoverArt(activity, art, icon, openingIcon);
    }

    private static TextView coverText(Context ctx, String text, float size, int color, boolean bold) {
        TextView t = new TextView(ctx);
        t.setText(text);
        t.setTextSize(size);
        t.setTextColor(color);
        t.setGravity(Gravity.CENTER);
        t.setTypeface(Typeface.create("sans-serif", bold ? Typeface.BOLD : Typeface.NORMAL));
        return t;
    }

    private static GradientDrawable round(int fill, int radius, int stroke, int strokeWidth) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(fill);
        d.setCornerRadius(radius);
        if (stroke != 0 && strokeWidth > 0)
            d.setStroke(strokeWidth, stroke);
        return d;
    }

    /**
     * The place's icon for the cover: the big version of the picker's 150 px icon, decoded twice, a tiny
     * copy for the background (upscaled, which blurs it) and a small one for the card.
     */
    private static void loadCoverArt(MainActivity activity, ImageView art, ImageView icon, String url) {
        if (url == null || !url.startsWith("https://"))
            return;
        String big = url.replace("/150/150/", "/512/512/");
        new Thread(() -> {
            try {
                File cached = new File(activity.getCacheDir(), "cover-" + Integer.toHexString(big.hashCode()));
                if (!cached.exists())
                    download(big, cached);
                Bitmap blur = decodeArt(cached, 96), card = decodeArt(cached, 256);
                handler.post(() -> {
                    if (activity.isDestroyed())
                        return;
                    if (blur != null)
                        art.setImageBitmap(blur);
                    if (card != null) {
                        icon.setScaleType(ImageView.ScaleType.CENTER_CROP);
                        icon.setImageBitmap(card);
                    }
                });
            } catch (IOException | RuntimeException e) {
                Log.w(TAG, "no cover art for " + big, e);
            }
        }, "cover art").start();
    }

    private static void download(String url, File target) throws IOException {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(10000);
        c.setReadTimeout(15000);
        File part = new File(target.getPath() + ".part");
        try (InputStream in = c.getInputStream(); OutputStream out = Files.newOutputStream(part.toPath())) {
            byte[] buf = new byte[8192];
            for (int n; (n = in.read(buf)) > 0; )
                out.write(buf, 0, n);
        } finally {
            c.disconnect();
        }
        if (!part.renameTo(target))
            part.delete();
    }

    private static Bitmap decodeArt(File file, int max) {
        BitmapFactory.Options bounds = new BitmapFactory.Options();
        bounds.inJustDecodeBounds = true;
        BitmapFactory.decodeFile(file.getPath(), bounds);
        BitmapFactory.Options opts = new BitmapFactory.Options();
        opts.inSampleSize = 1;
        while (Math.max(bounds.outWidth, bounds.outHeight) / opts.inSampleSize > max)
            opts.inSampleSize <<= 1;
        opts.inPreferredConfig = Bitmap.Config.RGB_565;
        return BitmapFactory.decodeFile(file.getPath(), opts);
    }

    /** While a script is open: where Studio's editor is (asked again every 2 s: Studio may relayout). */
    private static void watchEditor(MainActivity activity) {
        if (editorWatch != null) handler.removeCallbacks(editorWatch);
        editorWatch = null;
        if (!scriptOpen) {
            // (editorCrop kept: the script window stays where it is, in the panel strip, for its tab.)
            applyCrop(activity);
            return;
        }
        editorWatch = new Runnable() {
            @Override public void run() {
                if (!scriptOpen || activity.isFinishing()) return;
                new Thread(() -> {
                    // The script window's editor (fill.py floats scripts into a window of the app's shape),
                    // else the editor in Studio's main window, where the keyboard focus is.
                    org.json.JSONObject e = PluginMenus.ask("scripteditor");
                    org.json.JSONArray r = e != null ? e.optJSONArray("rect") : null;
                    if (r == null) {
                        org.json.JSONObject f = PluginMenus.ask("focus");
                        r = f != null && f.optInt("role") == 42 ? f.optJSONArray("rect") : null;
                    }
                    int[] next = r != null && r.length() == 4 && r.optInt(2) > 100 && r.optInt(3) > 100
                            ? new int[] {r.optInt(0), r.optInt(1), r.optInt(2), r.optInt(3)} : null;
                    handler.post(() -> {
                        if (next != null && !java.util.Arrays.equals(next, editorCrop) && scriptOpen) {
                            editorCrop = next;
                            applyCrop(activity);
                        }
                    });
                }, "editor rect").start();
                handler.postDelayed(this, 2000);
            }
        };
        handler.post(editorWatch);
    }

    /** The EXPLORER or PROPERTIES tab's window shown, or none (another tab, a script, the Client view of a play
     * test, a plugin panel). In a test's Server view they are Studio's panels of the server's DataModel. The
     * panels live in a strip of the X screen right of Studio's window (fill.py SIDE), each in a place of its own,
     * so nothing is ever under one: a tab only changes the crop, and the panels stay where they are. */
    private static void syncToolWindow(MainActivity activity) {
        int[] size = toolSize;
        String want = size == null || (playReady && chromeClient) || (playStarting && !playReady) || pluginPanel != null
                || !isPanelTab(chromeTab) ? null
                : panelName(chromeTab);
        String key = want == null ? null : want + " " + size[0] + " " + size[1] + " " + size[2];
        if (java.util.Objects.equals(key, toolWanted))
            return;
        toolWanted = key;
        if (want == null) {
            if (toolCrop != null) {
                toolCrop = null;
                applyCrop(activity);
            }
            return;
        }
        int x = size[2] + panelPlace(chromeTab) * size[3];
        int[] known = toolRects.get(key);
        if (known != null && !java.util.Arrays.equals(known, toolCrop)) {
            toolCrop = known;
            applyCrop(activity);
        }
        TOOL_WINDOWS.execute(() -> {
            int[] next = null;
            // (Where it already is: made there by fill.py. This only checks it is up, and puts it back if not.)
            org.json.JSONObject r = PluginMenus.ask("tool show " + x + " 4 " + size[0] + " " + size[1] + " " + want);
            org.json.JSONArray rect = r != null && r.optBoolean("ok") ? r.optJSONArray("rect") : null;
            if (rect != null && rect.length() == 4 && rect.optInt(2) > 100 && rect.optInt(3) > 100)
                next = new int[] {rect.optInt(0), rect.optInt(1), rect.optInt(2), rect.optInt(3)};
            toolShown = next != null ? want : null;
            if (next != null) toolRects.put(key, next); else toolRects.remove(key);
            final int[] crop = next;
            handler.post(() -> {
                if (!java.util.Objects.equals(key, toolWanted)) return;   // another tab since
                if (java.util.Arrays.equals(crop, toolCrop)) return;
                toolCrop = crop;
                applyCrop(activity);
            });
        });
    }

    /** Follows where Studio drew the open plugin panel (it can move as Studio lays out its docks). */
    /**
     * A plugin's panel (64 Colors and the like): floated over the 3D view as a window of its own (studiomenu.dll
     * "tool show"), most of the view's width, near its bottom, with the view still shown around it. Fitted to the
     * whole screen it hid the view, and floated at the screen's top right then docked back when it closed, it
     * landed in the panel strip and changed Studio's layout under Explorer and Properties.
     */
    /** The plugin panel last floated: its window moved off the screen when it closes (left where it was, empty,
     * it was taken for a dialog). */
    private static String floatedPlugin;

    /** Where some plugins' panels go instead of the default (most of the view's width, near its bottom): small
     * tool panels in the bottom right corner, leaving the view to work in. By the panel's title. */
    private static final java.util.Map<String, String> PLUGIN_PLACES = java.util.Map.of(
            "Tool Grip Editor", "corner");

    /** A floating panel's own size, as Studio first floated it (the plugin's DockWidgetPluginGuiInfo: 280 x 174
     *  for 32 Colors), by title: floated again at that size, not stretched over the view. */
    private static final java.util.Map<String, int[]> pluginSizes = new java.util.concurrent.ConcurrentHashMap<>();

    /** The touch plugin shows a plugin's panel UI this much larger (StudioDroidTouch PLUGIN_UI_SCALE): a panel
     *  that asked for a size is floated that much larger too. */
    private static final float PLUGIN_UI_SCALE = 1.5f;

    /** Where a panel was dragged to by its title bar (X, Y of its top left), by title: floated there again. */
    private static final java.util.Map<String, int[]> pluginMoved = new java.util.concurrent.ConcurrentHashMap<>();

    /** The panel's rectangle (X, Y, W, H, X screen pixels) over the 3D view's crop V; its own size SIZE (W, H)
     *  when known (made larger as its UI is), kept within the view; where it was dragged to, if it was. */
    private static int[] pluginPlace(String title, int[] v, int[] size) {
        int[] at = pluginPlaceFor(title, v, size), moved = pluginMoved.get(title);
        if (moved != null) {
            at[0] = Math.max(v[0], Math.min(moved[0], v[0] + v[2] - at[2]));
            at[1] = Math.max(v[1], Math.min(moved[1], v[1] + v[3] - at[3]));
        }
        return at;
    }

    private static int[] pluginPlaceFor(String title, int[] v, int[] size) {
        String place = PLUGIN_PLACES.getOrDefault(title, "bottom");
        int w, h;
        if (size != null) {
            w = Math.min(Math.round(size[0] * PLUGIN_UI_SCALE), v[2] * 94 / 100);
            h = Math.min(Math.round(size[1] * PLUGIN_UI_SCALE), v[3] * 80 / 100);
            if ("corner".equals(place))
                return new int[] {v[0] + v[2] - w - v[2] / 40, v[1] + v[3] - h - v[3] / 40, w, h};
            return new int[] {v[0] + (v[2] - w) / 2, v[1] + v[3] - h - v[3] / 20, w, h};
        }
        if ("corner".equals(place)) {
            w = v[2] * 58 / 100;
            h = v[3] * 40 / 100;
            return new int[] {v[0] + v[2] - w - v[2] / 40, v[1] + v[3] - h - v[3] / 40, w, h};
        }
        w = v[2] * 8 / 10;
        h = v[3] * 55 / 100;
        return new int[] {v[0] + (v[2] - w) / 2, v[1] + v[3] - h - v[3] / 20, w, h};
    }

    /** Closes the plugin's panel where it floats (docked back first, it changed Studio's layout); its window out
     *  of sight first. */
    private static void closePluginPanel(MainActivity activity) {
        String panel = pluginPanel;
        if (panel == null) return;
        if (pluginWatch != null) handler.removeCallbacks(pluginWatch);   // or it floats it again
        floatedPlugin = null;
        new Thread(() -> {
            // Closed as its window's own close button does (a built-in plugin's panel, Manage Plugins, is not
            // the touch plugin's to close), then out of sight.
            PluginMenus.ask("tool close " + panel);
            PluginMenus.ask("tool hide " + panel);
            sendCommand(activity, "closepluginui");
        }, "plugin panel close").start();
    }

    /** Studio's own title bar over a plugin's panel, this tall on the phone (studiomenu.dll "tool bar": a few
     *  pixels, it could not be dragged with a finger). */
    private static final int PLUGIN_BAR_DP = 29;   // (34 x 0.85)
    private static volatile int pluginBarPx;

    /** The bar's height in X screen pixels (the picture is shown scaled). */
    private static int pluginBarHeight(MainActivity activity) {
        LorieView view = activity.getLorieView();
        Rect vp = view != null ? view.getInputViewport() : null;
        android.graphics.RectF src = view != null ? view.getInputSourceRect() : null;
        float k = vp != null && vp.width() > 0 && src.width() > 0 ? src.width() / vp.width() : 1f;
        return Math.max(30, Math.min(120, Math.round(dp(activity, PLUGIN_BAR_DP) * k)));
    }

    /** Follows a plugin's panel dragged by its title bar (Qtitan moves its window): where touches go to it, and
     *  where it floats again next time. */
    private static Runnable pluginFollow;
    private static void followPluginPanel(MainActivity activity, String title, int bar) {
        if (pluginFollow != null) handler.removeCallbacks(pluginFollow);
        pluginFollow = new Runnable() {
            @Override public void run() {
                if (!title.equals(pluginPanel) || activity.isFinishing()) return;
                Runnable self = this;
                new Thread(() -> {
                    org.json.JSONObject f = PluginMenus.ask("find " + title);
                    org.json.JSONArray r = f != null && f.optBoolean("floating") ? f.optJSONArray("rect") : null;
                    int[] at = r != null && r.length() == 4 && r.optInt(2) > 40 && r.optInt(3) > 40
                            ? new int[] {r.optInt(0), r.optInt(1), r.optInt(2), r.optInt(3)} : null;
                    handler.post(() -> {
                        if (!title.equals(pluginPanel)) return;
                        if (at != null && !java.util.Arrays.equals(at, pluginCrop)) {
                            pluginCrop = at;
                            pluginMoved.put(title, new int[] {at[0], at[1] + bar});
                            applyCrop(activity);
                        }
                        handler.postDelayed(self, 700);
                    });
                }, "plugin panel follow").start();
            }
        };
        handler.postDelayed(pluginFollow, 700);
    }

    private static void watchPluginPanel(MainActivity activity) {
        if (pluginWatch != null) handler.removeCallbacks(pluginWatch);
        pluginWatch = null;
        String gone = floatedPlugin;
        if (gone != null && !gone.equals(pluginPanel)) {
            floatedPlugin = null;
            new Thread(() -> PluginMenus.ask("tool hide " + gone), "plugin panel gone").start();
        }
        if (pluginPanel == null) {
            pluginCrop = null;
            applyCrop(activity);
            return;
        }
        final String title = pluginPanel;
        pluginWatch = new Runnable() {
            @Override public void run() {
                if (!title.equals(pluginPanel) || activity.isFinishing()) return;
                int[] v = lastViewportCrop;
                if (v == null) { handler.postDelayed(this, 500); return; }
                int bar = pluginBarHeight(activity);
                pluginBarPx = bar;
                new Thread(() -> {
                    int[] size = pluginSizes.get(title);
                    if (size == null) {
                        // Floated by Studio (InitialDockState.Float): the size the plugin asked for. (Most of the
                        // view's size only for a panel Studio docked: it asked for a dock's share, not a size.)
                        org.json.JSONObject now = PluginMenus.ask("find " + title);
                        org.json.JSONArray r = now != null && now.optBoolean("floating") ? now.optJSONArray("rect") : null;
                        if (r != null && r.length() == 4 && r.optInt(2) > 40 && r.optInt(3) > 40
                                && (r.optInt(2) < v[2] * 9 / 10 || r.optInt(3) < v[3] * 9 / 10)) {
                            size = new int[] {r.optInt(2), r.optInt(3)};
                            pluginSizes.put(title, size);
                        }
                    }
                    // Studio's title bar over the panel made tall first (and no longer docking when dragged), so the
                    // window is laid out around it when it is floated: one step (floated, then the bar, then floated
                    // again, it was seen three times before it settled).
                    int[] at = pluginPlace(title, v, size);
                    int x = at[0], y = Math.max(v[1], at[1] - bar), w = at[2], h = at[3] + bar;
                    PluginMenus.ask("tool bar " + bar + " " + title);
                    org.json.JSONObject f = PluginMenus.ask("tool float " + x + " " + y + " " + w + " " + h + " " + title);
                    // Touches over the whole window go to it, its title bar too (dragged, it moves the window).
                    org.json.JSONObject found = f != null && f.optBoolean("ok") ? PluginMenus.ask("find " + title) : null;
                    org.json.JSONArray r = found != null && found.optBoolean("floating") ? found.optJSONArray("rect") : null;
                    int[] next = r != null && r.length() == 4 && r.optInt(2) > 40 && r.optInt(3) > 40
                            ? new int[] {r.optInt(0), r.optInt(1), r.optInt(2), r.optInt(3)} : null;
                    handler.post(() -> {
                        if (!title.equals(pluginPanel)) return;
                        if (next == null) { handler.postDelayed(pluginWatch, 500); return; }   // not made yet
                        pluginCrop = next;   // (where it is: touches over the view are plain taps while it is up)
                        floatedPlugin = title;
                        applyCrop(activity);
                        followPluginPanel(activity, title, bar);
                    });
                }, "plugin panel").start();
            }
        };
        handler.post(pluginWatch);
    }

    private static void hideCoverKeepOpening(MainActivity activity) {
        String pending = opening;
        long since = openingSince;
        showCover(activity, false);
        opening = pending;
        openingSince = since;
        lastOpening = pending;
    }

    private static void showCover(MainActivity activity, boolean show) {
        View cover = activity.getWindow().getDecorView().findViewWithTag(COVER);
        if (cover == null)
            return;
        TextView label = cover.findViewWithTag(COVER_STATUS);
        if (label != null)
            label.setText(loadingText());
        cover.setVisibility(show ? View.VISIBLE : View.GONE);
        if (coverLine != null) {
            if (show)
                coverLine.resume();
            else
                coverLine.pause();
        }
        if (show) {
            cover.setElevation(999f);
            cover.bringToFront();
        }
        if (!show) {
            opening = null;
            openingSince = 0;
            if (!signingIn)
                awakeDone();
        }
    }

    private static String loadingText() {
        if (signingIn)
            return signInComplete ? "Signing in…" : "Loading sign-in…";
        // A play test is loading the game, not starting Studio.
        if (playStarting && !playReady)
            return "Loading game…";
        if (opening != null)
            return "Opening " + opening + "…";
        // The place stays named while Studio reloads it (its dialogs and plugins), so the cover says so.
        if (!atHome && placeName != null && playReady == false && uiReady == false)
            return "Opening " + placeName + "…";
        return atHome ? "Loading your places…" : "Starting Studio…";
    }

    /** Show Studio's own sign-in page (QR/code) in the mobile display, then return to the picker. */
    public static void beginSignIn(Context ctx) {
        enterSignIn(ctx);
        // Start Studio in mobile mode before it launches, so its heavy plugin profile is applied too.
        android.graphics.Point size = Runtime.realSize(ctx);
        lastMode = "";
        recordMode(ctx, "mobile " + Runtime.mobilePixels(ctx, size.x) + " " + Runtime.mobilePixels(ctx, size.y));
        ctx.startForegroundService(new Intent(ctx, RuntimeService.class).setAction(RuntimeService.ACTION_STUDIO));
    }

    /** The sign-in state and fill.py's marker, for a Studio about to start or already on its sign-in page. */
    private static void enterSignIn(Context ctx) {
        signingIn = true;
        signInComplete = false;
        signInByLog = false;
        enabled = true;
        uiReady = false;
        playReady = false;
        opening = null;
        openingSince = 0;
        keepAwake(ctx, 10 * 60_000);
        try {
            Files.write(new File(XServerService.tmpDir(ctx), SIGNIN).toPath(), new byte[0]);
        } catch (IOException e) {
            Log.e(TAG, "cannot mark sign-in", e);
        }
    }

    private static void leaveSignIn(MainActivity activity) {
        signingIn = false;
        uiReady = false;
        playReady = false;
        opening = null;
        openingSince = 0;
        stopSignInWatch();
        //noinspection ResultOfMethodCallIgnored
        new File(XServerService.tmpDir(activity), SIGNIN).delete();
        activity.startForegroundService(new Intent(activity, RuntimeService.class).setAction(RuntimeService.ACTION_CLOSE));
        activity.startActivity(new Intent(activity, PlacesActivity.class).putExtra("refreshAccount", true));
        activity.finish();
    }

    private static void startSignInWatch(MainActivity activity) {
        stopSignInWatch();
        signInCheck = () -> checkSignIn(activity);
        handler.postDelayed(signInCheck, 1500);
    }

    private static void stopSignInWatch() {
        if (signInCheck != null)
            handler.removeCallbacks(signInCheck);
        signInCheck = null;
        signInPolling = false;
    }

    private static void checkSignIn(MainActivity activity) {
        if (signInCheck == null || !signingIn || activity.isFinishing() || activity.isDestroyed())
            return;
        if (signInPolling) {
            handler.postDelayed(signInCheck, 1000);
            return;
        }
        signInPolling = true;
        new Thread(() -> {
            boolean signed = (!signInByLog || signInComplete) && credentialsPresent(activity);
            handler.post(() -> {
                signInPolling = false;
                if (signInCheck == null || !signingIn || activity.isFinishing() || activity.isDestroyed())
                    return;
                if (signed && activity.hasWindowFocus()) {
                    // Let Studio finish persisting the credential before its temporary window closes.
                    handler.postDelayed(() -> {
                        if (signInCheck == null || !signingIn || activity.isFinishing())
                            return;
                        if (activity.hasWindowFocus())
                            leaveSignIn(activity);
                        else
                            handler.postDelayed(signInCheck, 2000);
                    }, 1500);
                } else {
                    handler.postDelayed(signInCheck, 2000);
                }
            });
        }, "sign-in check").start();
    }

    public static boolean credentialsPresent(Context ctx) {
        try {
            File reg = new File(Runtime.rootfs(ctx), "root/prefix/user.reg");
            String text = new String(Files.readAllBytes(reg.toPath()));
            // The active account's credential: adding an account clears only it, while the other accounts'
            // cookies stay, so their presence alone says nothing about this sign-in.
            byte[] key = hexValue(regSection(text, "Software\\\\Wine\\\\Credential Manager]"), "EncryptionKey");
            byte[] blob = hexValue(regSection(text, "Generic: https://www.roblox.com:RobloxStudioAuthuserid]"), "Password");
            if (key == null || blob == null)
                return false;
            // When Roblox revokes the active account's login, Studio deletes its cookie but keeps this credential:
            // Studio then shows its sign-in page, so a place opened now would wait behind the cover forever.
            String id = new String(rc4(key, blob), java.nio.charset.StandardCharsets.US_ASCII);
            if (!id.matches("\\d+"))
                id = new String(rc4(key, blob), java.nio.charset.StandardCharsets.UTF_16LE);
            return id.matches("\\d+")
                    && text.contains("Generic: https://www.roblox.com:RobloxStudioAuth.ROBLOSECURITY" + id + "]");
        } catch (IOException | RuntimeException e) {
            return false;
        }
    }

    /** A user.reg section's body (continuation lines joined), named by the end of its header; "" if absent. */
    private static String regSection(String text, String nameEnd) {
        int at = text.indexOf(nameEnd);
        if (at < 0)
            return "";
        int end = text.indexOf("\n[", at);
        return (end < 0 ? text.substring(at) : text.substring(at, end)).replace("\\\n", "");
    }

    private static byte[] hexValue(String body, String name) {
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("^\"" + name + "\"=hex:([0-9a-f,\\s]*)$",
                java.util.regex.Pattern.MULTILINE).matcher(body);
        if (!m.find())
            return null;
        String hex = m.group(1).replaceAll("[^0-9a-f]", "");
        byte[] out = new byte[hex.length() / 2];
        for (int i = 0; i < out.length; i++)
            out[i] = (byte) Integer.parseInt(hex.substring(2 * i, 2 * i + 2), 16);
        return out;
    }

    /** Wine's Credential Manager encrypts each password with RC4 under the key stored beside them. */
    private static byte[] rc4(byte[] key, byte[] data) {
        int[] s = new int[256];
        for (int i = 0; i < 256; i++)
            s[i] = i;
        for (int i = 0, j = 0; i < 256; i++) {
            j = (j + s[i] + (key[i % key.length] & 0xff)) & 0xff;
            int t = s[i]; s[i] = s[j]; s[j] = t;
        }
        byte[] out = new byte[data.length];
        for (int n = 0, i = 0, j = 0; n < data.length; n++) {
            i = (i + 1) & 0xff;
            j = (j + s[i]) & 0xff;
            int t = s[i]; s[i] = s[j]; s[j] = t;
            out[n] = (byte) (data[n] ^ s[(s[i] + s[j]) & 0xff]);
        }
        return out;
    }

    /** Desktop mode chosen before the display exists (the place picker starts Studio directly). */
    public static void useDesktopMode(Context ctx) {
        enabled = false;
        uiReady = false;
        playReady = false;
        opening = null;
        openingSince = 0;
        // The viewer may not have been attached yet, so write the mode Studio will start with now.
        lastMode = "";
        recordMode(ctx, "desktop");
    }

    /** Write the mode Studio reads at startup; only on change, so a write does not re-lay out the view. */
    private static void recordMode(Context ctx, String mode) {
        if (mode.equals(lastMode))
            return;
        try {
            File tmp = XServerService.tmpDir(ctx);
            File part = new File(tmp, "studio-droid-mode.part");
            Files.write(part.toPath(), mode.getBytes());
            if (!part.renameTo(new File(tmp, "studio-droid-mode")))
                throw new IOException("cannot replace display mode");
            lastMode = mode;
        } catch (IOException e) {
            Log.e(TAG, "cannot record the display mode", e);
        }
    }

    /**
     * Desktop mode remembers portrait or landscape; mobile mode follows the phone. Termux:X11 applies its
     * orientation and resolution settings as soon as they change.
     */
    private static void applyMode(MainActivity activity) {
        // The extra-keys bar sits below the picture instead of over it, so the picture is what can be seen.
        // Only changed values are written: a write re-lays the view out, which calls this again.
        SharedPreferences prefs = android.preference.PreferenceManager.getDefaultSharedPreferences(activity);
        String orientation = signingIn ? "portrait" : enabled ? "auto" : desktopOrientation(activity);
        if (!orientation.equals(prefs.getString("forceOrientation", "")) || !prefs.getBoolean("adjustHeightForEK", false))
            prefs.edit().putString("forceOrientation", orientation).putBoolean("adjustHeightForEK", true).apply();
        // The size the 3D view must have: the view minus the bars over it (the extra-keys bar).
        android.graphics.Rect area = activity.getLorieView().getAvailableRect();
        if (enabled && (area.width() < 1 || area.height() < 1))
            return;
        // Low-memory phones use a smaller internal X11 framebuffer and the renderer stretches it to
        // the same full-size Android view. Touch coordinates still use the destination rectangle.
        // (Then the tools' row's height while it is reserved: hidden over Explorer, Properties and a script,
        // which fill.py makes that much taller so they fill its room. Last, the dp of the 3D view's top the
        // document tabs lie over: the touch plugin opens its menus below them. Not the picture's room: making
        // room refitted Studio's screen when the first tab opened and the last closed, seconds of black.)
        String mode = enabled ? "mobile " + Runtime.mobilePixels(activity, area.width()) + " "
                + Runtime.mobilePixels(activity, area.height()) + " " + area.width() + " " + area.height()
                + " " + (toolsShown ? dp(activity, TOOLS_DP) : 0) + " " + (tabStrip != null ? STRIP_DP : 0) : "desktop";
        recordMode(activity, mode);
    }

    /** fill.py's report: "screen W H" (the X screen size it needs) and "crop X Y W H" or "crop off". */
    /** The script editor switched between the app's and Studio's. */
    static void refreshEditor(MainActivity activity) {
        applyCrop(activity);
    }

    private static void applyCrop(MainActivity activity) {
        if (!enabled)
            return;
        String text;
        try {
            text = new String(Files.readAllBytes(new File(XServerService.tmpDir(activity), CROP).toPath()));
        } catch (IOException e) {
            return;
        }
        int[] crop = null;
        String screen = null;
        boolean dialog = false, home = false, stopped = false;
        int[] dialogCrop = null, signinCard = null;
        boolean signedIn = false, signedOut = false, script = false, dialogReading = false, menuJob = false;
        java.util.List<int[]> popups = new java.util.ArrayList<>();
        String panel = null;
        String dialogInfo = null;
        String tabs = null;
        int[] tool = null;
        for (String line : text.split("\n")) {
            if (line.startsWith("dialog {")) {   // the dialog read through UI Automation (fill.py)
                dialogInfo = line.substring(7);
                continue;
            }
            if (line.startsWith("pluginui ")) {
                panel = line.substring(9).trim();
                continue;
            }
            if (line.startsWith("tabs ")) {
                tabs = line.substring(5).trim();
                continue;
            }
            if (line.startsWith("toolsize ")) {
                String[] t = line.trim().split("\\s+");
                try {
                    if (t.length == 5)   // toolsize W H X SLOT: the panels' size, their strip, each one's width there
                        tool = new int[] {Integer.parseInt(t[1]), Integer.parseInt(t[2]), Integer.parseInt(t[3]),
                                Integer.parseInt(t[4])};
                } catch (NumberFormatException ignored) {
                }
                continue;
            }
            String[] f = line.trim().split("\\s+");
            try {
                if (f[0].equals("screen") && f.length == 3)
                    screen = Integer.parseInt(f[1]) + "x" + Integer.parseInt(f[2]);
                else if (f[0].equals("page") && f.length == 2)
                    home = f[1].equals("home");
                else if (f[0].equals("crop") && f.length == 3 && f[2].equals("dialog"))
                    dialog = true;
                else if (f[0].equals("crop") && f.length == 6 && f[5].equals("dialog")) {
                    // A dialog's own rectangle: shown whole and as large as fits, so it can be answered.
                    dialog = true;
                    dialogCrop = new int[] {Integer.parseInt(f[1]), Integer.parseInt(f[2]), Integer.parseInt(f[3]), Integer.parseInt(f[4])};
                }
                else if (f[0].equals("ui") && f.length == 2)
                    uiReady = f[1].equals("1");
                else if (f[0].equals("play") && f.length == 2)
                    playReady = f[1].equals("1");
                else if (f[0].equals("testing") && f.length == 2)
                    playStarting = f[1].equals("1");
                else if (f.length == 2 && f[0].equals("studio") && f[1].equals("stopped"))
                    stopped = true;
                else if (f[0].equals("script") && f.length == 2)
                    script = f[1].equals("1");
                else if (f[0].equals("dialogread") && f.length == 2)
                    dialogReading = true;
                else if (f[0].equals("menujob") && f.length == 2)
                    menuJob = true;
                else if (f[0].equals("popup") && f.length == 5)
                    popups.add(new int[] {Integer.parseInt(f[1]), Integer.parseInt(f[2]), Integer.parseInt(f[3]), Integer.parseInt(f[4])});
                else if (f[0].equals("signin") && f.length == 2 && f[1].equals("done"))
                    signedIn = true;
                else if (f[0].equals("signin") && f.length == 2 && f[1].equals("out"))
                    signedOut = true;
                else if (f[0].equals("signin") && f.length == 5)
                    signinCard = new int[] {Integer.parseInt(f[1]), Integer.parseInt(f[2]), Integer.parseInt(f[3]), Integer.parseInt(f[4])};
                else if (f[0].equals("crop") && f.length == 5)
                    crop = new int[] {Integer.parseInt(f[1]), Integer.parseInt(f[2]), Integer.parseInt(f[3]), Integer.parseInt(f[4])};
            } catch (NumberFormatException ignored) {
            }
        }
        if (signedOut && enabled && !signingIn) {
            // Studio's own login failed (Roblox revoked the active account's token) and its sign-in page is up: a
            // place it was started with never opens, so show the sign-in screen instead of the loading cover.
            Log.i(TAG, "Studio is signed out; showing its sign-in page");
            enterSignIn(activity);
            signInByLog = true;
            FrameLayout content = activity.findViewById(android.R.id.content);
            if (content != null && content.getChildCount() > 0)
                attach(activity, (FrameLayout) content.getChildAt(0));
            return;
        }
        // While signing in the X screen is the sign-in page's own fixed landscape size (a report written before
        // that size applied would otherwise put the old one back).
        if (signingIn)
            setResolution(activity, SignInLayer.SCREEN);
        else if (screen != null)
            setResolution(activity, screen);
        showDialogSheet(activity, dialog ? dialogInfo : null);
        showDialogWait(activity, (menuJob || dialogReading) && sheetKey == null && !playReady);
        scriptTabsText = tabs;
        if (scriptShownNow != null) {
            long now = android.os.SystemClock.uptimeMillis();
            if (now > scriptShownUntil)
                scriptShownNow = null;   // caught up (or never will)
            else {
                // Caught up: still kept a moment (Studio's active script can drop out once more as its window
                // is placed, which showed the 3D view between the script and the script again).
                if (script == scriptShownNow) scriptShownUntil = Math.min(scriptShownUntil, now + 1500);
                script = scriptShownNow;
            }
        }
        toolSize = tool != null && tool[0] > 100 && tool[1] > 100 ? tool : null;
        updateTabStrip(activity);
        if (script != scriptOpen) {
            if (script && isPanelTab(chromeTab)) {   // a script opened (from Explorer, say): shown, the panel kept
                chromeTab = "view";
                sendCommand(activity, "tab:view");
                updateChrome(activity);
            }
            scriptOpen = script;
            refreshChrome(activity);
            watchEditor(activity);
        }
        syncToolWindow(activity);
        if (!java.util.Objects.equals(panel, pluginPanel)) {
            pluginPanel = panel;
            if (panel != null) {   // the panel replaces the ribbon it was opened from
                View bar = activity.getWindow().getDecorView().findViewWithTag("plugins-bar");
                if (bar != null && PluginMenus.barShown) PluginMenus.hideBar(activity, bar);
            }
            refreshChrome(activity);
            watchPluginPanel(activity);
        }
        if (signingIn) {
            if (signedIn) {
                // Signed in: Studio's page turns white while it finishes, so the loading cover hides it until
                // the app moves on to the places screen.
                signInComplete = true;
                showCover(activity, true);
                return;
            }
            // Studio's own sign-in page is the content, its two columns stacked for the upright phone.
            SignInLayer.apply(activity, signinCard);
            showCover(activity, signInComplete || signinCard == null);
            return;
        }
        // When Play starts, Studio opens the game in a desktop tab. Crop to the play surface and
        // switch back to mobile so the game fills the phone instead of sitting in the desktop frame.
        if (playReady && crop != null && !enabled) {
            enabled = true;
            FrameLayout content = activity.findViewById(android.R.id.content);
            if (content != null && content.getChildCount() > 0)
                attach(activity, (FrameLayout) content.getChildAt(0));
        }
        LorieView view = activity.getLorieView();
        // The 3D view fills the space between the bars at its own proportions: its edges are trimmed to the
        // space's shape instead of being stretched or letterboxed.
        if (crop != null)
            lastViewportCrop = crop.clone();
        else if (!home && !dialog && !stopped && uiReady && opening == null)
            // A resize (Tools, a tab, selecting an instance) briefly reports "crop off" while Studio
            // catches up. Keep the last view cropped: re-showing the loading cover for a frame is far
            // worse than showing the previous frame's crop until the new one arrives.
            crop = lastViewportCrop;
        view.setClearColor(0);
        // The app's own script editor over Studio's (or a switch back to it over Studio's, when that is used).
        boolean scriptShown = scriptOpen && !isPanelTab(chromeTab) && dialogCrop == null && !playReady;
        boolean nativeEditor = APP_SCRIPT_EDITOR && scriptShown && ScriptEditor.wanted(activity);
        Rect scriptArea = null;
        FrameLayout root = chromeRoot(activity);
        if (scriptShown && root != null) {   // the picture's space, from the view's to the window frame's
            int[] at = new int[2], rootAt = new int[2];
            view.getLocationInWindow(at);
            root.getLocationInWindow(rootAt);
            scriptArea = new Rect(view.getAvailableRect());
            scriptArea.offset(at[0] - rootAt[0], at[1] - rootAt[1]);
        }
        ScriptEditor.show(activity, root, nativeEditor ? scriptArea : null);
        ScriptEditor.showSwitch(activity, root, APP_SCRIPT_EDITOR && !nativeEditor ? scriptArea : null);
        int[] panelWindow = isPanelTab(chromeTab) ? toolCrop : null;   // a panel's tab over whatever Studio shows
        if (panelWindow != null) {
            // A popup of the panel's (Explorer's Insert Object list) opens beside it, outside its window: Explorer
            // asks for it left of its "+" (a desktop's Explorer sits at the screen's right edge), and Studio keeps it
            // there (moved, it was put back at once). While it is up the app shows a panel-sized part of the screen
            // centred on it instead: the list in the middle of the phone, as large as the panel's text.
            for (int[] p : popups) {
                boolean across = p[1] < panelWindow[1] + panelWindow[3] && p[1] + p[3] > panelWindow[1];
                int gap = p[0] + p[2] < panelWindow[0] ? panelWindow[0] - (p[0] + p[2])
                        : p[0] > panelWindow[0] + panelWindow[2] ? p[0] - (panelWindow[0] + panelWindow[2]) : 0;
                if (!across || gap > 400) continue;
                int w = Math.max(panelWindow[2], p[2]);
                panelWindow = new int[] {Math.max(0, p[0] + p[2] / 2 - w / 2), panelWindow[1], w,
                        Math.max(panelWindow[3], p[1] + p[3] - panelWindow[1])};
                break;
            }
        }
        int[] editor = scriptOpen && panelWindow == null ? editorCrop : null;
        if (dialogRegion) {   // Studio's dialog was drawn over the dimmed place: back to the one plain picture
            dialogRegion = false;
            view.setRegions(null);
            view.setDim(255);
            DialogTaps.hide();
        }
        if (panelWindow != null && dialogCrop == null && (!playReady || !chromeClient)) {
            // Studio's Explorer or Properties, made the shape of the whole space: as wide as it, below the script
            // tab strip when there is one (which takes the panel's bottom edge, not a smaller panel with bars).
            Rect area = new Rect(view.getAvailableRect());
            area.bottom += toolsBand(activity);
            int strip = tabStrip != null ? dp(activity, STRIP_DP) : 0;
            float k = area.width() / (float) panelWindow[2];
            int h = Math.min(area.height() - strip, Math.round(panelWindow[3] * k));
            view.setCrop(panelWindow[0], panelWindow[1], panelWindow[2], Math.round(h / k),
                    new Rect(area.left, area.top + strip, area.right, area.top + strip + h));
        } else if (editor != null && dialogCrop == null && !playReady) {
            // The script editor, whole and as wide as the screen (text is never trimmed off the sides like the
            // 3D view's edges); what is left below it stays empty.
            // Below the tab strip, which lies over the top of the picture.
            Rect area = new Rect(view.getAvailableRect());
            area.bottom += toolsBand(activity);
            int strip = tabStrip != null ? dp(activity, STRIP_DP) : 0;
            float k = area.width() / (float) editor[2];
            int h = Math.min(area.height() - strip, Math.round(editor[3] * k));
            int srcH = Math.round(h / k);
            view.setCrop(editor[0], editor[1], editor[2], srcH,
                    new Rect(area.left, area.top + strip, area.right, area.top + strip + h));
        } else if (dialogCrop != null && dialogCrop[2] > 0 && (sheetKey != null || dialogReading)) {
            // The dialog is the app's own sheet, laid over what was showing: the place's 3D view as it last was
            // (or the loading screen, when the dialog came up while the place was opening). Studio's dialog is
            // zoomed in only when it can't be read, or with "Use Studio's dialog instead".
            if (lastViewportCrop != null && opening == null) {
                Rect area = view.getAvailableRect();
                int[] src = fillCrop(lastViewportCrop, area.width(), area.height());
                view.setCrop(src[0], src[1], src[2], src[3], area);
            } else {
                view.setClearColor(NAV & 0xffffff);
                view.setCrop(dialogCrop[0], dialogCrop[1], 1, 1, new Rect(0, 0, 1, 1));
            }
        } else if (dialogCrop != null && dialogCrop[2] > 0 && dialogCrop[3] > 0) {
            // Studio's own dialog, drawn over the place it belongs to (dimmed, as a desktop does) instead of on
            // black bars: only its client area (Wine's title bar and frame left out), as wide as the phone
            // allows. Its taps are DialogTaps' (through StudioInput), mapped through the same rectangle.
            Rect area = view.getAvailableRect();
            int[] src = dialogClient(dialogInfo, dialogCrop);
            int m = dp(activity, 12);
            float k = Math.min((area.width() - 2f * m) / src[2], (area.height() - 2f * m) / src[3]);
            int w = Math.round(src[2] * k), h = Math.round(src[3] * k);
            Rect dst = new Rect(area.left + (area.width() - w) / 2, area.top + (area.height() - h) / 2, 0, 0);
            dst.right = dst.left + w;
            dst.bottom = dst.top + h;
            if (lastViewportCrop != null && opening == null) {
                int[] place = fillCrop(lastViewportCrop, area.width(), area.height());
                view.setCrop(place[0], place[1], place[2], place[3], area);
                view.setDim(90);
            } else {
                view.setClearColor(NAV & 0xffffff);
                view.setCrop(src[0], src[1], 1, 1, new Rect(0, 0, 1, 1));
            }
            view.setRegions(new int[] {src[0], src[1], src[2], src[3], dst.left, dst.top, w, h});
            view.setInputMap(src[0], src[1], src[2], src[3], dst);
            dialogRegion = true;
            DialogTaps.show();
        } else if (crop != null) {
            Rect area = view.getAvailableRect();
            int[] src = fillCrop(crop, area.width(), area.height());
            view.setCrop(src[0], src[1], src[2], src[3], area);
        } else {
            view.setCrop(0, 0, 0, 0, new Rect());
        }
        try {
            String input = new String(Files.readAllBytes(new File(XServerService.tmpDir(activity), INPUT_FILE).toPath()));
            // Also with a tool on (two fingers move the camera then); only the View tab, not a panel. The Server
            // view of a play test is Studio's editor camera, with or without the tool bar.
            boolean camera = "view".equals(chromeTab);
            boolean base = enabled && !signingIn && !dialog && !stopped && !home
                    && (playReady || (!playStarting && uiReady));
            // An editor panel tab (Explorer, Properties, Output) is all plugin UI: the app still takes the
            // touches, as one mouse contact. Left to the X view, every tap was a touch that the X server's
            // pointer emulation and Wine both turned into a click (each tap a double-click).
            boolean panels = base && !camera && (!playReady || !chromeClient);
            // The Select tool keeps one-finger camera drags (a tap still selects); the transform tools take the
            // finger for their handles, and two fingers move the camera.
            boolean panelShown = (pluginPanel != null && pluginCrop != null) || (isPanelTab(chromeTab) && toolCrop != null);
            boolean editing = script && !isPanelTab(chromeTab);   // (a panel's tab is over the script)
            // A plugin's panel takes only the touches that start on it (StudioInput.setPluginPanel); an editor tab
            // covers the screen, so all of them.
            boolean tabShown = isPanelTab(chromeTab) && toolCrop != null;
            // The Server view's surface is not the client's shape (it fills Studio's window, and the screen shows
            // the middle of it), but its stick is laid out from the client's screen: over the part on screen, so
            // the stick rests where it does on the Client side. Over the whole surface it came out stretched,
            // its resting ring cut off by the bottom of the screen.
            int[] inputCrop = crop;
            if (playReady && !chromeClient && crop != null) {
                Rect shown = view.getAvailableRect();
                inputCrop = fillCrop(crop, shown.width(), shown.height());
            }
            controls.configure(activity, input, inputCrop, base && (camera || panels || editing || panelShown), playReady, chromeClient,
                    chromeTool != null && !"select".equals(chromeTool), panels, (editing || tabShown) && !playReady);
            controls.setPluginPanel(pluginPanel != null && !playReady && !tabShown ? pluginCrop : null, pluginBarPx);
            controls.keyboardOnTap = editing;   // a plugin panel asks for the keyboard when one of its fields takes focus
        } catch (IOException error) {
            controls.cancel();
        }
        if (enabled && !signingIn) {
            // Both editor camera controls and play need independent finger IDs. A Studio dialog (Auto
            // Recovery...) ignores touch events, though: while one is up, taps are plain mouse clicks.
            boolean direct = (uiReady || playReady) && !dialog;
            if (direct != touchDirect) {
                touchDirect = direct;
                activity.setTouchMode(direct ? "3" : "2");
            }
            if (opening != null)
                placeName = opening;
            // The bars follow the editor/play state (play swaps undo/redo for Client/Server and Stop).
            updateChrome(activity);
        }
        // Studio's own UI only for a dialog someone has to answer; otherwise the cover until a place's view
        // is up. Studio's start page is never shown: while a place is opening it is covered too, otherwise
        // (a place was closed, opening failed) the place picker takes its place.
        if (opening != null && openingSince == 0)
            openingSince = System.currentTimeMillis();
        boolean loading = opening != null && System.currentTimeMillis() - openingSince < OPENING_TIMEOUT;
        // The mobile surface is ready only after fill.py has produced the viewport crop, Studio is
        // on a place rather than its start page, and the touch plugin has drawn its controls. Keeping this
        // gate independent of the opening name prevents desktop Studio frames flashing during startup.
        if (opening != lastOpening) {
            lastOpening = opening;
            openingLeft = false;
            openingReadySince = 0;
        }
        if (opening != null && (home || !uiReady))
            openingLeft = true;
        boolean viewportReady = (crop != null && !home && uiReady && (opening == null || openingLeft)) || playReady;
        if (viewportReady && opening != null && !playReady) {
            // The new place's view: give it a moment (Studio's loading dialogs, the first frames) under the cover.
            long now = System.currentTimeMillis();
            if (openingReadySince == 0)
                openingReadySince = now;
            long left = OPENING_SETTLE - (now - openingReadySince);
            if (left > 0) {
                viewportReady = false;
                handler.postDelayed(() -> applyCrop(activity), left + 50);
            }
        } else if (!viewportReady) {
            openingReadySince = 0;
        }
        atHome = home;
        if (stopped && !PlacesActivity.active) {
            signingIn = false;
            stopSignInWatch();
            //noinspection ResultOfMethodCallIgnored
            new File(XServerService.tmpDir(activity), SIGNIN).delete();
            opening = null;
            openingSince = 0;
            activity.startActivity(new Intent(activity, PlacesActivity.class));
            return;
        }
        if (signingIn) {
            // Studio's own sign-in page is the content: show the display, not the mobile loading cover.
            showCover(activity, false);
            Log.i(TAG, "sign-in: crop " + (crop != null) + " home " + home + " ui " + uiReady);
            return;
        }
        if (dialog && opening != null && (sheetKey != null || dialogReading))
            // The app's sheet for a dialog that came up while the place opens (Auto Recovery): over the loading
            // screen, which stays until the place is ready.
            showCover(activity, true);
        else if (dialog)
            // A dialog to answer (Auto Recovery, Save changes): shown, but the place being opened stays pending,
            // so the cover comes back until it is ready instead of showing half-drawn frames after the dialog.
            hideCoverKeepOpening(activity);
        else
            showCover(activity, !viewportReady || (playStarting && !playReady));
        Log.i(TAG, "mobile: crop " + (crop != null) + " dialog " + dialog + " home " + home + " opening " + opening
                + " ui " + uiReady);
        if (!home)
            homeSince = 0;
        else if (homeSince == 0)
            homeSince = System.currentTimeMillis();
        if (home && !dialog && !loading && activity.hasWindowFocus() && !PlacesActivity.active) {
            // Only once Studio has stayed on its start page (it passes through it while a place opens).
            handler.postDelayed(() -> {
                if (atHome && homeSince != 0 && System.currentTimeMillis() - homeSince >= 5000 && activity.hasWindowFocus()
                        && (opening == null || System.currentTimeMillis() - openingSince >= OPENING_TIMEOUT)
                        && !PlacesActivity.active) {
                    opening = null;
                    openingSince = 0;
                    activity.startActivity(new Intent(activity, PlacesActivity.class));
                }
            }, 5200);
        }
    }

    /**
     * The part of the 3D view (x, y, w, h) with the area's proportions, centred: the view is trimmed at its
     * edges to the space between the bars, so drawing it into that space is not stretched.
     */
    private static int[] fillCrop(int[] crop, int areaW, int areaH) {
        int x = crop[0], y = crop[1], w = crop[2], h = crop[3];
        if (w < 1 || h < 1 || areaW < 1 || areaH < 1)
            return crop;
        // Studio's frame can be a pixel short of its window, which then shows a white edge line (and
        // the scaled picture blends in the window border next to it): keep 2 px clear of every edge.
        if (w > 64 && h > 64) {
            x += EDGE_TRIM;
            y += EDGE_TRIM;
            w -= 2 * EDGE_TRIM;
            h -= 2 * EDGE_TRIM;
        }
        float aspect = areaW / (float) areaH;
        if (w / (float) h > aspect) {
            int nw = Math.round(h * aspect);
            x += (w - nw) / 2;
            w = nw;
        } else {
            int nh = Math.round(w / aspect);
            y += (h - nh) / 2;
            h = nh;
        }
        return new int[] {x, y, w, h};
    }

    /** A command for the touch plugin or for fill.py (play/pause, stop, Client/Server), read from the tmp folder. */
    /** Whether COMMAND is still waiting in the command file (not taken yet by the touch plugin or fill.py). */
    static boolean commandWaiting(Context activity, String command) {
        try {
            File f = new File(XServerService.tmpDir(activity), COMMAND_FILE);
            return f.exists() && new String(Files.readAllBytes(f.toPath())).trim().equals(command);
        } catch (IOException e) {
            return false;
        }
    }

    public static void sendCommand(Context activity, String command) {
        try {
            File tmp = XServerService.tmpDir(activity);
            File part = new File(tmp, COMMAND_FILE + ".part");
            Files.write(part.toPath(), (command + "\n").getBytes());
            if (!part.renameTo(new File(tmp, COMMAND_FILE)))
                throw new IOException("cannot replace the command");
        } catch (IOException e) {
            Log.e(TAG, "cannot send " + command, e);
        }
    }

    /** A separate, coalesced input channel: a pinch must not overwrite Play/tool commands. */
    private static void sendCameraZoom(MainActivity activity, float delta) {
        if (!Float.isFinite(delta) || !MainActivity.cameraPinchMode.getAsBoolean()) return;
        synchronized (cameraInputLock) {
            pendingCameraZoom += delta;
            if (sendingCameraZoom) return;
            sendingCameraZoom = true;
        }
        cameraInput.execute(() -> {
            while (true) {
                double amount;
                synchronized (cameraInputLock) {
                    amount = pendingCameraZoom;
                    pendingCameraZoom = 0;
                    if (amount == 0) {
                        sendingCameraZoom = false;
                        return;
                    }
                }
                HttpURLConnection conn = null;
                try {
                    byte[] body = Double.toString(amount).getBytes(java.nio.charset.StandardCharsets.UTF_8);
                    conn = (HttpURLConnection) new URL("http://127.0.0.1:8791/camera/zoom").openConnection();
                    conn.setConnectTimeout(300);
                    conn.setReadTimeout(300);
                    conn.setRequestMethod("POST");
                    conn.setDoOutput(true);
                    conn.setFixedLengthStreamingMode(body.length);
                    try (OutputStream out = conn.getOutputStream()) { out.write(body); }
                    if (conn.getResponseCode() != 204) throw new IOException("zoom rejected");
                } catch (IOException e) {
                    Log.w(TAG, "camera zoom unavailable", e);
                } finally {
                    if (conn != null) conn.disconnect();
                }
            }
        });
    }

    private static int dp(Context ctx, float v) {
        return Math.round(v * ctx.getResources().getDisplayMetrics().density);
    }

    /** The window's content frame, which holds the picture and the bars around it. */
    private static FrameLayout chromeRoot(MainActivity activity) {
        FrameLayout content = activity.findViewById(android.R.id.content);
        return content.getChildCount() > 0 ? (FrameLayout) content.getChildAt(0) : null;
    }

    /** Puts the native bars around the picture (fitted into the space between them). */
    private static void updateChrome(MainActivity activity) {
        FrameLayout frame = chromeRoot(activity);
        if (frame == null)
            return;
        if (!classicIcons && classicIconsReady(activity)) {
            classicIcons = true;
            studioIcons.clear();
            removeChrome();
        }
        if (chromeTop == null || chromeTop.getParent() != frame) {
            removeChrome();
            chromeTop = buildTop(activity);
            chromeBottom = buildBottom(activity);
            frame.addView(chromeTop, new FrameLayout.LayoutParams(-1, dp(activity, TOP_DP), Gravity.TOP));
            // The Plugins bar: the top bar's place and the tab strip's under it, so its buttons can be a usable size
            // (shown, it takes their place; neither is needed while picking a plugin).
            if (chromePluginsBar != null) {
                frame.addView(chromePluginsBar, new FrameLayout.LayoutParams(-1, dp(activity, TOP_DP + STRIP_DP), Gravity.TOP));
                chromePluginsBar.setElevation(dp(activity, 6));
            }
            frame.addView(chromeBottom, new FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM));
        }
        refreshChrome(activity);
        // The picture ends above the bottom stack: the tabs, and the tools above them while shown. Not
        // tied to the tab: a margin that changed with every tab switch resized Studio's whole screen.
        boolean edit = !playReady && !playStarting;
        boolean bars = edit || playTabs();
        chromeBottom.setVisibility(bars ? View.VISIBLE : View.GONE);
        // The tools' room is reserved inside the picture's view (an inset), not below it: hidden over Explorer,
        // Properties or a script, that picture is drawn over the room (toolsBand), the area stays the same.
        int bottom = !bars ? 0 : dp(activity, TABS_DP);
        setLorieMargins(activity, dp(activity, TOP_DP), bottom);
        int toolsInset = bars && (edit ? toolsShown : playBarsShown) ? dp(activity, TOOLS_DP) : 0;
        if (toolsInset != lastToolsInset) {
            // An inset is no layout change: nothing else re-fits the picture (or tells fill.py the new area)
            // when the tools are toggled, which left the picture where it was and a black bar in their place.
            lastToolsInset = toolsInset;
            activity.getLorieView().setExtraBottomInset(toolsInset);
            applyMode(activity);
            applyCrop(activity);
        }
    }

    /**
     * Studio's document tabs: the place first (the 3D view), then each open script with its class icon and a
     * close button, the shown one raised. Tapping the place tab clicks Studio's own (fill.py), so the scripts
     * stay open; a script tab is shown or closed through ScriptEditorService (the touch plugin). Laid over the
     * top of the picture: a margin would resize Studio's whole screen each time a script opens or closes.
     */
    private static void updateTabStrip(MainActivity activity) {
        FrameLayout frame = chromeRoot(activity);
        org.json.JSONArray tabs = null;
        try {
            if (scriptTabsText != null) tabs = new org.json.JSONArray(scriptTabsText);
        } catch (org.json.JSONException e) {
            tabs = null;
        }
        if (tabs == null) tabs = new org.json.JSONArray();
        boolean show = frame != null && enabled && (tabs.length() > 0 || !openPanels.isEmpty()) && !playReady && !playStarting;
        if (!show) {
            if (tabStrip != null && tabStrip.getParent() instanceof ViewGroup)
                ((ViewGroup) tabStrip.getParent()).removeView(tabStrip);
            if (tabStrip != null) {
                tabStrip = null;
                tabStripKey = null;
                refreshChrome(activity);
                applyMode(activity);   // the touch plugin's menus back at the top
            }
            return;
        }
        if (tabDrag != null) return;   // a tab held: the strip is drawn again when it is dropped
        if (tabTapped != null && android.os.SystemClock.uptimeMillis() > tabTappedUntil) tabTapped = null;
        if (tabTapped != null) {   // Studio caught up: its own report from now on
            String reported = "";
            for (int i = 0; i < tabs.length(); i++)
                if (tabs.optJSONObject(i) != null && tabs.optJSONObject(i).optBoolean("active"))
                    reported = tabs.optJSONObject(i).optString("id");
            if (reported.equals(tabTapped)) tabTapped = null;
        }
        String key = scriptTabsText + "|" + placeName + "|" + themeDark + "|" + openPanels + "|" + chromeTab + "|" + tabTapped;
        if (tabStrip != null && tabStrip.getParent() == frame && key.equals(tabStripKey))
            return;
        boolean created = tabStrip == null;
        if (tabStrip == null || tabStrip.getParent() != frame) {
            if (tabStrip != null && tabStrip.getParent() instanceof ViewGroup)
                ((ViewGroup) tabStrip.getParent()).removeView(tabStrip);
            tabStrip = new android.widget.HorizontalScrollView(activity);
            tabStrip.setHorizontalScrollBarEnabled(false);
            tabStrip.setFillViewport(true);
            LinearLayout row = new LinearLayout(activity);
            row.setOrientation(LinearLayout.HORIZONTAL);
            tabStrip.addView(row, new FrameLayout.LayoutParams(-2, -1));
            FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(-1, dp(activity, STRIP_DP), Gravity.TOP);
            lp.topMargin = dp(activity, TOP_DP);
            frame.addView(tabStrip, lp);
            tabStrip.setElevation(dp(activity, 2));
        }
        tabStripKey = key;
        tabStrip.setBackgroundColor(C_TABBAR);
        LinearLayout row = (LinearLayout) tabStrip.getChildAt(0);
        row.removeAllViews();
        boolean scriptShown = false;
        for (int i = 0; i < tabs.length(); i++)
            scriptShown |= tabs.optJSONObject(i) != null && tabs.optJSONObject(i).optBoolean("active");
        if (tabTapped != null) scriptShown = !tabTapped.isEmpty();
        final boolean fromScript = scriptShown;
        boolean onDocument = !isPanelTab(chromeTab);
        row.addView(tabKey("doctab:place", documentTab(activity, placeName != null ? placeName : "Place", "InsertableObjects/Dark/Standard/Place",
                onDocument && !scriptShown, v -> {
                    if (!onDocument || !"view".equals(chromeTab)) selectTab(activity, "view");
                    if ((fromScript || scriptOpen) && editorCrop != null) {
                        sendCommand(activity, "viewtab " + editorCrop[0] + " " + editorCrop[1]);
                        tapTab(activity, "");
                        showDocumentNow(activity, false);
                    }
                }, null)));
        for (String panel : openPanels)   // Explorer, Properties: Studio's own, each in its window
            row.addView(tabKey("doctab:panel:" + panel, documentTab(activity, panelName(panel), "@" + panel,
                    panel.equals(chromeTab), v -> { if (!panel.equals(chromeTab)) selectTab(activity, panel); },
                    v -> closePanelTab(activity, panel))));
        for (int i = 0; i < tabs.length(); i++) {
            org.json.JSONObject t = tabs.optJSONObject(i);
            if (t == null) continue;
            String id = t.optString("id");
            boolean active = tabTapped != null ? id.equals(tabTapped) : t.optBoolean("active");
            if (active) lastScriptTab = id;
            row.addView(tabKey("doctab:script:" + id, documentTab(activity, t.optString("name"), "InsertableObjects/Dark/Standard/" + t.optString("class"),
                    active && onDocument, v -> {
                        if (!onDocument) selectTab(activity, "view");
                        // Always sent: whether it is the one in front was decided when the strip was drawn, and with
                        // quick taps that was stale (a tap on the other script was dropped as "already in front").
                        sendCommand(activity, "scripttab " + id);
                        tapTab(activity, id);
                        if (editorCrop != null)
                            showDocumentNow(activity, true);   // the script window, which switches its own tab
                    },
                    v -> sendCommand(activity, "closetab " + id))));
        }
        orderTabs(activity, row);
        if (created) {
            refreshChrome(activity);   // the top bar's close-script button gives way to the tabs
            applyMode(activity);       // the touch plugin's menus below the tabs
        }
    }

    /** Explorer, Properties or a script is on screen instead of the 3D view. */
    private static boolean contentNotView() {
        return isPanelTab(chromeTab) ? toolCrop != null : scriptOpen && editorCrop != null;
    }

    private static boolean edit() {
        return !chromeTesting && !playReady;
    }

    /** In a play test the bottom tabs are shown by the Tools button, and always on the Server view, where
     * Explorer, Properties and Output are Studio's panels of the running server (as on a desktop). */
    private static boolean playTabs() {
        return playReady && (playBarsShown || !chromeClient);
    }

    /** The tools' row's height while it is hidden for a panel or script (that much more of it is shown). */
    private static int toolsBand(MainActivity activity) {
        return toolsShown && edit() && contentNotView() ? dp(activity, TOOLS_DP) : 0;
    }

    private static boolean isPanelTab(String tab) {
        return "explorer".equals(tab) || "properties".equals(tab) || "output".equals(tab);
    }

    /** A panel's caption in Studio and its place in the panel strip (fill.py TOOL_PANELS). */
    private static String panelName(String tab) {
        return "explorer".equals(tab) ? "Explorer" : "properties".equals(tab) ? "Properties" : "Output";
    }

    private static int panelPlace(String tab) {
        return "explorer".equals(tab) ? 0 : "properties".equals(tab) ? 1 : 2;
    }

    /** What the screen shows: "view" (the place, or the script Studio has in front), a panel, the output. */
    private static void selectTab(MainActivity activity, String tab) {
        chromeTab = tab;
        sendCommand(activity, "tab:" + tab);
        updateChrome(activity);
        syncToolWindow(activity);
        updateTabStrip(activity);
        applyCrop(activity);
    }

    private static void closePanelTab(MainActivity activity, String tab) {
        openPanels.remove(tab);
        if (tab.equals(chromeTab)) selectTab(activity, "view");
        else updateTabStrip(activity);
        updateChrome(activity);
    }

    private static void tapTab(MainActivity activity, String id) {
        tabTapped = id;
        tabTappedUntil = android.os.SystemClock.uptimeMillis() + 3000;
        updateTabStrip(activity);
    }

    private static void showDocumentNow(MainActivity activity, boolean script) {
        scriptShownNow = script;
        scriptShownUntil = android.os.SystemClock.uptimeMillis() + 3000;
        applyCrop(activity);
    }

    /** The document tabs in the order they were dragged into (keys "doctab:place", "doctab:panel:explorer",
     *  "doctab:script:ID"); tabs not dragged yet keep Studio's order, after these. */
    private static final java.util.List<String> tabOrder = new java.util.ArrayList<>();
    /** The tab being dragged (held, then moved: it follows the finger and takes its neighbours' places). */
    private static View tabDrag;

    private static View tabKey(String key, View tab) {
        tab.setTag(key);
        return tab;
    }

    private static void orderTabs(MainActivity activity, LinearLayout row) {
        java.util.List<View> tabs = new java.util.ArrayList<>();
        for (int i = 0; i < row.getChildCount(); i++) tabs.add(row.getChildAt(i));
        tabs.sort(java.util.Comparator.comparingInt(v -> {   // (stable: the others keep their order)
            int at = tabOrder.indexOf(String.valueOf(v.getTag()));
            return at < 0 ? Integer.MAX_VALUE : at;
        }));
        row.removeAllViews();
        for (View tab : tabs) {
            row.addView(tab);
            draggableTab(activity, row, tab);
        }
    }

    /** A long press picks the tab up; dragged along the strip it swaps places with the tab it passes the middle
     *  of; let go, the order stays. A tap still opens it, and a quick swipe still scrolls the strip. */
    private static void draggableTab(MainActivity activity, LinearLayout row, View tab) {
        tab.setOnLongClickListener(v -> {
            tabDrag = v;
            if (tabStrip != null) tabStrip.requestDisallowInterceptTouchEvent(true);
            v.setElevation(dp(activity, 8));
            v.setAlpha(0.85f);
            v.performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS);
            return true;
        });
        tab.setOnTouchListener(new View.OnTouchListener() {
            float lastX;
            boolean settling;   // a swap waits for the row's next layout before the next one
            @Override public boolean onTouch(View v, android.view.MotionEvent e) {
                if (e.getActionMasked() == android.view.MotionEvent.ACTION_DOWN) lastX = e.getRawX();
                if (tabDrag != v) return false;
                switch (e.getActionMasked()) {
                    case android.view.MotionEvent.ACTION_MOVE: {
                        v.setTranslationX(v.getTranslationX() + e.getRawX() - lastX);
                        lastX = e.getRawX();
                        if (settling) return true;
                        int i = row.indexOfChild(v);
                        float middle = v.getLeft() + v.getTranslationX() + v.getWidth() / 2f;
                        View next = i + 1 < row.getChildCount() ? row.getChildAt(i + 1) : null;
                        View prev = i > 0 ? row.getChildAt(i - 1) : null;
                        if (next != null && middle > next.getLeft() + next.getWidth() / 2f) {
                            row.removeView(next);
                            row.addView(next, i);
                            v.setTranslationX(v.getTranslationX() - next.getWidth());
                        } else if (prev != null && middle < prev.getLeft() + prev.getWidth() / 2f) {
                            row.removeView(prev);
                            row.addView(prev, i);
                            v.setTranslationX(v.getTranslationX() + prev.getWidth());
                        } else {
                            return true;
                        }
                        settling = true;
                        row.post(() -> settling = false);
                        return true;
                    }
                    case android.view.MotionEvent.ACTION_UP:
                    case android.view.MotionEvent.ACTION_CANCEL:
                        v.setTranslationX(0);
                        v.setElevation(0);
                        v.setAlpha(1f);
                        tabDrag = null;
                        tabOrder.clear();
                        for (int k = 0; k < row.getChildCount(); k++) tabOrder.add(String.valueOf(row.getChildAt(k).getTag()));
                        tabStripKey = null;
                        updateTabStrip(activity);
                        return true;
                }
                return true;
            }
        });
    }

    private static View documentTab(MainActivity activity, String name, String icon, boolean active,
                                    View.OnClickListener open, View.OnClickListener close) {
        LinearLayout tab = new LinearLayout(activity);
        tab.setOrientation(LinearLayout.HORIZONTAL);
        tab.setGravity(Gravity.CENTER_VERTICAL);
        tab.setPadding(dp(activity, 10), 0, dp(activity, close != null ? 2 : 12), 0);
        GradientDrawable fill = new GradientDrawable();
        fill.setColor(active ? C_TAB_SELECTED : C_TABBAR);
        GradientDrawable edge = new GradientDrawable();
        edge.setColor(C_BORDER);
        android.graphics.drawable.LayerDrawable look;
        if (active) {
            GradientDrawable accent = new GradientDrawable();
            accent.setColor(C_TAB_TOPBAR);
            look = new android.graphics.drawable.LayerDrawable(new android.graphics.drawable.Drawable[] {edge, fill, accent});
            look.setLayerInset(1, 0, 0, 1, 0);
            look.setLayerInset(2, 0, 0, 1, 0);
            look.setLayerHeight(2, dp(activity, 2));
        } else {
            look = new android.graphics.drawable.LayerDrawable(new android.graphics.drawable.Drawable[] {edge, fill});
            look.setLayerInset(1, 0, 0, 1, 1);
        }
        tab.setBackground(new RippleDrawable(ColorStateList.valueOf(RIPPLE), look, null));
        Bitmap picture = icon.startsWith("@") ? studioIcon(activity, icon.substring(1)) : sharedIcon(activity, icon);
        if (picture == null && icon.contains("Script"))
            picture = sharedIcon(activity, "InsertableObjects/Dark/Standard/Script");
        if (picture != null) {
            ImageView glyph = new ImageView(activity);
            glyph.setImageBitmap(picture);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(dp(activity, 16), dp(activity, 16));
            lp.rightMargin = dp(activity, 7);
            tab.addView(glyph, lp);
        }
        TextView label = classicText(activity, name, 12.5f, active ? C_TAB_TEXT_SELECTED : C_TAB_TEXT);
        label.setSingleLine(true);
        label.setMaxWidth(dp(activity, 160));
        label.setEllipsize(android.text.TextUtils.TruncateAt.END);
        tab.addView(label, new LinearLayout.LayoutParams(-2, -2));
        if (close != null) {
            ImageView x = new ImageView(activity);
            Bitmap cross = sharedIcon(activity, "Navigation/Dark/Standard/CloseWidget");
            if (cross != null) x.setImageBitmap(cross);
            x.setScaleType(ImageView.ScaleType.FIT_CENTER);
            x.setPadding(dp(activity, 9), dp(activity, 10), dp(activity, 9), dp(activity, 10));
            x.setAlpha(active ? 0.9f : 0.55f);
            x.setContentDescription("Close " + name);
            x.setBackground(new RippleDrawable(ColorStateList.valueOf(RIPPLE), null, null));
            x.setOnClickListener(close);
            tab.addView(x, new LinearLayout.LayoutParams(dp(activity, 32), -1));
        }
        tab.setContentDescription(name);
        tab.setOnClickListener(open);
        tab.setLayoutParams(new LinearLayout.LayoutParams(-2, -1));
        return tab;
    }

    /** An icon from the installed Studio's Shared textures (PATH without "@2x.png"), cached. */
    private static Bitmap sharedIcon(Context ctx, String path) {
        String key = "shared:" + path;
        if (studioIcons.containsKey(key))
            return studioIcons.get(key);
        Bitmap icon = null;
        for (File dir : studioVersions(ctx)) {
            icon = BitmapFactory.decodeFile(new File(dir, "content/studio_svg_textures/Shared/" + path + "@2x.png").getPath());
            if (icon != null) break;
        }
        studioIcons.put(key, icon);
        return icon;
    }

    private static void removeChrome() {
        for (View v : new View[] {chromeTop, chromeBottom, chromePluginsBar}) {
            if (v != null && v.getParent() instanceof ViewGroup)
                ((ViewGroup) v.getParent()).removeView(v);
        }
        chromeTop = chromeBottom = null;
        chromePluginsBar = null;
    }

    /** The picture starts below the top bar and ends above the bottom stack: its frame's padding. */
    private static void setLorieMargins(MainActivity activity, int top, int bottom) {
        View lorie = activity.getLorieView();
        if (!(lorie.getParent() instanceof FrameLayout))
            return;
        FrameLayout frame = (FrameLayout) lorie.getParent();
        if (frame.getPaddingTop() != top || frame.getPaddingBottom() != bottom) {
            if (lastViewportCrop != null && opening == null)
                layoutSettlingUntil = android.os.SystemClock.uptimeMillis() + 10_000;
            frame.setPadding(0, top, 0, bottom);
        }
    }

    /** Classic title bar: FILE, the quick-access icons (new, undo, redo, play, stop), Current: Client/Server
     * during a test, TOOLS (the bottom ribbon) and the quick-access menu arrow. */
    private static View buildTop(MainActivity activity) {
        LinearLayout bar = new LinearLayout(activity);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setBackground(edgeLine(C_TITLEBAR, false));
        bar.setPadding(0, 0, dp(activity, 4), 0);

        TextView file = classicText(activity, "FILE", 13, C_TEXT);
        file.setLayoutParams(new LinearLayout.LayoutParams(-2, -1));
        file.setPadding(dp(activity, 12), 0, dp(activity, 12), 0);
        file.setBackground(new RippleDrawable(ColorStateList.valueOf(RIPPLE), null, null));
        file.setOnClickListener(v -> sendCommand(activity, "file"));
        bar.addView(file);

        chromeTitle = classicText(activity, "Roblox Studio", 14, C_TITLE_TEXT);
        chromeTitle.setSingleLine(true);
        chromeTitle.setEllipsize(android.text.TextUtils.TruncateAt.END);
        chromeTitle.setGravity(Gravity.CENTER_VERTICAL);
        chromeTitle.setPadding(dp(activity, 4), 0, dp(activity, 4), 0);
        chromeTitle.setOnClickListener(v -> activity.startActivity(new Intent(activity, PlacesActivity.class)));
        bar.addView(chromeTitle, new LinearLayout.LayoutParams(0, -1, 1));

        // Studio's Part dropdown (Block, Sphere, Wedge, Corner Wedge, Cylinder); a double tap on the
        // 3D view opens Insert Object, as right-click does in Studio.
        bar.addView(studioButton(activity, "new", "Insert part", v -> sendCommand(activity, "parts")));
        chromeUndo = studioButton(activity, "undo", "Undo", v -> sendCommand(activity, "undo"));
        chromeRedo = studioButton(activity, "redo", "Redo", v -> sendCommand(activity, "redo"));
        chromePlay = studioButton(activity, "play", "Play", v -> onPlay(activity));
        chromeStop = studioButton(activity, "stop", "Stop", v -> {
            if (!playReady && !playStarting) return;
            chromePaused = false;
            sendCommand(activity, "stop");
            refreshChrome(activity);
        });
        bar.addView(chromeUndo);
        bar.addView(chromeRedo);
        bar.addView(chromePlay);
        bar.addView(chromeStop);

        // Studio's "Current: Client / Server" button: one icon showing the side on screen.
        chromeView = studioButton(activity, "client", "Current: Client", v -> {
            chromeClient = !chromeClient;
            sendCommand(activity, chromeClient ? "client" : "server");
            if (chromeClient && isPanelTab(chromeTab) && !playBarsShown)
                chromeTab = "view";   // the Client view is the game: its tabs are only there with the Tools button
            updateChrome(activity);   // (the Server view always has its tabs)
            syncToolWindow(activity);
            applyCrop(activity);   // the touch routing follows the side on screen (no jump on Server)
        });
        chromeView.setLayoutParams(new LinearLayout.LayoutParams(dp(activity, 40), dp(activity, 40)));
        chromeView.setPadding(dp(activity, 6), dp(activity, 6), dp(activity, 6), dp(activity, 6));
        chromeSegment = chromeView;
        bar.addView(chromeView);

        // Plugins: the top bar becomes the plugins' toolbars (Studio's Plugins menu), with a back button.
        View pluginsBar = PluginMenus.buildBar(activity, () -> {
            View b = activity.getWindow().getDecorView().findViewWithTag("plugins-bar");
            if (b != null) PluginMenus.hideBar(activity, b);
        });
        // A script open in Studio's editor: back to the 3D view (closes the script tabs; edits stay in the place).
        chromeScript = classicText(activity, "\u2715 SCRIPT", 12, C_TAB_TEXT_SELECTED);
        chromeScript.setLayoutParams(new LinearLayout.LayoutParams(-2, -1));
        chromeScript.setPadding(dp(activity, 8), 0, dp(activity, 6), 0);
        chromeScript.setBackground(new RippleDrawable(ColorStateList.valueOf(RIPPLE), null, null));
        chromeScript.setOnClickListener(v -> {
            if (scriptOpen || pluginPanel == null) {
                sendCommand(activity, "closescript");
                return;
            }
            closePluginPanel(activity);
        });
        chromeScript.setVisibility(scriptOpen ? View.VISIBLE : View.GONE);
        bar.addView(chromeScript);

        TextView plugins = classicText(activity, "PLUGINS", 12, C_TAB_TEXT);
        plugins.setLayoutParams(new LinearLayout.LayoutParams(-2, -1));
        plugins.setPadding(dp(activity, 8), 0, dp(activity, 6), 0);
        plugins.setClickable(true);
        plugins.setBackground(new RippleDrawable(ColorStateList.valueOf(RIPPLE), null, null));
        plugins.setOnClickListener(v -> {
            if (playReady || playStarting) return;   // plugins act on the edit DataModel
            PluginMenus.showBar(activity, pluginsBar);
        });
        bar.addView(plugins);

        chromeToggle = classicText(activity, "TOOLS", 12, C_TAB_TEXT);
        chromeToggle.setLayoutParams(new LinearLayout.LayoutParams(-2, -1));
        chromeToggle.setPadding(dp(activity, 8), 0, dp(activity, 8), 0);
        chromeToggle.setClickable(true);
        chromeToggle.setOnClickListener(v -> {
            if (playReady || playStarting) {
                // In a test the button brings back the tabs and tools for the side on screen.
                playBarsShown = !playBarsShown;
                if (!playBarsShown) {
                    chromeTool = null;
                    chromeTab = "view";
                }
                sendCommand(activity, playBarsShown ? "showui" : "hideui");
                updateChrome(activity);
                return;
            }
            toolsShown = !toolsShown;
            // With the tools away the viewport is a camera: a held tool would keep eating its taps.
            if (!toolsShown && chromeTool != null) {
                chromeTool = null;
                sendCommand(activity, "tool:none");
            }
            updateChrome(activity);
        });
        bar.addView(chromeToggle);

        ImageView more = studioButton(activity, "more", "More", v -> showMore(activity, v));
        more.setLayoutParams(new LinearLayout.LayoutParams(dp(activity, 28), dp(activity, 40)));
        bar.addView(more);
        FrameLayout frame = new FrameLayout(activity);
        frame.addView(bar, new FrameLayout.LayoutParams(-1, -1));
        chromePluginsBar = pluginsBar;   // over the top bar and the tab strip under it (updateChrome)
        if (PluginMenus.barShown) PluginMenus.showBar(activity, pluginsBar);
        return frame;
    }

    /** Studio's own menus become the app's while the editor is on screen (not signing in, not in a test). */
    static boolean watchMenus() {
        return enabled && !signingIn && uiReady && !playReady && !playStarting && !atHome;
    }

    /** A fill with a 1 px classic border line along its top or bottom edge. */
    private static android.graphics.drawable.Drawable edgeLine(int fill, boolean top) {
        android.graphics.drawable.LayerDrawable d = new android.graphics.drawable.LayerDrawable(
                new android.graphics.drawable.Drawable[] {new android.graphics.drawable.ColorDrawable(C_BORDER),
                        new android.graphics.drawable.ColorDrawable(fill)});
        d.setLayerInset(1, 0, top ? 1 : 0, 0, top ? 0 : 1);
        return d;
    }

    private static Typeface classicFont;

    /** Classic Studio's UI font (Source Sans Pro, from the installed Studio's content/fonts). */
    private static Typeface classicFont(Context ctx) {
        if (classicFont == null) {
            classicFont = Typeface.create("sans-serif", Typeface.NORMAL);
            for (File dir : studioVersions(ctx)) {
                File font = new File(dir, "content/fonts/SourceSansPro-Regular.ttf");
                if (font.isFile()) {
                    try { classicFont = Typeface.createFromFile(font); } catch (RuntimeException ignored) { }
                    break;
                }
            }
        }
        return classicFont;
    }

    private static TextView classicText(Context ctx, String text, float size, int color) {
        TextView t = new TextView(ctx);
        t.setText(text);
        t.setTextSize(size);
        t.setTextColor(color);
        t.setGravity(Gravity.CENTER);
        t.setTypeface(classicFont(ctx));
        return t;
    }



    private static void onPlay(MainActivity activity) {
        if (playReady) {
            // F5 in Studio toggles pause and resume.
            sendCommand(activity, "pause");
            chromePaused = !chromePaused;
        } else if (!playStarting) {
            playStarting = true;
            // Size the simulated phone for Play's area (no bottom bars), not the smaller
            // edit area from the plugin's last one-second mode poll.
            FrameLayout frame = chromeRoot(activity);
            if (frame != null && frame.getWidth() > 0 && frame.getHeight() > dp(activity, TOP_DP))
                sendCommand(activity, "play:" + Runtime.mobilePixels(activity, frame.getWidth())
                        + ":" + Runtime.mobilePixels(activity, frame.getHeight() - dp(activity, TOP_DP)));
            else
                sendCommand(activity, "play");
        }
        updateChrome(activity);
    }

    private static void showMore(MainActivity activity, View anchor) {
        PopupMenu menu = new PopupMenu(activity, anchor);
        menu.getMenu().add(0, 1, 0, "Places");
        menu.getMenu().add(0, 2, 1, "Desktop");
        // The mobile crop is only the 3D view; docked plugin panels live beside it in Studio's window.
        menu.getMenu().add(0, 3, 2, "Plugin UIs");
        menu.setOnMenuItemClickListener(item -> {
            if (item.getItemId() == 1) {
                activity.startActivity(new Intent(activity, PlacesActivity.class));
            } else {
                if (item.getItemId() == 3) sendCommand(activity, "pluginui");
                enabled = false;
                uiReady = false;
                playReady = false;
                FrameLayout content = activity.findViewById(android.R.id.content);
                attach(activity, (FrameLayout) content.getChildAt(0));
            }
            return true;
        });
        menu.show();
    }

    /** The bottom stack, classic ribbon style: the four transform tools (View tab only) as ribbon buttons
     * above the plugin's four tabs as ribbon tabs. */
    private static View buildBottom(MainActivity activity) {
        LinearLayout stack = new LinearLayout(activity);
        stack.setOrientation(LinearLayout.VERTICAL);
        stack.setBackgroundColor(C_MAIN);

        LinearLayout tools = new LinearLayout(activity);
        tools.setOrientation(LinearLayout.HORIZONTAL);
        tools.setBackground(edgeLine(C_MAIN, true));
        tools.setPadding(dp(activity, 4), dp(activity, 3), dp(activity, 4), dp(activity, 3));
        for (int i = 0; i < TOOLS.length; i++) {
            final String tool = TOOLS[i];
            View cell = barCell(activity, tool, TOOL_LABELS[i], false, v -> {
                // Tools are a mode: tapping the active one again returns to camera navigation. From a
                // panel tab a tool brings back the 3D view it works in.
                // (One command: the command file holds a single line, and the plugin closes the panel.)
                if (!"view".equals(chromeTab)) {
                    chromeTab = "view";
                    if (tool.equals(chromeTool)) {
                        sendCommand(activity, "tab:view");
                        updateChrome(activity);
                        return;
                    }
                    chromeTool = tool;
                } else {
                    chromeTool = tool.equals(chromeTool) ? null : tool;
                }
                sendCommand(activity, "tool:" + (chromeTool == null ? "none" : chromeTool));
                updateChrome(activity);
                // The plugin's layout may not change when a tool changes, so its file observer may
                // never fire. Update touch routing now instead of leaving the previous tool mode active.
                applyCrop(activity);
            });
            chromeTools[i] = cell;
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, -1, 1);
            lp.setMargins(dp(activity, 2), 0, dp(activity, 2), 0);
            tools.addView(cell, lp);
        }
        chromeToolsRow = tools;
        stack.addView(tools, new LinearLayout.LayoutParams(-1, dp(activity, TOOLS_DP)));

        // Four columns as the tools' above (same padding and margins), so each tab sits under a tool's icon.
        LinearLayout tabs = new LinearLayout(activity);
        tabs.setOrientation(LinearLayout.HORIZONTAL);
        tabs.setBackgroundColor(C_TABBAR);
        tabs.setPadding(dp(activity, 4), 0, dp(activity, 4), 0);
        for (int i = 0; i < TABS.length; i++) {
            final String tab = TABS[i];
            if ("view".equals(tab)) continue;   // no VIEW button: the place's tab of the top strip is the 3D view
            View cell = barCell(activity, tab, TAB_LABELS[i], true, v -> {
                if (openPanels.contains(tab) && tab.equals(chromeTab)) {   // toggled off
                    closePanelTab(activity, tab);
                    return;
                }
                if (isPanelTab(tab)) openPanels.add(tab);
                selectTab(activity, tab);
            });
            chromeTabCells[i] = cell;
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, -1, 1);
            lp.setMargins(dp(activity, 2), 0, dp(activity, 2), 0);
            tabs.addView(cell, lp);
        }
        LinearLayout.LayoutParams insertLp = new LinearLayout.LayoutParams(0, -1, 1);   // at the right end
        insertLp.setMargins(dp(activity, 2), 0, dp(activity, 2), 0);
        tabs.addView(insertCell(activity), insertLp);
        stack.addView(tabs, new LinearLayout.LayoutParams(-1, dp(activity, TABS_DP)));
        return stack;
    }

    /** At the right end of the tabs: "+" opens Studio's Insert Object menu (as the 3D view's double tap does); new
     * objects go into the selected instance, as in Studio's Explorer. */
    private static View insertCell(MainActivity activity) {
        LinearLayout cell = new LinearLayout(activity);
        cell.setOrientation(LinearLayout.VERTICAL);
        cell.setGravity(Gravity.CENTER);
        cell.setClickable(true);
        cell.setContentDescription("Insert object");
        cell.setBackground(new RippleDrawable(ColorStateList.valueOf(RIPPLE), null, null));
        TextView plus = classicText(activity, "+", 26, C_TEXT);
        plus.setGravity(Gravity.CENTER);
        plus.setIncludeFontPadding(false);
        cell.addView(plus, new LinearLayout.LayoutParams(-2, dp(activity, 22)));   // as tall as the tabs' icons
        TextView label = classicText(activity, "INSERT", 12, C_TAB_TEXT);
        label.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
        lp.topMargin = dp(activity, 2);
        cell.addView(label, lp);
        // It opens over whichever tab is showing, so a child can be added to what Explorer has selected.
        cell.setOnClickListener(v -> sendCommand(activity, "insertobject"));
        return cell;
    }

    /** A ribbon button (32 px icon over its label) or, as a tab, a ribbon tab with its View-tab icon. */
    private static View barCell(MainActivity activity, String icon, String label, boolean isTab,
                                View.OnClickListener onClick) {
        LinearLayout cell = new LinearLayout(activity);
        cell.setOrientation(LinearLayout.VERTICAL);
        cell.setGravity(Gravity.CENTER);
        cell.setClickable(true);
        cell.setContentDescription(label);
        ImageView image = new ImageView(activity);
        image.setImageBitmap(studioIcon(activity, icon));
        image.setScaleType(ImageView.ScaleType.FIT_CENTER);
        int size = dp(activity, isTab ? 22 : 26);
        cell.addView(image, new LinearLayout.LayoutParams(size, size));
        TextView text = classicText(activity, isTab ? label.toUpperCase(java.util.Locale.ROOT) : label,
                isTab ? 12 : 13, isTab ? C_TAB_TEXT : C_TEXT);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
        lp.topMargin = dp(activity, 2);
        cell.addView(text, lp);
        cell.setTag(isTab);
        cell.setOnClickListener(onClick);
        return cell;
    }

    /** Classic icons for the bars, by the name of their 2021 Qt resource; recovered from the installed
     * Studio at its start (studio.sh install_classic). */
    private static final Map<String, String> CLASSIC = new HashMap<>();
    static {
        String ribbon = "RibbonBar/images/RibbonIcons/", small = "16x16/images/Studio 2.0 icons/16x16/";
        CLASSIC.put("select", ribbon + "Home/Drag.png");
        CLASSIC.put("move", ribbon + "Home/Translate.png");
        CLASSIC.put("scale", ribbon + "Home/Resize.png");
        CLASSIC.put("rotate", ribbon + "Home/Rotate.png");
        CLASSIC.put("view", ribbon + "Insert/Part.png");
        CLASSIC.put("explorer", ribbon + "View/Explorer.png");
        CLASSIC.put("properties", ribbon + "View/Properties.png");
        CLASSIC.put("output", ribbon + "View/Output.png");
        CLASSIC.put("new", ribbon + "Insert/Part.png");
        CLASSIC.put("undo", small + "undo_16_h.png");
        CLASSIC.put("redo", small + "redo_16_h.png");
        CLASSIC.put("play", small + "playsolo.png");
        CLASSIC.put("pause", ribbon + "Test/Pause.png");
        CLASSIC.put("stop", small + "stop_16.png");
        CLASSIC.put("more", small + "menu_arrow_down.png");
        CLASSIC.put("client", ribbon + "Test/gst_client.png");
        CLASSIC.put("server", ribbon + "Test/gst_server.png");
    }

    private static File[] studioVersions(Context ctx) {
        File versions = new File(Runtime.rootfs(ctx),
                "root/prefix/drive_c/users/user/AppData/Local/Roblox/Versions");
        File[] dirs = versions.listFiles(f -> f.isDirectory() && f.getName().startsWith("version-"));
        if (dirs == null) return new File[0];
        java.util.Arrays.sort(dirs, (a, b) -> Long.compare(b.lastModified(), a.lastModified()));
        return dirs;
    }

    /** The classic icons are recovered at Studio's start, which can come after the bars were built: until
     * then the bars use Studio's current icons and are rebuilt once (updateChrome) when they appear. */
    private static boolean classicIcons;

    private static boolean classicIconsReady(Context ctx) {
        return new File(Runtime.rootfs(ctx), "root/classic-icons/.stamp").isFile();
    }

    /** Use the classic icon when Studio still carries it, otherwise the installed Studio's own icon. */
    private static Bitmap studioIcon(Context ctx, String name) {
        if (studioIcons.containsKey(name))
            return studioIcons.get(name);
        Bitmap icon = null;
        String classic = CLASSIC.get(name);
        if (classic != null) {
            icon = BitmapFactory.decodeFile(new File(Runtime.rootfs(ctx), "root/classic-icons/" + classic).getPath());
            // Small 16 px pixel art stays crisp when enlarged.
            if (icon != null && icon.getWidth() <= 16)
                icon = Bitmap.createScaledBitmap(icon, icon.getWidth() * 3, icon.getHeight() * 3, false);
        }
        if (icon == null)
            icon = currentIcon(ctx, name);
        studioIcons.put(name, icon);
        return icon;
    }

    private static Bitmap currentIcon(Context ctx, String name) {
        String path;
        switch (name) {
            case "select": case "move": case "scale":
                path = "DraggerTools/Dark/Standard/" + Character.toUpperCase(name.charAt(0)) + name.substring(1); break;
            case "rotate": path = "InsertableObjects/Dark/Standard/Rotate"; break;
            case "view": path = "InsertableObjects/Dark/Standard/Part"; break;
            case "undo": case "redo":
                path = "Clipboard/Dark/Standard/" + Character.toUpperCase(name.charAt(0)) + name.substring(1); break;
            case "play": path = "Ribbon/Dark/Standard/RibbonPlaySmall"; break;
            case "pause": path = "Ribbon/Dark/Standard/RibbonPauseSmall"; break;
            case "stop": path = "Ribbon/Dark/Standard/RibbonStopActiveSmall"; break;
            case "client": path = "Ribbon/Dark/Standard/RibbonClientSmall"; break;
            case "server": path = "Ribbon/Dark/Standard/RibbonServerSmall"; break;
            case "more": path = "Ribbon/Dark/Standard/RibbonDropDownArrowDownSmall"; break;
            case "new": path = "Ribbon/Dark/Standard/RibbonAddNoBorderSmall"; break;
            default:
                path = "WidgetIcons/Dark/Standard/" + Character.toUpperCase(name.charAt(0)) + name.substring(1);
        }
        for (File dir : studioVersions(ctx)) {
            Bitmap icon = BitmapFactory.decodeFile(new File(dir, "content/studio_svg_textures/Shared/" + path + "@2x.png").getPath());
            if (icon != null) return icon;
        }
        Log.w(TAG, "Studio icon unavailable: " + name);
        return null;
    }

    private static ImageView studioButton(MainActivity activity, String icon, String label,
                                          View.OnClickListener onClick) {
        ImageView button = new ImageView(activity);
        button.setImageBitmap(studioIcon(activity, icon));
        button.setScaleType(ImageView.ScaleType.FIT_CENTER);
        button.setPadding(dp(activity, 7), dp(activity, 11), dp(activity, 7), dp(activity, 11));
        button.setLayoutParams(new LinearLayout.LayoutParams(dp(activity, 34), dp(activity, 40)));
        button.setContentDescription(label);
        button.setBackground(new RippleDrawable(ColorStateList.valueOf(RIPPLE), null, null));
        button.setOnClickListener(onClick);
        return button;
    }

    /** Shows what the bars can do now; like Studio's quick-access bar, unavailable icons stay, dimmed. */
    private static void refreshChrome(MainActivity activity) {
        if (chromeTitle == null)
            return;
        chromeTitle.setText(placeName != null ? placeName : "Roblox Studio");
        boolean test = playReady || playStarting;
        if (chromeScript != null) {
            // Scripts close from their tabs; the button stays for a plugin panel (or scripts without the strip).
            chromeScript.setVisibility(!test && ((scriptOpen && tabStrip == null) || (!scriptOpen && pluginPanel != null))
                    ? View.VISIBLE : View.GONE);
            chromeScript.setText(scriptOpen || pluginPanel == null ? "\u2715 SCRIPT"
                    : "\u2715 " + (pluginPanel.length() > 18 ? pluginPanel.substring(0, 17) + "\u2026" : pluginPanel).toUpperCase());
        }
        // A test hides the editor's tools; coming back must restore the editor as it was, not leave the
        // tools hidden until the Tools button is tapped again.
        if (chromeTesting && !test) {
            toolsShown = true;
            chromeTool = null;
            chromeTab = "view";
        }
        if (!chromeTesting && test) {
            chromeClient = true;   // a play test opens on its Client view
            playBarsShown = false;
            chromeTool = null;
            chromeTab = "view";
        }
        chromeTesting = test;
        chromeView.setVisibility(test ? View.VISIBLE : View.GONE);
        chromeView.setImageBitmap(studioIcon(activity, chromeClient ? "client" : "server"));
        chromeView.setContentDescription(chromeClient ? "Current: Client" : "Current: Server");
        chromeUndo.setAlpha(test ? C_DISABLED : 1f);
        chromeRedo.setAlpha(test ? C_DISABLED : 1f);
        chromeStop.setAlpha(test ? 1f : C_DISABLED);
        chromePlay.setImageBitmap(studioIcon(activity, test && !chromePaused ? "pause" : "play"));
        chromePlay.setContentDescription(test && !chromePaused ? "Pause" : test ? "Resume" : "Play");
        if (!test)
            chromePaused = false;
        boolean shown = test ? playBarsShown : toolsShown;
        chromeToggle.setTextColor(shown ? C_TAB_TEXT_SELECTED : C_TAB_TEXT);
        chromeToggle.setBackground(shown ? tabMarker(C_TAB_SELECTED, activity) : null);
        boolean bars = !test || playTabs();
        boolean view = bars && "view".equals(chromeTab);
        // Not over Explorer, Properties or a script: the tools are for the 3D view. Their room stays reserved
        // (the area fill.py fits Studio to does not change, which re-fitted the view and remade the panels):
        // the panel or script is drawn down over it instead (toolsBand).
        chromeToolsRow.setVisibility(bars && shown && !(edit() && contentNotView()) ? View.VISIBLE : View.GONE);
        for (int i = 0; i < TOOLS.length; i++)
            cellStyle((LinearLayout) chromeTools[i], view && TOOLS[i].equals(chromeTool), activity);
        for (int i = 0; i < TABS.length; i++)
            // (An open panel's button stays lit: it is a toggle.)
            if (chromeTabCells[i] != null)
                cellStyle((LinearLayout) chromeTabCells[i], bars && (TABS[i].equals(chromeTab) || openPanels.contains(TABS[i])), activity);
    }

    /** A selected ribbon tab: its own background with the blue line along the top. */
    private static android.graphics.drawable.Drawable tabMarker(int fill, Context ctx) {
        android.graphics.drawable.LayerDrawable d = new android.graphics.drawable.LayerDrawable(
                new android.graphics.drawable.Drawable[] {new android.graphics.drawable.ColorDrawable(C_TAB_TOPBAR),
                        new android.graphics.drawable.ColorDrawable(fill)});
        d.setLayerInset(1, 0, dp(ctx, 2), 0, 0);
        return d;
    }

    private static void cellStyle(LinearLayout cell, boolean on, MainActivity activity) {
        boolean isTab = Boolean.TRUE.equals(cell.getTag());
        TextView label = (TextView) cell.getChildAt(1);
        if (isTab) {
            label.setTextColor(on ? C_TAB_TEXT_SELECTED : C_TAB_TEXT);
            cell.setBackground(on ? tabMarker(C_TAB_SELECTED, activity) : null);
        } else {
            label.setTextColor(on ? C_BUTTON_TEXT : C_TEXT);
            cell.setBackground(on ? round(C_BUTTON_SELECTED, dp(activity, 2), C_BUTTON_BORDER, dp(activity, 1))
                    : new RippleDrawable(ColorStateList.valueOf(RIPPLE), null, null));
        }
    }



    /** A custom X screen size (mobile mode), or the view's own size (null). */
    private static void setResolution(Context ctx, String size) {
        SharedPreferences prefs = android.preference.PreferenceManager.getDefaultSharedPreferences(ctx);
        String mode = size != null ? "custom" : "native";
        if (mode.equals(prefs.getString("displayResolutionMode", "native"))
                && (size == null || size.equals(prefs.getString("displayResolutionCustom", ""))))
            return;
        SharedPreferences.Editor e = prefs.edit().putString("displayResolutionMode", mode);
        if (size != null)
            e.putString("displayResolutionCustom", size).putBoolean("adjustResolution", false);
        e.apply();
    }

    /** Desktop mode's orientation, landscape unless the user rotated it (remembered). */
    private static String desktopOrientation(Context ctx) {
        return ctx.getSharedPreferences("runtime", Context.MODE_PRIVATE).getString("desktopOrientation", "landscape");
    }

    /**
     * Desktop mode: rotate (a tall dialog's buttons can be out of reach in landscape) and Mobile.
     * Mobile mode: Desktop only; the touch layout leaves the top right corner free for it.
     */
    private static void addPill(MainActivity activity, FrameLayout root) {
        LinearLayout pill = new LinearLayout(activity);
        pill.setTag(PILL);
        pill.setAlpha(0.8f);
        if (signingIn) {
            // A plain text action like Android's own (a toolbar's), in the sign-in page's greys.
            TextView cancel = new TextView(activity);
            cancel.setText("Cancel");
            cancel.setTextColor(0xFFC4C4CA);
            cancel.setTextSize(15);
            cancel.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
            cancel.setLetterSpacing(0.02f);
            cancel.setPadding(dp(activity, 16), dp(activity, 10), dp(activity, 16), dp(activity, 10));
            GradientDrawable mask = new GradientDrawable();
            mask.setColor(0xffffffff);
            mask.setCornerRadius(dp(activity, 20));
            cancel.setBackground(new RippleDrawable(ColorStateList.valueOf(0x33ffffff), null, mask));
            cancel.setClickable(true);
            cancel.setOnClickListener(v -> leaveSignIn(activity));
            pill.setAlpha(1f);
            pill.addView(cancel);
            FrameLayout.LayoutParams at = new FrameLayout.LayoutParams(-2, -2, Gravity.TOP | Gravity.END);
            at.topMargin = dp(activity, 8);
            at.rightMargin = dp(activity, 8);
            root.addView(pill, at);
            pill.setElevation(1000f);
            pill.bringToFront();
            return;
        } else if (enabled) {
            pill.addView(button(activity, "Desktop", v -> {
                enabled = false;
                attach(activity, root);
            }));
        } else {
            Button rotate = button(activity, desktopOrientation(activity).equals("portrait") ? "Landscape" : "Portrait", null);
            rotate.setOnClickListener(v -> {
                String next = desktopOrientation(activity).equals("portrait") ? "landscape" : "portrait";
                activity.getSharedPreferences("runtime", Context.MODE_PRIVATE).edit()
                        .putString("desktopOrientation", next).apply();
                rotate.setText(next.equals("portrait") ? "Landscape" : "Portrait");
                applyMode(activity);    // Termux:X11 rotates the display; fill.py fits the existing window
            });
            pill.addView(rotate);
            pill.addView(button(activity, "Mobile", v -> {
                enabled = true;
                attach(activity, root);
            }));
        }
        root.addView(pill, new FrameLayout.LayoutParams(-2, -2, Gravity.TOP | Gravity.END));
        pill.setElevation(1000f);
        pill.bringToFront();
    }

    private static Button button(Context ctx, String label, View.OnClickListener onClick) {
        Button b = new Button(ctx);
        b.setAllCaps(false);
        b.setText(label);
        if (onClick != null)
            b.setOnClickListener(onClick);
        return b;
    }
}

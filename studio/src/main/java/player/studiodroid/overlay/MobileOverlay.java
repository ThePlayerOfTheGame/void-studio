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
    /** After the settle, the cover also stays while Studio is still loading plugins (fill.py "loading 1"): each runs on
     * its main thread, and an account's installed plugins froze the new view again and again as it appeared (POCO,
     * 2026-11-21: 26 plugins, 4.4 s, 1.4 s at once). At most PLUGINS_WAIT after the settle. */
    private static long pluginsWaitSince;
    private static final long PLUGINS_WAIT = 15_000;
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
     * panel; toolSize the windows' size (fill.py's "toolsize" line; none before fill.py has laid the strip out). */
    /** The app's own script editor over Studio's (and its "App editor" switch). Off for now: it got in the way;
     * scripts are Studio's editor in its window. */
    static final boolean APP_SCRIPT_EDITOR = false;
    private static volatile int[] toolCrop, toolSize;
    private static String lastPanelCropNote;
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
    /** "tool show" asks left for the wanted panel: it goes unanswered at times in a play test (Studio answers the
     * DLL slowly then, and switching to the Server view clicks Studio's menu through it), and was never asked again. */
    private static int toolRetries;
    /** Each panel's rectangle as studiomenu.dll last reported it, by "name W H X SLOT": the panels do not move, so
     * a tab shows one at once and the DLL only confirms it. */
    private static final java.util.Map<String, int[]> toolRects = new java.util.concurrent.ConcurrentHashMap<>();
    /** Panel keys whose place has been asked again after their first answer (syncToolWindow's recheck). */
    private static final java.util.Set<String> toolRechecked = java.util.concurrent.ConcurrentHashMap.newKeySet();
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

    /** Studio's dialog as a desktop shows it, Wine's title bar and frame included (studiomenu.dll's "rect", the
     *  dialog already made larger through Qt by "dialogscale"), kept inside its crop (on the X screen); else the
     *  crop (which has a margin of the screen around it). */
    private static int[] dialogClient(String json, int[] crop) {
        if (json != null) {
            try {
                org.json.JSONObject info = dialogJson(json);
                org.json.JSONArray c = info.optJSONArray("rect");
                if (c != null && c.length() == 4 && c.getInt(2) > 40 && c.getInt(3) > 30) {
                    int x0 = Math.max(crop[0], c.getInt(0)), y0 = Math.max(crop[1], c.getInt(1));
                    int x1 = Math.min(crop[0] + crop[2], c.getInt(0) + c.getInt(2));
                    int y1 = Math.min(crop[1] + crop[3], c.getInt(1) + c.getInt(3));
                    if (x1 - x0 > 40 && y1 - y0 > 30) return new int[] {x0, y0, x1 - x0, y1 - y0};
                }
            } catch (org.json.JSONException ignored) {
            }
        }
        return crop;
    }

    /** Studio Settings, a tab of the app's own: in front and read (studiomenu.dll marks its read "settings"), in front
     * while it is laid out for the phone (fill.py "dialogread settings": the tab shown empty), or open behind another
     * tab (fill.py "settings away": its window moved off the screen; studiomenu.dll made it modeless). */
    private static volatile boolean settingsShown, settingsWaiting, settingsAway;
    /** Which window the tab holds: another File menu window by its item's name (Beta Features), "studio" (Studio Settings) or "assistant" (the Assistant's own Settings,
     * from its "..." menu: API keys, MCP servers, skills); studiomenu.dll's "tab". Kept while it is behind another tab. */
    private static volatile String settingsKind;
    /** Its tab or another one just tapped: in front (true) or not, kept over fill.py's reports until it catches up. */
    private static Boolean settingsWant;
    private static long settingsWantUntil;
    /** Its tab's x tapped: until then it is gone from the strip, whatever fill.py still reports (Wine leaves the closed
     * dialog's window on the X screen for a moment, and it was shown, unpainted). */
    private static long settingsClosingUntil;
    /** Another tab tapped while Settings is in front: commands sent meanwhile go as "settings away|COMMAND". */
    private static volatile boolean settingsLeaving, settingsLeaveSent;
    /** How long a tap on the settings tab (front, away, close) outweighs fill.py's reports. They clear early once
     * fill.py has caught up; 3 s ran out while Studio was busy, and the tab snapped back or a closed dialog returned. */
    private static final long SETTINGS_MASK_MS = 6000;

    private static boolean settingsFront() {
        return settingsShown || settingsWaiting;
    }

    private static boolean settingsOpen() {
        return settingsFront() || settingsAway;
    }

    /** The last dialog read parsed: applyCrop asks four helpers about the same line, each parse a few hundred
     *  objects. Only read from, never changed. */
    private static String parsedDialog;
    private static org.json.JSONObject parsedDialogJson;

    private static synchronized org.json.JSONObject dialogJson(String json) throws org.json.JSONException {
        if (!json.equals(parsedDialog)) {
            parsedDialogJson = new org.json.JSONObject(json);
            parsedDialog = json;
        }
        return parsedDialogJson;
    }

    private static boolean isSettings(String json) {
        try {
            return json != null && dialogJson(json).optBoolean("settings");
        } catch (org.json.JSONException e) {
            return false;
        }
    }

    /** The client area of a dialog's read (no title bar: Wine's own), or null. */
    private static int tabRoomWidth(String json) {
        try {
            return json == null ? 0 : dialogJson(json).optInt("room_w");
        } catch (org.json.JSONException e) {
            return 0;
        }
    }

    private static int[] dialogInner(String json) {
        try {
            org.json.JSONArray c = json == null ? null : dialogJson(json).optJSONArray("client");
            return c != null && c.length() == 4 && c.getInt(2) > 40 && c.getInt(3) > 40
                    ? new int[] {c.getInt(0), c.getInt(1), c.getInt(2), c.getInt(3)} : null;
        } catch (org.json.JSONException e) {
            return null;
        }
    }
    /** Where Android's keyboard begins, in the LorieView's coordinates (its bottom when there is none). */
    private static int imeVisibleBottom(MainActivity activity, LorieView view) {
        int ime = 0;
        android.view.WindowInsets insets = view.getRootWindowInsets();
        if (insets != null && android.os.Build.VERSION.SDK_INT >= 30)
            ime = insets.getInsets(android.view.WindowInsets.Type.ime()).bottom;
        if (ime <= 0) ime = activity.getImeHeight();
        if (ime <= 0) return Integer.MAX_VALUE;
        int[] at = new int[2];
        view.getLocationInWindow(at);
        return view.getRootView().getHeight() - ime - at[1];
    }

    /** A Studio dialog's corners, drawn as a card over the place (its frame is Wine's, dark: studiomenu.dll "frame"). */
    private static final int DIALOG_RADIUS_DP = 10;

    private static final int EDGE_TRIM = 2;
    private static long layoutSettlingUntil;

    /** A new place must not reuse the previous place's crop/readiness. */
    public static void beginPlace() {
        AssistantSettingsNavigation.hide();
        lastViewportCrop = null;
        layoutSettlingUntil = 0;
        uiReady = playReady = playStarting = false;
        // A new Studio session has none of the last place's panels open: the strip kept the old ones (the Assistant
        // tab lit over the new place's 3D view) until they were closed by hand.
        chromeTab = "view";
        openPanels.clear();
        scriptTabsText = null;
        settingsWant = null;
        settingsShown = settingsWaiting = settingsAway = false;
        settingsKind = null;
        settingsClosingUntil = 0;
        settingsLeaving = false;
        tabTapped = null;
        toolRects.clear();   // the last session's panel places: an empty part of the strip until the new panel is up
        toolRechecked.clear();
    }

    /** The place's icon and creator, for the loading cover's art (from the place picker). */
    public static volatile String openingIcon, openingCreator;
    /** The place's name for the top bar; it stays after the place has opened. */
    public static volatile String placeName;

    /** The native top bar (play controls, Client/Server) and bottom bar (the four transform tools). */
    private static final int TOP_DP = 40, TOOLS_DP = 56, TABS_DP = 56, STRIP_DP = 34;
    /** Studio's open script tabs (fill.py's "tabs" line, from the touch plugin) and the strip showing them with
     * the place's own tab first, like Studio's document tabs; only while a script is open in a tab. */
    private static String scriptTabsText, tabStripKey;
    private static android.widget.HorizontalScrollView tabStrip;
    private static final String[] TOOLS = {"select", "move", "scale", "rotate", "box"};
    private static final String[] TOOL_GLYPHS = {"\u2196", "\u2725", "\u2922", "\u21bb", "\u2b1a"};
    private static final String[] TOOL_LABELS = {"Select", "Move", "Scale", "Rotate", "Box Select"};
    /** The plugin's tabs: View is the 3D view itself, the others open panels over it. (Studio's Assistant is a panel
     * tab too, isPanelTab, but its button is the Home ribbon's AI.) */
    private static final String[] TABS = {"view", "explorer", "properties", "output"};
    private static final String[] TAB_LABELS = {"View", "Explorer", "Properties", "Output"};
    private static String chromeTab = "view";
    private static int lastToolsInset = -1;
    private static View chromePluginsRibbon, chromeZoom;
    /** Explorer, Properties and Output as tabs of the top strip, in the order opened: their buttons open one (and
     * select it), and close it again when it is the one shown; so do the tabs' close buttons. */
    private static final java.util.LinkedHashSet<String> openPanels = new java.util.LinkedHashSet<>();
    private static final View[] chromeTabCells = new View[TABS.length];
    /** Two tabs in the same row as File, the place title and quick actions. Both use the same inline ribbon;
     * tapping the selected tab folds its buttons away and gives that space back to the view. */
    private static final String[] RIBBON_TABS = {"home", "plugins"};
    private static final TextView[] ribbonTabViews = new TextView[RIBBON_TABS.length];
    private static String ribbonTab = "home", ribbonBuilt;
    /** The Home ribbon's Tools button (a wrench) opens Select, Move, Scale and Rotate in a row above the bottom
     * tabs: shown, its room is reserved at the picture's bottom (LorieView's extra bottom inset). */
    private static boolean bottomToolsShown = true;   // always: the four tools stay at the bottom
    /** The place's name and the selection, in a bar under the ribbon (the 3D view has no label over it). */
    private static final int NAME_DP = 28;
    private static TextView chromeNameText;
    /** fill.py's "people" line: Team Create's people, "ID NAME;ID NAME" (null outside Team Create). */
    private static String peopleLine;
    /** The place is on Roblox (the touch plugin's "published"): Studio's Comments need that. */
    private static boolean placePublished;
    private static View chromeNameBar, chromeFold;
    /** Snap to grid, from the touch plugin (Studio's DraggerService): the Snap button shows it, and while snapMode
     * the ribbon's buttons give way to its two steppers ("snap" lines of fill.py's report, "act:snap" commands). */
    private static boolean snapMode, snapMoveOn = true, snapRotOn = true;
    private static String snapMove = "1", snapRot = "45", selName;
    private static LinearLayout chromeSnapRow;
    private static final TextView[] snapValues = new TextView[2];
    private static View chromeToolsRow;
    private static final View[] bottomToolCells = new View[TOOLS.length];
    private static int lastBottomInset = -1;
    private static android.widget.HorizontalScrollView chromeRibbon;
    /** The top row's Select, Move, Scale and Rotate (one row of chrome: the tools live in the title bar). */
    private static final View[] topToolCells = new View[TOOLS.length];
    private static View chromeInsert;
    private static final String MORE_SHEET = "studio-droid-more-sheet";
    /** The ribbon's cells that show a state (a tool held, a panel open, Play): the cell and what it stands for. */
    private static final java.util.ArrayList<Object[]> ribbonCells = new java.util.ArrayList<>();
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
    /** The way the bottom bars were last laid out: on its side (true) or upright; null before the first turn. */
    private static Boolean lastWideBars;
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
    private static String chromeTool;
    /** The ribbon (the chosen tab's buttons) is shown; hidden, the camera gets the whole space to pan and zoom. */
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
    /** The crop and input reports as last read; read again only after cropWatch sees them change (applyCrop runs
     *  for many other reasons, and read both files on the UI thread every time). */
    private static volatile boolean cropStale = true, inputStale = true;
    private static String cropText, inputText;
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
        startStudioWatch(activity, false);
    }

    /** UNTIL_EXIT: keep watching in mobile mode too (File > Close: go to the picker once Studio has exited). Else
     *  the watch ends once a mobile-mode place has loaded, whose crop and cover report a dead Studio themselves. */
    private static void startStudioWatch(MainActivity activity, boolean untilExit) {
        stopStudioWatch();
        if (signingIn)
            return;
        studioWatch = () -> {
            if (activity.isFinishing() || activity.isDestroyed() || signingIn)
                return;
            if (!untilExit && enabled && opening == null && uiReady) {
                studioWatch = null;
                return;
            }
            if (!RuntimeService.studioRunning() && !RuntimeService.placePending() && !RuntimeService.studioStarting()) {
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
        // The keyboard up or down: a panel's picture is fitted above it (applyCrop, imeVisibleBottom).
        MainActivity.imeHeightHook = height -> {
            MainActivity a = MainActivity.getFocusedOrAnyInstance();
            if (a != null && enabled) applyCrop(a);
        };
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
                handler.post(MobileOverlay::rotated);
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
        BatteryFrameCap.start(activity);   // Studio capped at 30 fps below 45% battery (Settings > Performance)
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
            cropStale = inputStale = true;
            cropWatch = new FileObserver(tmp.getPath(), FileObserver.CLOSE_WRITE | FileObserver.MOVED_TO
                    | FileObserver.DELETE | FileObserver.MOVED_FROM) {
                @Override
                public void onEvent(int event, String path) {
                    if (CROP.equals(path)) cropStale = true;
                    else if (INPUT_FILE.equals(path)) inputStale = true;
                    if ((event & (FileObserver.DELETE | FileObserver.MOVED_FROM)) != 0)
                        return;   // (only marks it: gone is read as gone next time)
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
        } else if ("inserted".equals(action) || "inserting".equals(action)) {
            // The Toolbox or Asset Manager put something into the place: show it, with the plugin's notice.
            if ("toolbox".equals(chromeTab) || "assets".equals(chromeTab)) selectTab(activity, "view");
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
            startStudioWatch(activity, true);
        } else if ("openfile".equals(action) || "autosaves".equals(action) || "import".equals(action)
                || "importmodel".equals(action)) {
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
                if (!cached.exists()) {
                    if (Runtime.offlineMode(activity))
                        return;
                    download(big, cached);
                }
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
            boolean asking;
            @Override public void run() {
                if (!scriptOpen || activity.isFinishing()) return;
                // Not in desktop mode, not while Studio rests (it can't relayout without a touch, and each ask
                // wakes it), and one ask at a time (two can take 7 s when Studio is slow to answer).
                if (!enabled || asking || StudioIdle.resting()) {
                    handler.postDelayed(this, 2000);
                    return;
                }
                asking = true;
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
                        asking = false;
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

    /** The EXPLORER or PROPERTIES tab's window shown, or none (another tab, a script, a plugin panel). In a play test
     * they are Studio's panels of the side on screen (the Client's or the Server's DataModel). The
     * panels live in a strip of the X screen right of Studio's window (fill.py SIDE), each in a place of its own,
     * so nothing is ever under one: a tab only changes the crop, and the panels stay where they are. */
    private static void syncToolWindow(MainActivity activity) {
        int[] size = toolSize;
        String want = size == null || (playStarting && !playReady) || pluginPanel != null
                || !isPanelTab(chromeTab) ? null
                : panelName(chromeTab);
        String key = want == null ? null : want + " " + size[0] + " " + size[1] + " " + size[2] + " " + (size.length > 4 ? size[4] : 0);
        if (java.util.Objects.equals(key, toolWanted))
            return;
        if (!java.util.Objects.equals(key, toolWanted == null ? null : toolWanted.replaceFirst("^retry ", "")))
            toolRetries = 4;
        toolWanted = key;
        if (want == null) {
            if (toolCrop != null) {
                toolCrop = null;
                applyCrop(activity);
            }
            return;
        }
        // Its place in the strip's grid (fill.py strip_place).
        int place = panelPlace(chromeTab), rows = size.length > 5 ? size[5] : 1;
        int x = size[2] + place / rows * size[3], y = 4 + place % rows * (size.length > 4 ? size[4] : 0);
        int[] known = toolRects.get(key);
        if (known != null && !java.util.Arrays.equals(known, toolCrop)) {
            toolCrop = known;
            applyCrop(activity);
        } else if (known == null && toolCrop != null && !want.equals(toolShown)) {
            // Another panel, not known up yet: what is behind the tab (the place) until it is, not the last panel's
            // picture. (The same panel at a new size, the ribbon folded or opened, stays up while it is resized.)
            toolCrop = null;
            applyCrop(activity);
        }
        TOOL_WINDOWS.execute(() -> {
            int[] next = null;
            // (Where it already is: made there by fill.py. This only checks it is up, and puts it back if not.)
            org.json.JSONObject r = PluginMenus.ask("tool show " + x + " " + y + " " + size[0] + " " + size[1] + " " + want);
            org.json.JSONArray rect = r != null && r.optBoolean("ok") ? r.optJSONArray("rect") : null;
            if (rect != null && rect.length() == 4 && rect.optInt(2) > 100 && rect.optInt(3) > 100)
                next = new int[] {rect.optInt(0), rect.optInt(1), rect.optInt(2), rect.optInt(3)};
            toolShown = next != null ? want : null;
            if (next != null) toolRects.put(key, next); else toolRects.remove(key);
            final int[] crop = next;
            handler.post(() -> {
                if (!java.util.Objects.equals(key, toolWanted)) return;   // another tab since
                // Placed again a moment later: shown first as the tab strip was still being laid out, it stayed
                // where that put it (the panel high, a black band under it) until another tab was chosen.
                if (crop != null) handler.postDelayed(() -> {
                    if (java.util.Objects.equals(key, toolWanted)) applyCrop(activity);
                }, 300);
                // And its place asked once more a moment later: a panel Studio has just made is put in the strip by
                // fill.py's park right after the first answer (11 px higher on the POCO F1), and the crop kept the
                // old rectangle, a black band under the panel until another tab was chosen.
                if (crop != null && toolRechecked.add(key)) handler.postDelayed(() -> {
                    if (java.util.Objects.equals(key, toolWanted)) {
                        toolWanted = "recheck " + key;
                        syncToolWindow(activity);
                    }
                }, 1500);
                if (crop == null && toolRetries > 0) {
                    // Asked again a second later (only while this panel is still the one wanted).
                    toolRetries--;
                    // Not up at all: opened again first. Studio can have closed it meanwhile (fill.py closes these
                    // panels once as a place opens when Studio brought them back from its saved layout; tapped just
                    // before that, the button found it open and left it, and the tab stayed black).
                    reopenStudioPanel(chromeTab);
                    toolWanted = "retry " + key;
                    handler.postDelayed(() -> {
                        if (("retry " + key).equals(toolWanted)) syncToolWindow(activity);
                    }, 1000);
                }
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
                // A resting Studio moves nothing (the drag that would wakes it first); desktop mode has no crop.
                if (!enabled || StudioIdle.resting()) {
                    handler.postDelayed(this, 700);
                    return;
                }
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
            // If offline mode's synthetic userid (999999999) is currently active in user.reg, check the
            // real account saved in offline-cred.json so switching back online preserves sign-in state.
            if ("999999999".equals(id)) {
                try {
                    File marker = new File(Runtime.rootfs(ctx), "root/.studio-droid-offline-cache/offline-cred.json");
                    if (!marker.isFile()) return false;
                    long prev = new org.json.JSONObject(new String(Files.readAllBytes(marker.toPath())))
                            .optLong("previousActiveUid", 0);
                    if (prev <= 0 || prev == 999999999L) return false;
                    id = String.valueOf(prev);
                } catch (Exception ignored) {
                    return false;
                }
            }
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
        // Last, the height Explorer and Properties are shown in (phone pixels): the area with the ribbon open, the
        // tools' row's room added and the tab strip over its top taken off, whether the ribbon is folded now or
        // not, so the panels keep one shape. Made for the folded area instead (fill.py before 2026-11-14), they were
        // ~17% too tall for this room and shown that much narrower, a black strip down the right.
        int panelRoom = area.height() + Math.max(0, lastToolsInset) - dp(activity, TOOLS_DP)
                + (bottomToolsShown ? dp(activity, TOOLS_DP) : 0) - dp(activity, STRIP_DP);
        String mode = enabled ? "mobile " + Runtime.mobilePixels(activity, area.width()) + " "
                + Runtime.mobilePixels(activity, area.height()) + " " + area.width() + " " + area.height()
                + " " + (lastBottomInset > 0 ? lastBottomInset : 0) + " " + (tabStrip != null ? STRIP_DP : 0)
                + " " + Math.max(0, lastToolsInset) + " " + Math.max(1, panelRoom)
                // And the ribbon's height (phone pixels): with it folded the panels' room is that much taller, and
                // fill.py makes their windows taller by as much, their width kept (a black band under them otherwise).
                + " " + dp(activity, TOOLS_DP) : "desktop";
        recordMode(activity, mode);
    }

    /** fill.py's report: "screen W H" (the X screen size it needs) and "crop X Y W H" or "crop off". */
    /** The script editor switched between the app's and Studio's. */
    static void refreshEditor(MainActivity activity) {
        applyCrop(activity);
    }

    private static void applyCrop(MainActivity activity) {
        if (!enabled) {
            AssistantSettingsNavigation.hide();
            return;
        }
        String text;
        try {
            if (cropStale || cropText == null || cropWatch == null) {
                cropStale = false;   // (before the read: a write during it marks it stale again)
                cropText = null;
                cropText = new String(Files.readAllBytes(new File(XServerService.tmpDir(activity), CROP).toPath()));
            }
            text = cropText;
        } catch (IOException e) {
            cropStale = true;
            return;
        }
        int[] crop = null;
        String screen = null;
        boolean dialog = false, home = false, stopped = false;
        int[] dialogCrop = null, signinCard = null;
        boolean signedIn = false, signedOut = false, script = false, menuJob = false;
        java.util.List<int[]> popups = new java.util.ArrayList<>();
        int[] behind = null;   // the place's 3D view under a dialog (fill.py "behind"), for its dimmed backdrop
        String panel = null;
        String dialogInfo = null, sel = null, snapLine = null, people = null;
        boolean published = false, pluginsLoading = false;
        String tabs = null;
        int[] tool = null;
        boolean settingsReading = false, settingsBehind = false;
        for (String line : text.split("\n")) {
            if (line.startsWith("dialogread settings")) {   // a settings window being laid out for the phone (fill.py):
                settingsReading = true;                      // "dialogread settings studio|assistant" names which
                String kind = line.substring(19).trim();
                if (!kind.isEmpty()) settingsKind = kind;
                continue;
            }
            if (line.startsWith("assistnav ")) {   // the Assistant Settings' selected section (fill.py, off the X screen)
                try {
                    final int row = Integer.parseInt(line.substring(10).trim());
                    activity.runOnUiThread(() -> AssistantSettingsNavigation.select(row));
                } catch (NumberFormatException ignored) {
                }
                continue;
            }
            if (line.startsWith("settings away")) {   // its window open, behind another tab (fill.py), and which it is
                settingsBehind = true;
                String kind = line.substring(13).trim();
                if (!kind.isEmpty()) settingsKind = kind;
                continue;
            }
            if (line.startsWith("dialog {")) {   // the dialog read through UI Automation (fill.py)
                dialogInfo = line.substring(7);
                continue;
            }
            if (line.startsWith("sel ")) {   // the selection's name (the touch plugin, through fill.py)
                sel = line.substring(4).trim();
                continue;
            }
            if (line.startsWith("snap ")) {
                snapLine = line.substring(5).trim();
                continue;
            }
            if (line.equals("loading 1")) {   // Studio is loading plugins (fill.py PLUGIN_LOAD)
                pluginsLoading = true;
                continue;
            }
            if (line.equals("published")) {   // the place is on Roblox (PlaceId set): Studio's Comments work in it
                published = true;
                continue;
            }
            if (line.startsWith("people ")) {   // Team Create's people (the touch plugin, through fill.py)
                people = line.substring(7).trim();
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
                    // toolsize W H X SLOT [ROW ROWS]: the panels' size, their strip, each one's width there and the
                    // strip's rows (fill.py strip_place: columns of ROWS, filled top to bottom; one row without them).
                    if (t.length == 5 || t.length == 7)
                        tool = new int[] {Integer.parseInt(t[1]), Integer.parseInt(t[2]), Integer.parseInt(t[3]),
                                Integer.parseInt(t[4]), t.length == 7 ? Integer.parseInt(t[5]) : 0,
                                t.length == 7 ? Math.max(1, Integer.parseInt(t[6])) : 1};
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
                else if (f[0].equals("behind") && f.length == 5)
                    behind = new int[] {Integer.parseInt(f[1]), Integer.parseInt(f[2]), Integer.parseInt(f[3]), Integer.parseInt(f[4])};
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
        if (signedOut && enabled && !signingIn && !Runtime.offlineMode(activity)) {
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
        // Studio's dialogs are shown as they are, zoomed (no sheet of the app's own): no wait for them to be read.
        // Studio Settings is the exception: a tab of its own, shown empty until it is laid out for the phone.
        boolean settingsRead = dialogCrop != null && isSettings(dialogInfo);
        if (settingsRead) {
            try {
                settingsKind = dialogJson(dialogInfo).optString("tab", "studio");
            } catch (org.json.JSONException ignored) {
            }
        }
        // (Also before the dialog is up: the File menu asked for it, and it opened over the place for a moment.)
        boolean waiting = !settingsRead && settingsReading;
        if (waiting) dialog = true;
        if (settingsWant != null) {
            // A tab just tapped: fill.py's reports from before it took the command are not shown (Settings came back
            // for a moment after another tab was tapped).
            boolean caught = settingsWant ? !settingsBehind : !(settingsRead || waiting);
            if (caught || android.os.SystemClock.uptimeMillis() > settingsWantUntil) {
                settingsWant = null;
            } else if (settingsWant) {
                settingsBehind = false;
                waiting = dialog = true;
            } else {
                settingsRead = waiting = dialog = false;
                settingsBehind = true;
                dialogCrop = null;
                dialogInfo = null;
            }
        }
        if (android.os.SystemClock.uptimeMillis() < settingsClosingUntil) {
            // Closed with its tab's x: the window Wine leaves on the X screen for a moment is not shown (any dialog then:
            // a read of it as it hides is not "settings"); one that stays up comes back after.
            if (!settingsRead && !waiting && !settingsBehind && dialogCrop == null) settingsClosingUntil = 0;
            settingsRead = waiting = dialog = settingsBehind = false;
            dialogCrop = null;
            dialogInfo = null;
        }
        if (!settingsRead && !waiting && !settingsBehind) settingsKind = null;   // (kept while its tab is coming back)
        boolean wasFront = settingsFront();
        settingsShown = settingsRead;
        settingsWaiting = waiting;
        settingsAway = settingsBehind;
        if (wasFront != settingsFront()) updateChrome(activity);   // (the tools' row hides for it)
        // A Toolbox or Asset Manager insert asks first ("includes scripts", "put this tool into the StarterPack?"):
        // its tab covered the dialog, and the insert waited on it unseen. The place is shown, with the dialog.
        if (dialog && !settingsRead && !waiting && ("toolbox".equals(chromeTab) || "assets".equals(chromeTab)))
            selectTab(activity, "view");
        scriptTabsText = tabs;
        takePluginState(sel, snapLine);
        takePeople(activity, people, published);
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
            refreshChrome(activity);
            watchPluginPanel(activity);
            PluginMenus.refreshToggles(activity);   // its button lit while it is open (closed with the app's x too)
        }
        if (signingIn || !settingsShown || settingsWaiting || !"assistant".equals(settingsKind) || dialogCrop == null)
            AssistantSettingsNavigation.hide();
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
        // A panel's tab whose panel Studio is still making: Studio's loading mark in its place, not the place or black.
        showPanelLoading(activity, view, isPanelTab(chromeTab) && toolCrop == null && dialogCrop == null
                && !settingsWaiting && enabled && !signingIn);
        if (panelWindow != null) {
            // A popup of the panel's (Explorer's Insert Object list) opens beside it, outside its window: Explorer
            // asks for it left of its "+" (a desktop's Explorer sits at the screen's right edge), and Studio keeps it
            // there (moved, it was put back at once). While it is up the app shows a panel-sized part of the screen
            // centred on it instead: the list in the middle of the phone, as large as the panel's text.
            for (int[] p : popups) {
                // Only a list beside the panel. Explorer's drag picture (the dragged object's name, a small window
                // that follows the finger) is a popup too: followed, the whole panel slid about under the finger
                // during a drag. So is a tooltip. Small ones, and ones inside the panel, are left where they are.
                boolean inside = p[0] >= panelWindow[0] - 8 && p[0] + p[2] <= panelWindow[0] + panelWindow[2] + 8;
                if (p[3] < 80) continue;
                if (inside) {
                    // A list the panel opens over itself that runs past its bottom (the Assistant's tools list,
                    // opened from its input box at the bottom): the part shown grows down to take it in, or it was
                    // cut off under the app's bottom bars.
                    int bottom = p[1] + p[3], top = Math.min(panelWindow[1], p[1]);
                    if (bottom > panelWindow[1] + panelWindow[3] || p[1] < panelWindow[1])
                        panelWindow = new int[] {panelWindow[0], top, panelWindow[2],
                                Math.max(panelWindow[1] + panelWindow[3], bottom) - top};
                    continue;
                }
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
        if (dialogRegion) {   // Studio's dialog was drawn over the place: back to the one plain picture
            dialogRegion = false;
            view.setRegions(null);
            view.setRegionCornerRadius(0);
            view.setDim(255);
            DialogTaps.hide();
        }
        if (settingsWaiting) {
            // Studio Settings' tab, empty while fill.py lays the dialog out for the phone (Studio's desktop dialog and
            // its relayout are not shown), as Explorer's and Properties' tabs only show their panel ready.
            view.setClearColor(NAV & 0xffffff);
            view.setCrop(0, 0, 1, 1, new Rect(0, 0, 1, 1));
        } else if (panelWindow != null && dialogCrop == null) {
            // Studio's Explorer or Properties, made the shape of the whole space: as wide as it, below the script
            // tab strip when there is one (which takes the panel's bottom edge, not a smaller panel with bars).
            Rect area = new Rect(view.getAvailableRect());
            area.bottom += toolsBand(activity);
            int strip = tabStrip != null ? dp(activity, STRIP_DP) : 0;
            // Made for the area with the ribbon folded (the panels keep one size, fill.py content_target): with the
            // ribbon open it is that much taller than the room, so it is drawn a little narrower to show whole (its
            // last rows were out of reach under the bars). A few pixels' difference is still cut, as before.
            // Right under the tab strip where it really is: worked out from the area's top, the picture sat 26 px
            // too high with the ribbon open (POCO F1, 2026-11-21: the Toolbox's top row under the strip and a black
            // bar between the panel and the bottom bar).
            int under = belowStrip(view, area.top + strip);
            strip = Math.max(0, under - area.top);
            float k = area.width() / (float) panelWindow[2];
            float fit = (area.height() - strip) / (float) Math.max(1, panelWindow[3]);
            if (fit < k * 0.97f) k = fit;
            int w = Math.min(area.width(), Math.round(panelWindow[2] * k));
            int h = Math.min(area.height() - strip, Math.round(panelWindow[3] * k));
            String cropNote = java.util.Arrays.toString(panelWindow) + " area " + area + " strip " + strip + " h " + h;
            if (!cropNote.equals(lastPanelCropNote)) {   // (for a panel cut off at the top or bottom: what was asked)
                lastPanelCropNote = cropNote;
                Log.i(TAG, "panel crop " + cropNote + " k " + k);
            }
            // Android's keyboard up (a text field in the panel tapped, TextFieldKeyboard): the panel's bottom part,
            // at the same size, ending just above it, as a chat app scrolls up, so the field typed in stays in
            // sight. Its top goes under the bars meanwhile.
            int cut = Math.max(0, area.top + strip + h - imeVisibleBottom(activity, view));
            cut = Math.min(cut, Math.max(0, h - dp(activity, 48)));
            view.setCrop(panelWindow[0], panelWindow[1] + Math.round(cut / k), panelWindow[2], Math.round((h - cut) / k),
                    new Rect(area.left, area.top + strip, area.left + w, area.top + strip + h - cut));
        } else if (editor != null && dialogCrop == null && !playReady) {
            // The script editor, whole and as wide as the screen (text is never trimmed off the sides like the
            // 3D view's edges); what is left below it stays empty.
            // Below the tab strip, which lies over the top of the picture.
            Rect area = new Rect(view.getAvailableRect());
            area.bottom += toolsBand(activity);
            int strip = tabStrip != null ? dp(activity, STRIP_DP) : 0;
            strip = Math.max(0, belowStrip(view, area.top + strip) - area.top);
            float k = area.width() / (float) editor[2];
            int h = Math.min(area.height() - strip, Math.round(editor[3] * k));
            int srcH = Math.round(h / k);
            view.setCrop(editor[0], editor[1], editor[2], srcH,
                    new Rect(area.left, area.top + strip, area.right, area.top + strip + h));
        } else if (dialogCrop != null && dialogCrop[2] > 0 && dialogCrop[3] > 0) {
            // Studio's own dialog, drawn over the place it belongs to instead of on
            // black bars: the whole window as Studio drew it (made larger through Qt first), as wide as the
            // phone allows. Its taps are DialogTaps' (through StudioInput), mapped through the same rectangle.
            Rect area = view.getAvailableRect();
            // Below the document tabs when they are up (they lie over the top of the picture): a large dialog's title
            // and search field were under them.
            Rect room = new Rect(area);
            if (tabStrip != null) room.top += dp(activity, STRIP_DP);
            if (settingsShown) room.bottom += toolsBand(activity);   // (the tools' row is hidden for it)
            // The whole window, as Wine draws it: its title bar is Wine's own, made dark and flat in Studio's colours
            // with the caption in Builder Sans (studiomenu.dll "frame", sent by fill.py), not Windows 95's.
            // Studio Settings is a tab of its own instead (its tab in the strip, its x the Close button): no title bar,
            // no card, as wide as the screen from under the tabs, like Explorer and Properties.
            boolean tab = settingsShown;
            int[] inner = tab ? dialogInner(dialogInfo) : null;
            int[] src = inner != null ? inner : dialogClient(dialogInfo, dialogCrop);
            if (tab && "assistant".equals(settingsKind))
                src = AssistantSettingsNavigation.show(activity, root, view, src, room);
            int m = tab ? 0 : dp(activity, 12);
            // The place behind it, as bright as ever (the user asked for no dimming, 2026-11-14): the view as last
            // shown, or (a dialog as the place opens, Auto Recovery) where fill.py finds the 3D view. Black only
            // when there is neither.
            int[] back = tab ? null : lastViewportCrop != null && opening == null ? lastViewportCrop : behind;
            // Not when the dialog itself lies over most of that view on the X screen (Studio Settings, made the
            // phone's shape): the backdrop was the same dialog again, larger and offset, around the card.
            if (back != null && overlap(src, back) > 0.1f * back[2] * back[3]) back = null;
            // Lying over a corner or edge of it (Auto Recovery as the place opens), the dialog itself was in that backdrop:
            // the small original showed in the bottom left beside the large copy (POCO, 2026-11-21). The largest part of
            // the view clear of it instead.
            if (back != null && overlap(src, back) > 0) back = clearOf(back, src);
            int[] place = back != null && back[2] > 64 && back[3] > 64 ? fillCrop(back, area.width(), area.height()) : null;
            // As wide as the phone allows (the user tried it unzoomed, at the place's scale, and asked for the zoom
            // back, 2026-11-15). (A tab: the whole of it, its Close button too, even when its shape is not quite the
            // room's.)
            float k = Math.min((room.width() - 2f * m) / src[2], (room.height() - 2f * m) / src[3]);
            // A small window as a tab (About) at the scale of the others, not zoomed until it fills the width.
            int tabWidth = tab ? tabRoomWidth(dialogInfo) : 0;
            if (tabWidth > 0) k = Math.min(k, room.width() / (float) tabWidth);
            int w = Math.round(src[2] * k), h = Math.round(src[3] * k);
            Rect dst = new Rect(room.left + (room.width() - w) / 2, tab ? room.top : room.top + (room.height() - h) / 2, 0, 0);
            dst.right = dst.left + w;
            dst.bottom = dst.top + h;
            if (place != null) {
                view.setCrop(place[0], place[1], place[2], place[3], area);
                view.setDim(255);
            } else {
                view.setClearColor(NAV & 0xffffff);
                view.setCrop(src[0], src[1], 1, 1, new Rect(0, 0, 1, 1));
            }
            view.setRegions(new int[] {src[0], src[1], src[2], src[3], dst.left, dst.top, w, h});
            view.setRegionCornerRadius(tab ? 0 : dp(activity, DIALOG_RADIUS_DP));   // a card, its corners rounded
            view.setInputMap(src[0], src[1], src[2], src[3], dst);
            dialogRegion = true;
            DialogTaps.show();
        } else if (crop != null) {
            Rect area = view.getAvailableRect();
            int[] src = fillCrop(crop, area.width(), area.height(), edit());
            Rect dst = area;
            // Editing, the ribbon just folded (or a bar went away): the area is taller than the picture Studio still
            // has for a moment. Filled, that picture lost its sides and seemed to zoom in until Studio caught up (a
            // second or two on the phone). Its whole width instead, from the top: the room left under it stays
            // empty for that moment, and nothing jumps. (Small differences are filled as before.)
            if (edit() && crop[2] > 64 && crop[3] > 64 && area.width() > 0 && area.height() > 0) {
                int w = crop[2] - 2 * EDGE_TRIM, h = crop[3] - 2 * EDGE_TRIM;
                float picture = w / (float) h, room = area.width() / (float) area.height();
                if (picture > room * 1.02f) {
                    src = new int[] {crop[0] + EDGE_TRIM, crop[1] + EDGE_TRIM, w, h};
                    dst = new Rect(area.left, area.top, area.right, area.top + Math.round(area.width() / picture));
                }
            }
            view.setCrop(src[0], src[1], src[2], src[3], dst);
        } else {
            view.setCrop(0, 0, 0, 0, new Rect());
        }
        try {
            if (inputStale || inputText == null || cropWatch == null) {
                inputStale = false;
                inputText = null;
                inputText = new String(Files.readAllBytes(new File(XServerService.tmpDir(activity), INPUT_FILE).toPath()));
            }
            String input = inputText;
            // Also with a tool on (two fingers move the camera then); only the View tab, not a panel. The Server
            // view of a play test is Studio's editor camera, with or without the tool bar.
            boolean camera = "view".equals(chromeTab);
            boolean base = enabled && !signingIn && !dialog && !stopped && !home
                    && (playReady || (!playStarting && uiReady));
            // An editor panel tab (Explorer, Properties, Output) is Studio's own panel: the app still takes the
            // touches, as one mouse contact. Left to the X view, every tap was a touch that the X server's
            // pointer emulation and Wine both turned into a click (each tap a double-click).
            boolean panels = base && !camera;
            // Select, Move, Scale and Rotate keep one-finger camera drags off 3D handles (grips drag handles,
            // taps select); Box Select takes whole-viewport one-finger drags, and two fingers move the camera.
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
            // A panel's tab takes the script editor's gestures (a drag scrolls) in a play test too: as one mouse
            // contact there, Properties could not be scrolled.
            boolean hasTool = chromeTool != null && !"select".equals(chromeTool);
            boolean boxSelect = "box".equals(chromeTool);
            controls.configure(activity, input, inputCrop, base && (camera || panels || editing || panelShown), playReady, chromeClient,
                    hasTool, boxSelect, panels, (editing && !playReady) || tabShown);
            controls.setPluginPanel(pluginPanel != null && !playReady && !tabShown ? pluginCrop : null, pluginBarPx);
            controls.keyboardOnTap = editing;   // a plugin panel asks for the keyboard when one of its fields takes focus
        } catch (IOException error) {
            inputStale = true;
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
            pluginsWaitSince = 0;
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
            } else if (pluginsLoading) {
                // (fill.py writes the report again once Studio has been quiet: that reload lifts the cover)
                if (pluginsWaitSince == 0)
                    pluginsWaitSince = now;
                long more = PLUGINS_WAIT - (now - pluginsWaitSince);
                if (more > 0) {
                    viewportReady = false;
                    handler.postDelayed(() -> applyCrop(activity), more + 50);
                }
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
        // (Not while Studio is still loading plugins behind the dialog, up to PLUGINS_WAIT: answered quickly, the place
        // then showed mid-load and stuttered. The dialog is shown either way.)
        boolean pluginsHold = pluginsLoading && (pluginsWaitSince == 0 || System.currentTimeMillis() - pluginsWaitSince < PLUGINS_WAIT);
        if (dialog && pluginsHold && pluginsWaitSince == 0)
            pluginsWaitSince = System.currentTimeMillis();
        if (dialog && uiReady && !home && behind != null && opening != null && !pluginsHold) {
            // A dialog over a place that has opened (Auto Recovery comes once the place is drawn and the touch plugin
            // is up): the opening is over. Kept pending, the cover came back after Ignore and the place was waited
            // for again (OPENING_SETTLE), though it was already there under the dialog (2026-11-14).
            opening = null;
            openingSince = 0;
            showCover(activity, false);
        } else if (dialog)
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

    /** The largest part of rectangle A (x, y, w, h) beside B (left, right, above or below it), or null when that is
     * under a third of A. */
    static int[] clearOf(int[] a, int[] b) {
        int ax2 = a[0] + a[2], ay2 = a[1] + a[3], bx2 = b[0] + b[2], by2 = b[1] + b[3];
        int[][] parts = {
            {a[0], a[1], Math.min(b[0], ax2) - a[0], a[3]},     // left of it
            {Math.max(bx2, a[0]), a[1], ax2 - Math.max(bx2, a[0]), a[3]},   // right of it
            {a[0], a[1], a[2], Math.min(b[1], ay2) - a[1]},     // above it
            {a[0], Math.max(by2, a[1]), a[2], ay2 - Math.max(by2, a[1])},   // below it
        };
        int[] best = null;
        for (int[] r : parts)
            if (r[2] > 0 && r[3] > 0 && (best == null || (long) r[2] * r[3] > (long) best[2] * best[3]))
                best = r;
        return best != null && 3L * best[2] * best[3] >= (long) a[2] * a[3] ? best : null;
    }

    /** The area two rectangles (x, y, w, h) share. */
    private static float overlap(int[] a, int[] b) {
        float w = Math.min(a[0] + a[2], b[0] + b[2]) - Math.max(a[0], b[0]);
        float h = Math.min(a[1] + a[3], b[1] + b[3]) - Math.max(a[1], b[1]);
        return w > 0 && h > 0 ? w * h : 0;
    }

    /**
     * The part of the 3D view (x, y, w, h) with the area's proportions, centred: the view is trimmed at its
     * edges to the space between the bars, so drawing it into that space is not stretched.
     */
    private static int[] fillCrop(int[] crop, int areaW, int areaH) {
        return fillCrop(crop, areaW, areaH, false);
    }

    /**
     * {@code top}: a picture too tall for the area loses only its bottom, not equal parts of its top and bottom.
     * Editing: Studio is fitted to the area, so a picture is too tall only while it catches up with a smaller one
     * (the tools row shown: ~1-2 s on the emulator). Cut evenly, the touch plugin's Snap to Grid and selection
     * strips at the picture's top went up under the app's bar meanwhile; the bottom is under the tools row anyway.
     */
    private static int[] fillCrop(int[] crop, int areaW, int areaH, boolean top) {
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
            if (!top) y += (h - nh) / 2;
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

    /**
     * File, drawn here from the rows the touch plugin posted for this place (fileMenuItems): inside Studio the menu
     * could only open and scroll at Studio's frame rate. A tap goes back to the plugin, which does what its own row
     * did. During a play test, or before the plugin has posted its rows, Studio's copy opens as before.
     */
    private static void showFileMenu(MainActivity activity, View anchor) {
        org.json.JSONArray rows = null;
        if (!playReady && !playStarting) {
            try {
                rows = new org.json.JSONArray(new String(Files.readAllBytes(
                        new File(XServerService.tmpDir(activity), "studio-droid-filemenu.json").toPath())));
            } catch (IOException | org.json.JSONException e) {
                rows = null;
            }
        }
        if (rows == null || rows.length() == 0) {
            sendCommand(activity, "file");
            return;
        }
        player.studiodroid.ui.StudioMenu.Colors c = new player.studiodroid.ui.StudioMenu.Colors();
        c.panel = C_MAIN;
        c.edge = C_BORDER;
        c.text = C_TEXT;
        c.dim = C_TITLE_TEXT;
        c.press = C_BUTTON_SELECTED;
        c.track = C_BUTTON_SELECTED;
        c.picked = C_TITLEBAR;
        player.studiodroid.ui.StudioMenu menu = new player.studiodroid.ui.StudioMenu(activity, c);
        String[] choices = {StudioTheme.AUTO, StudioTheme.LIGHT, StudioTheme.DARK};
        boolean offline = Runtime.offlineMode(activity);
        boolean pendingSep = false;
        String pendingCaption = "";
        boolean hasAnyRow = false;
        for (int i = 0; i < rows.length(); i++) {
            org.json.JSONObject row = rows.optJSONObject(i);
            if (row == null) continue;
            String item = row.optString("item", "");
            if (row.optBoolean("separator")) {
                pendingSep = hasAnyRow;
                pendingCaption = row.optString("caption", "");
                if (offline && ("Roblox".equals(pendingCaption) || "Publish".equals(pendingCaption))) {
                    pendingCaption = "";
                }
            } else if (row.optBoolean("theme")) {
                if (pendingSep) { menu.separator(); pendingSep = false; }
                if (!pendingCaption.isEmpty()) { menu.caption(pendingCaption); pendingCaption = ""; }
                int chosen = java.util.Arrays.asList(choices).indexOf(StudioTheme.choice(activity));
                menu.choice("Theme", new String[] {"Auto", "Light", "Dark"}, Math.max(0, chosen),
                        pick -> sendCommand(activity, "fileitem:theme " + choices[pick]));
                hasAnyRow = true;
            } else if (!item.isEmpty()) {
                if (offline && isCloudOnlyFileItem(item))
                    continue;
                if (pendingSep) { menu.separator(); pendingSep = false; }
                if (!pendingCaption.isEmpty()) { menu.caption(pendingCaption); pendingCaption = ""; }
                menu.item(item, null, () -> sendCommand(activity, "fileitem:" + item));
                hasAnyRow = true;
            }
        }
        sendCommand(activity, "fileitem:open");   // (closes the Insert or Color menu if one is up)
        menu.show(anchor);
    }

    /** Cloud-only File menu entries hidden while Offline mode (local files only) is enabled. */
    private static boolean isCloudOnlyFileItem(String item) {
        switch (item) {
            case "Open from Roblox":
            case "Recent":
            case "Save to Roblox":
            case "Save to Roblox with Notes":
            case "Save to Roblox As":
            case "Manage Audience":
            case "Experience Settings":
            case "Avatar Settings":
            case "Open Configs":
            case "Publish":
            case "Publish As":
            case "Publish with Notes":
            case "Save Selection to Roblox":
            case "Publish to Package":
            case "Publish as Plugin":
                return true;
            default:
                return false;
        }
    }

    public static void sendCommand(Context activity, String command) {
        if (settingsLeaving) {   // another tab tapped over Studio Settings (leaveSettings)
            settingsLeaveSent = true;
            command = "settings away|" + command;
        }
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
            frame.addView(chromeTop, new FrameLayout.LayoutParams(-1, -2, Gravity.TOP));
            frame.addView(chromeBottom, new FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM));
        }
        fitBottomBars(activity);
        refreshChrome(activity);
        // The picture ends above the bottom stack: the tabs, and the tools above them while shown. Not
        // tied to the tab: a margin that changed with every tab switch resized Studio's whole screen.
        boolean edit = !playReady && !playStarting;
        boolean bars = edit || playTabs();
        chromeBottom.setVisibility(bars ? View.VISIBLE : View.GONE);
        // The tools' room is reserved inside the picture's view (an inset), not below it: hidden over Explorer,
        // Properties or a script, that picture is drawn over the room (toolsBand), the area stays the same.
        int bottom = !bars ? 0 : dp(activity, TABS_DP);
        setLorieMargins(activity, dp(activity, TOP_DP + nameDp()), bottom);
        applyToolsInset(activity);
    }

    /** The phone is on its side: height is what there is least of. */
    private static boolean wideBars(Context ctx) {
        return ctx.getResources().getConfiguration().orientation == android.content.res.Configuration.ORIENTATION_LANDSCAPE;
    }

    /** Upright the tools' row lies above the panel buttons; on its side they share one row, leaving the view that much. */
    private static void fitBottomBars(MainActivity activity) {
        if (chromeToolsRow == null || !(chromeToolsRow.getParent() instanceof LinearLayout)) return;
        LinearLayout stack = (LinearLayout) chromeToolsRow.getParent();
        boolean wide = wideBars(activity);
        // New LayoutParams relayout the whole window: only when the orientation changed (or on the first fit).
        int orientation = wide ? LinearLayout.HORIZONTAL : LinearLayout.VERTICAL;
        if (stack.getOrientation() == orientation && Boolean.valueOf(wide).equals(stack.getTag())) return;
        stack.setTag(wide);
        stack.setOrientation(orientation);
        chromeToolsRow.setLayoutParams(wide ? new LinearLayout.LayoutParams(0, dp(activity, TABS_DP), (float) TOOLS.length)
                : new LinearLayout.LayoutParams(-1, dp(activity, TOOLS_DP)));
        stack.getChildAt(1).setLayoutParams(wide ? new LinearLayout.LayoutParams(0, dp(activity, TABS_DP), 5f)
                : new LinearLayout.LayoutParams(-1, dp(activity, TABS_DP)));
    }

    /** The phone turned: the bars laid out for it (the activity handles the change itself, so it is not recreated). */
    private static void rotated() {
        MainActivity activity = themeActivity;
        if (activity == null || activity.isDestroyed() || !enabled || signingIn) return;
        boolean wide = wideBars(activity);
        if (lastWideBars != null && lastWideBars == wide) return;
        lastWideBars = wide;
        updateChrome(activity);
    }

    /**
     * The tools row's room in the picture's view, for the row as it is shown now. Also run from refreshChrome: the
     * end of a play test brings the tools back there (toolsShown), and with only updateChrome doing this the row
     * came back while Studio stayed fitted to the taller area without it; the app then cropped that picture's top
     * and bottom off, and the touch plugin's Snap to Grid strip went up under the top bar.
     */
    private static void applyToolsInset(MainActivity activity) {
        boolean bars = (!playReady && !playStarting) || playTabs();
        int bottomInset = bars && bottomToolsShown && !wideBars(activity) ? dp(activity, TOOLS_DP) : 0;
        if (bottomInset != lastBottomInset) {
            lastBottomInset = bottomInset;
            activity.getLorieView().setExtraBottomInset(bottomInset);
            if ((ribbonShown() ? dp(activity, TOOLS_DP) : 0) == lastToolsInset) {
                applyMode(activity);
                applyCrop(activity);
            }
        }
        int toolsInset = ribbonShown() ? dp(activity, TOOLS_DP) : 0;
        if (tabStrip != null && toolsInset != lastToolsInset) {   // the script tabs lie over the picture's top
            FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) tabStrip.getLayoutParams();
            lp.topMargin = dp(activity, TOP_DP + nameDp()) + toolsInset;
            tabStrip.setLayoutParams(lp);
        }
        if (toolsInset != lastToolsInset) {
            // An inset is no layout change: nothing else re-fits the picture (or tells fill.py the new area)
            // when the tools are toggled, which left the picture where it was and a black bar in their place.
            lastToolsInset = toolsInset;
            activity.getLorieView().setExtraTopInset(toolsInset);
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
        // In a play test: the place and the open panels (Studio's, of the side on screen), while the panel tabs are
        // up; its scripts are the edit DataModel's, not shown then.
        boolean testing = playReady || playStarting;
        if (tabs == null || testing) tabs = new org.json.JSONArray();
        boolean settings = settingsOpen() && !testing, settingsInFront = settings && settingsFront();
        boolean show = frame != null && enabled && (tabs.length() > 0 || !openPanels.isEmpty() || settings)
                && (!testing || playTabs());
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
        String key = scriptTabsText + "|" + placeName + "|" + themeDark + "|" + openPanels + "|" + chromeTab + "|" + tabTapped
                + "|" + settings + "|" + settingsInFront + "|" + settingsKind;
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
            lp.topMargin = pictureTop(activity);
            frame.addView(tabStrip, lp);
            tabStrip.setElevation(dp(activity, 2));
            // A panel or script is placed under the strip where it is laid out (belowStrip): moved (the ribbon opened
            // or folded), the picture follows once the strip has its new place.
            tabStrip.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> {
                if (t != ot || b != ob) applyCrop(activity);
            });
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
        // Studio Settings is a tab like the others (studiomenu.dll made it modeless): another tab tapped puts it behind
        // (leaveSettings), its own tab brings it back.
        boolean onDocument = !isPanelTab(chromeTab) && !settingsInFront;
        row.addView(tabKey("doctab:place", documentTab(activity, placeName != null ? placeName : "Place", "InsertableObjects/Dark/Standard/Place",
                onDocument && !scriptShown, v -> {
                    leaveSettings(activity);
                    if (!onDocument || !"view".equals(chromeTab)) selectTab(activity, "view");
                    if (!testing && (fromScript || scriptOpen) && editorCrop != null) {
                        sendCommand(activity, "viewtab " + editorCrop[0] + " " + editorCrop[1]);
                        tapTab(activity, "");
                        showDocumentNow(activity, false);
                    }
                }, null)));
        for (String panel : openPanels)   // Explorer, Properties: Studio's own, each in its window
            row.addView(tabKey("doctab:panel:" + panel, documentTab(activity, panelTitle(panel), "@" + panel,
                    panel.equals(chromeTab) && !settingsInFront, v -> {
                        leaveSettings(activity);
                        if (!panel.equals(chromeTab)) selectTab(activity, panel);
                    },
                    v -> closePanelTab(activity, panel))));
        if (settings)
            row.addView(tabKey("doctab:settings", documentTab(activity,
                    "assistant".equals(settingsKind) ? "Assistant Settings"
                            : settingsKind == null || "studio".equals(settingsKind) ? "Studio Settings" : settingsKind,
                    "assistant".equals(settingsKind) ? "@assistant" : "@settings", settingsInFront,
                    v -> frontSettings(activity), v -> closeSettings(activity))));
        for (int i = 0; i < tabs.length(); i++) {
            org.json.JSONObject t = tabs.optJSONObject(i);
            if (t == null) continue;
            String id = t.optString("id");
            boolean active = tabTapped != null ? id.equals(tabTapped) : t.optBoolean("active");
            if (active) lastScriptTab = id;
            row.addView(tabKey("doctab:script:" + id, documentTab(activity, t.optString("name"), "InsertableObjects/Dark/Standard/" + t.optString("class"),
                    active && onDocument, v -> {
                        leaveSettings(activity);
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

    /** Explorer, Properties, a script or Studio Settings is on screen instead of the 3D view. */
    private static boolean contentNotView() {
        if (settingsFront()) return true;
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

    /** The tools' row's height while it is hidden for a panel or script (that much more of it is shown). In a play
     * test too: over the Server's Properties the row stayed, and the panel was fitted to the room above it (narrower
     * than its tab, black down the side). */
    private static int toolsBand(MainActivity activity) {
        return bottomToolsShown && contentNotView() && !wideBars(activity) ? dp(activity, TOOLS_DP) : 0;
    }

    /** The tab in front is one of Studio's Luau panels (its lists are ScrollingFrames: StudioInput scrolls them by
     *  pixels through studiomenu.dll), not a Qt one (Properties, Output: a wheel notch is a line there). */
    public static boolean luauPanelTab() {
        String tab = chromeTab;
        return "toolbox".equals(tab) || "assets".equals(tab) || "assistant".equals(tab) || "comments".equals(tab)
                || "explorer".equals(tab);
    }

    private static boolean isPanelTab(String tab) {
        return "explorer".equals(tab) || "properties".equals(tab) || "output".equals(tab)
                || "assistant".equals(tab) || "comments".equals(tab) || "toolbox".equals(tab) || "assets".equals(tab);
    }

    /** A panel's caption in Studio and its place in the panel strip (fill.py TOOL_PANELS). */
    private static String panelName(String tab) {
        if ("explorer".equals(tab)) return "Explorer";
        if ("properties".equals(tab)) return "Properties";
        if ("assistant".equals(tab)) return "Assistant";
        if ("comments".equals(tab)) return "Comments";
        if ("toolbox".equals(tab)) return "Toolbox";
        if ("assets".equals(tab)) return "Asset Manager";
        return "Output";
    }

    /** The name on a panel's tab. */
    private static String panelTitle(String tab) {
        return panelName(tab);
    }

    private static int panelPlace(String tab) {
        if ("explorer".equals(tab)) return 0;
        if ("properties".equals(tab)) return 1;
        if ("assistant".equals(tab)) return 3;
        if ("comments".equals(tab)) return 4;
        if ("toolbox".equals(tab)) return 5;
        if ("assets".equals(tab)) return 6;
        return 2;
    }

    /** What the screen shows: "view" (the place, or the script Studio has in front), a panel, the output. */
    private static void selectTab(MainActivity activity, String tab) {
        chromeTab = tab;
        sendCommand(activity, "tab:" + tab);
        updateChrome(activity);
        syncToolWindow(activity);
        updateTabStrip(activity);
        applyCrop(activity);
        if ("comments".equals(tab)) watchCommentCursor(activity);
    }

    private static volatile boolean commentWatch, commentCursorOn;
    /** What the comment cursor file last said (null: not written by this app run yet). */
    private static volatile Boolean commentCursorWritten;

    /** The Comments tab's "Add comment" (or a comment's "reply in place") turns on Studio's comment cursor, which waits
     *  for a click in the place. While the Comments panel is open Studio's action is looked at twice a second: once its
     *  cursor is on the place is shown, where the next tap pins the comment. The touch plugin puts its camera surface
     *  (a full-view button that took the click) away meanwhile: told through a file of its own, written when the state
     *  changes (fill.py hands it to the plugin with each command poll), not the command file, which holds one command
     *  at a time and lost this one to the tab's or the tap's own. Rewriting it on every look woke fill.py's watch of
     *  tmp/ twice a second for nothing.
     *  While Studio rests (StudioIdle: nobody touched the screen for a while, or the app is away) nothing is asked: the
     *  look comes back with the next touch or the app's return. Each ask is a request on Studio's UI thread. */
    private static void watchCommentCursor(MainActivity activity) {
        if (commentWatch) return;
        commentWatch = true;
        TOOL_WINDOWS.execute(new Runnable() {
            @Override public void run() {
                boolean open = openPanels.contains("comments") && !activity.isDestroyed();
                if (open && StudioIdle.resting()) {
                    commentWatch = false;
                    StudioIdle.onWake(() -> {
                        if (openPanels.contains("comments") && !activity.isDestroyed()) watchCommentCursor(activity);
                    });
                    return;
                }
                boolean on = open && commentCursorChecked();
                if (!Boolean.valueOf(on).equals(commentCursorWritten) && writeCommentCursor(activity, on))
                    commentCursorWritten = on;
                if (on && !commentCursorOn)
                    handler.post(() -> {
                        if ("comments".equals(chromeTab)) selectTab(activity, "view");
                    });
                commentCursorOn = on;
                if (!open) {
                    commentWatch = false;
                    return;
                }
                handler.postDelayed(() -> TOOL_WINDOWS.execute(this), 500);
            }
        });
    }

    /** Whether Studio's addAnnotationAction is checked. "qchecked" finds that one action by its exact name (and
     *  keeps it for the next ask); an older studiomenu.dll answers "{}" and is asked with "qactions", which walks
     *  every Qt object under Studio's windows. */
    private static boolean commentCursorChecked() {
        org.json.JSONObject r = PluginMenus.ask("qchecked addAnnotationAction");
        if (r != null && r.has("checked")) return r.optBoolean("checked");
        r = PluginMenus.ask("qactions addAnnotationAction");
        org.json.JSONArray found = r != null ? r.optJSONArray("found") : null;
        for (int i = 0; found != null && i < found.length(); i++) {
            org.json.JSONObject a = found.optJSONObject(i);
            if (a != null && "addAnnotationAction".equals(a.optString("name")) && a.optBoolean("checked"))
                return true;
        }
        return false;
    }

    private static boolean writeCommentCursor(MainActivity activity, boolean on) {
        try {
            File tmp = XServerService.tmpDir(activity);
            File part = new File(tmp, "studio-droid-commentcursor.part");
            Files.write(part.toPath(), (on ? "1\n" : "0\n").getBytes());
            if (!part.renameTo(new File(tmp, "studio-droid-commentcursor"))) throw new IOException("cannot replace it");
            return true;
        } catch (IOException e) {
            Log.w(TAG, "cannot write the comment cursor state", e);
            return false;
        }
    }

    private static void closePanelTab(MainActivity activity, String tab) {
        openPanels.remove(tab);
        if (tab.equals(chromeTab)) selectTab(activity, "view");
        else updateTabStrip(activity);
        updateChrome(activity);
    }

    /** Studio Settings closed with its own Close button (fill.py "settings close": back on the screen if it was
     * behind another tab, then its Close clicked). */
    private static void closeSettings(MainActivity activity) {
        settingsClosingUntil = android.os.SystemClock.uptimeMillis() + SETTINGS_MASK_MS;
        settingsWant = null;
        settingsShown = settingsWaiting = settingsAway = false;
        updateChrome(activity);
        updateTabStrip(activity);
        applyCrop(activity);
        settingsCommand(activity, "settings close");
    }

    /** Studio Settings' tab tapped while another is in front: its window back on the screen, the tab empty until
     * fill.py reports it there. */
    private static void frontSettings(MainActivity activity) {
        if (settingsFront()) return;
        settingsWant = true;
        settingsWantUntil = android.os.SystemClock.uptimeMillis() + SETTINGS_MASK_MS;
        settingsAway = false;
        settingsWaiting = true;
        // Sent first and straight away (a move needs no click, so no wake round trip): it is on the screen sooner.
        sendCommand(activity, "settings front");
        updateChrome(activity);
        updateTabStrip(activity);
        applyCrop(activity);
    }

    /** Another tab tapped while Studio Settings is in front: it stays open behind it. Whatever the tap sends next goes
     * with "settings away|" (sendCommand: the command file holds one command); a tap that sends nothing (the panel
     * already chosen under Settings), "settings away" alone. */
    private static void leaveSettings(MainActivity activity) {
        if (!settingsFront()) return;
        settingsWant = false;
        settingsWantUntil = android.os.SystemClock.uptimeMillis() + SETTINGS_MASK_MS;
        settingsShown = settingsWaiting = false;
        settingsAway = true;
        settingsLeaving = true;
        settingsLeaveSent = false;
        new android.os.Handler(android.os.Looper.getMainLooper()).post(() -> {
            settingsLeaving = false;
            if (!settingsLeaveSent) sendCommand(activity, "settings away");
            updateChrome(activity);
            updateTabStrip(activity);
            applyCrop(activity);
        });
    }

    /** COMMAND for Studio Settings, Studio awake first (as DialogTaps): resting, Qt takes a click for activating the
     * window only, and paints a window moved back on the screen late. */
    private static void settingsCommand(MainActivity activity, String command) {
        new Thread(() -> {
            StudioIdle.wakeNow();
            activity.runOnUiThread(() -> sendCommand(activity, command));
        }, "studio settings").start();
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
        AssistantSettingsNavigation.hide();
        if (themeActivity != null) closeMoreSheet(themeActivity);
        PluginMenus.detachRibbon();
        for (View v : new View[] {chromeTop, chromeBottom}) {
            if (v != null && v.getParent() instanceof ViewGroup)
                ((ViewGroup) v.getParent()).removeView(v);
        }
        chromeTop = chromeBottom = null;
        chromePluginsRibbon = chromeZoom = null;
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

    /** One header: File, Tools / Plugins, the place title and quick-access actions. There is no second tab row
     * and Plugins never replaces this header or opens another bar. */
    private static View buildTop(MainActivity activity) {
        LinearLayout bar = new LinearLayout(activity);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setBackground(edgeLine(C_TITLEBAR, false));
        bar.setPadding(0, 0, dp(activity, 2), 0);

        TextView file = classicText(activity, "FILE", 12, C_TEXT);
        file.setLayoutParams(new LinearLayout.LayoutParams(-2, -1));
        file.setPadding(dp(activity, 10), 0, dp(activity, 10), 0);
        file.setContentDescription("File menu");
        file.setBackground(new RippleDrawable(ColorStateList.valueOf(RIPPLE), null, null));
        file.setOnClickListener(v -> showFileMenu(activity, v));
        // Void Studio's own places (Places, desktop mode, plugin UIs): a long press on File.
        file.setOnLongClickListener(v -> { toggleMoreSheet(activity); return true; });
        bar.addView(file);

        // Studio's ribbon tabs; the open one's buttons are under this row (tapping it again folds them away).
        for (int i = 0; i < RIBBON_TABS.length; i++) {
            final String tab = RIBBON_TABS[i];
            TextView t = classicText(activity, tab.toUpperCase(java.util.Locale.ROOT), 12, C_TAB_TEXT);
            t.setSingleLine(true);
            t.setPadding(dp(activity, 10), 0, dp(activity, 10), 0);
            t.setContentDescription(tab + " tab");
            t.setOnClickListener(v -> onRibbonTab(activity, tab));
            ribbonTabViews[i] = t;
            bar.addView(t, new LinearLayout.LayoutParams(-2, -1));
        }
        // The place's name in the gap between the tabs and the quick-access buttons, as Studio's title bar has it
        // (refreshChrome); cut short with "…" when the row is full.
        chromeTitle = classicText(activity, "", 12, C_TITLE_TEXT);
        chromeTitle.setSingleLine(true);
        chromeTitle.setEllipsize(android.text.TextUtils.TruncateAt.END);
        chromeTitle.setGravity(Gravity.CENTER);
        chromeTitle.setPadding(dp(activity, 6), 0, dp(activity, 6), 0);
        bar.addView(chromeTitle, new LinearLayout.LayoutParams(0, -1, 1));

        // Team Create: who is editing (two or more).
        bar.addView(TeamPresence.build(activity), new LinearLayout.LayoutParams(-2, -1));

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
            // A tool belongs to the side it was picked on (each side's plugin holds its own).
            chromeTool = null;
            // The Server view is Studio's editor on the server: it opens with the tools and tabs (fill.py tells the
            // server's plugin, "showui"). The Client view is the game: back to it without them.
            playBarsShown = !chromeClient;
            if (chromeClient && isPanelTab(chromeTab))
                chromeTab = "view";   // the Client view is the game: its tabs are only there with the Tools button
            updateChrome(activity);   // (the Server view always has its tabs)
            syncToolWindow(activity);
            applyCrop(activity);   // the touch routing follows the side on screen (no jump on Server)
        });
        chromeView.setLayoutParams(new LinearLayout.LayoutParams(dp(activity, 32), dp(activity, TOP_DP)));
        chromeView.setPadding(dp(activity, 6), dp(activity, 6), dp(activity, 6), dp(activity, 6));
        chromeSegment = chromeView;
        bar.addView(chromeView);

        // A script open in Studio's editor: back to the 3D view (closes the script tabs; edits stay in the place).
        chromeScript = classicText(activity, "✕", 16, C_TAB_TEXT_SELECTED);
        chromeScript.setLayoutParams(new LinearLayout.LayoutParams(dp(activity, 30), -1));
        chromeScript.setContentDescription("Close script");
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

        // The fold arrow: the ribbon away (the view gets its room) and back. In a test: the side's tabs and tools.
        chromeFold = studioButton(activity, "more", "Hide the ribbon", v -> onFold(activity));
        bar.addView(chromeFold);

        LinearLayout top = new LinearLayout(activity);
        top.setOrientation(LinearLayout.VERTICAL);
        top.addView(bar, new LinearLayout.LayoutParams(-1, dp(activity, TOP_DP)));
        chromeRibbon = new android.widget.HorizontalScrollView(activity);
        chromeRibbon.setHorizontalScrollBarEnabled(false);
        chromeRibbon.setBackground(edgeLine(C_MAIN, false));
        top.addView(chromeRibbon, new LinearLayout.LayoutParams(-1, dp(activity, TOOLS_DP)));
        chromePluginsRibbon = PluginMenus.buildRibbon(activity);
        chromePluginsRibbon.setBackground(edgeLine(C_MAIN, false));
        top.addView(chromePluginsRibbon, new LinearLayout.LayoutParams(-1, dp(activity, TOOLS_DP)));
        chromeSnapRow = buildSnapRow(activity);
        top.addView(chromeSnapRow, new LinearLayout.LayoutParams(-1, dp(activity, TOOLS_DP)));
        LinearLayout name = new LinearLayout(activity);
        name.setGravity(Gravity.CENTER_VERTICAL);
        name.setPadding(dp(activity, 12), 0, dp(activity, 12), 0);
        name.setBackground(edgeLine(C_TABBAR, false));
        name.setClickable(true);
        name.setOnClickListener(v -> activity.startActivity(new Intent(activity, PlacesActivity.class)));
        chromeNameText = classicText(activity, "", 13, C_TEXT);
        chromeNameText.setSingleLine(true);
        chromeNameText.setEllipsize(android.text.TextUtils.TruncateAt.END);
        chromeNameText.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
        name.addView(chromeNameText, new LinearLayout.LayoutParams(-1, -1));
        chromeNameBar = name;
        top.addView(name, new LinearLayout.LayoutParams(-1, dp(activity, NAME_DP)));
        ribbonBuilt = null;
        return top;
    }

    /** The name bar's height: none (the place and selection names are not shown; the bar is kept, hidden). */
    private static int nameDp() {
        return 0;
    }

    /** Snap's two steppers in the ribbon's place: Move and Rotate, each "− name/value +", the value tapped turns that
     * snapping on or off; the check returns to the buttons. Sent as "act:snap move +" and the like. */
    private static LinearLayout buildSnapRow(MainActivity activity) {
        LinearLayout row = new LinearLayout(activity);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(activity, 8), 0, dp(activity, 8), 0);
        row.setBackground(edgeLine(C_MAIN, false));
        row.setVisibility(View.GONE);
        boolean dark = !Boolean.FALSE.equals(themeDark);
        String[] names = {"Move", "Rotate"}, keys = {"move", "rotate"};
        for (int k = 0; k < 2; k++) {
            final String key = keys[k];
            LinearLayout pill = new LinearLayout(activity);
            pill.setOrientation(LinearLayout.HORIZONTAL);
            pill.setGravity(Gravity.CENTER_VERTICAL);
            pill.setBackground(round(dark ? 0xff262626 : 0xffeeeeee, dp(activity, 22), 0, 0));
            TextView minus = classicText(activity, "−", 20, C_TEXT);
            minus.setContentDescription("Smaller " + key + " step");
            minus.setBackground(new RippleDrawable(ColorStateList.valueOf(RIPPLE), null, null));
            minus.setOnClickListener(v -> sendCommand(activity, "act:snap " + key + " -"));
            pill.addView(minus, new LinearLayout.LayoutParams(dp(activity, 44), dp(activity, 44)));
            LinearLayout mid = new LinearLayout(activity);
            mid.setOrientation(LinearLayout.VERTICAL);
            mid.setGravity(Gravity.CENTER);
            mid.setClickable(true);
            mid.setContentDescription(names[k] + " snapping on or off");
            mid.setOnClickListener(v -> sendCommand(activity, "act:snap " + key + " toggle"));
            TextView label = classicText(activity, names[k], 11, C_TAB_TEXT);
            label.setIncludeFontPadding(false);
            mid.addView(label, new LinearLayout.LayoutParams(-2, -2));
            TextView value = classicText(activity, "", 14, C_TEXT);
            value.setIncludeFontPadding(false);
            value.setTypeface(value.getTypeface(), android.graphics.Typeface.BOLD);
            mid.addView(value, new LinearLayout.LayoutParams(-2, -2));
            snapValues[k] = value;
            pill.addView(mid, new LinearLayout.LayoutParams(0, -1, 1));
            TextView plus = classicText(activity, "+", 20, C_TEXT);
            plus.setContentDescription("Larger " + key + " step");
            plus.setBackground(new RippleDrawable(ColorStateList.valueOf(RIPPLE), null, null));
            plus.setOnClickListener(v -> sendCommand(activity, "act:snap " + key + " +"));
            pill.addView(plus, new LinearLayout.LayoutParams(dp(activity, 44), dp(activity, 44)));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, dp(activity, 44), 1);
            lp.rightMargin = dp(activity, 8);
            row.addView(pill, lp);
        }
        TextView done = classicText(activity, "✓", 20, 0xffffffff);
        done.setContentDescription("Done");
        done.setBackground(round(0xff00a2ff, dp(activity, 22), 0, 0));
        done.setOnClickListener(v -> {
            snapMode = false;
            refreshChrome(activity);
        });
        row.addView(done, new LinearLayout.LayoutParams(dp(activity, 44), dp(activity, 44)));
        return row;
    }

    /** Team Create's people (the avatar stack) and whether the place is published: the Comments button (and its tab
     *  closed in a place that is not). */
    private static void takePeople(MainActivity activity, String people, boolean published) {
        boolean test = playReady || playStarting;
        // A play test reports no people (its DataModel's players are the test's): the editor's are kept meanwhile.
        if (!test) {
            peopleLine = people;
            placePublished = published;
        }
        TeamPresence.update(peopleLine, !test, !Boolean.FALSE.equals(themeDark));
        boolean cloud = placePublished;
        // The ribbon's Comments button (updateChrome) comes and goes with it.
        if (cloud != commentsShown) {
            commentsShown = cloud;
            updateChrome(activity);
        }
        if (!cloud && !test && openPanels.contains("comments")) closePanelTab(activity, "comments");
    }

    /** The ribbon's Comments button is shown (a published place: Studio's Comments need one). */
    private static boolean commentsShown;

    /** The plugin's selection and snap report ("sel NAME", "snap MOVEON MOVE ROTON ROT"): the bars that show them. */
    private static void takePluginState(String sel, String snapLine) {
        selName = sel == null || sel.isEmpty() ? null : sel;
        if (snapLine != null) {
            String[] f = snapLine.split("\\s+");
            if (f.length == 4) {
                snapMoveOn = f[0].equals("1");
                snapMove = f[1];
                snapRotOn = f[2].equals("1");
                snapRot = f[3];
            }
        }
        updateNameAndSnap();
    }

    private static void setTextIfChanged(TextView view, CharSequence text) {
        if (!android.text.TextUtils.equals(view.getText(), text)) view.setText(text);
    }

    /** setTextSize(11)'s pixel size, to tell whether it is set already (0: unknown). */
    private static float snapLabelPx() {
        MainActivity activity = themeActivity;
        return activity == null ? 0 : android.util.TypedValue.applyDimension(android.util.TypedValue.COMPLEX_UNIT_SP,
                11, activity.getResources().getDisplayMetrics());
    }

    private static String snapSummary() {
        return (snapMoveOn ? snapMove : "free") + " · " + (snapRotOn ? snapRot + "°" : "free");
    }

    private static void updateNameAndSnap() {
        // Called on every crop report: setText relayouts even for the same text, so only changes are set.
        if (chromeNameText != null) {
            String place = placeName != null ? placeName : "Roblox Studio";
            setTextIfChanged(chromeNameText, selName != null ? place + "  ›  " + selName : place);
        }
        boolean dark = !Boolean.FALSE.equals(themeDark);
        int on = dark ? 0xff9fd8ff : 0xff0a6ab0, off = 0xff8a8a8a;
        if (snapValues[0] != null) {
            setTextIfChanged(snapValues[0], snapMoveOn ? snapMove + ("1".equals(snapMove) ? " stud" : " studs") : "Off");
            snapValues[0].setTextColor(snapMoveOn ? on : off);
            setTextIfChanged(snapValues[1], snapRotOn ? snapRot + "°" : "Off");
            snapValues[1].setTextColor(snapRotOn ? on : off);
        }
        float snapSize = snapLabelPx();
        for (Object[] c : ribbonCells) {
            if (!"snap".equals(c[1])) continue;
            TextView label = (TextView) ((LinearLayout) c[0]).getChildAt(1);
            setTextIfChanged(label, snapSummary());
            if (snapSize <= 0 || label.getTextSize() != snapSize) label.setTextSize(11);
            label.setTextColor(on);
        }
    }

    /** The fold arrow: the ribbon (editing) or the side's tabs and tools (a test) away and back. */
    private static void onFold(MainActivity activity) {
        if (playReady || playStarting) {
            playBarsShown = !playBarsShown;
            if (!playBarsShown) {
                chromeTool = null;
                chromeTab = "view";
            }
            sendCommand(activity, playBarsShown ? "showui" : "hideui");
        } else {
            toolsShown = !toolsShown;
            if (!toolsShown) snapMode = false;
        }
        updateChrome(activity);
    }

    /** A top-row tool: its icon only (the label is kept, hidden, for cellStyle and talkback). */
    private static View topCell(MainActivity activity, String icon, String label, View.OnClickListener onClick) {
        LinearLayout cell = (LinearLayout) barCell(activity, icon, label, false, onClick);
        cell.getChildAt(1).setVisibility(View.GONE);
        cell.setBackground(new RippleDrawable(ColorStateList.valueOf(RIPPLE), null, null));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(dp(activity, 38), dp(activity, TOP_DP) - dp(activity, 4));
        lp.setMargins(dp(activity, 1), 0, dp(activity, 1), 0);
        cell.setLayoutParams(lp);
        return cell;
    }

    /** The thin line between the top row's groups. */
    private static View barLine(MainActivity activity) {
        View line = new View(activity);
        line.setBackgroundColor(C_BORDER);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(dp(activity, 1), dp(activity, 22));
        lp.setMargins(dp(activity, 3), 0, dp(activity, 3), 0);
        line.setLayoutParams(lp);
        return line;
    }

    /**
     * Everything that is not a tool, in one sheet from the bottom (the top row's ⋯): Studio's Home and Model
     * actions, the plugins' toolbars, and the app's own places. Taps outside it, or any action, close it.
     */
    private static void toggleMoreSheet(MainActivity activity) {
        FrameLayout root = chromeRoot(activity);
        if (root == null) return;
        if (root.findViewWithTag(MORE_SHEET) != null) {
            closeMoreSheet(activity);
            return;
        }
        boolean test = playReady || playStarting;
        float density = activity.getResources().getDisplayMetrics().density;
        FrameLayout scrim = new FrameLayout(activity);
        scrim.setTag(MORE_SHEET);
        scrim.setBackgroundColor(0x73000000);
        scrim.setClickable(true);
        scrim.setOnClickListener(v -> closeMoreSheet(activity));
        LinearLayout sheet = new LinearLayout(activity);
        sheet.setOrientation(LinearLayout.VERTICAL);
        sheet.setClickable(true);
        sheet.setPadding(dp(activity, 10), dp(activity, 8), dp(activity, 10), dp(activity, 12));
        GradientDrawable shape = new GradientDrawable();
        shape.setColor(C_MAIN);
        float r = 16 * density;
        shape.setCornerRadii(new float[] {r, r, r, r, 0, 0, 0, 0});
        sheet.setBackground(shape);
        View handle = new View(activity);
        handle.setBackground(round(C_BORDER, dp(activity, 3), 0, 0));
        LinearLayout.LayoutParams hlp = new LinearLayout.LayoutParams(dp(activity, 40), dp(activity, 5));
        hlp.gravity = Gravity.CENTER_HORIZONTAL;
        hlp.bottomMargin = dp(activity, 4);
        sheet.addView(handle, hlp);

        if (!test) {
            sheetHeader(activity, sheet, "Home");
            sheetGrid(activity, sheet, new String[][] {
                    {"new", "Part", "parts"}, {"material", "Material", "act:material"}, {"color", "Color", "act:color"},
                    {"duplicate", "Duplicate", "act:duplicate"}, {"delete", "Delete", "act:delete"},
                    {"insert", "Insert Object", "insertobject"}});
            sheetHeader(activity, sheet, "Model");
            sheetGrid(activity, sheet, new String[][] {
                    {"group", "Group", "act:group"}, {"ungroup", "Ungroup", "act:ungroup"}, {"lock", "Lock", "act:lock"},
                    {"anchor", "Anchor", "act:anchor"}, {"union", "Union", "act:union"}, {"negate", "Negate", "act:negate"},
                    {"separate", "Separate", "act:separate"}, {"rig", "R15 Rig", "act:rig15"}, {"rig", "R6 Rig", "act:rig6"}});
            sheetHeader(activity, sheet, "Plugins");
            if (chromePluginsRibbon != null) {
                if (chromePluginsRibbon.getParent() instanceof ViewGroup)
                    ((ViewGroup) chromePluginsRibbon.getParent()).removeView(chromePluginsRibbon);
                sheet.addView(chromePluginsRibbon, new LinearLayout.LayoutParams(-1, dp(activity, TOOLS_DP)));
                PluginMenus.showRibbon(activity, chromePluginsRibbon);
            }
        } else {
            sheetHeader(activity, sheet, "Play test");
            sheetGrid(activity, sheet, new String[][] {{"output", playBarsShown ? "Hide panels" : "Show panels", "app:panels"}});
        }
        sheetHeader(activity, sheet, "Void Studio");
        sheetGrid(activity, sheet, new String[][] {
                {"view", "Places", "app:places"}, {"explorer", "Desktop", "app:desktop"}, {"properties", "Plugin UIs", "app:pluginui"}});
        scrim.addView(sheet, new FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM));
        root.addView(scrim, new FrameLayout.LayoutParams(-1, -1));
        scrim.setElevation(900f);
        scrim.bringToFront();
    }

    private static void closeMoreSheet(MainActivity activity) {
        FrameLayout root = chromeRoot(activity);
        View sheet = root != null ? root.findViewWithTag(MORE_SHEET) : null;
        if (sheet == null) return;
        if (chromePluginsRibbon != null) {
            PluginMenus.hideRibbon(activity, chromePluginsRibbon);
            if (chromePluginsRibbon.getParent() instanceof ViewGroup)
                ((ViewGroup) chromePluginsRibbon.getParent()).removeView(chromePluginsRibbon);
        }
        root.removeView(sheet);
    }

    private static void sheetHeader(MainActivity activity, LinearLayout sheet, String title) {
        TextView t = classicText(activity, title.toUpperCase(java.util.Locale.ROOT), 12, C_TAB_TEXT);
        t.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
        t.setLetterSpacing(0.06f);
        t.setPadding(dp(activity, 4), dp(activity, 10), 0, dp(activity, 4));
        sheet.addView(t, new LinearLayout.LayoutParams(-1, -2));
    }

    /** {icon, label, command} cells, four to a row; "app:" commands are the app's own. */
    private static void sheetGrid(MainActivity activity, LinearLayout sheet, String[][] items) {
        LinearLayout row = null;
        for (int i = 0; i < items.length; i++) {
            if (i % 4 == 0) {
                row = new LinearLayout(activity);
                row.setOrientation(LinearLayout.HORIZONTAL);
                sheet.addView(row, new LinearLayout.LayoutParams(-1, dp(activity, 64)));
            }
            final String cmd = items[i][2];
            View cell = barCell(activity, items[i][0], items[i][1], false, v -> {
                closeMoreSheet(activity);
                onSheetCommand(activity, cmd);
            });
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, -1, 1);
            lp.setMargins(dp(activity, 2), dp(activity, 2), dp(activity, 2), dp(activity, 2));
            row.addView(cell, lp);
        }
        for (int i = items.length % 4; i > 0 && i < 4; i++)   // the last row's empty cells keep the columns
            row.addView(new View(activity), new LinearLayout.LayoutParams(0, -1, 1));
    }

    private static void onSheetCommand(MainActivity activity, String cmd) {
        switch (cmd) {
            case "app:places":
                activity.startActivity(new Intent(activity, PlacesActivity.class));
                return;
            case "app:panels":
                playBarsShown = !playBarsShown;
                if (!playBarsShown) {
                    chromeTool = null;
                    chromeTab = "view";
                }
                sendCommand(activity, playBarsShown ? "showui" : "hideui");
                updateChrome(activity);
                return;
            case "app:desktop":
            case "app:pluginui":
                if (cmd.equals("app:pluginui")) sendCommand(activity, "pluginui");
                enabled = false;
                uiReady = false;
                playReady = false;
                FrameLayout content = activity.findViewById(android.R.id.content);
                attach(activity, (FrameLayout) content.getChildAt(0));
                return;
            default:
                if (playReady || playStarting) return;   // the edit DataModel's actions
                if (!"view".equals(chromeTab)) {
                    // Over a panel: back to the 3D view the action shows its result in (one command, the file holds
                    // a single line, so the panel is closed here and the action sent alone).
                    chromeTab = "view";
                    updateChrome(activity);
                    syncToolWindow(activity);
                    updateTabStrip(activity);
                    applyCrop(activity);
                }
                sendCommand(activity, cmd);
        }
    }

    /** The ribbon is on screen: in a play test while the side's tools and tabs are (playTabs); its Home actions and
     * plugins then act on the side on screen (fill.py play_side; Studio's own Plugins toolbar). */
    private static boolean ribbonShown() {
        // (On its side, a window in a tab has the height the ribbon would take: it comes back with the place's tab.)
        if (settingsFront() && themeActivity != null && wideBars(themeActivity)) return false;
        return toolsShown && (!(playReady || playStarting) || playTabs());
    }

    /** Where the picture starts: below the unified header and the selected tab's inline buttons. */
    private static StudioLoadingIndicator panelLoading;
    private static String panelLoadingAt;
    private static volatile boolean panelLoadingWanted;

    /** Studio's three-square loading mark (StudioLoadingIndicator) over the panel's room, below the tab strip, while a
     *  panel tab waits for Studio to make its panel; drawn at the scale the panel will be, as Studio draws it in it. */
    private static void showPanelLoading(MainActivity activity, LorieView view, boolean show) {
        activity.runOnUiThread(() -> {
            FrameLayout frame = chromeRoot(activity);
            if (frame == null || view == null) return;
            panelLoadingWanted = show;
            boolean up = panelLoading != null && panelLoading.getParent() == frame && panelLoading.getVisibility() == View.VISIBLE;
            if (!show && !up) return;
            // (Placed again while it is held over a panel that has just come up: the tools' row goes away with the
            // panel's arrival, and its room showed black under the mark until it went.)
            Rect area = new Rect(view.getAvailableRect());
            area.bottom += toolsBand(activity);
            int top = belowStrip(view, area.top + (tabStrip != null ? dp(activity, STRIP_DP) : 0));
            int[] at = new int[2], base = new int[2];
            view.getLocationInWindow(at);
            frame.getLocationInWindow(base);
            int x = at[0] - base[0] + area.left, y = at[1] - base[1] + top, w = area.width(), h = Math.max(1, area.bottom - top);
            if (panelLoading == null || panelLoading.getParent() != frame) {
                if (panelLoading != null && panelLoading.getParent() instanceof ViewGroup)
                    ((ViewGroup) panelLoading.getParent()).removeView(panelLoading);
                panelLoading = new StudioLoadingIndicator(activity);
                panelLoading.setClickable(true);   // (taps wait for the panel; they are not the place's)
                panelLoading.setElevation(dp(activity, 1));
                frame.addView(panelLoading, new FrameLayout.LayoutParams(w, h));
                panelLoadingAt = null;
            }
            String place = x + " " + y + " " + w + " " + h;
            if (!place.equals(panelLoadingAt)) {
                panelLoadingAt = place;
                FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(w, h, Gravity.TOP | Gravity.START);
                lp.leftMargin = x;
                lp.topMargin = y;
                panelLoading.setLayoutParams(lp);
            }
            boolean dark = themeDark == null || themeDark;
            int[] size = toolSize;
            // The panel is drawn as wide as the room: so many phone pixels per Studio pixel (its window less its edges).
            float scale = size != null && size[0] > 100 ? w / (float) (size[0] - 2) : dp(activity, 1);
            panelLoading.configure(dark, dark ? 0xFF191A1F : 0xFFF7F7F8, scale);
            if (show) {
                if (panelLoading.getVisibility() != View.VISIBLE) panelLoading.setVisibility(View.VISIBLE);
                return;
            }
            // Kept a moment over a panel that has just come up: Studio paints it 1-1.5 s after it is made, black until
            // then. A tab left meanwhile takes it away at once.
            boolean leftTab = !isPanelTab(chromeTab);
            panelLoading.postDelayed(() -> {
                if (!panelLoadingWanted && panelLoading != null) panelLoading.setVisibility(View.GONE);
            }, leftTab ? 0 : 2000);
        });
    }

    /** The tab strip's bottom edge in the picture view's coordinates (where it is laid out now), or FALLBACK while
     *  there is no strip or it has not been laid out yet. */
    private static int belowStrip(View view, int fallback) {
        View strip = tabStrip;
        if (strip == null || strip.getHeight() <= 0 || strip.getVisibility() != View.VISIBLE || view == null) return fallback;
        int[] at = new int[2], base = new int[2];
        strip.getLocationInWindow(at);
        view.getLocationInWindow(base);
        return at[1] - base[1] + strip.getHeight();
    }

    private static int pictureTop(MainActivity activity) {
        return dp(activity, TOP_DP + nameDp()) + Math.max(0, lastToolsInset);
    }

    /** Home and Plugins select the ribbon's content; tapping the open tab folds the ribbon away (the arrow does too). */
    private static void onRibbonTab(MainActivity activity, String tab) {
        if (playStarting && !playReady) return;   // the test's DataModel is not up yet
        boolean show = !(ribbonShown() && tab.equals(ribbonTab));
        ribbonTab = tab;
        toolsShown = show;
        if (!show || "plugins".equals(tab)) snapMode = false;
        updateChrome(activity);
    }

    private static void onTool(MainActivity activity, String tool) {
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
    }

    private static void onPanelButton(MainActivity activity, String tab) {
        // Over Studio Settings the button brings its panel in front (Settings stays open behind it), open or not.
        if (settingsFront()) {
            leaveSettings(activity);
            if (isPanelTab(tab)) openPanels.add(tab);
            selectTab(activity, tab);
            return;
        }
        // A lit button is a toggle: it closes its panel, also one open behind another tab (the tab strip brings an
        // open one to the front; tapped here it used to be brought forward instead of closed).
        if (openPanels.contains(tab)) {   // toggled off
            closePanelTab(activity, tab);
            return;
        }
        if (isPanelTab(tab)) openPanels.add(tab);
        if (!"explorer".equals(tab) && !"properties".equals(tab) && !"output".equals(tab)) {
            // Opened by Studio's action now, maybe from closed (fill.py makes these only once they are first shown):
            // its last place in the strip is not shown before Studio has it up again. Shown at once, it was a
            // black screen for a second and a half on the POCO F1 (2026-11-21).
            String prefix = panelName(tab) + " ";
            toolRects.keySet().removeIf(k -> k.startsWith(prefix));
        }
        reopenStudioPanel(tab);
        selectTab(activity, tab);
    }

    /** A held drag in the Toolbox's or Asset Manager's tab went far enough to be a drag: the place is shown under the
     *  finger, the mouse button still down (StudioInput.carryTouch), so the asset Studio is dragging lands where the
     *  finger lets go, as on a desktop dropping it on the 3D view. False on any other tab. */
    public static boolean carryDragOut(MainActivity activity) {
        if (!"toolbox".equals(chromeTab) && !"assets".equals(chromeTab)) return false;
        selectTab(activity, "view");
        return true;
    }

    /** The carried drag over the bottom bar's EXPLORER button: Explorer's tab, to drop it into a folder there. */
    public static void carryHover(MainActivity activity, float rawX, float rawY) {
        View explorer = null;
        for (int i = 0; i < TABS.length; i++) if ("explorer".equals(TABS[i])) explorer = chromeTabCells[i];
        if (explorer == null || "explorer".equals(chromeTab) || !explorer.isShown()) return;
        int[] at = new int[2];
        explorer.getLocationOnScreen(at);
        if (rawX >= at[0] && rawX < at[0] + explorer.getWidth() && rawY >= at[1] && rawY < at[1] + explorer.getHeight()) {
            openPanels.add("explorer");
            selectTab(activity, "explorer");
        }
    }

    /** The carried drag let go. */
    public static void carryDone(MainActivity activity) {
        // The plugin shows "Inserted …" for what Studio drops and selects next (as for a Toolbox tap's insert).
        sendCommand(activity, "carried");
        updateChrome(activity);
        updateTabStrip(activity);
    }

    /** Studio's panel for TAB opened through its action, if it is one of those (not Explorer, Properties, Output). */
    private static void reopenStudioPanel(String tab) {
        if ("assistant".equals(tab)) openAssistant();
        else if ("comments".equals(tab)) openStudioPanel("comments", "Comments");
        else if ("toolbox".equals(tab)) openStudioPanel("toolbox", "Toolbox");
        else if ("assets".equals(tab)) openStudioPanel("asset manager", "Asset Manager");
    }

    /** One of Studio's panels opened, unless it is open: Studio makes it with its checkable View action, the one whose
     *  text is TEXT ("Comments", "Toolbox", "Asset Manager"; the mobile layout has no menu for them), found
     *  among the actions matching SEARCH. Queued ahead of the tab's "tool show", as openAssistant. */
    private static void openStudioPanel(String search, String text) {
        TOOL_WINDOWS.execute(() -> {
            org.json.JSONObject r = PluginMenus.ask("qactions " + search);
            org.json.JSONArray found = r != null ? r.optJSONArray("found") : null;
            for (int i = 0; found != null && i < found.length(); i++) {
                org.json.JSONObject action = found.optJSONObject(i);
                if (action != null && action.optBoolean("action") && text.equals(action.optString("text"))
                        && !action.isNull("checked")) {
                    if (!action.optBoolean("checked")) {
                        String name = action.optString("name");
                        PluginMenus.ask("qaction " + (name.isEmpty() ? text : name));
                        // Until Studio has made it (the panel up, wherever its saved layout puts it), the tab's
                        // "tool show" queued behind this waits. Asked at once, the DLL floated the panel while the
                        // plugin was still making it (6 s in a new Studio on the POCO F1), and Studio's own restore,
                        // done after, left it closed: a black tab. (The action reads checked at once: no sign.)
                        waitPanel(text, 12000);
                    }
                    break;
                }
            }
        });
    }

    /** Studio's AI Assistant opened, unless it is open: its panel only exists once Studio's own action
     * (toggleAssistantDockAction, View > AI Assistant on a desktop) has made it. Queued on TOOL_WINDOWS ahead of the
     * tab's "tool show", which retries while Studio builds the panel. */
    private static void openAssistant() {
        TOOL_WINDOWS.execute(() -> {
            org.json.JSONObject r = PluginMenus.ask("qactions toggleAssistantDockAction");
            org.json.JSONArray found = r != null ? r.optJSONArray("found") : null;
            org.json.JSONObject action = found != null ? found.optJSONObject(0) : null;
            if (action != null && !action.optBoolean("checked")) {
                PluginMenus.ask("qaction toggleAssistantDockAction");
                waitPanel("Assistant", 12000);
            }
        });
    }

    /** Waits (on TOOL_WINDOWS) until Studio's panel NAME is up (studiomenu.dll finds it shown; "tool move 0 0" moves
     *  nothing), MS at most. */
    private static void waitPanel(String name, long ms) {
        long end = android.os.SystemClock.uptimeMillis() + ms;
        while (android.os.SystemClock.uptimeMillis() < end) {
            org.json.JSONObject r = PluginMenus.ask("tool move 0 0 " + name);
            // (Its rectangle: shown, floating or docked, wherever Studio put it.)
            if (r != null && r.optJSONArray("rect") != null) return;
            try {
                Thread.sleep(300);
            } catch (InterruptedException e) {
                return;
            }
        }
    }

    private static void ribbonCell(MainActivity activity, LinearLayout row, String icon, String label, String key,
                                   View.OnClickListener onClick) {
        View cell = barCell(activity, icon, label, false, onClick);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(dp(activity, 62), -1);
        lp.setMargins(dp(activity, 2), 0, dp(activity, 2), 0);
        row.addView(cell, lp);
        ribbonCells.add(new Object[] {cell, key});
    }

    /** A ribbon button that acts on the selection through the touch plugin ("act:NAME"): the edit DataModel's, or in
     * a play test the side on screen's. */
    private static void ribbonAct(MainActivity activity, LinearLayout row, String icon, String label, String act) {
        ribbonCell(activity, row, icon, label, "act", v -> {
            if (playStarting && !playReady) return;
            sendCommand(activity, "parts".equals(act) ? act : "act:" + act);
        });
    }

    /** The wrench: the transform tools' row at the bottom, shown or put away (a held tool is let go with it). */
    private static void toggleBottomTools(MainActivity activity) {
        bottomToolsShown = !bottomToolsShown;
        if (!bottomToolsShown && chromeTool != null) {
            chromeTool = null;
            sendCommand(activity, "tool:none");
        }
        updateChrome(activity);
        applyCrop(activity);
    }

    /** The line between a ribbon's groups. */
    private static void ribbonLine(MainActivity activity, LinearLayout row) {
        View line = new View(activity);
        line.setBackgroundColor(C_BORDER);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(dp(activity, 1), -1);
        lp.setMargins(dp(activity, 4), dp(activity, 6), dp(activity, 4), dp(activity, 6));
        row.addView(line, lp);
    }

    /** The merged Tools tab: the former Home, Model and Avatar actions, each present only once. */
    private static void buildRibbon(MainActivity activity) {
        ribbonCells.clear();
        LinearLayout row = new LinearLayout(activity);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setPadding(dp(activity, 4), dp(activity, 3), dp(activity, 4), dp(activity, 3));
        View snap = barCell(activity, "snap", snapSummary(), false, v -> {
            if (playReady || playStarting) return;
            snapMode = true;
            refreshChrome(activity);
        });
        snap.setContentDescription("Snap to grid");
        LinearLayout.LayoutParams snapLp = new LinearLayout.LayoutParams(dp(activity, 64), -1);
        snapLp.setMargins(dp(activity, 2), 0, dp(activity, 2), 0);
        row.addView(snap, snapLp);
        ribbonCells.add(new Object[] {snap, "snap"});
        // The wrench: Select, Move, Scale and Rotate's row at the bottom, shown or put away.
        ribbonCell(activity, row, "wrench", "Tools", "toolsrow", v -> toggleBottomTools(activity));
        ribbonLine(activity, row);
        ribbonAct(activity, row, "new", "Part", "parts");
        ribbonAct(activity, row, "material", "Material", "material");
        ribbonAct(activity, row, "color", "Color", "color");
        ribbonLine(activity, row);
        ribbonAct(activity, row, "duplicate", "Duplicate", "duplicate");
        ribbonAct(activity, row, "delete", "Delete", "delete");
        ribbonLine(activity, row);
        ribbonAct(activity, row, "group", "Group", "group");
        ribbonAct(activity, row, "ungroup", "Ungroup", "ungroup");
        ribbonAct(activity, row, "lock", "Lock", "lock");
        ribbonAct(activity, row, "anchor", "Anchor", "anchor");
        ribbonLine(activity, row);
        ribbonAct(activity, row, "union", "Union", "union");
        ribbonAct(activity, row, "negate", "Negate", "negate");
        ribbonAct(activity, row, "separate", "Separate", "separate");
        ribbonLine(activity, row);
        // Studio's Toolbox and Asset Manager, each a panel tab like Explorer (lit while open), and in a published place
        // its Comments (notes pinned in the place, which collaborators see and answer; Team Create's chat was retired).
        ribbonCell(activity, row, "toolbox", "Toolbox", "panel:toolbox", v -> onPanelButton(activity, "toolbox"));
        ribbonCell(activity, row, "assets", "Assets", "panel:assets", v -> onPanelButton(activity, "assets"));
        ribbonCell(activity, row, "comments", "Comments", "panel:comments", v -> onPanelButton(activity, "comments"));
        ribbonLine(activity, row);
        ribbonAct(activity, row, "rig", "R15 Rig", "rig15");
        ribbonAct(activity, row, "rig", "R6 Rig", "rig6");
        ribbonLine(activity, row);
        // Studio's AI Assistant, opened as a panel tab (lit while it is open); kept at the far end of the ribbon.
        ribbonCell(activity, row, "assistant", "AI", "panel:assistant", v -> onPanelButton(activity, "assistant"));
        chromeRibbon.removeAllViews();
        chromeRibbon.addView(row, new FrameLayout.LayoutParams(-2, -1));
        chromeRibbon.scrollTo(0, 0);
        ribbonBuilt = "home";
        updateNameAndSnap();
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

    /** Panels, Zoom To and Insert stay in one bottom bar; none is duplicated in the top tabs. */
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
            View cell = barCell(activity, tool, TOOL_LABELS[i], false, v -> onTool(activity, tool));
            bottomToolCells[i] = cell;
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, -1, 1);
            lp.setMargins(dp(activity, 2), 0, dp(activity, 2), 0);
            tools.addView(cell, lp);
        }
        chromeToolsRow = tools;
        tools.setVisibility(View.GONE);
        stack.addView(tools, new LinearLayout.LayoutParams(-1, dp(activity, TOOLS_DP)));

        LinearLayout tabs = new LinearLayout(activity);
        tabs.setOrientation(LinearLayout.HORIZONTAL);
        tabs.setBackgroundColor(C_TABBAR);
        tabs.setPadding(dp(activity, 4), 0, dp(activity, 4), 0);
        for (int i = 0; i < TABS.length; i++) {
            final String tab = TABS[i];
            if ("view".equals(tab)) continue;   // no VIEW button: the place's tab of the top strip is the 3D view
            View cell = barCell(activity, tab, TAB_LABELS[i], true, v -> onPanelButton(activity, tab));
            chromeTabCells[i] = cell;
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, -1, 1);
            lp.setMargins(dp(activity, 2), 0, dp(activity, 2), 0);
            tabs.addView(cell, lp);
        }
        chromeZoom = barCell(activity, "zoom", "Zoom To", true, v -> {
            if (playReady || playStarting) return;
            // Focus the selection and show the 3D view, even when the request came from a panel.
            // One command: a separate tab:view followed by act:zoom could overwrite the first one.
            if (!"view".equals(chromeTab)) {
                chromeTab = "view";
                updateChrome(activity);
                syncToolWindow(activity);
                updateTabStrip(activity);
                applyCrop(activity);
            }
            sendCommand(activity, "act:zoom");
        });
        chromeZoom.setBackground(new RippleDrawable(ColorStateList.valueOf(RIPPLE), null, null));
        LinearLayout.LayoutParams zoomLp = new LinearLayout.LayoutParams(0, -1, 1);
        zoomLp.setMargins(dp(activity, 2), 0, dp(activity, 2), 0);
        tabs.addView(chromeZoom, zoomLp);
        LinearLayout.LayoutParams insertLp = new LinearLayout.LayoutParams(0, -1, 1);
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
        text.setSingleLine(true);
        text.setEllipsize(android.text.TextUtils.TruncateAt.END);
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
        CLASSIC.put("box", ribbon + "Home/Select.png");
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
        CLASSIC.put("playbig", ribbon + "Test/Play-Solo.png");
        CLASSIC.put("stopbig", ribbon + "Test/Stop.png");
        CLASSIC.put("material", ribbon + "Home/Material.png");
        CLASSIC.put("color", ribbon + "Home/Color.png");
        CLASSIC.put("group", ribbon + "Home/Group.png");
        CLASSIC.put("ungroup", ribbon + "Home/Ungroup.png");
        CLASSIC.put("lock", ribbon + "Home/Lock-16x16.png");
        CLASSIC.put("anchor", ribbon + "Home/Anchor.png");
        CLASSIC.put("union", ribbon + "Home/Union.png");
        CLASSIC.put("negate", ribbon + "Home/Negate.png");
        CLASSIC.put("separate", ribbon + "Home/Separate.png");
        CLASSIC.put("duplicate", ribbon + "Home/Copy-16x16.png");
        CLASSIC.put("delete", ribbon + "Home/Delete.png");
        CLASSIC.put("zoom", ribbon + "Home/Find.png");
        CLASSIC.put("snap", ribbon + "View/Show-Grid.png");
        CLASSIC.put("rig", ribbon + "Insert/NPC.png");
        CLASSIC.put("insert", ribbon + "Insert/Advanced-Objects.png");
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
        if (icon == null && "wrench".equals(name)) {
            // Studio has no wrench of its own: the wrench half of its Toolbox icon (a screwdriver and a wrench).
            String theme = Boolean.FALSE.equals(themeDark) ? "Light" : "Dark";
            for (File dir : studioVersions(ctx)) {
                Bitmap both = BitmapFactory.decodeFile(new File(dir,
                        "content/studio_svg_textures/Shared/Ribbon/" + theme + "/Medium/RibbonToolbox@2x.png").getPath());
                if (both == null) continue;
                int w = both.getWidth(), h = both.getHeight();
                icon = Bitmap.createBitmap(h, h, Bitmap.Config.ARGB_8888);
                new android.graphics.Canvas(icon).drawBitmap(Bitmap.createBitmap(both, w / 2, 0, w - w / 2, h),
                        (h - (w - w / 2)) / 2f, 0, null);
                break;
            }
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
            case "box": path = "InsertableObjects/Dark/Standard/SelectionBox"; break;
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
            case "settings": path = "../Lua/AvatarSettings/Dark/Standard/settings-dark"; break;   // a gear
            case "comments": path = "WidgetIcons/Dark/Large/AnnotationsLarge"; break;
            case "toolbox": path = "WidgetIcons/Dark/Large/Toolbox"; break;
            case "assets": path = "WidgetIcons/Dark/Large/AssetManager"; break;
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
        button.setPadding(dp(activity, 5), dp(activity, 6), dp(activity, 5), dp(activity, 6));
        button.setLayoutParams(new LinearLayout.LayoutParams(dp(activity, 30), dp(activity, TOP_DP)));
        button.setContentDescription(label);
        button.setBackground(new RippleDrawable(ColorStateList.valueOf(RIPPLE), null, null));
        button.setOnClickListener(onClick);
        return button;
    }

    /** Shows what the bars can do now; like Studio's quick-access bar, unavailable icons stay, dimmed. */
    private static void refreshChrome(MainActivity activity) {
        if (chromeTop == null || chromeTitle == null || chromeZoom == null)
            return;
        chromeTitle.setText(placeName != null ? placeName : "Roblox Studio");
        boolean test = playReady || playStarting;
        if (chromeScript != null) {
            // Scripts close from their tabs; the button stays for a plugin panel (or scripts without the strip).
            chromeScript.setVisibility(!test && ((scriptOpen && tabStrip == null) || (!scriptOpen && pluginPanel != null))
                    ? View.VISIBLE : View.GONE);
            chromeScript.setContentDescription(scriptOpen || pluginPanel == null ? "Close script" : "Close " + pluginPanel);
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
        chromeZoom.setEnabled(!test);
        chromeZoom.setAlpha(test ? C_DISABLED : 1f);
        chromePlay.setImageBitmap(studioIcon(activity, test && !chromePaused ? "pause" : "play"));
        chromePlay.setContentDescription(test && !chromePaused ? "Pause" : test ? "Resume" : "Play");
        if (!test)
            chromePaused = false;
        boolean shown = ribbonShown();
        boolean bars = !test || playTabs();
        boolean view = bars && "view".equals(chromeTab);
        // Room in the row for Stop and Client/Server: Redo, unavailable in a test anyway, steps aside.
        chromeRedo.setVisibility(test ? View.GONE : View.VISIBLE);
        for (int i = 0; i < RIBBON_TABS.length; i++) {
            boolean on = shown && RIBBON_TABS[i].equals(ribbonTab);
            if (restyle(ribbonTabViews[i], on)) {
                ribbonTabViews[i].setTextColor(on ? C_TAB_TEXT_SELECTED : C_TAB_TEXT);
                ribbonTabViews[i].setBackground(on ? tabMarker(C_TAB_SELECTED, activity)
                        : new RippleDrawable(ColorStateList.valueOf(RIPPLE), null, null));
            }
            ribbonTabViews[i].setAlpha(test && !playTabs() ? C_DISABLED : 1f);   // (with the side's bars)
        }
        boolean plugins = shown && "plugins".equals(ribbonTab);
        if (!shown || plugins) snapMode = false;
        chromeRibbon.setVisibility(shown && !plugins && !snapMode ? View.VISIBLE : View.GONE);
        chromeSnapRow.setVisibility(shown && !plugins && snapMode ? View.VISIBLE : View.GONE);
        if (plugins) PluginMenus.showRibbon(activity, chromePluginsRibbon);
        else PluginMenus.hideRibbon(activity, chromePluginsRibbon);
        if (shown && !plugins && !"home".equals(ribbonBuilt))
            buildRibbon(activity);
        chromeNameBar.setVisibility(nameDp() > 0 ? View.VISIBLE : View.GONE);
        // The arrow points the way the ribbon goes when tapped: up to fold it, down to bring it back.
        boolean open = test ? playBarsShown : shown;
        chromeFold.setRotation(open ? 180 : 0);
        chromeFold.setContentDescription(open ? "Hide the ribbon" : "Show the ribbon");
        updateNameAndSnap();
        chromeStop.setVisibility(test ? View.VISIBLE : View.GONE);
        for (Object[] c : ribbonCells) {
            LinearLayout cell = (LinearLayout) c[0];
            String key = (String) c[1];
            if ("toolsrow".equals(key)) {
                cellStyle(cell, bottomToolsShown, activity);
                cell.setAlpha(1f);
            } else if (key.startsWith("panel:")) {
                cellStyle(cell, bars && (key.substring(6).equals(chromeTab) || openPanels.contains(key.substring(6))), activity);
                if ("panel:comments".equals(key)) {
                    int want = commentsShown && !test ? View.VISIBLE : View.GONE;
                    if (cell.getVisibility() != want) cell.setVisibility(want);
                }
            } else if ("act".equals(key)) {
                cell.setAlpha(playStarting && !playReady ? C_DISABLED : 1f);
            } else if ("play".equals(key)) {
                ((ImageView) cell.getChildAt(0)).setImageBitmap(studioIcon(activity, test && !chromePaused ? "pause" : "playbig"));
                ((TextView) cell.getChildAt(1)).setText(test && !chromePaused ? "Pause" : test ? "Resume" : "Play");
            } else if ("stop".equals(key)) {
                cell.setAlpha(test ? 1f : C_DISABLED);
            } else if ("client".equals(key)) {
                cell.setAlpha(playReady ? 1f : C_DISABLED);
                boolean client = chromeClient || !test;   // (outside a test: the side a test opens on)
                ((ImageView) cell.getChildAt(0)).setImageBitmap(studioIcon(activity, client ? "client" : "server"));
                ((TextView) cell.getChildAt(1)).setText(client ? "Client" : "Server");
            }
        }
        // Only on the 3D view's tab, editing or in a test: not over Explorer, Properties or a script. Their room stays
        // reserved (the area fill.py fits Studio to does not change); the panel or script is drawn down over it
        // (toolsBand).
        chromeToolsRow.setVisibility(bars && bottomToolsShown && !contentNotView() ? View.VISIBLE : View.GONE);
        for (int i = 0; i < TOOLS.length; i++) {
            cellStyle((LinearLayout) bottomToolCells[i], view && TOOLS[i].equals(chromeTool), activity);
            bottomToolCells[i].setAlpha(1f);
        }
        for (int i = 0; i < TABS.length; i++)
            // (An open panel's button stays lit: it is a toggle.)
            if (chromeTabCells[i] != null)
                cellStyle((LinearLayout) chromeTabCells[i], bars && (TABS[i].equals(chromeTab) || openPanels.contains(TABS[i])), activity);
        applyToolsInset(activity);   // (the row shown or hidden here, at the end of a test: its room follows)
    }

    /** A selected ribbon tab: its own background with the blue line along the top. */
    private static android.graphics.drawable.Drawable tabMarker(int fill, Context ctx) {
        android.graphics.drawable.LayerDrawable d = new android.graphics.drawable.LayerDrawable(
                new android.graphics.drawable.Drawable[] {new android.graphics.drawable.ColorDrawable(C_TAB_TOPBAR),
                        new android.graphics.drawable.ColorDrawable(fill)});
        d.setLayerInset(1, 0, dp(ctx, 2), 0, 0);
        return d;
    }

    /** Each styled view's last state (on/off): refreshChrome restyles every cell on each crop report, and a new
     *  background each time cut short the ripple of the cell being tapped. Views are rebuilt on a theme change. */
    private static final java.util.Map<View, Boolean> styled = new java.util.WeakHashMap<>();

    /** Whether VIEW still needs styling as ON (and remembers that it now is). */
    private static boolean restyle(View view, boolean on) {
        return !Boolean.valueOf(on).equals(styled.put(view, on));
    }

    static void cellStyle(LinearLayout cell, boolean on, MainActivity activity) {
        if (!restyle(cell, on)) return;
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

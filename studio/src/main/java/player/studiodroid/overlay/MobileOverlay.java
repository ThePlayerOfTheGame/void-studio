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
import com.termux.x11.input.InputStub;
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
    /** X11 screen rect {x, y, w, h} of the focused text widget reported by studiomenu.dll "imfocus", or null. */
    private static volatile int[] imeFocusRect;

    public static void setImeFocusRect(MainActivity activity, int[] rect) {
        imeFocusRect = rect;
        if (activity != null && enabled) applyCrop(activity);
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
        // Explorer, Properties and Output open as a place opens (their tabs ready; the 3D view in front), as Studio
        // opens with them. fill.py has floated them into the panel strip by the time a tab is chosen.
        openPanels.add("explorer");
        openPanels.add("properties");
        openPanels.add("output");
        combinedMade = false;
        combinedH = 0;
        splitCentered = false;
        splitCenterAttempts = 0;
        splitCenterGen++;
        outputDockMade = false;
        outputSrc = null;
        outputDst = null;
        outputWanted = null;
        outputRegion = false;
        outputRechecked.clear();
        writeCombinedFlag(null);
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
    private static final int TOP_DP = 40, TOOLS_DP = 56, STRIP_DP = 34;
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
    /** Ribbon tabs in the top bar: shown inline on wide/tablet screens (>= 600 dp), or collapsed into a compact
     *  dropdown switcher on phones so all categories stay accessible without crowding the title bar. */
    private static final String[] RIBBON_TABS = {"home", "avatar", "script", "model", "plugins"};
    private static final String[] RIBBON_TAB_LABELS = {"Home", "Avatar", "Script", "Model", "Plugins"};
    private static final TextView[] ribbonTabViews = new TextView[RIBBON_TABS.length];
    private static TextView ribbonTabPicker;
    private static android.widget.PopupWindow ribbonTabPopup;
    private static String ribbonTab = "home", ribbonBuilt;
    /** The Home ribbon's Tools button (a wrench) opens Select, Move, Scale and Rotate in a row above the bottom
     * tabs: shown, its room is reserved at the picture's bottom (LorieView's extra bottom inset). */
    private static String toolBeforeTest;   // the editor's tool when a test began (it is still on after it)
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
    private static boolean selScript;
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
        MainActivity.destroyHook = MobileOverlay::detach;
        com.termux.x11.LorieApp.trimMemoryHook = MobileOverlay::onTrimMemory;
        // Never while a place is opening, at Home, or while one of Studio's dialogs is up: resting tells Qt the app is
        // inactive and paces PRoot (which stalled place loads for minutes until the user touched the screen, emulator
        // 2026-11-25), and the first click on an inactive app only activates it (POCO F1, 2026-11-12).
        StudioIdle.editing = () -> enabled && !signingIn && uiReady && opening == null && !atHome
                && !playReady && !playStarting && !DialogTaps.active() && !PluginMenus.showing();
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
        if (splitHandle != null) splitHandle.setDark(dark);
        if (paneHandle != null) paneHandle.setDark(dark);
        if (outputHandle != null) outputHandle.setDark(dark);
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
            public void onLowMemory() {
                onTrimMemory(android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL);
            }
        });
    }

    /** Release cached bitmaps and transient UI state when Android reports memory pressure. */
    private static void onTrimMemory(int level) {
        PlacesActivity.clearIconCache();
        player.studiodroid.ui.StudioLook.clearCache();
        PluginMenus.clearCache();
        TeamPresence.clearCache();
        parsedDialog = null;
        parsedDialogJson = null;
        paneRechecked.clear();
        toolRechecked.clear();
        if (level >= android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) {
            handler.post(studioIcons::clear);
        }
    }

    /** Release Activity-scoped views, observers and animators when MainActivity is destroyed. */
    private static void detach(MainActivity activity) {
        if (activity != themeActivity) return;
        themeActivity = null;
        com.termux.x11.input.TouchInputHandler.backHook = null;
        if (cropWatch != null) {
            cropWatch.stopWatching();
            cropWatch = null;
        }
        LorieView view = activity.getLorieView();
        if (view != null && sizeWatch != null) view.removeOnLayoutChangeListener(sizeWatch);
        sizeWatch = null;
        if (pendingLayout != null) {
            handler.removeCallbacks(pendingLayout);
            pendingLayout = null;
        }
        if (coverLine != null) {
            coverLine.cancel();
            coverLine = null;
        }
        removeChrome();
        tabStrip = null;
        tabStripKey = null;
        splitHandle = null;
        paneView = null;
        paneViewKey = null;
        paneHandle = null;
        paneDragView = null;
        outputHandle = null;
        outputSrc = null;
        outputDst = null;
        outputWanted = null;
        outputRegion = false;
        dockPreview = null;
        panelLoading = null;
        panelLoadingAt = null;
        ribbonCells.clear();
        imeWatched = false;
        controls.detach();
        PluginMenus.detach();
        TeamPresence.detach();
    }

    /** Rebuild the bars in the new colours; the plugin follows through fill.py's /mode. */
    private static void rethemeChrome() {
        MainActivity activity = themeActivity;
        if (activity == null || activity.isDestroyed() || !applyTheme(activity))
            return;
        StudioTheme.systemBars(activity, C_TITLEBAR);
        studioIcons.clear();   // (icons are the theme's: the dark wrench stayed white on the light bar)
        removeChrome();
        if (enabled && !signingIn) {
            updateChrome(activity);
            updateTabStrip(activity);
        }
    }

    private static long lastScriptBackAt;
    private static volatile boolean inputMenuOpen, inputHasSel;
    private static long menuHintUntil;

    /** The phone's Back while editing or testing: More sheet, Snap steppers, open panel tabs, open touch menus, and
     *  the selection close first; with nothing left to close, Back goes to Home while leaving Studio running. */
    private static boolean onBack(MainActivity activity, boolean down) {
        if (down) return true;   // (taken on the way down too, acted on as it comes up)
        if (!enabled || signingIn || !(uiReady || playReady)) {   // desktop mode, sign-in, loading: straight to Home
            goHome(activity);
            return true;
        }
        FrameLayout root = chromeRoot(activity);
        if (root != null && root.findViewWithTag(MORE_SHEET) != null) {
            closeMoreSheet(activity);
            return true;
        }
        if (snapMode) {
            snapMode = false;
            refreshChrome(activity);
            return true;
        }
        if (!"view".equals(chromeTab)) {   // over a panel (Edit or Play): back to the 3D view
            selectTab(activity, "view");
            return true;
        }
        if (scriptOpen && !playReady) {   // script editor: Escape closes autocomplete; a second Back goes Home
            long now = android.os.SystemClock.uptimeMillis();
            if (now - lastScriptBackAt > 1500) {
                lastScriptBackAt = now;
                LorieView view = activity.getLorieView();
                if (view != null) {
                    view.sendKeyEvent(1, android.view.KeyEvent.KEYCODE_ESCAPE, true);
                    view.sendKeyEvent(1, android.view.KeyEvent.KEYCODE_ESCAPE, false);
                }
                return true;
            }
            lastScriptBackAt = 0;
            goHome(activity);
            return true;
        }
        boolean menuUp = inputMenuOpen || android.os.SystemClock.uptimeMillis() < menuHintUntil;
        boolean hasSel = playReady ? inputHasSel : (selName != null || inputHasSel);
        if (menuUp || hasSel) {   // the touch plugin closes its menu or lets go of the selection
            menuHintUntil = 0;
            inputMenuOpen = false;
            sendCommand(activity, "act:back");
            return true;
        }
        goHome(activity);
        return true;
    }

    /** Back with nothing left to close: the app's Home in front, Studio left running behind it (Recents brings it
     *  back, as does Home's "Return to Studio"). Reorder instead of CLEAR_TOP so an open TerminalActivity keeps its shell. */
    private static void goHome(MainActivity activity) {
        activity.startActivity(new Intent(activity, player.studiodroid.home.HomeActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_REORDER_TO_FRONT | Intent.FLAG_ACTIVITY_SINGLE_TOP));
    }

    private static void attach(MainActivity activity, FrameLayout root) {
        com.termux.x11.input.TouchInputHandler.backHook = down -> {
            if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) return onBack(activity, down);
            handler.post(() -> onBack(activity, down));
            return true;
        };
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
            view.setCodeInput(false);
            view.setCursorHidden(false);
            view.setRegions(null);
            view.setRegionCornerRadius(0);
            view.setDim(255);
            view.setExtraTopInset(0);
            view.setExtraBottomInset(0);
            view.setExtraRightInset(0);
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
        // Explorer and Properties combined: their one window, at Explorer's place, whichever of the two tabs is chosen.
        boolean pair = pairTab(chromeTab) && combinedShown(activity) && !(playStarting && !playReady);
        String want = size == null || (playStarting && !playReady) || pluginPanel != null
                || !isPanelTab(chromeTab) ? null
                : pair ? panelName("explorer") + "|" + panelName("properties") : panelName(chromeTab);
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
        int place = panelPlace(pair ? "explorer" : chromeTab), rows = size.length > 5 ? size[5] : 1;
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
        // The combined window is made the room's shape: its panels' answer is checked against it below.
        float[] room = pair ? panelRoom(activity) : null;
        float roomShape = room != null && room[2] > room[0] ? (room[3] - room[1]) / (room[2] - room[0]) : 0;
        final boolean pluginDock = "animation".equals(chromeTab) || "accessory".equals(chromeTab);
        TOOL_WINDOWS.execute(() -> {
            int[] next = null;
            // (Where it already is: made there by fill.py. This only checks it is up, and puts it back if not.)
            if (pair && !combinedMade) {   // (fill.py leaves both to the app from now on)
                combinedMade = true;
                syncCombinedFlag();
            }
            int askH = pair && combinedH > 100 ? combinedH : size[1];
            // The Animation Editor and Accessory Fitting Tool are plugin dock widgets that Studio docks into the main
            // window when their action opens them: "tool show" left the Accessory Fitting Tool docked there (the tab
            // showed the place); "tool float", the DLL's plugin-panel variant, floats it (emulator, 2026-11-25).
            org.json.JSONObject r = PluginMenus.ask((pair ? "tool combine " : pluginDock ? "tool float " : "tool show ")
                    + x + " " + y + " " + size[0]
                    + " " + askH + " " + want);
            // Combined: the window's height corrected until the two panels have the room's shape (the answer leaves
            // out its title bar and edges; a few rounds, Qt lays the window out between them).
            for (int round = 0; pair && roomShape > 0 && round < 3; round++) {
                org.json.JSONArray got = r != null && r.optBoolean("ok") ? r.optJSONArray("rect") : null;
                if (got == null || got.length() != 4 || got.optInt(2) < 100) break;
                org.json.JSONArray a0 = r.optJSONArray("top"), b0 = r.optJSONArray("bottom");
                boolean barPending = a0 != null && b0 != null && a0.length() == 4 && b0.length() == 4
                        && b0.optInt(1) - (a0.optInt(1) + a0.optInt(3)) > 14;
                int ideal = Math.round(got.optInt(2) * roomShape), off = ideal - got.optInt(3);
                if (Math.abs(off) <= 2 && !barPending) break;
                askH = Math.max(200, askH + off);
                combinedH = askH;
                try {
                    Thread.sleep(150);
                } catch (InterruptedException e) {
                    return;
                }
                r = PluginMenus.ask("tool combine " + x + " " + y + " " + size[0] + " " + askH + " " + want);
            }
            if (pair) {   // where Studio's splitter is (between them): the app's handle over it
                org.json.JSONArray a = r != null ? r.optJSONArray("top") : null, b = r != null ? r.optJSONArray("bottom") : null;
                combinedTop = a != null && a.length() == 4 ? new int[] {a.optInt(0), a.optInt(1), a.optInt(2), a.optInt(3)} : null;
                combinedBottom = b != null && b.length() == 4 ? new int[] {b.optInt(0), b.optInt(1), b.optInt(2), b.optInt(3)} : null;
            }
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
                if (crop != null && pair && !splitCentered && combinedTop != null && combinedBottom != null) {
                    centerCombinedSplitter(activity, crop, combinedTop, combinedBottom, () -> {
                        if (java.util.Objects.equals(key, toolWanted)) {
                            toolWanted = "recheck " + key;
                            syncToolWindow(activity);
                        }
                    });
                }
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
                if (java.util.Arrays.equals(crop, toolCrop)) {
                    if (pair) updateSplitHandle(activity);
                    return;
                }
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
            // First as the plugin's own close button does: the touch plugin switches its DockWidgetPluginGui off.
            // Closed through Qtitan ("tool close"), Manage Plugins hung Studio's main thread for good (emulator,
            // 2026-11-21: Studio put the widget back into its main window as it closed, then never answered again).
            sendCommand(activity, "closepluginui " + panel);
            long end = android.os.SystemClock.uptimeMillis() + 3000;
            while (android.os.SystemClock.uptimeMillis() < end) {
                try {
                    Thread.sleep(300);
                } catch (InterruptedException e) {
                    return;
                }
                org.json.JSONObject r = PluginMenus.ask("tool move 0 0 " + panel);
                if (r == null || r.optJSONArray("rect") == null) return;   // gone
            }
            // Still up (a window the touch plugin can't reach): closed through its window, then out of sight.
            PluginMenus.ask("tool close " + panel);
            PluginMenus.ask("tool hide " + panel);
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
            if (!signingIn) {
                awakeDone();
                PlacesActivity.clearIconCache();
                player.studiodroid.ui.StudioLook.clearCache();
            }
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
        String orientation = signingIn ? "portrait" : enabled ? "auto" : "landscape";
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
        // Output grouped with the viewport takes the bottom strip of the 3D view's room (Edit and Play); panels
        // (panelRoom) keep the full room height.
        int viewH = outputDocked(activity) ? Math.max(dp(activity, 120), area.height() - outputDockHeight(activity, area))
                : area.height();
        String mode = enabled ? "mobile " + Runtime.mobilePixels(activity, area.width()) + " "
                + Runtime.mobilePixels(activity, viewH) + " " + area.width() + " " + viewH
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
        boolean published = false, pluginsLoading = false, scriptSelected = false;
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
            if (line.equals("selscript 1")) {   // the single selected instance is a LuaSourceContainer
                scriptSelected = true;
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
        takePluginState(activity, sel, scriptSelected, snapLine);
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
            if (panel == null && pluginPanel != null)   // Play shifts into x's spot as x hides: guard stray taps
                playGuardUntil = Math.max(playGuardUntil, android.os.SystemClock.uptimeMillis() + 1200);
            pluginPanel = panel;
            if (chromeScript != null) {
                chromeScript.setEnabled(true);
                chromeScript.setAlpha(1f);
            }
            if (panel != null && isPanelTab(chromeTab)) {
                // A plugin's window opened over a panel's tab (Plugins > Manage Plugins with Explorer in front): shown
                // on the place's tab, where plugin windows are, as a script is. Left on Explorer's tab, whose window
                // is put away while a plugin's is up (syncToolWindow), the tab waited for it under the loading mark
                // for good, over the plugin's window.
                chromeTab = "view";
                sendCommand(activity, "tab:view");
                updateChrome(activity);
            }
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
        view.setCodeInput(scriptShown);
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
        showPanelLoading(activity, view, isPanelTab(chromeTab) && toolCrop == null && dialogCrop == null && pluginPanel == null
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
            // Android's keyboard up (a text field in the panel tapped, TextFieldKeyboard): keep the focused part of
            // the panel above the keyboard. On the combined Explorer+Properties tab, focus on Explorer (top) or
            // Properties (bottom) depending on where the input focus actually is instead of always scrolling to the
            // bottom (which pushed Properties up and hid Explorer when renaming or searching in Explorer).
            int cut = Math.max(0, area.top + strip + h - imeVisibleBottom(activity, view));
            cut = Math.min(cut, Math.max(0, h - dp(activity, 48)));
            int visSrcH = Math.round((h - cut) / k);
            int maxShift = Math.round(cut / k);
            int srcY = panelWindow[1] + maxShift;   // default: bottom-aligned (e.g. Assistant chat box at bottom)
            if (cut > 0) {
                int[] fr = imeFocusRect;
                boolean isPair = pairTab(chromeTab) && combinedTop != null && combinedBottom != null;
                if (isPair) {
                    float splitY = splitPoint(combinedTop, combinedBottom);
                    if (fr != null && fr.length == 4 && fr[3] > 0) {
                        float focusMidY = fr[1] + fr[3] / 2f;
                        if (focusMidY < splitY) {
                            // Input focus is in Explorer (top pane): keep Explorer anchored at the top, only
                            // scrolling down if the focused widget itself sits below the visible band above IME.
                            int target = panelWindow[1];
                            int pad = Math.min(24, visSrcH / 6);
                            if (fr[1] + fr[3] + pad > target + visSrcH && fr[3] < visSrcH)
                                target = fr[1] + fr[3] + pad - visSrcH;
                            srcY = Math.max(panelWindow[1], Math.min(panelWindow[1] + maxShift, target));
                        } else {
                            // Input focus is in Properties (bottom pane): show Properties starting from its top
                            // (or scrolled just enough so the focused field sits comfortably above the keyboard).
                            int target = combinedBottom[1];
                            int pad = Math.min(24, visSrcH / 6);
                            if (fr[1] + fr[3] + pad > target + visSrcH && fr[3] < visSrcH)
                                target = fr[1] + fr[3] + pad - visSrcH;
                            else if (fr[1] < target)
                                target = fr[1];
                            srcY = Math.max(panelWindow[1], Math.min(panelWindow[1] + maxShift, target));
                        }
                    } else if ("explorer".equals(chromeTab)) {
                        srcY = panelWindow[1];
                    }
                } else if (fr != null && fr.length == 4 && fr[3] > 0 && fr[3] < visSrcH
                        && fr[1] >= panelWindow[1] - 8 && fr[1] + fr[3] <= panelWindow[1] + panelWindow[3] + 8) {
                    // Single-panel tab (e.g. standalone Explorer Search or Properties Filter at top): keep the
                    // focused field in sight instead of scrolling it under the top bar.
                    if (fr[1] < srcY) srcY = Math.max(panelWindow[1], fr[1] - Math.min(24, visSrcH / 6));
                }
            }
            view.setCrop(panelWindow[0], srcY, panelWindow[2], visSrcH,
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
            // Below the document tabs (and overlaid ribbon in Play Client) when they are up: a large dialog's title
            // and search field were under them.
            Rect room = new Rect(area);
            if (tabStrip != null)
                room.top = Math.max(room.top, belowStrip(view, area.top + dp(activity, STRIP_DP)));
            else if (ribbonShown() && lastToolsInset <= 0)
                room.top += dp(activity, TOOLS_DP);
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
            Rect viewArea = area;
            if (outputDockedView(activity)) {
                int outH = outputDockHeight(activity, area);
                viewArea = new Rect(area.left, area.top, area.right, Math.max(area.top + dp(activity, 80), area.bottom - outH));
            }
            int[] src = fillCrop(crop, viewArea.width(), viewArea.height(), edit());
            Rect dst = viewArea;
            // Editing, the ribbon just folded (or a bar went away): the area is taller than the picture Studio still
            // has for a moment. Filled, that picture lost its sides and seemed to zoom in until Studio caught up (a
            // second or two on the phone). Its whole width instead, from the top: the room left under it stays
            // empty for that moment, and nothing jumps. (Small differences are filled as before.)
            if (edit() && crop[2] > 64 && crop[3] > 64 && viewArea.width() > 0 && viewArea.height() > 0) {
                int w = crop[2] - 2 * EDGE_TRIM, h = crop[3] - 2 * EDGE_TRIM;
                float picture = w / (float) h, room = viewArea.width() / (float) viewArea.height();
                if (picture > room * 1.02f) {
                    src = new int[] {crop[0] + EDGE_TRIM, crop[1] + EDGE_TRIM, w, h};
                    dst = new Rect(viewArea.left, viewArea.top, viewArea.right, viewArea.top + Math.round(viewArea.width() / picture));
                }
            }
            // Play Client: while Studio is switching the simulated phone after the ribbon or Output divider moves,
            // aspect-fit momentarily instead of cropping the thumbstick/Jump button or zooming in on the sides.
            if (playReady && chromeClient
                    && crop[2] > 64 && crop[3] > 64 && viewArea.width() > 0 && viewArea.height() > 0) {
                int w = crop[2] - 2 * EDGE_TRIM, h = crop[3] - 2 * EDGE_TRIM;
                float picture = w / (float) h, room = viewArea.width() / (float) viewArea.height();
                if (picture < room * 0.97f) {
                    int fitW = Math.round(viewArea.height() * picture);
                    int left = viewArea.left + (viewArea.width() - fitW) / 2;
                    src = new int[] {crop[0] + EDGE_TRIM, crop[1] + EDGE_TRIM, w, h};
                    dst = new Rect(left, viewArea.top, left + fitW, viewArea.bottom);
                } else if (picture > room * 1.02f) {
                    src = new int[] {crop[0] + EDGE_TRIM, crop[1] + EDGE_TRIM, w, h};
                    dst = new Rect(viewArea.left, viewArea.top, viewArea.right,
                            viewArea.top + Math.round(viewArea.width() / picture));
                }
            }
            view.setCrop(src[0], src[1], src[2], src[3], dst);
        } else {
            view.setCrop(0, 0, 0, 0, new Rect());
        }
        applyPaneRegion(activity, view);
        updateSplitHandle(activity);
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
            // The Server view's surface fills Studio's window and the screen shows its middle (fillCrop). When the
            // Server plugin has published its own layout ("server": true), its coordinates are already in full Server
            // ViewportSize (matching crop 1:1); only the legacy clientProfile fallback needs fillCrop.
            boolean serverProfile = input != null && (input.contains("\"server\": true") || input.contains("\"server\":true"));
            inputMenuOpen = input != null && (input.contains("\"menu\": true") || input.contains("\"menu\":true"));
            inputHasSel = input != null && (input.contains("\"sel\": true") || input.contains("\"sel\":true"));
            int[] inputCrop = crop;
            if (playReady && !chromeClient && crop != null && !serverProfile) {
                Rect shown = view.getAvailableRect();
                int shownH = outputDockedView(activity)
                        ? Math.max(dp(activity, 80), shown.height() - outputDockHeight(activity, shown)) : shown.height();
                inputCrop = fillCrop(crop, shown.width(), shownH);
            }
            // A panel's tab takes the script editor's gestures (a drag scrolls) in a play test too: as one mouse
            // contact there, Properties could not be scrolled.
            boolean hasTool = chromeTool != null && (!"select".equals(chromeTool) || (playReady && chromeClient));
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
            if (opening != null) StudioIdle.touched();   // wake Studio immediately while loading a place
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
        if ("parts".equals(command) || "insertobject".equals(command)
                || "act:material".equals(command) || "act:color".equals(command)) {
            menuHintUntil = android.os.SystemClock.uptimeMillis() + 1200;
        } else if ("act:back".equals(command)) {
            menuHintUntil = 0;
        }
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
            chromeTop.setElevation(dp(activity, 2));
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
        setLorieMargins(activity, dp(activity, TOP_DP + nameDp()), 0);
        applyToolsInset(activity);
    }

    /** The phone is on its side: height is what there is least of. */
    private static boolean wideBars(Context ctx) {
        return ctx.getResources().getConfiguration().orientation == android.content.res.Configuration.ORIENTATION_LANDSCAPE;
    }

    /** Upright the tools' row lies above the panel buttons; on its side they share one row, leaving the view that much. */
    private static void fitBottomBars(MainActivity activity) {
        // (The tools' row is the only bottom bar now, the same upright and on its side: nothing to refit.)
    }

    /** The phone turned: the bars laid out for it (the activity handles the change itself, so it is not recreated). */
    private static void rotated() {
        StudioIdle.touched();   // rotating counts as user activity so Studio doesn't stay paced during relayout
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
        applyPaneInset(activity);
        boolean bars = (!playReady && !playStarting) || playTabs();
        boolean clientTest = (playReady || playStarting) && chromeClient;   // (no tools row over the game's controls)
        int bottomInset = bars && bottomToolsShown ? dp(activity, TOOLS_DP) : 0;
        int ribbonH = ribbonShown() ? dp(activity, TOOLS_DP) : 0;
        // In Play Client, unfolding Home/Plugins also shows the document tab strip right below the ribbon; include
        // both in the top inset so the simulated-phone viewport readjusts cleanly below them (never covering Roblox's top bar).
        int toolsInset = ribbonH + (clientTest && ribbonShown() && playTabs() ? dp(activity, STRIP_DP) : 0);
        if (bottomInset != lastBottomInset) {
            lastBottomInset = bottomInset;
            activity.getLorieView().setExtraBottomInset(bottomInset);
            if (toolsInset == lastToolsInset) {
                applyMode(activity);
                applyCrop(activity);
            }
        }
        if (tabStrip != null) {   // the script tabs lie directly below the ribbon (or top bar when folded)
            FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) tabStrip.getLayoutParams();
            int wantTop = dp(activity, TOP_DP + nameDp()) + ribbonH;
            if (lp.topMargin != wantTop) {
                lp.topMargin = wantTop;
                tabStrip.setLayoutParams(lp);
            }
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
                + "|" + settings + "|" + settingsInFront + "|" + settingsKind + "|" + combinedShown(activity)
                + "|" + outputDocked(activity) + "|" + paneOn(activity) + paneOpen(activity);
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
            lp.rightMargin = activity.getLorieView() != null ? activity.getLorieView().getExtraRightInset() : 0;
            frame.addView(tabStrip, lp);
            tabStrip.setElevation(dp(activity, 2));
            // A panel or script is placed under the strip where it is laid out (belowStrip): moved (the ribbon opened
            // or folded), the picture follows once the strip has its new place.
            tabStrip.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> {
                if (t != ot || b != ob) {
                    applyCrop(activity);
                    // Posted out of onLayout: mutating paneView's children/LayoutParams mid-layout drops its
                    // requestLayout() pass, leaving the side pane's tab strip unmeasured (a black bar).
                    handler.post(() -> {
                        paneViewKey = null;   // (the side pane's tabs lie level with the strip: placed again with it)
                        updatePane(activity);
                    });
                }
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
        boolean placeActive = onDocument && !scriptShown;
        boolean outputInGroup = outputDocked(activity);
        View.OnClickListener openPlace = v -> {
            leaveSettings(activity);
            if (!onDocument || !"view".equals(chromeTab)) selectTab(activity, "view");
            if (!testing && (fromScript || scriptOpen) && editorCrop != null) {
                sendCommand(activity, "viewtab " + editorCrop[0] + " " + editorCrop[1]);
                tapTab(activity, "");
                showDocumentNow(activity, false);
            }
        };
        row.addView(tabKey("doctab:place", documentTab(activity, placeName != null ? placeName : "Place", "InsertableObjects/Dark/Standard/Place",
                placeActive, openPlace, null)));
        boolean groupedPair = combinedShown(activity);
        for (String panel : openPanels) {   // Explorer, Properties: Studio's own, each in its window
            if (inPane(activity, panel)) continue;   // (in the side pane, the phone on its side)
            boolean inGroup = groupedPair && pairTab(panel);
            boolean inOutGroup = outputInGroup && "output".equals(panel);
            boolean tabActive = inOutGroup ? placeActive
                    : (panel.equals(chromeTab) || (inGroup && pairTab(chromeTab))) && !settingsInFront;
            row.addView(tabKey("doctab:panel:" + panel, documentTab(activity, panelTitle(panel), "@" + panel,
                    tabActive, inOutGroup ? openPlace : v -> {
                        leaveSettings(activity);
                        if (!panel.equals(chromeTab)) selectTab(activity, panel);
                    },
                    v -> closePanelTab(activity, panel))));
        }
        if (settings)
            row.addView(tabKey("doctab:settings", documentTab(activity,
                    "assistant".equals(settingsKind) ? "Assistant Settings"
                            : settingsKind == null || "studio".equals(settingsKind) ? "Studio Settings" : settingsKind,
                    "assistant".equals(settingsKind) ? "@assistant" : "@settings", settingsInFront,
                    v -> frontSettings(activity), v -> closeSettings(activity))));
        String activeScriptId = null;
        for (int i = 0; i < tabs.length(); i++) {
            org.json.JSONObject t = tabs.optJSONObject(i);
            if (t == null) continue;
            String id = t.optString("id");
            boolean active = tabTapped != null ? id.equals(tabTapped) : t.optBoolean("active");
            if (active) {
                lastScriptTab = id;
                activeScriptId = id;
            }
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
        // The tab in front scrolled into sight: a panel, script or Settings tab opened off to the right stays visible.
        String front = settingsInFront ? "doctab:settings"
                : isPanelTab(chromeTab) ? "doctab:panel:" + chromeTab
                : (scriptShown && activeScriptId != null) ? "doctab:script:" + activeScriptId
                : "doctab:place";
        View frontTab = row.findViewWithTag(front);
        if (frontTab != null) {
            final android.widget.HorizontalScrollView strip = tabStrip;
            strip.post(() -> {
                int left = frontTab.getLeft(), right = frontTab.getRight(), x = strip.getScrollX(), w = strip.getWidth();
                if (left < x) strip.smoothScrollTo(left, 0);
                else if (right > x + w) strip.smoothScrollTo(right - w, 0);
            });
        }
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
        return bottomToolsShown && contentNotView() ? dp(activity, TOOLS_DP) : 0;
    }

    /** The tab in front is one of Studio's Luau panels (its lists are ScrollingFrames: StudioInput scrolls them by
     *  pixels through studiomenu.dll), not a Qt one (Properties, Output: a wheel notch is a line there). */
    public static boolean luauPanelTab() {
        String tab = chromeTab;
        return "toolbox".equals(tab) || "assets".equals(tab) || "assistant".equals(tab) || "comments".equals(tab)
                || "explorer".equals(tab) || "animation".equals(tab) || "accessory".equals(tab);
    }

    /** Whether X point Y on the current panel tab is inside Explorer (including the upper half when Explorer and
     *  Properties are combined into one window). */
    public static boolean explorerAt(float y) {
        if (pairTab(chromeTab) && combinedTop != null && combinedBottom != null)
            return y < splitPoint(combinedTop, combinedBottom);
        return "explorer".equals(chromeTab);
    }

    private static boolean isPanelTab(String tab) {
        return "explorer".equals(tab) || "properties".equals(tab) || "output".equals(tab)
                || "assistant".equals(tab) || "comments".equals(tab) || "toolbox".equals(tab) || "assets".equals(tab)
                || "animation".equals(tab) || "accessory".equals(tab);
    }

    /** A panel's caption in Studio and its place in the panel strip (fill.py TOOL_PANELS). */
    private static String panelName(String tab) {
        if ("explorer".equals(tab)) return "Explorer";
        if ("properties".equals(tab)) return "Properties";
        if ("assistant".equals(tab)) return "Assistant";
        if ("comments".equals(tab)) return "Comments";
        if ("toolbox".equals(tab)) return "Toolbox";
        if ("assets".equals(tab)) return "Asset Manager";
        if ("animation".equals(tab)) return "Animation Editor";
        if ("accessory".equals(tab)) return "Accessory Fitting Tool";
        return "Output";
    }

    /** The name on a panel's tab. */
    private static String panelTitle(String tab) {
        return panelName(tab);
    }

    /** Explorer and Properties combined (the user dropped one tab on the other's panel): Properties docked under
     *  Explorer in Explorer's window, as Studio does when a panel is dropped on another's lower edge
     *  (studiomenu.dll "tool combine"); both tabs then show that window. Kept for the next places ("runtime"
     *  preference panelsCombined). */
    private static Boolean panelsCombined;
    /** Combined in this Studio already (the next place's Studio starts with them apart). */
    private static boolean combinedMade;
    private static final String COMBINED_FILE = "studio-droid-combined";

    private static boolean combined(Context ctx) {
        if (panelsCombined == null)
            panelsCombined = ctx.getSharedPreferences("runtime", Context.MODE_PRIVATE).getBoolean("panelsCombined", false);
        return panelsCombined;
    }

    private static boolean pairTab(String tab) {
        return "explorer".equals(tab) || "properties".equals(tab);
    }

    /** The two tabs show their shared window: combined, and both open. */
    private static boolean combinedShown(Context ctx) {
        // (Not while either is in the side pane, the phone on its side: the pane has its own say.)
        if (ctx instanceof MainActivity && (inPane((MainActivity) ctx, "explorer") || inPane((MainActivity) ctx, "properties")))
            return false;
        return combined(ctx) && openPanels.contains("explorer") && openPanels.contains("properties");
    }

    /** fill.py leaves the panels NAMES ("Explorer|Properties") to the app while they share a window (COMBINED_FILE). */
    private static void writeCombinedFlag(String names) {
        MainActivity activity = themeActivity;
        if (activity == null) return;
        File flag = new File(XServerService.tmpDir(activity), COMBINED_FILE);
        if (names == null) {
            //noinspection ResultOfMethodCallIgnored
            flag.delete();
            return;
        }
        try {
            Files.write(flag.toPath(), names.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        } catch (IOException e) {
            Log.w(TAG, "cannot write the combined panels flag", e);
        }
    }

    /** Keep COMBINED_FILE in sync with every panel the app sizes/combines itself (Explorer/Properties and Output). */
    private static void syncCombinedFlag() {
        java.util.List<String> names = new java.util.ArrayList<>();
        if (combinedMade || paneMade) {
            if (paneMade && themeActivity != null && paneOpen(themeActivity).size() == 1) {
                names.add(panelName(paneOpen(themeActivity).get(0)));
            } else {
                names.add(panelName("explorer"));
                names.add(panelName("properties"));
            }
        }
        if (outputDockMade) names.add(panelName("output"));
        writeCombinedFlag(names.isEmpty() ? null : String.join("|", names));
    }

    /** The combined window's height last asked for (X pixels): the room's shape for its two panels. */
    private static volatile int combinedH;

    /** The panels' room in the chrome root's pixels: {left, top, right, bottom} (under the tab strip, down to the
     *  bottom bar, the tools' row's band included), or null before the picture is laid out. */
    private static float[] panelRoom(MainActivity activity) {
        FrameLayout frame = chromeRoot(activity);
        LorieView view = activity.getLorieView();
        if (frame == null || view == null) return null;
        Rect area = new Rect(view.getAvailableRect());
        area.bottom += toolsBand(activity);
        int top = belowStrip(view, area.top + (tabStrip != null ? dp(activity, STRIP_DP) : 0));
        int[] viewAt = new int[2], base = new int[2];
        view.getLocationInWindow(viewAt);
        frame.getLocationInWindow(base);
        return new float[] {viewAt[0] - base[0] + area.left, viewAt[1] - base[1] + top,
                viewAt[0] - base[0] + area.right, viewAt[1] - base[1] + area.bottom};
    }

    private static void setCombined(MainActivity activity, boolean on) {
        combinedH = 0;
        panelsCombined = on;
        activity.getSharedPreferences("runtime", Context.MODE_PRIVATE).edit().putBoolean("panelsCombined", on).apply();
        toolRects.clear();
        toolRechecked.clear();
        toolWanted = null;
        if (!on) splitPanels(activity);
    }

    /** Properties out of the window it shares with Explorer, back in its own place in the strip (fill.py's, panelPlace
     *  1), and fill.py's to place again. The preference stays as it is: reopened, the two are combined again. */
    private static void splitPanels(MainActivity activity) {
        toolRects.clear();
        toolRechecked.clear();
        toolWanted = null;
        if (combinedMade) {
            combinedMade = false;
            splitCentered = false;
            splitCenterAttempts = 0;
            syncCombinedFlag();
            int[] size = toolSize;
            if (size != null) {
                int place = panelPlace("properties"), rows = size.length > 5 ? size[5] : 1;
                int x = size[2] + place / rows * size[3], y = 4 + place % rows * (size.length > 4 ? size[4] : 0);
                // The tab's window asked for again once the split is done and Qt has laid the two apart: asked from
                // the start (timers at 0.7 and 2 s, before the split had even run on a slow phone), Explorer's answer
                // was its place in the shared window still (shown shrunk, its title bar showing, until another tab).
                TOOL_WINDOWS.execute(() -> {
                    PluginMenus.ask("tool split " + x + " " + y + " " + size[0] + " " + size[1] + " " + panelName("properties"));
                    for (long delay : new long[] {400, 1500})
                        handler.postDelayed(() -> {
                            if (!pairTab(chromeTab) || combinedShown(activity)) return;
                            toolWanted = null;
                            toolRects.clear();
                            syncToolWindow(activity);
                        }, delay);
                });
            }
        }
    }

    /** Explorer's and Properties' panels in their shared window (X pixels, the last "tool combine" answer). */
    private static volatile int[] combinedTop, combinedBottom;
    /** Whether the user is currently on the 3D viewport ("view") tab rather than a full-screen panel tab. */
    static boolean onViewTab() { return "view".equals(chromeTab); }

    /** Whether Qtitan's default ~35/65 Explorer/Properties split has been centered to 50/50 for this combine. */
    private static volatile boolean splitCentered;
    private static volatile int splitCenterAttempts;
    private static volatile int splitCenterGen;
    private static SplitHandle splitHandle;
    /** The splitter's X position a handle drag began at, and the X screen's scale of the room (X pixels per phone
     *  pixel down the room). */
    private static float splitDragX, splitDragY, splitScale;

    /** Whether the phone's keyboard is up: the view is panned under it then, and the dividers would float over the
     *  wrong rows (a rename in combined Explorer left the handle over Properties' Permissions). */
    private static boolean imeShown(View view) {
        if (view == null) return false;
        if (android.os.Build.VERSION.SDK_INT >= 30) {
            android.view.WindowInsets insets = view.getRootWindowInsets();
            return insets != null && insets.isVisible(android.view.WindowInsets.Type.ime());
        }
        Rect shown = new Rect();
        view.getWindowVisibleDisplayFrame(shown);
        return shown.height() < view.getRootView().getHeight() * 0.8f;
    }

    private static boolean imeWatched;
    private static boolean imeWas;

    /** The dividers follow the keyboard: away while it is up, back (and placed again) when it goes. */
    private static void watchIme(MainActivity activity, FrameLayout frame) {
        if (imeWatched) return;
        imeWatched = true;
        frame.getViewTreeObserver().addOnGlobalLayoutListener(() -> {
            boolean shown = imeShown(frame);
            if (shown == imeWas) return;
            imeWas = shown;
            updateSplitHandle(activity);
            updatePaneHandle(activity);
            updateOutputHandle(activity);
        });
    }

    /** Y coordinate (X pixels) of Qtitan's splitter between TOP (Explorer) and BOTTOM (Properties). Qt hides
     *  Properties' title bar asynchronously; before that layout pass runs, bottom[1] is still ~25-30 X px below
     *  Explorer, which would place the midpoint below Filter Properties once Qt collapses the bar. */
    private static float splitPoint(int[] top, int[] bottom) {
        int end = top[1] + top[3];
        int gap = bottom[1] - end;
        return gap > 14 ? end + 3f : (end + bottom[1]) / 2f;
    }

    /** The handle over Studio's splitter between combined Explorer and Properties: shown with them, else away. */
    private static void updateSplitHandle(MainActivity activity) {
        activity.runOnUiThread(() -> {
            FrameLayout frame = chromeRoot(activity);
            LorieView view = activity.getLorieView();
            if (frame != null) watchIme(activity, frame);
            int[] crop = toolCrop, a = combinedTop, b = combinedBottom;
            boolean show = frame != null && view != null && crop != null && a != null && b != null && crop[3] > 0
                    && pairTab(chromeTab) && combinedShown(activity) && !settingsFront() && enabled && !signingIn
                    && !(playStarting && !playReady) && pluginPanel == null && !imeShown(frame)
                    && (panelLoading == null || panelLoading.getVisibility() != View.VISIBLE);   // (not over the loader)
            if (!show) {
                if (splitHandle != null && splitHandle.getVisibility() != View.GONE) splitHandle.setVisibility(View.GONE);
                return;
            }
            // Map through LorieView's actual drawn viewport/source rect (not panelRoom height), so the handle stays
            // aligned above Filter Properties even when the panel is aspect-fitted or the ribbon folds.
            Rect vp = view.getInputViewport();
            float[] mapped = new float[2];
            float splitY = splitPoint(a, b);
            if (vp.width() <= 0 || vp.height() <= 0 || !view.screenToView(crop[0], splitY, mapped)) {
                if (splitHandle != null && splitHandle.getVisibility() != View.GONE) splitHandle.setVisibility(View.GONE);
                return;
            }
            if (splitHandle == null || splitHandle.getParent() != frame) {
                if (splitHandle != null && splitHandle.getParent() instanceof ViewGroup)
                    ((ViewGroup) splitHandle.getParent()).removeView(splitHandle);
                splitHandle = new SplitHandle(activity);
                splitHandle.setElevation(dp(activity, 2));
                frame.addView(splitHandle, new FrameLayout.LayoutParams(1, 1));
                splitHandle.setListener((down, dy, up) -> splitDrag(activity, down, dy, up));
            }
            splitHandle.setDark(!Boolean.FALSE.equals(themeDark));
            splitHandle.setBarThickness(8f);
            int[] viewAt = new int[2], base = new int[2];
            view.getLocationInWindow(viewAt);
            frame.getLocationInWindow(base);
            float phoneY = viewAt[1] - base[1] + mapped[1];
            int h = dp(activity, 28);
            FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(vp.width(), h, Gravity.TOP | Gravity.START);
            lp.leftMargin = viewAt[0] - base[0] + vp.left;
            lp.topMargin = Math.round(phoneY - h / 2f);
            FrameLayout.LayoutParams old = (FrameLayout.LayoutParams) splitHandle.getLayoutParams();
            if (old.width != lp.width || old.height != lp.height || old.leftMargin != lp.leftMargin || old.topMargin != lp.topMargin)
                splitHandle.setLayoutParams(lp);
            splitHandle.setTranslationY(0);
            if (splitHandle.getVisibility() != View.VISIBLE) splitHandle.setVisibility(View.VISIBLE);
        });
    }

    /** Drags Qtitan's splitter once to the preferred ~52.5/47.5 Explorer/Properties split when first combined
     *  (matches the user's preferred ratio and keeps Explorer's Suggested Filters dropdown clear of Filter Properties). */
    private static void centerCombinedSplitter(MainActivity activity, int[] rect, int[] top, int[] bottom, Runnable recheck) {
        LorieView view = activity.getLorieView();
        if (view == null || rect == null || top == null || bottom == null || rect[3] < 160) return;
        float curY = splitPoint(top, bottom);
        float midY = rect[1] + rect[3] * 0.525f;
        if (Math.abs(curY - midY) <= 8f) {
            splitCentered = true;
            return;
        }
        if (splitCenterAttempts >= 2) {
            splitCentered = true;
            return;
        }
        splitCenterAttempts++;
        splitCentered = true;   // prevent concurrent attempts while this drag is in flight
        final int gen = ++splitCenterGen;
        float midX = rect[0] + rect[2] / 2f;
        handler.postDelayed(() -> {
            if (gen != splitCenterGen || activity.isDestroyed() || !combinedMade
                    || PluginMenus.showing() || DialogTaps.active()) return;
            view.sendMouseEvent(midX, curY, InputStub.BUTTON_UNDEFINED, false, false);
            handler.postDelayed(() -> {
                if (gen != splitCenterGen || activity.isDestroyed() || !combinedMade
                        || PluginMenus.showing() || DialogTaps.active()) return;
                view.sendMouseEvent(midX, curY, InputStub.BUTTON_LEFT, true, false);
                int steps = 4;
                for (int i = 1; i <= steps; i++) {
                    final float sy = curY + (midY - curY) * (i / (float) steps);
                    handler.postDelayed(() -> {
                        if (gen == splitCenterGen && !activity.isDestroyed() && combinedMade)
                            view.sendMouseEvent(midX, sy, InputStub.BUTTON_UNDEFINED, false, false);
                    }, 50L + i * 40L);
                }
                handler.postDelayed(() -> {
                    if (gen != splitCenterGen || activity.isDestroyed()) return;
                    view.sendMouseEvent(midX, midY, InputStub.BUTTON_LEFT, false, false);
                    handler.postDelayed(() -> {
                        if (gen != splitCenterGen || activity.isDestroyed()) return;
                        if (splitCenterAttempts < 2) splitCentered = false;   // allow 1 retry if Qtitan ignored it
                        recheck.run();
                    }, 280);
                }, 50L + steps * 40L + 60L);
            }, 80);
        }, 350);
    }

    /** The handle dragged: Studio's splitter pressed with the mouse, moved with the finger, let go (its new place asked
     *  for after). */
    private static void splitDrag(MainActivity activity, boolean down, float dy, boolean up) {
        LorieView view = activity.getLorieView();
        int[] crop = toolCrop, a = combinedTop, b = combinedBottom;
        if (view == null || crop == null || a == null || b == null) return;
        Rect vp = view.getInputViewport();
        android.graphics.RectF src = view.getInputSourceRect();
        if (vp.height() <= 0 || src.height() <= 0) return;
        if (down) {
            splitCentered = true;
            splitCenterGen++;
            splitDragX = crop[0] + crop[2] / 2f;
            splitDragY = splitPoint(a, b);
            splitScale = src.height() / Math.max(1f, vp.height());
            view.sendMouseEvent(splitDragX, splitDragY, InputStub.BUTTON_UNDEFINED, false, false);
            view.sendMouseEvent(splitDragX, splitDragY, InputStub.BUTTON_LEFT, true, false);
            return;
        }
        // Kept off the edges: a panel never squeezed to nothing.
        float y = Math.max(crop[1] + 60, Math.min(crop[1] + crop[3] - 60, splitDragY + dy * splitScale));
        view.sendMouseEvent(splitDragX, y, InputStub.BUTTON_UNDEFINED, false, false);
        if (splitHandle != null) splitHandle.setTranslationY((y - splitDragY) / splitScale);
        if (up) {
            view.sendMouseEvent(splitDragX, y, InputStub.BUTTON_LEFT, false, false);
            // Where Studio put the splitter (and the panels): asked again, the handle placed over it.
            handler.postDelayed(() -> {
                toolWanted = null;
                toolRects.clear();
                syncToolWindow(activity);
            }, 250);
        }
    }

    private static int panelPlace(String tab) {
        if ("explorer".equals(tab)) return 0;
        if ("properties".equals(tab)) return 1;
        if ("assistant".equals(tab)) return 3;
        if ("comments".equals(tab)) return 4;
        if ("toolbox".equals(tab)) return 5;
        if ("assets".equals(tab)) return 6;
        if ("animation".equals(tab)) return 4;   // shares slot 4 with Comments (kept in 4 columns for landscape)
        if ("accessory".equals(tab)) return 6;   // shares slot 6 with Asset Manager
        return 2;
    }

    /** Another panel tab that shares TAB's strip slot (hidden before TAB opens so their windows never overlap). */
    private static String sharedSlotPeer(String tab) {
        if ("animation".equals(tab)) return "comments";
        if ("comments".equals(tab)) return "animation";
        if ("accessory".equals(tab)) return "assets";
        if ("assets".equals(tab)) return "accessory";
        return null;
    }

    /** What the screen shows: "view" (the place, or the script Studio has in front), a panel, the output. */
    private static void selectTab(MainActivity activity, String tab) {
        if ("output".equals(tab) && outputDocked(activity)) {
            tab = "view";
            if (!playReady && !playStarting && (scriptOpen || Boolean.TRUE.equals(scriptShownNow)) && editorCrop != null) {
                sendCommand(activity, "viewtab " + editorCrop[0] + " " + editorCrop[1]);
                tapTab(activity, "");
                showDocumentNow(activity, false);
            }
        }
        chromeTab = tab;
        sendCommand(activity, "tab:" + tab);
        updateChrome(activity);
        syncToolWindow(activity);
        updateTabStrip(activity);
        if (outputDocked(activity)) applyMode(activity);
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
        if (pairTab(tab) && combinedShown(activity)) splitPanels(activity);   // (the other one stays, on its own)
        boolean wasOutDock = "output".equals(tab) && outputDocked(activity);
        openPanels.remove(tab);
        if (wasOutDock) outputDockOff(activity, false);
        if (tab.equals(chromeTab)) selectTab(activity, "view");
        else {
            updateTabStrip(activity);
            if (wasOutDock) {
                applyMode(activity);
                applyCrop(activity);
            }
        }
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

    /** Which visual group TAG currently belongs to ("pair" for Explorer+Properties, "viewout" for Place+Output). */
    private static String tabGroupOf(MainActivity activity, String tag) {
        if (combinedShown(activity) && ("doctab:panel:explorer".equals(tag) || "doctab:panel:properties".equals(tag)))
            return "pair";
        if (outputDocked(activity) && ("doctab:place".equals(tag) || "doctab:panel:output".equals(tag)))
            return "viewout";
        return null;
    }

    private static void keepAdjacent(java.util.List<View> tabs, String firstKey, String secondKey) {
        int i1 = -1, i2 = -1;
        for (int i = 0; i < tabs.size(); i++) {
            String t = String.valueOf(tabs.get(i).getTag());
            if (firstKey.equals(t)) i1 = i;
            else if (secondKey.equals(t)) i2 = i;
        }
        if (i1 >= 0 && i2 >= 0 && Math.abs(i1 - i2) > 1) {
            View second = tabs.remove(i2);
            tabs.add(i2 < i1 ? i1 : i1 + 1, second);
        }
    }

    private static boolean isPulledOutOfGroup(MainActivity activity, LinearLayout row, View v, String partnerKey, float endTx) {
        int myIdx = row.indexOfChild(v), partnerIdx = -1;
        for (int k = 0; k < row.getChildCount(); k++)
            if (partnerKey.equals(String.valueOf(row.getChildAt(k).getTag()))) partnerIdx = k;
        boolean pulledOut = partnerIdx >= 0 && ((myIdx > partnerIdx && endTx > dp(activity, 40))
                || (myIdx < partnerIdx && endTx < -dp(activity, 40)));
        return partnerIdx >= 0 && (Math.abs(myIdx - partnerIdx) > 1 || pulledOut);
    }

    private static void orderTabs(MainActivity activity, LinearLayout row) {
        java.util.List<View> tabs = new java.util.ArrayList<>();
        for (int i = 0; i < row.getChildCount(); i++) tabs.add(row.getChildAt(i));
        tabs.sort(java.util.Comparator.comparingInt(v -> {   // (stable: the others keep their order)
            int at = tabOrder.indexOf(String.valueOf(v.getTag()));
            return at < 0 ? Integer.MAX_VALUE : at;
        }));
        if (outputDocked(activity)) keepAdjacent(tabs, "doctab:place", "doctab:panel:output");
        if (combinedShown(activity)) keepAdjacent(tabs, "doctab:panel:explorer", "doctab:panel:properties");
        row.removeAllViews();
        for (int i = 0; i < tabs.size(); i++) {
            View tab = tabs.get(i);
            String g = tabGroupOf(activity, String.valueOf(tab.getTag()));
            int pos = 0;
            if (g != null) {
                boolean sameLeft = i > 0 && g.equals(tabGroupOf(activity, String.valueOf(tabs.get(i - 1).getTag())));
                boolean sameRight = i + 1 < tabs.size() && g.equals(tabGroupOf(activity, String.valueOf(tabs.get(i + 1).getTag())));
                pos = sameLeft && sameRight ? 3 : sameRight ? 1 : sameLeft ? 2 : 0;
            }
            applyTabLook(activity, tab, tab.isSelected(), pos);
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
                        // Explorer's or Properties' tab dragged down off the strip, over the panels: Studio's drop
                        // preview where it would go (the other one's lower or upper half: combined; combined already,
                        // the whole room as a tab: apart again). Back on the strip, it only moves along it again.
                        if (paneDragOver(activity, v, e.getRawX())) return true;
                        if (dockDragOver(activity, v, e.getRawY())) return true;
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
                        String drop = e.getActionMasked() == android.view.MotionEvent.ACTION_UP ? dockDrop : null;
                        float endTx = v.getTranslationX();
                        hideDockPreview();
                        if ("pane".equals(drop)) {   // into the side pane
                            String dragged = String.valueOf(v.getTag()).substring("doctab:panel:".length());
                            paneTabs(activity).add(dragged);
                            savePaneTabs(activity);
                            paneWanted = null;
                            if (dragged.equals(chromeTab)) selectTab(activity, "view");
                            v.setTranslationX(0);
                            v.setElevation(0);
                            v.setAlpha(1f);
                            tabDrag = null;
                            tabStripKey = null;
                            applyPaneInset(activity);
                            updateTabStrip(activity);
                            return true;
                        }
                        String tag = String.valueOf(v.getTag());
                        String dragged = tag.startsWith("doctab:panel:") ? tag.substring("doctab:panel:".length()) : null;
                        // Dragging a tab out of a combined group along the strip (past another tab, or pulled past
                        // the group's outer edge into empty strip space) separates the group and remembers it.
                        boolean separatedByGroupDrag = false, separatedOutputDrag = false;
                        if (e.getActionMasked() == android.view.MotionEvent.ACTION_UP && drop == null) {
                            if (dragged != null && pairTab(dragged) && combinedShown(activity)) {
                                String partnerKey = "doctab:panel:" + ("explorer".equals(dragged) ? "properties" : "explorer");
                                separatedByGroupDrag = isPulledOutOfGroup(activity, row, v, partnerKey, endTx);
                            } else if (outputDocked(activity) && ("doctab:panel:output".equals(tag) || "doctab:place".equals(tag))) {
                                String partnerKey = "doctab:place".equals(tag) ? "doctab:panel:output" : "doctab:place";
                                separatedOutputDrag = isPulledOutOfGroup(activity, row, v, partnerKey, endTx);
                            }
                        }
                        v.setTranslationX(0);
                        v.setElevation(0);
                        v.setAlpha(1f);
                        tabDrag = null;
                        tabOrder.clear();
                        for (int k = 0; k < row.getChildCount(); k++) tabOrder.add(String.valueOf(row.getChildAt(k).getTag()));
                        if ("combine".equals(drop) && dragged != null) {
                            setCombined(activity, true);
                            chromeTab = "";   // (chosen again below: the combined window asked for)
                            selectTab(activity, dragged);
                        } else if (("split".equals(drop) || separatedByGroupDrag) && dragged != null) {
                            setCombined(activity, false);
                            chromeTab = "";
                            selectTab(activity, dragged);
                        } else if ("output_dock".equals(drop)) {
                            setOutputGrouped(activity, true);
                            if (!playReady && !playStarting && (scriptOpen || Boolean.TRUE.equals(scriptShownNow)) && editorCrop != null) {
                                sendCommand(activity, "viewtab " + editorCrop[0] + " " + editorCrop[1]);
                                tapTab(activity, "");
                                showDocumentNow(activity, false);
                            }
                            selectTab(activity, "view");
                        } else if ("output_split".equals(drop) || separatedOutputDrag) {
                            setOutputGrouped(activity, false);
                            if ("doctab:panel:output".equals(tag)) {
                                chromeTab = "";
                                selectTab(activity, "output");
                            }
                        }
                        tabStripKey = null;
                        updateTabStrip(activity);
                        return true;
                }
                return true;
            }
        });
    }

    private static DockPreview dockPreview;
    /** What letting go of the held tab does now: "combine", "split", or null (it only moves along the strip). */
    private static String dockDrop;

    /** The held tab V at RAW_Y: over the panels or viewport (below the strip) it is a dock drag, and Studio's preview is shown. */
    private static boolean dockDragOver(MainActivity activity, View v, float rawY) {
        String key = String.valueOf(v.getTag());
        String dragged = key.startsWith("doctab:panel:") ? key.substring("doctab:panel:".length()) : null;
        if ("output".equals(dragged)) {
            if (!openPanels.contains("output") || tabStrip == null) {
                hideDockPreview();
                return false;
            }
            int[] at = new int[2];
            tabStrip.getLocationOnScreen(at);
            if (rawY < at[1] + tabStrip.getHeight() + dp(activity, 16)) {
                hideDockPreview();
                return false;
            }
            boolean together = outputDocked(activity);
            if (!together && !"view".equals(chromeTab)) selectTab(activity, "view");
            FrameLayout frame = chromeRoot(activity);
            LorieView view = activity.getLorieView();
            if (frame == null || view == null) return true;
            Rect area = view.getAvailableRect();
            int[] viewAt = new int[2], base = new int[2];
            view.getLocationInWindow(viewAt);
            frame.getLocationInWindow(base);
            float x0 = viewAt[0] - base[0] + area.left;
            float y0 = viewAt[1] - base[1] + area.top + (tabStrip != null ? dp(activity, STRIP_DP) : 0);
            float x1 = viewAt[0] - base[0] + area.right;
            float y1 = viewAt[1] - base[1] + area.bottom;
            int[] size = toolSize;
            float scale = size != null && size[0] > 100 ? (x1 - x0) / (float) (size[0] - 2) : dp(activity, 1);
            ensureDockPreview(activity, frame);
            if (together) {
                dockDrop = "output_split";
                dockPreview.show(x0, y0, x1, y1 + toolsBand(activity), true, scale);
            } else {
                dockDrop = "output_dock";
                int outH = outputDockHeight(activity, area);
                dockPreview.show(x0, Math.max(y0, y1 - outH), x1, y1, false, scale);
            }
            return true;
        }
        boolean both = openPanels.contains("explorer") && openPanels.contains("properties");
        if (dragged == null || !pairTab(dragged) || !both || tabStrip == null || (playStarting && !playReady)) {
            hideDockPreview();
            return false;
        }
        int[] at = new int[2];
        tabStrip.getLocationOnScreen(at);
        if (rawY < at[1] + tabStrip.getHeight() + dp(activity, 16)) {
            hideDockPreview();
            return false;
        }
        boolean together = combinedShown(activity);
        if (!together) {
            // The panel it is dropped on is shown under it (as Studio's window it is dragged over).
            String other = "explorer".equals(dragged) ? "properties" : "explorer";
            if (!other.equals(chromeTab)) selectTab(activity, other);
        }
        FrameLayout frame = chromeRoot(activity);
        float[] room = panelRoom(activity);
        if (frame == null || room == null) return true;
        float x0 = room[0], y0 = room[1], x1 = room[2], y1 = room[3];
        int[] size = toolSize;
        float scale = size != null && size[0] > 100 ? (x1 - x0) / (float) (size[0] - 2) : dp(activity, 1);
        if (dockPreview == null || dockPreview.getParent() != frame) {
            if (dockPreview != null && dockPreview.getParent() instanceof ViewGroup)
                ((ViewGroup) dockPreview.getParent()).removeView(dockPreview);
            dockPreview = new DockPreview(activity);
            dockPreview.setElevation(dp(activity, 3));
            frame.addView(dockPreview, new FrameLayout.LayoutParams(-1, -1));
        }
        if (together) {
            dockDrop = "split";
            dockPreview.show(x0, y0, x1, y1, true, scale);
        } else {
            dockDrop = "combine";
            float middle = (y0 + y1) / 2f;
            // Explorer always on top, Properties under it: where the dragged one goes.
            if ("properties".equals(dragged)) dockPreview.show(x0, middle, x1, y1, false, scale);
            else dockPreview.show(x0, y0, x1, middle, false, scale);
        }
        return true;
    }

    private static void hideDockPreview() {
        dockDrop = null;
        if (dockPreview != null) dockPreview.hide();
    }

    // ---- The side pane (the phone on its side) -------------------------------------------------------------------
    // Explorer and Properties beside the 3D view, right of it, in a pane with tabs of its own, as Studio on a desktop:
    // turned, the phone's width has room for both. Their window (combined: Explorer over Properties, as "tool combine"
    // makes it) is drawn there as a renderer region, made the pane's shape (fill.py leaves it to the app: COMBINED_FILE),
    // and touches on it go to it as on a panel's tab (StudioInput: paneInput). A pane tab dragged onto the main strip
    // goes there (an ordinary tab again); Explorer's or Properties' tab dragged onto the pane comes back. Upright, there
    // is no pane: its tabs are main tabs as before.

    /** Panels kept in the pane ("runtime" preference paneTabs): Explorer and Properties unless moved out. */
    private static java.util.LinkedHashSet<String> paneTabs;
    private static FrameLayout paneView;
    private static View paneDragView;   // a pane tab held (the pane is not rebuilt under it)
    private static String paneViewKey;
    /** The pane tab chosen (both Explorer and Properties there: their one window, both lit). */
    private static String paneTab = "explorer";
    /** Shown in the pane: the X rectangle (panels' answer) and where it is drawn (LorieView pixels). */
    private static volatile int[] paneSrc;
    private static volatile Rect paneDst;
    private static volatile int[] paneTopRect, paneBottomRect;
    private static String paneWanted;
    private static boolean paneRegion, paneMade, paneCombinedMade;
    private static volatile int paneAskH;
    private static int paneShapeKey;
    private static final java.util.Set<String> paneRechecked = new java.util.HashSet<>();
    private static final int PANE_X_WIDTH = 360, PANE_X_MIN_H = 440;   // X pixels across the pane's window (Studio's own Explorer width)

    private static java.util.LinkedHashSet<String> paneTabs(Context ctx) {
        if (paneTabs == null) {
            paneTabs = new java.util.LinkedHashSet<>();
            String saved = ctx.getSharedPreferences("runtime", Context.MODE_PRIVATE).getString("paneTabs", "explorer,properties");
            for (String t : saved.split(",")) if (pairTab(t)) paneTabs.add(t);
        }
        return paneTabs;
    }

    private static void savePaneTabs(Context ctx) {
        ctx.getSharedPreferences("runtime", Context.MODE_PRIVATE).edit().putString("paneTabs", String.join(",", paneTabs(ctx))).apply();
    }

    /** The pane's open panels, in order (Explorer first). */
    private static java.util.List<String> paneOpen(Context ctx) {
        java.util.List<String> out = new java.util.ArrayList<>();
        for (String t : new String[] {"explorer", "properties"})
            if (paneTabs(ctx).contains(t) && openPanels.contains(t)) out.add(t);
        return out;
    }

    private static boolean paneOn(MainActivity activity) {
        return enabled && !signingIn && uiReady && !playReady && !playStarting && wideBars(activity)
                && !paneOpen(activity).isEmpty();
    }

    private static boolean inPane(MainActivity activity, String tab) {
        return paneOn(activity) && paneOpen(activity).contains(tab);
    }

    private static int paneWidth(MainActivity activity) {
        FrameLayout frame = chromeRoot(activity);
        return frame == null ? 0 : Math.round(frame.getWidth() * 0.36f);
    }

    /** The picture's right side given to the pane (or back), the main tabs fitted beside it. */
    private static void applyPaneInset(MainActivity activity) {
        // (Called from applyToolsInset, which also runs on the app's watcher threads: the pane's views are added and
        // removed here, and changed off the main thread during a layout that crashed the app as a play test began.)
        if (android.os.Looper.myLooper() != android.os.Looper.getMainLooper()) {
            handler.post(() -> applyPaneInset(activity));
            return;
        }
        boolean on = paneOn(activity);
        LorieView view = activity.getLorieView();
        if (view == null) return;
        int want = on ? paneWidth(activity) : 0;
        if (on && pairTab(chromeTab) && inPane(activity, chromeTab)) {   // (its window is the pane's now)
            chromeTab = "view";
            sendCommand(activity, "tab:view");
        }
        if (view.getExtraRightInset() != want) {
            view.setExtraRightInset(want);
            if (tabStrip != null && tabStrip.getLayoutParams() instanceof FrameLayout.LayoutParams) {
                FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) tabStrip.getLayoutParams();
                lp.rightMargin = want;
                tabStrip.setLayoutParams(lp);
            }
            if (!on) paneOff(activity);
            tabStripKey = null;
            applyMode(activity);
            applyCrop(activity);
        }
        updatePane(activity);
    }

    /** The pane gone (upright, or its last tab moved out): its panels fill.py's to place again, apart unless the main
     *  tabs have them combined. */
    private static void paneOff(MainActivity activity) {
        paneSrc = null;
        paneDst = null;
        paneWanted = null;
        paneAskH = 0;
        if (paneMade) {
            paneMade = false;
            syncCombinedFlag();
            if (paneCombinedMade && !combinedShown(activity)) {
                paneCombinedMade = false;
                int[] size = toolSize;
                if (size != null) {
                    int place = panelPlace("properties"), rows = size.length > 5 ? size[5] : 1;
                    int x = size[2] + place / rows * size[3], y = 4 + place % rows * (size.length > 4 ? size[4] : 0);
                    TOOL_WINDOWS.execute(() -> PluginMenus.ask("tool split " + x + " " + y + " " + size[0] + " "
                            + size[1] + " " + panelName("properties")));
                }
            }
            paneCombinedMade = false;
            combinedMade = false;
            toolRects.clear();
            toolWanted = null;
        }
        if (paneView != null) paneView.setVisibility(View.GONE);
        paneViewKey = null;
    }

    /** The pane's area in the chrome root: {left, top, right, bottom}, its tab strip at the top. */
    private static int[] paneBox(MainActivity activity) {
        FrameLayout frame = chromeRoot(activity);
        LorieView view = activity.getLorieView();
        if (frame == null || view == null) return null;
        Rect area = view.getAvailableRect();
        int[] viewAt = new int[2], base = new int[2];
        view.getLocationInWindow(viewAt);
        frame.getLocationInWindow(base);
        int top = viewAt[1] - base[1] + area.top;
        // (Over the tab strip's row too: the pane's own tabs lie there, level with the main ones.)
        // (From the strip's own top, not the higher of the two: the ribbon shown again before the strip moved down
        // kept the pane up behind the ribbon, its tabs a black bar.)
        if (tabStrip != null && tabStrip.getParent() == frame && tabStrip.getHeight() > 0) top = tabStrip.getTop();
        int bottom = viewAt[1] - base[1] + area.bottom + toolsBand(activity);
        return new int[] {frame.getWidth() - paneWidth(activity), top, frame.getWidth(), bottom};
    }

    /** The pane's tabs and frame, and its window asked for. */
    private static void updatePane(MainActivity activity) {
        if (android.os.Looper.myLooper() != android.os.Looper.getMainLooper()) {
            handler.post(() -> updatePane(activity));
            return;
        }
        FrameLayout frame = chromeRoot(activity);
        if ((frame != null && frame.isInLayout()) || (paneView != null && paneView.isInLayout())) {
            handler.post(() -> updatePane(activity));
            return;
        }
        if (!paneOn(activity) || frame == null) {
            if (paneView != null && paneView.getVisibility() != View.GONE) paneView.setVisibility(View.GONE);
            return;
        }
        int[] box = paneBox(activity);
        if (box == null) return;
        if (paneView == null || paneView.getParent() != frame) {
            if (paneView != null && paneView.getParent() instanceof ViewGroup)
                ((ViewGroup) paneView.getParent()).removeView(paneView);
            paneView = new FrameLayout(activity);
            paneView.setElevation(dp(activity, 2));
            frame.addView(paneView, new FrameLayout.LayoutParams(1, 1));
        }
        java.util.List<String> open0 = paneOpen(activity);
        if (!open0.contains(paneTab)) paneTab = open0.get(0);
        String viewKey = java.util.Arrays.toString(box) + open0 + paneTab + themeDark;
        if (paneDragView != null || (viewKey.equals(paneViewKey) && paneView.getVisibility() == View.VISIBLE)) {
            syncPaneWindow(activity, box);
            return;
        }
        paneViewKey = viewKey;
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(box[2] - box[0], dp(activity, STRIP_DP), Gravity.TOP | Gravity.START);
        lp.leftMargin = box[0];
        lp.topMargin = box[1];
        paneView.setLayoutParams(lp);
        paneView.setVisibility(View.VISIBLE);
        paneView.removeAllViews();
        // Its tab strip (the panels' window is the region under it), a line down its left edge.
        android.widget.HorizontalScrollView strip = new android.widget.HorizontalScrollView(activity);
        strip.setHorizontalScrollBarEnabled(false);
        strip.setFillViewport(true);
        strip.setBackgroundColor(C_TABBAR);
        LinearLayout row = new LinearLayout(activity);
        row.setOrientation(LinearLayout.HORIZONTAL);
        strip.addView(row, new FrameLayout.LayoutParams(-2, -1));
        java.util.List<String> open = paneOpen(activity);
        if (!open.contains(paneTab)) paneTab = open.get(0);
        boolean both = open.size() == 2;
        for (int idx = 0; idx < open.size(); idx++) {
            String panel = open.get(idx);
            boolean activeTab = both || panel.equals(paneTab);
            View tab = documentTab(activity, panelTitle(panel), "@" + panel, activeTab, v -> {
                paneTab = panel;
                updatePane(activity);
            }, v -> closePanelTab(activity, panel));
            if (both) applyTabLook(activity, tab, activeTab, idx == 0 ? 1 : 2);
            tab.setTag("doctab:panel:" + panel);
            paneDraggable(activity, tab, panel);
            row.addView(tab);
        }
        paneView.addView(strip, new FrameLayout.LayoutParams(-1, -1));
        View edge = new View(activity);
        edge.setBackgroundColor(C_BORDER);
        paneView.addView(edge, new FrameLayout.LayoutParams(dp(activity, 1), -1, Gravity.START));
        syncPaneWindow(activity, box);
    }

    /** The pane's panels' window: the pane's shape at Explorer's place in the strip (combined when both are there). */
    private static void syncPaneWindow(MainActivity activity, int[] box) {
        int[] size = toolSize;
        LorieView view = activity.getLorieView();
        if (size == null || view == null) return;
        java.util.List<String> open = paneOpen(activity);
        boolean both = open.size() == 2;
        String names = both ? panelName("explorer") + "|" + panelName("properties") : panelName(both ? "explorer" : paneTab);
        float dstW = box[2] - box[0] - dp(activity, 1), dstH = box[3] - box[1] - dp(activity, STRIP_DP);
        if (dstW < 50 || dstH < 50) return;
        // Tall enough for both panels in Studio's pixels (stacked below ~400 they fold away and the DLL has no
        // picture to give), then as wide as the pane's shape asks, kept inside its column of the strip (Output's
        // window is the next one over). The phone's landscape pane is short: drawn smaller than the main tabs.
        int h = Math.max(both ? PANE_X_MIN_H : 300, Math.round(PANE_X_WIDTH * dstH / dstW));
        // The pane's shape changed (the ribbon folded or shown): its old corrected height no longer fits it.
        int shapeKey = Math.round(dstW) * 10000 + Math.round(dstH);
        if (shapeKey != paneShapeKey) {
            paneShapeKey = shapeKey;
            paneAskH = 0;
        }
        int w = Math.max(PANE_X_WIDTH, Math.min(size[3] - 8, Math.round(h * dstW / dstH)));
        String key = names + " " + w + " " + h + " " + size[2];
        // Where the region goes (LorieView pixels): the pane under its strip.
        int[] viewAt = new int[2], base = new int[2];
        view.getLocationInWindow(viewAt);
        FrameLayout frame = chromeRoot(activity);
        if (frame != null) frame.getLocationInWindow(base);
        int left = box[0] + dp(activity, 1) - (viewAt[0] - base[0]), top = box[1] + dp(activity, STRIP_DP) - (viewAt[1] - base[1]);
        Rect room = new Rect(left, top, left + Math.round(dstW), top + Math.round(dstH));
        if (key.equals(paneWanted)) {
            if (paneSrc != null) placePaneRegion(activity, room);
            return;
        }
        paneWanted = key;
        int x = size[2], y = 4;   // Explorer's place (panelPlace 0)
        float shape = dstH / dstW;
        TOOL_WINDOWS.execute(() -> {
            if (!key.equals(paneWanted)) return;
            if (!paneMade) {
                paneMade = true;
                combinedMade = false;
            }
            syncCombinedFlag();
            org.json.JSONObject r;
            if (both) {
                int askH = paneAskH > 100 ? paneAskH : h;
                r = PluginMenus.ask("tool combine " + x + " " + y + " " + w + " " + askH + " " + names);
                for (int round = 0; round < 3; round++) {   // the two panels the pane's shape (as syncToolWindow)
                    org.json.JSONArray got = r != null && r.optBoolean("ok") ? r.optJSONArray("rect") : null;
                    if (got == null || got.length() != 4 || got.optInt(2) < 100) break;
                    org.json.JSONArray a0 = r.optJSONArray("top"), b0 = r.optJSONArray("bottom");
                    boolean barPending = a0 != null && b0 != null && a0.length() == 4 && b0.length() == 4
                            && b0.optInt(1) - (a0.optInt(1) + a0.optInt(3)) > 14;
                    int off = Math.round(got.optInt(2) * shape) - got.optInt(3);
                    if (Math.abs(off) <= 2 && !barPending) break;
                    // Never below what Studio needs for the two stacked (the correction once took it to 200: both
                    // panels crushed, rows hidden, checkboxes stretched); the drawn shape then letterboxes instead.
                    int next = Math.max(PANE_X_MIN_H, askH + off);
                    if (next == askH && !barPending) break;
                    askH = next;
                    paneAskH = askH;
                    try {
                        Thread.sleep(150);
                    } catch (InterruptedException e) {
                        return;
                    }
                    r = PluginMenus.ask("tool combine " + x + " " + y + " " + w + " " + askH + " " + names);
                }
                paneCombinedMade = true;
            } else {
                if (paneCombinedMade) {   // (one of them moved out: Properties out of the shared window first)
                    paneCombinedMade = false;
                    splitCentered = false;
                    splitCenterAttempts = 0;
                    int place = panelPlace("properties"), rows = size.length > 5 ? size[5] : 1;
                    int px = size[2] + place / rows * size[3], py = 4 + place % rows * (size.length > 4 ? size[4] : 0);
                    PluginMenus.ask("tool split " + px + " " + py + " " + size[0] + " " + size[1] + " " + panelName("properties"));
                }
                r = PluginMenus.ask("tool size " + x + " " + y + " " + w + " " + h + " " + names);
            }
            org.json.JSONArray rect = r != null && r.optBoolean("ok") ? r.optJSONArray("rect") : null;
            org.json.JSONArray a = r != null ? r.optJSONArray("top") : null, b = r != null ? r.optJSONArray("bottom") : null;
            int[] got = rect != null && rect.length() == 4 && rect.optInt(2) > 100
                    ? new int[] {rect.optInt(0), rect.optInt(1), rect.optInt(2), rect.optInt(3)} : null;
            paneTopRect = both && a != null && a.length() == 4 ? new int[] {a.optInt(0), a.optInt(1), a.optInt(2), a.optInt(3)} : null;
            paneBottomRect = both && b != null && b.length() == 4 ? new int[] {b.optInt(0), b.optInt(1), b.optInt(2), b.optInt(3)} : null;
            handler.post(() -> {
                if (!key.equals(paneWanted)) return;
                paneSrc = got;
                if (got == null) {   // not up yet: asked again in a moment
                    paneWanted = null;
                    handler.postDelayed(() -> updatePane(activity), 1000);
                    return;
                }
                if (both && !splitCentered && paneTopRect != null && paneBottomRect != null) {
                    centerCombinedSplitter(activity, got, paneTopRect, paneBottomRect, () -> {
                        paneWanted = null;
                        paneRechecked.clear();
                        updatePane(activity);
                    });
                }
                placePaneRegion(activity, room);
                applyCrop(activity);
                // Asked once more a moment later (Qt lays the window out after the answer), once per shape.
                if (paneRechecked.add(key)) handler.postDelayed(() -> {
                    if (key.equals(paneWanted)) {
                        paneWanted = null;
                        updatePane(activity);
                    }
                }, 1200);
            });
        });
    }

    /** Where the pane's window is drawn: its shape kept, from the top of ROOM (LorieView pixels). */
    private static void placePaneRegion(MainActivity activity, Rect room) {
        int[] src = paneSrc;
        if (src == null || src[2] <= 0 || src[3] <= 0) return;
        float k = Math.min(room.width() / (float) src[2], room.height() / (float) src[3]);
        int w = Math.round(src[2] * k), h = Math.round(src[3] * k);
        paneDst = new Rect(room.left + (room.width() - w) / 2, room.top, room.left + (room.width() - w) / 2 + w, room.top + h);
    }

    /** The divider between Explorer and Properties in the pane: the same thin handle as on the main tabs, over Studio's
     *  splitter in the pane's picture. Dragged, it moves that splitter; its button sends Properties to the main tabs. */
    private static SplitHandle paneHandle;
    private static float paneDragX, paneDragY, paneDragScale;

    private static void updatePaneHandle(MainActivity activity) {
        activity.runOnUiThread(() -> {
            FrameLayout frame = chromeRoot(activity);
            LorieView view = activity.getLorieView();
            int[] src = paneSrc, a = paneTopRect, b = paneBottomRect;
            Rect dst = paneDst;
            boolean show = frame != null && view != null && src != null && dst != null && a != null && b != null
                    && src[3] > 0 && paneOn(activity) && paneRegion && paneOpen(activity).size() == 2 && !dialogRegion
                    && !imeShown(frame);
            if (!show) {
                if (paneHandle != null && paneHandle.getVisibility() != View.GONE) paneHandle.setVisibility(View.GONE);
                return;
            }
            if (paneHandle == null || paneHandle.getParent() != frame) {
                if (paneHandle != null && paneHandle.getParent() instanceof ViewGroup)
                    ((ViewGroup) paneHandle.getParent()).removeView(paneHandle);
                paneHandle = new SplitHandle(activity);
                paneHandle.setElevation(dp(activity, 3));
                frame.addView(paneHandle, new FrameLayout.LayoutParams(1, 1));
                paneHandle.setListener((down, dy, up) -> paneSplitDrag(activity, down, dy, up));
            }
            paneHandle.setDark(!Boolean.FALSE.equals(themeDark));
            paneHandle.setBarThickness(8f);
            int[] viewAt = new int[2], base = new int[2];
            view.getLocationInWindow(viewAt);
            frame.getLocationInWindow(base);
            float splitY = splitPoint(a, b);
            float y = viewAt[1] - base[1] + dst.top + (splitY - src[1]) * dst.height() / (float) src[3];
            int h = dp(activity, 28);
            FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(dst.width(), h, Gravity.TOP | Gravity.START);
            lp.leftMargin = viewAt[0] - base[0] + dst.left;
            lp.topMargin = Math.round(y - h / 2f);
            FrameLayout.LayoutParams old = (FrameLayout.LayoutParams) paneHandle.getLayoutParams();
            if (old.width != lp.width || old.height != lp.height || old.leftMargin != lp.leftMargin || old.topMargin != lp.topMargin)
                paneHandle.setLayoutParams(lp);
            paneHandle.setTranslationY(0);
            if (paneHandle.getVisibility() != View.VISIBLE) paneHandle.setVisibility(View.VISIBLE);
        });
    }

    /** The pane's divider dragged: Studio's splitter pressed, moved with the finger (X pixels from the pane's scale),
     *  let go; then the pane's panels asked for again, the handle placed over where Studio left the splitter. */
    private static void paneSplitDrag(MainActivity activity, boolean down, float dy, boolean up) {
        LorieView view = activity.getLorieView();
        int[] src = paneSrc, a = paneTopRect, b = paneBottomRect;
        Rect dst = paneDst;
        if (view == null || src == null || dst == null || a == null || b == null || dst.height() <= 0) return;
        if (down) {
            splitCentered = true;
            paneDragX = src[0] + src[2] / 2f;
            paneDragY = splitPoint(a, b);
            paneDragScale = src[3] / (float) dst.height();
            view.sendMouseEvent(paneDragX, paneDragY, InputStub.BUTTON_UNDEFINED, false, false);
            view.sendMouseEvent(paneDragX, paneDragY, InputStub.BUTTON_LEFT, true, false);
            return;
        }
        float y = Math.max(src[1] + 40, Math.min(src[1] + src[3] - 40, paneDragY + dy * paneDragScale));
        view.sendMouseEvent(paneDragX, y, InputStub.BUTTON_UNDEFINED, false, false);
        if (paneHandle != null) paneHandle.setTranslationY((y - paneDragY) / paneDragScale);
        if (up) {
            view.sendMouseEvent(paneDragX, y, InputStub.BUTTON_LEFT, false, false);
            handler.postDelayed(() -> {
                paneWanted = null;
                paneRechecked.clear();
                updatePane(activity);
            }, 250);
        }
    }

    /** Called where the crop is applied: the side pane and/or docked Output drawn alongside the 3D view
     *  (none while a dialog is up). */
    private static void applyPaneRegion(MainActivity activity, LorieView view) {
        if (outputDockedView(activity) && !dialogRegion) {
            Rect area = view.getAvailableRect();
            int outH = outputDockHeight(activity, area);
            // If Android's keyboard came up for docked Output's Filter... field, lift Output right above the keyboard
            // while keeping the exact same width/height (so Studio does not relayout Output).
            int bottom = area.bottom;
            if (StudioInput.lastTapWasOutput()) {
                int ime = imeVisibleBottom(activity, view);
                if (ime < bottom) bottom = Math.max(area.top + dp(activity, 80) + outH, ime);
            }
            // Leave an 8 dp divider band between the 3D viewport and Output so the drag handle sits cleanly above
            // Output's toolbar instead of overlapping its filter / clear / menu buttons.
            Rect outArea = new Rect(area.left, Math.max(area.top + dp(activity, 80), bottom - outH) + dp(activity, 8),
                    area.right, bottom);
            if (outArea.width() > 30 && outArea.height() > 30) {
                outputDst = outArea;
                if (!outputDragging) syncOutputDock(activity, outArea);
            } else {
                outputDst = null;
            }
        } else {
            outputDst = null;
        }
        int[] src = paneSrc;
        Rect dst = paneDst;
        Rect oDst = outputDst;
        int[] oSrc = outputSrcCrop(outputSrc, oDst);
        boolean showPane = paneOn(activity) && src != null && dst != null && !dialogRegion;
        boolean showOut = outputDockedView(activity) && oSrc != null && oDst != null && !dialogRegion;
        if (showPane && showOut) {
            view.setRegions(new int[] {
                    src[0], src[1], src[2], src[3], dst.left, dst.top, dst.width(), dst.height(),
                    oSrc[0], oSrc[1], oSrc[2], oSrc[3], oDst.left, oDst.top, oDst.width(), oDst.height()
            });
            view.setRegionCornerRadius(0);
            paneRegion = true;
            outputRegion = true;
        } else if (showPane) {
            view.setRegions(new int[] {src[0], src[1], src[2], src[3], dst.left, dst.top, dst.width(), dst.height()});
            view.setRegionCornerRadius(0);
            paneRegion = true;
            outputRegion = false;
        } else if (showOut) {
            view.setRegions(new int[] {oSrc[0], oSrc[1], oSrc[2], oSrc[3], oDst.left, oDst.top, oDst.width(), oDst.height()});
            view.setRegionCornerRadius(0);
            paneRegion = false;
            outputRegion = true;
        } else if ((paneRegion || outputRegion) && !dialogRegion) {
            view.setRegions(null);
            paneRegion = false;
            outputRegion = false;
        }
        updatePaneHandle(activity);
        updateOutputHandle(activity);
    }

    // ---- Output grouped under the 3D viewport (Edit and Play) ----------------------------------------------------
    // Output dropped onto the viewport docks along its bottom as a renderer region (its floating window in Studio's
    // strip sized to that strip's aspect ratio via "tool size"), with a draggable divider between the 3D view and
    // Output. Persisted in "runtime" prefs ("outputGrouped" / "outputDockFrac") so closing & reopening Output keeps it
    // in or out of the group.

    private static Boolean outputGroupedPref;
    private static Float outputDockFrac;
    private static volatile int[] outputSrc;
    private static volatile Rect outputDst;
    private static volatile String outputWanted;
    private static boolean outputRegion, outputDockMade, outputDragging;
    private static final java.util.Set<String> outputRechecked = new java.util.HashSet<>();
    private static SplitHandle outputHandle;
    private static float outputDragStartFrac, outputDragAreaH;

    private static boolean outputGrouped(Context ctx) {
        if (outputGroupedPref == null)
            outputGroupedPref = ctx.getSharedPreferences("runtime", Context.MODE_PRIVATE).getBoolean("outputGrouped", false);
        return outputGroupedPref;
    }

    private static float outputFrac(Context ctx) {
        if (outputDockFrac == null) {
            float saved = ctx.getSharedPreferences("runtime", Context.MODE_PRIVATE).getFloat("outputDockFrac", 0.30f);
            outputDockFrac = Math.max(0.16f, Math.min(0.62f, saved));
        }
        return outputDockFrac;
    }

    /** Output is currently grouped with the viewport and open (works in both Edit and Play). */
    private static boolean outputDocked(Context ctx) {
        return enabled && !signingIn && outputGrouped(ctx) && openPanels.contains("output");
    }

    /** The viewport itself (not a script, panel tab, settings tab, or dialog) is currently on screen with Output. */
    private static boolean outputDockedView(MainActivity activity) {
        return outputDocked(activity) && (uiReady || playReady || playStarting)
                && ("view".equals(chromeTab) || "output".equals(chromeTab))
                && !settingsFront() && !dialogRegion && !(scriptOpen && !playReady && !playStarting);
    }

    private static int outputDockHeight(MainActivity activity, Rect area) {
        int minOut = dp(activity, 96);
        boolean clientTest = (playReady || playStarting) && chromeClient;
        int minTop = dp(activity, 140) + (!clientTest && tabStrip != null ? dp(activity, STRIP_DP) : 0);
        if (area.height() <= minOut + minTop) return Math.max(0, area.height() / 3);
        int h = Math.round(area.height() * outputFrac(activity));
        return Math.max(minOut, Math.min(area.height() - minTop, h));
    }

    private static void setOutputGrouped(MainActivity activity, boolean on) {
        outputGroupedPref = on;
        activity.getSharedPreferences("runtime", Context.MODE_PRIVATE).edit().putBoolean("outputGrouped", on).apply();
        if (!on) {
            outputDockOff(activity, true);
        } else {
            outputWanted = null;
            outputRechecked.clear();
            applyMode(activity);
            applyCrop(activity);
        }
    }

    private static void outputDockOff(MainActivity activity, boolean restoreSize) {
        outputSrc = null;
        outputDst = null;
        outputWanted = null;
        outputRechecked.clear();
        if (outputDockMade) {
            outputDockMade = false;
            syncCombinedFlag();
            int[] size = toolSize;
            if (restoreSize && size != null) {
                int place = panelPlace("output"), rows = size.length > 5 ? size[5] : 1;
                int x = size[2] + place / rows * size[3], y = 4 + place % rows * (size.length > 4 ? size[4] : 0);
                String prefix = panelName("output") + " ";
                toolRects.keySet().removeIf(k -> k.startsWith(prefix));
                toolRechecked.removeIf(k -> k.startsWith(prefix));
                TOOL_WINDOWS.execute(() -> PluginMenus.ask("tool size " + x + " " + y + " " + size[0] + " " + size[1]
                        + " " + panelName("output")));
            }
        }
        applyMode(activity);
        applyCrop(activity);
    }

    private static void syncOutputDock(MainActivity activity, Rect outArea) {
        int[] size = toolSize;
        if (size == null || outArea == null || outArea.width() < 50 || outArea.height() < 50) return;
        int place = panelPlace("output"), rows = size.length > 5 ? size[5] : 1;
        int x = size[2] + place / rows * size[3], y = 4 + place % rows * (size.length > 4 ? size[4] : 0);
        int slotW = Math.max(200, size[3] - 8);
        int slotH = Math.max(160, (size.length > 4 ? size[4] : size[1]) - 8);
        float shape = outArea.height() / Math.max(1f, (float) outArea.width());
        int w0 = Math.max(260, Math.min(slotW, size[0]));
        if (Math.round(w0 * shape) < 150) w0 = Math.min(slotW, Math.max(w0, Math.round(150f / Math.max(0.1f, shape))));
        final int w = w0;
        int h = Math.max(160, Math.min(slotH, Math.round(w * shape) + 24));
        String key = w + " " + h + " " + x + " " + y;
        if (key.equals(outputWanted)) return;
        outputWanted = key;
        TOOL_WINDOWS.execute(() -> {
            if (!key.equals(outputWanted)) return;
            if (!outputDockMade) {
                outputDockMade = true;
                syncCombinedFlag();
            }
            int askH = h;
            org.json.JSONObject r = PluginMenus.ask("tool size " + x + " " + y + " " + w + " " + askH + " " + panelName("output"));
            org.json.JSONArray got = r != null && r.optBoolean("ok") ? r.optJSONArray("rect") : null;
            if (got != null && got.length() == 4 && got.optInt(2) > 100 && got.optInt(3) > 40) {
                int off = Math.round(got.optInt(2) * shape) - got.optInt(3);
                int next = Math.max(150, Math.min(slotH, askH + off));
                if (Math.abs(off) > 4 && next != askH) {
                    try { Thread.sleep(120); } catch (InterruptedException e) { return; }
                    r = PluginMenus.ask("tool size " + x + " " + y + " " + w + " " + next + " " + panelName("output"));
                    got = r != null && r.optBoolean("ok") ? r.optJSONArray("rect") : null;
                }
            }
            int[] rect = got != null && got.length() == 4 && got.optInt(2) > 100 && got.optInt(3) > 40
                    ? new int[] {got.optInt(0), got.optInt(1), got.optInt(2), got.optInt(3)} : null;
            handler.post(() -> {
                if (!key.equals(outputWanted)) return;
                if (rect == null) {
                    reopenStudioPanel("output");
                    outputWanted = null;
                    handler.postDelayed(() -> {
                        if (outputDockedView(activity)) applyCrop(activity);
                    }, 1000);
                    return;
                }
                outputSrc = rect;
                applyCrop(activity);
                if (outputRechecked.add(key)) handler.postDelayed(() -> {
                    if (key.equals(outputWanted) && outputDockedView(activity)) {
                        outputWanted = null;
                        applyCrop(activity);
                    }
                }, 1200);
            });
        });
    }

    /** Trim Output's source vertically when Qt's min height is taller than the docked band, keeping 1:1 aspect ratio. */
    private static int[] outputSrcCrop(int[] src, Rect dst) {
        if (src == null || dst == null || src[2] <= 0 || src[3] <= 0 || dst.width() <= 0 || dst.height() <= 0) return src;
        int wantH = Math.round(src[2] * dst.height() / (float) dst.width());
        if (wantH > 0 && wantH < src[3] - 4)
            return new int[] {src[0], src[1], src[2], wantH};
        return src;
    }

    private static void updateOutputHandle(MainActivity activity) {
        activity.runOnUiThread(() -> {
            FrameLayout frame = chromeRoot(activity);
            LorieView view = activity.getLorieView();
            if (frame != null) watchIme(activity, frame);
            Rect dst = outputDst;
            boolean show = frame != null && view != null && dst != null && outputDockedView(activity)
                    && !dialogRegion && !imeShown(frame);
            if (!show) {
                if (outputHandle != null && outputHandle.getVisibility() != View.GONE) outputHandle.setVisibility(View.GONE);
                return;
            }
            if (outputHandle == null || outputHandle.getParent() != frame) {
                if (outputHandle != null && outputHandle.getParent() instanceof ViewGroup)
                    ((ViewGroup) outputHandle.getParent()).removeView(outputHandle);
                outputHandle = new SplitHandle(activity);
                outputHandle.setContentDescription("Viewport and Output divider");
                outputHandle.setLineFraction(0.83f);
                outputHandle.setElevation(dp(activity, 3));
                frame.addView(outputHandle, new FrameLayout.LayoutParams(1, 1));
                outputHandle.setListener((down, dy, up) -> outputSplitDrag(activity, down, dy, up));
            }
            int[] viewAt = new int[2], base = new int[2];
            view.getLocationInWindow(viewAt);
            frame.getLocationInWindow(base);
            // End the handle's touch strip right at Output's top edge so taps on Output's toolbar buttons (All Messages,
            // All Contexts, Filter, Clear, ...) are never swallowed by the divider.
            int h = dp(activity, 24);
            outputHandle.setDark(!Boolean.FALSE.equals(themeDark));
            outputHandle.setBarThickness(8f);
            FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(dst.width(), h, Gravity.TOP | Gravity.START);
            lp.leftMargin = viewAt[0] - base[0] + dst.left;
            lp.topMargin = viewAt[1] - base[1] + dst.top - h;
            FrameLayout.LayoutParams old = (FrameLayout.LayoutParams) outputHandle.getLayoutParams();
            if (old.width != lp.width || old.height != lp.height || old.leftMargin != lp.leftMargin || old.topMargin != lp.topMargin)
                outputHandle.setLayoutParams(lp);
            outputHandle.setTranslationY(0);
            if (outputHandle.getVisibility() != View.VISIBLE) outputHandle.setVisibility(View.VISIBLE);
        });
    }

    private static void outputSplitDrag(MainActivity activity, boolean down, float dy, boolean up) {
        LorieView view = activity.getLorieView();
        if (view == null) return;
        if (down) {
            outputDragging = true;
            outputDragStartFrac = outputFrac(activity);
            outputDragAreaH = Math.max(1f, view.getAvailableRect().height());
            return;
        }
        float next = Math.max(0.16f, Math.min(0.62f, outputDragStartFrac - dy / outputDragAreaH));
        outputDockFrac = next;
        if (up) {
            outputDragging = false;
            activity.getSharedPreferences("runtime", Context.MODE_PRIVATE).edit().putFloat("outputDockFrac", next).apply();
            outputWanted = null;
            outputRechecked.clear();
            applyMode(activity);
        }
        applyCrop(activity);
    }

    /** For StudioInput: Output's docked window and drawn rect, {srcX, srcY, srcW, srcH, left, top, right, bottom}
     *  (LorieView pixels), or null when Output is not docked under the viewport. */
    public static int[] outputInput() {
        MainActivity activity = themeActivity;
        Rect dst = outputDst;
        int[] src = outputSrcCrop(outputSrc, dst);
        if (activity == null || src == null || dst == null || !outputRegion || !outputDockedView(activity)) return null;
        return new int[] {src[0], src[1], src[2], src[3], dst.left, dst.top, dst.right, dst.bottom};
    }

    /** For StudioInput: the pane's window and where it is drawn, {srcX, srcY, srcW, srcH, left, top, right, bottom}
     *  (LorieView pixels), or null without a pane. */
    public static int[] paneInput() {
        MainActivity activity = themeActivity;
        int[] src = paneSrc;
        Rect dst = paneDst;
        if (activity == null || src == null || dst == null || !paneRegion || !paneOn(activity)) return null;
        return new int[] {src[0], src[1], src[2], src[3], dst.left, dst.top, dst.right, dst.bottom};
    }

    /** Whether X point Y in the pane is on a Luau panel (Explorer: scrolled by pixels) rather than Properties (Qt). */
    public static boolean paneLuauAt(float y) {
        int[] a = paneTopRect, b = paneBottomRect;
        if (a != null && b != null) return y < splitPoint(a, b);
        MainActivity activity = themeActivity;
        return activity == null || !"properties".equals(paneOpen(activity).isEmpty() ? "" : paneOpen(activity).get(0));
    }

    /** A pane tab held and dragged: dragged left out of the pane (or down out of a grouped pane strip) it separates
     *  and becomes a main tab again, remembered when closed and reopened. */
    private static void paneDraggable(MainActivity activity, View tab, String panel) {
        tab.setOnLongClickListener(v -> {
            v.setAlpha(0.85f);
            v.setElevation(dp(activity, 8));
            v.performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS);
            paneDragView = v;
            if (v.getParent() != null) v.getParent().requestDisallowInterceptTouchEvent(true);
            return true;
        });
        tab.setOnTouchListener(new View.OnTouchListener() {
            float startX;
            @Override public boolean onTouch(View v, android.view.MotionEvent e) {
                if (e.getActionMasked() == android.view.MotionEvent.ACTION_DOWN) startX = e.getRawX();
                if (paneDragView != v) return false;
                int[] box = paneBox(activity);
                switch (e.getActionMasked()) {
                    case android.view.MotionEvent.ACTION_MOVE: {
                        v.setTranslationX(e.getRawX() - startX);
                        boolean pulledDown = false;
                        if (paneView != null && paneOpen(activity).size() == 2) {
                            int[] at = new int[2];
                            paneView.getLocationOnScreen(at);
                            pulledDown = e.getRawY() > at[1] + paneView.getHeight() + dp(activity, 24);
                        }
                        if ((box != null && e.getRawX() < box[0]) || pulledDown) showMainPreview(activity);
                        else hideDockPreview();
                        return true;
                    }
                    case android.view.MotionEvent.ACTION_UP:
                    case android.view.MotionEvent.ACTION_CANCEL:
                        boolean out = e.getActionMasked() == android.view.MotionEvent.ACTION_UP && "main".equals(dockDrop);
                        hideDockPreview();
                        paneDragView = null;
                        v.setTranslationX(0);
                        v.setAlpha(1f);
                        v.setElevation(0);
                        if (out) {
                            paneTabs(activity).remove(panel);
                            savePaneTabs(activity);
                            if (combined(activity)) {   // keep separation remembered even if rotated upright
                                panelsCombined = false;
                                activity.getSharedPreferences("runtime", Context.MODE_PRIVATE).edit()
                                        .putBoolean("panelsCombined", false).apply();
                            }
                            paneWanted = null;
                            applyPaneInset(activity);
                            tabStripKey = null;
                            selectTab(activity, panel);
                        }
                        return true;
                }
                return true;
            }
        });
    }

    /** Studio's tab-shaped preview over the main area: a pane tab let go there becomes a main tab. */
    private static void showMainPreview(MainActivity activity) {
        FrameLayout frame = chromeRoot(activity);
        float[] room = panelRoom(activity);
        if (frame == null || room == null) return;
        ensureDockPreview(activity, frame);
        int[] size = toolSize;
        float scale = size != null && size[0] > 100 ? (room[2] - room[0]) / (float) (size[0] - 2) : dp(activity, 1);
        dockDrop = "main";
        dockPreview.show(room[0], room[1], room[2], room[3], true, scale);
    }

    /** Explorer's or Properties' main tab held over the pane: let go, it goes into the pane. */
    private static boolean paneDragOver(MainActivity activity, View v, float rawX) {
        String key = String.valueOf(v.getTag());
        String dragged = key.startsWith("doctab:panel:") ? key.substring("doctab:panel:".length()) : null;
        int[] box = paneBox(activity);
        FrameLayout frame = chromeRoot(activity);
        boolean landscape = enabled && wideBars(activity) && !playReady && !playStarting;
        if (dragged == null || !pairTab(dragged) || !landscape || box == null || frame == null) return false;
        // No pane yet (both moved out): the right side of the screen is where one would be.
        int left = paneOn(activity) ? box[0] : frame.getWidth() - Math.round(frame.getWidth() * 0.36f);
        if (rawX < left) {
            if ("pane".equals(dockDrop)) hideDockPreview();
            return false;
        }
        ensureDockPreview(activity, frame);
        int[] size = toolSize;
        float scale = size != null && size[0] > 100 ? (frame.getWidth() - left) / (float) PANE_X_WIDTH : dp(activity, 1);
        dockDrop = "pane";
        dockPreview.show(left, box[1] + dp(activity, STRIP_DP), frame.getWidth(), box[3], true, scale);
        return true;
    }

    private static void ensureDockPreview(MainActivity activity, FrameLayout frame) {
        if (dockPreview == null || dockPreview.getParent() != frame) {
            if (dockPreview != null && dockPreview.getParent() instanceof ViewGroup)
                ((ViewGroup) dockPreview.getParent()).removeView(dockPreview);
            dockPreview = new DockPreview(activity);
            dockPreview.setElevation(dp(activity, 3));
            frame.addView(dockPreview, new FrameLayout.LayoutParams(-1, -1));
        }
    }

    /** Style a document tab's background. When groupPos > 0 (1=first/left, 2=last/right, 3=middle), draws a continuous
     *  2dp blue outline wrapping all 4 sides around the grouped tabs (including wrapping down the left edge). */
    private static void applyTabLook(MainActivity activity, View tab, boolean active, int groupPos) {
        GradientDrawable fill = new GradientDrawable();
        fill.setColor(active ? C_TAB_SELECTED : C_TABBAR);
        android.graphics.drawable.LayerDrawable look;
        if (groupPos > 0) {
            int b = dp(activity, 2);
            GradientDrawable frame = new GradientDrawable();
            frame.setColor(active ? C_TAB_TOPBAR : ((C_TAB_TOPBAR & 0x00ffffff) | 0x88000000));
            if (groupPos == 1 || groupPos == 3) {
                GradientDrawable sep = new GradientDrawable();
                sep.setColor(C_BORDER);
                look = new android.graphics.drawable.LayerDrawable(new android.graphics.drawable.Drawable[] {frame, sep, fill});
                int left = groupPos == 1 ? b : 0;
                look.setLayerInset(1, left, b, 0, b);
                look.setLayerInset(2, left, b, 1, b);
            } else {
                look = new android.graphics.drawable.LayerDrawable(new android.graphics.drawable.Drawable[] {frame, fill});
                look.setLayerInset(1, 0, b, b, b);
            }
        } else {
            GradientDrawable edge = new GradientDrawable();
            edge.setColor(C_BORDER);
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
        }
        tab.setBackground(new RippleDrawable(ColorStateList.valueOf(RIPPLE), look, null));
    }

    private static View documentTab(MainActivity activity, String name, String icon, boolean active,
                                    View.OnClickListener open, View.OnClickListener close) {
        LinearLayout tab = new LinearLayout(activity);
        tab.setOrientation(LinearLayout.HORIZONTAL);
        tab.setGravity(Gravity.CENTER_VERTICAL);
        tab.setPadding(dp(activity, 10), 0, dp(activity, close != null ? 2 : 12), 0);
        tab.setSelected(active);
        applyTabLook(activity, tab, active, 0);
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
        // (The light theme's icon first: the dark tab x and document icons were faint grey on the light strip.)
        String[] tries = Boolean.FALSE.equals(themeDark) && path.contains("/Dark/")
                ? new String[] {path.replace("/Dark/", "/Light/"), path} : new String[] {path};
        for (String one : tries) {
            for (File dir : studioVersions(ctx)) {
                icon = BitmapFactory.decodeFile(new File(dir, "content/studio_svg_textures/Shared/" + one + "@2x.png").getPath());
                if (icon != null) break;
            }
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

        // Studio's ribbon tabs: inline on wide/tablet screens (>= 600 dp), or a single dropdown switcher on phones
        // so the top bar stays uncluttered and ready for additional tabs (Avatar, UI, Script, Model, ...).
        float widthDp = activity.getResources().getDisplayMetrics().widthPixels
                / activity.getResources().getDisplayMetrics().density;
        boolean inlineTabs = widthDp >= 600f;
        if (inlineTabs) {
            ribbonTabPicker = null;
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
        } else {
            for (int i = 0; i < ribbonTabViews.length; i++) ribbonTabViews[i] = null;
            TextView picker = classicText(activity, ribbonTabLabel(ribbonTab).toUpperCase(java.util.Locale.ROOT) + " ▾",
                    12, C_TAB_TEXT);
            picker.setSingleLine(true);
            picker.setPadding(dp(activity, 10), 0, dp(activity, 8), 0);
            picker.setContentDescription("Ribbon tabs");
            picker.setOnClickListener(v -> showRibbonTabMenu(activity, v));
            ribbonTabPicker = picker;
            bar.addView(picker, new LinearLayout.LayoutParams(-2, -1));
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
            if (!chromeClient) toolsShown = true;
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
            // Closing takes a second or two: the button dims and stops taking taps at once, and Play (which moves back
            // under the finger when the button goes) ignores taps for a moment, so a second tap can't start a test.
            v.setEnabled(false);
            v.setAlpha(C_DISABLED);
            playGuardUntil = android.os.SystemClock.uptimeMillis() + 2500;
            closePluginPanel(activity);
            handler.postDelayed(() -> {
                v.setEnabled(true);
                v.setAlpha(1f);
            }, 6000);
        });
        chromeScript.setVisibility(scriptOpen ? View.VISIBLE : View.GONE);
        bar.addView(chromeScript);

        // The fold arrow: the ribbon away (the view gets its room) and back. In a test: the side's tabs and tools.
        chromeFold = studioButton(activity, "more", "Hide the ribbon", v -> onFold(activity));
        bar.addView(chromeFold);

        LinearLayout top = new LinearLayout(activity);
        top.setOrientation(LinearLayout.VERTICAL);
        top.setClickable(true);
        top.addView(bar, new LinearLayout.LayoutParams(-1, dp(activity, TOP_DP)));
        chromeRibbon = new android.widget.HorizontalScrollView(activity);
        chromeRibbon.setHorizontalScrollBarEnabled(false);
        chromeRibbon.setClickable(true);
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
        row.setClickable(true);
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

    /** The plugin's selection and snap report ("sel NAME", "selscript 1", "snap MOVEON MOVE ROTON ROT"): the bars that show them. */
    private static void takePluginState(MainActivity activity, String sel, boolean scriptSelected, String snapLine) {
        selName = sel == null || sel.isEmpty() ? null : sel;
        boolean scriptChanged = selScript != scriptSelected;
        selScript = scriptSelected;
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
        if (scriptChanged) updateChrome(activity);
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
        boolean tabReset = false;
        if (playReady || playStarting) {
            if (!chromeClient) {
                toolsShown = !toolsShown;
                if (!toolsShown) snapMode = false;
            } else {
                playBarsShown = !playBarsShown;
                if (playBarsShown) toolsShown = true;
                if (!playBarsShown) {
                    chromeTool = null;
                    tabReset = !"view".equals(chromeTab);
                    chromeTab = "view";
                }
                sendCommand(activity, playBarsShown ? "showui" : "hideui");
            }
        } else {
            toolsShown = !toolsShown;
            if (!toolsShown) snapMode = false;
        }
        updateChrome(activity);
        if ((playReady || playStarting) && chromeClient) {
            updateTabStrip(activity);
            if (tabReset) {
                syncToolWindow(activity);
                applyCrop(activity);
            }
        }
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
                if (playBarsShown) toolsShown = true;
                boolean panelReset = false;
                if (!playBarsShown) {
                    chromeTool = null;
                    panelReset = !"view".equals(chromeTab);
                    chromeTab = "view";
                }
                sendCommand(activity, playBarsShown ? "showui" : "hideui");
                updateChrome(activity);
                updateTabStrip(activity);
                if (panelReset) {
                    syncToolWindow(activity);
                    applyCrop(activity);
                }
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
                // In a test only on the Server side: its plugin instance does these on the server's DataModel
                // (_G.__sdPlay "act:"), as Studio's own ribbon does in Server mode. Not while the test starts.
                if (playStarting && !playReady) return;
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
            area.bottom += bottomToolsShown && (contentNotView() || isPanelTab(chromeTab))
                    ? dp(activity, TOOLS_DP) : toolsBand(activity);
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
                if (panelLoading.getVisibility() != View.VISIBLE) {
                    panelLoading.setVisibility(View.VISIBLE);
                    updateSplitHandle(activity);
                }
                return;
            }
            // Kept a moment over a panel that has just come up: Studio paints it 1-1.5 s after it is made, black until
            // then. A tab left meanwhile takes it away at once.
            boolean leftTab = !isPanelTab(chromeTab);
            panelLoading.postDelayed(() -> {
                if (!panelLoadingWanted && panelLoading != null) {
                    panelLoading.setVisibility(View.GONE);
                    updateSplitHandle(activity);
                }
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
        return dp(activity, TOP_DP + nameDp()) + (ribbonShown() ? dp(activity, TOOLS_DP) : 0);
    }

    private static String ribbonTabLabel(String tab) {
        for (int i = 0; i < RIBBON_TABS.length; i++)
            if (RIBBON_TABS[i].equals(tab)) return RIBBON_TAB_LABELS[i];
        return tab;
    }

    /** Compact dropdown switcher for ribbon tabs on phone-width screens (styled to match Studio's native QMenu). */
    private static void showRibbonTabMenu(MainActivity activity, View anchor) {
        if (playStarting && !playReady) return;
        if (ribbonTabPopup != null && ribbonTabPopup.isShowing()) {
            ribbonTabPopup.dismiss();
            ribbonTabPopup = null;
            return;
        }
        boolean dark = StudioTheme.dark(activity);
        int bgCol = dark ? 0xff272930 : 0xffffffff;
        int borderCol = dark ? 0xff1a1b20 : 0xffc8ccd4;
        int textCol = dark ? 0xfff7f7f8 : 0xff191b1f;
        int dimCol = dark ? 0xff6a6f81 : 0xff8e949f;
        int rippleCol = dark ? 0x28ffffff : 0x18000000;

        LinearLayout list = new LinearLayout(activity);
        list.setOrientation(LinearLayout.VERTICAL);
        list.setPadding(0, dp(activity, 4), 0, dp(activity, 4));
        android.graphics.drawable.GradientDrawable bg = new android.graphics.drawable.GradientDrawable();
        bg.setColor(bgCol);
        bg.setCornerRadius(dp(activity, 2));
        bg.setStroke(dp(activity, 1), borderCol);
        list.setBackground(bg);

        android.widget.PopupWindow pop = new android.widget.PopupWindow(list, dp(activity, 152),
                ViewGroup.LayoutParams.WRAP_CONTENT, true);
        pop.setElevation(dp(activity, 8));
        pop.setOutsideTouchable(true);
        pop.setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(0));
        pop.setOnDismissListener(() -> { if (ribbonTabPopup == pop) ribbonTabPopup = null; });

        for (int i = 0; i < RIBBON_TABS.length; i++) {
            final String tab = RIBBON_TABS[i];
            boolean selected = tab.equals(ribbonTab);
            LinearLayout row = new LinearLayout(activity);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setPadding(dp(activity, 10), dp(activity, 4), dp(activity, 12), dp(activity, 4));
            row.setMinimumHeight(dp(activity, 34));
            row.setBackground(new RippleDrawable(ColorStateList.valueOf(rippleCol), null,
                    new android.graphics.drawable.ColorDrawable(0xffffffff)));
            TextView check = classicText(activity, selected ? "✓" : "", 12, textCol);
            check.setGravity(Gravity.CENTER);
            row.addView(check, new LinearLayout.LayoutParams(dp(activity, 18), -2));
            TextView label = classicText(activity, RIBBON_TAB_LABELS[i], 12.5f, selected ? textCol : dimCol);
            label.setGravity(Gravity.CENTER_VERTICAL | Gravity.START);
            label.setPadding(dp(activity, 6), 0, 0, 0);
            row.addView(label, new LinearLayout.LayoutParams(0, -2, 1f));
            row.setOnClickListener(v -> {
                pop.dismiss();
                if (!tab.equals(ribbonTab) || !ribbonShown()) {
                    ribbonTab = tab;
                    if (playReady && chromeClient) {
                        toolsShown = true;
                        if (!playBarsShown) {
                            playBarsShown = true;
                            sendCommand(activity, "showui");
                        }
                    } else {
                        toolsShown = true;
                    }
                    updateChrome(activity);
                    applyCrop(activity);
                }
            });
            list.addView(row, new LinearLayout.LayoutParams(-1, -2));
        }
        ribbonTabPopup = pop;
        pop.showAsDropDown(anchor, 0, dp(activity, 2));
    }

    /** Home and Plugins select the ribbon's content; tapping the open tab folds the ribbon away (the arrow does too).
     *  In Play Client mode, tapping Home or Plugins unfolds the play bars directly (and tapping the open tab folds them). */
    private static void onRibbonTab(MainActivity activity, String tab) {
        if (playStarting && !playReady) return;   // the test's DataModel is not up yet
        boolean show = !(ribbonShown() && tab.equals(ribbonTab));
        ribbonTab = tab;
        boolean tabReset = false;
        if (playReady && chromeClient) {
            if (show) {
                toolsShown = true;
                if (!playBarsShown) {
                    playBarsShown = true;
                    sendCommand(activity, "showui");
                }
            } else {
                playBarsShown = false;
                chromeTool = null;
                tabReset = !"view".equals(chromeTab);
                chromeTab = "view";
                snapMode = false;
                sendCommand(activity, "hideui");
            }
        } else {
            toolsShown = show;
            if (!show || "plugins".equals(tab)) snapMode = false;
        }
        updateChrome(activity);
        if (playReady && chromeClient) {
            updateTabStrip(activity);
            if (tabReset) {
                syncToolWindow(activity);
                applyCrop(activity);
            }
        }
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

    private static void clearSharedSlotPeer(String tab) {
        String peer = sharedSlotPeer(tab);
        if (peer == null) return;
        openPanels.remove(peer);
        String peerName = panelName(peer);
        String prefix = peerName + " ";
        toolRects.keySet().removeIf(k -> k.startsWith(prefix));
        TOOL_WINDOWS.execute(() -> PluginMenus.ask("tool hide " + peerName));
    }

    private static void onPanelButton(MainActivity activity, String tab) {
        // Over Studio Settings the button brings its panel in front (Settings stays open behind it), open or not.
        if (settingsFront()) {
            leaveSettings(activity);
            clearSharedSlotPeer(tab);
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
        clearSharedSlotPeer(tab);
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

    /** The carried drag over the Home ribbon's Explorer button: Explorer's tab, to drop it into a folder there. */
    public static void carryHover(MainActivity activity, float rawX, float rawY) {
        View explorer = null;
        for (Object[] c : ribbonCells) if ("panel:explorer".equals(c[1])) explorer = (View) c[0];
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
        else if ("comments".equals(tab)) openStudioPanel("comments", "Comments", tab);
        else if ("toolbox".equals(tab)) openStudioPanel("toolbox", "Toolbox", tab);
        else if ("assets".equals(tab)) openStudioPanel("asset manager", "Asset Manager", tab);
        else if ("animation".equals(tab)) openAnimationEditor();
        else if ("accessory".equals(tab)) openStudioAction("layeredClothingEditorAction", "Accessory Fitting Tool", tab);
    }

    /** Studio's Animation Editor (its Clip Editor, Avatar > Animation Editor on a desktop): the built-in
     *  AnimationClipEditor plugin's panel, opened with Studio's own action. The plugin loads lazily: the first press
     *  of a session left the action checked and no panel (emulator, 2026-11-25), and pressed off and on again its
     *  panel came up. So if it does not appear, it is pressed twice more. Aborts promptly if the user leaves the tab. */
    private static void openAnimationEditor() {
        TOOL_WINDOWS.execute(() -> {
            String name = "Animation Editor";
            if (!"animation".equals(chromeTab) || !pressStudioAction("animationEditorAction")) return;
            if (waitPanel(name, 5000, "animation") || !"animation".equals(chromeTab)) return;
            // Pressed off, the plugin makes its panel (closed); pressed on again ~2 s later, it shows it. Off and on at
            // once left it checked and still without a panel (emulator, 2026-11-25).
            org.json.JSONObject r = PluginMenus.ask("qchecked animationEditorAction");
            if (r != null && r.optBoolean("checked")) {
                PluginMenus.ask("qaction animationEditorAction");
                long until = android.os.SystemClock.uptimeMillis() + 2500;
                while (android.os.SystemClock.uptimeMillis() < until) {
                    if (!"animation".equals(chromeTab)) return;
                    try {
                        Thread.sleep(250);
                    } catch (InterruptedException e) {
                        return;
                    }
                }
            }
            if (!"animation".equals(chromeTab)) return;
            PluginMenus.ask("qaction animationEditorAction");
            waitPanel(name, 12000, "animation");
        });
    }

    /** Studio's panel NAME opened with its checkable action ACTION (an objectName), unless it is open. */
    private static void openStudioAction(String action, String name, String tab) {
        TOOL_WINDOWS.execute(() -> {
            if (pressStudioAction(action)) waitPanel(name, 12000, tab);
        });
    }

    /** Studio's checkable action ACTION pressed if it is not checked (its panel not open): true when pressed. */
    private static boolean pressStudioAction(String action) {
        org.json.JSONObject r = PluginMenus.ask("qactions " + action);
        org.json.JSONArray found = r != null ? r.optJSONArray("found") : null;
        for (int i = 0; found != null && i < found.length(); i++) {
            org.json.JSONObject a = found.optJSONObject(i);
            if (a == null || !action.equals(a.optString("name"))) continue;
            if (a.optBoolean("checked")) return false;
            PluginMenus.ask("qaction " + action);
            return true;
        }
        return false;
    }

    /** Upload: Studio's "Save to Roblox..." for the selection, its accessory uploader (the Toolbox's Asset
     *  Configuration: an Accessory made with the Accessory Fitting Tool goes up as an avatar item, a model as a
     *  model). Online only; Studio dims the action with nothing selected. */
    private static void uploadSelection(MainActivity activity) {
        if (playReady || playStarting) return;
        if (Runtime.offlineMode(activity)) {
            android.widget.Toast.makeText(activity, "Uploading to Roblox needs Online mode (Places > Go Online).",
                    android.widget.Toast.LENGTH_LONG).show();
            return;
        }
        TOOL_WINDOWS.execute(() -> {
            org.json.JSONObject r = PluginMenus.ask("qactions publishSelectionToRobloxAction");
            org.json.JSONArray found = r != null ? r.optJSONArray("found") : null;
            org.json.JSONObject act = found != null && found.length() > 0
                    ? PluginMenus.ask("qaction publishSelectionToRobloxAction") : null;
            boolean pressed = act != null && act.optBoolean("ok");
            if (!pressed)
                activity.runOnUiThread(() -> android.widget.Toast.makeText(activity,
                        "Select the accessory (or model) to upload first.", android.widget.Toast.LENGTH_LONG).show());
        });
    }

    /** One of Studio's panels opened, unless it is open: Studio makes it with its checkable View action, the one whose
     *  text is TEXT ("Comments", "Toolbox", "Asset Manager"; the mobile layout has no menu for them), found
     *  among the actions matching SEARCH. Queued ahead of the tab's "tool show", as openAssistant. */
    private static void openStudioPanel(String search, String text, String tab) {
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
                        waitPanel(text, 12000, tab);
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
                waitPanel("Assistant", 12000, "assistant");
            }
        });
    }

    /** Waits (on TOOL_WINDOWS) until Studio's panel NAME is up (studiomenu.dll finds it shown; "tool move 0 0" moves
     *  nothing), MS at most, or until the user leaves TAB. */
    private static boolean waitPanel(String name, long ms, String tab) {
        long end = android.os.SystemClock.uptimeMillis() + ms;
        while (android.os.SystemClock.uptimeMillis() < end) {
            if (tab != null && !tab.equals(chromeTab)) return false;
            org.json.JSONObject r = PluginMenus.ask("tool move 0 0 " + name);
            // (Its rectangle: shown, floating or docked, wherever Studio put it.)
            if (r != null && r.optJSONArray("rect") != null) return true;
            try {
                Thread.sleep(300);
            } catch (InterruptedException e) {
                return false;
            }
        }
        return false;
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
            if (playStarting && !playReady) return;   // (the Client side: dimmed)
            viewForPlayAction(activity);
            sendCommand(activity, "parts".equals(act) ? act : "act:" + act);
        });
    }

    /** In a play test, a ribbon action over a panel's tab: the 3D view brought to the front first (app-side only, the
     *  side's plugin is on its view already), where its menu and result are drawn. Left on Output, the Part and
     *  Material menus opened unseen behind it (a Haiku test on the emulator, 2026-11-22: "Part does nothing"). */
    private static void viewForPlayAction(MainActivity activity) {
        if (!playReady || "view".equals(chromeTab)) return;
        chromeTab = "view";
        updateChrome(activity);
        syncToolWindow(activity);
        updateTabStrip(activity);
        applyCrop(activity);
    }

    /** The wrench: the transform tools' row at the bottom, shown or put away (a held tool is let go with it). */
    private static void toggleBottomTools(MainActivity activity) {
        if (playStarting && !playReady) return;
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

    /** Adds the Tools (bottom transform row toggle) and Snap grid cells shared across Home, Avatar, and Model. */
    private static void addTransformAndSnap(MainActivity activity, LinearLayout row) {
        ribbonCell(activity, row, "wrench", "Tools", "toolsrow", v -> toggleBottomTools(activity));
        View snap = barCell(activity, "snap", snapSummary(), false, v -> {
            if (playStarting && !playReady) return;   // (Server mode: its own snap)
            snapMode = true;
            refreshChrome(activity);
        });
        snap.setContentDescription("Snap to grid");
        LinearLayout.LayoutParams snapLp = new LinearLayout.LayoutParams(dp(activity, 64), -1);
        snapLp.setMargins(dp(activity, 2), 0, dp(activity, 2), 0);
        row.addView(snap, snapLp);
        ribbonCells.add(new Object[] {snap, "snap"});
    }

    /** Adds the "+" Insert Object cell to the active ribbon row. */
    private static void addInsertCell(MainActivity activity, LinearLayout row) {
        View insert = insertCell(activity, true);
        LinearLayout.LayoutParams insertLp = new LinearLayout.LayoutParams(dp(activity, 62), -1);
        insertLp.setMargins(dp(activity, 2), 0, dp(activity, 2), 0);
        row.addView(insert, insertLp);
        ribbonCells.add(new Object[] {insert, "insert"});
    }

    /** Adds the Edit Script button (contextual on Home, always visible on Script). */
    private static void addEditScriptCell(MainActivity activity, LinearLayout row, boolean alwaysShow) {
        ribbonCell(activity, row, "script", "Edit", "openscript", v -> {
            if (playReady || playStarting) return;
            if (!"view".equals(chromeTab)) selectTab(activity, "view");
            sendCommand(activity, "openselscript");
        });
        View cell = row.getChildAt(row.getChildCount() - 1);
        if (!alwaysShow)
            cell.setVisibility(selScript && !playReady && !playStarting ? View.VISIBLE : View.GONE);
    }

    /** Builds the active ribbon tab (Home, Avatar, Script, or Model), separating buttons into their
     *  respective Roblox Studio Next Gen tab categories. */
    private static void buildRibbon(MainActivity activity) {
        ribbonCells.clear();
        chromeZoom = null;
        LinearLayout row = new LinearLayout(activity);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setPadding(dp(activity, 4), dp(activity, 3), dp(activity, 4), dp(activity, 3));
        String tab = ribbonTab != null ? ribbonTab : "home";
        if ("avatar".equals(tab)) {
            addTransformAndSnap(activity, row);
            ribbonLine(activity, row);
            ribbonAct(activity, row, "rig", "R15 Rig", "rig15");
            ribbonAct(activity, row, "rig", "R6 Rig", "rig6");
            ribbonLine(activity, row);
            ribbonCell(activity, row, "animation", "Animation", "panel:animation", v -> onPanelButton(activity, "animation"));
            ribbonCell(activity, row, "accessory", "Accessory", "panel:accessory", v -> onPanelButton(activity, "accessory"));
            ribbonCell(activity, row, "upload", "Upload", "upload", v -> uploadSelection(activity));
        } else if ("script".equals(tab)) {
            addEditScriptCell(activity, row, true);
            addInsertCell(activity, row);
            ribbonLine(activity, row);
            ribbonCell(activity, row, "output", "Output", "panel:output", v -> onPanelButton(activity, "output"));
            ribbonCell(activity, row, "explorer", "Explorer", "panel:explorer", v -> onPanelButton(activity, "explorer"));
            ribbonCell(activity, row, "properties", "Properties", "panel:properties", v -> onPanelButton(activity, "properties"));
            ribbonLine(activity, row);
            ribbonCell(activity, row, "assistant", "AI", "panel:assistant", v -> onPanelButton(activity, "assistant"));
        } else if ("model".equals(tab)) {
            addTransformAndSnap(activity, row);
            ribbonLine(activity, row);
            ribbonAct(activity, row, "new", "Part", "parts");
            addInsertCell(activity, row);
            ribbonLine(activity, row);
            ribbonAct(activity, row, "material", "Material", "material");
            ribbonAct(activity, row, "color", "Color", "color");
            ribbonAct(activity, row, "group", "Group", "group");
            ribbonAct(activity, row, "ungroup", "Ungroup", "ungroup");
            ribbonAct(activity, row, "lock", "Lock", "lock");
            ribbonAct(activity, row, "anchor", "Anchor", "anchor");
            ribbonLine(activity, row);
            ribbonAct(activity, row, "duplicate", "Duplicate", "duplicate");
            ribbonAct(activity, row, "delete", "Delete", "delete");
            ribbonLine(activity, row);
            ribbonAct(activity, row, "union", "Union", "union");
            ribbonAct(activity, row, "negate", "Negate", "negate");
            ribbonAct(activity, row, "separate", "Separate", "separate");
        } else {
            // Home: Transform & Snap | Insert | Appearance & Model | Panels | AI
            addTransformAndSnap(activity, row);
            ribbonLine(activity, row);
            ribbonAct(activity, row, "new", "Part", "parts");
            addInsertCell(activity, row);
            addEditScriptCell(activity, row, false);
            ribbonLine(activity, row);
            ribbonAct(activity, row, "material", "Material", "material");
            ribbonAct(activity, row, "color", "Color", "color");
            ribbonAct(activity, row, "group", "Group", "group");
            ribbonAct(activity, row, "ungroup", "Ungroup", "ungroup");
            ribbonAct(activity, row, "lock", "Lock", "lock");
            ribbonAct(activity, row, "anchor", "Anchor", "anchor");
            ribbonLine(activity, row);
            ribbonCell(activity, row, "explorer", "Explorer", "panel:explorer", v -> onPanelButton(activity, "explorer"));
            ribbonCell(activity, row, "properties", "Properties", "panel:properties", v -> onPanelButton(activity, "properties"));
            ribbonCell(activity, row, "toolbox", "Toolbox", "panel:toolbox", v -> onPanelButton(activity, "toolbox"));
            ribbonCell(activity, row, "assets", "Assets", "panel:assets", v -> onPanelButton(activity, "assets"));
            ribbonCell(activity, row, "output", "Output", "panel:output", v -> onPanelButton(activity, "output"));
            ribbonCell(activity, row, "comments", "Comments", "panel:comments", v -> onPanelButton(activity, "comments"));
            ribbonCell(activity, row, "zoom", "Zoom To", "zoom", v -> zoomTo(activity));
            chromeZoom = row.getChildAt(row.getChildCount() - 1);
            ribbonLine(activity, row);
            ribbonCell(activity, row, "assistant", "AI", "panel:assistant", v -> onPanelButton(activity, "assistant"));
        }
        chromeRibbon.removeAllViews();
        chromeRibbon.addView(row, new FrameLayout.LayoutParams(-2, -1));
        chromeRibbon.scrollTo(0, 0);
        ribbonBuilt = tab;
        updateNameAndSnap();
    }

    /** Studio's own menus become the app's while the editor is on screen (not signing in, not in a test). */
    static boolean watchMenus() {
        return enabled && !signingIn && (uiReady || playReady) && !(playStarting && !playReady) && !atHome;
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



    /** A tap on Qtitan's close button in the plugin window's title bar (StudioInput): the app's own close. */
    public static void closePluginFromTitleBar(MainActivity activity) {
        handler.post(() -> {
            if (pluginPanel == null) return;
            playGuardUntil = android.os.SystemClock.uptimeMillis() + 2500;
            closePluginPanel(activity);
        });
    }

    /** Until when Play ignores taps (a plugin window's close button was just tapped beside it). */
    private static long playGuardUntil;

    private static void onPlay(MainActivity activity) {
        if (android.os.SystemClock.uptimeMillis() < playGuardUntil) return;
        if (playReady) {
            // F5 in Studio toggles pause and resume.
            sendCommand(activity, "pause");
            chromePaused = !chromePaused;
        } else if (!playStarting) {
            playStarting = true;
            // Size the simulated phone for Play's area (no bottom bars), not the smaller
            // edit area from the plugin's last one-second mode poll.
            FrameLayout frame = chromeRoot(activity);
            if (frame != null && frame.getWidth() > 0 && frame.getHeight() > dp(activity, TOP_DP)) {
                int playW = frame.getWidth(), playH = frame.getHeight() - dp(activity, TOP_DP);
                LorieView view = activity.getLorieView();
                if (view != null) {
                    Rect a = view.getAvailableRect();
                    int fullW = a.width() + view.getExtraRightInset();
                    int fullH = a.height() + Math.max(0, lastToolsInset) + Math.max(0, lastBottomInset);
                    if (fullW > 0 && fullH > 0) { playW = fullW; playH = fullH; }
                }
                if (outputDocked(activity)) {
                    Rect playArea = new Rect(0, 0, playW, playH);
                    playH = Math.max(dp(activity, 120), playH - outputDockHeight(activity, playArea));
                }
                sendCommand(activity, "play:" + Runtime.mobilePixels(activity, playW)
                        + ":" + Runtime.mobilePixels(activity, playH));
            } else {
                sendCommand(activity, "play");
            }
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

    /** The bottom bar: the transform tools' row (Explorer, Properties, Output, Zoom To and Insert are in the Home ribbon). */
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

        // (Explorer, Properties, Output, Zoom To and Insert are in the Home ribbon: buildRibbon.)
        return stack;
    }

    /** Zoom To: focus the selection and show the 3D view, even when asked from a panel's tab. */
    private static void zoomTo(MainActivity activity) {
        if (playStarting && !playReady) return;   // (Server mode: the server's camera)
        // One command: a separate tab:view followed by act:zoom could overwrite the first one.
        if (!"view".equals(chromeTab)) {
            chromeTab = "view";
            updateChrome(activity);
            syncToolWindow(activity);
            updateTabStrip(activity);
            applyCrop(activity);
        }
        sendCommand(activity, "act:zoom");
    }

    /** In the Home ribbon: "+" opens Studio's Insert Object menu (as the 3D view's double tap does); new
     * objects go into the selected instance, as in Studio's Explorer. */
    private static View insertCell(MainActivity activity, boolean ribbon) {
        LinearLayout cell = new LinearLayout(activity);
        cell.setOrientation(LinearLayout.VERTICAL);
        cell.setGravity(Gravity.CENTER);
        cell.setClickable(true);
        cell.setContentDescription("Insert object");
        cell.setBackground(new RippleDrawable(ColorStateList.valueOf(RIPPLE), null, null));
        TextView plus = classicText(activity, "+", ribbon ? 30 : 26, C_TEXT);
        plus.setGravity(Gravity.CENTER);
        plus.setIncludeFontPadding(false);
        // As tall as the other buttons' icons.
        cell.addView(plus, new LinearLayout.LayoutParams(-2, dp(activity, ribbon ? 26 : 22)));
        TextView label = classicText(activity, ribbon ? "Insert" : "INSERT", ribbon ? 13 : 12, ribbon ? C_TEXT : C_TAB_TEXT);
        label.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
        lp.topMargin = dp(activity, 2);
        cell.addView(label, lp);
        // It opens over whichever tab is showing, so a child can be added to what Explorer has selected.
        cell.setOnClickListener(v -> {
            if (playStarting && !playReady) return;   // (the Client side: dimmed)
            viewForPlayAction(activity);
            sendCommand(activity, "insertobject");
        });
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
            Bitmap raw = BitmapFactory.decodeFile(new File(Runtime.rootfs(ctx), "root/classic-icons/" + classic).getPath());
            // Small 16 px pixel art stays crisp when enlarged.
            if (raw != null && raw.getWidth() <= 16) {
                icon = Bitmap.createScaledBitmap(raw, raw.getWidth() * 3, raw.getHeight() * 3, false);
                if (icon != raw) raw.recycle();
            } else {
                icon = raw;
            }
        }
        if (icon == null && "wrench".equals(name)) {
            // Studio has no wrench of its own: the wrench half of its Toolbox icon (a screwdriver and a wrench).
            String theme = Boolean.FALSE.equals(themeDark) ? "Light" : "Dark";
            for (File dir : studioVersions(ctx)) {
                Bitmap both = BitmapFactory.decodeFile(new File(dir,
                        "content/studio_svg_textures/Shared/Ribbon/" + theme + "/Medium/RibbonToolbox@2x.png").getPath());
                if (both == null) continue;
                int w = both.getWidth(), h = both.getHeight(), half = w - w / 2;
                icon = Bitmap.createBitmap(h, h, Bitmap.Config.ARGB_8888);
                android.graphics.Rect srcRect = new android.graphics.Rect(w / 2, 0, w, h);
                android.graphics.RectF dstRect = new android.graphics.RectF((h - half) / 2f, 0, (h + half) / 2f, h);
                new android.graphics.Canvas(icon).drawBitmap(both, srcRect, dstRect, null);
                both.recycle();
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
            case "animation": path = "Ribbon/Dark/Large/AnimationEditor"; break;
            case "accessory": path = "Ribbon/Dark/Large/AccessoryFittingTool"; break;
            case "upload": path = "InsertableObjects/Dark/Standard/PublishService"; break;
            case "script": path = "InsertableObjects/Dark/Standard/Script"; break;
            default:
                path = "WidgetIcons/Dark/Standard/" + Character.toUpperCase(name.charAt(0)) + name.substring(1);
        }
        // The light theme's own icon where Studio has one (dark ones are white: lost on the light bars), else the dark.
        String[] tries = Boolean.FALSE.equals(themeDark) && path.contains("/Dark/")
                ? new String[] {path.replace("/Dark/", "/Light/"), path} : new String[] {path};
        for (String one : tries)
            for (File dir : studioVersions(ctx)) {
                Bitmap icon = BitmapFactory.decodeFile(new File(dir, "content/studio_svg_textures/Shared/" + one + "@2x.png").getPath());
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
        if (chromeTop == null || chromeTitle == null)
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
            // The editor's tool is still on in Studio after the test (its handles on the part): lit again, not left
            // dark over a Rotate the editor still has (the Server side's tools were that side's own).
            chromeTool = toolBeforeTest;
            chromeTab = "view";
        }
        if (!chromeTesting && test) {
            chromeClient = true;   // a play test opens on its Client view
            playBarsShown = false;
            toolBeforeTest = chromeTool;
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
        if (chromeZoom != null) {
            boolean zoomOff = test && !playReady;
            chromeZoom.setEnabled(!zoomOff);
            chromeZoom.setAlpha(zoomOff ? C_DISABLED : 1f);
        }
        chromePlay.setImageBitmap(studioIcon(activity, test && !chromePaused ? "pause" : "play"));
        chromePlay.setContentDescription(test && !chromePaused ? "Pause" : test ? "Resume" : "Play");
        if (!test)
            chromePaused = false;
        boolean shown = ribbonShown();
        boolean bars = !test || playTabs();
        boolean view = bars && "view".equals(chromeTab);
        // Room in the row for Stop and Client/Server: Redo, unavailable in a test anyway, steps aside.
        chromeRedo.setVisibility(test ? View.GONE : View.VISIBLE);
        if (ribbonTabPicker != null) {
            ribbonTabPicker.setText(ribbonTabLabel(ribbonTab).toUpperCase(java.util.Locale.ROOT) + " ▾");
            if (restyle(ribbonTabPicker, shown)) {
                ribbonTabPicker.setTextColor(shown ? C_TAB_TEXT_SELECTED : C_TAB_TEXT);
                ribbonTabPicker.setBackground(shown ? tabMarker(C_TAB_SELECTED, activity)
                        : new RippleDrawable(ColorStateList.valueOf(RIPPLE), null, null));
            }
            ribbonTabPicker.setAlpha(playStarting && !playReady ? C_DISABLED : 1f);
        } else {
            for (int i = 0; i < RIBBON_TABS.length; i++) {
                if (ribbonTabViews[i] == null) continue;
                boolean on = shown && RIBBON_TABS[i].equals(ribbonTab);
                if (restyle(ribbonTabViews[i], on)) {
                    ribbonTabViews[i].setTextColor(on ? C_TAB_TEXT_SELECTED : C_TAB_TEXT);
                    ribbonTabViews[i].setBackground(on ? tabMarker(C_TAB_SELECTED, activity)
                            : new RippleDrawable(ColorStateList.valueOf(RIPPLE), null, null));
                }
                ribbonTabViews[i].setAlpha(playStarting && !playReady ? C_DISABLED : 1f);
            }
        }
        boolean plugins = shown && "plugins".equals(ribbonTab);
        if (!shown || plugins) snapMode = false;
        chromeRibbon.setVisibility(shown && !plugins && !snapMode ? View.VISIBLE : View.GONE);
        chromeSnapRow.setVisibility(shown && !plugins && snapMode ? View.VISIBLE : View.GONE);
        if (plugins) PluginMenus.showRibbon(activity, chromePluginsRibbon);
        else PluginMenus.hideRibbon(activity, chromePluginsRibbon);
        if (shown && !plugins && !ribbonTab.equals(ribbonBuilt))
            buildRibbon(activity);
        chromeNameBar.setVisibility(nameDp() > 0 ? View.VISIBLE : View.GONE);
        // The arrow points the way the ribbon goes when tapped: up to fold it, down to bring it back.
        boolean open = shown;
        chromeFold.setRotation(open ? 180 : 0);
        chromeFold.setContentDescription(open ? "Hide the ribbon" : "Show the ribbon");
        updateNameAndSnap();
        chromeStop.setVisibility(test ? View.VISIBLE : View.GONE);
        for (Object[] c : ribbonCells) {
            LinearLayout cell = (LinearLayout) c[0];
            String key = (String) c[1];
            if ("toolsrow".equals(key)) {
                boolean toolsOff = playStarting && !playReady;
                cellStyle(cell, !toolsOff && bottomToolsShown, activity);
                cell.setAlpha(toolsOff ? C_DISABLED : 1f);
            } else if (key.startsWith("panel:")) {
                cellStyle(cell, bars && (key.substring(6).equals(chromeTab) || openPanels.contains(key.substring(6))), activity);
                if ("panel:comments".equals(key)) {
                    int want = commentsShown && !test ? View.VISIBLE : View.GONE;
                    if (cell.getVisibility() != want) cell.setVisibility(want);
                }
            } else if ("act".equals(key) || "snap".equals(key) || "insert".equals(key)) {
                // Edit actions: dimmed only while a test starts. On either side they go to that side's plugin.
                cell.setAlpha(playStarting && !playReady ? C_DISABLED : 1f);
            } else if ("upload".equals(key)) {
                cell.setAlpha(test ? C_DISABLED : 1f);
            } else if ("openscript".equals(key)) {
                if ("script".equals(ribbonTab)) {
                    if (cell.getVisibility() != View.VISIBLE) cell.setVisibility(View.VISIBLE);
                    cell.setAlpha(selScript && !test ? 1f : C_DISABLED);
                } else {
                    int want = selScript && !test ? View.VISIBLE : View.GONE;
                    if (cell.getVisibility() != want) cell.setVisibility(want);
                    cell.setAlpha(1f);
                }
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
        // Only on the 3D view's tab, editing or in a test: not over Explorer, Properties, a loading panel or a script.
        // Their room stays reserved (the area fill.py fits Studio to does not change); the panel or script is drawn
        // down over it (toolsBand).
        chromeToolsRow.setVisibility(bars && bottomToolsShown && !contentNotView() && !isPanelTab(chromeTab)
                ? View.VISIBLE : View.GONE);
        for (int i = 0; i < TOOLS.length; i++) {
            cellStyle((LinearLayout) bottomToolCells[i], view && TOOLS[i].equals(chromeTool), activity);
            bottomToolCells[i].setAlpha(1f);
        }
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



    /** A custom X screen size (mobile mode), or scaled desktop mode (null) targeting ~720 px height so
     *  desktop Studio's UI scales up cleanly for mouse and keyboard use on high-DPI phone screens. */
    private static void setResolution(Context ctx, String size) {
        SharedPreferences prefs = android.preference.PreferenceManager.getDefaultSharedPreferences(ctx);
        if (size != null) {
            if ("custom".equals(prefs.getString("displayResolutionMode", "native"))
                    && size.equals(prefs.getString("displayResolutionCustom", "")))
                return;
            prefs.edit()
                    .putString("displayResolutionMode", "custom")
                    .putString("displayResolutionCustom", size)
                    .putBoolean("adjustResolution", false)
                    .apply();
            return;
        }
        android.util.DisplayMetrics dm = ctx.getResources().getDisplayMetrics();
        int shortSide = Math.min(dm.widthPixels, dm.heightPixels);
        int scale = Math.round(Math.max(130, Math.min(220, Math.round(shortSide * 100f / 720f))) / 10f) * 10;
        if ("scaled".equals(prefs.getString("displayResolutionMode", "native"))
                && prefs.getInt("displayScale", 100) == scale)
            return;
        prefs.edit()
                .putString("displayResolutionMode", "scaled")
                .putInt("displayScale", scale)
                .apply();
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
            // Desktop mode stays clean with no floating overlay buttons (Back returns to Home).
            return;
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

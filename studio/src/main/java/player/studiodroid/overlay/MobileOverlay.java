package player.studiodroid.overlay;

import player.studiodroid.R;
import player.studiodroid.home.HomeActivity;
import player.studiodroid.input.StudioInput;
import player.studiodroid.places.FilePickerActivity;
import player.studiodroid.places.PlacesActivity;
import player.studiodroid.runtime.Runtime;
import player.studiodroid.runtime.RuntimeService;
import player.studiodroid.runtime.SignInReport;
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
            COVER_STATUS = "studiodroid-cover-status", COVER_TITLE = "studiodroid-cover-title", SIGNIN = "studio-droid-signin",
            COVER_LINE = "studiodroid-cover-line", COVER_HELP = "studiodroid-cover-help", COVER_COPY = "studiodroid-cover-copy",
            COVER_LOG = "studiodroid-cover-log";

    /** The place being opened, for the cover ("Opening Baseplate…"). */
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
    /** The settle also lasts until the view's rectangle has kept still for OPENING_STILL: Studio places its panels and
     * its phone view takes its shape for some seconds more, and the picture jumped, with dark strips beside it, right
     * after the cover lifted (emulator, 2026-12-26). At most OPENING_STILL_MAX after the view was first ready. And
     * until it has the shape of the app's area (the phone view comes up inside a wide desktop view about 2.5 s after
     * that view), at most OPENING_SHAPE_MAX: a layout without a phone view never has it. */
    private static int[] openingCrop;
    private static long openingCropSince;
    private static final long OPENING_STILL = 1400, OPENING_STILL_MAX = 9000, OPENING_SHAPE_MAX = 5000;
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
    private static volatile boolean modeInitialized;

    /** Restore persisted mobile/desktop mode once per process so Android restarts never fall back to desktop. */
    public static void syncModeFromPrefs(Context ctx) {
        if (modeInitialized || ctx == null)
            return;
        boolean mobile = ctx.getSharedPreferences("runtime", Context.MODE_PRIVATE).getBoolean("mobileMode", true);
        enabled = mobile;
        modeInitialized = true;
    }

    /** Set and persist mobile vs. desktop mode so process restarts keep the user's mode. */
    public static void setMobileMode(Context ctx, boolean mobile) {
        enabled = mobile;
        modeInitialized = true;
        if (ctx != null)
            ctx.getSharedPreferences("runtime", Context.MODE_PRIVATE).edit().putBoolean("mobileMode", mobile).apply();
    }

    /** Ensure /tmp/studio-droid-mode starts with "mobile" when Studio starts before MainActivity attaches. */
    public static void ensureMobileModeFile(Context ctx) {
        try {
            File f = new File(XServerService.tmpDir(ctx), "studio-droid-mode");
            if (f.isFile() && new String(Files.readAllBytes(f.toPath())).startsWith("mobile "))
                return;
        } catch (IOException ignored) {
        }
        android.graphics.Point size = Runtime.realSize(ctx);
        lastMode = "";
        recordMode(ctx, "mobile " + Runtime.mobilePixels(ctx, size.x) + " " + Runtime.mobilePixels(ctx, size.y));
    }

    /** Showing Studio's own sign-in page until the account is authenticated. */
    static volatile boolean signingIn;
    /** A script is open in Studio's editor: it is on screen instead of the 3D view. */
    private static boolean scriptOpen;

    /** A script is open in front (Studio's editor or the app's): Enter there is a new line, the keyboard stays. */
    public static boolean scriptInFront() {
        return scriptOpen && !isPanelTab(chromeTab) && !settingsFront();
    }
    private static TextView chromeScript;
    /** Studio's script editor on the X screen (the focused editable text, from studiomenu.dll), or null. */
    private static volatile int[] editorCrop;
    /** A script just opened: until this (uptime ms) the app waits for its floated window (the loading mark meanwhile)
     *  instead of showing Studio's own editor, docked in its window at another scale, for the moment before. */
    private static long editorWaitUntil, editorClosedAt;
    // The floating editor can take longer than the fallback timeout on a busy phone.
    private static volatile boolean editorPending;
    /** The room changed (the ribbon folded or opened): fill.py resizes the script window, and until this the app looks
     *  for its new rectangle often (at the 2 s poll, a black band stayed under the editor until the next one). */
    private static long editorFastUntil;
    /** Scripts (tab ids) whose floated window the app has shown: going back to one shows it at once. */
    private static final java.util.Set<String> shownScripts = new java.util.HashSet<>();

    /** The tab id of the script Studio reports in front, or null. */
    private static String activeScriptId() {
        try {
            org.json.JSONArray tabs = scriptTabsText != null ? new org.json.JSONArray(scriptTabsText) : null;
            for (int i = 0; tabs != null && i < tabs.length(); i++) {
                org.json.JSONObject t = tabs.optJSONObject(i);
                if (t != null && t.optBoolean("active")) return t.optString("id");
            }
        } catch (org.json.JSONException ignored) {
        }
        return null;
    }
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
    private static volatile String toolWanted, toolShown;
    /** The tab panel last brought into sight by syncToolWindow, null once no tab shows one (paneRevive). */
    private static volatile String toolLive;
    /** "tool show" asks left for the wanted panel: it goes unanswered at times in a play test (Studio answers the
     * DLL slowly then, and switching to the Server view clicks Studio's menu through it), and was never asked again. */
    private static int toolRetries;
    /** When the panel now wanted was first asked for (uptime ms): slow retries after toolRetries run out. */
    private static long toolAskedAt;
    /** Each panel's rectangle as studiomenu.dll last reported it, by "name W H X SLOT": the panels do not move, so
     * a tab shows one at once and the DLL only confirms it. */
    private static final java.util.Map<String, int[]> toolRects = new java.util.concurrent.ConcurrentHashMap<>();
    /** Panel keys whose place has been asked again after their first answer (syncToolWindow's recheck). */
    private static final java.util.Set<String> toolRechecked = java.util.concurrent.ConcurrentHashMap.newKeySet();
    /** Panels (by tab, independent of orientation) whose slow rechecks are scheduled (syncToolWindow). */
    private static final java.util.Set<String> toolSlowChecked = java.util.concurrent.ConcurrentHashMap.newKeySet();

    /** A Luau panel Studio can make again well after it first appears (its plugin still loading). */
    private static boolean slowPanel(String tab) {
        return "toolbox".equals(tab) || "assets".equals(tab) || "assistant".equals(tab) || "comments".equals(tab)
                || "plugins".equals(tab) || "animation".equals(tab);
    }
    private static final java.util.concurrent.ExecutorService TOOL_WINDOWS =
            java.util.concurrent.Executors.newSingleThreadExecutor();
    private static Runnable pluginWatch;
    /** The sign-in went through: the cover stays up until the places screen opens. */
    private static volatile boolean signInComplete;
    /** Studio dropped the account itself: user.reg keeps the deleted cookie until Wine writes it out, so only
     *  Studio's log ("signin done") says the new sign-in went through. */
    private static volatile boolean signInByLog;

    /** The touch plugin has reported its layout on screen (fill.py's "ui 1"). */
    public static volatile boolean uiReady;
    /** The play client reported that the game and local character are loaded. */
    static volatile boolean playReady;
    private static volatile boolean playStarting;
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
    /** Hold the current layout during a close until the replacement crop arrives. */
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

    /** Whether a settings tab (Select Color among them) is open, in front or behind (ColorPicker). */
    static boolean settingsOpenNow() {
        return settingsOpen();
    }

    /** The screen colour picker starting (ColorPicker.start): the place in front, its Select Color tab behind, as a tap
     *  on the place's tab does. */
    static void pickerLeave(MainActivity activity) {
        leaveSettings(activity);
        if (!"view".equals(chromeTab)) selectTab(activity, "view");
    }

    /** The picker done or left: its Select Color tab back in front, as frontSettings, with COMMAND ("colorpick X Y" or
     *  "colorpick cancel") in place of "settings front": fill.py reads the pixel before the tab comes back over it, then
     *  brings it. */
    static void pickerReturn(MainActivity activity, String command) {
        if (settingsFront() || !settingsOpen()) {
            sendCommand(activity, command);
            return;
        }
        settingsWant = true;
        settingsWantUntil = android.os.SystemClock.uptimeMillis() + SETTINGS_MASK_MS;
        settingsAway = false;
        settingsWaiting = true;
        sendCommand(activity, command);
        updateChrome(activity);
        updateTabStrip(activity);
        applyCrop(activity);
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

    /** Whether the dialog is one of Studio's teaching tips ("Curve Editor ... Got it!"). */
    private static boolean teachingTip(String json) {
        try {
            return json != null && "CalloutImpl".equals(dialogJson(json).optString("qclass"));
        } catch (org.json.JSONException e) {
            return false;
        }
    }

    /** The font size in Studio pixels a Qt dialog was laid out at ("dialogscale" PX, recorded by fill.py), or 0 for a
     *  Luau-drawn prompt or another dialog Qt did not rescale. */
    private static int dialogFontPx(String json) {
        try {
            return json == null ? 0 : dialogJson(json).optInt("font_px", 0);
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

    // Studio draws all of Explorer into one QEngineWidget. Its focus rectangle
    // covers the entire tree, so remember the row that opened Rename instead.
    private static FieldAnchor pendingField;
    private static volatile FieldAnchor editingField;
    // Keep the X window intact during a turn. Qt reparenting a Properties
    // editor or Luau rebuilding the Explorer tree discards uncommitted text.
    private static volatile boolean pinnedEdit;

    public static void rememberField(MainActivity activity, float y, boolean side, boolean left) {
        String tab = side ? (left ? leftPaneTab(activity) : paneTab) : chromeTab;
        int[] src = side ? (left ? leftPaneSrc : paneSrc) : toolCrop;
        int[] top = side ? paneTopRect : combinedTop, bottom = side ? paneBottomRect : combinedBottom;
        if (!pinnedEdit && pairTab(tab) && top != null && bottom != null && (side ? paneCombinedMade : combinedShown(activity))) {
            boolean upper = y < splitPoint(top, bottom);
            tab = upper ? "explorer" : "properties";
            src = upper ? top : bottom;
        }
        pendingField = isPanelTab(tab) && src != null ? new FieldAnchor(tab, src, Math.round(y)) : null;
    }

    public static void forgetField() {
        pendingField = null;
        finishField();
    }

    private static void finishField() {
        editingField = null;
        imeFocusRect = null;
        boolean pinned = pinnedEdit;
        pinnedEdit = false;
        MainActivity a = themeActivity;
        FrameLayout frame = a == null ? null : chromeRoot(a);
        if (frame != null) frame.setTranslationY(0);
        if (pinned && a != null) {
            toolWanted = null;
            toolCrop = null;
            syncCombinedFlag();
            handler.post(() -> {
                if (a == themeActivity && enabled) {
                    applyPaneInset(a);
                    applyMode(a);
                    applyCrop(a);
                }
            });
        }
    }

    static void rememberDialogField(int y) {
        pendingField = dialogSource == null ? null : new FieldAnchor("dialog", dialogSource, y);
    }

    private static int[] dialogSource;

    public static void setImeFocusRect(MainActivity activity, int[] rect) {
        imeFocusRect = rect;
        editingField = pendingField == null ? null : pendingField.focused(rect);
        if (activity != null && enabled) applyCrop(activity);
    }

    /** Translate the common parent so the rendered picture and touch targets
     *  move together. Always measure from the unshifted layout. */
    private static void liftField(MainActivity activity, LorieView view, FrameLayout root,
                                  int[] src, Rect dst, int[] child) {
        if (root == null || (editingField == null && root.getTranslationY() == 0)) return;
        int lift = 0;
        FieldAnchor field = editingField;
        int ime = activity.getImeHeight();
        android.view.WindowInsets insets = view.getRootWindowInsets();
        if (android.os.Build.VERSION.SDK_INT >= 30 && insets != null)
            ime = Math.max(ime, insets.getInsets(android.view.WindowInsets.Type.ime()).bottom);
        if (ime > 0 && field != null && src != null && dst != null && src[3] > 0) {
            int[] at = new int[2];
            view.getLocationInWindow(at);
            int origin = at[1] - Math.round(root.getTranslationY());
            int[] base = new int[2];
            root.getLocationInWindow(base);
            int keyboard = Math.min(view.getRootView().getHeight() - ime,
                    base[1] - Math.round(root.getTranslationY()) + root.getHeight() - activity.getImeHeight());
            int y = field.center(child != null ? child : src);
            int screenY = origin + dst.top + Math.round((y - src[1]) * dst.height() / (float) src[3]);
            lift = FieldAnchor.lift(screenY, keyboard, ime, dp(activity, 24));
        }
        if (root.getTranslationY() != -lift) root.setTranslationY(-lift);
    }

    /** The part of the script editor last told to studiomenu.dll ("popupfit X Y W H", X screen pixels; "0 0 0 0" with
     *  no editor shown): Studio puts the editor's popups (autocomplete's list and its description, tooltips) for a
     *  desktop screen, past the phone-wide editor's edges or under the keyboard; the DLL keeps them in this part. */
    private static String lastPopupFit = "";

    private static void sendPopupFit(String fit) {
        if (fit.equals(lastPopupFit)) return;
        lastPopupFit = fit;
        new Thread(() -> PluginMenus.ask("popupfit " + fit), "popup fit").start();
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

    /** Studio kept from resting for MS (RuntimeService, closing it from the notification). Main thread. */
    public static void holdStudioAwake(long ms) {
        StudioIdle.holdAwake(ms);
    }

    /** One of Studio's dialogs (its save prompt) is up in mobile mode. */
    public static boolean dialogShown() {
        return enabled && dialogUp;
    }

    public static void prepareClosePrompt() {
        if (enabled && themeActivity != null && !dialogUp)
            CloseBackdrop.capture(themeActivity.getLorieView(), handler);
    }

    private static final int EDGE_TRIM = 2;
    private static long layoutSettlingUntil;

    /** A new place must not reuse the previous place's crop/readiness. */
    public static void beginPlace() {
        CloseBackdrop.clear();
        AssistantSettingsNavigation.hide();
        lastViewportCrop = null;
        layoutSettlingUntil = 0;
        lastPopupFit = "";   // (a new Studio's studiomenu.dll knows no editor part yet)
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
        pairWide = portraitChat = false;
        centerWide = null;
        combinedMade = false;
        pairPrepared = false;
        combinedH = 0;
        splitCentered = false;
        splitCenterAttempts = 0;
        splitCenterGen++;
        outputDockMade = false;
        dockMade.clear();
        centerTabMade.clear();
        uprightCovered.clear();
        if (dockSeen.contains(panelName("animation"))) postTrackList(null);
        dockSeen.clear();
        dockFront = null;
        dockTabsRect = null;
        outputSrc = null;
        outputDst = null;
        outputRegions = null;
        aeBorderX = 0;
        aeTip = null;
        outputWanted = null;
        outputRegion = false;
        outputRechecked.clear();
        writeCombinedFlag(null);
        scriptTabsText = null;
        scriptShownNow = null;
        editorPending = false;
        editorCrop = null;
        shownScripts.clear();
        settingsWant = null;
        settingsShown = settingsWaiting = settingsAway = false;
        settingsKind = null;
        settingsClosingUntil = 0;
        settingsLeaving = false;
        tabTapped = null;
        toolRects.clear();   // the last session's panel places: an empty part of the strip until the new panel is up
        toolRechecked.clear();
        toolSlowChecked.clear();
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
    /** In-Studio native "Add-ons" panel tab (1:1 in placement & look with Studio's "Plugins" tab). */
    private static player.studiodroid.settings.AddonsPanelView addonsPanelView;
    /** The AI assistants' tab: all of them in one view, made when first shown. */
    private static View agentView, robloxView, voiceView;
    private static final String AGENTS = "agents";
    /** Explorer, Properties and Output as tabs of the top strip, in the order opened: their buttons open one (and
     * select it), and close it again when it is the one shown; so do the tabs' close buttons. */
    private static final java.util.LinkedHashSet<String> openPanels = new java.util.LinkedHashSet<>();
    /** Ribbon tabs in the top bar: shown inline on wide/tablet screens (>= 600 dp), or collapsed into a compact
     *  dropdown switcher on phones so all categories stay accessible without crowding the title bar. */
    private static final String[] RIBBON_TABS = {"home", "avatar", "script", "model", "plugins"};
    private static final String[] RIBBON_TAB_LABELS = {"Home", "Avatar", "Script", "Model", "Plugins"};
    private static final TextView[] ribbonTabViews = new TextView[RIBBON_TABS.length];
    private static TextView ribbonTabPicker;
    /** The phone's tab list: a small arrow beside the one tab shown (the tab itself folds the ribbon, as before). */
    private static View ribbonTabArrow;
    private static android.widget.PopupWindow ribbonTabPopup;
    private static String ribbonTab = "home", ribbonBuilt;
    /** The Home ribbon's Tools button (a wrench) opens Select, Move, Scale and Rotate in a row above the bottom
     * tabs: shown, its room is reserved at the picture's bottom (LorieView's extra bottom inset). */
    private static String toolBeforeTest;   // the editor's tool when a test began (it is still on after it)
    private static boolean bottomToolsShown = true;   // phones: the five tools stay at the bottom

    /** On tablets, transform tools live in the top ribbon instead of a separate bottom bar. */
    private static boolean toolsInBottom(Context ctx) {
        return bottomToolsShown && !Runtime.isTablet(ctx) && !railsShown(ctx);   // (the left rail has them)
    }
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
    static int C_TITLEBAR, C_MAIN, C_TABBAR, C_TAB_SELECTED, C_TAB_TOPBAR, C_TAB_TEXT,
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
    private static Runnable pendingMode;
    private static String queuedMode;
    private static Runnable studioWatch;
    private static String lastMode = "";
    private static android.os.PowerManager.WakeLock loading;
    private static ObjectAnimator coverLine;
    private static Runnable coverLogTick;
    private static boolean coverLogPolling;
    private static long coverLogGeneration;
    private static Runnable signInCheck;
    private static boolean signInPolling;
    /** Since when this sign-in has been waited for (elapsedRealtime), whether Studio's page is up, and why the
     *  cover says it is not: Studio gone, or slow to show it (see checkSignInPage). */
    private static long signInSince, signInCompleteAt;
    private static boolean signInCardUp, signInStopped, signInSlow;
    private static final long SIGNIN_START = 15_000, SIGNIN_SLOW = 180_000;

    /**
     * Keep the display on (and wake it if it already dimmed) while Studio starts or a place loads: that
     * takes minutes on a phone, longer than the usual screen timeout, and a sleeping screen makes it
     * look stuck. Each call extends the timeout; {@link #awakeDone()} releases it as soon as the 3D
     * view is up. The time limit means a lock is never held indefinitely if that moment never comes.
     */
    public static synchronized void keepAwake(Context ctx, long millis) {
        if (loading == null) {
            android.os.PowerManager pm = (android.os.PowerManager)
                    ctx.getApplicationContext().getSystemService(Context.POWER_SERVICE);
            loading = pm.newWakeLock(android.os.PowerManager.SCREEN_BRIGHT_WAKE_LOCK
                    | android.os.PowerManager.ACQUIRE_CAUSES_WAKEUP, "StudioDroid:loading");
            loading.setReferenceCounted(false);
        }
        loading.acquire(millis);
    }

    static synchronized void awakeDone() {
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

    /** UNTIL_EXIT: user intentionally closed Studio (File > Close: go straight to the picker once Studio exits).
     *  Otherwise keep watching even after a mobile-mode place has loaded so an unexpected exit (e.g. Android OOM
     *  kill 137) prompts to reopen or return to Places instead of leaving a black display behind.
     *  An exit the app asked for (RuntimeService.closedOnPurpose: Home's Close Studio, Repair Void, an account switch)
     *  is never reported as a crash. And nothing is done while this screen is behind another one: it opened Places
     *  over Home after Home's Close Studio (and over the repair's progress), so it waits until it is in front again. */
    private static void startStudioWatch(MainActivity activity, boolean untilExit) {
        stopStudioWatch();
        if (signingIn)
            return;
        studioWatch = () -> {
            if (activity.isFinishing() || activity.isDestroyed() || signingIn)
                return;
            if (!RuntimeService.studioRunning() && !RuntimeService.placePending() && !RuntimeService.studioStarting()) {
                if (!activity.getLifecycle().getCurrentState().isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED)) {
                    handler.postDelayed(studioWatch, 2000);   // (acted on once the user is back here)
                    return;
                }
                studioWatch = null;
                if (!untilExit && enabled && !RuntimeService.closedOnPurpose()) {
                    int rc = RuntimeService.lastStudioExitCode(activity);
                    if (rc != 0) {
                        showStudioStoppedDialog(activity, rc);
                        return;
                    }
                }
                Intent next = new Intent(activity, enabled ? PlacesActivity.class : HomeActivity.class);
                next.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP);
                activity.startActivity(next);
                return;
            }
            handler.postDelayed(studioWatch, 2000);
        };
        handler.postDelayed(studioWatch, 8000);
    }

    private static void showStudioStoppedDialog(MainActivity activity, int exitCode) {
        if (activity.isFinishing() || activity.isDestroyed())
            return;
        String msg;
        if (exitCode == 137) {
            msg = "Roblox Studio was closed by Android (out of memory).\n\n"
                    + "Heavy places in Play mode can exceed available RAM on this device.";
        } else if (exitCode > 0) {
            msg = "Roblox Studio stopped unexpectedly (exit code " + exitCode + ").";
        } else {
            msg = "Roblox Studio stopped unexpectedly.";
        }
        String target = RuntimeService.lastTarget();
        android.app.AlertDialog.Builder b = new android.app.AlertDialog.Builder(activity)
                .setTitle("Studio stopped")
                .setMessage(msg)
                .setCancelable(false)
                .setNegativeButton("Back to Places", (d, w) -> {
                    Intent next = new Intent(activity, PlacesActivity.class);
                    next.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP);
                    activity.startActivity(next);
                });
        if (target != null && !target.isEmpty()) {
            b.setPositiveButton("Reopen", (d, w) -> {
                beginPlace();
                keepAwake(activity, 10 * 60_000);
                opening = placeName != null && !placeName.isEmpty() ? placeName : "Place";
                activity.startForegroundService(new Intent(activity, RuntimeService.class)
                        .setAction(RuntimeService.ACTION_OPEN)
                        .putExtra("target", target));
                // As the place picker opens one: this screen again (onNewIntent -> attach), which puts up the
                // "Opening…" cover and starts the watch; called directly, the dead place's picture stayed up.
                activity.startActivity(new Intent(activity, MainActivity.class)
                        .addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT | Intent.FLAG_ACTIVITY_SINGLE_TOP));
            });
        }
        b.show();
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
        LorieView.enterHook = player.studiodroid.input.TextFieldKeyboard::afterEnter;
        MainActivity.userActivityHook = () -> {
            TurnCover.clear();   // (a finger on a just-turned screen wants the live view, not its still)
            StudioIdle.touched();
            watchPanelPopup();
        };
        MainActivity.fingersHook = StudioIdle::fingers;
        // The keyboard up or down: a panel's picture is fitted above it (applyCrop, imeVisibleBottom).
        MainActivity.keepKeyboardOnTurn = () -> (editingField != null || CommandBar.hasFocus()) && enabled && !signingIn;
        MainActivity.keyHook = event -> enabled && !signingIn && !atHome && themeActivity != null
                && CommandBar.handleGlobalKey(themeActivity, event);
        MainActivity.imeHeightHook = height -> {
            MainActivity a = MainActivity.getFocusedOrAnyInstance();
            if (a != null && enabled) {
                if (height == 0) {
                    FrameLayout frame = chromeRoot(a);
                    if (frame != null) frame.setTranslationY(0);
                    // Android can briefly report zero while rebuilding the keyboard on a turn.
                    FieldAnchor old = editingField;
                    handler.postDelayed(() -> {
                        if (a == themeActivity && editingField == old && a.getImeHeight() == 0)
                            finishField();
                    }, 400);
                }
                updateCommandBarPosition(a);
                ViewportMenus.keyboardMoved();
                applyCrop(a);
            }
        };
        MainActivity.foregroundHook = StudioIdle::foreground;
        MainActivity.destroyHook = MobileOverlay::detach;
        MainActivity.serverAliveHook = () -> XServerService.isServerAlive()
                || RuntimeService.studioRunning()
                || RuntimeService.studioStarting()
                || RuntimeService.placePending();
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
                // (Now, not posted: the screen still holds the old layout's frame. The activity's resources still say
                // the old orientation here, so CONFIG's is the one that tells whether this is a turn.)
                keepForTurn(config.orientation == android.content.res.Configuration.ORIENTATION_LANDSCAPE);
                handler.post(MobileOverlay::rethemeChrome);
                handler.post(MobileOverlay::rotated);
            }

            @Override
            public void onLowMemory() {
                onTrimMemory(android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL);
            }
        });
    }

    /** A toast on the display Studio is on. */
    public static void say(Context ctx, String text) {
        android.widget.Toast.makeText(themeActivity != null ? themeActivity : ctx, text, android.widget.Toast.LENGTH_LONG).show();
    }

    /** Release cached bitmaps and transient UI state when Android reports memory pressure. */
    private static void onTrimMemory(int level) {
        handler.post(player.studiodroid.settings.AiAssistantViews::memoryLow);
        PlacesActivity.clearIconCache();
        player.studiodroid.ui.StudioLook.clearCache();
        PluginMenus.clearCache();
        handler.post(ViewportMenus::trimMemory);
        TeamPresence.clearCache();
        parsedDialog = null;
        parsedDialogJson = null;
        paneRechecked.clear();
        toolRechecked.clear();
        toolSlowChecked.clear();
        if (level >= android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) {
            handler.post(studioIcons::clear);
        }
        MainActivity activity = themeActivity;
        if (level == android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL && !enabled && activity != null
                && RuntimeService.studioRunning())
            player.studiodroid.runtime.Runtime.desktopRanShort(activity);
    }

    /** Release Activity-scoped views, observers and animators when MainActivity is destroyed. */
    private static void detach(MainActivity activity) {
        if (activity != themeActivity) return;
        settingsClosingUntil = 0;
        CloseBackdrop.clear();
        TurnCover.clear();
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
            cancelPendingMode();
        }
        if (coverLine != null) {
            coverLine.cancel();
            coverLine = null;
        }
        stopCoverLogWatch();
        ViewportCapture.detach(activity);
        removeChrome();
        tabStrip = null;
        tabStripKey = null;
        splitHandle = null;
        paneView = null;
        paneViewKey = null;
        paneHandle = null;
        paneEdgeHandle = null;
        paneDragView = null;
        leftPaneView = null;
        leftPaneViewKey = null;
        leftPaneEdgeHandle = null;
        paneResizeGhost = null;
        leftPaneSrc = null;
        leftPaneDst = null;
        leftPaneWanted = null;
        leftPaneRegion = false;
        leftPaneRechecked.clear();
        outputHandle = null;
        outputSrc = null;
        outputDst = null;
        outputRegions = null;
        aeBorderX = 0;
        aeTip = null;
        outputWanted = null;
        outputRegion = false;
        dockPreview = null;
        panelLoading = null;
        panelLoadingAt = null;
        dockLoader.clear();
        leftLoader.clear();
        rightLoader.clear();
        ribbonCells.clear();
        imeWatched = false;
        controls.detach();
        PluginMenus.detach();
        TeamPresence.detach();
        ScriptEditor.detach();
        player.studiodroid.input.TextFieldKeyboard.cancel();
    }

    /** Rebuild the bars in the new colours; the plugin follows through fill.py's /mode. */
    private static void rethemeChrome() {
        rethemeChrome(true);
    }

    private static void rethemeChrome(boolean syncAutoStudioTheme) {
        MainActivity activity = themeActivity;
        if (activity == null || activity.isDestroyed() || !applyTheme(activity))
            return;
        if (syncAutoStudioTheme && StudioTheme.AUTO.equals(StudioTheme.choice(activity)))
            StudioTheme.syncStudioTheme(activity);
        if (addonsPanelView != null) addonsPanelView.retheme();
        CommandBar.applyTheme(activity);
        dropAgentView();   // (made again in the new colours)
        StudioTheme.systemBars(activity, C_TITLEBAR);
        boolean dark = Boolean.TRUE.equals(themeDark);
        if (outputHandle != null) outputHandle.setDark(dark);
        if (paneHandle != null) paneHandle.setDark(dark);
        if (splitHandle != null) splitHandle.setDark(dark);
        studioIcons.clear();   // (icons are the theme's: the dark wrench stayed white on the light bar)
        removeChrome();
        if (enabled && !signingIn) {
            updateChrome(activity);
            updateTabStrip(activity);
            paneViewKey = null;
            leftPaneViewKey = null;
            if (paneOn(activity)) updatePane(activity);
            if (leftPaneOn(activity)) updateLeftPane(activity);
            // Studio's live Qt theme switch re-polishes dock windows (which can re-show Properties' native titlebar
            // or briefly leave a stale surface): re-sync the side pane and Output once Qt finishes applying the theme.
            Log.w("SDRAIL", "retheme");   // DEBUG
            handler.postDelayed(() -> {
                if (activity.isDestroyed() || !enabled || signingIn) return;
                if (paneOn(activity)) {
                    paneWanted = null;
                    paneRechecked.clear();
                    updatePane(activity);
                }
                if (outputDockedView(activity)) {
                    outputWanted = null;
                    outputRechecked.clear();
                    applyCrop(activity);
                }
            }, 650);
        }
    }

    private static long lastScriptBackAt;
    private static volatile boolean inputMenuOpen, inputHasSel;
    /** A Terrain Editor brush is active (the touch plugin's layout says "terrain": true). */
    private static volatile boolean terrainBrush;
    private static long menuHintUntil;

    /** The phone's Back while editing or testing: More sheet, Snap steppers, open panel tabs, open touch menus, and
     *  the selection close first; with nothing left to close, Back goes to Home while leaving Studio running. */
    private static boolean onBack(MainActivity activity, boolean down) {
        if (down) return true;   // (taken on the way down too, acted on as it comes up)
        if (!enabled || signingIn || !(uiReady || playReady)) {   // desktop mode, sign-in, loading: straight to Home
            goHome(activity);
            return true;
        }
        if (ViewportMenus.dismiss()) return true;
        if (ColorPicker.back()) return true;   // picking a screen colour: left without one
        if (player.studiodroid.input.ExplorerMultiSelect.active()) {   // selecting several in Explorer: done
            player.studiodroid.input.ExplorerMultiSelect.stop(activity);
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
        if (controls.dismissOutputMenu()) return true;
        if (AssistantSettingsNavigation.isOpen()) {
            AssistantSettingsNavigation.dismiss();
            return true;
        }
        if (settingsFront()) {
            leaveSettings(activity);
            return true;
        }
        if (DialogTaps.active()) {
            new Thread(() -> {
                StudioIdle.wakeNow();
                activity.runOnUiThread(() -> {
                    LorieView v = activity.getLorieView();
                    if (v != null) {
                        v.sendKeyEvent(1, android.view.KeyEvent.KEYCODE_ESCAPE, true);
                        v.sendKeyEvent(1, android.view.KeyEvent.KEYCODE_ESCAPE, false);
                    }
                });
            }, "dialog back").start();
            return true;
        }
        if (pluginPanel != null) {
            closePluginPanel(activity);
            return true;
        }
        // In the AI tab: its list of models or chats first, then its terminal.
        if (player.studiodroid.settings.AiAssistantViews.back(agentView)
                || player.studiodroid.settings.AiAssistantViews.back(robloxView)) return true;
        if (!"view".equals(chromeTab)) {   // over a panel (Edit or Play): back to the 3D view
            selectTab(activity, "view");
            return true;
        }
        if (scriptOpen && !playReady) {   // script editor: Escape closes autocomplete; a second Back goes Home
            if (ScriptEditor.shown()) {
                lastScriptBackAt = 0;
                goHome(activity);
                return true;
            }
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
        if (!playReady && !playStarting) {   // a plugin tool still on (Render Settings, Edit Rig): off first
            PluginMenus.backOrElse(activity, () -> goHome(activity));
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
        syncModeFromPrefs(activity);
        if (Runtime.isTablet(activity))
            activity.setRequestedOrientation(android.content.pm.ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE);
        com.termux.x11.input.TouchInputHandler.backHook = down -> {
            if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) return onBack(activity, down);
            handler.post(() -> onBack(activity, down));
            return true;
        };
        BatteryFrameCap.start(activity);   // Studio capped at 30 fps below 45% battery (Settings > Performance)
        themeActivity = activity;
        StudioTheme.syncPending(activity);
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
            stopCoverLogWatch();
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

        cancelPendingMode();
        if (enabled) {
            activity.setPointerCaptureEnabled(false);
            // Put the cover in the decor before changing X11's resolution. The preference change can
            // trigger a relayout immediately, so the first intermediate Studio frame must already be masked.
            addCover(activity, root);
            // The view's size decides the 3D view's size; rotation changes it.
            pendingLayout = () -> {
                if (!enabled || activity.isDestroyed())
                    return;
                applyPaneInset(activity);
                applyMode(activity);
                applyCrop(activity);
            };
            sizeWatch = (v, l, t, r, b, ol, ot, or, ob) -> {
                if (r - l == or - ol && b - t == ob - ot)
                    return;
                handler.removeCallbacks(pendingLayout);
                handler.postDelayed(pendingLayout, (r - l > b - t) != (or - ol > ob - ot) ? 16 : 100);
            };
            view.addOnLayoutChangeListener(sizeWatch);
            File tmp = XServerService.tmpDir(activity);
            // A report from before (another Studio window, another size) would put the crop anywhere.
            //noinspection ResultOfMethodCallIgnored
            new File(tmp, CROP).delete();
            if (StudioTheme.syncPending(activity))
                rethemeChrome(false);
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
                    else if (ViewportMenus.STATE.equals(path))
                        handler.post(() -> ViewportMenus.stateArrived(activity));
                    else if (PlaceNotice.FILE.equals(path))
                        handler.post(() -> {
                            if (enabled && !signingIn && !atHome) PlaceNotice.arrived(activity, chromeRoot(activity));
                        });
                }
            };
            cropWatch.startWatching();
            handler.post(() -> applyCrop(activity));
        } else {
            controls.cancel();
            CloseBackdrop.clear();
            TurnCover.clear();
            view.setCodeInput(false);
            view.setCursorHidden(false);
            view.setRegions(null);
            view.setRegionCornerRadius(0);
            view.setDim(255);
            view.setExtraTopInset(0);
            view.setExtraBottomInset(0);
            view.setExtraLeftInset(0);
            view.setExtraRightInset(0);
            view.setCrop(0, 0, 0, 0, new android.graphics.Rect());
            setResolution(activity, null);
            if (touchDirect) {
                touchDirect = false;
                activity.setTouchMode("2");
            }
            // Desktop mode: capture hardware mice for relative camera orbit / Play look, hide the duplicate
            // Android system cursor, and focus LorieView so hardware keyboard input works immediately.
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.N) {
                android.view.PointerIcon blank = android.view.PointerIcon.getSystemIcon(activity, android.view.PointerIcon.TYPE_NULL);
                view.setPointerIcon(blank);
                if (view.getParent() instanceof View)
                    ((View) view.getParent()).setPointerIcon(blank);
            }
            view.setFocusable(true);
            view.setFocusableInTouchMode(true);
            view.requestFocus();
            activity.setPointerCaptureEnabled(true);
        }
        if (enabled && !signingIn)
            updateChrome(activity);
        else {
            ViewportCapture.detach(activity);   // (desktop mode, the sign-in page: no button to stop it with)
            removeChrome();
            setLorieMargins(activity, 0, 0);
        }
        applyMode(activity);
        if (!enabled || signingIn)
            addPill(activity, root);
        if (signingIn) {
            setResolution(activity, SignInLayer.screenSize(activity));
            startSignInWatch(activity);
        } else {
            stopSignInWatch();
            SignInLayer.clear(activity);
            // On <= 3 GB phones (memorySaver), clamp any oversized cached X11 resolution (e.g. 2736x1425)
            // down to a compact 2128x1040 before Studio starts so X11/Vulkan framebuffers save ~150-200 MB
            // while keeping panel zoom (~2.1x) close to normal (~1.8x).
            if (enabled && Runtime.memorySaver(activity) && !Runtime.isTablet(activity)) {
                SharedPreferences sp = android.preference.PreferenceManager.getDefaultSharedPreferences(activity);
                String cur = sp.getString("displayResolutionCustom", "");
                String[] parts = cur.split("x");
                int cw = 0, ch = 0;
                if (parts.length == 2) {
                    try { cw = Integer.parseInt(parts[0]); ch = Integer.parseInt(parts[1]); }
                    catch (NumberFormatException ignored) {}
                }
                if (cw <= 0 || ch <= 0 || cw > 2200 || ch > 1150)
                    setResolution(activity, "2128x1040");
            }
        }
        if (enabled && !signingIn)
            PluginMenus.startWatching(activity);
        else
            PluginMenus.stopWatching();
        // (Also while a loaded place's Studio runs: coming back from Home re-attaches, and stopping the watch here
        // left an OOM kill after that on a black screen.)
        if (!enabled || opening != null || RuntimeService.studioRunning() || RuntimeService.studioStarting()
                || RuntimeService.placePending())
            startStudioWatch(activity);
        else
            stopStudioWatch();
    }

    private static void openBrickColor(MainActivity activity) {
        if (!enabled || playReady || playStarting) return;
        if (!"view".equals(chromeTab)) selectTab(activity, "view");
        openMenu(activity, "act:color", null);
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
        dispatchRequest(activity, action);
    }

    /** Executes an app-side File/overlay request directly (from a plugin signal or native File menu). */
    private static void dispatchRequest(MainActivity activity, String action) {
        if ("desktop".equals(action)) {
            if (restartInDesktop(activity)) return;
            setMobileMode(activity, false);
            uiReady = false;
            playReady = false;
            FrameLayout content = activity.findViewById(android.R.id.content);
            attach(activity, (FrameLayout) content.getChildAt(0));
        } else if ("keyboard show".equals(action) || "keyboard hide".equals(action)) {
            // A property, filter or snap field in the touch layout took or lost focus.
            activity.getLorieView().setKeyboardVisible("keyboard show".equals(action));
        } else if ("multiselect on".equals(action) || "multiselect off".equals(action)) {
            // Explorer's native Multi-Select button toggled on or off (fill.py /multiselect/on|off).
            if ("multiselect on".equals(action))
                player.studiodroid.input.ExplorerMultiSelect.startFromPlugin(activity, selName);
            else
                player.studiodroid.input.ExplorerMultiSelect.stopFromPlugin(activity);
        } else if (action.matches("theme (auto|light|dark)")) {
            // The touch layout's File > Theme.
            StudioTheme.choose(activity, action.substring(6));
            rethemeChrome(false);
        } else if (action.matches("studiotheme (light|dark)")) {
            // Roblox Studio's own Studio Settings > Theme changed live.
            StudioTheme.chooseFromStudio(activity, action.substring(12));
            rethemeChrome(false);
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
        } else if ("brickcolor".equals(action)) {
            openBrickColor(activity);
        } else if ("colorpick".equals(action)) {
            // Select Color's Pick Screen Color tapped (fill.py took the tap): the app's picker over the place.
            ColorPicker.start(activity, chromeRoot(activity));
        } else if (action.startsWith("toast ")) {
            android.widget.Toast.makeText(activity, action.substring(6), android.widget.Toast.LENGTH_LONG).show();
        } else if ("savelocal".equals(action)) {
            if (playReady || playStarting) return;
            TOOL_WINDOWS.execute(() -> {
                org.json.JSONObject result = PluginMenus.ask("qaction fileSaveAction");
                if (result == null || !result.optBoolean("ok"))
                    activity.runOnUiThread(() -> android.widget.Toast.makeText(activity,
                            "Couldn’t confirm Save. Check Studio’s Output.", android.widget.Toast.LENGTH_LONG).show());
            });
        } else if (action.matches("saveplace \\d{1,20} rbxlx?")) {
            String[] words = action.split(" ");
            FilePickerActivity.showPlaceName(activity, words[1], words[2], placeName);
        } else if ("closeplace".equals(action)) {
            // Keep the editor visible for Studio's save/discard/cancel dialog. Only go to the picker
            // after Studio actually exits; Cancel leaves the current place and its edits untouched.
            activity.startForegroundService(new Intent(activity, RuntimeService.class).setAction(RuntimeService.ACTION_CLOSE_PLACE));
            startStudioWatch(activity, true);
        } else if (action.matches("pickfile \\d{1,20} [A-Za-z0-9,*]{1,200}")) {
            // A file dialog Studio or a plugin opened itself (the Terrain Editor's Import): Android's picker answers
            // it (fill.py check_file_dialogs), for those file types.
            String[] words = action.split(" ");
            activity.startActivity(new Intent(activity, FilePickerActivity.class)
                    .putExtra(FilePickerActivity.EXTRA_ACTION, "dialogfile")
                    .putExtra(FilePickerActivity.EXTRA_DIALOG, words[1])
                    .putExtra(FilePickerActivity.EXTRA_TYPES, words[2]));
        } else if ("openfile".equals(action) || "autosaves".equals(action) || "import".equals(action)
                || "importmodel".equals(action) || "importscript".equals(action)) {
            activity.startActivity(new Intent(activity, FilePickerActivity.class)
                    .putExtra(FilePickerActivity.EXTRA_ACTION, action)
                    .putExtra(FilePickerActivity.EXTRA_FROM_PLACE, true));
        } else if (action.matches("creatorhub (publishing|configure) \\d{1,18}")) {
            // Studio's own Manage Audience (a WebView2 page after Publish As), closed by fill.py: the same Creator Hub
            // page in Android's WebView instead.
            String[] words = action.split(" ");
            activity.startActivity(new Intent(activity, player.studiodroid.settings.CreatorHubActivity.class)
                    .putExtra(player.studiodroid.settings.CreatorHubActivity.EXTRA_PAGE, words[1])
                    .putExtra(player.studiodroid.settings.CreatorHubActivity.EXTRA_UNIVERSE, Long.parseLong(words[2])));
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

        boolean compactHeight = activity.getResources().getDisplayMetrics().heightPixels < (int) (500 * density);
        int pad = (int) ((compactHeight ? 12 : 22) * density);
        int cardWidth = Math.min((int) (activity.getResources().getDisplayMetrics().widthPixels * 0.88f),
                (int) (420 * density));
        LinearLayout card = new LinearLayout(activity);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setGravity(Gravity.CENTER_HORIZONTAL);
        card.setPadding(pad, pad, pad, pad);
        // No panel behind it: the logo, name and progress sit straight on the (scrimmed) backdrop.
        FrameLayout.LayoutParams cardAt = new FrameLayout.LayoutParams(cardWidth, -2, Gravity.CENTER);
        if (compactHeight)
            cardAt.bottomMargin = (int) (40 * density);
        cover.addView(card, cardAt);

        int iconSize = (int) ((compactHeight ? 72 : 96) * density);
        ImageView icon = new ImageView(activity);
        icon.setBackground(round(RAISE, (int) (10 * density), 0, 0));
        icon.setClipToOutline(true);
        icon.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        icon.setImageResource(R.drawable.studio_logo);
        card.addView(icon, new LinearLayout.LayoutParams(iconSize, iconSize));

        TextView title = coverText(activity, coverName(), 20, TEXT, true);
        title.setTag(COVER_TITLE);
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
        // Sign-in only (showSignInHelp): what to do when the page does not come.
        track.setTag(COVER_LINE);
        TextView help = coverText(activity, "", 13, TEXT2, false);
        help.setTag(COVER_HELP);
        help.setPadding(0, (int) (18 * density), 0, 0);
        help.setVisibility(View.GONE);
        card.addView(help, new LinearLayout.LayoutParams(-1, -2));
        TextView copy = textAction(activity, "Copy log", v -> copySignInLog(activity, (TextView) v));
        copy.setTag(COVER_COPY);
        copy.setVisibility(View.GONE);
        LinearLayout.LayoutParams copyAt = new LinearLayout.LayoutParams(-2, -2);
        copyAt.topMargin = (int) (8 * density);
        card.addView(copy, copyAt);
        if (coverLine != null)
            coverLine.cancel();
        coverLine = ObjectAnimator.ofFloat(segment, "translationX", -segmentWidth, trackWidth);
        coverLine.setDuration(1300);
        coverLine.setRepeatCount(ValueAnimator.INFINITE);
        coverLine.setInterpolator(new LinearInterpolator());
        coverLine.start();

        // Live activity tail at the bottom center with a top fadeout so long loads never look frozen.
        int feedLines = compactHeight ? 3 : 5;
        TextView logFeed = new TextView(activity) {
            @Override protected float getTopFadingEdgeStrength() { return 1f; }
            @Override protected float getBottomFadingEdgeStrength() { return 0f; }
        };
        logFeed.setTag(COVER_LOG);
        logFeed.setTextSize(compactHeight ? 10 : 11);
        logFeed.setTextColor(0x99C4C4CA);
        logFeed.setTypeface(Typeface.MONOSPACE);
        logFeed.setGravity(Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
        logFeed.setLineSpacing(dp(activity, compactHeight ? 1 : 2), 1f);
        logFeed.setMaxLines(feedLines);
        logFeed.setVerticalFadingEdgeEnabled(true);
        logFeed.setFadingEdgeLength(dp(activity, compactHeight ? 22 : 44));
        logFeed.setClickable(false);
        logFeed.setFocusable(false);
        int feedWidth = Math.min((int) (activity.getResources().getDisplayMetrics().widthPixels * 0.92f),
                (int) (460 * density));
        FrameLayout.LayoutParams feedAt = new FrameLayout.LayoutParams(
                feedWidth, (int) ((compactHeight ? 44 : 84) * density), Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
        feedAt.bottomMargin = (int) ((compactHeight ? 8 : 24) * density);
        cover.addView(logFeed, feedAt);

        root.addView(cover, new FrameLayout.LayoutParams(-1, -1));
        cover.setElevation(999f);
        cover.bringToFront();
        if (!signingIn)
            loadCoverArt(activity, art, icon, openingIcon);
        showSignInHelp(activity, cover);
        startCoverLogWatch(activity);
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

    /** A plain text action like Android's own (a toolbar's), in the sign-in page's greys. */
    private static TextView textAction(Context ctx, String label, View.OnClickListener onClick) {
        TextView action = new TextView(ctx);
        action.setText(label);
        action.setTextColor(0xFFC4C4CA);
        action.setTextSize(15);
        action.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        action.setLetterSpacing(0.02f);
        action.setPadding(dp(ctx, 16), dp(ctx, 10), dp(ctx, 16), dp(ctx, 10));
        GradientDrawable mask = new GradientDrawable();
        mask.setColor(0xffffffff);
        mask.setCornerRadius(dp(ctx, 20));
        action.setBackground(new RippleDrawable(ColorStateList.valueOf(0x33ffffff), null, mask));
        action.setClickable(true);
        action.setOnClickListener(onClick);
        return action;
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
    /** True on tablets after hidescript hid the floating script window for a panel sharing col 1+2. */
    private static volatile boolean scriptHiddenForSlot;

    private static void watchEditor(MainActivity activity) {
        if (editorWatch != null) handler.removeCallbacks(editorWatch);
        editorWatch = null;
        if (!scriptOpen) {
            // (editorCrop kept: the script window stays painted in the panel strip so returning to a script tab
            // from the 3D viewport is an instant crop flip with zero black/repaint flash; hidescript is only
            // called when a panel sharing col 1+2 such as Asset Manager or Terrain actually opens.)
            editorWaitUntil = 0;
            editorClosedAt = android.os.SystemClock.uptimeMillis();
            applyCrop(activity);
            return;
        }
        // A script opened: its own floated window is looked for at once and often (it took the 2 s poll's next
        // turn before, with Studio's docked editor, smaller, or the script window's last script shown meanwhile).
        // Not after a blink: Studio reports "noscript" and "script" again while the script is floated, and the
        // window just found was forgotten for it.
        String id = tabTapped != null && !tabTapped.isEmpty() ? tabTapped : activeScriptId();
        if (scriptHiddenForSlot) {
            scriptHiddenForSlot = false;
            editorCrop = null;
            editorWaitUntil = android.os.SystemClock.uptimeMillis() + 3500;
            TOOL_WINDOWS.execute(() -> PluginMenus.ask("showscript"));
        } else if (editorCrop == null || (android.os.SystemClock.uptimeMillis() - editorClosedAt > 2500
                && (id == null || !shownScripts.contains(id)))) {
            editorCrop = null;
            editorWaitUntil = android.os.SystemClock.uptimeMillis() + 3500;
        }
        editorWatch = new Runnable() {
            boolean asking;
            @Override public void run() {
                if (!scriptOpen || activity.isFinishing()) return;
                // Not in desktop mode, not while Studio rests (it can't relayout without a touch, and each ask
                // wakes it), and one ask at a time (two can take 7 s when Studio is slow to answer).
                // (Without a window yet it is asked anyway: left to a resting Studio, the app showed no editor.)
                boolean fast = android.os.SystemClock.uptimeMillis() < editorFastUntil;
                if (asking) {
                    handler.postDelayed(this, editorCrop == null ? 150 : 2000);
                    return;
                }
                if (!enabled || (StudioIdle.resting() && editorCrop != null && !fast)) {
                    handler.postDelayed(this, 2000);
                    return;
                }
                asking = true;
                new Thread(() -> {
                    // The script window's editor (fill.py floats scripts into a window of the app's shape),
                    // else the editor in Studio's main window, where the keyboard focus is.
                    org.json.JSONObject e = PluginMenus.ask("scripteditor");
                    org.json.JSONArray r = e != null ? e.optJSONArray("rect") : null;
                    boolean waiting = editorPending || android.os.SystemClock.uptimeMillis() < editorWaitUntil;
                    if (r == null && !waiting) {
                        org.json.JSONObject f = PluginMenus.ask("focus");
                        r = f != null && f.optInt("role") == 42 ? f.optJSONArray("rect") : null;
                    }
                    int[] next = r != null && r.length() == 4 && r.optInt(2) > 100 && r.optInt(3) > 100
                            ? new int[] {r.optInt(0), r.optInt(1), r.optInt(2), r.optInt(3)} : null;
                    handler.post(() -> {
                        asking = false;
                        if (editorWatch != this || !scriptOpen) return;
                        if (next != null) {
                            String shown = activeScriptId();
                            if (shown != null) shownScripts.add(shown);
                        }
                        if (next != null && !java.util.Arrays.equals(next, editorCrop)) {
                            editorCrop = next;
                            editorWaitUntil = 0;
                            applyCrop(activity);
                        } else if (next == null && !waiting && editorWaitUntil != 0) {
                            editorWaitUntil = 0;   // (no window came: the loading mark goes, Studio's own is shown)
                            applyCrop(activity);
                        }
                    });
                }, "editor rect").start();
                handler.postDelayed(this, editorCrop == null && editorWaitUntil != 0 ? 150
                        : android.os.SystemClock.uptimeMillis() < editorFastUntil ? 250 : 2000);
            }
        };
        handler.post(editorWatch);
    }

    /** The EXPLORER or PROPERTIES tab's window shown, or none (another tab, a script, a plugin panel). In a play test
     * they are Studio's panels of the side on screen (the Client's or the Server's DataModel). The
     * panels live in a strip of the X screen right of Studio's window (fill.py SIDE), each in a place of its own,
     * so nothing is ever under one: a tab only changes the crop, and the panels stay where they are. */
    private static void syncToolWindow(MainActivity activity) {
        // A Qt dock/split during Rename cancels the inline editor. Reuse the
        // live panel at its existing size until the keyboard is dismissed.
        if (pinnedEdit && editingField != null && editingField.tab.equals(chromeTab)) {
            toolCrop = editingField.panel;
            return;
        }
        // Android updates Configuration before measuring the rotated surface. sizeWatch
        // runs applyCrop again after layout, with the correct insets and aspect ratio.
        LorieView surface = activity.getLorieView();
        syncVoiceButton(activity);
        if (settingsFront() && pairTab(chromeTab)) return;
        if (surface != null && surface.isLayoutRequested() && surface.getHeight() > 0
                && (surface.getWidth() > surface.getHeight()) != wideBars(activity)) return;
        int[] size = toolSize;
        // Native Android panel tabs (e.g. Community Add-ons) render directly over panelRoom without a Win32 dock window.
        syncAddonsPanel(activity);
        syncAgentPanel(activity);
        syncRobloxBar(activity);
        if (nativePanel(chromeTab)) {
            if (toolWanted != null || toolCrop != null) {
                toolWanted = null;
                toolCrop = null;
                applyCrop(activity);
            }
            return;
        }
        // A transient crop during a screen change can omit toolsize. Keep the visible
        // window until replacement geometry arrives instead of hiding and reopening it.
        if (size == null && isPanelTab(chromeTab) && pluginPanel == null && !(playStarting && !playReady)) return;
        // Explorer and Properties combined: their one window, at Explorer's place, whichever of the two tabs is chosen.
        boolean pair = pairTab(chromeTab) && combinedShown(activity) && !(playStarting && !playReady);
        String want = size == null || (playStarting && !playReady) || pluginPanel != null
                || !isPanelTab(chromeTab) ? null
                : pair ? panelName("explorer") + "|" + panelName("properties") : panelName(chromeTab);
        boolean tabletCenter = !pair && wideTablet(activity);
        boolean terrainInPane = tabletCenter && paneOn(activity)
                && ("terrain".equals(paneTab) || "comments".equals(paneTab) || "accessory".equals(paneTab));
        // Phones under the rails: the Assistant and Manage Plugins (slot 3) sized for the middle as Explorer is
        // (CENTER_X_PER_DP), reaching into the next column when the left pane does not show Toolbox or Terrain there
        // (slot 5). In one column's 338 pixels the Assistant was stretched 3.4 times, its text ~25 dp and its lines
        // cut at the right (POCO, 2026-12-11).
        boolean phoneCenter = want != null && !pair && railsShown(activity) && !Runtime.isTablet(activity)
                && panelPlace(chromeTab) == 3;
        boolean slot5Shown = inLeftPane(activity, "toolbox") || inLeftPane(activity, "terrain");
        float[] room = want == null ? null : panelRoom(activity);
        boolean phoneChat = want != null && !wideBars(activity) && !Runtime.isTablet(activity)
                && "assistant".equals(chromeTab) && size.length > 5 && size[5] == 2;
        // Portrait tabs must fit the actual room even after a landscape start or ribbon fold.
        // Own the window while it is in use so a background park cannot replace it.
        boolean phoneCatalog = want != null && !wideBars(activity) && !Runtime.isTablet(activity)
                && ("toolbox".equals(chromeTab) || "assets".equals(chromeTab));
        // Tablets held upright: a tool over the whole view was one strip column wide (~460 X pixels on a 1600-pixel
        // screen), drawn twice as large as the same tool sideways. Two columns wide and as tall as the view instead.
        boolean tabletUpright = want != null && !wideBars(activity) && Runtime.isTablet(activity)
                && size.length > 5 && size[5] == 2 && size[3] > 0;
        boolean shapePanel = phoneChat || phoneCenter || tabletCenter || phoneCatalog || (tabletUpright && !pair);
        String geometry = room != null && (pair || shapePanel)
                ? " " + Math.round(room[2] - room[0]) + "x" + Math.round(room[3] - room[1]) : "";
        String key = want == null ? null : want + geometry + " " + size[3] + " " + size[0] + " " + size[1] + " " + size[2] + " " + (size.length > 4 ? size[4] : 0)
                + (tabletCenter ? (terrainInPane ? " t1" : " t2") : "") + (phoneCenter ? (slot5Shown ? " w1" : " w2") : "")
                + (tabletUpright ? " u" : "");
        if (java.util.Objects.equals(key, toolWanted) && !(want == null && (pairWide || centerWide != null || toolCrop != null)))
            return;
        if (!java.util.Objects.equals(key, toolWanted == null ? null : toolWanted.replaceFirst("^retry ", ""))) {
            toolRetries = 4;
            toolAskedAt = android.os.SystemClock.uptimeMillis();
        }
        toolWanted = key;
        boolean enteringChat = phoneChat && !portraitChat;
        if (phoneChat != portraitChat) {
            portraitChat = phoneChat;
            outputWanted = null;
            outputSrc = null;
            syncCombinedFlag();
        }
        String leavingCenter = centerWide;
        if (centerWide != null && !centerWide.equals(want)) {   // (the wide one out of the way, as pairWide below)
            String wide = centerWide;
            centerWide = null;
            toolRects.keySet().removeIf(k -> k.startsWith(wide + " "));
            // (The tablet turned: a side pane's now, which may have shown it already.)
            String left = leftPaneOn(activity) ? leftPaneTab(activity) : null;
            if (!(left != null && wide.equals(panelName(left))) && !(paneOn(activity) && wide.equals(panelName(paneTab))))
                TOOL_WINDOWS.execute(() -> PluginMenus.ask("tool hide " + wide));
        }
        // What a tablet's upright tool covered is the parker's again; the band asks for its own window anew.
        if (!tabletUpright && !uprightCovered.isEmpty()) {
            uprightCovered.clear();
            syncCombinedFlag();
            outputWanted = null;
            outputSrc = null;
        }
        if (!pair && pairWide) {
            pairWide = false;
            syncCombinedFlag();
            outputWanted = null;
            outputSrc = null;
            // "tool combine" restores the window next time.
            if (!wideBars(activity)) TOOL_WINDOWS.execute(() -> PluginMenus.ask("tool hide " + panelName("explorer")));
        }
        if (want == null) {
            toolLive = null;   // (its window put away: revived when a tab shows it again)
            if (wideTablet(activity) && scriptOpen && !centerTabMade.isEmpty()) {
                // On tablets, scripts share col 1+2 below Output with slot-3 center panels; hide any
                // open center panel and ensure the script window is shown when switching to a script.
                TOOL_WINDOWS.execute(() -> {
                    for (String other : new String[] {"assets", "assistant", "plugins"}) {
                        String otherName = panelName(other);
                        if (openPanels.contains(other) || centerTabMade.contains(otherName))
                            PluginMenus.ask("tool hide " + otherName);
                    }
                    PluginMenus.ask("showscript");
                });
            } else if (!Runtime.isTablet(activity) && scriptOpen
                    && (openPanels.contains("assets") || dockMade.contains(panelName("assets"))
                            || (!wideBars(activity) && (openPanels.contains("accessory")
                                    || dockMade.contains(panelName("accessory")))))) {
                // On phones, a portrait script window may span column 3 (slot 6 + 7) to stay above
                // Studio's minimum width; hide slot-6 peers (and portrait dock Accessory) when returning to it.
                final boolean hideAcc = !wideBars(activity);
                TOOL_WINDOWS.execute(() -> {
                    for (String other : hideAcc ? new String[] {"assets", "accessory"} : new String[] {"assets"}) {
                        String otherName = panelName(other);
                        if (openPanels.contains(other) || dockMade.contains(otherName))
                            PluginMenus.ask("tool hide " + otherName);
                    }
                    PluginMenus.ask("showscript");
                });
            }
            if (toolCrop != null) {
                toolCrop = null;
                applyCrop(activity);
            }
            return;
        }
        // Its place in the strip's grid (fill.py strip_place).
        int place = panelPlace(pair ? "explorer" : chromeTab), rows = size.length > 5 ? size[5] : 1;
        // (Two columns wide: from its own column, or from the one before it in the strip's last.)
        final int column = tabletUpright ? Math.min(place / rows, STRIP_COLUMNS - 2) : place / rows;
        int x = size[2] + column * size[3];
        int y0 = 4 + place % rows * (size.length > 4 ? size[4] : 0);
        // On 2-row tablet strips, center tabs live in col 1 below Output's top band (y = 360), giving ~976 px of
        // vertical room (and 2 columns when Terrain isn't in the right pane) so Asset Manager renders at crisp scale.
        if (tabletCenter && rows > 1 && size.length > 4 && size[4] > 400 && place == 3)
            y0 = Math.min(360, size[4]);
        // Portrait chat needs both rows to fit its footer at a readable text size, an upright tablet's tools to be as
        // tall as the screen.
        final int y = phoneChat || tabletUpright ? 4 : y0;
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
        // Match the aspect ratio of the measured panel area.
        float roomShape = room != null && room[2] > room[0] ? (room[3] - room[1]) / (room[2] - room[0]) : 0;
        // Combined Explorer and Properties can use both rows of column 0.
        int reqW = size[0];
        int maxPairH = rows > 1 && size[4] > 0 ? rows * size[4] - 8 : size[1];
        int maxSlotH = phoneChat || tabletUpright ? maxPairH : rows > 1 && size[4] > 0
                ? (tabletCenter && place == 3 ? Math.max(300, rows * size[4] - y - 12) : Math.max(300, size[4] - 12))
                : Math.max(size[1], 900);
        int maxSlotW = size.length > 3 && size[3] > 0 ? size[3] - 8 : size[0];
        final int centerMaxW = tabletUpright ? size[3] * 2 - 8
                : tabletCenter && place == 3 && !terrainInPane && rows > 1 && size.length > 3 && size[3] > 0
                ? Math.min(size[3] * 2 - 8, 920) : (phoneChat || (phoneCenter && !slot5Shown)) && size.length > 3 && size[3] > 0
                ? size[3] * 2 - 8 : maxSlotW;
        boolean phonePair = pair && !Runtime.isTablet(activity);
        if (pair && room != null && roomShape > 0.2f) {
            float density = Math.max(1f, activity.getResources().getDisplayMetrics().density);
            // The pair can borrow column 1 while its other panels are hidden (pairWide).
            int targetW = phonePair ? phoneExplorerWidth(activity, room[2] - room[0])
                    : Math.round((room[2] - room[0]) / (density * 0.98f));
            int byHeight = Math.round((maxPairH - 24) / roomShape);
            int maxPairW = (phonePair || tabletUpright) && size.length > 3 && size[3] > 0 ? size[3] * 2 - 8 : maxSlotW;
            reqW = Math.max(size[0], Math.min(maxPairW, Math.min(targetW, byHeight)));
        } else if ((phoneCenter || phoneChat || phoneCatalog) && room != null && roomShape > 0.2f) {
            float density = Math.max(1f, activity.getResources().getDisplayMetrics().density);
            // (The Assistant's text is smaller than the other panels': made narrower, so it is drawn larger.)
            float perDp = "assistant".equals(chromeTab) ? ASSISTANT_X_PER_DP : CENTER_X_PER_DP;
            int targetW = Math.round((room[2] - room[0]) * perDp / density);
            int byHeight = Math.round((maxSlotH - 24) / roomShape);
            reqW = Math.max(phoneCatalog ? Math.min(288, maxSlotW) : 260, Math.min(centerMaxW, Math.min(targetW, byHeight)));
        } else if ((tabletCenter || tabletUpright) && room != null && roomShape > 0.2f) {
            float density = Math.max(1f, activity.getResources().getDisplayMetrics().density);
            int targetW = Math.round((room[2] - room[0]) / (density * 0.85f));
            int byHeight = Math.round((maxSlotH - 24) / roomShape);
            reqW = Math.max(260, Math.min(centerMaxW, Math.min(targetW, byHeight)));
        }
        // Manage Plugins' rows need ~400 Studio pixels on phones: as wide as other panels they ran off its left edge,
        // drawn four times larger. On tablets, tabletCenter already sizes it up to 2 columns (centerMaxW).
        if (!tabletCenter && !tabletUpright && !phoneCenter && "plugins".equals(chromeTab) && size.length > 3 && size[3] > 0)
            reqW = Math.min(size[3] - 12, Math.max(reqW, Math.round(size[0] * 1.65f)));
        final int askW0 = reqW;
        final int propFontPx = pair && room != null && (room[2] - room[0]) > 100
                ? (phonePair ? phonePropertiesFont(activity, askW0, room[2] - room[0])
                        : Math.max(9, Math.min(16, Math.round(36f * askW0 / (room[2] - room[0]))))) : 0;
        // Over Output's window in column 1 (and slot 3's): moved off the screen as another tab comes to the front
        // (above), since raising the window shown did not put it over this one (Wine, POCO F1, 2026-12-11).
        boolean coverOutput = (phonePair || (pair && tabletUpright)) && askW0 > maxSlotW && !pairWide;
        if (coverOutput) {
            pairWide = true;
            outputWanted = null;
            syncCombinedFlag();
        }
        boolean centerOver = (phoneCenter || phoneChat) && askW0 > maxSlotW;   // (over slot 5's place in the next column)
        if (centerOver || phoneChat || (tabletUpright && !pair && askW0 > maxSlotW)) centerWide = want;
        // Upright tablets: what lies in the two columns goes off the screen (raised, the wide window stayed under it)
        // and is claimed (the background park put it back on top).
        final java.util.List<String> covered = new java.util.ArrayList<>();
        if (tabletUpright && askW0 > maxSlotW) {
            for (String tab : STRIP_TABS) {
                int at = panelPlace(tab) / rows;
                String name = panelName(tab);
                if ((at == column || at == column + 1) && !tab.equals(chromeTab) && !(pair && pairTab(tab))
                        && (openPanels.contains(tab) || dockMade.contains(name) || centerTabMade.contains(name)))
                    covered.add(name);
            }
            if (!uprightCovered.containsAll(covered) || !covered.containsAll(uprightCovered)) {
                uprightCovered.clear();
                uprightCovered.addAll(covered);
                syncCombinedFlag();
                outputWanted = null;
                outputSrc = null;
            }
        }
        // (A tablet's script window is in columns 1 and 2, fill.py script_size: under any tool that wide.)
        final boolean overScripts = tabletUpright && askW0 > maxSlotW;
        final boolean pluginDock = "animation".equals(chromeTab) || "accessory".equals(chromeTab);
        final String activeCenterTab = chromeTab;
        TOOL_WINDOWS.execute(() -> {
            if (enteringChat && portraitChat) {
                for (String peer : CHAT_PEERS)
                    if (openPanels.contains(peer) && !panelName(peer).equals(leavingCenter))
                        PluginMenus.ask("tool hide " + panelName(peer));
            }
            if (coverOutput && pairWide) {
                // Output may still be floating at the landscape pane position.
                PluginMenus.ask("tool hide " + panelName("output"));
                for (String peer : new String[] {"assistant", "plugins"})
                    if (openPanels.contains(peer) && !panelName(peer).equals(leavingCenter))
                        PluginMenus.ask("tool hide " + panelName(peer));
            }
            if (!key.equals(toolWanted)) return;
            for (String name : covered) PluginMenus.ask("tool hide " + name);
            if (overScripts) {   // (watchEditor shows it again)
                scriptHiddenForSlot = true;
                PluginMenus.ask("hidescript");
            }
            int[] next = null;
            // (Where it already is: made there by fill.py. This only checks it is up, and puts it back if not.)
            if (pair && !combinedMade) {   // (fill.py leaves both to the app from now on)
                combinedMade = true;
                syncCombinedFlag();
            }
            if (shapePanel && centerTabMade.add(want)) syncCombinedFlag();
            if (centerOver && !phoneChat) {   // (slot 5's panels, not in the left pane, moved out from under it)
                for (String t : new String[] {"toolbox", "terrain"})
                    if (openPanels.contains(t) || railPlaced.contains(t)) PluginMenus.ask("tool hide " + panelName(t));
            }
            // If this panel shares a strip slot on phones (e.g. Toolbox / Terrain Editor on slot 5),
            // hide the peer before showing it so rotating from landscape never leaves the peer on top.
            String centerPeer = sharedSlotPeer(activeCenterTab);
            if (centerPeer != null && !centerPeer.equals(activeCenterTab)
                    && (openPanels.contains(centerPeer) || railPlaced.contains(centerPeer) || dockMade.contains(panelName(centerPeer))))
                PluginMenus.ask("tool hide " + panelName(centerPeer));
            // Hide any other open or previously created tablet slot-3 center panel (and any floating script
            // sharing col 1+2) so switching between Asset Manager, Assistant, Manage Plugins, Accessory
            // Fitting, and Script never leaves a peer painted on top.
            if (tabletCenter && place == 3) {
                scriptHiddenForSlot = true;
                PluginMenus.ask("hidescript");
                for (String other : new String[] {"assets", "assistant", "plugins"}) {
                    String otherName = panelName(other);
                    if (!other.equals(activeCenterTab) && (openPanels.contains(other) || centerTabMade.contains(otherName)))
                        PluginMenus.ask("tool hide " + otherName);
                }
            } else if (!Runtime.isTablet(activity) && place == 6) {
                scriptHiddenForSlot = true;
                PluginMenus.ask("hidescript");
            }
            int askW = askW0;
            int askH = pair && combinedH > 100 && known != null ? combinedH
                    : (pair && roomShape > 0 ? Math.max(size[1], Math.min(maxPairH, Math.round(askW * roomShape) + 20))
                    : (!pair && roomShape > 0 && shapePanel
                            ? Math.max(240, Math.min(maxSlotH, Math.round(askW * roomShape) + 20)) : size[1]));
            // The Animation Editor and Accessory Fitting Tool are plugin dock widgets that Studio docks into the main
            // window when their action opens them: "tool show" left the Accessory Fitting Tool docked there (the tab
            // showed the place); "tool float", the DLL's plugin-panel variant, floats it (emulator, 2026-11-25).
            org.json.JSONObject r = PluginMenus.ask((pair ? "tool combine " : pluginDock ? "tool float " : "tool show ")
                    + x + " " + y + " " + askW
                    + " " + askH + " " + want);
            if (!key.equals(toolWanted)) return;
            if (pair && propFontPx > 0) PluginMenus.ask("tool font " + propFontPx + " Properties");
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
                if (!key.equals(toolWanted)) return;
                r = PluginMenus.ask("tool combine " + x + " " + y + " " + askW + " " + askH + " " + want);
            }
            // Single center-tab panel on wide/tablet layouts: match content aspect ratio to the center room.
            for (int round = 0; !pair && !pluginDock && roomShape > 0.2f && shapePanel && round < 2; round++) {
                org.json.JSONArray got = r != null && r.optBoolean("ok") ? r.optJSONArray("rect") : null;
                if (got == null || got.length() != 4 || got.optInt(2) < 100 || got.optInt(3) < 100) break;
                int idealH = Math.round(got.optInt(2) * roomShape), off = idealH - got.optInt(3);
                if (!key.equals(toolWanted)) return;
                if (Math.abs(off) <= 4 && Math.abs(got.optInt(2) - askW) <= 24) break;
                if (askH + off >= 220 && askH + off <= maxSlotH) {
                    askH += off;
                } else {
                    int nextW = Math.max(phoneCatalog ? Math.min(288, maxSlotW) : 240, Math.min(centerMaxW, Math.round(got.optInt(3) / roomShape)));
                    if (Math.abs(nextW - askW) <= 4) break;
                    askW = nextW;
                }
                org.json.JSONObject r2 = PluginMenus.ask("tool size " + x + " " + y + " " + askW + " " + askH + " " + want);
                if (r2 == null || !r2.optBoolean("ok")) break;
                r = r2;
            }
            if (!key.equals(toolWanted)) return;
            if (pair) {   // where Studio's splitter is (between them): the app's handle over it
                org.json.JSONArray a = r != null ? r.optJSONArray("top") : null, b = r != null ? r.optJSONArray("bottom") : null;
                combinedTop = a != null && a.length() == 4 ? new int[] {a.optInt(0), a.optInt(1), a.optInt(2), a.optInt(3)} : null;
                combinedBottom = b != null && b.length() == 4 ? new int[] {b.optInt(0), b.optInt(1), b.optInt(2), b.optInt(3)} : null;
                // Read again once Qt has laid the window out (the answer comes before it).
                handler.postDelayed(() -> refreshSplitRects(activity), 500);
                handler.postDelayed(() -> refreshSplitRects(activity), 1500);
            }
            org.json.JSONArray rect = r != null && r.optBoolean("ok") ? r.optJSONArray("rect") : null;
            if (rect != null && rect.length() == 4 && rect.optInt(2) > 100 && rect.optInt(3) > 100)
                next = new int[] {rect.optInt(0), rect.optInt(1), rect.optInt(2), rect.optInt(3)};
            toolShown = next != null ? want : null;
            if (next != null) toolRects.put(key, next); else toolRects.remove(key);
            if (next != null && !pluginDock && !want.equals(toolLive)) {   // (back from off the screen: paneRevive)
                toolLive = want;
                paneRevive(() -> key.equals(toolWanted), (pair ? "tool combine " : "tool size ") + x + " " + y + " " + askW + " ", askH, want);
            }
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
                // Studio's heavier Luau panels (the Toolbox above all) are made again once their plugin has loaded,
                // up to a minute after the first: a new window, never placed, and the tab stayed black for good
                // (POCO F1, 2026-11-29; asked for again it showed at once). Placed again while the tab stays in
                // front: over the first ninety seconds.
                final String tabNow = chromeTab;
                if (crop != null && slowPanel(tabNow) && toolSlowChecked.add(tabNow)) {
                    for (int delay : new int[] {3000, 7000, 15000, 30000, 50000, 80000}) handler.postDelayed(() -> {
                        if (tabNow.equals(chromeTab) && toolWanted != null && toolWanted.startsWith(want + " ")) {
                            toolWanted = "recheck " + toolWanted;
                            syncToolWindow(activity);
                        }
                    }, delay);
                }
                if (crop == null && toolRetries > 0) {
                    // Asked again shortly (only while this panel is still the one wanted). Avoid spamming
                    // reopenStudioPanel on the first two quick polls while Studio's Luau plugin is still loading.
                    toolRetries--;
                    if (toolRetries <= 10) reopenStudioPanel(chromeTab);
                    toolWanted = "retry " + key;
                    handler.postDelayed(() -> {
                        if (("retry " + key).equals(toolWanted)) syncToolWindow(activity);
                    }, 500);
                } else if (crop == null && android.os.SystemClock.uptimeMillis() - toolAskedAt < 90_000) {
                    // Still not up after the quick retries: asked again every 2 s for a while (only while this tab
                    // is in front). The Asset Manager took longer than the 2 s of quick retries to be made on the
                    // tablet emulator; its window came up in its place, the tab kept the loading mark for good
                    // (Pixel Tablet emulator, 2026-12-08).
                    toolWanted = "retry " + key;
                    handler.postDelayed(() -> {
                        if (("retry " + key).equals(toolWanted)) syncToolWindow(activity);
                    }, 2000);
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

    /** Temporary upward shift (X pixels, > 0) applied while the soft keyboard is up so inputs in floating
     *  plugin panels (e.g. Rojo Host/Port) stay visible above the keyboard, then restored when it closes. */
    private static volatile int pluginImeShift;
    private static volatile String pluginImeTitle;

    private static void anchorPluginPanelForIme(MainActivity activity, boolean imeUp) {
        if (imeUp) {
            final String title = pluginPanel;
            int[] v0 = lastViewportCrop;
            if (!enabled || signingIn || title == null || v0 == null || pluginImeShift != 0) return;
            LorieView lv = activity.getLorieView();
            int cover = tabStrip != null && lv != null && lv.getHeight() > 0
                    ? Math.round(dp(activity, STRIP_DP) * (float) v0[3] / lv.getHeight()) : 0;
            final int topY = v0[1] + (cover > 0 && cover < v0[3] / 3 ? cover : 0) + 4;
            new Thread(() -> {
                org.json.JSONObject f = PluginMenus.ask("find " + title);
                org.json.JSONArray r = f != null && f.optBoolean("floating") ? f.optJSONArray("rect") : null;
                if (r == null || r.length() != 4) return;
                int curY = r.optInt(1);
                if (curY <= topY + 12) return;
                int dy = topY - curY;   // negative: move upward
                org.json.JSONObject moved = PluginMenus.ask("tool move 0 " + dy + " " + title);
                org.json.JSONArray nr = moved != null ? moved.optJSONArray("rect") : null;
                int[] at = nr != null && nr.length() == 4 && nr.optInt(2) > 40 && nr.optInt(3) > 40
                        ? new int[] {nr.optInt(0), nr.optInt(1), nr.optInt(2), nr.optInt(3)} : null;
                handler.post(() -> {
                    if (!title.equals(pluginPanel) || activity.isFinishing()) return;
                    pluginImeShift = -dy;
                    pluginImeTitle = title;
                    if (at != null) {
                        pluginCrop = at;
                        applyCrop(activity);
                    }
                });
            }, "plugin panel ime up").start();
        } else {
            final int shift = pluginImeShift;
            final String title = pluginImeTitle;
            pluginImeShift = 0;
            pluginImeTitle = null;
            if (shift <= 0 || title == null || !title.equals(pluginPanel)) return;
            new Thread(() -> {
                org.json.JSONObject moved = PluginMenus.ask("tool move 0 " + shift + " " + title);
                org.json.JSONArray nr = moved != null ? moved.optJSONArray("rect") : null;
                int[] at = nr != null && nr.length() == 4 && nr.optInt(2) > 40 && nr.optInt(3) > 40
                        ? new int[] {nr.optInt(0), nr.optInt(1), nr.optInt(2), nr.optInt(3)} : null;
                handler.post(() -> {
                    if (!title.equals(pluginPanel) || activity.isFinishing()) return;
                    if (at != null) {
                        pluginCrop = at;
                        applyCrop(activity);
                    }
                });
            }, "plugin panel ime down").start();
        }
    }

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
        boolean tablet = themeActivity != null && wideTablet(themeActivity);
        float uiScale = tablet ? 1.2f : PLUGIN_UI_SCALE;
        if (size != null) {
            w = Math.min(Math.round(size[0] * uiScale), v[2] * (tablet ? 60 : 94) / 100);
            h = Math.min(Math.round(size[1] * uiScale), v[3] * (tablet ? 60 : 80) / 100);
            if ("corner".equals(place))
                return new int[] {v[0] + v[2] - w - v[2] / 40, v[1] + v[3] - h - v[3] / 40, w, h};
            return new int[] {v[0] + (v[2] - w) / 2, v[1] + v[3] - h - v[3] / 20, w, h};
        }
        if ("corner".equals(place)) {
            w = v[2] * 58 / 100;
            h = v[3] * 40 / 100;
            return new int[] {v[0] + v[2] - w - v[2] / 40, v[1] + v[3] - h - v[3] / 40, w, h};
        }
        w = v[2] * (tablet ? 45 : 80) / 100;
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
        pluginImeShift = 0;
        pluginImeTitle = null;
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
        boolean tablet = wideTablet(activity);
        int barDp = tablet ? 23 : PLUGIN_BAR_DP;
        int minPx = tablet ? 28 : 30;
        return Math.max(minPx, Math.min(120, Math.round(dp(activity, barDp) * k)));
    }

    /** Follows a plugin's panel dragged by its title bar (Qtitan moves its window): where touches go to it, and
     *  where it floats again next time. */
    private static Runnable pluginFollow;
    /** The 3D view's crop (lastViewportCrop) the plugin's panel was last floated for. */
    private static int[] pluginPlacedFor;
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
                // The view changed size or place since the panel was floated (a panel up as the place opened was
                // floated before Output docked under the view: larger than the view, the phone showed a corner of
                // it, Rojo on the Pixel emulator, 2026-12-08): floated again for the view it has now.
                int[] now = lastViewportCrop, was = pluginPlacedFor;
                if (pluginImeShift == 0 && now != null && was != null && (Math.abs(now[0] - was[0]) > 8
                        || Math.abs(now[1] - was[1]) > 8 || Math.abs(now[2] - was[2]) > 8 || Math.abs(now[3] - was[3]) > 8)) {
                    pluginPlacedFor = null;
                    watchPluginPanel(activity);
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
                            if (pluginImeShift == 0)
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
            pluginImeShift = 0;
            pluginImeTitle = null;
            applyCrop(activity);
            return;
        }
        FrameLayout imeFrame = chromeRoot(activity);
        if (imeFrame != null) watchIme(activity, imeFrame);
        final String title = pluginPanel;
        final int[] sizeTries = {0};
        pluginWatch = new Runnable() {
            @Override public void run() {
                if (!title.equals(pluginPanel) || activity.isFinishing()) return;
                int[] v0 = lastViewportCrop;
                if (v0 == null) { handler.postDelayed(this, 500); return; }
                // The tab strip lies over the view's top: a panel floated at the view's top edge had its title bar
                // and close button under it (Render Settings, POCO 2026-11-29). Placed below the strip.
                LorieView lv = activity.getLorieView();
                int cover = tabStrip != null && lv != null && lv.getHeight() > 0
                        ? Math.round(dp(activity, STRIP_DP) * (float) v0[3] / lv.getHeight()) : 0;
                int[] v = cover > 0 && cover < v0[3] / 3 ? new int[] {v0[0], v0[1] + cover, v0[2], v0[3] - cover} : v0;
                int bar = pluginBarHeight(activity);
                pluginBarPx = bar;
                new Thread(() -> {
                    int[] size = pluginSizes.get(title);
                    if (size == null) {
                        // Floated by Studio (InitialDockState.Float): the size the plugin asked for. (Most of the
                        // view's size only for a panel Studio docked: it asked for a dock's share, not a size.)
                        org.json.JSONObject now = PluginMenus.ask("find " + title);
                        org.json.JSONArray r = now != null && now.optBoolean("floating") ? now.optJSONArray("rect") : null;
                        if ((now == null || now.optJSONArray("rect") == null) && ++sizeTries[0] <= 3) {
                            // Panel window is still being created; wait briefly so we read its requested floating size
                            // instead of immediately stretching it to the fallback width.
                            handler.post(() -> {
                                if (title.equals(pluginPanel) && !activity.isFinishing())
                                    handler.postDelayed(pluginWatch, 200);
                            });
                            return;
                        }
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
                        pluginPlacedFor = v0.clone();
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

    public static void cancelPlaceSwitch() {
        handler.post(() -> {
            opening = null;
            openingSince = 0;
            if (themeActivity != null && !signingIn)
                showCover(themeActivity, false);
        });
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
        // The name too, as the status: made with the cover, it kept the place's old name through the Team Create
        // reload after Publish As ("Place54" over "Opening Void Studio Fix Test 2...", 2026-11-29).
        TextView title = cover.findViewWithTag(COVER_TITLE);
        if (title != null)
            title.setText(coverName());
        showSignInHelp(activity, cover);
        boolean changedCover = show != (cover.getVisibility() == View.VISIBLE);
        cover.setVisibility(show ? View.VISIBLE : View.GONE);
        if (changedCover) tracePlay(activity, show ? "cover-shown" : "cover-hidden");
        if (coverLine != null) {
            if (show)
                coverLine.resume();
            else
                coverLine.pause();
        }
        if (show) {
            cover.setElevation(999f);
            cover.bringToFront();
            startCoverLogWatch(activity);
        } else {
            stopCoverLogWatch();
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

    /** The cover's name: the place being opened, else the one up. */
    private static String coverName() {
        return signingIn ? "Roblox Studio" : opening != null ? opening : placeName != null ? placeName : "Roblox Studio";
    }

    private static String loadingText() {
        if (signingIn)
            return signInStopped ? "Sign-in stopped" : signInComplete ? "Signing in…" : "Loading sign-in…";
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

    /** Whether mobile sign-in is currently active. */
    public static boolean isSigningIn() {
        return signingIn;
    }

    /** Whether mobile mode currently has a place open, loading, or in Play (not sitting on Studio's start page). */
    public static boolean hasActivePlace() {
        return opening != null || uiReady || playReady || playStarting || (!atHome && placeName != null);
    }

    /** Put the app and /tmp/studio-droid-mode into mobile mode before Studio starts. */
    public static void prepareMobileMode(Context ctx) {
        setMobileMode(ctx, true);
        signingIn = false;
        signInComplete = false;
        signInByLog = false;
        uiReady = false;
        playReady = false;
        playStarting = false;
        opening = null;
        openingSince = 0;
        placeName = null;
        //noinspection ResultOfMethodCallIgnored
        new File(XServerService.tmpDir(ctx), SIGNIN).delete();
        android.graphics.Point size = Runtime.realSize(ctx);
        lastMode = "";
        recordMode(ctx, "mobile " + Runtime.mobilePixels(ctx, size.x) + " " + Runtime.mobilePixels(ctx, size.y));
    }

    /** The app closing from the notification ends a sign-in under way, as Cancel does: this process may live on. */
    public static void endSignIn(Context ctx) {
        signingIn = false;
        //noinspection ResultOfMethodCallIgnored
        new File(XServerService.tmpDir(ctx), SIGNIN).delete();
    }

    /** Put the app and /tmp/studio-droid-mode into mobile sign-in mode before Studio starts. */
    public static void prepareSignIn(Context ctx) {
        enterSignIn(ctx);
        // Start Studio in mobile mode before it launches, so its heavy plugin profile is applied too.
        android.graphics.Point size = Runtime.realSize(ctx);
        lastMode = "";
        recordMode(ctx, "mobile " + Runtime.mobilePixels(ctx, size.x) + " " + Runtime.mobilePixels(ctx, size.y));
    }

    /** Show Studio's own sign-in page (QR/code) in the mobile display, then return to the picker. */
    public static void beginSignIn(Context ctx) {
        prepareSignIn(ctx);
        ctx.startForegroundService(new Intent(ctx, RuntimeService.class).setAction(RuntimeService.ACTION_STUDIO));
    }

    /** The sign-in state and fill.py's marker, for a Studio about to start or already on its sign-in page. */
    private static void enterSignIn(Context ctx) {
        signingIn = true;
        signInComplete = false;
        signInByLog = false;
        signInSince = android.os.SystemClock.elapsedRealtime();
        signInCardUp = signInStopped = signInSlow = false;
        setMobileMode(ctx, true);
        uiReady = false;
        playReady = false;
        playStarting = false;
        opening = null;
        openingSince = 0;
        placeName = null;
        PlacesActivity.clearIconCache();
        player.studiodroid.ui.StudioLook.clearCache();
        keepAwake(ctx, 10 * 60_000);
        try {
            Files.write(new File(XServerService.tmpDir(ctx), SIGNIN).toPath(), new byte[0]);
        } catch (IOException e) {
            Log.e(TAG, "cannot mark sign-in", e);
        }
    }

    private static android.app.AlertDialog outdatedNotice;

    /** Studio is too old for Roblox and will never open anything: said over the loading cover, which otherwise stayed up
     *  with no word why. Either answer closes that Studio. */
    private static void showOutdated(MainActivity activity) {
        if (outdatedNotice != null && outdatedNotice.isShowing() || activity.isFinishing() || activity.isDestroyed())
            return;
        Log.i(TAG, "Studio is out of date; Roblox refused it");
        outdatedNotice = new android.app.AlertDialog.Builder(activity, android.app.AlertDialog.THEME_DEVICE_DEFAULT_DARK)
                .setTitle("Roblox Studio is out of date")
                .setMessage("Roblox no longer accepts the version you have, so "
                        + (signingIn ? "you can't sign in" : "places can't open")
                        + " until it's updated. Your places aren't affected.")
                .setPositiveButton("Update now", (d, w) -> leaveOutdated(activity, true))
                .setNegativeButton("Not now", (d, w) -> leaveOutdated(activity, false))
                .setCancelable(false)
                .show();
    }

    private static void leaveOutdated(MainActivity activity, boolean update) {
        outdatedNotice = null;
        signingIn = false;
        uiReady = false;
        playReady = false;
        opening = null;
        openingSince = 0;
        stopSignInWatch();
        File tmp = XServerService.tmpDir(activity);
        //noinspection ResultOfMethodCallIgnored
        new File(tmp, SIGNIN).delete();
        //noinspection ResultOfMethodCallIgnored
        new File(tmp, CROP).delete();   // (its "outdated" is not the next Studio's)
        cropStale = true;
        activity.startForegroundService(new Intent(activity, RuntimeService.class)
                .setAction(RuntimeService.ACTION_CLOSE).putExtra("immediate", true));
        if (update) player.studiodroid.home.HomeActivity.updateWhenShown();
        activity.startActivity(new Intent(activity, update ? player.studiodroid.home.HomeActivity.class : PlacesActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP));
        activity.finish();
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
        // No place is open in the temporary sign-in Studio; terminate it promptly so its ~1.2 GB RAM
        // is freed before the user picks a place in PlacesActivity (avoids lmkd kills on 3 GB phones).
        activity.startForegroundService(new Intent(activity, RuntimeService.class)
                .setAction(RuntimeService.ACTION_CLOSE).putExtra("immediate", true));
        activity.startActivity(new Intent(activity, PlacesActivity.class).putExtra("refreshAccount", true));
        activity.finish();
    }

    /**
     * The sign-in page not coming is said on the cover, with the log to copy: Studio gone (a crash, or Android
     * closing it; nothing else watches Studio while signing in) told apart from Studio still loading. True when
     * sign-in was left, Studio having been closed on purpose (Home's Close Studio, Repair Void).
     */
    private static boolean checkSignInPage(MainActivity activity) {
        long waited = android.os.SystemClock.elapsedRealtime() - signInSince;
        // Watched until the account is saved: Studio can die, or never finish, after it has said it is signing in.
        boolean stopped = waited > SIGNIN_START && !RuntimeService.studioRunning()
                && !RuntimeService.studioStarting() && !RuntimeService.placePending();
        if (stopped && RuntimeService.closedOnPurpose()) {
            if (!activity.hasWindowFocus())
                return false;
            leaveSignIn(activity);
            return true;
        }
        boolean slow = signInComplete ? android.os.SystemClock.elapsedRealtime() - signInCompleteAt >= SIGNIN_SLOW
                : !signInCardUp && waited >= SIGNIN_SLOW;
        if (stopped != signInStopped || slow != signInSlow) {
            signInStopped = stopped;
            signInSlow = slow;
            showCover(activity, stopped || signInComplete || !signInCardUp);
        }
        return false;
    }

    /** The sign-in cover's second line and "Copy log", there only while the page has not come. */
    private static void showSignInHelp(MainActivity activity, View cover) {
        TextView help = cover.findViewWithTag(COVER_HELP), copy = cover.findViewWithTag(COVER_COPY);
        View line = cover.findViewWithTag(COVER_LINE);
        if (help == null || copy == null || line == null)
            return;
        boolean stopped = signingIn && signInStopped, shown = stopped || signingIn && signInSlow;
        String text = "";
        if (stopped) {
            File tmp = XServerService.tmpDir(activity);
            boolean killed = new File(tmp, "studio-droid-exit").lastModified() >= new File(tmp, SIGNIN).lastModified()
                    && RuntimeService.lastStudioExitCode(activity) == 137;
            text = (killed ? "Roblox Studio was killed, usually by Android freeing memory."
                    : "Roblox Studio stopped before you were signed in.") + " Tap Cancel to try again.";
        } else if (shown) {
            text = "This is taking longer than usual. You can keep waiting, or tap Cancel to try again.";
        }
        if (!text.contentEquals(help.getText())) {
            help.setText(text);
            copy.setText("Copy log");
        }
        help.setVisibility(shown ? View.VISIBLE : View.GONE);
        copy.setVisibility(shown ? View.VISIBLE : View.GONE);
        line.setVisibility(stopped ? View.INVISIBLE : View.VISIBLE);
    }

    private static void copySignInLog(MainActivity activity, TextView button) {
        long waited = android.os.SystemClock.elapsedRealtime() - signInSince;
        String screen = SignInLayer.screenSize(activity);
        new Thread(() -> {
            String report = SignInReport.build(activity, screen, waited);
            handler.post(() -> {
                ((android.content.ClipboardManager) activity.getSystemService(Context.CLIPBOARD_SERVICE))
                        .setPrimaryClip(android.content.ClipData.newPlainText("Void Studio sign-in log", report));
                button.setText("Log copied");
            });
        }).start();
    }

    private static void startCoverLogWatch(MainActivity activity) {
        if (coverLogTick != null)
            return;
        long generation = ++coverLogGeneration;
        coverLogTick = new Runnable() {
            @Override public void run() {
                View cover = activity.getWindow().getDecorView().findViewWithTag(COVER);
                if (cover == null || cover.getVisibility() != View.VISIBLE || activity.isFinishing() || activity.isDestroyed()) {
                    stopCoverLogWatch();
                    return;
                }
                TextView feed = cover.findViewWithTag(COVER_LOG);
                if (feed != null && !coverLogPolling) {
                    coverLogPolling = true;
                    int maxLines = Math.max(1, feed.getMaxLines());
                    new Thread(() -> {
                        String text;
                        try {
                            text = SignInReport.loadingLines(activity.getApplicationContext(), maxLines);
                        } catch (Throwable ignored) {
                            text = "";
                        }
                        String lines = text;
                        handler.post(() -> {
                            if (generation != coverLogGeneration)
                                return;
                            coverLogPolling = false;
                            if (!lines.contentEquals(feed.getText()))
                                feed.setText(lines);
                        });
                    }, "cover-log").start();
                }
                if (coverLogTick != null)
                    handler.postDelayed(this, 1000);
            }
        };
        handler.post(coverLogTick);
    }

    private static void stopCoverLogWatch() {
        if (coverLogTick != null)
            handler.removeCallbacks(coverLogTick);
        coverLogTick = null;
        coverLogGeneration++;
        coverLogPolling = false;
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
                if (!signed && checkSignInPage(activity))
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

    /**
     * Desktop mode for a Studio that was started in mobile mode: it is restarted with its place, since it has neither
     * the ribbon nor docked panels. False when there is no such Studio and the caller switches by itself.
     */
    public static boolean restartInDesktop(Context ctx) {
        if (signingIn || !RuntimeService.desktopNeedsRestart())
            return false;
        keepAwake(ctx, 5 * 60_000);
        android.widget.Toast.makeText(ctx, "Restarting Studio in desktop mode\u2026", android.widget.Toast.LENGTH_LONG).show();
        ctx.startForegroundService(new Intent(ctx, RuntimeService.class).setAction(RuntimeService.ACTION_DESKTOP)
                .putExtra("target", hasActivePlace() ? RuntimeService.lastTarget() : null));
        return true;
    }

    /** The display laid out again for a mode changed elsewhere (RuntimeService). */
    public static void reattach() {
        handler.post(() -> {
            MainActivity activity = themeActivity;
            if (activity == null || activity.isFinishing() || activity.isDestroyed()) return;   // (its onCreate does)
            FrameLayout content = activity.findViewById(android.R.id.content);
            if (content != null && content.getChildCount() > 0)
                attach(activity, (FrameLayout) content.getChildAt(0));
        });
    }

    /** Desktop mode chosen before the display exists (the place picker starts Studio directly). */
    public static void useDesktopMode(Context ctx) {
        setMobileMode(ctx, false);
        signingIn = false;
        signInComplete = false;
        signInByLog = false;
        uiReady = false;
        playReady = false;
        playStarting = false;
        opening = null;
        openingSince = 0;
        placeName = null;
        //noinspection ResultOfMethodCallIgnored
        new File(XServerService.tmpDir(ctx), SIGNIN).delete();
        // The viewer may not have been attached yet, so write the mode Studio will start with now.
        lastMode = "";
        recordMode(ctx, "desktop");
    }

    private static String lastTabRoom;

    private static Rect settingsRoom(MainActivity activity, LorieView view, Rect area) {
        Rect room = new Rect(area);
        if (tabStrip != null)
            room.top = Math.max(room.top, belowStrip(view, area.top + dp(activity, STRIP_DP)));
        else if (ribbonShown() && lastToolsInset <= 0)
            room.top += dp(activity, TOOLS_DP);
        room.bottom += toolsBand(activity);
        if (colorFront()) return room;
        int rail = railW(activity);
        room.left -= Math.max(0, view.getExtraLeftInset() - rail);
        room.right += Math.max(0, view.getExtraRightInset() - rail);
        noteTabRoom(activity, room, area.width());
        return room;
    }

    /** The room a settings tab is shown in (phone pixels), for fill.py: it lays the tab's window out in that shape
     *  (dialog_room), so the window fills it. VIEW_W: the 3D view's width (the mode's), which fill.py checks it
     *  against. Written when it changes. */
    private static void noteTabRoom(Context ctx, Rect room, int viewW) {
        if (room.width() < 100 || room.height() < 100) return;
        String text = room.width() + " " + room.height() + " " + viewW;
        if (text.equals(lastTabRoom)) return;
        try {
            File tmp = XServerService.tmpDir(ctx);
            File part = new File(tmp, "studio-droid-tabroom.part");
            Files.write(part.toPath(), text.getBytes());
            if (!part.renameTo(new File(tmp, "studio-droid-tabroom")))
                throw new IOException("cannot replace the tab room");
            lastTabRoom = text;
        } catch (IOException e) {
            Log.e(TAG, "cannot record the tab room", e);
        }
    }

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
        if (android.os.Looper.myLooper() != android.os.Looper.getMainLooper()) {
            handler.post(() -> {
                if (activity == themeActivity && !activity.isDestroyed()) applyMode(activity);
            });
            return;
        }
        // The extra-keys bar sits below the picture instead of over it, so the picture is what can be seen.
        // Only changed values are written: a write re-lays the view out, which calls this again.
        SharedPreferences prefs = android.preference.PreferenceManager.getDefaultSharedPreferences(activity);
        String orientation = signingIn ? "portrait" : enabled ? "auto" : "landscape";
        if (!orientation.equals(prefs.getString("forceOrientation", "")) || !prefs.getBoolean("adjustHeightForEK", false))
            prefs.edit().putString("forceOrientation", orientation).putBoolean("adjustHeightForEK", true).apply();
        if (pinnedEdit && enabled) return;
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
        // (Under the rails there is never a strip over it: the script window was a strip's height short, black under it.)
        int panelRoom = area.height() + Math.max(0, lastToolsInset) - dp(activity, TOOLS_DP)
                + (toolsInBottom(activity) ? dp(activity, TOOLS_DP) : 0) - (railsShown(activity) ? 0 : dp(activity, STRIP_DP));
        // Output grouped with the viewport takes the bottom strip of the 3D view's room (Edit and Play); panels
        // (panelRoom) keep the full room height.
        int viewH = outputDocked(activity) ? Math.max(dp(activity, 120), area.height() - outputDockHeight(activity, area))
                : area.height();
        // The tabs lie over the view's top, except in a play test's Client view with the ribbon open: there the
        // view starts below them (applyToolsInset), and the Client's menus (Part, Material...) opened a strip's
        // height under them.
        boolean stripAbove = (playReady || playStarting) && chromeClient && ribbonShown() && playTabs() && !railsShown(activity);
        int coverDp = tabStrip != null && !stripAbove ? STRIP_DP : 0;
        String mode = enabled ? "mobile " + Runtime.mobilePixels(activity, area.width()) + " "
                + Runtime.mobilePixels(activity, viewH) + " " + area.width() + " " + viewH
                + " " + (lastBottomInset > 0 ? lastBottomInset : 0) + " " + coverDp
                + " " + Math.max(0, lastToolsInset) + " " + Math.max(1, panelRoom)
                // And the ribbon's height (phone pixels): with it folded the panels' room is that much taller, and
                // fill.py makes their windows taller by as much, their width kept (a black band under them otherwise).
                + " " + dp(activity, TOOLS_DP) : "desktop";
        // A turn can change the surface before the rails, or the rails before the surface.
        // The intermediate area can last only a frame, but Studio spends seconds simulating it.
        // Coalesce distinct live sizes at the writer, regardless of which listener ran first.
        if (mode.equals(queuedMode)) return;
        cancelPendingMode();
        if (mode.equals(lastMode)) return;
        if (!enabled || signingIn || !uiReady) {
            recordMode(activity, mode);
            if (enabled && !signingIn && !colorFront()) settingsRoom(activity, activity.getLorieView(), area);
            return;
        }
        queuedMode = mode;
        pendingMode = () -> {
            pendingMode = null;
            queuedMode = null;
            if (enabled && !signingIn && !activity.isDestroyed() && activity == themeActivity) {
                recordMode(activity, mode);
                LorieView lv = activity.getLorieView();
                if (lv != null && !colorFront()) settingsRoom(activity, lv, lv.getAvailableRect());
            }
        };
        handler.postDelayed(pendingMode, 96);
    }

    private static void cancelPendingMode() {
        if (pendingMode != null) handler.removeCallbacks(pendingMode);
        pendingMode = null;
        queuedMode = null;
    }

    /** fill.py's report: "screen W H" (the X screen size it needs) and "crop X Y W H" or "crop off". */
    /** The script editor switched between the app's and Studio's. */
    static void refreshEditor(MainActivity activity) {
        applyCrop(activity);
    }

    // Keep a small history across leaving Studio for Home. Never record cropText,
    // command arguments, place titles or the contents of a user's panels.
    private static final ExecutorService playLogWriter = Executors.newSingleThreadExecutor();
    private static int lastPlayFlags = -1;
    private static int playProbe;

    private static boolean playVisible(View v) {
        return v != null && v.isShown() && v.getAlpha() > 0;
    }

    private static void tracePlay(MainActivity activity, String event) {
        if (activity == null || activity.isDestroyed()) return;
        LorieView view = activity.getLorieView();
        View cover = activity.getWindow().getDecorView().findViewWithTag(COVER);
        String line = System.currentTimeMillis() + " android " + event
                + " mobile=" + enabled + " ui=" + uiReady + " starting=" + playStarting
                + " play=" + playReady + " toolbarTest=" + chromeTesting + " paused=" + chromePaused
                + " client=" + chromeClient + " playBars=" + playBarsShown + " direct=" + touchDirect
                + " cover=" + playVisible(cover) + " dialog=" + dialogRegion + " script=" + scriptOpen
                + " top=" + playVisible(chromeTop) + " bottom=" + playVisible(chromeBottom)
                + " stopVisible=" + playVisible(chromeStop) + " panels=" + openPanels.size()
                + controls.playDiagnostics()
                + " crop=" + java.util.Arrays.toString(lastViewportCrop)
                + (view == null ? " noView" : " source=" + view.getInputSourceRect()
                + " viewport=" + view.getInputViewport() + " available=" + view.getAvailableRect());
        Log.i(TAG, "PlayTrace " + line);
        File dir = XServerService.tmpDir(activity);
        playLogWriter.execute(() -> {
            File log = new File(dir, "void-play.log");
            try {
                if (log.length() > 64 * 1024)
                    Files.move(log.toPath(), new File(dir, "void-play.previous").toPath(),
                            java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                Files.write(log.toPath(), (line + "\n").getBytes(java.nio.charset.StandardCharsets.UTF_8),
                        java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.APPEND);
            } catch (IOException ignored) { /* logcat still has this event */ }
        });
    }

    private static void applyCrop(MainActivity activity) {
        try {
            applyCropState(activity);
        } finally {
            int flags = (playReady ? 1 : 0) | (playStarting ? 2 : 0) | (chromeTesting ? 4 : 0)
                    | (uiReady ? 8 : 0) | (dialogRegion ? 16 : 0) | (enabled ? 32 : 0);
            if (flags != lastPlayFlags) {
                lastPlayFlags = flags;
                tracePlay(activity, "state");
            }
        }
    }

    private static void applyCropState(MainActivity activity) {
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
        boolean published = false, pluginsLoading = false, scriptSelected = false, reopening = false;
        String caption = null;
        String tabs = null;
        int[] tool = null;
        int aeBorder = 0;
        int[] tipBox = null;
        boolean settingsReading = false, settingsBehind = false, settingsOver = false, pendingScript = false;
        boolean dialogReading = false;
        for (String line : text.split("\n")) {
            if (line.equals("outdated 1")) {   // Roblox turned this Studio build away (fill.py check_outdated)
                if (opening != null || signingIn) showOutdated(activity);
                return;   // (nothing else will come of this Studio)
            }
            if (line.equals("dialogread 1")) {   // an unclassified window still being read by Qt/UIA (fill.py)
                dialogReading = true;
                continue;
            }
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
            if (line.startsWith("settings over")) {   // a modal prompt (e.g. Discard) open over an active settings tab
                settingsBehind = true;
                settingsOver = true;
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
            if (line.startsWith("caption ")) {   // the place's name in Studio's title (fill.py PLACE_CAPTION)
                caption = line.substring(8).trim().replaceAll("(?i)\\.rbxlx?$", "");
                continue;
            }
            if (line.equals("reopening 1")) {   // a place is opening behind Studio's start page (fill.py REOPEN)
                reopening = true;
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
            if (line.startsWith("aeborder ")) {
                try {
                    aeBorder = Integer.parseInt(line.substring(9).trim());
                } catch (NumberFormatException ignored) {
                }
                continue;
            }
            if (line.startsWith("aetip ")) {   // the "+" hover tooltip crossing the TrackListBorder (fill.py)
                String[] t = line.trim().split("\\s+");
                try {
                    tipBox = t.length == 5 ? new int[] {Integer.parseInt(t[1]), Integer.parseInt(t[2]),
                            Integer.parseInt(t[3]), Integer.parseInt(t[4])} : null;
                } catch (NumberFormatException ignored) {
                    tipBox = null;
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
                else if (f[0].equals("scriptpending") && f.length == 2)
                    pendingScript = f[1].equals("1");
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
            setResolution(activity, SignInLayer.screenSize(activity));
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
        if (settingsClosingUntil != 0) {
            // The last viewport coordinates still contain the dialog until Wine unmaps it. Keep the
            // tab and its frame together, including across intermediate "crop off" reports. A real
            // confirmation over the tab (Discard, etc.) must take over immediately.
            boolean prompt = settingsOver && dialogCrop != null;
            boolean replaced = crop != null && !settingsBehind && !waiting;
            if (!prompt && !replaced && !home && !stopped && !signingIn
                    && android.os.SystemClock.uptimeMillis() < settingsClosingUntil) return;
            settingsClosingUntil = 0;
            CloseBackdrop.releaseTab(handler);
        }
        if (!settingsRead && !waiting && !settingsBehind) {
            settingsKind = null;   // (kept while its tab is coming back)
        }
        boolean wasFront = settingsFront();
        settingsShown = settingsRead;
        settingsWaiting = waiting;
        settingsAway = settingsBehind;
        if (wasFront != settingsFront()) updateChrome(activity);   // (the tools' row hides for it)
        // A Toolbox or Asset Manager insert asks first ("includes scripts", "put this tool into the StarterPack?"):
        // its tab covered the dialog, and the insert waited on it unseen. The place is shown, with the dialog.
        if (dialog && !settingsRead && !waiting && ("toolbox".equals(chromeTab) || "assets".equals(chromeTab)))
            selectTab(activity, "view");
        editorPending = pendingScript;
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
        int[] prevToolSize = toolSize;
        toolSize = tool != null && tool[0] > 100 && tool[1] > 100 ? tool : null;
        if (!pairPrepared && uiReady && toolSize != null && toolSize[2] >= 480 && !atHome)
            preparePanelPair(activity, toolSize);
        boolean stripXChanged = toolSize != null && lastStripX > 0 && toolSize[2] != lastStripX;
        if (toolSize != null) lastStripX = toolSize[2];
        if (stripXChanged) {
            if (combinedMade && !paneOn(activity) && !pairTab(chromeTab)) {
                // Strip X shifted (e.g. viewport grew after closing/opening another panel): move the parked combined
                // Explorer|Properties window off-screen so it never peeks into the right edge of the 3D viewport.
                String expPrefix = panelName("explorer") + "|";
                toolRects.keySet().removeIf(k -> k.startsWith(expPrefix));
                TOOL_WINDOWS.execute(() -> PluginMenus.ask("tool hide " + panelName("explorer")));
            }
            // Any inactive railPlaced panel (e.g. Explorer opened on its own in the right rail, then folded away
            // before split-screen grew the X screen) is excluded from fill.py's parker via studio-droid-combined
            // and would stay at the old stripX right on top of the 3D viewport's right edge. Move it off-screen
            // via "tool hide" while keeping railPlaced ownership so fill.py cannot overwrite shared-slot peers.
            java.util.List<String> staleRail = new java.util.ArrayList<>();
            boolean rOn = paneOn(activity), lOn = leftPaneOn(activity);
            String docked = outputDockedView(activity) ? dockShown(activity) : null;
            synchronized (railPlaced) {
                for (String t : railPlaced) {
                    if ((pinnedEdit && pairTab(chromeTab) && pairTab(t))
                            || (rOn && (t.equals(railRight) || (paneMerged(activity) && pairTab(t))))
                            || (lOn && t.equals(railLeft))
                            || t.equals(docked) || t.equals(chromeTab))
                        continue;
                    staleRail.add(t);
                }
            }
            if (!staleRail.isEmpty()) {
                for (String t : staleRail) {
                    String prefix = panelName(t) + " ";
                    toolRects.keySet().removeIf(k -> k.startsWith(prefix));
                }
                TOOL_WINDOWS.execute(() -> {
                    for (String t : staleRail)
                        PluginMenus.ask("tool hide " + panelName(t));
                });
            }
        }
        aeBorderX = aeBorder > 0 ? aeBorder : 0;
        aeTip = tipBox != null && aeBorderX > 0 ? tipBox : null;
        updateTabStrip(activity);
        if (script != scriptOpen) {
            if (script && isPanelTab(chromeTab)) {   // a script opened (from Explorer, say): shown, the panel kept
                chromeTab = "view";
                sendCommand(activity, "tab:view");
                updateChrome(activity);
            }
            boolean closed = scriptOpen && !script;
            scriptOpen = script;
            if (leftPaneOn(activity)) {
                // Toolbox spans both rows of col 3 while no script is open; shrink/expand around slot 7.
                leftPaneWanted = null;
                updateLeftPane(activity);
            }
            if (paneOn(activity) && "accessory".equals(paneTab)) {
                // Phone Accessory spans both rows of col 3 while no script is open; shrink/expand around slot 7.
                paneWanted = null;
                updatePane(activity);
            }
            refreshChrome(activity);
            watchEditor(activity);
            if (closed && !ScriptEditor.shown()) {
                // The last script closed: its keyboard goes with it. Left up over the place, it squeezed the view
                // and a play test started then came back cropped, black boxes in it (POCO, 2026-11-29).
                LorieView view = activity.getLorieView();
                android.view.inputmethod.InputMethodManager imm = (android.view.inputmethod.InputMethodManager)
                        activity.getSystemService(Context.INPUT_METHOD_SERVICE);
                if (view != null && imm != null) {
                    forgetField();
                    imm.hideSoftInputFromWindow(view.getWindowToken(), 0);
                }
            }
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
                if (!signInComplete) {
                    signInComplete = true;
                    signInCompleteAt = android.os.SystemClock.elapsedRealtime();
                    signInSlow = false;   // counted afresh: saving the account can hang too
                }
                showCover(activity, true);
                return;
            }
            // Studio's own sign-in page is the content, its two columns stacked for the upright phone.
            SignInLayer.apply(activity, signinCard);
            signInCardUp = signinCard != null;
            showCover(activity, signInComplete || signinCard == null || signInStopped);
            return;
        }
        SignInLayer.clearIfPresent(activity);
        // When Play starts, Studio opens the game in a desktop tab. Crop to the play surface and
        // switch back to mobile so the game fills the phone instead of sitting in the desktop frame.
        if (playReady && crop != null && !enabled) {
            setMobileMode(activity, true);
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
        // Match the panel background at the edges while Android and Wine change layouts.
        view.setClearColor(edit() && dialogCrop == null ? panelBackground() : 0);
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
            if (tabStrip != null)
                scriptArea.top = Math.max(scriptArea.top, belowStrip(view, scriptArea.top + dp(activity, STRIP_DP)));
            scriptArea.offset(at[0] - rootAt[0], at[1] - rootAt[1]);
        }
        ScriptEditor.show(activity, root, nativeEditor ? scriptArea : null);
        ScriptEditor.showSwitch(activity, root, APP_SCRIPT_EDITOR && !nativeEditor ? scriptArea : null);
        int[] panelWindow = isPanelTab(chromeTab) ? toolCrop : null;   // a panel's tab over whatever Studio shows
        // A panel's tab whose panel Studio is still making: Studio's loading mark in its place, not the place or black.
        showPanelLoading(activity, view, ((isPanelTab(chromeTab) && toolCrop == null && pluginPanel == null
                && !nativePanel(chromeTab))
                || (scriptOpen && editorCrop == null && !isPanelTab(chromeTab) && !playReady
                        && (editorPending || editorWaitUntil != 0)))
                && dialogCrop == null && !settingsWaiting && enabled && !signingIn);
        // (The Explorer/Properties handles are put away while a popup is up: they were drawn across Insert Object's list.)
        if (popups.isEmpty() == panelPopupUp) {
            panelPopupUp = !popups.isEmpty();
            updateSplitHandle(activity);
            updatePaneHandle(activity);
        }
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
        if (settingsWaiting || editor == null || dialogCrop != null || playReady) sendPopupFit("0 0 0 0");
        if ((dialogCrop != null) != dialogUp) {   // (the Explorer/Properties handle was drawn over a dialog's card)
            dialogUp = dialogCrop != null;
            updateSplitHandle(activity);
        }
        int[] colorLayers = null;
        if (dialogCrop == null || settingsWaiting || settingsShown) CloseBackdrop.hideIfShown();
        if (dialogRegion) {
            dialogRegion = false;
            // Replacing the same dialog's regions needs no intermediate blank frame.
            if (dialogCrop == null || settingsWaiting) view.setRegions(null);
            view.setRegionCornerRadius(0);
            view.setDim(255);
            if (dialogCrop == null || settingsWaiting) DialogTaps.hide();
        }
        if (settingsWaiting || panelWindow != null || dialogCrop != null || crop == null || scriptShown)
            TurnCover.hidden();   // (not the 3D view)
        dialogSource = null;
        int[] fieldSource = null, fieldChild = null;
        Rect fieldRoom = null;
        FieldAnchor field = editingField;
        if (settingsWaiting) {
            dialogRegion = true;
            view.setRegions(null);
            settingsRoom(activity, view, view.getAvailableRect());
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
            int under = belowStrip(view, area.top + strip) + robloxBar(activity);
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
            boolean followsField = field != null && (field.tab.equals(chromeTab)
                    || (pairTab(field.tab) && pairTab(chromeTab) && combinedShown(activity)));
            int cut = followsField ? 0 : Math.max(0, area.top + strip + h - imeVisibleBottom(activity, view));
            cut = Math.min(cut, Math.max(0, h - dp(activity, 48)));
            int visSrcH = Math.round((h - cut) / k);
            int maxShift = Math.round(cut / k);
            // Only chat-style panels (Assistant, Comments) keep their input box at the bottom; search/filter
            // panels (Toolbox, Asset Manager, Plugins, Explorer, Properties, Output) stay anchored at the top
            // unless Qt reports a specific focused field below the visible band above the keyboard.
            boolean bottomInput = "assistant".equals(chromeTab) || "comments".equals(chromeTab);
            int srcY = bottomInput ? panelWindow[1] + maxShift : panelWindow[1];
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
                    } else if ("properties".equals(chromeTab)) {
                        srcY = Math.max(panelWindow[1], Math.min(panelWindow[1] + maxShift, combinedBottom[1]));
                    }
                } else if (fr != null && fr.length == 4 && fr[3] > 0 && fr[3] < visSrcH
                        && fr[1] >= panelWindow[1] - 8 && fr[1] + fr[3] <= panelWindow[1] + panelWindow[3] + 8) {
                    // Single-panel tab: keep the focused field in sight above the keyboard without pushing
                    // top-anchored panels off-screen.
                    int pad = Math.min(24, visSrcH / 6);
                    if (fr[1] + fr[3] + pad > srcY + visSrcH)
                        srcY = Math.max(panelWindow[1], Math.min(panelWindow[1] + maxShift, fr[1] + fr[3] + pad - visSrcH));
                    else if (fr[1] < srcY)
                        srcY = Math.max(panelWindow[1], fr[1] - pad);
                }
            }
            Rect panelDst = new Rect(area.left, area.top + strip, area.left + w, area.top + strip + h - cut);
            view.setCrop(panelWindow[0], srcY, panelWindow[2], visSrcH, panelDst);
            if (followsField) {
                fieldSource = panelWindow;
                fieldRoom = panelDst;
                if (!pinnedEdit && pairTab(field.tab) && combinedShown(activity))
                    fieldChild = "explorer".equals(field.tab) ? combinedTop : combinedBottom;
            }
        } else if (editor != null && dialogCrop == null && !playReady) {
            // The script editor, whole and as wide as the screen (text is never trimmed off the sides like the
            // 3D view's edges); what is left below it stays empty.
            // Below the tab strip, which lies over the top of the picture.
            Rect area = new Rect(view.getAvailableRect());
            area.bottom += toolsBand(activity);
            int strip = tabStrip != null ? dp(activity, STRIP_DP) : 0;
            strip = Math.max(0, belowStrip(view, area.top + strip) - area.top);
            float k = area.width() / (float) editor[2];
            int room = area.height() - strip;
            // A little shorter than the room (the script window a few pixels off its shape after the ribbon folded
            // or opened, or Studio's screen too short for it): as tall as the room, a sliver of its right edge cut,
            // instead of a black band under it. (A big difference is a resize under way: drawn as it is.)
            if (editor[3] * k < room && room / (float) editor[3] <= k * 1.08f)
                k = room / (float) editor[3];
            int h = Math.min(room, Math.round(editor[3] * k));
            int srcH = Math.round(h / k);
            int srcW = Math.min(editor[2], Math.round(area.width() / k));
            view.setCrop(editor[0], editor[1], srcW, srcH,
                    new Rect(area.left, area.top + strip, area.right, area.top + strip + h));
            // What of it is in sight (above the keyboard when it is up): the editor's popups are kept in it.
            int seen = Math.min(area.top + strip + h, imeVisibleBottom(activity, view)) - (area.top + strip);
            int seenH = Math.max(60, Math.min(srcH, Math.round(seen / k)));
            sendPopupFit(editor[0] + " " + editor[1] + " " + srcW + " " + seenH);
        } else if (dialogCrop != null && dialogCrop[2] > 0 && dialogCrop[3] > 0) {
            // Studio's own dialog, drawn over the place it belongs to instead of on
            // black bars. DialogTaps maps input through the same destination rectangle.
            Rect area = view.getAvailableRect();
            boolean fullWidth = !settingsShown && wideTablet(activity) && view.getWidth() > area.width();
            if (fullWidth) {
                // On tablets, floating modal dialogs hide the side panes; center them across the full view
                // width instead of inside the left-shifted 3D viewport inset.
                area = new Rect(0, area.top, view.getWidth(), area.bottom);
            }
            // Below the document tabs (and overlaid ribbon in Play Client) when they are up: a large dialog's title
            // and search field were under them.
            Rect room = new Rect(area);
            if (tabStrip != null)
                room.top = Math.max(room.top, belowStrip(view, area.top + dp(activity, STRIP_DP)));
            else if (ribbonShown() && lastToolsInset <= 0)
                room.top += dp(activity, TOOLS_DP);
            if (settingsShown) room = settingsRoom(activity, view, area);
            // The whole window, as Wine draws it: its title bar is Wine's own, made dark and flat in Studio's colours
            // with the caption in Builder Sans (studiomenu.dll "frame", sent by fill.py), not Windows 95's.
            // Studio Settings is a tab of its own instead (its tab in the strip, its x the Close button): no title bar,
            // no card, as wide as the screen from under the tabs, like Explorer and Properties.
            boolean tab = settingsShown;
            int[] inner = tab ? dialogInner(dialogInfo) : null;
            int[] src = inner != null ? inner : dialogClient(dialogInfo, dialogCrop);
            boolean prompt = !tab && src[2] <= 420 && src[3] <= 180;
            if (prompt && !fullWidth) {
                // Center across the editor, including the docked panes, without moving the viewport.
                // (A tablet's room already spans them: adding one pane again put the prompt off centre.)
                room.left -= view.getExtraLeftInset();
                room.right += view.getExtraRightInset();
            }
            if (tab && "assistant".equals(settingsKind))
                src = AssistantSettingsNavigation.show(activity, root, view, src, room);
            int m = tab ? 0 : dp(activity, 12);
            // The place behind it, as bright as ever (the user asked for no dimming, 2026-11-14): the view as last
            // shown, or (a dialog as the place opens, Auto Recovery) where fill.py finds the 3D view. Black only
            // when there is neither.
            int[] back = tab || settingsOver ? null : lastViewportCrop != null && opening == null ? lastViewportCrop : behind;
            // Not when the dialog itself lies over most of that view on the X screen (Studio Settings, made the
            // phone's shape): the backdrop was the same dialog again, larger and offset, around the card.
            if (back != null && overlap(src, back) > 0.1f * back[2] * back[3]) back = null;
            // Lying over a corner or edge of it (Auto Recovery as the place opens), the dialog itself was in that backdrop:
            // the small original showed in the bottom left beside the large copy (POCO, 2026-11-21). The largest part of
            // the view clear of it instead.
            if (back != null && overlap(src, back) > 0) back = clearOf(back, src);
            int[] place = back != null && back[2] > 64 && back[3] > 64 ? fillCrop(back, area.width(), area.height()) : null;
            // Fit the card without changing the editor's zoom. The same destination maps its taps below.
            float k = Math.min((room.width() - 2f * m) / src[2], (room.height() - 2f * m) / src[3]);
            // Match Studio's floating dialogs to the app's own top tabs, on phones and tablets alike. A Luau-drawn
            // prompt uses ~15 X pixels for its labels; a teaching tip has Studio's 12, whatever its height (the Animation
            // Editor's first two came out 3.6 and 1.7 times, one after the other); a Qt dialog rescaled by fill.py is at
            // the font size it recorded. Fitting the room instead made tablet cards much larger than the surrounding UI.
            if (!tab && teachingTip(dialogInfo)) k = Math.min(k, tabTextPx(activity) / 12f);
            else if (!tab) {
                int font = dialogFontPx(dialogInfo);
                k = Math.min(k, tabTextPx(activity) / (font > 0 ? font : 15f));
            }
            // A small window as a tab (About) at the scale of the others, not zoomed until it fills the width.
            boolean color = tab && "Color".equals(settingsKind);
            int tabWidth = tab && !color ? tabRoomWidth(dialogInfo) : 0;
            if (tabWidth > 0) k = Math.min(k, room.width() / (float) tabWidth);
            int w = Math.round(src[2] * k), h = Math.round(src[3] * k);
            Rect dst = new Rect(room.left + (room.width() - w) / 2, tab ? room.top : room.top + (room.height() - h) / 2, 0, 0);
            dst.right = dst.left + w;
            dst.bottom = dst.top + h;
            if (place != null) {
                view.setCrop(place[0], place[1], place[2], place[3], area);
                view.setDim(255);
            } else if (tab) {
                // Extend the tab dialog's own background color (dark or light) across the tab room so any height
                // slack below a screen-capped Luau dialog blends cleanly instead of showing a dark bar.
                view.setClearColor(NAV & 0xffffff);
                view.setCrop(src[0] + 2, src[1] + 2, 1, 1, room);
            } else {
                view.setClearColor(NAV & 0xffffff);
                view.setCrop(src[0], src[1], 1, 1, new Rect(0, 0, 1, 1));
            }
            int[] regions = null;
            if (color) try {
                regions = ColorTab.regions(dialogJson(dialogInfo), src, room);
                // Extend Qt's own blank margin behind the controls, including in light mode.
                if (regions != null) view.setCrop(src[0] + 2, src[1] + 2, 1, 1, room);
            } catch (org.json.JSONException ignored) { }
            int[] upload = null;
            if (tab && "Upload".equals(settingsKind) && !Runtime.isTablet(activity) && inner != null)
                upload = UploadTab.layout(src, room, dp(activity, 6));
            else UploadTab.clear();
            int[] layers = upload != null ? upload : regions != null ? regions : new int[] {src[0], src[1], src[2], src[3], dst.left, dst.top, w, h};
            // (Every card sets its own regions: a Discard prompt over the Upload tab kept the Upload's, and showed
            // only as a small piece of that stale picture, POCO 2026-12-14.)
            if (color) colorLayers = layers;
            else view.setRegions(layers);
            if (regions == null && upload == null) {
                dialogSource = src;
                if (field != null && "dialog".equals(field.tab)) {
                    fieldSource = src;
                    fieldRoom = dst;
                }
            }
            view.setRegionCornerRadius(tab ? 0 : dp(activity, DIALOG_RADIUS_DP));   // a card, its corners rounded
            view.setInputMap(src[0], src[1], src[2], src[3], dst);
            // The frame kept from before a close request is for its prompt: behind any other dialog it is stale.
            if (prompt) CloseBackdrop.show(view, dst, dp(activity, DIALOG_RADIUS_DP));
            else CloseBackdrop.hideIfShown();
            dialogRegion = true;
            DialogTaps.show(regions, tab);
        } else if (crop != null) {
            Rect area = view.getAvailableRect();
            Rect viewArea = area;
            if (outputDockedView(activity)) {
                int outH = outputDockHeight(activity, area);
                viewArea = new Rect(area.left, area.top, area.right, Math.max(area.top + dp(activity, 80), area.bottom - outH));
            }
            int[] src = fillCrop(crop, viewArea.width(), viewArea.height(), edit());
            Rect dst = viewArea;
            // Keep the phone's entire edit area covered by the live crop while the simulator
            // catches up. Preserve the tablet ribbon's width-locked transition.
            if (edit() && Runtime.isTablet(activity) && !wideTablet(activity) && !outputDragging && android.os.SystemClock.uptimeMillis() > outputResizedUntil
                    && crop[2] > 64 && crop[3] > 64 && viewArea.width() > 0 && viewArea.height() > 0) {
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
            TurnCover.shows(viewArea, dst, crop);
        } else {
            view.setCrop(0, 0, 0, 0, new Rect());
        }
        applyPaneRegion(activity, view, colorLayers);
        if (field != null && !dialogRegion) {
            if (paneRegion && inPane(activity, field.tab)) {
                fieldSource = paneSrc;
                fieldRoom = paneDst;
                if (paneCombinedMade && pairTab(field.tab))
                    fieldChild = "explorer".equals(field.tab) ? paneTopRect : paneBottomRect;
            } else if (leftPaneRegion && inLeftPane(activity, field.tab)) {
                fieldSource = leftPaneSrc;
                fieldRoom = leftPaneDst;
            }
        }
        liftField(activity, view, root, fieldSource, fieldRoom, fieldChild);
        paneUnderTab(activity);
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
            // A Terrain Editor brush (the plugin's "terrain": true) takes whole-viewport one-finger drags as Box Select
            // does (the stroke), and two fingers turn and zoom the camera.
            terrainBrush = input != null && !playReady
                    && (input.contains("\"terrain\":true") || input.contains("\"terrain\": true"));
            boolean boxSelect = "box".equals(chromeTool) || terrainBrush;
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
            else if (caption != null && !caption.isEmpty() && !home && uiReady)
                placeName = caption;   // Studio's own name for the open place (renamed by Publish As)
            if (home)
                placeLeft = true;
            else if (uiReady && caption != null && !caption.isEmpty()) {
                if (lastPlaceCaption != null && (placeLeft || !caption.equals(lastPlaceCaption))) {
                    outputWanted = null;   // the band and the tabs' panels placed again (syncOutputDock, syncToolWindow)
                    toolShown = null;
                    toolLive = null;
                    toolRects.clear();
                    toolRechecked.clear();
                }
                lastPlaceCaption = caption;
                placeLeft = false;
            }
            // The bars follow the editor/play state (play swaps undo/redo for Client/Server and Stop).
            updateChrome(activity);
        }
        // Studio's own UI only for a dialog someone has to answer; otherwise the cover until a place's view
        // is up. Studio's start page is never shown: while a place is opening it is covered too, otherwise
        // (a place was closed, opening failed) the place picker takes its place.
        // Studio reopening the place by itself (the Team Create session after Publish): the same cover as an open
        // from the place picker, not the picker. It left for the picker after 5 s on the start page, and opening the
        // place from there restarted Studio (2026-11-29).
        if (reopening && home && opening == null && placeName != null && !signingIn)
            opening = placeName;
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
            openingCrop = null;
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
            if (crop != null && !java.util.Arrays.equals(crop, openingCrop)) {
                openingCrop = crop.clone();
                openingCropSince = now;
            }
            long left = Math.max(OPENING_SETTLE - (now - openingReadySince),
                    Math.min(OPENING_STILL - (now - openingCropSince), OPENING_STILL_MAX - (now - openingReadySince)));
            if (crop != null && !hasAreaShape(activity, crop))
                left = Math.max(left, OPENING_SHAPE_MAX - (now - openingReadySince));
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
        if (stopped && !PlacesActivity.active && !RuntimeService.desktopPending()) {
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
        if (dialog && dialogReading && opening != null) {
            // Still classifying whether this window is a floating dock or a real dialog: keep the opening
            // cover up instead of flashing the half-loaded place and then dropping the cover back down.
            showCover(activity, true);
        } else if (dialog && uiReady && !home && behind != null && opening != null && !pluginsHold) {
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
                        && !PlacesActivity.active && !RuntimeService.desktopPending()) {   // (closing to come back)
                    opening = null;
                    openingSince = 0;
                    activity.startActivity(new Intent(activity, PlacesActivity.class));
                }
            }, 5200);
        }
    }

    /** The view's rectangle has the shape of the area the app shows it in (within a tenth). */
    private static boolean hasAreaShape(MainActivity activity, int[] crop) {
        LorieView view = activity.getLorieView();
        Rect area = view == null ? null : view.getAvailableRect();
        if (area == null || area.width() <= 0 || area.height() <= 0) return true;
        int h = outputDockedView(activity)
                ? Math.max(dp(activity, 80), area.height() - outputDockHeight(activity, area)) : area.height();
        float ratio = (float) crop[2] * h / ((float) crop[3] * area.width());
        return ratio > 0.9f && ratio < 1.1f;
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
        if (x < 0) {
            w += x;
            x = 0;
        }
        if (y < 0) {
            h += y;
            y = 0;
        }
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
        boolean hasAnyRow = false, flagsRow = false;
        Runnable fastFlags = () -> activity.startActivity(new Intent(activity, player.studiodroid.settings.FastFlagsActivity.class)
                .putExtra(player.studiodroid.settings.FastFlagsActivity.EXTRA_FROM_STUDIO, true));
        Runnable communityAddons = () -> togglePanelTab(activity, "addons");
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
                        pick -> {
                            StudioTheme.choose(activity, choices[pick]);
                            rethemeChrome(false);
                        });
                hasAnyRow = true;
            } else if (!item.isEmpty()) {
                if (offline && isCloudOnlyFileItem(item))
                    continue;
                if (pendingSep) { menu.separator(); pendingSep = false; }
                if (!pendingCaption.isEmpty()) { menu.caption(pendingCaption); pendingCaption = ""; }
                String directAction = directFileMenuRequest(item);
                menu.item(item, null, directAction != null
                        ? () -> dispatchRequest(activity, directAction)
                        : () -> sendCommand(activity, "fileitem:" + item));
                hasAnyRow = true;
                // The app's own rows, beside Studio's Beta Features.
                if ("Beta Features".equals(item)) {
                    menu.item("Fast Flags", null, fastFlags);
                    menu.item("Community Add-ons", null, communityAddons);
                    flagsRow = true;
                }
            }
        }
        if (!flagsRow)
            menu.separator().item("Fast Flags", null, fastFlags).item("Community Add-ons", null, communityAddons);
        sendCommand(activity, "fileitem:open");   // (closes the Insert or Color menu if one is up)
        menu.show(anchor);
    }

    /** File menu entries handled directly on Android without waiting for the Luau plugin's /plugincmd poll. */
    private static String directFileMenuRequest(String item) {
        switch (item) {
            case "Save": // Only local places have this label. Cloud saves have their own commands.
                return "savelocal";
            case "Exit":
            case "Close Place":
                return "closeplace";
            case "Desktop mode":
                return "desktop";
            case "New":
                return "newplace";
            case "Open from File":
                return "openfile";
            case "Open from Roblox":
                return "places";
            case "Recent":
                return "recentplaces";
            case "Import":
                return "import";
            case "Import Model or Script":
                return "importmodel";
            case "Import into Script":
                return "importscript";
            case "Open Auto Saves":
                return "autosaves";
            default:
                return null;
        }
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

    /** Part, Insert Object, Material or Color (ViewportMenus), under ANCHOR if it has a button: the app's own menu, or
     *  the touch plugin's in the 3D view when the app cannot tell what is in it. */
    public static void openMenu(MainActivity activity, String command, View anchor) {
        // (Color with nothing selected: the plugin says so.)
        boolean nothing = "act:color".equals(command) && !inputHasSel && (playReady || selName == null);
        if (nothing || !ViewportMenus.open(activity, chromeRoot(activity), command, anchor)) sendCommand(activity, command);
    }

    static boolean darkTheme() {
        return !Boolean.FALSE.equals(themeDark);
    }

    public static void sendCommand(Context activity, String command) {
        String action = command != null && command.startsWith("play:") ? "play" : command;
        boolean trace = activity instanceof MainActivity && ("play".equals(action) || "stop".equals(action)
                || "pause".equals(action) || "resume".equals(action) || "server".equals(action) || "client".equals(action));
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
            if (trace) handler.post(() -> tracePlay((MainActivity) activity, action + "-write-failed"));
            return;
        }
        if (trace) ((MainActivity) activity).runOnUiThread(() -> {
            MainActivity main = (MainActivity) activity;
            tracePlay(main, action + "-sent");
            if (!"play".equals(action) && !"stop".equals(action)) return;
            int probe = ++playProbe;
            for (int ms : new int[] {1000, 5000, 15000}) {
                handler.postDelayed(() -> {
                    if (probe == playProbe) tracePlay(main, action + "+" + ms + "ms");
                }, ms);
            }
        });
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
        if (!enabled || signingIn) {
            ViewportCapture.detach(activity);
            removeChrome();
            setLorieMargins(activity, 0, 0);
            return;
        }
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
            CommandBar.attach(activity, frame);
            CommandBar.setLayoutCallback(() -> {
                updateCommandBarPosition(activity);
                applyToolsInset(activity);
                refreshChrome(activity);
                syncVoiceButton(activity);
            });
            ViewportCapture.setCallbacks(() -> refreshChrome(activity), () -> updateRecordCell(activity));
        }
        fitBottomBars(activity);
        refreshChrome(activity);
        // The picture ends above the bottom stack: the tabs, and the tools above them while shown. Not
        // tied to the tab: a margin that changed with every tab switch resized Studio's whole screen.
        boolean edit = !playReady && !playStarting;
        boolean bars = edit || playTabs();
        chromeBottom.setVisibility(bars ? View.VISIBLE : View.GONE);
        updateCommandBarPosition(activity);
        // The tools' room is reserved inside the picture's view (an inset), not below it: hidden over Explorer,
        // Properties or a script, that picture is drawn over the room (toolsBand), the area stays the same.
        setLorieMargins(activity, dp(activity, TOP_DP + nameDp()), 0);
        applyToolsInset(activity);
    }

    private static void updateCommandBarPosition(MainActivity activity) {
        if (activity == null) return;
        boolean bars = (!playReady && !playStarting) || playTabs();
        boolean visible = enabled && !signingIn && !atHome && !dialogUp && bars;
        int bottomTools = bars && toolsInBottom(activity) ? dp(activity, TOOLS_DP) : 0;
        CommandBar.updatePosition(activity, bottomTools, activity.getImeHeight(), railW(activity), visible);
    }

    /** The phone is on its side: height is what there is least of. */
    private static boolean wideBars(Context ctx) {
        return ctx.getResources().getConfiguration().orientation == android.content.res.Configuration.ORIENTATION_LANDSCAPE;
    }

    /** Landscape on a tablet (smallest width >= 600 dp): the tablet layout (left Toolbox pane, room-shaped tab windows,
     *  the side pane's density-based sizes). Phones turned on their side keep the phone layout. */
    private static boolean wideTablet(Context ctx) {
        return wideBars(ctx) && Runtime.isTablet(ctx);
    }

    /** Upright the tools' row lies above the panel buttons; on its side they share one row, leaving the view that much. */
    private static void fitBottomBars(MainActivity activity) {
        // (The tools' row is the only bottom bar now, the same upright and on its side: nothing to refit.)
    }

    /** A device about to be laid out turned, its 3D view on screen: that picture kept, to cover the view until Studio
     *  has drawn it again (TurnCover). */
    private static void keepForTurn(boolean toWide) {
        MainActivity activity = themeActivity;
        if (activity == null || activity.isDestroyed() || !enabled || signingIn) return;
        LorieView view = activity.getLorieView();
        // (Still laid out the old way: its own shape says which that was, also before the first turn.)
        if (view == null || view.getWidth() > view.getHeight() == toWide) return;
        FieldAnchor field = editingField;
        if (field != null && !pinnedEdit && openPanels.contains(field.tab) && !dialogUp
                && (pairTab(field.tab) || "toolbox".equals(field.tab) || "assets".equals(field.tab))) {
            pinnedEdit = true;
            chromeTab = field.tab;
            paneWanted = leftPaneWanted = null;
            toolWanted = "editing";
            toolCrop = field.panel;
            syncCombinedFlag();
            sendCommand(activity, "tab:" + chromeTab);
        }
        if (field == null && edit() && !playStarting && uiReady && opening == null && !dialogUp && !scriptOpen && "view".equals(chromeTab))
            TurnCover.keep(view, handler);
    }

    /** The device turned: the bars laid out for it (the activity handles the change itself, so it is not recreated). */
    private static void rotated() {
        StudioIdle.touched();   // rotating counts as user activity so Studio doesn't stay paced during relayout
        MainActivity activity = themeActivity;
        if (activity == null || activity.isDestroyed() || !enabled || signingIn) return;
        showRibbonTabs(activity);   // (the width can cross 600 dp with wideBars unchanged: a tablet, a split screen)
        boolean wide = wideBars(activity);
        if (lastWideBars != null && lastWideBars == wide) return;
        lastWideBars = wide;
        // Studio takes a second or so to reshape and repaint: a still of the 3D view covers it meanwhile, and the
        // bottom band keeps its mark (the X screen still shows the panel that was at that place).
        dockLoader.notBefore = android.os.SystemClock.uptimeMillis() + 1100;
        TurnCover.start(activity.getLorieView(), handler);
        // Cancel queued resizes before the strip reports its new dimensions.
        toolWanted = "rotating";
        paneWanted = leftPaneWanted = outputWanted = null;
        // A rail may have resized or hidden the old dock window since the last portrait frame.
        if (!Runtime.isTablet(activity)) outputSrc = null;
        combinedH = 0;
        toolRects.clear();
        toolRechecked.clear();
        paneRechecked.clear();
        updateChrome(activity);
        updateTabStrip(activity);
        applyPaneInset(activity);
        applyCrop(activity);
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
        int bottomInset = (bars && toolsInBottom(activity) ? dp(activity, TOOLS_DP) : 0)
                + (bars ? CommandBar.heightPx(activity) : 0);
        int ribbonH = ribbonShown() ? dp(activity, TOOLS_DP) : 0;
        // In Play Client, unfolding Home/Plugins also shows the document tab strip right below the ribbon; include
        // both in the top inset so the simulated-phone viewport readjusts cleanly below them (never covering Roblox's top bar).
        // (Under the rails there is no strip: its height left over the game was a black band.)
        int toolsInset = ribbonH + (clientTest && ribbonShown() && playTabs() && !railsShown(activity) ? dp(activity, STRIP_DP) : 0);
        if (bottomInset != lastBottomInset) {
            lastBottomInset = bottomInset;
            activity.getLorieView().setExtraBottomInset(bottomInset);
            if (toolsInset == lastToolsInset) {
                applyPaneInset(activity);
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
            applyPaneInset(activity);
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
        updateRails(activity);   // (the right rail lists what the strip would)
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
        boolean show = frame != null && enabled && !signingIn && (tabs.length() > 0 || !openPanels.isEmpty() || settings)
                && (!testing || playTabs()) && !railsShown(activity);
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
        settleTabTapped(tabs);
        String key = scriptTabsText + "|" + placeName + "|" + themeDark + "|" + openPanels + "|" + chromeTab + "|" + tabTapped
                + "|" + settings + "|" + settingsInFront + "|" + settingsKind + "|" + combinedShown(activity)
                + "|" + outputDocked(activity) + "|" + paneOn(activity) + paneOpen(activity) + "|" + leftPaneOn(activity)
                + "|" + testing;
        if (tabStrip != null && tabStrip.getParent() == frame && key.equals(tabStripKey))
            return;
        boolean created = tabStrip == null;
        if (tabStrip == null || tabStrip.getParent() != frame) {
            if (tabStrip != null && tabStrip.getParent() instanceof ViewGroup)
                ((ViewGroup) tabStrip.getParent()).removeView(tabStrip);
            tabStrip = new android.widget.HorizontalScrollView(activity);
            tabStrip.setHorizontalScrollBarEnabled(false);
            tabStrip.setHorizontalFadingEdgeEnabled(true);
            tabStrip.setFadingEdgeLength(dp(activity, 20));
            tabStrip.setFillViewport(true);
            LinearLayout row = new LinearLayout(activity);
            row.setOrientation(LinearLayout.HORIZONTAL);
            tabStrip.addView(row, new FrameLayout.LayoutParams(-2, -1));
            FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(-1, dp(activity, STRIP_DP), Gravity.TOP);
            lp.topMargin = pictureTop(activity);
            lp.leftMargin = activity.getLorieView() != null ? activity.getLorieView().getExtraLeftInset() : 0;
            lp.rightMargin = activity.getLorieView() != null ? activity.getLorieView().getExtraRightInset() : 0;
            frame.addView(tabStrip, lp);
            tabStrip.setElevation(dp(activity, 2));
            // A panel or script is placed under the strip where it is laid out (belowStrip): moved (the ribbon opened
            // or folded), the picture follows once the strip has its new place.
            tabStrip.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> {
                if (t != ot || b != ob) {
                    if (scriptOpen) {   // the script window is made the new room's size: its new rectangle soon
                        editorFastUntil = android.os.SystemClock.uptimeMillis() + 3000;
                        if (editorWatch != null) {
                            handler.removeCallbacks(editorWatch);
                            handler.postDelayed(editorWatch, 250);
                        }
                    }
                    applyCrop(activity);
                    // Posted out of onLayout: mutating paneView's children/LayoutParams mid-layout drops its
                    // requestLayout() pass, leaving the side pane's tab strip unmeasured (a black bar).
                    handler.post(() -> {
                        paneViewKey = null;   // (the side pane's tabs lie level with the strip: placed again with it)
                        leftPaneViewKey = null;
                        updatePane(activity);
                        updateLeftPane(activity);
                    });
                }
            });
        }
        tabStripKey = key;
        tabStrip.setBackgroundColor(C_TABBAR);
        LinearLayout strip = (LinearLayout) tabStrip.getChildAt(0);
        strip.removeAllViews();
        strip.setPadding(dp(activity, 3), 0, dp(activity, 3), 0);
        // Documents left (the place, scripts, Settings), each a pill and the place with Output docked under it one
        // pill; Studio's panels right, as toggles (lit while open, filled while in front), Explorer and Properties
        // one pill while they are combined. (User's pick, 2026-11-26: a mix of the mockup's "pill groups" and
        // "documents left, panels as toggles".)
        LinearLayout row = new LinearLayout(activity);   // the documents
        row.setTag("docrow");
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        strip.addView(row, new LinearLayout.LayoutParams(-2, -1));
        strip.addView(new View(activity), new LinearLayout.LayoutParams(0, 1, 1f));
        LinearLayout toggles = new LinearLayout(activity);
        toggles.setOrientation(LinearLayout.HORIZONTAL);
        toggles.setGravity(Gravity.CENTER_VERTICAL);
        strip.addView(toggles, new LinearLayout.LayoutParams(-2, -1));
        boolean scriptShown = false;
        for (int i = 0; i < tabs.length(); i++)
            scriptShown |= tabs.optJSONObject(i) != null && tabs.optJSONObject(i).optBoolean("active");
        if (tabTapped != null) scriptShown = !tabTapped.isEmpty();
        final boolean fromScript = scriptShown;
        // Studio Settings is a tab like the others (studiomenu.dll made it modeless): another tab tapped puts it behind
        // (leaveSettings), its own tab brings it back.
        boolean onDocument = !isPanelTab(chromeTab) && !settingsInFront;
        boolean placeActive = onDocument && !scriptShown;
        boolean outputInGroup = outputInDock(activity) && !inPane(activity, "output");
        // The Animation Editor, Accessory Fitting Tool, and (in portrait) Terrain Editor in the band under the place.
        java.util.List<String> dockOnlyOpen = new java.util.ArrayList<>();
        for (String panel : dockPanels(activity)) if (dockPanelNow(activity, panel)) dockOnlyOpen.add(panel);
        boolean dockGroup = outputInGroup || !dockOnlyOpen.isEmpty();
        // Two or more in the band: their tabs are the band's own row, not repeated up here (room for the rest).
        boolean bandRow = dockPanels(activity).size() > 1;
        View.OnClickListener openPlace = v -> {
            leaveSettings(activity);
            if (!onDocument || !"view".equals(chromeTab)) selectTab(activity, "view");
            if (!testing && (fromScript || scriptOpen) && (editorCrop != null || editorPending)) {
                sendCommand(activity, editorCrop == null ? "viewtab -1 -1" : "viewtab " + editorCrop[0] + " " + editorCrop[1]);
                tapTab(activity, "");
                showDocumentNow(activity, false);
            }
        };
        // The place (and Output docked under it: shown together, one pill).
        LinearLayout placePill = tabPill(activity, placeActive);
        placePill.setTag(dockGroup ? "group:viewout" : "doctab:place");
        View placeTab = pillTab(activity, documentTab(activity, placeName != null ? placeName : "Place",
                "InsertableObjects/Dark/Standard/Place", placeActive, openPlace, null), placeActive);
        if (dockGroup) placeTab.setTag("doctab:place");
        placePill.addView(placeTab);
        if (outputInGroup && !bandRow) {
            if (wideTablet(activity)) {
                View sep = new View(activity);
                sep.setBackgroundColor(!Boolean.FALSE.equals(themeDark) ? 0x38ffffff : 0x24000000);
                LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(dp(activity, 1), -1);
                slp.setMargins(dp(activity, 2), dp(activity, 5), dp(activity, 2), dp(activity, 5));
                placePill.addView(sep, slp);
            }
            View out = tabKey("doctab:panel:output", pillTab(activity, documentTab(activity, panelTitle("output"), "@output",
                    false, openPlace, v -> closePanelTab(activity, "output")), false));
            placePill.addView(out);
            draggableTab(activity, placePill, out);   // (pulled out of the pill or down: Output on its own again)
        }
        for (String panel : bandRow ? java.util.Collections.<String>emptyList() : dockOnlyOpen) {
            // Tapped: the place, this one in the band; its x closes it (Studio's action pressed off, not the
            // panel's own close button inside the picture).
            placePill.addView(tabKey("doctab:panel:" + panel, pillTab(activity, documentTab(activity, dockTitle(panel),
                    "@" + panel, false, v -> {
                        dockFront = panel;
                        openPlace.onClick(v);
                        dockChanged(activity);
                    }, v -> closePanelTab(activity, panel)), false)));
        }
        row.addView(placePill);
        if (settings) {
            LinearLayout pill = tabPill(activity, settingsInFront);
            pill.setTag("doctab:settings");
            pill.addView(pillTab(activity, documentTab(activity,
                    "assistant".equals(settingsKind) ? "Assistant Settings"
                            : settingsKind == null || "studio".equals(settingsKind) ? "Studio Settings" : settingsKind,
                    "assistant".equals(settingsKind) ? "@assistant" : "Upload".equals(settingsKind) ? "@upload" : "@settings", settingsInFront,
                    v -> frontSettings(activity), v -> closeSettings(activity)), settingsInFront));
            row.addView(pill);
        }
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
            boolean front = active && onDocument;
            LinearLayout pill = tabPill(activity, front);
            pill.setTag("doctab:script:" + id);
            // (The close button on the one in front only: the others stay small, so more of them fit.)
            pill.addView(pillTab(activity, documentTab(activity, t.optString("name"), "InsertableObjects/Dark/Standard/" + t.optString("class"),
                    front, v -> {
                        leaveSettings(activity);
                        if (!onDocument) selectTab(activity, "view");
                        // Always sent: whether it is the one in front was decided when the strip was drawn, and with
                        // quick taps that was stale (a tap on the other script was dropped as "already in front").
                        sendCommand(activity, "scripttab " + id);
                        tapTab(activity, id);
                        if (editorCrop != null)
                            showDocumentNow(activity, true);   // the script window, which switches its own tab
                    },
                    front ? v -> sendCommand(activity, "closetab " + id) : null), front));
            row.addView(pill);
        }
        // The documents' order as the user dragged it (a held pill moves along the row).
        java.util.List<View> pills = new java.util.ArrayList<>();
        for (int i = 0; i < row.getChildCount(); i++) pills.add(row.getChildAt(i));
        pills.sort(java.util.Comparator.comparingInt(v -> {
            int at = tabOrder.indexOf(String.valueOf(v.getTag()));
            return at < 0 ? Integer.MAX_VALUE : at;
        }));
        row.removeAllViews();
        for (View pill : pills) {
            row.addView(pill);
            if (String.valueOf(pill.getTag()).startsWith("doctab:script:")) draggableTab(activity, row, pill);
        }
        // Studio's panels: on tablets, open panels in the main strip render as normal document tabs alongside the
        // place/scripts (plenty of horizontal room, and closed panels are already in the top ribbon). On phones,
        // Explorer, Properties and Output stay as compact icon toggles on the right.
        boolean tabletTabs = wideTablet(activity);
        java.util.List<String> panels = new java.util.ArrayList<>(java.util.Arrays.asList("explorer", "properties", "output"));
        for (String panel : openPanels) if (!panels.contains(panel) && !dockPanelNow(activity, panel)) panels.add(panel);
        boolean groupedPair = combinedShown(activity);
        LinearLayout pairPill = null;
        for (String panel : panels) {
            if (inPane(activity, panel) || inLeftPane(activity, panel) || ("output".equals(panel) && outputInGroup)) continue;
            if (testing && disabledInPlay(panel)) continue;
            // Closed panels keep their toggle on phones (Edit and Play alike: in a test it was dropped, and a closed
            // Output had no way back up there); tablets reopen them from the ribbon instead.
            if (tabletTabs && !openPanels.contains(panel)) continue;
            boolean open = openPanels.contains(panel);
            boolean inGroup = groupedPair && pairTab(panel) && open;
            boolean front = open && !settingsInFront && (panel.equals(chromeTab) || (inGroup && pairTab(chromeTab)));
            if (tabletTabs) {
                LinearLayout pill = tabPill(activity, front);
                pill.setTag("doctab:panel:" + panel);
                View tab = pillTab(activity, documentTab(activity, panelTitle(panel), "@" + panel, front, v -> {
                    leaveSettings(activity);
                    if (!panel.equals(chromeTab)) selectTab(activity, panel);
                }, v -> closePanelTab(activity, panel)), front);
                pill.addView(tab);
                row.addView(pill);
                draggableTab(activity, row, pill);
                continue;
            }
            View toggle = tabKey("doctab:panel:" + panel, panelToggle(activity, panel, open, front, v -> {
                leaveSettings(activity);
                if (!openPanels.contains(panel)) onPanelButton(activity, panel);    // closed: opened, in front
                else if (!panel.equals(chromeTab) && !(inGroup && pairTab(chromeTab))) selectTab(activity, panel);
                else closePanelTab(activity, panel);                                // in front: closed
            }));
            LinearLayout pill;
            if (inGroup && pairPill != null) {
                pill = pairPill;
            } else {
                // (The combined pair's outline stays grey in front too, as the rails' pair: user's pick, 2026-12-12.)
                pill = tabPill(activity, front && !inGroup);
                pill.setTag(inGroup ? "group:pair" : "pill:" + panel);
                toggles.addView(pill);
                if (inGroup) pairPill = pill;
            }
            pill.addView(toggle);
            draggableTab(activity, pill, toggle);   // held: dragged down to combine, dock, or into the side pane
        }
        if (pairPill != null && pairPill.getChildCount() == 2)
            joinFills(activity, pairPill.getChildAt(0), pairPill.getChildAt(1), false);
        // The tab in front scrolled into sight: a panel, script or Settings tab opened off to the right stays visible.
        String front = settingsInFront ? "doctab:settings"
                : isPanelTab(chromeTab) ? "doctab:panel:" + chromeTab
                : (scriptShown && activeScriptId != null) ? "doctab:script:" + activeScriptId
                : "doctab:place";
        View frontTab = strip.findViewWithTag(front);
        if (frontTab != null) {
            final android.widget.HorizontalScrollView scroller = tabStrip;
            scroller.post(() -> {
                int left = 0;
                for (View at = frontTab; at != null && at != strip; at = at.getParent() instanceof View ? (View) at.getParent() : null)
                    left += at.getLeft();
                int right = left + frontTab.getWidth(), x = scroller.getScrollX(), w = scroller.getWidth();
                if (left < x) scroller.smoothScrollTo(left, 0);
                else if (right > x + w) scroller.smoothScrollTo(right - w, 0);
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
        return toolsInBottom(activity) && contentNotView() ? dp(activity, TOOLS_DP) : 0;
    }

    /** The tab in front is one of Studio's Luau panels (its lists are ScrollingFrames: StudioInput scrolls them by
     *  pixels through studiomenu.dll), not a Qt one (Properties, Output: a wheel notch is a line there). */
    public static boolean luauPanelTab() {
        String tab = chromeTab;
        return "toolbox".equals(tab) || "assets".equals(tab) || "assistant".equals(tab) || "comments".equals(tab)
                || "explorer".equals(tab) || "terrain".equals(tab) || "plugins".equals(tab);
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
                || "animation".equals(tab) || "accessory".equals(tab) || "terrain".equals(tab) || "plugins".equals(tab)
                || nativePanel(tab);
    }

    /** Drawn by the app itself, no Studio window behind them. */
    private static boolean nativePanel(String tab) {
        return "addons".equals(tab) || AGENTS.equals(tab);
    }

    /** Panels whose built-in Studio plugin blanks or unmounts its UI while a Play/Server test is running. */
    private static boolean disabledInPlay(String tab) {
        return "toolbox".equals(tab) || "terrain".equals(tab) || "animation".equals(tab)
                || "accessory".equals(tab) || "comments".equals(tab) || nativePanel(tab);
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
        if ("terrain".equals(tab)) return "Terrain Editor";
        // Plugins > Manage Plugins: the built-in PluginManagement plugin's panel. Shown floating over the 3D view at
        // Studio's desktop size, its list was clipped at the left edge, too small to read, and Back from it left the
        // place for the home screen (POCO, 2026-11-29): a tab like the Toolbox's instead.
        if ("plugins".equals(tab)) return "Plugin Management";
        if ("addons".equals(tab)) return "Community Add-ons";
        if (AGENTS.equals(tab)) return "AI";
        return "Output";
    }

    /** The name on a panel's tab. */
    private static String panelTitle(String tab) {
        if ("plugins".equals(tab)) return "Plugins";
        if ("addons".equals(tab)) return "Add-ons";
        if ("assistant".equals(tab)) return "AI";   // (Roblox's and the others' take turns in one tab)
        return panelName(tab);
    }

    public static void refreshAddonsPanel() {
        handler.post(() -> {
            if (addonsPanelView != null) addonsPanelView.refreshAll(false);
        });
    }

    private static void syncAddonsPanel(MainActivity activity) {
        FrameLayout frame = chromeRoot(activity);
        boolean show = "addons".equals(chromeTab) && !settingsFront() && edit() && !playStarting && !playReady
                && pluginPanel == null && frame != null;
        if (!show) {
            if (addonsPanelView != null) addonsPanelView.setVisibility(View.GONE);
            return;
        }
        if (addonsPanelView == null) {
            addonsPanelView = new player.studiodroid.settings.AddonsPanelView(
                    new player.studiodroid.settings.AddonsPanelView.Host() {
                        @Override public android.app.Activity getActivity() { return activity; }
                        @Override public void launchFilePicker(Intent intent, int requestCode) {
                            activity.startActivity(new Intent(activity, player.studiodroid.places.FilePickerActivity.class)
                                    .putExtra(player.studiodroid.places.FilePickerActivity.EXTRA_ACTION, "addaddon"));
                        }
                        @Override public void onOptionsChanged() {
                            sendCommand(activity, "addonopts");
                        }
                    }, true);
            addonsPanelView.setElevation(dp(activity, 5));
        }
        placeNativePanel(activity, frame, addonsPanelView);
    }

    /** VIEW over the room Studio's panels get. */
    private static void placeNativePanel(MainActivity activity, FrameLayout frame, View view) {
        placeNativePanel(activity, frame, view, panelRoom(activity));
    }

    private static void placeNativePanel(MainActivity activity, FrameLayout frame, View view, float[] room) {
        if (room == null) return;
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(Math.max(100, Math.round(room[2] - room[0])),
                Math.max(100, Math.round(room[3] - room[1])));
        lp.leftMargin = Math.round(room[0]);
        lp.topMargin = Math.round(room[1]);
        if (view.getParent() != frame) {
            if (view.getParent() instanceof ViewGroup) ((ViewGroup) view.getParent()).removeView(view);
            frame.addView(view, lp);
        } else {
            FrameLayout.LayoutParams old = (FrameLayout.LayoutParams) view.getLayoutParams();
            if (old.width != lp.width || old.height != lp.height || old.leftMargin != lp.leftMargin || old.topMargin != lp.topMargin)
                view.setLayoutParams(lp);
        }
        if (view.getVisibility() != View.VISIBLE) view.setVisibility(View.VISIBLE);
    }

    /** Roblox's Assistant in front, with the assistants' bar over it (syncRobloxBar): its height. */
    private static int robloxBar(MainActivity activity) {
        return "assistant".equals(chromeTab) && !settingsFront() && edit() && !playStarting && !playReady && pluginPanel == null
                ? dp(activity, player.studiodroid.settings.AiAssistantViews.BAR_DP) : 0;
    }

    private static void syncRobloxBar(MainActivity activity) {
        FrameLayout frame = chromeRoot(activity);
        int bar = robloxBar(activity);
        if (bar == 0 || frame == null) {
            if (robloxView != null && robloxView.getParent() instanceof ViewGroup)
                ((ViewGroup) robloxView.getParent()).removeView(robloxView);
            robloxView = null;
            return;
        }
        if (robloxView == null) {
            robloxView = player.studiodroid.settings.AiAssistantViews.robloxBar(activity, aiStudio(activity));
            robloxView.setElevation(dp(activity, 5));
        }
        float[] room = panelRoom(activity);
        if (room == null) return;
        room[1] -= bar;
        placeNativePanel(activity, frame, robloxView, room);
    }

    private static player.studiodroid.settings.AiAssistantViews.Studio aiStudio(MainActivity activity) {
        return new player.studiodroid.settings.AiAssistantViews.Studio() {
            @Override public Bitmap icon() { return studioIcon(activity, "assistant"); }

            @Override public void openRoblox() {
                player.studiodroid.settings.AiAssistantViews.robloxUsed(activity);
                openPanels.remove(AGENTS);
                dropAgentView();
                if (openPanels.contains("assistant")) selectTab(activity, "assistant");
                else onPanelButton(activity, "assistant");
            }

            @Override public void openChat(boolean list) {
                if (openPanels.contains("assistant")) closePanelTab(activity, "assistant");
                if (openPanels.contains(AGENTS)) selectTab(activity, AGENTS);
                else onPanelButton(activity, AGENTS);
                syncAgentPanel(activity);
                if (list && agentView != null) player.studiodroid.settings.AiAssistantViews.showList(agentView);
            }

            @Override public void voiceChanged() {
                if (voiceView != null && voiceView.getParent() instanceof ViewGroup)
                    ((ViewGroup) voiceView.getParent()).removeView(voiceView);
                voiceView = null;
                syncVoiceButton(activity);
            }

            @Override public void focusStudio() {
                if (activity.getLorieView() != null) activity.getLorieView().requestFocus();
            }
        };
    }

    /** Keep the voice button clear of the Upload footer and its modal prompts. */
    private static void syncVoiceButton(MainActivity activity) {
        FrameLayout frame = chromeRoot(activity);
        boolean chat = AGENTS.equals(chromeTab);
        if (frame == null || (settingsOpen() && "Upload".equals(settingsKind))
                || chat && !player.studiodroid.settings.AiAssistantViews.talking(voiceView) || playStarting && !playReady
                || !player.studiodroid.settings.AiAssistantViews.voiceOn(activity)) {
            if (voiceView != null) voiceView.setVisibility(View.GONE);
            return;
        }
        if (voiceView == null || voiceView.getParent() != frame) {
            if (voiceView != null && voiceView.getParent() instanceof ViewGroup)
                ((ViewGroup) voiceView.getParent()).removeView(voiceView);
            voiceView = player.studiodroid.settings.AiAssistantViews.voiceButton(activity, aiStudio(activity));
            voiceView.setElevation(dp(activity, 6));
        }
        float[] room = panelRoom(activity);
        player.studiodroid.settings.AiAssistantViews.chatBeside(voiceView, chat);
        if (room == null) return;
        // Over the Command Bar, all its lines: the button lay on Run once it had more than one. (Next to no room
        // left, on a phone held sideways with the keyboard up: where it was.)
        int bar = CommandBar.top(Math.round(room[3]));
        if (bar < room[3] && bar - room[1] > dp(activity, 72)) room[3] = bar;
        placeNativePanel(activity, frame, voiceView, room);
    }

    static void commandBarMoved(MainActivity activity) {
        if (themeActivity == activity && chromeTop != null) syncVoiceButton(activity);
    }

    private static void syncAgentPanel(MainActivity activity) {
        FrameLayout frame = chromeRoot(activity);
        boolean show = AGENTS.equals(chromeTab) && !settingsFront() && edit() && !playStarting && !playReady
                && pluginPanel == null && frame != null;
        if (!show) {
            if (agentView == null || agentView.getVisibility() == View.GONE) return;
            boolean typing = agentView.hasFocus();
            agentView.setVisibility(View.GONE);
            if (typing) {   // the keys back to Studio
                hideAgentKeyboard(activity, agentView);
                if (activity.getLorieView() != null) activity.getLorieView().requestFocus();
            }
            return;
        }
        if (agentView == null) {
            agentView = player.studiodroid.settings.AiAssistantViews.hub(activity, aiStudio(activity));
            agentView.setElevation(dp(activity, 5));
        }
        placeNativePanel(activity, frame, agentView);
    }

    private static void hideAgentKeyboard(MainActivity activity, View v) {
        android.view.inputmethod.InputMethodManager imm = (android.view.inputmethod.InputMethodManager)
                activity.getSystemService(Context.INPUT_METHOD_SERVICE);
        if (imm != null) imm.hideSoftInputFromWindow(v.getWindowToken(), 0);
    }

    /** The view gone for good; the assistants run on (AiChat, AiAssistantSessions). */
    private static void dropAgentView() {
        if (robloxView != null && robloxView.getParent() instanceof ViewGroup)
            ((ViewGroup) robloxView.getParent()).removeView(robloxView);
        robloxView = null;
        if (voiceView != null && voiceView.getParent() instanceof ViewGroup)
            ((ViewGroup) voiceView.getParent()).removeView(voiceView);
        voiceView = null;
        View v = agentView;
        agentView = null;
        if (v == null) return;
        if (v.hasFocus() && themeActivity != null) {
            hideAgentKeyboard(themeActivity, v);
            if (themeActivity.getLorieView() != null) themeActivity.getLorieView().requestFocus();
        }
        if (v.getParent() instanceof ViewGroup) ((ViewGroup) v.getParent()).removeView(v);
    }

    /** Explorer and Properties combined (the user dropped one tab on the other's panel): Properties docked under
     *  Explorer in Explorer's window, as Studio does when a panel is dropped on another's lower edge
     *  (studiomenu.dll "tool combine"); both tabs then show that window. Kept for the next places ("runtime"
     *  preference panelsCombined). */
    private static Boolean panelsCombined;
    /** Combined in this Studio already (the next place's Studio starts with them apart). */
    private static boolean combinedMade;
    private static boolean pairPrepared;

    /** Both orientations use the same pair. Float it once with the other startup panels,
     *  inside column zero, so the first turn need only switch the simulated phone. */
    private static void preparePanelPair(MainActivity activity, int[] size) {
        pairPrepared = true;
        if (combinedMade || paneMade || wideBars(activity) || Runtime.isTablet(activity)
                || !edit() || playStarting || !"view".equals(chromeTab)
                || !paneMerged(activity) || !combinedShown(activity)) return;
        int width = Math.min(size[0], size[3] - 8);
        int height = size.length > 5 && size[5] == 2 ? size[4] * 2 - 16 : size[1];
        if (width < 200 || height < 400) return;
        combinedMade = true;
        syncCombinedFlag();
        int generation = splitCenterGen;
        TOOL_WINDOWS.execute(() -> {
            if (!combinedMade || generation != splitCenterGen || activity.isDestroyed()) return;
            org.json.JSONObject answer = PluginMenus.ask("tool combine " + size[2] + " 4 " + width + " " + height
                    + " " + panelName("explorer") + "|" + panelName("properties"));
            if (answer == null || !answer.optBoolean("ok")) handler.post(() -> {
                if (generation != splitCenterGen || !combinedMade || paneMade || pairTab(chromeTab)) return;
                combinedMade = false;
                syncCombinedFlag();
            });
        });
    }
    private static final String COMBINED_FILE = "studio-droid-combined";

    private static boolean combined(Context ctx) {
        if (panelsCombined == null)
            panelsCombined = ctx.getSharedPreferences("runtime", Context.MODE_PRIVATE).getBoolean("panelsCombined", true);
        return panelsCombined;
    }

    private static boolean pairTab(String tab) {
        return "explorer".equals(tab) || "properties".equals(tab);
    }

    /** Under the rails: Explorer and Properties shown together in the right pane, one over the other with the divider
     *  between them, as the main tabs combine them upright. Chosen from either one's held toggle ("Merge", "Unmerge");
     *  kept for the next places ("runtime" preference paneMerged). */
    private static Boolean paneMerged;

    private static boolean paneMerged(Context ctx) {
        if (paneMerged == null)
            paneMerged = ctx.getSharedPreferences("runtime", Context.MODE_PRIVATE).getBoolean("paneMerged", false);
        return paneMerged;
    }

    /** Merged (or apart again) from TAB's held rail toggle: the pane shows both (the other opened if it was closed), or
     *  TAB alone, Properties back in its own window. */
    private static void setPaneMerged(MainActivity activity, String tab, boolean on) {
        paneMerged = on;
        activity.getSharedPreferences("runtime", Context.MODE_PRIVATE).edit().putBoolean("paneMerged", on).apply();
        String peer = "explorer".equals(tab) ? "properties" : "explorer";
        paneWanted = null;
        paneRechecked.clear();
        if (on && !openPanels.contains(peer)) {
            onPanelButton(activity, peer);   // (opened, into the pane: shown there with TAB)
            return;
        }
        railRight = tab;
        paneTab = tab;
        applyPaneInset(activity);
        updateRails(activity);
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

    /** Keep COMBINED_FILE in sync with every panel the app sizes/combines itself (Explorer/Properties, Terrain, Toolbox, Output). */
    private static void syncCombinedFlag() {
        java.util.Set<String> names = new java.util.LinkedHashSet<>();
        boolean rails = themeActivity != null && railPaneShown(themeActivity);   // (beside the game too: the rest left as placed)
        if (rails && "accessory".equals(railRight) && openPanels.contains("accessory")) {
            names.add(panelName("accessory"));
            names.add("!accessoryPane");
        }
        if (rails) {   // (each pane shows one at a time: the others stay where it put them, fill.py leaves them)
            for (String t : RIGHT_RAIL)
                if (openPanels.contains(t) && (railPlaced.contains(t) || (paneMade && t.equals(railRight)))) names.add(panelName(t));
            if (openPanels.contains("accessory") && railPlaced.contains("accessory"))
                names.add(panelName("accessory"));
            for (String t : LEFT_RAIL)
                if (openPanels.contains(t) && (railPlaced.contains(t) || (leftPaneMade && t.equals(railLeft)))) names.add(panelName(t));
        }
        if (combinedMade || (paneMade && !rails)) {
            if (paneMade && themeActivity != null && paneOpen(themeActivity).size() == 1) {
                names.add(panelName(paneOpen(themeActivity).get(0)));
            } else {
                names.add(panelName("explorer"));
                names.add(panelName("properties"));
            }
            if (paneMade && openPanels.contains("terrain") && themeActivity != null && wideBars(themeActivity)
                    && !names.contains(panelName("terrain")))
                names.add(panelName("terrain"));
            if (paneMade && openPanels.contains("accessory") && themeActivity != null && !accessoryInDock(themeActivity)
                    && !names.contains(panelName("accessory")))
                names.add(panelName("accessory"));
            if (paneMade && openPanels.contains("comments") && themeActivity != null && wideTablet(themeActivity)
                    && !names.contains(panelName("comments")))
                names.add(panelName("comments"));
        }
        if (leftPaneMade && !rails && !names.contains(panelName("toolbox")))
            names.add(panelName("toolbox"));
        // The portrait pair occupies column 1 too. Keep the background parker out.
        if (pairWide) {
            names.add(panelName("output"));
            names.add(panelName("assistant"));
            names.add(panelName("plugins"));
        }
        if (portraitChat) {
            names.add(panelName("assistant"));
            for (String peer : CHAT_PEERS) names.add(panelName(peer));
        }
        if (pinnedEdit && editingField != null) {
            names.add(panelName(editingField.tab));
            if (pairTab(editingField.tab)) {
                names.add("Explorer");
                names.add("Properties");
            }
        }
        names.addAll(dockMade);
        names.addAll(centerTabMade);
        names.addAll(uprightCovered);
        if (themeActivity != null && wideTablet(themeActivity) && paneOn(themeActivity)
                && ("terrain".equals(paneTab) || "comments".equals(paneTab) || "accessory".equals(paneTab)))
            names.add("!col2");
        if (outputFontPx > 0 && (dockMade.contains(panelName("output")) || names.contains(panelName("output"))))
            names.add("!outfont");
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
        // Measure the final room even before the first crop. The bottom tools row is
        // already hidden while loading, so excluding its height forces a second resize.
        area.bottom += toolsInBottom(activity) && isPanelTab(chromeTab) ? dp(activity, TOOLS_DP) : toolsBand(activity);
        int top = belowStrip(view, area.top + (tabStrip != null ? dp(activity, STRIP_DP) : 0)) + robloxBar(activity);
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
        toolSlowChecked.clear();
        toolWanted = null;
        if (!on) splitPanels(activity);
    }

    /** Properties out of the window it shares with Explorer, back in its own place in the strip (fill.py's, panelPlace
     *  1), and fill.py's to place again. The preference stays as it is: reopened, the two are combined again. */
    private static void splitPanels(MainActivity activity) {
        toolRects.clear();
        toolRechecked.clear();
        toolSlowChecked.clear();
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
    private static volatile int splitDragGen, splitLastSentY;
    private static volatile long splitLastSentAt;
    private static volatile boolean splitInFlight;
    private static volatile boolean dialogUp;      // one of Studio's dialogs is shown (fill.py "dialog"): no handle
    private static volatile boolean panelPopupUp;   // one of Studio's popups is up (fill.py "popup"): no handle
    /** The same, as asked of studiomenu.dll right after a touch: fill.py tells of a popup up to a second after it
     *  opens, and Insert Object's list lay under the handle that long (2026-11-27). */
    private static volatile boolean panelPopupAsked;
    private static volatile int popupWatchGen;

    /** A finger down with the handle up: whether a popup opens from it is asked every 60 ms for a moment (the handle
     *  away at once when one does), then while it stays up (the handle back when it goes). */
    private static void watchPanelPopup() {
        boolean splitVis = splitHandle != null && splitHandle.getVisibility() == View.VISIBLE && pairTab(chromeTab);
        boolean paneVis = paneHandle != null && paneHandle.getVisibility() == View.VISIBLE;
        if (!splitVis && !paneVis) return;
        int gen = ++popupWatchGen;
        new Thread(() -> {
            long until = android.os.SystemClock.uptimeMillis() + 1500;
            while (gen == popupWatchGen) {
                org.json.JSONObject r = PluginMenus.ask("popups");
                // Either this fast poll or fill.py can be first to see the Properties popup.
                if (r != null && r.optInt("brickcolor") == 1) {
                    MainActivity a = MainActivity.getFocusedOrAnyInstance();
                    if (a != null) a.runOnUiThread(() -> openBrickColor(a));
                }
                org.json.JSONArray list = r != null ? r.optJSONArray("popups") : null;
                boolean up = list != null && list.length() > 0;
                if (up != panelPopupAsked) {
                    panelPopupAsked = up;
                    MainActivity a = MainActivity.getFocusedOrAnyInstance();
                    if (a != null) {
                        updateSplitHandle(a);
                        updatePaneHandle(a);
                    }
                }
                if (!up && android.os.SystemClock.uptimeMillis() > until) break;
                try {
                    Thread.sleep(up ? 150 : 60);
                } catch (InterruptedException e) {
                    break;
                }
            }
        }, "popup watch").start();
    }
    /** When Explorer's and Properties' rectangles were last read (studiomenu.dll "widgetpanels"), and whether a read
     *  or a drag of the handle is under way. "tool combine" answers before Qt has laid the window out (Properties' title
     *  bar put away moves the splitter): kept from it, the handle sat ~80 px low, over Filter Properties, and a drag
     *  pressed there moved nothing. */
    private static long splitRectsAt;
    private static volatile boolean splitReading, splitDragging;

    private static void refreshSplitRects(MainActivity activity) {
        if (splitReading || splitDragging) return;
        splitReading = true;
        splitRectsAt = android.os.SystemClock.uptimeMillis();
        new Thread(() -> {
            int[] top = null, bottom = null;
            try {
                org.json.JSONObject r = PluginMenus.ask("widgetpanels");
                org.json.JSONArray panels = r != null ? r.optJSONArray("panels") : null;
                for (int i = 0; panels != null && i < panels.length(); i++) {
                    org.json.JSONObject p = panels.optJSONObject(i);
                    org.json.JSONArray rect = p != null ? p.optJSONArray("rect") : null;
                    if (rect == null || rect.length() != 4 || rect.optInt(2) < 50 || rect.optInt(3) < 20) continue;
                    int[] at = {rect.optInt(0), rect.optInt(1), rect.optInt(2), rect.optInt(3)};
                    if (panelName("explorer").equals(p.optString("caption"))) top = at;
                    else if (panelName("properties").equals(p.optString("caption"))) bottom = at;
                }
            } finally {
                final int[] a = top, b = bottom;
                handler.post(() -> {
                    splitReading = false;
                    // (Only one window's pair: the two panels one above the other, at the same place across.)
                    if (a != null && b != null && !splitDragging && Math.abs(a[0] - b[0]) <= 8 && b[1] > a[1]
                            && (!java.util.Arrays.equals(a, combinedTop) || !java.util.Arrays.equals(b, combinedBottom))) {
                        combinedTop = a;
                        combinedBottom = b;
                        updateSplitHandle(activity);
                    }
                });
            }
        }, "split rects").start();
    }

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
            anchorPluginPanelForIme(activity, shown);
        });
    }

    /** Y coordinate (X pixels) of Qtitan's splitter between TOP (Explorer) and BOTTOM (Properties). Qt hides
     *  Properties' title bar asynchronously; before that layout pass runs, bottom[1] is still ~25-30 X px below
     *  Explorer, which would place the midpoint below Filter Properties once Qt collapses the bar. */
    private static float splitPoint(int[] top, int[] bottom) {
        int end = top[1] + top[3];
        int gap = bottom[1] - end;
        return gap > 14 ? end + 1f : (end + bottom[1]) / 2f;
    }

    /** The handle over Studio's splitter between combined Explorer and Properties: shown with them, else away. */
    private static void updateSplitHandle(MainActivity activity) {
        clearMultiSelectIfAway(activity);
        activity.runOnUiThread(() -> {
            FrameLayout frame = chromeRoot(activity);
            LorieView view = activity.getLorieView();
            if (frame != null) watchIme(activity, frame);
            int[] crop = toolCrop, a = combinedTop, b = combinedBottom;
            boolean show = frame != null && view != null && crop != null && a != null && b != null && crop[3] > 0
                    && pairTab(chromeTab) && combinedShown(activity) && !settingsFront() && enabled && !signingIn
                    && !(playStarting && !playReady) && pluginPanel == null && !imeShown(frame) && !panelPopupUp
                    && !panelPopupAsked && !dialogUp
                    && (panelLoading == null || panelLoading.getVisibility() != View.VISIBLE);   // (not over the loader)
            if (!show) {
                if (splitHandle != null && splitHandle.getVisibility() != View.GONE) splitHandle.setVisibility(View.GONE);
                return;
            }
            if (splitDragging) return;
            if (android.os.SystemClock.uptimeMillis() - splitRectsAt > 1500) refreshSplitRects(activity);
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

    /** Moves Qtitan's splitter once to a 50/50 Explorer/Properties split when first combined. */
    private static void centerCombinedSplitter(MainActivity activity, int[] rect, int[] top, int[] bottom, Runnable recheck) {
        if (rect == null || top == null || bottom == null || rect[3] < 160) return;
        float curY = splitPoint(top, bottom);
        float midY = (top[1] + bottom[1] + bottom[3]) * 0.5f;
        if (Math.abs(curY - midY) <= 8f) {
            splitCentered = true;
            return;
        }
        if (splitCenterAttempts >= 2) {
            splitCentered = true;
            return;
        }
        splitCenterAttempts++;
        splitCentered = true;   // prevent concurrent attempts while this centering is in flight
        final int gen = ++splitCenterGen;
        final int targetY = Math.round(midY);
        final String pairNames = panelName("explorer") + "|" + panelName("properties");
        handler.postDelayed(() -> {
            if (gen != splitCenterGen || activity.isDestroyed() || !(combinedMade || paneCombinedMade)
                    || PluginMenus.showing() || DialogTaps.active()) return;
            TOOL_WINDOWS.execute(() -> {
                if (gen != splitCenterGen || activity.isDestroyed() || !(combinedMade || paneCombinedMade)) return;
                org.json.JSONObject r = PluginMenus.ask("tool splitpos " + targetY + " " + pairNames);
                boolean ok = r != null && r.optBoolean("ok");
                handler.post(() -> {
                    if (gen != splitCenterGen || activity.isDestroyed()) return;
                    if (!ok && splitCenterAttempts < 2) splitCentered = false;
                    recheck.run();
                });
            });
        }, 120);
    }

    /** The handle dragged: moves Studio's Qtitan splitter directly via studiomenu.dll "tool splitpos" (no fragile
     *  X11 hover/activation race on a 4-px splitter), updating the live rects as the finger moves and on release. */
    private static void splitDrag(MainActivity activity, boolean down, float dy, boolean up) {
        LorieView view = activity.getLorieView();
        int[] crop = toolCrop, a = combinedTop, b = combinedBottom;
        if (view == null || crop == null || a == null || b == null) {
            if (up) splitDragging = false;
            return;
        }
        Rect vp = view.getInputViewport();
        android.graphics.RectF src = view.getInputSourceRect();
        if (vp.height() <= 0 || src.height() <= 0) {
            if (up) splitDragging = false;
            return;
        }
        if (down) {
            splitDragging = true;
            splitCentered = true;
            splitCenterGen++;
            splitDragGen++;
            splitDragX = crop[0] + crop[2] / 2f;
            splitDragY = splitPoint(a, b);
            splitScale = src.height() / Math.max(1f, vp.height());
            splitLastSentY = Math.round(splitDragY);
            splitLastSentAt = 0;
            splitInFlight = false;
            return;
        }
        // Kept off the edges: a panel never squeezed to nothing.
        float y = Math.max(crop[1] + 50, Math.min(crop[1] + crop[3] - 50, splitDragY + dy * splitScale));
        if (splitHandle != null) splitHandle.setTranslationY((y - splitDragY) / splitScale);
        final int targetY = Math.round(y);
        final String pairNames = panelName("explorer") + "|" + panelName("properties");
        long now = android.os.SystemClock.uptimeMillis();
        if (!up) {
            if (!splitInFlight && Math.abs(targetY - splitLastSentY) >= 4 && now - splitLastSentAt >= 60) {
                splitInFlight = true;
                splitLastSentY = targetY;
                splitLastSentAt = now;
                final int gen = splitDragGen;
                TOOL_WINDOWS.execute(() -> {
                    PluginMenus.ask("tool splitpos " + targetY + " " + pairNames);
                    if (gen == splitDragGen) splitInFlight = false;
                });
            }
            return;
        }
        splitDragging = false;
        splitRectsAt = 0;
        final int gen = ++splitDragGen;
        TOOL_WINDOWS.execute(() -> {
            org.json.JSONObject r = PluginMenus.ask("tool splitpos " + targetY + " " + pairNames);
            org.json.JSONArray rect = r != null && r.optBoolean("ok") ? r.optJSONArray("rect") : null;
            org.json.JSONArray ta = r != null ? r.optJSONArray("top") : null;
            org.json.JSONArray tb = r != null ? r.optJSONArray("bottom") : null;
            int[] nextRect = rect != null && rect.length() == 4 && rect.optInt(2) > 100
                    ? new int[] {rect.optInt(0), rect.optInt(1), rect.optInt(2), rect.optInt(3)} : null;
            int[] nextTop = ta != null && ta.length() == 4
                    ? new int[] {ta.optInt(0), ta.optInt(1), ta.optInt(2), ta.optInt(3)} : null;
            int[] nextBot = tb != null && tb.length() == 4
                    ? new int[] {tb.optInt(0), tb.optInt(1), tb.optInt(2), tb.optInt(3)} : null;
            handler.post(() -> {
                if (gen != splitDragGen || activity.isDestroyed()) return;
                if (nextRect != null && nextTop != null && nextBot != null) {
                    toolCrop = nextRect;
                    combinedTop = nextTop;
                    combinedBottom = nextBot;
                    splitRectsAt = android.os.SystemClock.uptimeMillis();
                    applyCrop(activity);
                    updateSplitHandle(activity);
                } else {
                    toolWanted = null;
                    toolRects.clear();
                    syncToolWindow(activity);
                }
            });
        });
    }

    /** The panels with a place in the strip (fill.py PANEL_SLOTS), and its columns (the scripts' place counted). */
    private static final String[] STRIP_TABS = {"explorer", "properties", "output", "assistant", "comments", "toolbox",
            "assets", "animation", "terrain", "accessory", "plugins"};
    private static final int STRIP_COLUMNS = 4;

    private static int panelPlace(String tab) {
        // fill.py PANEL_SLOTS goes by the device (SD_TABLET), whichever way it is held, and parks each window back in
        // its slot. Going by orientation here, a tablet held upright looked for the Toolbox in the slot of the
        // Accessory Fitting Tool and showed that instead (Pixel Tablet, 2026-12-14).
        boolean tablet = themeActivity != null && Runtime.isTablet(themeActivity);
        if ("explorer".equals(tab)) return 0;
        if ("properties".equals(tab)) return 1;
        if ("assistant".equals(tab)) return 3;
        if ("comments".equals(tab)) return tablet ? 5 : 4;
        if ("toolbox".equals(tab)) return tablet ? 6 : 5;
        if ("assets".equals(tab)) return tablet ? 3 : 6;
        if ("animation".equals(tab)) return 4;   // shares slot 4 with Comments (kept in 4 columns for landscape)
        if ("terrain".equals(tab)) return 5;     // shares slot 5 with Toolbox
        if ("accessory".equals(tab)) return tablet ? 5 : 6;   // shares slot 6 with Asset Manager on phones; col 2 right pane on tablets
        if ("plugins".equals(tab)) return 3;     // shares slot 3 with Assistant
        return 2;
    }

    /** Another panel tab that shares TAB's strip slot (hidden before TAB opens so their windows never overlap). */
    private static String sharedSlotPeer(String tab) {
        boolean tablet = themeActivity != null && Runtime.isTablet(themeActivity);
        if (!tablet && "animation".equals(tab)) return "comments";
        if (!tablet && "comments".equals(tab)) return "animation";
        if (!tablet && "terrain".equals(tab)) return "toolbox";
        if (!tablet && "toolbox".equals(tab)) return "terrain";
        if (!tablet && "accessory".equals(tab)) return "assets";
        if (!tablet && "assets".equals(tab)) return "accessory";
        if ("plugins".equals(tab)) return "assistant";
        if ("assistant".equals(tab)) return "plugins";
        return null;
    }

    private static boolean switchOffScriptTab(MainActivity activity) {
        if (!playReady && !playStarting && (scriptOpen || Boolean.TRUE.equals(scriptShownNow)) && editorCrop != null) {
            sendCommand(activity, "viewtab " + editorCrop[0] + " " + editorCrop[1]);
            tapTab(activity, "");
            showDocumentNow(activity, false);
            return true;
        }
        return false;
    }

    /** What the screen shows: "view" (the place, or the script Studio has in front), a panel, the output. */
    private static void selectTab(MainActivity activity, String tab) {
        player.studiodroid.input.TextFieldKeyboard.cancel();
        if (railsShown(activity) && railSide(tab) != 0 && openPanels.contains(tab)) {
            // Under the rails: shown in its pane, the place, script or Settings in the middle left as it is.
            if (railSide(tab) < 0) {
                railLeft = tab;
                leftPaneWanted = null;
                leftPaneRechecked.clear();
            } else {
                railRight = tab;
                paneTab = tab;
                paneWanted = null;
                paneRechecked.clear();
            }
            applyPaneInset(activity);   // (and the main tabs back on the place if this one was in front there)
            updateChrome(activity);
            updateTabStrip(activity);
            applyCrop(activity);
            return;
        }
        String prevTab = chromeTab;
        boolean switchedScript = false;
        if (dockPanelNow(activity, tab)) {   // (in the band under the place: the place shown, it in front there)
            dockFront = tab;
            tab = "view";
            switchedScript = switchOffScriptTab(activity);
        } else if (("terrain".equals(tab) || "accessory".equals(tab) || "comments".equals(tab)) && inPane(activity, tab)) {
            if ("comments".equals(tab)) watchCommentCursor(activity);
            paneTab = tab;
            paneWanted = null;
            paneRechecked.clear();
            applyPaneInset(activity);
            tab = "view";
            switchedScript = switchOffScriptTab(activity);
        } else if ("toolbox".equals(tab) && inLeftPane(activity, tab)) {
            leftPaneWanted = null;
            leftPaneRechecked.clear();
            applyPaneInset(activity);
            tab = "view";
            switchedScript = switchOffScriptTab(activity);
        } else if ("output".equals(tab) && outputInDock(activity)) {
            tab = "view";
            switchedScript = switchOffScriptTab(activity);
        }
        chromeTab = tab;
        // Selecting several in Explorer ends when another tab comes to the front.
        if (!tab.equals(prevTab) && player.studiodroid.input.ExplorerMultiSelect.active())
            player.studiodroid.input.ExplorerMultiSelect.stop(activity);
        if (!switchedScript) sendCommand(activity, "tab:" + tab);
        else if (!"view".equals(prevTab)) handler.postDelayed(() -> sendCommand(activity, "tab:view"), 150);
        updateChrome(activity);
        syncToolWindow(activity);
        updateTabStrip(activity);
        if (paneOn(activity)) updatePane(activity);
        if (leftPaneOn(activity)) updateLeftPane(activity);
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
        boolean wasCombined = pairTab(tab) && combinedShown(activity);
        if (wasCombined) splitPanels(activity);   // (the other one stays, on its own)
        boolean inDock = dockPanels(activity).contains(tab);
        boolean wasInPane = inPane(activity, tab);
        boolean wasInLeftPane = inLeftPane(activity, tab);
        boolean wasOutDock = inDock && dockPanels(activity).size() == 1;
        if (dockOnly(tab)) closeDockOnly(tab);
        else if ("terrain".equals(tab)) {
            dockMade.remove(panelName("terrain"));
            dockSeen.remove(panelName("terrain"));
            syncCombinedFlag();
            TOOL_WINDOWS.execute(() -> {
                org.json.JSONObject r = PluginMenus.ask("qchecked toggleTerrainToolsDockAction");
                if (r != null && r.optBoolean("checked")) PluginMenus.ask("qaction toggleTerrainToolsDockAction");
                PluginMenus.ask("tool hide " + panelName("terrain"));
            });
        } else if (("toolbox".equals(tab) || "assets".equals(tab)) && wasInLeftPane) {
            String hideName = panelName(tab);
            TOOL_WINDOWS.execute(() -> PluginMenus.ask("tool hide " + hideName));
        } else if (wideTablet(activity) && ("assets".equals(tab) || "accessory".equals(tab)
                || "comments".equals(tab) || "assistant".equals(tab))) {
            // Keep slot-3 center panels in centerTabMade so fill.py does not re-park a hidden panel (e.g. Assistant)
            // back on top of an active slot-3 peer (e.g. Manage Plugins).
            String hideName = panelName(tab);
            if ("comments".equals(tab) && centerTabMade.remove(hideName)) syncCombinedFlag();
            TOOL_WINDOWS.execute(() -> PluginMenus.ask("tool hide " + hideName));
        } else if ("plugins".equals(tab)) {
            // Through its action, never Qtitan's close ("tool close" hung Studio's main thread with this panel).
            TOOL_WINDOWS.execute(() -> {
                org.json.JSONObject r = PluginMenus.ask("qchecked managePluginsAction");
                if (r != null && r.optBoolean("checked")) PluginMenus.ask("qaction managePluginsAction");
                PluginMenus.ask("tool hide " + panelName("plugins"));
            });
        }
        openPanels.remove(tab);
        if (AGENTS.equals(tab)) dropAgentView();
        if (railPlaced.remove(tab)) syncCombinedFlag();
        String peerOf = "explorer".equals(tab) ? "properties" : "explorer";
        if (pairTab(tab) && tab.equals(railRight) && railsShown(activity) && paneMerged(activity) && openPanels.contains(peerOf)) {
            railRight = peerOf;   // (merged under the rails: the other one stays in the pane, on its own)
            paneTab = peerOf;
        }
        if (wasInPane || wasInLeftPane) {
            if (wasInPane) {
                paneWanted = null;
                paneRechecked.clear();
                syncCombinedFlag();
            }
            if (wasInLeftPane) {
                leftPaneWanted = null;
                leftPaneRechecked.clear();
            }
            applyPaneInset(activity);
        }
        if (wasOutDock) {
            outputDockOff(activity, false);
        } else if (inDock) {
            if ("output".equals(tab) && outputDockMade) {   // (fill.py places Output again)
                outputDockMade = false;
                dockMade.remove(panelName("output"));
                syncCombinedFlag();
            }
            dockChanged(activity);
        }
        String survivingPeer = pairTab(tab) ? ("explorer".equals(tab) ? "properties" : "explorer") : null;
        if (survivingPeer != null && openPanels.contains(survivingPeer) && !inPane(activity, survivingPeer) && pairTab(chromeTab)) {
            if (tab.equals(chromeTab)) {
                selectTab(activity, survivingPeer);
            } else if (wasCombined) {
                updateTabStrip(activity);
                applyMode(activity);
                applyCrop(activity);
            } else {
                updateTabStrip(activity);
            }
        } else if (tab.equals(chromeTab)) selectTab(activity, "view");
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
        if (settingsClosingUntil != 0) return;
        ColorPicker.dismiss();
        settingsWant = null;
        long deadline = android.os.SystemClock.uptimeMillis() + SETTINGS_MASK_MS;
        settingsClosingUntil = deadline;
        CloseBackdrop.holdTab(activity.getLorieView(), handler, chromeRoot(activity));
        handler.postAtTime(() -> {
            // Studio can reject a close without writing another crop report.
            if (settingsClosingUntil != deadline || activity != themeActivity) return;
            settingsClosingUntil = 0;
            CloseBackdrop.clear();
            applyCrop(activity);
        }, deadline);
        settingsCommand(activity, "settings close");
    }

    /** Studio Settings' tab tapped while another is in front: its window back on the screen, the tab empty until
     * fill.py reports it there. */
    private static void frontSettings(MainActivity activity) {
        if (ColorPicker.active()) {   // its tab tapped while picking: back to it, no colour picked
            ColorPicker.dismiss();
            pickerReturn(activity, "colorpick cancel");
            return;
        }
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
        if (outputInDock(activity) && ("doctab:place".equals(tag) || "doctab:panel:output".equals(tag)))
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

    @SuppressWarnings("unused")
    private static void orderTabs(MainActivity activity, LinearLayout row) {
        java.util.List<View> tabs = new java.util.ArrayList<>();
        for (int i = 0; i < row.getChildCount(); i++) tabs.add(row.getChildAt(i));
        tabs.sort(java.util.Comparator.comparingInt(v -> {   // (stable: the others keep their order)
            int at = tabOrder.indexOf(String.valueOf(v.getTag()));
            return at < 0 ? Integer.MAX_VALUE : at;
        }));
        if (outputInDock(activity)) keepAdjacent(tabs, "doctab:place", "doctab:panel:output");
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
                        boolean allowPrev = prev != null && !("group:viewout".equals(row.getTag()) && i <= 1);
                        if (next != null && middle > next.getLeft() + next.getWidth() / 2f) {
                            row.removeView(next);
                            row.addView(next, i);
                            v.setTranslationX(v.getTranslationX() - next.getWidth());
                        } else if (allowPrev && middle < prev.getLeft() + prev.getWidth() / 2f) {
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
                            } else if (outputInDock(activity) && ("doctab:panel:output".equals(tag) || "doctab:place".equals(tag))) {
                                String partnerKey = "doctab:place".equals(tag) ? "doctab:panel:output" : "doctab:place";
                                separatedOutputDrag = isPulledOutOfGroup(activity, row, v, partnerKey, endTx);
                            }
                        }
                        v.setTranslationX(0);
                        v.setElevation(0);
                        v.setAlpha(1f);
                        tabDrag = null;
                        if ("docrow".equals(row.getTag())) {
                            tabOrder.clear();
                            for (int k = 0; k < row.getChildCount(); k++) tabOrder.add(String.valueOf(row.getChildAt(k).getTag()));
                        }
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
            boolean together = outputInDock(activity);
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
    private static volatile String paneWanted;
    private static boolean paneRegion, paneMade, paneCombinedMade;
    private static volatile int paneAskH;
    private static int paneShapeKey;
    private static final java.util.Set<String> paneRechecked = new java.util.HashSet<>();
    private static final int PANE_X_WIDTH = 360, PANE_X_MIN_H = 440;   // X pixels across the pane's window (Studio's own Explorer width)
    /** The merged pair's least height under the rails (X pixels): low enough for the pane's shape at its column's width. */
    private static final int PANE_RAIL_MIN_H = 300;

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

    /** The pane's open panels, in order (Explorer, Properties, Terrain Editor, and Comments on tablets). */
    private static java.util.List<String> paneOpen(Context ctx) {
        java.util.List<String> out = new java.util.ArrayList<>();
        if (railMode(ctx)) {   // (under the rails: the one the right rail shows, if open; merged, both)
            // (Beside the Client's game too, as the rail left it: toggled off there, it stays closed.)
            if (railPaneShown(ctx) && railRight != null && openPanels.contains(railRight)) {
                if ((playReady || playStarting) && disabledInPlay(railRight)) return out;
                if (pairTab(railRight) && paneMerged(ctx) && openPanels.contains("explorer") && openPanels.contains("properties")) {
                    out.add("explorer");
                    out.add("properties");
                } else {
                    out.add(railRight);
                }
            }
            return out;
        }
        for (String t : new String[] {"explorer", "properties"})
            if (paneTabs(ctx).contains(t) && openPanels.contains(t)) out.add(t);
        if (openPanels.contains("terrain") && !playReady && !playStarting) out.add("terrain");
        if (openPanels.contains("accessory") && !accessoryInDock(ctx) && !playReady && !playStarting) out.add("accessory");
        if (openPanels.contains("comments") && wideTablet(ctx) && !playReady && !playStarting) out.add("comments");
        return out;
    }

    /** Whether the right side pane's room is reserved in the layout (already true while loading in landscape so
     *  fill.py fits Studio once to the final viewport width instead of resizing again after uiReady). */
    private static boolean paneReserved(MainActivity activity) {
        return !pinnedEdit && enabled && !signingIn && !(playStarting && !playReady)
                && (!playReady || (wideTablet(activity) && playTabs()) || railMode(activity)) && wideBars(activity)
                && !paneOpen(activity).isEmpty();
    }

    private static boolean paneOn(MainActivity activity) {
        return uiReady && paneReserved(activity);
    }

    private static boolean inPane(MainActivity activity, String tab) {
        return paneOn(activity) && paneOpen(activity).contains(tab);
    }

    /** Landscape side-pane width fraction, persisted across sessions and scalable via paneEdgeHandle. */
    private static Float paneWidthFrac;
    private static View paneEdgeHandle;
    private static float paneEdgeStartFrac, paneEdgeStartRawX;

    /** Maximum combined fraction of screen width occupied by left + right side panes so the center viewport never collapses. */
    private static final float MAX_PANES_FRAC = 0.75f;
    private static FrameLayout paneResizeGhost;

    /** Translucent grey preview overlay showing the target side-pane bounds while dragging an edge handle. */
    private static void showPaneResizeGhost(MainActivity activity, int left, int top, int width, int height, boolean leftSide) {
        FrameLayout frame = chromeRoot(activity);
        if (frame == null || width <= 0 || height <= 0) return;
        if (paneResizeGhost == null || paneResizeGhost.getParent() != frame) {
            if (paneResizeGhost != null && paneResizeGhost.getParent() instanceof ViewGroup)
                ((ViewGroup) paneResizeGhost.getParent()).removeView(paneResizeGhost);
            FrameLayout ghost = new FrameLayout(activity);
            ghost.setBackgroundColor(0x38889098);
            ghost.setElevation(dp(activity, 3));
            ghost.setClickable(false);
            ghost.setFocusable(false);
            View border = new View(activity);
            border.setTag("edge");
            border.setBackgroundColor(0xCC6E7681);
            ghost.addView(border, new FrameLayout.LayoutParams(dp(activity, 2), -1, Gravity.END));
            frame.addView(ghost, new FrameLayout.LayoutParams(1, 1));
            paneResizeGhost = ghost;
        }
        View border = paneResizeGhost.findViewWithTag("edge");
        if (border != null) {
            FrameLayout.LayoutParams blp = (FrameLayout.LayoutParams) border.getLayoutParams();
            int wantGrav = leftSide ? Gravity.END : Gravity.START;
            if (blp.gravity != wantGrav) {
                blp.gravity = wantGrav;
                border.setLayoutParams(blp);
            }
        }
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(width, height, Gravity.TOP | Gravity.START);
        lp.leftMargin = Math.max(0, left);
        lp.topMargin = Math.max(0, top);
        paneResizeGhost.setLayoutParams(lp);
        if (paneResizeGhost.getVisibility() != View.VISIBLE) paneResizeGhost.setVisibility(View.VISIBLE);
    }

    private static void hidePaneResizeGhost() {
        if (paneResizeGhost != null && paneResizeGhost.getVisibility() != View.GONE)
            paneResizeGhost.setVisibility(View.GONE);
    }

    private static float paneWidthFrac(Context ctx) {
        if (paneWidthFrac == null) {
            float saved = ctx.getSharedPreferences("runtime", Context.MODE_PRIVATE).getFloat("paneWidthFrac", 0.36f);
            paneWidthFrac = Math.max(0.22f, Math.min(0.58f, saved));
        }
        return paneWidthFrac;
    }

    private static int paneWidth(MainActivity activity) {
        FrameLayout frame = chromeRoot(activity);
        if (frame == null) return 0;
        float frac = paneWidthFrac(activity);
        if (leftPaneReserved(activity)) {
            float total = frac + leftPaneWidthFrac(activity);
            if (total > MAX_PANES_FRAC) frac = frac * (MAX_PANES_FRAC / total);
        }
        int w = Math.round(frame.getWidth() * frac), max = paneMaxWidth(activity);
        return max > 0 ? Math.min(w, max) : w;
    }

    /**
     * The widest the right pane is on a phone (chrome root pixels; 0: no limit): Explorer's window as wide as it can
     * be (its strip column, which Output's window is beside) shown with Explorer's text the top tabs' size.
     * Wider, the window could only be stretched: dragged out on the POCO its text came out nearly twice
     * Properties', and the window grew shorter for the pane's shape (2026-12-11).
     */
    private static int paneMaxWidth(MainActivity activity) {
        int[] size = toolSize;
        if (Runtime.isTablet(activity)) return 0;
        int colW = size != null && size.length >= 4 && size[3] > 0 ? size[3] - 8 : PANE_X_WIDTH - 16;
        int xw = Math.min(PANE_X_WIDTH, colW) - 2;   // (the answer's rect: the window's frame left out)
        return Math.round(xw * tabTextPx(activity) / EXPLORER_TEXT_X) + dp(activity, 1);
    }

    /** Left side pane for Toolbox in wide / tablet landscape layouts. */
    private static FrameLayout leftPaneView;
    private static View leftPaneEdgeHandle;
    private static Float leftPaneWidthFrac;
    private static float leftPaneEdgeStartFrac, leftPaneEdgeStartRawX;
    private static String leftPaneViewKey;
    private static volatile int[] leftPaneSrc;
    private static volatile Rect leftPaneDst;
    private static volatile String leftPaneWanted;
    private static boolean leftPaneRegion, leftPaneMade;
    private static final java.util.Set<String> leftPaneRechecked = new java.util.HashSet<>();

    private static float leftPaneWidthFrac(Context ctx) {
        if (leftPaneWidthFrac == null) {
            float saved = ctx.getSharedPreferences("runtime", Context.MODE_PRIVATE).getFloat("leftPaneWidthFrac", 0.28f);
            leftPaneWidthFrac = Math.max(0.18f, Math.min(0.50f, saved));
        }
        return leftPaneWidthFrac;
    }

    private static boolean leftPaneReserved(MainActivity activity) {
        if (pinnedEdit) return false;
        String tab = leftPaneTab(activity);
        return enabled && !signingIn && !playReady && !playStarting
                && (wideTablet(activity) || railsShown(activity)) && tab != null && openPanels.contains(tab);
    }

    private static boolean leftPaneOn(MainActivity activity) {
        return uiReady && leftPaneReserved(activity);
    }

    /** The left pane's panel: the Toolbox on tablets, under the rails the one the left rail shows (null: folded). */
    private static String leftPaneTab(Context ctx) {
        return railMode(ctx) ? railLeft : "toolbox";
    }

    private static boolean inLeftPane(MainActivity activity, String tab) {
        return tab != null && tab.equals(leftPaneTab(activity)) && leftPaneOn(activity);
    }

    private static int leftPaneWidth(MainActivity activity) {
        FrameLayout frame = chromeRoot(activity);
        if (frame == null) return 0;
        float frac = leftPaneWidthFrac(activity);
        if (paneReserved(activity)) {
            float total = frac + paneWidthFrac(activity);
            if (total > MAX_PANES_FRAC) frac = frac * (MAX_PANES_FRAC / total);
        }
        int w = Math.round(frame.getWidth() * frac), min = leftPaneMinWidth(activity);
        return min > 0 ? Math.max(w, min) : w;
    }

    // The surface can still report the folded ribbon inset after a turn.
    // Both the panel crop and its touch mapping must start below the visible ribbon.
    private static int paneContentTop(MainActivity activity, FrameLayout frame, int surfaceTop) {
        if (railsShown(activity)) return Math.max(surfaceTop, pictureTop(activity));
        if (tabStrip != null && tabStrip.getParent() == frame && tabStrip.getHeight() > 0)
            return tabStrip.getTop();
        return surfaceTop;
    }

    /**
     * The narrowest the left pane can be without leaving a black bar at the bottom (chrome root pixels; 0: no extra
     * limit). The panel's X window is capped at one strip row (or two on tablets) in height and >= 260 X px wide, so
     * a narrower pane has a taller aspect ratio than the window can ever match and letterboxes at the bottom.
     */
    private static int leftPaneMinWidth(MainActivity activity) {
        int[] size = toolSize;
        FrameLayout frame = chromeRoot(activity);
        LorieView view = activity.getLorieView();
        if (size == null || size.length < 5 || size[4] <= 0 || frame == null || view == null) return 0;
        Rect area = view.getAvailableRect();
        int[] viewAt = new int[2], base = new int[2];
        view.getLocationInWindow(viewAt);
        frame.getLocationInWindow(base);
        int top = viewAt[1] - base[1] + area.top;
        top = paneContentTop(activity, frame, top);
        int bottom = viewAt[1] - base[1] + area.bottom + toolsBand(activity);
        int dstH = bottom - top - paneHeadH(activity);
        if (dstH <= 50) return 0;
        int rows = size.length > 5 ? size[5] : 1;
        boolean railPane = railsShown(activity);
        int maxH = railPane ? Math.max(300, size[4] - 8)
                : rows > 1 ? Math.max(320, rows * size[4] - 16) : 900;
        // Floating dock title bar + frame takes ~46 X px vertically; keep 48 for a 2 px safety margin.
        int maxSrcH = Math.max(200, maxH - 48);
        int minSrcW = 260;
        return (int) Math.ceil(dstH * (minSrcW / (float) maxSrcH)) + dp(activity, 1);
    }

    private static int[] leftPaneBox(MainActivity activity) {
        FrameLayout frame = chromeRoot(activity);
        LorieView view = activity.getLorieView();
        if (frame == null || view == null) return null;
        Rect area = view.getAvailableRect();
        int[] viewAt = new int[2], base = new int[2];
        view.getLocationInWindow(viewAt);
        frame.getLocationInWindow(base);
        int top = viewAt[1] - base[1] + area.top;
        top = paneContentTop(activity, frame, top);
        int bottom = viewAt[1] - base[1] + area.bottom + toolsBand(activity);
        int rail = railW(activity);
        return new int[] {rail, top, rail + leftPaneWidth(activity), bottom};
    }

    private static void leftPaneOff(MainActivity activity) {
        leftPaneSrc = null;
        leftPaneDst = null;
        leftPaneWanted = null;
        leftPaneLive = null;   // (its window put off the screen: revived when shown again)
        if (leftPaneMade) {
            leftPaneMade = false;
            syncCombinedFlag();
            toolRects.clear();
            toolWanted = null;
            applyMode(activity);
        }
        if (leftPaneView != null) leftPaneView.setVisibility(View.GONE);
        if (leftPaneEdgeHandle != null) leftPaneEdgeHandle.setVisibility(View.GONE);
        leftPaneViewKey = null;
    }

    /** Vertical drag handle along the right edge of the left Toolbox pane to resize its width. */
    private static void updateLeftPaneEdgeHandle(MainActivity activity, int[] box) {
        FrameLayout frame = chromeRoot(activity);
        if (frame == null) return;
        boolean show = box != null && enabled && !signingIn && leftPaneOn(activity) && !dialogOverPanes() && !imeShown(frame)
                && !panelPopupUp && !panelPopupAsked;
        if (!show) {
            if (leftPaneEdgeHandle != null && leftPaneEdgeHandle.getVisibility() != View.GONE)
                leftPaneEdgeHandle.setVisibility(View.GONE);
            return;
        }
        if (leftPaneEdgeHandle == null || leftPaneEdgeHandle.getParent() != frame) {
            if (leftPaneEdgeHandle != null && leftPaneEdgeHandle.getParent() instanceof ViewGroup)
                ((ViewGroup) leftPaneEdgeHandle.getParent()).removeView(leftPaneEdgeHandle);
            FrameLayout handle = new FrameLayout(activity);
            handle.setContentDescription("Resize Toolbox width");
            handle.setElevation(dp(activity, 4));
            View pill = new View(activity);
            pill.setBackground(round(0xff8e9299, dp(activity, 2), 0, 0));
            handle.addView(pill, new FrameLayout.LayoutParams(dp(activity, 3), dp(activity, 36), Gravity.CENTER));
            handle.setOnTouchListener((v, e) -> {
                FrameLayout root = chromeRoot(activity);
                int fw = root != null ? root.getWidth() : 0;
                if (fw <= 0) return false;
                switch (e.getActionMasked()) {
                    case android.view.MotionEvent.ACTION_DOWN: {
                        int minW = leftPaneMinWidth(activity);   // (from the width shown, a saved narrower one raised)
                        leftPaneEdgeStartFrac = minW > 0 ? Math.max(leftPaneWidthFrac(activity), minW / (float) fw) : leftPaneWidthFrac(activity);
                        leftPaneEdgeStartRawX = e.getRawX();
                        if (v.getParent() != null) v.getParent().requestDisallowInterceptTouchEvent(true);
                        int[] b = leftPaneBox(activity);
                        if (b != null) showPaneResizeGhost(activity, b[0], b[1], Math.round(fw * leftPaneEdgeStartFrac), b[3] - b[1], true);
                        return true;
                    }
                    case android.view.MotionEvent.ACTION_MOVE: {
                        float dx = e.getRawX() - leftPaneEdgeStartRawX;
                        int minW = leftPaneMinWidth(activity);   // (no narrower than the panel's X window can fill vertically)
                        float minFrac = minW > 0 ? Math.max(0.18f, minW / (float) fw) : 0.18f;
                        float maxFrac = paneOn(activity) ? Math.min(0.50f, Math.max(minFrac, MAX_PANES_FRAC - paneWidthFrac(activity))) : 0.50f;
                        minFrac = Math.min(minFrac, maxFrac);
                        float next = Math.max(minFrac, Math.min(maxFrac, leftPaneEdgeStartFrac + dx / fw));
                        float clampedDx = (next - leftPaneEdgeStartFrac) * fw;
                        v.setTranslationX(clampedDx);
                        leftPaneWidthFrac = next;
                        int[] b = leftPaneBox(activity);
                        if (b != null) showPaneResizeGhost(activity, b[0], b[1], Math.round(fw * next), b[3] - b[1], true);
                        return true;
                    }
                    case android.view.MotionEvent.ACTION_UP:
                    case android.view.MotionEvent.ACTION_CANCEL: {
                        v.setTranslationX(0);
                        hidePaneResizeGhost();
                        float frac = leftPaneWidthFrac(activity);
                        if (e.getActionMasked() == android.view.MotionEvent.ACTION_CANCEL
                                || Math.abs(frac - leftPaneEdgeStartFrac) * fw < 1) {
                            leftPaneWidthFrac = leftPaneEdgeStartFrac;
                            return true;
                        }
                        activity.getSharedPreferences("runtime", Context.MODE_PRIVATE)
                                .edit().putFloat("leftPaneWidthFrac", frac).apply();
                        leftPaneWanted = null;
                        leftPaneRechecked.clear();
                        leftPaneViewKey = null;
                        applyPaneInset(activity);
                        return true;
                    }
                }
                return false;
            });
            frame.addView(handle, new FrameLayout.LayoutParams(1, 1));
            leftPaneEdgeHandle = handle;
        }
        int stripH = paneHeadH(activity);
        int w = dp(activity, 20);
        int top = box[1] + stripH;
        int h = Math.max(dp(activity, 48), box[3] - top);
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(w, h, Gravity.TOP | Gravity.START);
        lp.leftMargin = Math.max(0, box[2] - w / 2);
        lp.topMargin = top;
        FrameLayout.LayoutParams old = (FrameLayout.LayoutParams) leftPaneEdgeHandle.getLayoutParams();
        if (old.width != lp.width || old.height != lp.height || old.leftMargin != lp.leftMargin || old.topMargin != lp.topMargin)
            leftPaneEdgeHandle.setLayoutParams(lp);
        leftPaneEdgeHandle.setTranslationX(0);
        if (leftPaneEdgeHandle.getVisibility() != View.VISIBLE) leftPaneEdgeHandle.setVisibility(View.VISIBLE);
    }

    private static void updateLeftPane(MainActivity activity) {
        if (android.os.Looper.myLooper() != android.os.Looper.getMainLooper()) {
            handler.post(() -> updateLeftPane(activity));
            return;
        }
        FrameLayout frame = chromeRoot(activity);
        if ((frame != null && frame.isInLayout()) || (leftPaneView != null && leftPaneView.isInLayout())) {
            handler.post(() -> updateLeftPane(activity));
            return;
        }
        if (dialogOverPanes()) {
            hidePaneChrome();
            return;
        }
        if (!leftPaneOn(activity) || frame == null) {
            if (leftPaneView != null && leftPaneView.getVisibility() != View.GONE) leftPaneView.setVisibility(View.GONE);
            if (leftPaneEdgeHandle != null && leftPaneEdgeHandle.getVisibility() != View.GONE)
                leftPaneEdgeHandle.setVisibility(View.GONE);
            return;
        }
        int[] box = leftPaneBox(activity);
        if (box == null) return;
        if (leftPaneView == null || leftPaneView.getParent() != frame) {
            if (leftPaneView != null && leftPaneView.getParent() instanceof ViewGroup)
                ((ViewGroup) leftPaneView.getParent()).removeView(leftPaneView);
            leftPaneView = new FrameLayout(activity);
            leftPaneView.setElevation(dp(activity, 2));
            frame.addView(leftPaneView, new FrameLayout.LayoutParams(1, 1));
        }
        if (railsShown(activity)) {   // (the left rail switches it: no header, the panel from the pane's top)
            if (leftPaneView.getVisibility() != View.GONE) leftPaneView.setVisibility(View.GONE);
            leftPaneViewKey = null;
            syncLeftPaneWindow(activity, box);
            updateLeftPaneEdgeHandle(activity, box);
            return;
        }
        String viewKey = java.util.Arrays.toString(box) + themeDark;
        if (viewKey.equals(leftPaneViewKey) && leftPaneView.getVisibility() == View.VISIBLE) {
            syncLeftPaneWindow(activity, box);
            updateLeftPaneEdgeHandle(activity, box);
            return;
        }
        leftPaneViewKey = viewKey;
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(box[2] - box[0], dp(activity, STRIP_DP), Gravity.TOP | Gravity.START);
        lp.leftMargin = box[0];
        lp.topMargin = box[1];
        leftPaneView.setLayoutParams(lp);
        leftPaneView.setVisibility(View.VISIBLE);
        leftPaneView.removeAllViews();
        android.widget.HorizontalScrollView strip = new android.widget.HorizontalScrollView(activity);
        strip.setHorizontalScrollBarEnabled(false);
        strip.setFillViewport(true);
        strip.setBackgroundColor(C_TABBAR);
        LinearLayout row = new LinearLayout(activity);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(activity, 3), 0, dp(activity, 3), 0);
        strip.addView(row, new FrameLayout.LayoutParams(-2, -1));
        LinearLayout pill = tabPill(activity, true);
        pill.setTag("doctab:panel:toolbox");
        View tab = pillTab(activity, documentTab(activity, panelTitle("toolbox"), "@toolbox", true, v -> {
            leftPaneWanted = null;
            leftPaneRechecked.clear();
            updateLeftPane(activity);
        }, v -> closePanelTab(activity, "toolbox")), true);
        pill.addView(tab);
        row.addView(pill);
        leftPaneView.addView(strip, new FrameLayout.LayoutParams(-1, -1));
        View edge = new View(activity);
        edge.setBackgroundColor(C_BORDER);
        leftPaneView.addView(edge, new FrameLayout.LayoutParams(dp(activity, 1), -1, Gravity.END));
        syncLeftPaneWindow(activity, box);
        updateLeftPaneEdgeHandle(activity, box);
    }

    private static void syncLeftPaneWindow(MainActivity activity, int[] box) {
        int[] size = toolSize;
        LorieView view = activity.getLorieView();
        String tab = leftPaneTab(activity);
        if (size == null || view == null || tab == null || !leftPaneOn(activity)) return;
        float dstW = box[2] - box[0] - dp(activity, 1), dstH = box[3] - box[1] - paneHeadH(activity);
        if (dstW < 50 || dstH < 50) return;
        int rows = size.length > 5 ? size[5] : 1;
        boolean railPane = railsShown(activity);
        // Place Toolbox in col 3 row 0 (slot 6) when 2-row tablet strip is active so it never overlaps
        // Terrain Editor (col 2), Output (col 1-2 row 0), or Script (col 3 row 1 when a script is open).
        // (Under the rails each at its own phone slot, within its strip row: the script window has col 3 row 1.)
        int slotIdx = railPane ? panelPlace(tab) : rows > 1 ? 6 : panelPlace("toolbox");
        int x = size[2] + slotIdx / rows * size[3];
        int y = 4 + slotIdx % rows * (size.length > 4 ? size[4] : 0);
        int maxH = railPane && size.length > 4 && size[4] > 0 ? Math.max(300, size[4] - 8)
                : rows > 1 && size.length > 4 && size[4] > 0 ? Math.max(320, rows * size[4] - 16) : 900;
        if (scriptOpen) editorFastUntil = android.os.SystemClock.uptimeMillis() + 3000;
        float density = Math.max(1f, activity.getResources().getDisplayMetrics().density);
        int targetW = Math.round(dstW / (density * 0.85f));
        int baseW = Math.max(280, Math.min(size[3] - 8, targetW));
        int h = Math.min(maxH, Math.max(300, Math.round(baseW * dstH / dstW)));
        int w = Math.max(260, Math.min(size[3] - 8, Math.round(h * dstW / dstH)));
        String names = panelName(tab);
        String key = names + " " + w + " " + h + " " + x + " " + y;
        int[] viewAt = new int[2], base = new int[2];
        view.getLocationInWindow(viewAt);
        FrameLayout frame = chromeRoot(activity);
        if (frame != null) frame.getLocationInWindow(base);
        int left = box[0] - (viewAt[0] - base[0]), top = box[1] + paneHeadH(activity) - (viewAt[1] - base[1]);
        Rect room = new Rect(left, top, left + Math.round(dstW), top + Math.round(dstH));
        if (key.equals(leftPaneWanted)) {
            if (leftPaneSrc != null) placeLeftPaneRegion(activity, room);
            return;
        }
        leftPaneWanted = key;
        if (railPane && leftPaneSrc != null && !names.equals(leftPaneLive)) {
            leftPaneSrc = null;
            applyCrop(activity);
        }
        if (leftPaneSrc != null) {
            // Snap the existing texture to the new width immediately while Studio resizes the X window.
            placeLeftPaneRegion(activity, room);
            applyCrop(activity);
        }
        Runnable placeLeft = () -> {
            if (!key.equals(leftPaneWanted)) return;
            if (railPane) {
                railPlaced.add(tab);
                // Its slot's other panel put away (the Toolbox and the Terrain Editor share one on phones).
                for (String other : LEFT_RAIL)
                    if (!other.equals(tab) && openPanels.contains(other) && panelPlace(other) == slotIdx)
                        PluginMenus.ask("tool hide " + panelName(other));
            }
            if (!leftPaneMade || railPane) {
                leftPaneMade = true;
                syncCombinedFlag();
            }
            int askW = w, askH = Math.min(maxH, h + 18);
            float shape = dstH / dstW;
            org.json.JSONObject r = PluginMenus.ask("tool show " + x + " " + y + " " + askW + " " + askH + " " + names);
            org.json.JSONArray rect = r != null && r.optBoolean("ok") ? r.optJSONArray("rect") : null;
            for (int round = 0; round < 2 && rect != null && rect.length() == 4 && rect.optInt(2) > 100 && rect.optInt(3) > 100; round++) {
                int idealH = Math.round(rect.optInt(2) * shape), off = idealH - rect.optInt(3);
                boolean sizeOff = Math.abs(rect.optInt(2) - askW) > 24 || Math.abs(off) > 4;
                if (!sizeOff) break;
                if (Math.abs(off) > 4) {
                    if (askH + off >= 260 && askH + off <= maxH) {
                        askH += off;
                    } else {
                        int nextW = Math.max(260, Math.min(size[3] - 8, Math.round(rect.optInt(3) / shape)));
                        if (Math.abs(nextW - askW) <= 4 && Math.abs(rect.optInt(2) - askW) <= 24) break;
                        askW = nextW;
                    }
                }
                org.json.JSONObject r2 = PluginMenus.ask("tool size " + x + " " + y + " " + askW + " " + askH + " " + names);
                if (r2 != null && r2.optBoolean("ok") && r2.optJSONArray("rect") != null) {
                    r = r2;
                    rect = r2.optJSONArray("rect");
                } else break;
            }
            int[] got = rect != null && rect.length() == 4 && rect.optInt(0) >= -100 && rect.optInt(2) > 100
                    ? new int[] {rect.optInt(0), rect.optInt(1), rect.optInt(2), rect.optInt(3)} : null;
            String reviveCmd = "tool size " + x + " " + y + " " + askW + " ";
            int reviveH = askH;
            handler.post(() -> {
                if (!key.equals(leftPaneWanted)) return;
                if (got == null) {
                    handler.postDelayed(() -> {
                        if (!activity.isDestroyed() && key.equals(leftPaneWanted)) {
                            leftPaneWanted = null;
                            updateLeftPane(activity);
                        }
                    }, 1000);
                    return;
                }
                TurnCover.placed(tab);
                leftPaneSrc = got;
                placeLeftPaneRegion(activity, room);
                applyCrop(activity);
                if (!names.equals(leftPaneLive)) {   // (brought back into sight: paneRevive)
                    leftPaneLive = names;
                    paneRevive(() -> key.equals(leftPaneWanted), reviveCmd, reviveH, names);
                }
                leftLoader.redraw = reviveCmd == null || reviveH <= 100 ? null
                        : () -> nudgeWindow(() -> key.equals(leftPaneWanted), reviveCmd, reviveH, names);
                if (leftPaneRechecked.add(key)) {
                    for (int delay : new int[] {1200, 4000, 10000}) handler.postDelayed(() -> {
                        if (key.equals(leftPaneWanted) && leftPaneOn(activity)) {
                            leftPaneWanted = null;
                            updateLeftPane(activity);
                        }
                    }, delay);
                }
            });
        };
        // A turn briefly reports portrait dimensions to the rail. Coalesce that first
        // request like the right pane so it cannot block both panes on the Qt thread.
        if (railPane && leftPaneSrc == null)
            handler.postDelayed(() -> {
                if (key.equals(leftPaneWanted)) TOOL_WINDOWS.execute(placeLeft);
            }, 120);
        else TOOL_WINDOWS.execute(placeLeft);
    }

    private static void placeLeftPaneRegion(MainActivity activity, Rect room) {
        int[] src = leftPaneSrc;
        if (src == null || src[2] <= 0 || src[3] <= 0) return;
        float kx = room.width() / (float) src[2], ky = room.height() / (float) src[3];
        if (Math.abs(kx / ky - 1f) <= PANE_FILL_SLACK) {
            leftPaneDst = new Rect(room);
            return;
        }
        float k = Math.min(kx, ky);
        int w = Math.round(src[2] * k), h = Math.round(src[3] * k);
        leftPaneDst = new Rect(room.left + (room.width() - w) / 2, room.top, room.left + (room.width() - w) / 2 + w, room.top + h);
    }

    /** For StudioInput / PluginMenus: left Toolbox pane region {srcX, srcY, srcW, srcH, left, top, right, bottom}. */
    public static int[] leftPaneInput() {
        MainActivity activity = themeActivity;
        int[] src = leftPaneSrc;
        Rect dst = leftPaneDst;
        if (activity == null || src == null || dst == null || !leftPaneRegion || !leftPaneOn(activity)) return null;
        return new int[] {src[0], src[1], src[2], src[3], dst.left, dst.top, dst.right, dst.bottom};
    }

    // ---- Phones on their side: icon rails ---------------------------------------------------------------------------

    /**
     * Phones on their side (the user's pick of six mockups, 2026-12-11: "icon rails", with the tools in the left rail and
     * the scripts in the right): a rail down each edge in place of the document tab strip and the bottom tools row, the
     * room they took given to the panels (the screen is ~270 dp high under the ribbon there).
     * Left: Toolbox, Asset Manager and Terrain Editor, toggles for the left pane, then Select, Move, Scale, Rotate and
     * Box Select. Right: Explorer, Properties and Output, toggles for the right pane, then the documents (the place, the
     * open scripts, Studio Settings and any other panel tab). A lit toggle tapped folds its pane away, the panel still
     * open in Studio (back at once); held, a button offers to close what it shows.
     */
    private static final int RAIL_DP = 44, RAIL_ITEM_DP = 32, RAIL_DOC_DP = 42;
    private static final String[] LEFT_RAIL = {"toolbox", "assets", "terrain"}, RIGHT_RAIL = {"explorer", "properties", "output"};
    private static FrameLayout leftRail, rightRail;
    private static String leftRailKey, rightRailKey;
    private static Boolean lastRailsShown;
    /** What each rail's pane shows (null: folded away). */
    private static String railLeft, railRight = "explorer";
    /** Panels a rail's pane has placed: the app's from then on (fill.py leaves them where they are while open). */
    private static final java.util.Set<String> railPlaced = java.util.Collections.synchronizedSet(new java.util.HashSet<>());
    /** Last valid strip X (toolSize[2]) seen, preserved across transient null toolSize reports. */
    private static int lastStripX = -1;

    private static boolean railMode(Context ctx) {
        return wideBars(ctx) && !Runtime.isTablet(ctx);
    }

    /** The rails are up: a phone on its side, editing, or in a play test while the side's tools and tabs are (the
     *  Server view, or the Client's unfolded: playTabs), as the strip and the tools row are upright. (A test kept the
     *  upright strip, band and tools row on its side until 2026-12-12: Output a strip column wide was stretched
     *  across the screen, the game a sliver between them.) Not while a test starts, nor over the Client's game. */
    private static boolean railsShown(Context ctx) {
        return ctx != null && enabled && !signingIn && railMode(ctx)
                && ((!playReady && !playStarting) || playTabs());
    }

    /** A play test's Client game on a phone on its side, its tools and tabs folded: no rails (the game alone, as
     *  upright), the right pane left as the rail had it, its panel beside the game or closed. (Output was put there
     *  whenever it was open until 2026-12-12: toggled off in the rail, or another tab in front, folding the top bar
     *  brought it back.) */
    private static boolean gamePane(Context ctx) {
        return ctx != null && enabled && !signingIn && uiReady && railMode(ctx) && playReady && !playTabs();
    }

    /** The right pane laid out as the rails have it (no header, its panels at their own slots): the rails up, or
     *  beside the Client's game (gamePane). */
    private static boolean railPaneShown(Context ctx) {
        return railsShown(ctx) || gamePane(ctx);
    }

    private static int railW(Context ctx) {
        return railsShown(ctx) ? dp(ctx, RAIL_DP) : 0;
    }

    /** -1: one of the left rail's panels, 1: the right rail's, 0: neither. */
    private static int railSide(String tab) {
        for (String t : LEFT_RAIL) if (t.equals(tab)) return -1;
        for (String t : RIGHT_RAIL) if (t.equals(tab)) return 1;
        if ("accessory".equals(tab)) return 1;
        return 0;
    }

    /** The side panes' header (their tab strip): none under the rails, which switch them (nor beside the game). */
    private static int paneHeadH(MainActivity activity) {
        return railPaneShown(activity) ? 0 : dp(activity, STRIP_DP);
    }

    /** A rail's toggle tapped: its panel shown in the pane (opened first if closed), or the pane folded if it was. */
    private static void railToggle(MainActivity activity, String panel) {
        if (playStarting && !playReady) return;
        dismissMenus(activity);
        boolean left = railSide(panel) < 0;
        boolean shown = left ? inLeftPane(activity, panel) : inPane(activity, panel);
        if (shown) {
            if (left) railLeft = null; else railRight = null;
            applyPaneInset(activity);
            updateRails(activity);
            return;
        }
        if (!openPanels.contains(panel)) {
            if (left) railLeft = panel; else railRight = panel;
            onPanelButton(activity, panel);   // (opened in Studio; selectTab puts it in its pane)
            return;
        }
        selectTab(activity, panel);
    }

    /** The rails drawn for what is open and shown now (rebuilt only when that changed). */
    private static void updateRails(MainActivity activity) {
        if (android.os.Looper.myLooper() != android.os.Looper.getMainLooper()) {
            handler.post(() -> updateRails(activity));
            return;
        }
        FrameLayout frame = chromeRoot(activity);
        if (frame == null || !railsShown(activity) || activity.isDestroyed()) {
            removeRails();
            return;
        }
        int top = pictureTop(activity);
        boolean dark = !Boolean.FALSE.equals(themeDark);
        boolean view = "view".equals(chromeTab) && !settingsFront();
        // In a play test: the side's tools and panels, as the strip has them then (no scripts, Settings, or the
        // panels Studio's plugins blank while a test runs; the left pane is the editor's alone).
        boolean testing = playReady || playStarting;
        // Left: its panels, then the tools.
        String leftKey = top + "|" + dark + "|" + railLeft + leftPaneOn(activity) + "|" + openPanels + "|" + chromeTool + view
                + "|" + testing;
        if (leftRail == null || leftRail.getParent() != frame || !leftKey.equals(leftRailKey)) {
            Log.w("SDRAIL", "left rail " + leftKey);   // DEBUG
            leftRailKey = leftKey;
            LinearLayout col = railFrame(activity, frame, true, top);
            for (String panel : testing ? new String[0] : LEFT_RAIL) {
                boolean open = openPanels.contains(panel), front = inLeftPane(activity, panel);
                col.addView(railItem(activity, studioIcon(activity, panel), null, panelTitle(panel), open, front, false,
                        v -> railToggle(activity, panel), front ? () -> closePanelTab(activity, panel) : null));
            }
            if (!testing) col.addView(railSeparator(activity));
            for (int i = 0; i < TOOLS.length; i++) {
                final String tool = TOOLS[i];
                col.addView(railItem(activity, studioIcon(activity, tool), null, TOOL_LABELS[i], true,
                        view && tool.equals(chromeTool), true, v -> onTool(activity, tool), null));
            }
        }
        // Right: its panels, then the documents.
        settleTabTapped(null);
        boolean settings = settingsOpen() && !testing, settingsInFront = settings && settingsFront();
        String rightKey = top + "|" + dark + "|" + railRight + paneOn(activity) + paneMerged(activity) + "|" + openPanels + "|" + chromeTab + "|"
                + scriptTabsText + "|" + tabTapped + "|" + placeName + "|" + settings + settingsInFront + settingsKind + "|"
                + dockPanels(activity) + dockFront + "|" + scriptOpen + "|" + testing;
        if (rightRail == null || rightRail.getParent() != frame || !rightKey.equals(rightRailKey)) {
            Log.w("SDRAIL", "right rail " + rightKey);   // DEBUG
            rightRailKey = rightKey;
            LinearLayout col = railFrame(activity, frame, false, top);
            boolean merged = paneMerged(activity);
            // Merged and both open: one group, outlined grey as the strip's pair pill, their fills joined.
            boolean joined = merged && openPanels.contains("explorer") && openPanels.contains("properties");
            LinearLayout pair = null;
            for (String panel : RIGHT_RAIL) {
                boolean open = openPanels.contains(panel), front = inPane(activity, panel);
                // Explorer's and Properties' held toggles: merged into one pane with the divider, or apart again.
                String peer = "explorer".equals(panel) ? "properties" : "explorer";
                String more = !pairTab(panel) ? null : merged ? "Unmerge Explorer and Properties" : "Merge with " + panelTitle(peer);
                View item = railItem(activity, studioIcon(activity, panel), null, panelTitle(panel), open, front, false,
                        v -> railToggle(activity, panel), front ? () -> closePanelTab(activity, panel) : null,
                        more, more == null ? null : () -> setPaneMerged(activity, panel, !merged));
                if (!joined || !pairTab(panel)) {
                    col.addView(item);
                    continue;
                }
                if (pair == null) {
                    pair = railPair(activity);
                    col.addView(pair);
                }
                ((LinearLayout.LayoutParams) item.getLayoutParams()).setMargins(0, 0, 0, 0);
                pair.addView(item);
            }
            if (pair != null && pair.getChildCount() == 2) joinFills(activity, pair.getChildAt(0), pair.getChildAt(1), true);
            if (!testing && openPanels.contains("accessory")) {
                col.addView(railItem(activity, studioIcon(activity, "accessory"), null, dockTitle("accessory"),
                        true, inPane(activity, "accessory"), false, v -> railToggle(activity, "accessory"),
                        () -> closePanelTab(activity, "accessory")));
            }
            col.addView(railSeparator(activity));
            addRailDocuments(activity, col, settings, settingsInFront);
        }
    }

    /** The script tab last tapped forgotten once Studio reports it in front (or after a while): Studio's own report
     *  from then on. (The strip did this; under the rails there is none, and the place stayed unlit after a script's
     *  tab closed.) */
    private static void settleTabTapped(org.json.JSONArray tabs) {
        if (tabTapped != null && android.os.SystemClock.uptimeMillis() > tabTappedUntil) tabTapped = null;
        if (tabTapped == null) return;
        if (tabs == null) {
            try {
                tabs = scriptTabsText != null ? new org.json.JSONArray(scriptTabsText) : new org.json.JSONArray();
            } catch (org.json.JSONException e) {
                tabs = new org.json.JSONArray();
            }
        }
        String reported = "";
        for (int i = 0; i < tabs.length(); i++)
            if (tabs.optJSONObject(i) != null && tabs.optJSONObject(i).optBoolean("active"))
                reported = tabs.optJSONObject(i).optString("id");
        if (reported.equals(tabTapped)) tabTapped = null;
    }

    /** The documents in the right rail, as the tab strip has them: the place, Studio Settings, the scripts, then the
     *  other panels' tabs (the Assistant, Plugins; the band's Animation Editor and Accessory Fitting Tool). */
    private static void addRailDocuments(MainActivity activity, LinearLayout col, boolean settings, boolean settingsInFront) {
        org.json.JSONArray tabs = null;
        try {
            if (scriptTabsText != null) tabs = new org.json.JSONArray(scriptTabsText);
        } catch (org.json.JSONException e) {
            tabs = null;
        }
        // (In a play test its scripts are the edit DataModel's: not listed, as the strip leaves them out then.)
        boolean testing = playReady || playStarting;
        if (tabs == null || testing) tabs = new org.json.JSONArray();
        boolean scriptShown = false;
        for (int i = 0; i < tabs.length(); i++)
            scriptShown |= tabs.optJSONObject(i) != null && tabs.optJSONObject(i).optBoolean("active");
        if (tabTapped != null && !testing) scriptShown = !tabTapped.isEmpty();
        final boolean fromScript = scriptShown;
        boolean onDocument = !isPanelTab(chromeTab) && !settingsInFront;
        View.OnClickListener openPlace = v -> {
            leaveSettings(activity);
            if (!onDocument || !"view".equals(chromeTab)) selectTab(activity, "view");
            if (!testing && (fromScript || scriptOpen) && (editorCrop != null || editorPending)) {
                sendCommand(activity, editorCrop == null ? "viewtab -1 -1" : "viewtab " + editorCrop[0] + " " + editorCrop[1]);
                tapTab(activity, "");
                showDocumentNow(activity, false);
            }
        };
        col.addView(railItem(activity, sharedIcon(activity, "InsertableObjects/Dark/Standard/Place"), "Place",
                placeName != null ? placeName : "Place", true, onDocument && !scriptShown, false, openPlace, null));
        if (settings) {
            String name = "assistant".equals(settingsKind) ? "Assistant Settings"
                    : settingsKind == null || "studio".equals(settingsKind) ? "Studio Settings" : settingsKind;
            // A dialog shown as this tab goes by its own short name under its icon (Color, Upload, Publish).
            String label = "Beta Features".equals(settingsKind) ? "Beta"
                    : "assistant".equals(settingsKind) ? "Assistant"
                    : !name.equals(settingsKind) || name.length() > 8 ? "Settings" : name;
            col.addView(railItem(activity, studioIcon(activity,
                    "assistant".equals(settingsKind) ? "assistant" : "Upload".equals(settingsKind) ? "upload" : "settings"),
                    label, name, true, settingsInFront, false, v -> frontSettings(activity), () -> closeSettings(activity)));
        }
        for (int i = 0; i < tabs.length(); i++) {
            org.json.JSONObject t = tabs.optJSONObject(i);
            if (t == null) continue;
            String id = t.optString("id"), name = t.optString("name");
            boolean active = tabTapped != null ? id.equals(tabTapped) : t.optBoolean("active");
            if (active) lastScriptTab = id;
            Bitmap icon = sharedIcon(activity, "InsertableObjects/Dark/Standard/" + t.optString("class"));
            if (icon == null) icon = sharedIcon(activity, "InsertableObjects/Dark/Standard/Script");
            col.addView(railItem(activity, icon, name, name, true, active && onDocument, false, v -> {
                leaveSettings(activity);
                if (!onDocument) selectTab(activity, "view");
                sendCommand(activity, "scripttab " + id);
                tapTab(activity, id);
                if (editorCrop != null) showDocumentNow(activity, true);
            }, () -> sendCommand(activity, "closetab " + id)));
        }
        for (String panel : new java.util.ArrayList<>(openPanels)) {
            if (railSide(panel) != 0 || (testing && disabledInPlay(panel))) continue;
            boolean band = dockPanelNow(activity, panel);
            boolean front = band ? panel.equals(dockShown(activity)) && onDocument && !scriptShown : panel.equals(chromeTab);
            col.addView(railItem(activity, studioIcon(activity, panel), band ? dockTitle(panel) : panelTitle(panel),
                    band ? dockTitle(panel) : panelTitle(panel), true, front, false, v -> {
                        leaveSettings(activity);
                        if (band) {
                            dockFront = panel;
                            openPlace.onClick(v);
                            dockChanged(activity);
                        } else if (!panel.equals(chromeTab)) {
                            selectTab(activity, panel);
                        }
                    }, () -> closePanelTab(activity, panel)));
        }
    }

    /** A rail's frame down one edge under the ribbon (a column that scrolls when the ribbon leaves too little room). */
    private static LinearLayout railFrame(MainActivity activity, FrameLayout frame, boolean left, int top) {
        FrameLayout rail = left ? leftRail : rightRail;
        if (rail == null || rail.getParent() != frame) {
            if (rail != null && rail.getParent() instanceof ViewGroup) ((ViewGroup) rail.getParent()).removeView(rail);
            rail = new FrameLayout(activity);
            rail.setClickable(true);   // (the picture under it never takes its touches)
            rail.setElevation(dp(activity, 2));
            frame.addView(rail, new FrameLayout.LayoutParams(1, 1));
            if (left) leftRail = rail; else rightRail = rail;
        }
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(dp(activity, RAIL_DP), -1,
                Gravity.TOP | (left ? Gravity.START : Gravity.END));
        lp.topMargin = top;
        rail.setLayoutParams(lp);
        rail.removeAllViews();
        rail.setBackgroundColor(C_MAIN);
        android.widget.ScrollView scroll = new android.widget.ScrollView(activity);
        scroll.setVerticalScrollBarEnabled(false);
        scroll.setOverScrollMode(View.OVER_SCROLL_NEVER);
        LinearLayout col = new LinearLayout(activity);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setPadding(0, dp(activity, 3), 0, dp(activity, 3));
        scroll.addView(col, new FrameLayout.LayoutParams(-1, -2));
        rail.addView(scroll, new FrameLayout.LayoutParams(-1, -1));
        View edge = new View(activity);
        edge.setBackgroundColor(C_BORDER);
        rail.addView(edge, new FrameLayout.LayoutParams(dp(activity, 1), -1, left ? Gravity.END : Gravity.START));
        return col;
    }

    /** The right rail's group for merged Explorer and Properties: the strip's pill (grey outline), upright. */
    private static LinearLayout railPair(MainActivity activity) {
        LinearLayout group = new LinearLayout(activity);
        group.setOrientation(LinearLayout.VERTICAL);
        group.setPadding(dp(activity, 2), dp(activity, 2), dp(activity, 2), dp(activity, 2));
        setPillLook(activity, group, false);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
        lp.setMargins(dp(activity, 4), 0, dp(activity, 4), dp(activity, 2));
        group.setLayoutParams(lp);
        return group;
    }

    /** Two buttons touching in one group (combined Explorer and Properties): their fills one shape, rounded only on
     *  the group's outer corners. (Each rounded on its own, the pill showed through a dark notch between them.) */
    private static void joinFills(MainActivity activity, View first, View second, boolean stacked) {
        float r = dp(activity, 5);
        fillCorners(first, stacked ? new float[] {r, r, r, r, 0, 0, 0, 0} : new float[] {r, r, 0, 0, 0, 0, r, r});
        fillCorners(second, stacked ? new float[] {0, 0, 0, 0, r, r, r, r} : new float[] {0, 0, r, r, r, r, 0, 0});
    }

    /** A button's fill (under its ripple) given these corner radii (top-left, top-right, bottom-right, bottom-left). */
    private static void fillCorners(View button, float[] radii) {
        android.graphics.drawable.Drawable bg = button.getBackground();
        if (bg instanceof RippleDrawable && ((RippleDrawable) bg).getNumberOfLayers() > 0
                && ((RippleDrawable) bg).getDrawable(0) instanceof GradientDrawable)
            ((GradientDrawable) ((RippleDrawable) bg).getDrawable(0)).setCornerRadii(radii);
    }

    private static View railSeparator(MainActivity activity) {
        View sep = new View(activity);
        sep.setBackgroundColor(!Boolean.FALSE.equals(themeDark) ? 0x38ffffff : 0x24000000);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, dp(activity, 1));
        lp.setMargins(dp(activity, 9), dp(activity, 4), dp(activity, 9), dp(activity, 4));
        sep.setLayoutParams(lp);
        return sep;
    }

    /** One rail button: an icon (filled while FRONT, dimmed while closed), a document's name under it. A TOOL is lit as
     *  the ribbon lights its tools. Held, CLOSE (if any) is offered. */
    private static View railItem(MainActivity activity, Bitmap icon, String label, String name, boolean open, boolean front,
                                 boolean tool, View.OnClickListener tap, Runnable close) {
        return railItem(activity, icon, label, name, open, front, tool, tap, close, null, null);
    }

    /** As above, MORE (named MORE_LABEL) offered under Close when held. */
    private static View railItem(MainActivity activity, Bitmap icon, String label, String name, boolean open, boolean front,
                                 boolean tool, View.OnClickListener tap, Runnable close, String moreLabel, Runnable more) {
        boolean dark = !Boolean.FALSE.equals(themeDark);
        LinearLayout cell = new LinearLayout(activity);
        cell.setOrientation(LinearLayout.VERTICAL);
        cell.setGravity(Gravity.CENTER);
        cell.setClickable(true);
        ImageView glyph = new ImageView(activity);
        if (icon != null) glyph.setImageBitmap(icon);
        glyph.setScaleType(ImageView.ScaleType.FIT_CENTER);
        glyph.setAlpha(open ? 1f : 0.45f);
        int s = dp(activity, label != null ? 18 : 21);
        cell.addView(glyph, new LinearLayout.LayoutParams(s, s));
        if (label != null) {
            TextView text = classicText(activity, label, 9, front ? C_TAB_TEXT_SELECTED : C_TAB_TEXT);
            text.setSingleLine(true);
            text.setEllipsize(android.text.TextUtils.TruncateAt.END);
            text.setGravity(Gravity.CENTER);
            text.setIncludeFontPadding(false);
            LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(-1, -2);
            tlp.topMargin = dp(activity, 2);
            cell.addView(text, tlp);
        }
        GradientDrawable fill = new GradientDrawable();
        if (tool) {
            fill.setColor(front ? C_BUTTON_SELECTED : 0);
            if (front) fill.setStroke(dp(activity, 1), C_BUTTON_BORDER);
        } else {
            fill.setColor(front ? (dark ? 0xff3d4f5c : 0xffd6e8f5) : 0);
        }
        fill.setCornerRadius(dp(activity, 5));
        cell.setBackground(new RippleDrawable(ColorStateList.valueOf(RIPPLE), fill, null));
        cell.setContentDescription(name + (front ? ", shown" : open ? "" : ", closed"));
        cell.setOnClickListener(tap);
        if (close != null || more != null) cell.setOnLongClickListener(v -> {
            android.widget.PopupMenu menu = new android.widget.PopupMenu(activity, v);
            if (close != null) menu.getMenu().add(0, 1, 0, "Close " + name);
            if (more != null) menu.getMenu().add(0, 2, 1, moreLabel);
            menu.setOnMenuItemClickListener(item -> {
                if (item.getItemId() == 2 && more != null) more.run();
                else if (close != null) close.run();
                return true;
            });
            menu.show();
            return true;
        });
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, dp(activity, label != null ? RAIL_DOC_DP : RAIL_ITEM_DP));
        lp.setMargins(dp(activity, 4), 0, dp(activity, 4), dp(activity, label != null ? 2 : 0));
        cell.setLayoutParams(lp);
        return cell;
    }

    private static void removeRails() {
        for (View r : new View[] {leftRail, rightRail})
            if (r != null && r.getParent() instanceof ViewGroup) ((ViewGroup) r.getParent()).removeView(r);
        leftRail = rightRail = null;
        leftRailKey = rightRailKey = null;
    }

    /** The picture's right and left sides given to the side panes (or back), the main tabs fitted between them. */
    private static void applyPaneInset(MainActivity activity) {
        // (Called from applyToolsInset, which also runs on the app's watcher threads: the pane's views are added and
        // removed here, and changed off the main thread during a layout that crashed the app as a play test began.)
        if (android.os.Looper.myLooper() != android.os.Looper.getMainLooper()) {
            handler.post(() -> applyPaneInset(activity));
            return;
        }
        // A portrait panel becomes a rail selection, never a second copy in the middle.
        if (!pinnedEdit && railsShown(activity) && railSide(chromeTab) != 0 && openPanels.contains(chromeTab)) {
            if (railSide(chromeTab) < 0) railLeft = chromeTab;
            else railRight = paneTab = chromeTab;
            chromeTab = "view";
            sendCommand(activity, "tab:view");
        }
        boolean on = paneOn(activity);
        boolean leftOn = leftPaneOn(activity);
        boolean reserve = paneReserved(activity);
        boolean leftReserve = leftPaneReserved(activity);
        LorieView view = activity.getLorieView();
        if (view == null) return;
        int rail = railW(activity);
        int want = (reserve ? paneWidth(activity) : 0) + rail;
        int leftWant = (leftReserve ? leftPaneWidth(activity) : 0) + rail;
        boolean rails = railsShown(activity);
        if (lastRailsShown == null || lastRailsShown != rails) {   // (the strip and the tools row away or back)
            Log.w("SDRAIL", "rails " + rails);   // DEBUG
            lastRailsShown = rails;
            handler.post(() -> {
                if (activity.isDestroyed()) return;
                updateTabStrip(activity);
                refreshChrome(activity);
            });
        }
        if (railsShown(activity) && "accessory".equals(dockFront) && openPanels.contains("accessory")
                && !playReady && !playStarting) {
            // Rotating from portrait with Accessory Fitting Tool active moves it straight into the right side pane.
            dockFront = null;
            railRight = paneTab = "accessory";
        }
        if ((on && (pairTab(chromeTab) || "terrain".equals(chromeTab) || "accessory".equals(chromeTab)
                || "comments".equals(chromeTab) || "output".equals(chromeTab)) && inPane(activity, chromeTab))
                || (leftOn && inLeftPane(activity, chromeTab))) {   // (its window is the pane's now)
            chromeTab = "view";
            sendCommand(activity, "tab:view");
        }
        // Publish ownership before the narrower viewport triggers a simulator refit.
        if (rails && ("accessory".equals(railRight) || railPlaced.contains("accessory")))
            syncCombinedFlag();
        boolean changed = false;
        if (view.getExtraRightInset() != want) {
            view.setExtraRightInset(want);
            if (!on) paneOff(activity);
            changed = true;
        } else if (!on && paneMade) {
            paneOff(activity);   // (under the rails the inset can stay as it was: the rail's alone)
        }
        if (view.getExtraLeftInset() != leftWant) {
            view.setExtraLeftInset(leftWant);
            if (!leftOn) leftPaneOff(activity);
            changed = true;
        } else if (!leftOn && leftPaneMade) {
            leftPaneOff(activity);
        }
        if (changed) {
            if (tabStrip != null && tabStrip.getLayoutParams() instanceof FrameLayout.LayoutParams) {
                FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) tabStrip.getLayoutParams();
                lp.leftMargin = leftWant;
                lp.rightMargin = want;
                tabStrip.setLayoutParams(lp);
            }
            tabStripKey = null;
            applyMode(activity);
            applyCrop(activity);
        }
        // (The middle's Assistant back in its own column before the left pane shows Toolbox or Terrain beside it, and
        // wider again when it no longer does: syncToolWindow's phoneCenter.)
        if (railsShown(activity) && isPanelTab(chromeTab)) syncToolWindow(activity);
        updatePane(activity);
        updateLeftPane(activity);
        updateRails(activity);
    }

    /** The pane gone (upright, or its last tab moved out): its panels fill.py's to place again, apart unless the main
     *  tabs have them combined. */
    private static void paneOff(MainActivity activity) {
        Log.w("SDRAIL", "paneOff on=" + paneOn(activity) + " ui=" + uiReady + " open=" + paneOpen(activity) + " rails=" + railsShown(activity), new Throwable());   // DEBUG
        paneSrc = null;
        paneDst = null;
        paneWanted = null;
        paneLive = null;   // (its windows put off the screen: revived when shown again)
        paneAskH = 0;
        paneSplitDragging = false;
        paneSplitSyncing = false;
        if (paneMade) {
            // Transfer the shared window to the portrait tabs before handing any slots
            // back to fill.py. Parking Properties separately undocks it through the main
            // window, resizing the viewport on both this turn and the next one.
            combinedMade = paneCombinedMade && (combinedShown(activity) || (pinnedEdit && pairTab(chromeTab)));
            paneMade = false;
            syncCombinedFlag();
            if (paneCombinedMade && !combinedMade) {
                paneCombinedMade = false;
                int[] size = toolSize;
                if (size != null) {
                    int place = panelPlace("properties"), rows = size.length > 5 ? size[5] : 1;
                    int x = size[2] + place / rows * size[3], y = 4 + place % rows * (size.length > 4 ? size[4] : 0);
                    boolean keepProperties = openPanels.contains("properties");
                    TOOL_WINDOWS.execute(() -> {
                        PluginMenus.ask("tool split " + x + " " + y + " " + size[0] + " "
                                + size[1] + " " + panelName("properties"));
                        if (!keepProperties) PluginMenus.ask("tool hide " + panelName("properties"));
                    });
                }
            }
            paneCombinedMade = false;
            toolRects.clear();
            toolWanted = null;
            applyMode(activity);
        }
        if (paneView != null) paneView.setVisibility(View.GONE);
        if (paneEdgeHandle != null) paneEdgeHandle.setVisibility(View.GONE);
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
        top = paneContentTop(activity, frame, top);
        int bottom = viewAt[1] - base[1] + area.bottom + toolsBand(activity);
        int right = frame.getWidth() - railW(activity);
        return new int[] {right - paneWidth(activity), top, right, bottom};
    }

    /** The native pane edges sit above the X surface, including any prompt drawn on it. */
    private static boolean paneHiddenForTab;
    private static boolean restoringPane;

    public static boolean colorFront() {
        return settingsFront() && "Color".equals(settingsKind);
    }

    private static boolean tabOverPane() {
        return settingsFront() && !colorFront();
    }

    /** A dialog is drawn where the side panes are (a card, or a settings tab as wide as the screen): the panes and
     *  their drag handles away. Not Select Color's tab: the panes stay beside it, and so do their handles. */
    private static boolean dialogOverPanes() {
        return dialogRegion && !colorFront();
    }

    private static void hidePaneChrome() {
        for (View v : new View[] {paneView, paneEdgeHandle, leftPaneView, leftPaneEdgeHandle}) {
            if (v != null && v.getVisibility() != View.GONE) {
                v.setVisibility(View.GONE);
                paneHiddenForTab = true;
            }
        }
    }

    private static void paneUnderTab(MainActivity activity) {
        activity.runOnUiThread(() -> {
            if (tabOverPane() || dialogOverPanes()) {
                hidePaneChrome();
            } else if (paneHiddenForTab) {
                paneHiddenForTab = false;
                // The ribbon inset changes on the next layout. Keep the current native
                // size until then, otherwise Explorer goes tall and immediately short again.
                restoringPane = true;
                handler.postDelayed(() -> {
                    restoringPane = false;
                    if (activity.isDestroyed() || tabOverPane() || dialogOverPanes()) return;
                    paneViewKey = null;
                    updatePane(activity);
                    updateLeftPane(activity);
                }, 100);
            }
        });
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
            if (paneEdgeHandle != null && paneEdgeHandle.getVisibility() != View.GONE) paneEdgeHandle.setVisibility(View.GONE);
            return;
        }
        if (tabOverPane() || dialogOverPanes()) {
            hidePaneChrome();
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
        if (railPaneShown(activity)) {
            // The right rail switches it: no header, the panel from the pane's top. Only the line down its left edge
            // (the 1 dp the picture leaves for it was a black line against the 3D view without it).
            String railKey = "rail " + java.util.Arrays.toString(box) + themeDark;
            if (!railKey.equals(paneViewKey) || paneView.getVisibility() != View.VISIBLE) {
                paneViewKey = railKey;
                paneView.removeAllViews();
                FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(dp(activity, 1), box[3] - box[1], Gravity.TOP | Gravity.START);
                lp.leftMargin = box[0];
                lp.topMargin = box[1];
                paneView.setLayoutParams(lp);
                paneView.setBackgroundColor(C_BORDER);
                paneView.setVisibility(View.VISIBLE);
            }
            syncPaneWindow(activity, box);
            updatePaneEdgeHandle(activity, box);
            return;
        }
        String viewKey = java.util.Arrays.toString(box) + open0 + paneTab + themeDark;
        if (paneDragView != null || (viewKey.equals(paneViewKey) && paneView.getVisibility() == View.VISIBLE)) {
            syncPaneWindow(activity, box);
            updatePaneEdgeHandle(activity, box);
            return;
        }
        paneViewKey = viewKey;
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(box[2] - box[0], dp(activity, STRIP_DP), Gravity.TOP | Gravity.START);
        lp.leftMargin = box[0];
        lp.topMargin = box[1];
        paneView.setLayoutParams(lp);
        paneView.setVisibility(View.VISIBLE);
        paneView.removeAllViews();
        paneView.setBackground(null);   // (the rails' edge line, if it was that)
        // Its tab strip (the panels' window is the region under it), a line down its left edge.
        android.widget.HorizontalScrollView strip = new android.widget.HorizontalScrollView(activity);
        strip.setHorizontalScrollBarEnabled(false);
        strip.setFillViewport(true);
        strip.setBackgroundColor(C_TABBAR);
        LinearLayout row = new LinearLayout(activity);
        row.setOrientation(LinearLayout.HORIZONTAL);
        boolean tabletPane = wideTablet(activity);
        if (tabletPane) {
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setPadding(dp(activity, 3), 0, dp(activity, 3), 0);
        }
        strip.addView(row, new FrameLayout.LayoutParams(-2, -1));
        java.util.List<String> open = paneOpen(activity);
        if (!open.contains(paneTab)) paneTab = open.get(0);
        boolean pairOpen = open.contains("explorer") && open.contains("properties");
        boolean showingPair = pairOpen && pairTab(paneTab) && paneStacks(box, activity);
        boolean compact = open.size() >= 3 && !tabletPane;
        boolean dark = !Boolean.FALSE.equals(themeDark);
        LinearLayout pairPill = null;
        for (int idx = 0; idx < open.size(); idx++) {
            String panel = open.get(idx);
            boolean activeTab = showingPair ? pairTab(panel) : panel.equals(paneTab);
            View tab;
            if (compact) {
                tab = panelToggle(activity, panel, true, activeTab, v -> {
                    if (activeTab && !(showingPair && pairTab(panel))) {
                        closePanelTab(activity, panel);
                        return;
                    }
                    paneTab = panel;
                    paneWanted = null;
                    paneRechecked.clear();
                    updatePane(activity);
                });
                tab.setTag("doctab:panel:" + panel);
                if (pairTab(panel)) paneDraggable(activity, tab, panel);
                if (showingPair && pairTab(panel)) {
                    if (pairPill == null) {
                        pairPill = tabPill(activity, true);
                        row.addView(pairPill);
                    }
                    pairPill.addView(pillTab(activity, tab, true));
                } else {
                    LinearLayout pill = tabPill(activity, activeTab);
                    pill.addView(pillTab(activity, tab, activeTab));
                    row.addView(pill);
                }
            } else if (tabletPane) {
                boolean pairMember = pairOpen && pairTab(panel) && paneStacks(box, activity);
                tab = pillTab(activity, documentTab(activity, "terrain".equals(panel) ? "Terrain"
                        : "accessory".equals(panel) ? "Accessory" : panelTitle(panel),
                        "@" + panel, activeTab, v -> {
                            paneTab = panel;
                            paneWanted = null;
                            paneRechecked.clear();
                            updatePane(activity);
                        }, v -> closePanelTab(activity, panel)), activeTab);
                tab.setTag("doctab:panel:" + panel);
                if (pairTab(panel)) paneDraggable(activity, tab, panel);
                if (pairMember) {
                    if (pairPill == null) {
                        pairPill = tabPill(activity, showingPair);
                        pairPill.setTag("group:pane:pair");
                        row.addView(pairPill);
                    } else {
                        View sep = new View(activity);
                        sep.setBackgroundColor(dark ? 0x38ffffff : 0x24000000);
                        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(dp(activity, 1), -1);
                        slp.setMargins(dp(activity, 2), dp(activity, 5), dp(activity, 2), dp(activity, 5));
                        pairPill.addView(sep, slp);
                    }
                    pairPill.addView(tab);
                } else {
                    LinearLayout pill = tabPill(activity, activeTab);
                    pill.addView(tab);
                    row.addView(pill);
                }
            } else {
                tab = documentTab(activity, "terrain".equals(panel) ? "Terrain"
                        : "accessory".equals(panel) ? "Accessory" : panelTitle(panel), "@" + panel, activeTab, v -> {
                    paneTab = panel;
                    paneWanted = null;
                    paneRechecked.clear();
                    updatePane(activity);
                }, v -> closePanelTab(activity, panel));
                if (showingPair && pairTab(panel)) applyTabLook(activity, tab, activeTab, "explorer".equals(panel) ? 1 : 2);
                tab.setTag("doctab:panel:" + panel);
                if (pairTab(panel)) paneDraggable(activity, tab, panel);
                row.addView(tab);
            }
        }
        paneView.addView(strip, new FrameLayout.LayoutParams(-1, -1));
        View edge = new View(activity);
        edge.setBackgroundColor(C_BORDER);
        paneView.addView(edge, new FrameLayout.LayoutParams(dp(activity, 1), -1, Gravity.START));
        final String activePaneTag = "doctab:panel:" + paneTab;
        strip.post(() -> {
            View activeView = row.findViewWithTag(activePaneTag);
            if (activeView != null) {
                int x = activeView.getLeft();
                android.view.ViewParent p = activeView.getParent();
                if (p instanceof View && p != row) x += ((View) p).getLeft();
                int w = activeView.getWidth();
                int sw = strip.getWidth();
                if (sw > 0 && (x < strip.getScrollX() || x + w > strip.getScrollX() + sw)) {
                    strip.smoothScrollTo(Math.max(0, x + w - sw + dp(activity, 8)), 0);
                }
            }
        });
        syncPaneWindow(activity, box);
        updatePaneEdgeHandle(activity, box);
    }

    /** Explorer and Properties stacked in the pane (one window, "tool combine") only when it is taller than wide:
     *  in a turned phone's low pane Qt kept the pair at least PANE_X_MIN_H tall, so the window came out ~620 wide and
     *  was shown ~1.2x, text ~6 dp (POCO, 2026-11-29). There one is shown at a time, its pane tab switching them.
     *  Under the rails both are in the pane only merged (paneOpen), and stacked then: the window is no wider than
     *  its strip column there, so it is made lower instead, to the pane's shape (PANE_RAIL_MIN_H). */
    private static boolean paneStacksNow(MainActivity activity) {
        int[] box = paneBox(activity);
        return box == null || paneStacks(box, activity);
    }

    private static boolean paneStacks(int[] box, MainActivity activity) {
        if (railPaneShown(activity)) return true;
        float w = box[2] - box[0] - dp(activity, 1), h = box[3] - box[1] - paneHeadH(activity);
        return h >= w * 1.1f;
    }

    /** What the DLL's answer leaves out of the size asked for, by panel name: {width, height} (on phones the title bar
     *  and the frame). The first ask for a new pane is made the pane's shape with it: asked at the plain size first,
     *  then again shaped, each pane change and its recheck had Explorer resized twice within a third of a second. */
    private static final java.util.Map<String, int[]> paneChrome = new java.util.concurrent.ConcurrentHashMap<>();
    /** The pane keys whose window has had its settling resize (paneSettle). */
    private static final java.util.Set<String> paneSettled = new java.util.HashSet<>();

    /**
     * Explorer resized once more, a pixel taller and back, once its pane has been quiet a moment. Studio's Explorer
     * (a Luau widget) was at times left redrawing itself over and over by the pane's resizes: its scroll bar, its rows'
     * width, or its bottom rows flipped about twice a second until it was next resized (POCO, 2026-12-11: the pane
     * widened past a point and narrowed again, and after rotating). The same size asked again changes nothing; a
     * pixel taller and back, each on its own, stopped it every time, and the app's picture of it does not move.
     */
    private static void paneSettle(String key, int x, int y, int w, int h, String names) {
        nudgeWindow(() -> key.equals(paneWanted), "tool size " + x + " " + y + " " + w + " ", h, names);
    }

    /**
     * NAMES' window (CMD: the ask that placed it, up to its height) a pixel taller and back, each on its own, while
     * CURRENT holds. Studio redraws a Luau panel's window (Explorer, Properties, the Toolbox...) only when it is
     * resized, not when the same size is asked again (paneSettle, paneRevive).
     */
    private static void nudgeWindow(java.util.function.BooleanSupplier current, String cmd, int h, String names) {
        TOOL_WINDOWS.execute(() -> {
            if (!current.getAsBoolean()) return;
            PluginMenus.ask(cmd + (h + 1) + " " + names);
            try {
                Thread.sleep(700);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            // (Back to its size even if the pane changed meanwhile: its next ask is queued behind this one.)
            PluginMenus.ask(cmd + h + " " + names);
        });
    }

    /** The panels each side pane last brought into sight (their names), null after it was put away: a panel it shows
     *  again since had its window off the screen meanwhile, and is revived (paneRevive). */
    private static String paneLive, leftPaneLive;

    /**
     * A side pane's panel back from off the screen ("tool hide" puts its window ~28000 px away while the pane is
     * folded, upright, or showing another tab) drawn again, a moment after it is shown: nudgeWindow. Studio's engine
     * draws these Luau panels itself, and one it had to redraw while away (a hover ending as a finger went to the 3D
     * view, the Server's tree changing in a play test) came back a still frame for good: it took taps and scrolls,
     * Properties followed them, but its picture never changed until it was resized or the test switched sides
     * (POCO, 2026-12-12: Explorer in a test's Server view, after a turn, the pane folded and opened, or a tab
     * switched). Not Output: a Qt widget, it draws itself.
     */
    private static void paneRevive(java.util.function.BooleanSupplier current, String cmd, int h, String names) {
        if (cmd == null || h <= 100 || names.equals(panelName("output"))) return;
        handler.postDelayed(() -> nudgeWindow(current, cmd, h, names), 400);
    }

    /** The pane's panels' window: the pane's shape at Explorer's place (or Terrain Editor's slot when selected). */
    private static void syncPaneWindow(MainActivity activity, int[] box) {
        if (paneHiddenForTab || restoringPane || tabOverPane()) return;
        int[] size = toolSize;
        LorieView view = activity.getLorieView();
        if (size == null || view == null) return;
        java.util.List<String> open = paneOpen(activity);
        if (open.isEmpty()) return;
        if (!open.contains(paneTab)) paneTab = open.get(0);
        boolean pairOpen = open.contains("explorer") && open.contains("properties");
        boolean tablet = wideTablet(activity);   // (phones keep the side pane's fixed X sizes)
        boolean isAccessory = "accessory".equals(paneTab);
        boolean isTerrain = "terrain".equals(paneTab) || ("comments".equals(paneTab) && tablet);
        float dstW = box[2] - box[0] - dp(activity, 1), dstH = box[3] - box[1] - paneHeadH(activity);
        if (dstW < 50 || dstH < 50) return;
        boolean both = pairOpen && pairTab(paneTab) && paneStacks(box, activity);
        String names = both ? panelName("explorer") + "|" + panelName("properties") : panelName(paneTab);
        int rows = size.length > 5 ? size[5] : 1;
        // (Explorer or Properties alone, the pair split: each at its own slot, so the other one is never under it.)
        boolean railPane = railPaneShown(activity);
        int slotIdx = both ? 0 : isTerrain || isAccessory || railPane || pairOpen ? panelPlace(paneTab) : 0;   // (both: Explorer's place)
        int x = size[2] + slotIdx / rows * size[3];
        int y0 = 4 + slotIdx % rows * (size.length > 4 ? size[4] : 0);
        int maxH0 = 1200;
        // (Under the rails Output is in the pane too, at its slot in the next column: each kept inside its own.)
        int baseW = isTerrain ? 480 : isAccessory ? Math.min(400, size[3] - 8)
                : railPane ? Math.min(PANE_X_WIDTH, size[3] - 8) : PANE_X_WIDTH;
        // Under the rails the pair's window is no wider than its strip column: held to PANE_X_MIN_H it came out
        // taller than the pane's shape (342x394 for a 652x730 pane, POCO), and showed a black band down each side.
        // Its height follows the pane's shape there instead (Qt keeps it under 400 already: the strip's row).
        final int pairMinH = railPane ? PANE_RAIL_MIN_H : PANE_X_MIN_H;
        if (!tablet && (both || "explorer".equals(paneTab)))
            baseW = Math.max(260, Math.min(baseW, phoneExplorerWidth(activity, dstW)));
        int h0 = Math.max(both ? pairMinH : 300, Math.round(baseW * dstH / dstW));
        int w0 = Math.max(baseW, Math.min(size[3] - 8, Math.round(h0 * dstW / dstH)));
        int font0 = 0;
        if (tablet) {
            // On 2-row tablet strips, start Terrain Editor right below Output's top band (y = 360) so it gets
            // ~920 px of vertical room instead of 632 px and renders at crisp ~1:1 tablet scale without wrapping.
            if ((isTerrain || isAccessory) && rows > 1 && size.length > 4 && size[4] > 400) y0 = Math.min(360, size[4]);
            if (rows > 1 && size.length > 4 && size[4] > 0) maxH0 = Math.max(320, rows * size[4] - y0 - 12);
            float density = Math.max(1f, activity.getResources().getDisplayMetrics().density);
            baseW = isTerrain || isAccessory
                    ? Math.max(280, Math.min(size[3] - 8, Math.round(dstW / (density * 0.90f))))
                    : Math.max(260, Math.min(size[3] - 8, Math.round(dstW / density)));
            int rawH = Math.max(both ? PANE_X_MIN_H : 300, Math.round(baseW * dstH / dstW));
            h0 = Math.min(rawH, maxH0);
            w0 = isTerrain || isAccessory
                    ? Math.max(280, Math.min(size[3] - 8, Math.round(h0 * dstW / dstH)))
                    : Math.max(260, Math.min(size[3] - 8, Math.round(h0 * dstW / dstH)));
            // Size Properties text to ~12 dp in the side pane so labels and values are easy to read and tap.
            if ((both || "properties".equals(paneTab)) && dstW > 100)
                font0 = Math.max(10, Math.min(18, Math.round(12.0f * density * w0 / dstW)));
        }
        if (!tablet && (both || "properties".equals(paneTab)) && dstW > 100)
            font0 = phonePropertiesFont(activity, w0, dstW);
        int outFont0 = 0;
        if ("output".equals(paneTab) && dstW > 100) {
            float density = Math.max(1f, activity.getResources().getDisplayMetrics().density);
            outFont0 = Math.max(7, Math.min(20, Math.round(OUTPUT_DP * density * w0 / dstW)));
        }
        // (One strip row, merged too: split again, Explorer's window keeps its height, and Properties' place is under it.
        // Accessory Fitting Tool owns column 3 on phones while no script occupies slot 7; shrink to row 0 when a script opens.)
        boolean fullColAccessory = railPane && isAccessory && !scriptOpen;
        if (railPane && size.length > 4 && size[4] > 0)
            maxH0 = Math.min(maxH0, fullColAccessory ? rows * size[4] - 12 : size[4] - 8);
        final int y = y0, maxH = maxH0, h = Math.min(h0, maxH0), w = w0, propFontPx = font0, outFontPx = outFont0;
        int shapeKey = Math.round(dstW) * 10000 + Math.round(dstH);
        if (shapeKey != paneShapeKey) {
            paneSettled.clear();
            paneShapeKey = shapeKey;
            paneAskH = 0;
        }
        String key = names + " " + w + " " + h + " " + x + " " + y + (propFontPx > 0 ? " f" + propFontPx : "")
                + (outFontPx > 0 ? " o" + outFontPx : "");
        // Where the region goes (LorieView pixels): the pane under its strip.
        int[] viewAt = new int[2], base = new int[2];
        view.getLocationInWindow(viewAt);
        FrameLayout frame = chromeRoot(activity);
        if (frame != null) frame.getLocationInWindow(base);
        int left = box[0] + dp(activity, 1) - (viewAt[0] - base[0]), top = box[1] + paneHeadH(activity) - (viewAt[1] - base[1]);
        Rect room = new Rect(left, top, left + Math.round(dstW), top + Math.round(dstH));
        if (key.equals(paneWanted)) {
            if (paneSrc != null) placePaneRegion(activity, room);
            return;
        }
        Log.w("SDRAIL", "pane ask " + key + " (was " + paneWanted + ") src=" + java.util.Arrays.toString(paneSrc));   // DEBUG
        paneWanted = key;
        if ((railPane || tablet) && paneSrc != null && !names.equals(paneLive)) {
            paneSrc = null;
            applyCrop(activity);
        }
        if (outFontPx > 0) {   // (the band asks for Output again, at its own size, once it shows it again)
            outputWanted = null;
            outputRechecked.clear();
        }
        if (tablet && scriptOpen) editorFastUntil = android.os.SystemClock.uptimeMillis() + 3000;
        if (paneSrc != null) {
            // Snap the existing texture to the new width immediately while Studio resizes the X window.
            placePaneRegion(activity, room);
            applyCrop(activity);
        }
        float shape = dstH / dstW;
        // The rail can be laid out against the old surface for the first frame
        // of a turn. Coalesce that request before sending a blocking Qt call.
        Runnable placeWindow = () -> {
            if (!key.equals(paneWanted)) return;
            int[] settleAsk = new int[2];   // (Explorer's last size asked, for paneSettle)
            String[] reviveCmd = new String[1];   // (the ask that placed the window, up to its height: paneRevive)
            int[] reviveH = new int[1];
            if (!paneMade) {
                paneMade = true;
                if (combinedMade) {
                    // Explorer and Properties were combined in portrait: carry that state into the pane so a low
                    // landscape pane (both == false) splits them instead of sizing a half-height combined dock.
                    paneCombinedMade = true;
                    combinedMade = false;
                }
            }
            syncCombinedFlag();
            if (tablet) {
                // Only Terrain and Comments share column 2 (slots 4/5); Explorer+Properties lives in column 0
                // (slot 0) and must never be hidden when switching right-pane tabs. However, if stripX shifted
                // right (e.g. closing Toolbox while Terrain/Comments is active), move the inactive col-0 window
                // to the new stripX so it never lingers over the expanded 3D viewport.
                if (!"terrain".equals(paneTab) && openPanels.contains("terrain"))
                    PluginMenus.ask("tool hide " + panelName("terrain"));
                if (!"accessory".equals(paneTab) && openPanels.contains("accessory"))
                    PluginMenus.ask("tool hide " + panelName("accessory"));
                if (!"comments".equals(paneTab) && openPanels.contains("comments"))
                    PluginMenus.ask("tool hide " + panelName("comments"));
                if ((isTerrain || isAccessory) && size[2] > 0) {
                    if (!scriptOpen) {
                        scriptHiddenForSlot = true;
                        PluginMenus.ask("hidescript");
                    }
                    int col0H = Math.min(rows > 1 && size.length > 4 && size[4] > 0 ? rows * size[4] - 16 : 1200,
                            paneAskH > 100 ? paneAskH : Math.max(size[1], h));
                    int col0W = Math.max(260, Math.min(size[3] - 8, w));
                    if (openPanels.contains("explorer"))
                        PluginMenus.ask("tool size " + size[2] + " 4 " + col0W + " " + col0H + " " + panelName("explorer"));
                    else if (openPanels.contains("properties"))
                        PluginMenus.ask("tool size " + size[2] + " 4 " + col0W + " " + col0H + " " + panelName("properties"));
                }
            }
            if (railPane && !"explorer".equals(paneTab) && !"properties".equals(paneTab)) {
                // Phone landscape showing Output (or Accessory) in the right rail:
                // hide inactive col-0 Explorer/Properties so they never linger over the 3D viewport when stripX shifts.
                if (openPanels.contains("explorer") || railPlaced.contains("explorer") || combinedMade)
                    PluginMenus.ask("tool hide " + panelName("explorer"));
                if (openPanels.contains("properties") || railPlaced.contains("properties") || combinedMade)
                    PluginMenus.ask("tool hide " + panelName("properties"));
            }
            if (fullColAccessory) {
                scriptHiddenForSlot = true;
                PluginMenus.ask("hidescript");
            }
            if (railPane && !isAccessory && railPlaced.contains("accessory")) {
                PluginMenus.ask("tool hide " + panelName("accessory"));
            }
            org.json.JSONObject r;
            if (both) {
                int askH = paneAskH > 100 ? paneAskH : h;
                if (railPane) {   // (merged under the rails: both the app's while open)
                    railPlaced.add("explorer");
                    railPlaced.add("properties");
                    syncCombinedFlag();
                }
                r = PluginMenus.ask("tool combine " + x + " " + y + " " + w + " " + askH + " " + names);
                if (propFontPx > 0) PluginMenus.ask("tool font " + propFontPx + " Properties");
                for (int round = 0; round < 3; round++) {   // the two panels the pane's shape (as syncToolWindow)
                    org.json.JSONArray got = r != null && r.optBoolean("ok") ? r.optJSONArray("rect") : null;
                    if (got == null || got.length() != 4 || got.optInt(2) < 100) break;
                    org.json.JSONArray a0 = r.optJSONArray("top"), b0 = r.optJSONArray("bottom");
                    boolean barPending = a0 != null && b0 != null && a0.length() == 4 && b0.length() == 4
                            && b0.optInt(1) - (a0.optInt(1) + a0.optInt(3)) > 14;
                    int off = Math.round(got.optInt(2) * shape) - got.optInt(3);
                    if (Math.abs(off) <= 2 && !barPending) break;
                    int next = Math.max(pairMinH, railPane ? Math.min(maxH, askH + off) : askH + off);
                    if (next == askH && !barPending) break;
                    askH = next;
                    paneAskH = askH;
                    try {
                        Thread.sleep(150);
                    } catch (InterruptedException e) {
                        return;
                    }
                    if (!key.equals(paneWanted) || tabOverPane()) return;
                    r = PluginMenus.ask("tool combine " + x + " " + y + " " + w + " " + askH + " " + names);
                }
                paneCombinedMade = true;
                reviveCmd[0] = "tool combine " + x + " " + y + " " + w + " ";
                reviveH[0] = askH;
            } else {
                if (!isTerrain && !isAccessory && paneCombinedMade) {   // (one of Explorer/Properties moved out: split first)
                    paneCombinedMade = false;
                    splitCentered = false;
                    splitCenterAttempts = 0;
                    int place = panelPlace("properties");
                    int px = size[2] + place / rows * size[3], py = 4 + place % rows * (size.length > 4 ? size[4] : 0);
                    PluginMenus.ask("tool split " + px + " " + py + " " + size[0] + " " + size[1] + " " + panelName("properties"));
                    if (!openPanels.contains("properties"))
                        PluginMenus.ask("tool hide " + panelName("properties"));
                }
                if (pairOpen && !isTerrain && !isAccessory) {
                    // The pair split (a low pane): the other one parked at its own slot at a panel's size. Split
                    // after a turn, Properties kept the place it had before it (inside Studio's window, over the
                    // 3D view: POCO, 2026-11-29).
                    String other = "explorer".equals(paneTab) ? "properties" : "explorer";
                    int place = panelPlace(other);
                    int ox = size[2] + place / rows * size[3], oy = 4 + place % rows * (size.length > 4 ? size[4] : 0);
                    PluginMenus.ask("tool size " + ox + " " + oy + " " + size[0] + " " + size[1] + " " + panelName(other));
                }
                int askW = w, askH = tablet && isTerrain ? Math.min(maxH, h + 18) : h;
                if (outFontPx > 0) outputFontPx = outFontPx;
                if (railPane) {
                    railPlaced.add(paneTab);
                    syncCombinedFlag();
                }
                boolean shaping = tablet || !isTerrain;
                int[] chrome = shaping ? paneChrome.get(names) : null;
                if (chrome != null) {   // (asked the pane's shape at once: paneChrome)
                    int shaped = Math.round((askW - chrome[0]) * shape) + chrome[1];
                    if (shaped >= 260 && shaped <= maxH) askH = shaped;
                }
                if (!key.equals(paneWanted)) return;
                String paneCmd = tablet && isTerrain ? "tool show "
                        : isAccessory && !dockSeen.contains(names) ? "tool park " : "tool size ";
                r = PluginMenus.ask(paneCmd + x + " " + y + " " + askW + " " + askH + " " + names);
                if (!isTerrain && propFontPx > 0) PluginMenus.ask("tool font " + propFontPx + " Properties");
                if (outFontPx > 0) PluginMenus.ask("tool font " + outFontPx + " Output");
                // The window brought to the pane's shape, a round or two. (Tablets only until 2026-12-11: on phones the
                // answer leaves out the title bar the asked height included, and the pane showed a ~15 dp black band
                // under Explorer or Properties.)
                for (int round = 0; shaping && round < 2 && r != null && r.optBoolean("ok"); round++) {
                    org.json.JSONArray tr = r.optJSONArray("rect");
                    if (tr == null || tr.length() != 4 || tr.optInt(2) < 100 || tr.optInt(3) < 100) break;
                    int off = Math.round(tr.optInt(2) * shape) - tr.optInt(3);
                    boolean sizeOff = Math.abs(tr.optInt(2) - askW) > 24 || Math.abs(off) > 4;
                    if (!sizeOff) break;
                    if (Math.abs(off) > 4) {
                        if (askH + off >= 260 && askH + off <= maxH) {
                            askH += off;
                        } else {
                            int nextW = Math.max(260, Math.min(size[3] - 8, Math.round(tr.optInt(3) / shape)));
                            if (Math.abs(nextW - askW) <= 4 && Math.abs(tr.optInt(2) - askW) <= 24) break;
                            askW = nextW;
                        }
                    }
                    if (!key.equals(paneWanted)) return;
                    org.json.JSONObject r2 = PluginMenus.ask("tool size " + x + " " + y + " " + askW + " " + askH + " " + names);
                    if (r2 != null && r2.optBoolean("ok") && r2.optJSONArray("rect") != null) r = r2;
                    else break;
                }
                if (!(tablet && isTerrain)) {   // ("tool show" places the tablet's Terrain Editor: never asked again)
                    reviveCmd[0] = "tool size " + x + " " + y + " " + askW + " ";
                    reviveH[0] = askH;
                }
                org.json.JSONArray fr = shaping && r != null && r.optBoolean("ok") ? r.optJSONArray("rect") : null;
                if (fr != null && fr.length() == 4 && fr.optInt(2) >= 100 && fr.optInt(3) >= 100) {
                    paneChrome.put(names, new int[] {askW - fr.optInt(2), askH - fr.optInt(3)});
                    if ("explorer".equals(paneTab) && !isTerrain) {
                        settleAsk[0] = askW;
                        settleAsk[1] = askH;
                    }
                }
            }
            org.json.JSONArray rect = r != null && r.optBoolean("ok") ? r.optJSONArray("rect") : null;
            org.json.JSONArray a = r != null ? r.optJSONArray("top") : null, b = r != null ? r.optJSONArray("bottom") : null;
            int[] got = rect != null && rect.length() == 4 && rect.optInt(0) >= -100 && rect.optInt(2) > 100
                    ? new int[] {rect.optInt(0), rect.optInt(1), rect.optInt(2), rect.optInt(3)} : null;
            boolean accessoryWasParked = isAccessory && got != null && !dockSeen.add(names);
            handler.post(() -> {
                if (!key.equals(paneWanted)) return;
                Log.w("SDRAIL", "pane got " + java.util.Arrays.toString(got));   // DEBUG
                paneSplitSyncing = false;
                if (got == null) {
                    if (isAccessory && dockSeen.contains(names) && !dockOpening.contains("accessory")) {
                        // Plugin closed itself after being shown in the right pane: close its tab too.
                        closePanelTab(activity, "accessory");
                        return;
                    }
                    // A slow recheck must not erase a usable crop or its divider.
                    // Keep the request pending so crop notifications cannot flood Qt.
                    handler.postDelayed(() -> {
                        if (!activity.isDestroyed() && key.equals(paneWanted)) {
                            paneWanted = null;
                            updatePane(activity);
                        }
                    }, 1000);
                    return;
                }
                paneSrc = got;
                paneTopRect = both && a != null && a.length() == 4 ? new int[] {a.optInt(0), a.optInt(1), a.optInt(2), a.optInt(3)} : null;
                paneBottomRect = both && b != null && b.length() == 4 ? new int[] {b.optInt(0), b.optInt(1), b.optInt(2), b.optInt(3)} : null;
                if (both && !splitCentered && paneTopRect != null && paneBottomRect != null) {
                    centerCombinedSplitter(activity, got, paneTopRect, paneBottomRect, () -> {
                        paneWanted = null;
                        paneRechecked.clear();
                        updatePane(activity);
                    });
                }
                placePaneRegion(activity, room);
                applyCrop(activity);
                // Brought back into sight (not a pane resized): drawn again (paneRevive).
                if (!names.equals(paneLive)) {
                    paneLive = names;
                    if (!both && (!isAccessory || accessoryWasParked)) paneRevive(() -> key.equals(paneWanted), reviveCmd[0], reviveH[0], names);
                }
                rightLoader.redraw = reviveCmd[0] == null || reviveH[0] <= 100 || names.equals(panelName("output")) ? null
                        : () -> nudgeWindow(() -> key.equals(paneWanted) && !tabOverPane() && !paneSplitDragging,
                                reviveCmd[0], reviveH[0], names);
                // Asked once more a moment later (Qt lays the window out after the answer), once per shape; then
                // Explorer resized a pixel and back (paneSettle), once that settled too.
                // Accessory already returned its shaped client rectangle. Replaying the entire
                // placement can stall the tool queue through another Studio layout pass.
                // A single Explorer under the rails has already been shaped
                // above and gets its redraw on revive. Do not resize it twice more.
                if (railPane && !both && "explorer".equals(paneTab)) return;
                if (!isAccessory && paneRechecked.add(key)) {
                    paneSettled.remove(key);
                    handler.postDelayed(() -> {
                        if (key.equals(paneWanted)) {
                            paneWanted = null;
                            updatePane(activity);
                        }
                    }, 1200);
                } else if (both && paneSettled.add(key)) {
                    // The combined dock also contains the Luau Explorer. Settle only
                    // after the final geometry check, using the corrected outer height.
                    handler.postDelayed(() -> nudgeWindow(() -> key.equals(paneWanted) && !tabOverPane()
                            && !paneSplitDragging, reviveCmd[0], reviveH[0], names), 800);
                } else if (settleAsk[0] > 0 && paneSettled.add(key)) {
                    handler.postDelayed(() -> {
                        if (key.equals(paneWanted)) paneSettle(key, x, y, settleAsk[0], settleAsk[1], names);
                    }, 800);
                }
            });
        };
        if (railPane && paneSrc == null)
            handler.postDelayed(() -> {
                if (!activity.isDestroyed() && key.equals(paneWanted)) TOOL_WINDOWS.execute(placeWindow);
            }, 120);
        else TOOL_WINDOWS.execute(placeWindow);
    }

    /** Where the pane's window is drawn: its shape kept, from the top of ROOM (LorieView pixels). */
    private static void placePaneRegion(MainActivity activity, Rect room) {
        int[] src = paneSrc;
        if (src == null || src[2] <= 0 || src[3] <= 0) return;
        float kx = room.width() / (float) src[2], ky = room.height() / (float) src[3];
        if (railPaneShown(activity) && Math.abs(kx / ky - 1f) <= PANE_FILL_SLACK) {
            // Under the rails: the window's shape within a pixel or two of the pane's (its size asked to it, Qt's
            // answer rounded) is drawn over the whole pane, never a black sliver beside it at the rail.
            paneDst = new Rect(room);
            return;
        }
        float k = Math.min(kx, ky);
        int w = Math.round(src[2] * k), h = Math.round(src[3] * k);
        paneDst = new Rect(room.left + (room.width() - w) / 2, room.top, room.left + (room.width() - w) / 2 + w, room.top + h);
    }

    /** How far apart the pane window's and the pane's shapes may be and the window still be drawn over all of it. */
    private static final float PANE_FILL_SLACK = 0.02f;

    /** The divider between Explorer and Properties in the pane: the same thin handle as on the main tabs, over Studio's
     *  splitter in the pane's picture. Dragged, it moves that splitter; its button sends Properties to the main tabs. */
    private static SplitHandle paneHandle;
    private static float paneDragX, paneDragY, paneDragScale;
    private static boolean paneSplitDragging, paneSplitSyncing;
    private static volatile int paneSplitGen, paneSplitLastSentY;
    private static volatile long paneSplitLastSentAt;
    private static volatile boolean paneSplitInFlight;

    private static boolean explorerVisible(MainActivity activity) {
        return inPane(activity, "explorer") && ("explorer".equals(paneTab)
                || (pairTab(paneTab) && paneStacksNow(activity)))
                || "explorer".equals(chromeTab) || ("properties".equals(chromeTab) && combinedShown(activity));
    }

    /** Tell fill.py when Android itself starts/stops multi-select (Back, tab switch, hold menu) so Explorer's button stays in sync. */
    public static void syncMultiSelect(boolean on) {
        new Thread(() -> {
            HttpURLConnection conn = null;
            try {
                conn = (HttpURLConnection) new URL(
                        "http://127.0.0.1:8791/multiselect/" + (on ? "on" : "off") + "?sync=1").openConnection();
                conn.setConnectTimeout(400);
                conn.setReadTimeout(400);
                conn.getResponseCode();
            } catch (Exception ignored) {
            } finally {
                if (conn != null) conn.disconnect();
            }
        }, "multiselect-sync").start();
    }

    /** Stop multi-select mode if Explorer is no longer visible on screen. */
    private static void clearMultiSelectIfAway(MainActivity activity) {
        if (!player.studiodroid.input.ExplorerMultiSelect.active()) return;
        activity.runOnUiThread(() -> {
            FrameLayout frame = chromeRoot(activity);
            if (player.studiodroid.input.ExplorerMultiSelect.active() && frame != null && !dialogUp
                    && !explorerVisible(activity))
                player.studiodroid.input.ExplorerMultiSelect.stop(activity);
        });
    }

    private static void updatePaneHandle(MainActivity activity) {
        clearMultiSelectIfAway(activity);
        activity.runOnUiThread(() -> {
            FrameLayout frame = chromeRoot(activity);
            LorieView view = activity.getLorieView();
            int[] src = paneSrc, a = paneTopRect, b = paneBottomRect;
            Rect dst = paneDst;
            java.util.List<String> open = paneOpen(activity);
            int[] pbox = paneBox(activity);
            boolean showPair = open.contains("explorer") && open.contains("properties") && pairTab(paneTab)
                    && pbox != null && paneStacks(pbox, activity);
            boolean show = frame != null && view != null && src != null && dst != null && a != null && b != null
                    && src[3] > 0 && enabled && !signingIn && paneOn(activity) && paneRegion && showPair && !dialogOverPanes()
                    && !imeShown(frame) && !panelPopupUp && !panelPopupAsked;
            if (!show) {
                if (paneHandle != null && paneHandle.getVisibility() != View.GONE) paneHandle.setVisibility(View.GONE);
                return;
            }
            if (paneSplitDragging || paneSplitSyncing) return;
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

    /** Vertical drag handle along the left edge of the landscape side pane to resize Explorer/Properties/Terrain width. */
    private static void updatePaneEdgeHandle(MainActivity activity, int[] box) {
        FrameLayout frame = chromeRoot(activity);
        if (frame == null) return;
        boolean show = box != null && enabled && !signingIn && paneOn(activity) && !dialogOverPanes() && !imeShown(frame)
                && !panelPopupUp && !panelPopupAsked;
        if (!show) {
            if (paneEdgeHandle != null && paneEdgeHandle.getVisibility() != View.GONE)
                paneEdgeHandle.setVisibility(View.GONE);
            return;
        }
        if (paneEdgeHandle == null || paneEdgeHandle.getParent() != frame) {
            if (paneEdgeHandle != null && paneEdgeHandle.getParent() instanceof ViewGroup)
                ((ViewGroup) paneEdgeHandle.getParent()).removeView(paneEdgeHandle);
            FrameLayout handle = new FrameLayout(activity);
            handle.setContentDescription("Resize side pane width");
            handle.setElevation(dp(activity, 4));
            View pill = new View(activity);
            pill.setBackground(round(0xff8e9299, dp(activity, 2), 0, 0));
            handle.addView(pill, new FrameLayout.LayoutParams(dp(activity, 3), dp(activity, 36), Gravity.CENTER));
            handle.setOnTouchListener((v, e) -> {
                FrameLayout root = chromeRoot(activity);
                int fw = root != null ? root.getWidth() : 0;
                if (fw <= 0) return false;
                switch (e.getActionMasked()) {
                    case android.view.MotionEvent.ACTION_DOWN: {
                        int maxW = paneMaxWidth(activity);   // (from the width shown, a saved wider one capped)
                        paneEdgeStartFrac = maxW > 0 ? Math.min(paneWidthFrac(activity), maxW / (float) fw) : paneWidthFrac(activity);
                        paneEdgeStartRawX = e.getRawX();
                        if (v.getParent() != null) v.getParent().requestDisallowInterceptTouchEvent(true);
                        int[] b = paneBox(activity);
                        int gw = Math.round(fw * paneEdgeStartFrac);
                        if (b != null) showPaneResizeGhost(activity, b[2] - gw, b[1], gw, b[3] - b[1], false);
                        return true;
                    }
                    case android.view.MotionEvent.ACTION_MOVE: {
                        float dx = e.getRawX() - paneEdgeStartRawX;
                        float maxFrac = leftPaneOn(activity) ? Math.min(0.58f, Math.max(0.22f, MAX_PANES_FRAC - leftPaneWidthFrac(activity))) : 0.58f;
                        int maxW = paneMaxWidth(activity);   // (no wider than Explorer can be at its text size)
                        if (maxW > 0) maxFrac = Math.min(maxFrac, maxW / (float) fw);
                        float next = Math.max(Math.min(0.22f, maxFrac), Math.min(maxFrac, paneEdgeStartFrac - dx / fw));
                        float clampedDx = (paneEdgeStartFrac - next) * fw;
                        v.setTranslationX(clampedDx);
                        paneWidthFrac = next;
                        int[] b = paneBox(activity);
                        int gw = Math.round(fw * next);
                        if (b != null) showPaneResizeGhost(activity, b[2] - gw, b[1], gw, b[3] - b[1], false);
                        return true;
                    }
                    case android.view.MotionEvent.ACTION_UP:
                    case android.view.MotionEvent.ACTION_CANCEL: {
                        v.setTranslationX(0);
                        hidePaneResizeGhost();
                        float frac = paneWidthFrac(activity);
                        if (e.getActionMasked() == android.view.MotionEvent.ACTION_CANCEL
                                || Math.abs(frac - paneEdgeStartFrac) * fw < 1) {
                            paneWidthFrac = paneEdgeStartFrac;
                            return true;
                        }
                        activity.getSharedPreferences("runtime", Context.MODE_PRIVATE)
                                .edit().putFloat("paneWidthFrac", frac).apply();
                        paneWanted = null;
                        paneRechecked.clear();
                        paneViewKey = null;
                        applyPaneInset(activity);
                        return true;
                    }
                }
                return false;
            });
            frame.addView(handle, new FrameLayout.LayoutParams(1, 1));
            paneEdgeHandle = handle;
        }
        int stripH = paneHeadH(activity);
        int w = dp(activity, 20);
        int top = box[1] + stripH;
        // A full-height hit area stole Explorer's disclosure arrows and resized on each tap.
        int h = dp(activity, 56);
        top += Math.max(0, (box[3] - top - h) / 2);
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(w, h, Gravity.TOP | Gravity.START);
        lp.leftMargin = Math.max(0, box[0] - w / 2);
        lp.topMargin = top;
        FrameLayout.LayoutParams old = (FrameLayout.LayoutParams) paneEdgeHandle.getLayoutParams();
        if (old.width != lp.width || old.height != lp.height || old.leftMargin != lp.leftMargin || old.topMargin != lp.topMargin)
            paneEdgeHandle.setLayoutParams(lp);
        paneEdgeHandle.setTranslationX(0);
        if (paneEdgeHandle.getVisibility() != View.VISIBLE) paneEdgeHandle.setVisibility(View.VISIBLE);
    }

    /** The pane's divider dragged: moves Studio's Qtitan splitter directly via studiomenu.dll "tool splitpos"
     *  (deterministic on Studio's main Qt thread, immune to Wine hover/activation races), updating live during
     *  drag and snapping the handle to the exact returned panel rects on release. */
    private static void paneSplitDrag(MainActivity activity, boolean down, float dy, boolean up) {
        int[] src = paneSrc, a = paneTopRect, b = paneBottomRect;
        Rect dst = paneDst;
        if (src == null || dst == null || a == null || b == null || dst.height() <= 0) {
            if (up) paneSplitDragging = false;
            return;
        }
        if (down) {
            paneSplitDragging = true;
            paneSplitSyncing = false;
            splitCentered = true;
            splitCenterGen++;
            paneSplitGen++;
            paneDragX = src[0] + src[2] / 2f;
            paneDragY = splitPoint(a, b);
            paneDragScale = src[3] / (float) dst.height();
            paneSplitLastSentY = Math.round(paneDragY);
            paneSplitLastSentAt = 0;
            paneSplitInFlight = false;
            return;
        }
        float y = Math.max(src[1] + 44, Math.min(src[1] + src[3] - 44, paneDragY + dy * paneDragScale));
        if (paneHandle != null) paneHandle.setTranslationY((y - paneDragY) / paneDragScale);
        final int targetY = Math.round(y);
        final String pairNames = panelName("explorer") + "|" + panelName("properties");
        long now = android.os.SystemClock.uptimeMillis();
        if (!up) {
            if (!paneSplitInFlight && Math.abs(targetY - paneSplitLastSentY) >= 4 && now - paneSplitLastSentAt >= 60) {
                paneSplitInFlight = true;
                paneSplitLastSentY = targetY;
                paneSplitLastSentAt = now;
                final int gen = paneSplitGen;
                TOOL_WINDOWS.execute(() -> {
                    PluginMenus.ask("tool splitpos " + targetY + " " + pairNames);
                    if (gen == paneSplitGen) paneSplitInFlight = false;
                });
            }
            return;
        }
        paneSplitDragging = false;
        paneSplitSyncing = true;
        final int gen = ++paneSplitGen;
        TOOL_WINDOWS.execute(() -> {
            org.json.JSONObject r = PluginMenus.ask("tool splitpos " + targetY + " " + pairNames);
            org.json.JSONArray rect = r != null && r.optBoolean("ok") ? r.optJSONArray("rect") : null;
            org.json.JSONArray ta = r != null ? r.optJSONArray("top") : null;
            org.json.JSONArray tb = r != null ? r.optJSONArray("bottom") : null;
            int[] nextRect = rect != null && rect.length() == 4 && rect.optInt(2) > 100
                    ? new int[] {rect.optInt(0), rect.optInt(1), rect.optInt(2), rect.optInt(3)} : null;
            int[] nextTop = ta != null && ta.length() == 4
                    ? new int[] {ta.optInt(0), ta.optInt(1), ta.optInt(2), ta.optInt(3)} : null;
            int[] nextBot = tb != null && tb.length() == 4
                    ? new int[] {tb.optInt(0), tb.optInt(1), tb.optInt(2), tb.optInt(3)} : null;
            handler.post(() -> {
                if (gen != paneSplitGen || activity.isDestroyed()) return;
                paneSplitSyncing = false;
                if (nextRect != null && nextTop != null && nextBot != null) {
                    paneSrc = nextRect;
                    paneTopRect = nextTop;
                    paneBottomRect = nextBot;
                    applyCrop(activity);
                    updatePaneHandle(activity);
                } else {
                    paneWanted = null;
                    paneRechecked.clear();
                    updatePane(activity);
                }
            });
        });
    }

    /** Called where the crop is applied: the side pane and/or docked Output drawn alongside the 3D view
     *  (none while a dialog is up). */
    private static void applyPaneRegion(MainActivity activity, LorieView view, int[] colorLayers) {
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
            // Two or more panels there: their own row of tabs over the band (one alone needs none: its tab is in
            // the place's pill above).
            if (dockPanels(activity).size() > 1 && outArea.height() > dp(activity, DOCK_ROW_DP) + 60) {
                int rowH = dp(activity, DOCK_ROW_DP);
                dockTabsRect = new Rect(outArea.left, outArea.top, outArea.right, outArea.top + rowH);
                outArea = new Rect(outArea.left, outArea.top + rowH, outArea.right, outArea.bottom);
            } else {
                dockTabsRect = null;
            }
            if (outArea.width() > 30 && outArea.height() > 30) {
                outputDst = outArea;
                if (!outputDragging) syncOutputDock(activity, outArea);
            } else {
                outputDst = null;
            }
        } else {
            outputDst = null;
            dockTabsRect = null;
        }
        int[] src = paneSrc;
        Rect dst = paneDst;
        int[] lSrc = leftPaneSrc;
        Rect lDst = leftPaneDst;
        Rect oDst = outputDst;
        int[] oSrc = outputSrcCrop(outputSrc, oDst);
        showDockLoading(activity, view, oDst, oDst != null && outputSrc == null && !dialogRegion && !settingsWaiting
                && enabled && !signingIn);
        boolean panelsVisible = !dialogOverPanes();
        boolean showLeft = leftPaneOn(activity) && lSrc != null && lDst != null && panelsVisible;
        boolean showPane = paneOn(activity) && src != null && dst != null && panelsVisible;
        // Studio's loading mark over a side pane still waiting for its panel: the phone rails' and a tablet's two.
        boolean panes = panelsVisible && !dialogRegion && !settingsWaiting
                && (railsShown(activity) || wideTablet(activity));
        activity.runOnUiThread(() -> {
            if (activity != themeActivity || activity.isDestroyed()) return;
            leftLoader.covers(view, lDst);
            rightLoader.covers(view, dst);
            leftLoader.rail(activity, panes && leftPaneOn(activity), showLeft, true);
            rightLoader.rail(activity, panes && paneOn(activity), showPane, false);
        });
        boolean showOut = outputDockedView(activity) && oSrc != null && oDst != null && !dialogRegion;
        int[] outRegs = showOut ? outputBandRegions(activity, outputSrc, oSrc, oDst) : null;
        outputRegions = outRegs;
        int totalInts = (colorLayers == null ? 0 : colorLayers.length) + (showLeft ? 8 : 0) + (showPane ? 8 : 0) + (outRegs != null ? outRegs.length : 0);
        if (totalInts > 0) {
            int[] all = new int[totalInts];
            int pos = 0;
            if (colorLayers != null) {
                System.arraycopy(colorLayers, 0, all, 0, colorLayers.length);
                pos = colorLayers.length;
            }
            if (showLeft) {
                all[pos++] = lSrc[0]; all[pos++] = lSrc[1]; all[pos++] = lSrc[2]; all[pos++] = lSrc[3];
                all[pos++] = lDst.left; all[pos++] = lDst.top; all[pos++] = lDst.width(); all[pos++] = lDst.height();
            }
            if (showPane) {
                all[pos++] = src[0]; all[pos++] = src[1]; all[pos++] = src[2]; all[pos++] = src[3];
                all[pos++] = dst.left; all[pos++] = dst.top; all[pos++] = dst.width(); all[pos++] = dst.height();
            }
            if (outRegs != null) {
                System.arraycopy(outRegs, 0, all, pos, outRegs.length);
            }
            view.setRegions(all);
            view.setRegionCornerRadius(0);
            leftPaneRegion = showLeft;
            paneRegion = showPane;
            outputRegion = outRegs != null;
        } else if ((leftPaneRegion || paneRegion || outputRegion) && !dialogRegion) {
            view.setRegions(null);
            leftPaneRegion = false;
            paneRegion = false;
            outputRegion = false;
        }
        updatePaneHandle(activity);
        updateOutputHandle(activity);
        updateDockTabs(activity);
    }

    /** The band's tab row: one tab per panel there (Output, Animation Editor, Accessory Fitting Tool), the one shown
     *  lit; a tap shows another, its x closes it. Only with two or more there. */
    private static String dockTabsKey;

    private static void updateDockTabs(MainActivity activity) {
        activity.runOnUiThread(() -> {
            FrameLayout frame = chromeRoot(activity);
            LorieView view = activity.getLorieView();
            Rect at = dockTabsRect;
            boolean show = frame != null && view != null && at != null && outputDst != null && outputDockedView(activity)
                    && !dialogRegion && !imeShown(frame);
            if (!show) {
                if (dockTabs != null && dockTabs.getVisibility() != View.GONE) dockTabs.setVisibility(View.GONE);
                return;
            }
            if (dockTabs == null || dockTabs.getParent() != frame) {
                if (dockTabs != null && dockTabs.getParent() instanceof ViewGroup)
                    ((ViewGroup) dockTabs.getParent()).removeView(dockTabs);
                // The tab strip's look (side by side in a pill, each as wide as its name, the shown one filled),
                // scrolled across if they ever don't fit.
                dockTabs = new android.widget.HorizontalScrollView(activity);
                dockTabs.setHorizontalScrollBarEnabled(false);
                dockTabs.setFillViewport(true);
                dockTabsRow = new LinearLayout(activity);
                dockTabsRow.setOrientation(LinearLayout.HORIZONTAL);
                dockTabsRow.setGravity(Gravity.CENTER_VERTICAL);
                dockTabsRow.setPadding(dp(activity, 2), 0, dp(activity, 2), 0);
                dockTabs.addView(dockTabsRow, new FrameLayout.LayoutParams(-2, -1));
                dockTabs.setElevation(dp(activity, 3));
                dockTabsKey = null;
                frame.addView(dockTabs, new FrameLayout.LayoutParams(1, 1));
            }
            java.util.List<String> panels = dockPanels(activity);
            String front = dockShown(activity);
            String key = panels + " " + front + " " + themeDark;
            if (!key.equals(dockTabsKey)) {
                dockTabsKey = key;
                dockTabsRow.removeAllViews();
                dockTabs.setBackgroundColor(C_TABBAR);
                LinearLayout pill = tabPill(activity, true);
                for (String panel : panels) {
                    boolean on = panel.equals(front);
                    View tab = pillTab(activity, documentTab(activity, dockTitle(panel), "@" + panel, on, v -> {
                        if (panel.equals(dockShown(activity))) return;
                        dockFront = panel;
                        dockChanged(activity);
                    }, v -> closePanelTab(activity, panel)), on);
                    tab.setTag("docktab:" + panel);
                    pill.addView(tab);
                }
                dockTabsRow.addView(pill);
            }
            int[] viewAt = new int[2], base = new int[2];
            view.getLocationInWindow(viewAt);
            frame.getLocationInWindow(base);
            FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(at.width(), at.height(), Gravity.TOP | Gravity.START);
            lp.leftMargin = viewAt[0] - base[0] + at.left;
            lp.topMargin = viewAt[1] - base[1] + at.top;
            FrameLayout.LayoutParams old = (FrameLayout.LayoutParams) dockTabs.getLayoutParams();
            if (old.width != lp.width || old.height != lp.height || old.leftMargin != lp.leftMargin || old.topMargin != lp.topMargin)
                dockTabs.setLayoutParams(lp);
            if (dockTabs.getVisibility() != View.VISIBLE) dockTabs.setVisibility(View.VISIBLE);
        });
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
    private static volatile int[] outputRegions;
    private static volatile int aeBorderX;
    /** The Animation Editor's hover tooltip box crossing the TrackListBorder (the "+" button's "Add a new animation
     *  track"), as {x, y, w, h} relative to the editor's top-left (fill.py "aetip"), or null when it is not up. */
    private static volatile int[] aeTip;
    private static volatile String outputWanted;
    /** The place last seen up (fill.py "caption"), and whether Studio's start page came between: either way another
     *  place is up in the same Studio (File > New, the Team Create reload after Publish), and Studio has moved its
     *  panels for it. The band's Output stayed black: the same band size asked nothing again (outputWanted). */
    private static String lastPlaceCaption;
    private static boolean placeLeft;
    private static boolean outputRegion, outputDockMade, outputDragging;
    /** Output's text size the app set (X pixels; 0: fill.py's or Studio's own). */
    private static volatile int outputFontPx;
    static final float OUTPUT_DP = 12f;
    /** The top tabs' label size (documentTab), and Explorer's own text size in Studio's (X) pixels. */
    private static final float TAB_TEXT_SP = 12.5f, EXPLORER_TEXT_X = 18f;
    /** Phones: the middle's panels' X pixels per dp of their room (the Assistant, Manage Plugins). */
    private static final float CENTER_X_PER_DP = 1.45f, ASSISTANT_X_PER_DP = 1.08f;

    // Explorer uses a fixed font. A narrower Studio window enlarges it without
    // taking more room from the viewport or changing the user's pane width.
    private static int phoneExplorerWidth(Context ctx, float roomWidth) {
        return Math.round(roomWidth * EXPLORER_TEXT_X / (tabTextPx(ctx) * 1.08f));
    }

    // Properties shares Explorer's window but accepts a font size. Compensate
    // for the actual window scale, including when the pane hits its size limits.
    private static int phonePropertiesFont(Context ctx, int windowWidth, float roomWidth) {
        float density = Math.max(1f, ctx.getResources().getDisplayMetrics().density);
        int px = Math.round(11.4f * density * windowWidth / roomWidth);
        // Wine renders 15 and 16 px without smoothing on the POCO.
        if (px == 15 || px == 16) return 14;
        return Math.max(9, Math.min(22, px));
    }

    private static float tabTextPx(Context ctx) {
        return android.util.TypedValue.applyDimension(android.util.TypedValue.COMPLEX_UNIT_SP, TAB_TEXT_SP,
                ctx.getResources().getDisplayMetrics());
    }
    /** That window last asked for wider than its strip slot (over column 1): hidden when another tab is chosen. */
    private static volatile boolean pairWide, portraitChat;
    private static final String[] CHAT_PEERS = {"output", "plugins", "toolbox", "terrain", "comments", "animation"};
    /** The middle's panel (the Assistant, Manage Plugins) last asked for wider than its strip slot under the rails,
     *  over slot 5's place: hidden when another tab is chosen, as the left pane may show Toolbox or Terrain there. */
    private static String centerWide;
    private static long outputResizedUntil;
    private static final java.util.Set<String> outputRechecked = new java.util.HashSet<>();
    private static SplitHandle outputHandle;
    private static float outputDragStartFrac, outputDragAreaH;

    private static boolean outputGrouped(Context ctx) {
        if (outputGroupedPref == null)
            outputGroupedPref = ctx.getSharedPreferences("runtime", Context.MODE_PRIVATE).getBoolean("outputGrouped", true);
        return outputGroupedPref;
    }

    /** The band's height (a fraction of the area under the bars) for the panel in front of it: each its own, so the
     *  Terrain Editor and the Animation Editor can be tall while Output stays a few lines (one shared height meant
     *  dragging the divider each time the band's tab changed). Output keeps the "outputDockFrac" it always had. */
    private static final java.util.Map<String, Float> dockFracs = new java.util.HashMap<>();

    private static String dockFracKey(String panel) {
        return panel == null || "output".equals(panel) ? "outputDockFrac" : "dockFrac_" + panel;
    }

    private static float outputFrac(Context ctx) {
        String panel = dockShown(ctx);
        if (panel == null || "output".equals(panel)) {
            if (outputDockFrac == null) {
                float saved = ctx.getSharedPreferences("runtime", Context.MODE_PRIVATE).getFloat("outputDockFrac", 0.30f);
                outputDockFrac = Math.max(0.18f, Math.min(0.62f, saved));
            }
            return outputDockFrac;
        }
        Float frac = dockFracs.get(panel);
        if (frac == null) {
            // The editors start taller than Output: the Terrain Editor's tools and brush settings, the Animation
            // Editor's tracks, in sight without dragging the divider first.
            float saved = ctx.getSharedPreferences("runtime", Context.MODE_PRIVATE).getFloat(dockFracKey(panel), 0.42f);
            frac = Math.max(0.18f, Math.min(0.62f, saved));
            dockFracs.put(panel, frac);
        }
        return frac;
    }

    private static void setOutputFrac(Context ctx, float frac, boolean persist) {
        String panel = dockShown(ctx);
        if (panel == null || "output".equals(panel)) outputDockFrac = frac;
        else dockFracs.put(panel, frac);
        if (persist)
            ctx.getSharedPreferences("runtime", Context.MODE_PRIVATE).edit().putFloat(dockFracKey(panel), frac).apply();
    }

    /** The band under the viewport is in use (Output grouped there, the Animation Editor or the Accessory Fitting
     *  Tool open; Edit and Play). */
    private static boolean outputDocked(Context ctx) {
        return !dockPanels(ctx).isEmpty();
    }

    /** Output is grouped with the viewport and open. Never on a phone on its side: Output is the right rail's there
     *  (in a play test too: in the band its window, a strip column wide, was stretched ~6x across the screen). */
    private static boolean outputInDock(Context ctx) {
        return enabled && !signingIn && outputGrouped(ctx) && openPanels.contains("output") && !railMode(ctx);
    }

    /** Panels that only ever live in the band under the place: they work on what is in it (a rig, an accessory),
     *  which stays in sight above them, as on a desktop with the editor docked under the 3D view. */
    private static boolean dockOnly(String tab) {
        return "animation".equals(tab) || "accessory".equals(tab);
    }

    /** Whether Terrain Editor belongs in the bottom dock band (portrait) rather than the right-hand pane (landscape). */
    private static boolean terrainInDock(Context ctx) {
        return !(ctx instanceof MainActivity && wideBars((MainActivity) ctx));
    }

    /** Whether Accessory Fitting Tool belongs in the bottom dock band (portrait) rather than the right side pane (landscape). */
    private static boolean accessoryInDock(Context ctx) {
        return !(ctx instanceof MainActivity && wideBars((MainActivity) ctx));
    }

    /** Panels that currently live in the bottom dock band (not as standalone top tabs). */
    private static boolean dockPanelNow(Context ctx, String tab) {
        return "animation".equals(tab)
                || ("accessory".equals(tab) && accessoryInDock(ctx))
                || ("terrain".equals(tab) && terrainInDock(ctx));
    }

    /** The band's panels, in the order of their tabs there. */
    private static java.util.List<String> dockPanels(Context ctx) {
        java.util.List<String> list = new java.util.ArrayList<>(4);
        if (!enabled || signingIn) return list;
        if (outputInDock(ctx)) list.add("output");
        if (!playReady && !playStarting) {
            if (openPanels.contains("animation")) list.add("animation");
            if (openPanels.contains("accessory") && accessoryInDock(ctx)) list.add("accessory");
            if (openPanels.contains("terrain") && terrainInDock(ctx)) list.add("terrain");
        }
        return list;
    }

    /** The one the band shows: the last chosen, else the last opened. */
    private static String dockShown(Context ctx) {
        java.util.List<String> list = dockPanels(ctx);
        if (list.isEmpty()) return null;
        String front = dockFront;
        return front != null && list.contains(front) ? front : list.get(list.size() - 1);
    }

    /** Another panel in front of the band, or one more or fewer there: its window asked for again, tabs redrawn. */
    private static void dockChanged(MainActivity activity) {
        if (!"animation".equals(dockShown(activity))) {
            postTrackList(null);
            aeBorderX = 0;
            aeTip = null;
        }
        outputSrc = null;
        outputWanted = null;
        outputRechecked.clear();
        updateTabStrip(activity);
        applyMode(activity);
        applyCrop(activity);
    }

    /** A band-only panel's tab closed: Studio's own action pressed off (the plugin closes its panel itself; closed
     *  through Qtitan, a plugin's panel hung Studio's main thread once: closePluginPanel). */
    private static void closeDockOnly(String tab) {
        String name = panelName(tab);
        dockMade.remove(name);
        dockSeen.remove(name);
        syncCombinedFlag();
        if ("animation".equals(tab)) postTrackList(null);
        String action = "animation".equals(tab) ? "animationEditorAction" : "layeredClothingEditorAction";
        TOOL_WINDOWS.execute(() -> {
            org.json.JSONObject r = PluginMenus.ask("qchecked " + action);
            if (r != null && r.optBoolean("checked")) PluginMenus.ask("qaction " + action);
            // Out of sight whatever happened (left floating in the strip, it would be taken for a dialog).
            PluginMenus.ask("tool hide " + name);
        });
    }

    /** A band panel's tab name: short, so three fit across a phone. */
    private static String dockTitle(String panel) {
        if ("animation".equals(panel)) return "Animation";
        if ("accessory".equals(panel)) return "Accessory";
        if ("terrain".equals(panel)) return "Terrain";
        return panelTitle(panel);
    }

    /** Which band panel is in front, and which panels' windows the app sizes itself (fill.py leaves those alone),
     *  which the band has shown (gone afterwards: closed by its own UI), and which are still being opened. */
    private static volatile String dockFront;
    private static final java.util.Set<String> dockMade = java.util.concurrent.ConcurrentHashMap.newKeySet();
    private static final java.util.Set<String> centerTabMade = java.util.concurrent.ConcurrentHashMap.newKeySet();
    private static final java.util.Set<String> uprightCovered = java.util.concurrent.ConcurrentHashMap.newKeySet();
    private static final java.util.Set<String> dockSeen = java.util.concurrent.ConcurrentHashMap.newKeySet();
    private static final java.util.Set<String> dockOpening = java.util.concurrent.ConcurrentHashMap.newKeySet();
    /** The band's own tab row (2+ panels there) and where it is (LorieView pixels). */
    private static android.widget.HorizontalScrollView dockTabs;
    private static LinearLayout dockTabsRow;
    private static volatile Rect dockTabsRect;
    private static final int DOCK_ROW_DP = STRIP_DP;   // (as tall as the tab strip at the top: the same pills)
    /** The editors' windows in the band are this much wider than a panel's (Output's), shown that much smaller.
     *  The Animation Editor's most: its track list is widened in it (tracklist.py) so its name and "..." menu show,
     *  and its timeline keeps the room it had. */
    private static final float DOCK_EDITOR_WIDTH = 1.5f;
    private static final float DOCK_ANIMATION_WIDTH = 2.15f;

    private static float dockWidth(String panel) {
        return "animation".equals(panel) ? DOCK_ANIMATION_WIDTH : DOCK_EDITOR_WIDTH;
    }

    private static final java.util.concurrent.ExecutorService TRACK_LIST =
            java.util.concurrent.Executors.newSingleThreadExecutor();

    /** Tells fill.py where the Animation Editor's picture is while the band holds it (null: no longer), so it can
     *  widen the editor's track list once its tracks show (tracklist.py). */
    private static void postTrackList(int[] rect) {
        String body = rect == null ? "" : rect[0] + " " + rect[1] + " " + rect[2] + " " + rect[3];
        TRACK_LIST.execute(() -> {
            HttpURLConnection conn = null;
            try {
                byte[] bytes = body.getBytes(java.nio.charset.StandardCharsets.UTF_8);
                conn = (HttpURLConnection) new URL("http://127.0.0.1:8791/editor/tracklist").openConnection();
                conn.setConnectTimeout(500);
                conn.setReadTimeout(500);
                conn.setRequestMethod("POST");
                conn.setDoOutput(true);
                conn.setFixedLengthStreamingMode(bytes.length);
                try (OutputStream out = conn.getOutputStream()) { out.write(bytes); }
                conn.getResponseCode();
            } catch (IOException e) {
                Log.w(TAG, "track list widening unavailable", e);
            } finally {
                if (conn != null) conn.disconnect();
            }
        });
    }

    /** The viewport itself (not a script, panel tab, settings tab, or dialog) is currently on screen with Output. */
    private static boolean outputDockedView(MainActivity activity) {
        return outputDocked(activity) && (uiReady || playReady || playStarting)
                && ("view".equals(chromeTab) || "output".equals(chromeTab))
                && !settingsFront() && !dialogRegion && !(scriptOpen && !playReady && !playStarting);
    }

    private static int outputDockHeight(MainActivity activity, Rect area) {
        int minOut = dp(activity, 130);
        boolean clientTest = (playReady || playStarting) && chromeClient;
        int minTop = dp(activity, 140) + (!clientTest && tabStrip != null ? dp(activity, STRIP_DP) : 0);
        if (area.height() <= minOut + minTop) {
            // A short room (the phone turned): a fixed third ignored the panel's own height and the divider's drags,
            // so the Animation Editor got ~65 px of tracks and Output one line (POCO landscape, 2026-11-29). The
            // panel's share then, the view kept at least 100 dp.
            int h = Math.round(area.height() * outputFrac(activity));
            return Math.max(Math.min(dp(activity, 80), area.height() / 3), Math.min(area.height() - dp(activity, 100), h));
        }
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
        postTrackList(null);
        outputSrc = null;
        outputDst = null;
        outputRegions = null;
        aeBorderX = 0;
        aeTip = null;
        outputWanted = null;
        outputRechecked.clear();
        if (outputDockMade) {
            outputDockMade = false;
            dockMade.remove(panelName("output"));
            syncCombinedFlag();
            int[] size = toolSize;
            if (restoreSize && size != null && openPanels.contains("output")) {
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

    /** Output's text size (X pixels) for a window w wide drawn in outArea: OUTPUT_DP on screen. Studio's own came
     *  out ~6 dp on a tablet, half Explorer's beside it; fill.py's 8 px on a phone (POCO F1) ~9 dp, its 344-pixel
     *  window stretched 3.1 times across the band, smaller than everything around it. */
    private static int outputFontFor(MainActivity activity, String panel, Rect outArea, int w) {
        int px = "output".equals(panel) && outArea.width() > 100
                ? Math.max(7, Math.min(20, Math.round(OUTPUT_DP
                        * Math.max(1f, activity.getResources().getDisplayMetrics().density) * w / outArea.width())))
                : 0;
        if (outputFontPx != px) {
            outputFontPx = px;
            syncCombinedFlag();   // ("!outfont": fill.py leaves Output's font to the app)
        }
        return px;
    }

    private static org.json.JSONArray dockRect(String key, String cmd, String bounds, String name) {
        String args = bounds + " " + name;
        org.json.JSONObject r = PluginMenus.ask(cmd + args);
        // A previously parked Output can lose its Qt window. Park still reports ok with no window,
        // and size cannot resize it. Show recreates and activates it. Leave timeouts to the normal retry.
        if ("Output".equals(name) && r != null && r.has("visible")
                && (!r.optBoolean("visible") || r.optJSONArray("rect") == null) && key.equals(outputWanted)) {
            r = PluginMenus.ask("tool show " + args);
        }
        return r != null && r.optBoolean("ok") ? r.optJSONArray("rect") : null;
    }

    private static void syncOutputDock(MainActivity activity, Rect outArea) {
        int[] size = toolSize;
        String panel = dockShown(activity);
        if (size == null || panel == null || outArea == null || outArea.width() < 50 || outArea.height() < 50) return;
        // During a turn the portrait dock can briefly see the old landscape
        // surface (2028 px before 1080 on POCO). Wait for its actual width.
        if (!wideBars(activity) && outArea.width() > activity.getResources().getDisplayMetrics().widthPixels)
            return;
        String name = panelName(panel);
        int place = panelPlace(panel), rows = size.length > 5 ? size[5] : 1;
        // Tablet bottom tabs share columns 1 and 2. Starting the timeline at its
        // parked column (2) lets its right edge run into Toolbox in column 3.
        boolean tabletBand = Runtime.isTablet(activity) && rows == 2;
        if (tabletBand && "animation".equals(panel)) place = panelPlace("output");
        int x0 = size[2] + place / rows * size[3], y = 4 + place % rows * (size.length > 4 ? size[4] : 0);
        int slotW = Math.max(200, size[3] - 8);
        int slotH = Math.max(160, (size.length > 4 ? size[4] : size[1]) - 8);
        float shape = outArea.height() / Math.max(1f, (float) outArea.width());
        // Output uses a fixed density-based width (independent of division height and toolSize[0] fluctuations) so
        // its text size stays constant as the user drags the split taller or shorter; Animation Editor uses a fixed
        // desktop width (~660 px) so its layout and TrackListBorder stay stable without repeated resizes.
        int w0;
        int effSlotH = slotH;
        boolean inPlay = playReady || playStarting;
        boolean fullWidthPlayOut = inPlay && !paneOn(activity) && !leftPaneOn(activity);
        if ("output".equals(panel)) {
            float density = Math.max(1f, activity.getResources().getDisplayMetrics().density);
            // On tablets, Output spans col 1+2 of row 0 whenever side panes are active, and cols 1..3 in
            // full-screen Play Client where side panes are hidden and Output spans the full tablet width.
            // A portrait phone's single column can be just 264 px for a 1080 px band. Borrow
            // the next column's top slot when neither Comments nor Animation Editor needs it.
            boolean spanPhone = !Runtime.isTablet(activity) && !wideBars(activity) && rows == 2
                    && !openPanels.contains("comments") && !openPanels.contains("animation");
            // Tablets keep Output at the panels' density both upright and sideways; one strip slot
            // stretched across the upright band was over twice the sideways scale.
            boolean tablet = Runtime.isTablet(activity);
            int maxOutW = tablet
                    ? (fullWidthPlayOut ? Math.min(slotW * 3, 1360) : Math.min(slotW * 2, 920))
                    : spanPhone ? slotW * 2 : slotW;
            w0 = Math.max(260, Math.min(maxOutW, Math.round(outArea.width() / (density * 0.98f))));
            if (!fullWidthPlayOut && wideTablet(activity) && rows > 1 && w0 > slotW) {
                // Terrain Editor starts at y = 360 in col 2, so keep wide Output above y = 352.
                int capH = Math.min(slotH, 344);
                if (Math.round(w0 * shape) + 24 > capH) {
                    int fitW = Math.round((capH - 24) / Math.max(0.1f, shape));
                    if (fitW > slotW) {
                        w0 = fitW;
                        effSlotH = capH;
                    } else {
                        // Tall enough that fitting in col 1 alone keeps it out of col 2 altogether.
                        w0 = slotW;
                    }
                } else {
                    effSlotH = capH;
                }
            }
        } else if ("animation".equals(panel)) {
            if (Runtime.isTablet(activity)) {
                // Match the surrounding panels' scale (about the tablet's density, as Explorer and Output
                // are drawn) instead of stretching one strip slot several times across the band.
                float density = Math.max(1f, activity.getResources().getDisplayMetrics().density);
                int wanted = Math.round(outArea.width() / density);
                w0 = Math.max(Math.min(slotW, 660), Math.min(Math.min(slotW * 2, 920), wanted));
            } else {
                w0 = Math.min(slotW, 700);
            }
        } else if ("accessory".equals(panel) && !Runtime.isTablet(activity)) {
            // The portrait band is wider than the landscape pane. Match the center panels'
            // pixel density without depending on the last simulated viewport's aspect.
            float density = Math.max(1f, activity.getResources().getDisplayMetrics().density);
            w0 = Math.min(slotW, Math.max(260, Math.round(outArea.width() * CENTER_X_PER_DP / density)));
        } else if ("terrain".equals(panel)) {
            // As wide as the phone shows ~2.2x (the size the user picked, 2026-11-28), whatever the split: from the tool
            // size it followed the 3D view's height, and a taller band made the editor narrower, its text larger and
            // its tool grid one column fewer.
            float density = Math.max(1f, activity.getResources().getDisplayMetrics().density);
            w0 = Math.max(260, Math.min(slotW, Math.round(outArea.width() / (density * 0.85f))));
        } else {
            boolean scaledEditor = dockOnly(panel) || "terrain".equals(panel);
            w0 = Math.max(260, Math.min(slotW, scaledEditor ? Math.round(size[0] * dockWidth(panel)) : size[0]));
            if (Math.round(w0 * shape) < 150) w0 = Math.min(slotW, Math.max(w0, Math.round(150f / Math.max(0.1f, shape))));
        }
        final int x = x0;
        final int w = w0;
        final int outFontPx = outputFontFor(activity, panel, outArea, w);
        // The phone's compact slicing is for a narrow band; tablets show the desktop editor at the
        // panels' density scale, so an upright band does not switch it to the phone layout.
        final boolean animCompact = !Runtime.isTablet(activity) && "animation".equals(panel)
                && w >= 520 && outArea.width() <= outArea.height() * ANIM_COMPACT_RATIO;
        final int animMaxR1 = dp(activity, 33);
        final int animBorder = aeBorderX;
        final int animBandW = outArea.width();
        final int animBandH = outArea.height();
        int wantAnimH = animCompact
                ? animCompactTargetH(Math.max(520, w - 2), animBorder, animBandW, animBandH, animMaxR1) : 0;
        final int animTargetH = wantAnimH;
        // studiomenu.dll's panel_rect() requires client r[3] > 100 (window h - ~24 > 100); keep Output >= 140 so
        // short landscape/Play bands never get rejected with rect:null and render black.
        int minH = "output".equals(panel) ? 140 : 160;
        final int maxOutH = effSlotH;
        int h = animCompact
                ? Math.max(140, Math.min(maxOutH, animTargetH + 24))
                : Math.max(minH, Math.min(maxOutH, Math.round(w * shape) + 24));
        // Avoid redundant Animation Editor window resizes on small split adjustments when current size is close.
        int[] cur = outputSrc;
        if (animCompact && cur != null && Math.abs(cur[0] - x) <= 12 && Math.abs(cur[2] - (w - 2)) <= 12
                && Math.abs(cur[3] - animTargetH) <= 4)
            return;
        String key = name + " " + w + " " + h + " " + x + " " + y + (outFontPx > 0 ? " f" + outFontPx : "");
        if (key.equals(outputWanted)) return;
        // As a side pane opens the old crop extends into newly vacated pixels.
        // Let the dock loader cover that resize until the new window is painted.
        if (tabletBand && cur != null && !outputDragging && Math.abs(cur[2] - w) > 24)
            outputSrc = null;
        outputWanted = key;
        TOOL_WINDOWS.execute(() -> {
            if (!key.equals(outputWanted)) return;
            if (dockOnly(panel) && !openPanels.contains(panel)) return;
            // Hide any shared-slot peer (e.g. Toolbox when showing Terrain Editor in portrait after rotating from landscape).
            String dockPeer = sharedSlotPeer(panel);
            if (dockPeer != null && !dockPeer.equals(panel)
                    && (openPanels.contains(dockPeer) || railPlaced.contains(dockPeer) || dockMade.contains(panelName(dockPeer))))
                PluginMenus.ask("tool hide " + panelName(dockPeer));
            // A tablet's Terrain Editor and Accessory Fitting Tool are two tabs here with one strip slot (fill.py
            // PANEL_SLOTS). The one behind is moved off the screen (raising the shown one did not put it over the
            // other in Wine) and claimed: made anew by the background park, it came up on top again.
            String behind = !Runtime.isTablet(activity) ? null
                    : "terrain".equals(panel) ? "accessory" : "accessory".equals(panel) ? "terrain" : null;
            if (behind != null && openPanels.contains(behind)) {
                if (dockMade.add(panelName(behind))) syncCombinedFlag();
                PluginMenus.ask("tool hide " + panelName(behind));
            }
            // Keep the inactive window out of the shared row even when Wine raises
            // a background panel. Claim Output before hiding it so fill.py won't repark it.
            if (tabletBand && "animation".equals(panel)) {
                outputDockMade = true;
                if (dockMade.add("Output")) syncCombinedFlag();
                PluginMenus.ask("tool hide Output");
            } else if (tabletBand && "output".equals(panel) && dockMade.contains("Animation Editor")) {
                PluginMenus.ask("tool hide Animation Editor");
            }
            if ("output".equals(panel)) outputDockMade = true;
            if (dockMade.add(name)) syncCombinedFlag();
            int askH = h;
            // Float first with park the first time a dock panel is shown (on both phones and tablets),
            // so a panel Studio left docked is undocked and its frame offset recorded before tool size runs.
            String cmd = !dockSeen.contains(name) ? "tool park " : "tool size ";
            String bounds = x + " " + y + " " + w + " ";
            org.json.JSONArray got = dockRect(key, cmd, bounds + askH, name);
            // ("park" leaves a window already made where it is, also one moved off the screen (x 4200 and up,
            // studiomenu.dll AWAY_X): "size" brings it back.)
            if ("tool park ".equals(cmd) && got != null && (got.optInt(0) >= 4100
                    || (tabletBand && Math.abs(got.optInt(0) - x) > 16)))
                got = dockRect(key, "tool size ", bounds + askH, name);
            if ("tool park ".equals(cmd) && animCompact && got != null && Math.abs(got.optInt(2) - (w - 2)) > 12)
                got = dockRect(key, "tool size ", bounds + askH, name);
            if (got != null && got.length() == 4 && got.optInt(0) >= -100 && got.optInt(2) > 100 && got.optInt(3) > 40) {
                int targetH = animCompact
                        ? animCompactTargetH(got.optInt(2), animBorder, animBandW, animBandH, animMaxR1)
                        : Math.round(got.optInt(2) * shape);
                int off = targetH - got.optInt(3);
                int next = Math.max("output".equals(panel) || "animation".equals(panel) ? 140 : 150,
                        Math.min(maxOutH, askH + off));
                if (Math.abs(off) > 4 && next != askH) {
                    try { Thread.sleep(120); } catch (InterruptedException e) { return; }
                    got = dockRect(key, "tool size ", bounds + next, name);
                }
            }
            int[] rect = got != null && got.length() == 4 && got.optInt(0) >= -100 && got.optInt(2) > 100 && got.optInt(3) > 40
                    ? new int[] {got.optInt(0), got.optInt(1), got.optInt(2), got.optInt(3)} : null;
            if (rect != null && outFontPx > 0) PluginMenus.ask("tool font " + outFontPx + " Output");   // (same size: nothing)
            if ("animation".equals(panel)) {
                if (rect != null) animationReopened = false;
                else if (!dockSeen.contains(name) && !dockOpening.contains(panel) && openPanels.contains(panel)
                        && !animationReopened && !animationEditorChecked()) {
                    // Off in Studio before the band ever showed it (so not closed with its own x, which closes the
                    // tab): the band stayed black with nothing to show (POCO, 2026-12-14).
                    animationReopened = true;
                    openAnimationEditor();
                }
            }
            handler.post(() -> {
                if (!key.equals(outputWanted)) return;
                if (rect == null && dockOnly(panel)) {
                    // Not up: still being opened (asked again a second later), or closed by the panel's own
                    // close button after the band showed it (its tab closed too).
                    if (dockSeen.contains(name) && !dockOpening.contains(panel)) {
                        closePanelTab(activity, panel);
                        return;
                    }
                    outputWanted = null;
                    handler.postDelayed(() -> {
                        if (outputDockedView(activity)) applyCrop(activity);
                    }, 400);
                    return;
                }
                if (rect == null) {
                    reopenStudioPanel(panel);
                    outputWanted = null;
                    handler.postDelayed(() -> {
                        if (outputDockedView(activity)) applyCrop(activity);
                    }, 500);
                    return;
                }
                TurnCover.placed(panel);
                outputSrc = rect;
                dockSeen.add(name);
                if ("animation".equals(panel)) postTrackList(rect);
                applyCrop(activity);
                if (outputRechecked.add(key)) {
                    int[] delays = "animation".equals(panel) ? new int[] {1200, 3500, 8000} : new int[] {1200};
                    for (int delay : delays) handler.postDelayed(() -> {
                        if (key.equals(outputWanted) && outputDockedView(activity)) {
                            outputWanted = null;
                            if ("animation".equals(panel)) {
                                // Its window can close right after it was placed (the plugin still loading): the band
                                // then kept that window's place, which the compact check never asks about again, and
                                // stayed black (POCO, 2026-12-14). Gone, it is asked for anew (and reopened).
                                TOOL_WINDOWS.execute(() -> {
                                    org.json.JSONObject r = PluginMenus.ask("tool move 0 0 " + name);
                                    boolean gone = r != null && r.optJSONArray("rect") == null;
                                    handler.post(() -> {
                                        if (gone && outputWanted == null && outputDockedView(activity)) outputSrc = null;
                                        applyCrop(activity);
                                    });
                                });
                            } else {
                                applyCrop(activity);
                            }
                        }
                    }, delay);
                }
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

    /** The Command Bar's code as large as Output's text beside it. Output is a picture of Studio's, enlarged to its
     *  band or side pane, and Qt gives each character of its Fira Mono (0.6 em) a whole number of Studio's pixels. */
    private static void matchCommandBar(MainActivity activity) {
        int px = outputFontPx;
        String wanted = outputWanted;
        int[] src = null;
        Rect dst = null;
        if (px > 0 && outputDst != null && wanted != null && wanted.startsWith(panelName("output") + " ")) {
            src = outputSrc;
            dst = outputDst;
        } else if (px > 0 && paneOn(activity) && "output".equals(paneTab)) {
            src = paneSrc;
            dst = paneDst;
        } else {
            CommandBar.matchOutput(0, 0);
            return;
        }
        if (src == null || src[2] <= 0 || dst == null || dst.width() <= 0) return;   // (on its way: the size it had)
        float scale = dst.width() / (float) src[2];
        CommandBar.matchOutput(px * scale, Math.round(px * 0.6f) * scale);
    }

    private static void updateOutputHandle(MainActivity activity) {
        activity.runOnUiThread(() -> {
            matchCommandBar(activity);
            FrameLayout frame = chromeRoot(activity);
            LorieView view = activity.getLorieView();
            if (frame != null) watchIme(activity, frame);
            Rect dst = outputDst;
            boolean show = frame != null && view != null && dst != null && enabled && !signingIn && outputDockedView(activity)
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
            Rect tabsAt = dockTabsRect;
            int top = tabsAt != null ? tabsAt.top : dst.top;   // (over the band's tab row, when it has one)
            outputHandle.setDark(!Boolean.FALSE.equals(themeDark));
            outputHandle.setBarThickness(8f);
            FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(dst.width(), h, Gravity.TOP | Gravity.START);
            lp.leftMargin = viewAt[0] - base[0] + dst.left;
            lp.topMargin = viewAt[1] - base[1] + top - h;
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
        float next = Math.max(0.18f, Math.min(0.62f, outputDragStartFrac - dy / outputDragAreaH));
        setOutputFrac(activity, next, up);
        outputResizedUntil = android.os.SystemClock.uptimeMillis() + 3000L;
        if (up) {
            outputDragging = false;
            outputWanted = null;
            outputRechecked.clear();
            applyMode(activity);
        }
        applyCrop(activity);
    }

    /** For StudioInput: Output's docked window and drawn rect, {srcX, srcY, srcW, srcH, left, top, right, bottom}
     *  (LorieView pixels), or null when Output is not docked under the viewport. */
    /** True when the full-screen Output tab is currently in front (not a docked Animation/Accessory editor). */
    public static boolean outputTabActive() {
        return "output".equals(chromeTab) && !settingsFront() && pluginPanel == null;
    }

    /** Whether the band shows a Luau plugin's panel (the editors: scrolled by pixels, held for their menus). */
    public static boolean outputLuau() {
        MainActivity activity = themeActivity;
        String shown = activity != null ? dockShown(activity) : null;
        return shown != null && (dockOnly(shown) || "terrain".equals(shown));
    }

    /** Builds the renderer region list for the bottom band: for the Animation Editor (when its TrackListBorder is
     *  detected), slices out the fixed desktop gaps (30 px MediaControls void, ~280 px track-list void, 17 px
     *  duplicate left scrollbar) and stacks MediaControls + TimeDisplay into a dedicated touch-sized top row so the
     *  editor scales up cleanly (~2.8x vs ~1.7x) while keeping every control and keyframe aligned and clickable. */
    private static int[] outputBandRegions(MainActivity activity, int[] rawSrc, int[] croppedSrc, Rect dst) {
        boolean isAnim = "animation".equals(dockShown(activity)) && rawSrc != null;
        if (isAnim) {
            int[] compact = Runtime.isTablet(activity) ? null
                    : animationRegions(rawSrc, dst, aeBorderX, dp(activity, 33), aeTip);
            if (compact != null) return compact;
            // Keep the bottom scrollbar when Qt rounds the frame height up.
            if (Runtime.isTablet(activity) && rawSrc[3] > croppedSrc[3])
                return new int[] {rawSrc[0], rawSrc[1], rawSrc[2], rawSrc[3],
                        dst.left, dst.top, dst.width(), dst.height()};
            // In-panel modal prompt (Save As, PromoteToCurves, ChangeFPS, StartScreen) when aeBorderX == 0:
            // crop horizontally around the centered 320x130 prompt so it fills the band cleanly at 1:1 scale
            // without shrinking dstH or letting the 3D viewport bleed through below.
            if (aeBorderX == 0 && rawSrc[2] > 360 && rawSrc[3] > 60 && dst.width() > 60 && dst.height() > 60) {
                int fitW = Math.min(rawSrc[2], Math.max(360, Math.round(rawSrc[3] * dst.width() / (float) dst.height())));
                int cx = rawSrc[0] + (rawSrc[2] - fitW) / 2;
                int fitH = Math.min(dst.height(), Math.round(rawSrc[3] * dst.width() / (float) fitW));
                if (fitH < dst.height() - 2) {
                    int[] pad = bandPadPixel(rawSrc);
                    return new int[] {
                            cx, rawSrc[1], fitW, rawSrc[3], dst.left, dst.top, dst.width(), fitH,
                            pad[0], pad[1], pad[2], pad[3], dst.left, dst.top + fitH, dst.width(), dst.height() - fitH
                    };
                }
                return new int[] {cx, rawSrc[1], fitW, rawSrc[3], dst.left, dst.top, dst.width(), dst.height()};
            }
        }
        // If Output's Qt minimum height is still taller than the docked band, keep its top toolbar (~30 px) and
        // show the bottom of the log body (newest lines + bottom scrollbar arrow) instead of clipping the bottom off.
        if ("output".equals(dockShown(activity)) && rawSrc != null && rawSrc[2] > 0 && rawSrc[3] > 48
                && dst.width() > 0 && dst.height() > 0) {
            int wantH = Math.round(rawSrc[2] * dst.height() / (float) dst.width());
            final int barH = 30;
            if (wantH > barH + 16 && wantH < rawSrc[3] - 4) {
                int barDstH = Math.max(1, Math.min(dst.height() - 16, Math.round(barH * dst.width() / (float) rawSrc[2])));
                int bodySrcH = Math.max(16, wantH - barH);
                int bodySrcY = rawSrc[1] + rawSrc[3] - bodySrcH;
                return new int[] {
                        rawSrc[0], rawSrc[1], rawSrc[2], barH, dst.left, dst.top, dst.width(), barDstH,
                        rawSrc[0], bodySrcY, rawSrc[2], bodySrcH, dst.left, dst.top + barDstH, dst.width(), dst.height() - barDstH
                };
            }
        }
        // Never stretch a shorter Studio window vertically into a taller band; pad any extra height with a
        // background pixel of the panel so the 3D viewport never bleeds through (the window's corner can be
        // its dark frame or border, which painted a black strip under the Animation Editor).
        int dstH = dst.height();
        if (croppedSrc[2] > 0 && croppedSrc[3] > 0) {
            int fitH = Math.round(croppedSrc[3] * dst.width() / (float) croppedSrc[2]);
            if (fitH > 0 && fitH < dstH - 4) {
                int[] pad = bandPadPixel(croppedSrc);
                return new int[] {
                        croppedSrc[0], croppedSrc[1], croppedSrc[2], croppedSrc[3], dst.left, dst.top, dst.width(), fitH,
                        pad[0], pad[1], pad[2], pad[3], dst.left, dst.top + fitH, dst.width(), dstH - fitH
                };
            }
        }
        return new int[] {croppedSrc[0], croppedSrc[1], croppedSrc[2], croppedSrc[3],
                dst.left, dst.top, dst.width(), dstH};
    }

    /** A small interior background sample of SRC, inset from the window's frame and unmatched edge. */
    private static int[] bandPadPixel(int[] src) {
        int x = src[0] + Math.min(4, Math.max(0, src[2] - 2));
        int y = src[1] + Math.max(0, src[3] - 5);
        return new int[] {x, y, 1, 1};
    }

    /** How much wider than tall the band may be for the Animation Editor's compact two rows. An upright phone's band
     *  is at most ~3 times (its shortest, 130 dp): at 2.2 a band dragged a little short fell back to the whole desktop
     *  editor at ~1.6x, too small to use (POCO, 2026-12-14). Sideways bands, far wider, keep the desktop layout. */
    static final float ANIM_COMPACT_RATIO = 3.2f;

    /** Target client height for Studio's Animation Editor in compact phone mode so Row 2 renders at 1:1 aspect
     *  ratio with the bottom horizontal scrubber intact (and stays >= 116 px so studiomenu.dll panel_rect > 100). */
    static int animCompactTargetH(int clientW, int borderX, int dstW, int dstH, int maxRow1H) {
        final int hdr = 25, btnW = 26, mcW = 170, tdW = 103;
        int tlw = borderX >= 360 ? borderX : Math.min(445, Math.max(360, clientW - 190));
        int ddSrcW = Math.max(55, tlw - 303);
        int btnX = tlw - 47;
        int nameW = Math.max(ddSrcW - btnW, Math.min(btnX, 162));
        int leftW = nameW + btnW;
        int tlW = Math.max(150, clientW - tlw);
        int row2SrcW = leftW + tlW;
        float s2 = dstW / (float) Math.max(1, row2SrcW);
        int capR1 = Math.max(24, Math.min(dstH / 3, maxRow1H));
        float s1 = Math.min(s2, Math.min(dstW / (float) (mcW + tdW), capR1 / (float) hdr));
        int r1h = Math.max(16, Math.min(capR1, Math.round(hdr * s1)));
        int r2h = Math.max(40, dstH - r1h);
        return Math.max(116, Math.round(r2h * row2SrcW / (float) Math.max(1, dstW)));
    }

    /** Compact 2-row layout for Roblox Studio's native Animation Editor at one uniform 1:1 scale:
     *  Row 1: MediaControls (left) + seamless topbar spacer + TimeDisplay (right), matching Row 2's scale.
     *  Row 2: Left = AnimationClipDropdown over TrackList (wide enough for Rig + IK + Face Editor) + (+/...) buttons;
     *         Right = Timeline ruler + keyframes + bottom horizontal scrubber + Gear.
     *  When Studio's current window is taller than Row 2's 1:1 height (e.g., mid-drag shorter), slices out empty
     *  middle rows so top tracks and the 18 px bottom scrubber both stay at exact 1:1 aspect ratio without stretching.
     *  Returns {srcX, srcY, srcW, srcH, dstX, dstY, dstW, dstH} * N, or null if not applicable. */
    static int[] animationRegions(int[] src, Rect dst, int borderX, int maxRow1H) {
        if (src == null || dst == null || borderX < 360 || src[2] < borderX + 150 || src[3] < 60
                || dst.width() < 120 || dst.height() < 100 || dst.width() > dst.height() * ANIM_COMPACT_RATIO)
            return null;
        int sx = src[0], sy = src[1], sw = src[2], sh = src[3];
        int tlw = borderX;
        final int hdr = 25;                     // TIMELINE_HEIGHT (24) + 1 px bottom hairline
        final int scrH = 18;                    // Bottom horizontal timeline scrubber bar height
        int ddSrcW = tlw - 303;                 // AnimationClipDropdown + "..." (stops 1 px left of vertical divider)
        final int mcX = tlw - 301, mcW = 170;   // MediaControls (7 buttons + right divider)
        final int voidX = tlw - 128, voidW = 16;// Clean dark topbar/footer void between loop and TimeDisplay
        final int tdX = tlw - 105, tdW = 103;   // TimeDisplay ([ 0 ] / [ 1 ])
        final int btnW = 26, btnX = tlw - 47;   // TrackList + / ... buttons (cuts 17 px left scrollbar)
        // Rig + [IK] + [Face Editor] ends at x=157; keep >=162 px so Face Editor is never cut in half.
        int nameW = Math.max(ddSrcW - btnW, Math.min(btnX, 162));
        int leftW = nameW + btnW;
        if (ddSrcW < 55 || nameW < 40 || btnX <= nameW) return null;
        int tlX = tlw, tlW = sw - tlw;

        int row2SrcW = leftW + tlW;
        float s2 = dst.width() / (float) row2SrcW;
        if (s2 > 3.6f) return null;

        // Match Row 1 to Row 2's scale so both rows look cohesive (never oversized icons over a shorter timeline).
        int capR1 = Math.max(24, Math.min(dst.height() / 3, maxRow1H));
        float s1 = Math.min(s2, Math.min(dst.width() / (float) (mcW + tdW), capR1 / (float) hdr));
        int r1h = Math.max(16, Math.min(capR1, Math.round(hdr * s1)));
        s1 = Math.min(r1h / (float) hdr, dst.width() / (float) (mcW + tdW));
        int mcDstW = Math.min(dst.width(), Math.round(mcW * s1));
        int tdDstW = Math.min(Math.max(0, dst.width() - mcDstW), Math.round(tdW * s1));
        int r1GapW = dst.width() - mcDstW - tdDstW;

        int r2y = dst.top + r1h;
        int r2h = dst.height() - r1h;
        if (r2h < 40) return null;

        int idealH = Math.max(hdr + 22, Math.round(r2h / s2));
        // Keep exact 1:1 aspect ratio: in steady state sh matches idealH (single uncut timeline); if Studio's
        // window is temporarily taller (e.g., mid-drag shorter), pin the 18 px bottom scrubber at 1:1 scale.
        boolean splitV = sh > idealH + 3 && idealH >= hdr + scrH + 16 && sh > hdr + scrH + 4;

        int leftDstW = Math.round(dst.width() * leftW / (float) row2SrcW);
        int ddDstW = Math.min(leftDstW, Math.round(leftDstW * ddSrcW / (float) leftW));
        int ddPadW = leftDstW - ddDstW;
        int nameDstW = Math.round(leftDstW * nameW / (float) leftW);
        int btnDstW = leftDstW - nameDstW;
        int tlDstW = dst.width() - leftDstW;

        int r1Count = 1 + (r1GapW > 0 ? 1 : 0) + (tdDstW > 0 ? 1 : 0);
        int r2LeftHdrCount = 1 + (ddPadW > 0 ? 1 : 0);
        if (splitV) {
            int hdrDstH = Math.max(16, Math.min(r2h - 32, Math.round(hdr * s2)));
            int scrDstH = Math.max(12, Math.min(r2h - hdrDstH - 16, Math.round(scrH * s2)));
            int bodyDstH = r2h - hdrDstH - scrDstH;
            int bodySrcH = Math.max(1, Math.min(sh - hdr - scrH, Math.round(bodyDstH / s2)));

            int[] out = new int[(r1Count + r2LeftHdrCount + 5) * 8];
            int p = 0;
            // Row 1: MediaControls (left) + seamless topbar void + TimeDisplay (right)
            out[p++] = sx + mcX; out[p++] = sy; out[p++] = mcW; out[p++] = hdr;
            out[p++] = dst.left; out[p++] = dst.top; out[p++] = mcDstW; out[p++] = r1h;
            if (r1GapW > 0) {
                out[p++] = sx + voidX; out[p++] = sy; out[p++] = voidW; out[p++] = hdr;
                out[p++] = dst.left + mcDstW; out[p++] = dst.top; out[p++] = r1GapW; out[p++] = r1h;
            }
            if (tdDstW > 0) {
                out[p++] = sx + tdX; out[p++] = sy; out[p++] = tdW; out[p++] = hdr;
                out[p++] = dst.left + dst.width() - tdDstW; out[p++] = dst.top; out[p++] = tdDstW; out[p++] = r1h;
            }
            // Row 2 Left: AnimationClipDropdown (+ clean header pad) over TrackList names, buttons, and footer bar
            out[p++] = sx; out[p++] = sy; out[p++] = ddSrcW; out[p++] = hdr;
            out[p++] = dst.left; out[p++] = r2y; out[p++] = ddDstW; out[p++] = hdrDstH;
            if (ddPadW > 0) {
                out[p++] = sx + voidX; out[p++] = sy; out[p++] = voidW; out[p++] = hdr;
                out[p++] = dst.left + ddDstW; out[p++] = r2y; out[p++] = ddPadW; out[p++] = hdrDstH;
            }
            out[p++] = sx; out[p++] = sy + hdr; out[p++] = nameW; out[p++] = bodySrcH;
            out[p++] = dst.left; out[p++] = r2y + hdrDstH; out[p++] = nameDstW; out[p++] = bodyDstH;
            out[p++] = sx + btnX; out[p++] = sy + hdr; out[p++] = btnW; out[p++] = bodySrcH;
            out[p++] = dst.left + nameDstW; out[p++] = r2y + hdrDstH; out[p++] = btnDstW; out[p++] = bodyDstH;
            out[p++] = sx + voidX; out[p++] = sy + sh - scrH; out[p++] = voidW; out[p++] = scrH;
            out[p++] = dst.left; out[p++] = r2y + hdrDstH + bodyDstH; out[p++] = leftDstW; out[p++] = scrDstH;
            // Row 2 Right: Timeline ruler + top keyframe rows + pinned bottom horizontal scrubber
            out[p++] = sx + tlX; out[p++] = sy; out[p++] = tlW; out[p++] = hdr + bodySrcH;
            out[p++] = dst.left + leftDstW; out[p++] = r2y; out[p++] = tlDstW; out[p++] = hdrDstH + bodyDstH;
            out[p++] = sx + tlX; out[p++] = sy + sh - scrH; out[p++] = tlW; out[p++] = scrH;
            out[p++] = dst.left + leftDstW; out[p++] = r2y + hdrDstH + bodyDstH; out[p++] = tlDstW; out[p++] = scrDstH;
            return out;
        }

        int rawH = Math.round(sh * s2);
        int drawR2H = (sh >= idealH || r2h - rawH <= 4) ? r2h : Math.max(40, Math.min(r2h, rawH));
        int hdrDstH = Math.max(16, Math.min(drawR2H - 16, Math.round(hdr * (drawR2H / (float) Math.max(1, sh)))));
        int bodyDstH = drawR2H - hdrDstH;
        int bodySrcH = Math.max(1, sh - hdr);
        boolean padBelow = drawR2H < r2h - 2;

        int[] out = new int[(r1Count + r2LeftHdrCount + 3 + (padBelow ? 1 : 0)) * 8];
        int p = 0;
        // Row 1: MediaControls (left) + seamless topbar void + TimeDisplay (right)
        out[p++] = sx + mcX; out[p++] = sy; out[p++] = mcW; out[p++] = hdr;
        out[p++] = dst.left; out[p++] = dst.top; out[p++] = mcDstW; out[p++] = r1h;
        if (r1GapW > 0) {
            out[p++] = sx + voidX; out[p++] = sy; out[p++] = voidW; out[p++] = hdr;
            out[p++] = dst.left + mcDstW; out[p++] = dst.top; out[p++] = r1GapW; out[p++] = r1h;
        }
        if (tdDstW > 0) {
            out[p++] = sx + tdX; out[p++] = sy; out[p++] = tdW; out[p++] = hdr;
            out[p++] = dst.left + dst.width() - tdDstW; out[p++] = dst.top; out[p++] = tdDstW; out[p++] = r1h;
        }
        // Row 2 Left: AnimationClipDropdown (+ clean header pad) over TrackList names & action buttons
        out[p++] = sx; out[p++] = sy; out[p++] = ddSrcW; out[p++] = hdr;
        out[p++] = dst.left; out[p++] = r2y; out[p++] = ddDstW; out[p++] = hdrDstH;
        if (ddPadW > 0) {
            out[p++] = sx + voidX; out[p++] = sy; out[p++] = voidW; out[p++] = hdr;
            out[p++] = dst.left + ddDstW; out[p++] = r2y; out[p++] = ddPadW; out[p++] = hdrDstH;
        }
        out[p++] = sx; out[p++] = sy + hdr; out[p++] = nameW; out[p++] = bodySrcH;
        out[p++] = dst.left; out[p++] = r2y + hdrDstH; out[p++] = nameDstW; out[p++] = bodyDstH;
        out[p++] = sx + btnX; out[p++] = sy + hdr; out[p++] = btnW; out[p++] = bodySrcH;
        out[p++] = dst.left + nameDstW; out[p++] = r2y + hdrDstH; out[p++] = btnDstW; out[p++] = bodyDstH;
        // Row 2 Right: Timeline ruler + keyframes + bottom horizontal scrubber + Gear
        out[p++] = sx + tlX; out[p++] = sy; out[p++] = tlW; out[p++] = sh;
        out[p++] = dst.left + leftDstW; out[p++] = r2y; out[p++] = tlDstW; out[p++] = drawR2H;
        if (padBelow) {
            out[p++] = sx + voidX; out[p++] = sy + hdr + 4; out[p++] = 2; out[p++] = 2;
            out[p++] = dst.left; out[p++] = r2y + drawR2H; out[p++] = dst.width(); out[p++] = r2h - drawR2H;
        }
        return out;
    }

    /** {@link #animationRegions(int[], Rect, int, int)} plus the "+" button's hover tooltip ("Add a new animation
     *  track") drawn as one extra region ON TOP. The tooltip box straddles the TrackListBorder: its left part
     *  ([ Add) sits over the sliced-out 21 px duplicate scrollbar gap, so the base regions show only its right part
     *  ("d a new animation track") stuck over the timeline. TIP is the tooltip's rect {x, y, w, h} relative to the
     *  editor's top-left (fill.py "aetip"), or null.
     *
     *  The extra region is appended LAST, so renderer.cpp draws it in front of the other regions, and its source is
     *  the whole uncut tooltip. It is anchored so its RIGHT edge lands exactly where the R2_TL timeline region draws
     *  the tooltip's right edge (`dst_tl_x + (tipRight - tlw) * s2`): at the row-2 scale that covers the timeline
     *  region's own tooltip pixels pixel-for-pixel (no duplicate tail peeking out behind it), while its left part
     *  extends cleanly left over the TrackList border next to "+" where the tooltip belongs. Appending the region
     *  also keeps touches passing through to the underlying TrackList/Timeline (outputInputAt returns the first hit). */
    static int[] animationRegions(int[] src, Rect dst, int borderX, int maxRow1H, int[] tip) {
        int[] base = animationRegions(src, dst, borderX, maxRow1H);
        if (base == null) return null;
        int sx = src[0], sy = src[1], sw = src[2], sh = src[3];
        int tlw = borderX;
        if (tip == null || tip.length < 4 || tip[2] < 8 || tip[3] < 8) return base;
        int tipX = tip[0], tipY = tip[1], tipW = tip[2], tipH = tip[3];
        int tipRight = tipX + tipW;
        // Only a tooltip whose left part is cut by the gap and whose body crosses the border needs the overlay.
        if (tipX >= tlw - 1 || tipRight <= tlw || tipY < 25 || tipX < 0 || tipY < 0
                || tipX + tipW > sw || tipY + tipH > sh) return base;

        // Reuse the R2_TL timeline region that already draws the tooltip's right part for the anchor and scale.
        int r2x = sx + tlw;
        int tipAbsY = sy + tipY;
        int tipDstRight = -1, tipDstTop = -1;
        float s2 = 0f;
        for (int i = 0; i + 7 < base.length; i += 8) {
            if (base[i] == r2x && base[i + 1] <= tipAbsY && tipAbsY < base[i + 1] + base[i + 3]) {
                int dx = base[i + 4], dy = base[i + 5], dw = base[i + 6], dh = base[i + 7];
                int tlW = base[i + 2], rsrcY = base[i + 1], rsrcH = base[i + 3];
                tipDstRight = dx + Math.round((tipRight - tlw) * dw / (float) tlW);
                tipDstTop = dy + Math.round((tipAbsY - rsrcY) * dh / (float) rsrcH);
                s2 = dw / (float) tlW;
                break;
            }
        }
        if (tipDstRight < 0 || tipDstTop < 0 || s2 <= 0f) return base;

        // One uniform row-2 scale keeps the tooltip at exact 1:1 aspect (no stretching), as crisp as its neighbours.
        int tipDstW = Math.round(tipW * s2);
        int tipDstH = Math.round(tipH * s2);
        int tipDstX = tipDstRight - tipDstW;
        int dstRight = dst.left + dst.width(), dstBottom = dst.top + dst.height();
        if (tipDstX < dst.left || tipDstTop < dst.top || tipDstX + tipDstW > dstRight || tipDstTop + tipDstH > dstBottom)
            return base;

        int[] out = new int[base.length + 8];
        System.arraycopy(base, 0, out, 0, base.length);
        int p = base.length;
        out[p++] = sx + tipX; out[p++] = sy + tipY; out[p++] = tipW; out[p++] = tipH;
        out[p++] = tipDstX; out[p++] = tipDstTop; out[p++] = tipDstW; out[p++] = tipDstH;
        return out;
    }

    /** For StudioInput: where to middle-click in the 3D view (X screen pixels) before a tap on the Terrain Editor
     *  (ON_BAND: in the band under the place, else the landscape side pane), or null when there is no need.
     *  Once one of its tools has been turned off, the Terrain Editor turns none on again (its button lights, Studio
     *  keeps the Select tool, no brush) until the 3D view has had a mouse press: on a desktop the mouse goes back to
     *  the view in between, a finger never does. A middle click there selects, draws and turns nothing (emulator
     *  0.746, 2026-11-28: off, middle click, on = the brush again; off, on = nothing, even with focus moved to another
     *  of Studio's windows). Not while a brush is up: switching tools works then, and its strokes are left clicks. */
    public static int[] terrainPrimePoint(boolean onBand) {
        MainActivity activity = themeActivity;
        int[] v = lastViewportCrop;
        if (activity == null || v == null || v[2] < 40 || v[3] < 40 || terrainBrush || playReady || playStarting)
            return null;
        boolean terrain = onBand ? "terrain".equals(dockShown(activity))
                : "terrain".equals(paneTab) && paneOn(activity);
        return terrain ? new int[] {v[0] + v[2] / 2, v[1] + v[3] / 5} : null;
    }

    public static int[] outputInput() {
        MainActivity activity = themeActivity;
        Rect dst = outputDst;
        int[] src = outputSrcCrop(outputSrc, dst);
        if (activity == null || src == null || dst == null || !outputRegion || !outputDockedView(activity)) return null;
        return new int[] {src[0], src[1], src[2], src[3], dst.left, dst.top, dst.right, dst.bottom};
    }

    /** For StudioInput: the bottom-band region under view coordinates (vx, vy), supporting multi-region layouts
     *  such as the compact Animation Editor. */
    public static int[] outputInputAt(float vx, float vy) {
        MainActivity activity = themeActivity;
        int[] regs = outputRegions;
        if (activity == null || regs == null || !outputRegion || !outputDockedView(activity)) return outputInput();
        for (int i = 0; i + 7 < regs.length; i += 8) {
            int dl = regs[i + 4], dt = regs[i + 5], dr = dl + regs[i + 6], db = dt + regs[i + 7];
            if (vx >= dl && vx < dr && vy >= dt && vy < db)
                return new int[] {regs[i], regs[i + 1], regs[i + 2], regs[i + 3], dl, dt, dr, db};
        }
        return null;
    }

    /** For PluginMenus: the bottom-band region containing Studio source coordinates (sx, sy), so popup menus open
     *  right at the tapped button in multi-region layouts. */
    public static int[] outputInputForSource(int sx, int sy) {
        MainActivity activity = themeActivity;
        int[] regs = outputRegions;
        if (activity == null || regs == null || !outputRegion || !outputDockedView(activity)) return outputInput();
        for (int tol : new int[] {0, 8}) {
            for (int i = 0; i + 7 < regs.length; i += 8) {
                int rx = regs[i], ry = regs[i + 1], rw = regs[i + 2], rh = regs[i + 3];
                if (sx >= rx - tol && sx <= rx + rw + tol && sy >= ry - tol && sy <= ry + rh + tol)
                    return new int[] {rx, ry, rw, rh, regs[i + 4], regs[i + 5], regs[i + 4] + regs[i + 6], regs[i + 5] + regs[i + 7]};
            }
        }
        return outputInput();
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

    public static boolean paneExplorerAt(float y) {
        MainActivity activity = themeActivity;
        return activity != null && inPane(activity, "explorer") && pairTab(paneTab) && paneLuauAt(y);
    }

    /** Whether Y is over a Luau panel, which scrolls by pixels. */
    public static boolean paneLuauAt(float y) {
        if ("terrain".equals(paneTab) || "accessory".equals(paneTab)) return true;
        int[] a = paneTopRect, b = paneBottomRect;
        if (a != null && b != null) return y < splitPoint(a, b);
        MainActivity activity = themeActivity;
        if (activity == null || paneOpen(activity).isEmpty()) return true;
        String shown = paneOpen(activity).contains(paneTab) ? paneTab : paneOpen(activity).get(0);
        return !"properties".equals(shown) && !"output".equals(shown);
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

    /** A rounded pill holding one document or a group shown together; outlined in the accent while in front. */
    private static LinearLayout tabPill(MainActivity activity, boolean front) {
        LinearLayout pill = new LinearLayout(activity);
        pill.setOrientation(LinearLayout.HORIZONTAL);
        pill.setGravity(Gravity.CENTER_VERTICAL);
        pill.setPadding(dp(activity, 2), dp(activity, 2), dp(activity, 2), dp(activity, 2));
        setPillLook(activity, pill, front);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-2, -1);
        lp.setMargins(dp(activity, 2), dp(activity, 3), dp(activity, 2), dp(activity, 3));
        pill.setLayoutParams(lp);
        return pill;
    }

    private static void setPillLook(MainActivity activity, View pill, boolean front) {
        boolean dark = !Boolean.FALSE.equals(themeDark);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(dark ? 0xff2b2b2b : 0xffe9e9e9);
        bg.setCornerRadius(dp(activity, 7));
        bg.setStroke(Math.max(1, dp(activity, front ? 1.5f : 1)), front ? C_TAB_TOPBAR : (dark ? 0xff4a4a4a : 0xffc4c4c4));
        pill.setBackground(bg);
    }

    /** A document's tab inside its pill: flat, the one in front filled. */
    private static View pillTab(MainActivity activity, View tab, boolean on) {
        boolean dark = !Boolean.FALSE.equals(themeDark);
        GradientDrawable fill = new GradientDrawable();
        fill.setColor(on ? (dark ? 0xff4a4a4a : 0xffffffff) : 0);
        fill.setCornerRadius(dp(activity, 5));
        tab.setBackground(new RippleDrawable(ColorStateList.valueOf(RIPPLE), fill, null));
        tab.setPadding(dp(activity, 6), 0, tab.getPaddingRight() > dp(activity, 6) ? dp(activity, 7) : tab.getPaddingRight(), 0);
        tab.setSelected(on);
        // Compact, so the documents and the panels' toggles fit across a phone: the icon closer to its name, and a
        // tab not in front cut shorter (its full name is in front of it once tapped).
        if (tab instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) tab;
            for (int i = 0; i < g.getChildCount(); i++) {
                View c = g.getChildAt(i);
                if (c instanceof ImageView && c.getLayoutParams() instanceof LinearLayout.LayoutParams
                        && ((LinearLayout.LayoutParams) c.getLayoutParams()).rightMargin > 0)
                    ((LinearLayout.LayoutParams) c.getLayoutParams()).rightMargin = dp(activity, 5);
                if (c instanceof TextView && !on) ((TextView) c).setMaxWidth(dp(activity, 84));
            }
        }
        // Its close button sized for the pill (made for the old full-height tab, its padding left a speck of a cross).
        if (tab instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) tab;
            for (int i = 0; i < g.getChildCount(); i++) {
                View c = g.getChildAt(i);
                if (c instanceof ImageView && c.getContentDescription() != null
                        && c.getContentDescription().toString().startsWith("Close ")) {
                    c.setPadding(dp(activity, 6), dp(activity, 6), dp(activity, 4), dp(activity, 6));
                    c.setLayoutParams(new LinearLayout.LayoutParams(dp(activity, 24), -1));
                }
            }
        }
        return tab;
    }

    /** A panel's toggle: its icon, dim while closed, lit while open, filled while in front. */
    private static View panelToggle(MainActivity activity, String panel, boolean open, boolean front, View.OnClickListener tap) {
        boolean dark = !Boolean.FALSE.equals(themeDark);
        ImageView b = new ImageView(activity);
        Bitmap picture = studioIcon(activity, panel);
        if (picture != null) b.setImageBitmap(picture);
        b.setScaleType(ImageView.ScaleType.FIT_CENTER);
        b.setPadding(dp(activity, 7), dp(activity, 5), dp(activity, 7), dp(activity, 5));
        b.setAlpha(open ? 1f : 0.45f);
        GradientDrawable fill = new GradientDrawable();
        fill.setColor(front ? (dark ? 0xff3d4f5c : 0xffd6e8f5) : 0);
        fill.setCornerRadius(dp(activity, 5));
        b.setBackground(new RippleDrawable(ColorStateList.valueOf(RIPPLE), fill, null));
        b.setContentDescription(panelTitle(panel) + (open ? front ? ", shown" : ", open" : ""));
        b.setOnClickListener(tap);
        b.setLayoutParams(new LinearLayout.LayoutParams(dp(activity, 32), -1));
        return b;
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
        TextView label = classicText(activity, name, TAB_TEXT_SP, active ? C_TAB_TEXT_SELECTED : C_TAB_TEXT);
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
        ViewportMenus.dismiss();
        PlaceNotice.hide(false);
        removeRails();
        if (themeActivity != null) closeMoreSheet(themeActivity);
        PluginMenus.detachRibbon();
        for (View v : new View[] {chromeTop, chromeBottom, tabStrip, splitHandle, paneHandle, paneEdgeHandle,
                paneDragView, outputHandle, paneView}) {
            if (v != null && v.getParent() instanceof ViewGroup)
                ((ViewGroup) v.getParent()).removeView(v);
        }
        if (addonsPanelView != null) {
            addonsPanelView.destroy();
            if (addonsPanelView.getParent() instanceof ViewGroup)
                ((ViewGroup) addonsPanelView.getParent()).removeView(addonsPanelView);
            addonsPanelView = null;
        }
        CommandBar.detach();
        ViewportCapture.chromeRemoved();
        dropAgentView();
        chromeTop = chromeBottom = null;
        chromePluginsRibbon = chromeZoom = null;
        tabStrip = null;
        tabStripKey = null;
        splitHandle = null;
        paneHandle = null;
        paneSplitDragging = false;
        paneSplitSyncing = false;
        paneEdgeHandle = null;
        paneDragView = null;
        outputHandle = null;
        paneView = null;
        paneViewKey = null;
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
        // so the top bar stays uncluttered and ready for additional tabs (Avatar, UI, Script, Model, ...). Both are
        // built, the one for the screen's width now shown (showRibbonTabs): chosen once here, a phone turned upright
        // kept the inline row (Undo, Play and Stop pushed off the bar's end) and turned on its side the picker,
        // in every mode (POCO, 2026-12-12).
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
        // The open tab is a tab like the wide screen's (tap: fold the ribbon away and back); the arrow beside
        // it, outside the tab's marker, lists the other tabs.
        TextView picker = classicText(activity, ribbonTabLabel(ribbonTab).toUpperCase(java.util.Locale.ROOT),
                12, C_TAB_TEXT);
        picker.setSingleLine(true);
        picker.setPadding(dp(activity, 10), 0, dp(activity, 10), 0);
        picker.setContentDescription(ribbonTab + " tab");
        picker.setOnClickListener(v -> onRibbonTab(activity, ribbonTab));
        ribbonTabPicker = picker;
        bar.addView(picker, new LinearLayout.LayoutParams(-2, -1));
        ImageView arrow = studioButton(activity, "more", "Ribbon tabs", v -> showRibbonTabMenu(activity, picker));
        arrow.setPadding(dp(activity, 3), dp(activity, 10), dp(activity, 3), dp(activity, 10));
        arrow.setLayoutParams(new LinearLayout.LayoutParams(dp(activity, 20), dp(activity, TOP_DP)));
        ribbonTabArrow = arrow;
        bar.addView(arrow);
        showRibbonTabs(activity);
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
            if (!playReady && !playStarting) {
                tracePlay(activity, "stop-ignored");
                return;
            }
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
        chromeRibbon.setHorizontalFadingEdgeEnabled(true);
        chromeRibbon.setFadingEdgeLength(dp(activity, 24));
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

    /** Studio's ribbon tabs in a row: the screen 600 dp wide or more (else the open tab and its list arrow). */
    private static boolean ribbonTabsInline(Context ctx) {
        android.util.DisplayMetrics m = ctx.getResources().getDisplayMetrics();
        return m.widthPixels / m.density >= 600f;
    }

    /** The top bar's ribbon tabs as the screen's width has them now (ribbonTabsInline): both kinds are built. */
    private static void showRibbonTabs(Context ctx) {
        boolean inline = ribbonTabsInline(ctx);
        for (TextView t : ribbonTabViews)
            if (t != null) t.setVisibility(inline ? View.VISIBLE : View.GONE);
        if (ribbonTabPicker != null) ribbonTabPicker.setVisibility(inline ? View.GONE : View.VISIBLE);
        if (ribbonTabArrow != null) ribbonTabArrow.setVisibility(inline ? View.GONE : View.VISIBLE);
        if (inline && ribbonTabPopup != null) {   // (its list belongs to the picker, gone now)
            ribbonTabPopup.dismiss();
            ribbonTabPopup = null;
        }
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
        boolean tablet = wideTablet(activity);
        row.setGravity(tablet ? Gravity.CENTER : Gravity.CENTER_VERTICAL);
        row.setPadding(dp(activity, 8), 0, dp(activity, 8), 0);
        row.setClickable(true);
        row.setBackground(edgeLine(C_MAIN, false));
        row.setVisibility(View.GONE);
        boolean dark = !Boolean.FALSE.equals(themeDark);
        int ctrlH = dp(activity, tablet ? 38 : 44);
        String[] names = {"Move", "Rotate"}, keys = {"move", "rotate"};
        for (int k = 0; k < 2; k++) {
            final String key = keys[k];
            LinearLayout pill = new LinearLayout(activity);
            pill.setOrientation(LinearLayout.HORIZONTAL);
            pill.setGravity(Gravity.CENTER_VERTICAL);
            pill.setBackground(round(dark ? 0xff262626 : 0xffeeeeee, ctrlH / 2, 0, 0));
            TextView minus = classicText(activity, "−", tablet ? 18 : 20, C_TEXT);
            minus.setContentDescription("Smaller " + key + " step");
            minus.setBackground(new RippleDrawable(ColorStateList.valueOf(RIPPLE), null, null));
            minus.setOnClickListener(v -> sendCommand(activity, "act:snap " + key + " -"));
            pill.addView(minus, new LinearLayout.LayoutParams(ctrlH, ctrlH));
            LinearLayout mid = new LinearLayout(activity);
            mid.setOrientation(LinearLayout.VERTICAL);
            mid.setGravity(Gravity.CENTER);
            mid.setClickable(true);
            mid.setContentDescription(names[k] + " snapping on or off");
            mid.setOnClickListener(v -> sendCommand(activity, "act:snap " + key + " toggle"));
            TextView label = classicText(activity, names[k], tablet ? 10 : 11, C_TAB_TEXT);
            label.setIncludeFontPadding(false);
            mid.addView(label, new LinearLayout.LayoutParams(-2, -2));
            TextView value = classicText(activity, "", tablet ? 13 : 14, C_TEXT);
            value.setIncludeFontPadding(false);
            value.setTypeface(value.getTypeface(), android.graphics.Typeface.BOLD);
            mid.addView(value, new LinearLayout.LayoutParams(-2, -2));
            snapValues[k] = value;
            pill.addView(mid, new LinearLayout.LayoutParams(0, -1, 1));
            TextView plus = classicText(activity, "+", tablet ? 18 : 20, C_TEXT);
            plus.setContentDescription("Larger " + key + " step");
            plus.setBackground(new RippleDrawable(ColorStateList.valueOf(RIPPLE), null, null));
            plus.setOnClickListener(v -> sendCommand(activity, "act:snap " + key + " +"));
            pill.addView(plus, new LinearLayout.LayoutParams(ctrlH, ctrlH));
            LinearLayout.LayoutParams lp = tablet
                    ? new LinearLayout.LayoutParams(dp(activity, 210), ctrlH)
                    : new LinearLayout.LayoutParams(0, ctrlH, 1);
            lp.rightMargin = dp(activity, 8);
            row.addView(pill, lp);
        }
        TextView done = classicText(activity, "✓", tablet ? 18 : 20, 0xffffffff);
        done.setContentDescription("Done");
        done.setBackground(round(0xff00a2ff, ctrlH / 2, 0, 0));
        done.setOnClickListener(v -> {
            snapMode = false;
            refreshChrome(activity);
        });
        row.addView(done, new LinearLayout.LayoutParams(ctrlH, ctrlH));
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

    /** What the touch plugin says is selected ("Baseplate", "3 selected"), or null for nothing. */
    public static String selectionName() {
        return selName;
    }

    /** Several things are selected (the plugin's "N selected"). */
    public static boolean multiSelected() {
        String s = selName;
        return s != null && s.endsWith(" selected");
    }

    /** The plugin's selection and snap report ("sel NAME", "selscript 1", "snap MOVEON MOVE ROTON ROT"): the bars that show them. */
    private static void takePluginState(MainActivity activity, String sel, boolean scriptSelected, String snapLine) {
        selName = sel == null || sel.isEmpty() ? null : sel;
        player.studiodroid.input.ExplorerMultiSelect.update(selName);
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

    private static void dismissMenus(MainActivity activity) {
        menuHintUntil = 0;
        sendCommand(activity, "act:dismissmenus");
    }

    /** The fold arrow: the ribbon (editing) or the side's tabs and tools (a test) away and back. */
    private static void onFold(MainActivity activity) {
        boolean tabReset = false;
        if (playReady || playStarting) {
            if (!chromeClient) {
                toolsShown = !toolsShown;
                if (!toolsShown) {
                    snapMode = false;
                    dismissMenus(activity);
                }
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
            if (!toolsShown) {
                snapMode = false;
                dismissMenus(activity);
            }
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
        } else if (chromeClient) {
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
        if (chromePluginsRibbon != null && chromePluginsRibbon.getParent() != chromeTop) {
            PluginMenus.hideRibbon(activity, chromePluginsRibbon);
            if (chromePluginsRibbon.getParent() instanceof ViewGroup)
                ((ViewGroup) chromePluginsRibbon.getParent()).removeView(chromePluginsRibbon);
            if (chromeTop instanceof ViewGroup) {
                ViewGroup top = (ViewGroup) chromeTop;
                int at = chromeRibbon != null ? top.indexOfChild(chromeRibbon) : -1;
                top.addView(chromePluginsRibbon, at >= 0 ? at + 1 : -1,
                        new LinearLayout.LayoutParams(-1, dp(activity, TOOLS_DP)));
            }
        }
        root.removeView(sheet);
        refreshChrome(activity);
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
                if (playReady && !chromeClient) return;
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
                else if (restartInDesktop(activity)) return;
                setMobileMode(activity, false);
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
                if (ViewportMenus.is(cmd)) openMenu(activity, cmd, null);
                else sendCommand(activity, cmd);
        }
    }

    /** The ribbon is on screen: in a play test while the side's tools and tabs are (playTabs); its Home actions and
     * plugins then act on the side on screen (fill.py play_side; Studio's own Plugins toolbar). */
    private static boolean ribbonShown() {
        // (On its side, a window in a tab has the height the ribbon would take: it comes back with the place's tab.)
        if (tabOverPane() && themeActivity != null && wideBars(themeActivity)) return false;
        return toolsShown && (!(playReady || playStarting) || playTabs());
    }

    /** Where the picture starts: below the unified header and the selected tab's inline buttons. */
    private static StudioLoadingIndicator panelLoading;
    private static String panelLoadingAt;
    private static volatile boolean panelLoadingWanted;
    private static final PanelLoader dockLoader = new PanelLoader(5000);
    // (The left pane holds the Toolbox, whose first load takes more than 10 s.)
    private static final PanelLoader leftLoader = new PanelLoader(20000);
    private static final PanelLoader rightLoader = new PanelLoader(5000);

    private static int panelBackground() {
        return Boolean.FALSE.equals(themeDark) ? 0xFFF7F7F8 : 0xFF191A1F;
    }

    /** Only cover the reserved panel room. Qt returns its geometry before the first painted frame, and a Luau panel
     *  can stay partly blank until its window is resized: the mark goes once the screen under it is drawn.
     *  A new placement cancels the previous hide, and closing a pane removes it immediately. */
    private static final class PanelLoader {
        private StudioLoadingIndicator mark;
        private boolean hiding;
        private int round;        // a new show() or clear(): a check of the screen still under way is dropped
        private long due;         // ready to go since
        private long notBefore;   // after a turn: the X screen still shows the panel that was at that place
        private LorieView under;
        private Rect covers;      // what must be drawn, in UNDER's pixels
        private Runnable redraw;  // asks Studio to draw its window again
        private final int most;   // the longest wait for a drawing, ms

        PanelLoader(int most) {
            this.most = most;
        }

        private final Runnable hide = new Runnable() {
            @Override public void run() {
                if (mark == null || !hiding) return;
                long waited = android.os.SystemClock.uptimeMillis() - due;
                if (under == null || covers == null || waited > most) {
                    gone();
                    return;
                }
                Runnable check = this;
                int asked = round;
                TurnCover.drawn(under, covers, handler, ok -> {
                    if (asked != round || mark == null) return;
                    if (ok) {
                        gone();
                        return;
                    }
                    if (redraw != null && waited > 600) {
                        redraw.run();
                        redraw = null;
                    }
                    mark.postDelayed(check, 150);
                });
            }
        };

        private void gone() {
            hiding = false;
            if (mark != null) mark.setVisibility(View.GONE);
        }

        void clear() {
            round++;
            if (mark == null) return;
            mark.removeCallbacks(hide);
            if (mark.getParent() instanceof ViewGroup) ((ViewGroup) mark.getParent()).removeView(mark);
            mark = null;
            hiding = false;
        }

        void finish(int delay) {
            if (mark == null || mark.getVisibility() != View.VISIBLE) return;
            if (delay == 0) {
                round++;
                mark.removeCallbacks(hide);
                gone();
            } else if (!hiding) {
                hiding = true;
                long now = android.os.SystemClock.uptimeMillis();
                due = Math.max(now + delay, notBefore);
                mark.postDelayed(hide, due - now);
            }
        }

        void covers(LorieView view, Rect part) {
            under = view;
            covers = part == null ? null : new Rect(part);
        }

        void rail(MainActivity activity, boolean open, boolean ready, boolean left) {
            if (!open || ready) {
                finish(open ? 400 : 0);
                return;
            }
            int[] box = left ? leftPaneBox(activity) : paneBox(activity);
            if (box != null) show(activity, box[0], box[1], box[2] - box[0], box[3] - box[1]);
        }

        void show(MainActivity activity, int x, int y, int w, int h) {
            FrameLayout frame = chromeRoot(activity);
            if (frame == null || w <= 20 || h <= 20) return;
            if (mark == null || mark.getParent() != frame) {
                clear();
                mark = new StudioLoadingIndicator(activity);
                mark.setClickable(true);
                mark.setElevation(dp(activity, 4));   // (over the panes' split handles, which crossed the mark)
                frame.addView(mark, new FrameLayout.LayoutParams(1, 1));
            }
            round++;
            mark.removeCallbacks(hide);
            hiding = false;
            FrameLayout.LayoutParams old = (FrameLayout.LayoutParams) mark.getLayoutParams();
            if (old.leftMargin != x || old.topMargin != y || old.width != w || old.height != h) {
                FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(w, h, Gravity.TOP | Gravity.START);
                lp.leftMargin = x;
                lp.topMargin = y;
                mark.setLayoutParams(lp);
            }
            mark.configure(!Boolean.FALSE.equals(themeDark), panelBackground(), dp(activity, 1));
            mark.setVisibility(View.VISIBLE);
        }
    }

    private static void showDockLoading(MainActivity activity, LorieView view, Rect outArea, boolean show) {
        activity.runOnUiThread(() -> {
            FrameLayout frame = chromeRoot(activity);
            dockLoader.covers(view, outArea);
            boolean turning = android.os.SystemClock.uptimeMillis() < dockLoader.notBefore && !dialogRegion;
            if (!(show || turning) || outArea == null || view == null || frame == null) {
                dockLoader.finish(outArea != null && !dialogRegion && outputDockedView(activity) ? 1200 : 0);
                return;
            }
            int[] at = new int[2], base = new int[2];
            view.getLocationInWindow(at);
            frame.getLocationInWindow(base);
            dockLoader.show(activity, at[0] - base[0] + outArea.left, at[1] - base[1] + outArea.top,
                    outArea.width(), outArea.height());
            if (!show) dockLoader.finish(1);   // (placed already: gone once the turn's wait is over and it is drawn)
        });
    }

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
            area.bottom += toolsInBottom(activity) && (contentNotView() || isPanelTab(chromeTab))
                    ? dp(activity, TOOLS_DP) : toolsBand(activity);
            int top = belowStrip(view, area.top + (tabStrip != null ? dp(activity, STRIP_DP) : 0)) + robloxBar(activity);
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
    static int belowStrip(View view, int fallback) {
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
        // (Studio's own QMenu colours, as PluginMenus' context menus.)
        int bgCol = dark ? 0xff191a1f : 0xffffffff;
        int borderCol = dark ? 0xff202227 : 0xffc8ccd4;
        int textCol = dark ? 0xffbcbec8 : 0xff191b1f;
        int dimCol = dark ? 0xff8a8e9a : 0xff8e949f;
        int rippleCol = dark ? 0x28ffffff : 0x18000000;

        LinearLayout list = new LinearLayout(activity);
        list.setOrientation(LinearLayout.VERTICAL);
        list.setPadding(0, dp(activity, 4), 0, dp(activity, 4));
        android.graphics.drawable.GradientDrawable bg = new android.graphics.drawable.GradientDrawable();
        bg.setColor(bgCol);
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
                    boolean changed = !tab.equals(ribbonTab);
                    if (changed) snapMode = false;
                    ribbonTab = tab;
                    if (playReady && chromeClient) {
                        toolsShown = true;
                        if (!playBarsShown) {
                            playBarsShown = true;
                            sendCommand(activity, "showui");
                        } else if (changed) {
                            dismissMenus(activity);
                        }
                    } else {
                        toolsShown = true;
                        if (changed) dismissMenus(activity);
                    }
                    updateChrome(activity);
                    applyCrop(activity);
                }
            });
            list.addView(row, new LinearLayout.LayoutParams(-1, -2));
        }
        ribbonTabPopup = pop;
        pop.showAsDropDown(anchor, 0, 0);
    }

    /** Home and Plugins select the ribbon's content; tapping the open tab folds the ribbon away (the arrow does too).
     *  In Play Client mode, tapping Home or Plugins unfolds the play bars directly (and tapping the open tab folds them). */
    private static void onRibbonTab(MainActivity activity, String tab) {
        if (playStarting && !playReady) return;   // the test's DataModel is not up yet
        boolean show = !(ribbonShown() && tab.equals(ribbonTab));
        if (!tab.equals(ribbonTab)) snapMode = false;
        ribbonTab = tab;
        boolean tabReset = false;
        if (playReady && chromeClient) {
            if (show) {
                toolsShown = true;
                if (!playBarsShown) {
                    playBarsShown = true;
                    sendCommand(activity, "showui");
                } else {
                    dismissMenus(activity);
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
            dismissMenus(activity);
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
        if (playStarting && !playReady) return;
        // Tools are a mode: tapping the active one again returns to camera navigation. From a
        // panel tab, script tab, or Studio Settings, a tool brings back the 3D view it works in.
        // (One command: the command file holds a single line, and the plugin closes the panel.)
        boolean fromSettings = false;
        boolean switchedScript = false;
        if (Runtime.isTablet(activity)) {
            fromSettings = settingsFront();
            leaveSettings(activity);
            switchedScript = switchOffScriptTab(activity);
        }
        boolean fromPanel = !"view".equals(chromeTab);
        boolean returningToView = fromPanel || fromSettings || switchedScript;
        if (returningToView) {
            chromeTab = "view";
            if (tool.equals(chromeTool)) {
                if (!switchedScript) {
                    if (fromPanel) sendCommand(activity, "tab:view");
                } else if (fromPanel) {
                    handler.postDelayed(() -> {
                        if (!activity.isDestroyed()) sendCommand(activity, "tab:view");
                    }, 150);
                }
                updateChrome(activity);
                syncToolWindow(activity);
                updateTabStrip(activity);
                applyCrop(activity);
                return;
            }
            chromeTool = tool;
        } else {
            chromeTool = tool.equals(chromeTool) ? null : tool;
        }
        String toolCmd = "tool:" + (chromeTool == null ? "none" : chromeTool);
        if (switchedScript) {
            // Let fill.py read switchOffScriptTab()'s "viewtab" before writing the tool command.
            handler.postDelayed(() -> {
                if (!activity.isDestroyed()) sendCommand(activity, toolCmd);
            }, 150);
        } else {
            sendCommand(activity, toolCmd);
        }
        updateChrome(activity);
        if (returningToView) {
            syncToolWindow(activity);
            updateTabStrip(activity);
        }
        // The plugin's layout may not change when a tool changes, so its file observer may
        // never fire. Update touch routing now instead of leaving the previous tool mode active.
        applyCrop(activity);
    }

    private static void clearSharedSlotPeer(MainActivity activity, String tab) {
        // In wide / tablet landscape, Toolbox lives in the left pane (col 3 row 0) while Terrain Editor
        // lives in the right pane (col 2 row 1), so they do not share a slot and can stay open together.
        if ((wideTablet(activity) || railsShown(activity)) && ("toolbox".equals(tab) || "terrain".equals(tab))) return;
        String peer = sharedSlotPeer(tab);
        if (peer == null) return;
        String peerName = panelName(peer);
        String prefix = peerName + " ";
        toolRects.keySet().removeIf(k -> k.startsWith(prefix));
        if (openPanels.contains(peer)) {
            closePanelTab(activity, peer);
            if (!dockOnly(peer)) TOOL_WINDOWS.execute(() -> PluginMenus.ask("tool hide " + peerName));
        } else {
            TOOL_WINDOWS.execute(() -> PluginMenus.ask("tool hide " + peerName));
        }
    }

    /** A panel's tab opened, or closed when open, from elsewhere (Plugins > Manage Plugins in PluginMenus). */
    public static void togglePanelTab(MainActivity activity, String tab) {
        handler.post(() -> {
            if (!activity.isDestroyed()) onPanelButton(activity, tab);
        });
    }

    private static void onPanelButton(MainActivity activity, String tab) {
        if ((playReady || playStarting) && disabledInPlay(tab)) return;
        // Over Studio Settings the button brings its panel in front (Settings stays open behind it), open or not.
        if (settingsFront()) {
            leaveSettings(activity);
            clearSharedSlotPeer(activity, tab);
            boolean wasOpen = openPanels.contains(tab);
            if (isPanelTab(tab)) openPanels.add(tab);
            if (!wasOpen) {
                reopenStudioPanel(tab);
                if (dockPanelNow(activity, tab)) {
                    dockFront = tab;
                    dockSeen.remove(panelName(tab));
                    dockChanged(activity);
                } else if ((("terrain".equals(tab) || "accessory".equals(tab)) && wideBars(activity) && !railsShown(activity))
                        || ("comments".equals(tab) && wideTablet(activity))) {
                    paneTab = tab;
                    paneWanted = null;
                    paneRechecked.clear();
                    applyPaneInset(activity);
                } else if ("toolbox".equals(tab) && wideTablet(activity)) {
                    leftPaneWanted = null;
                    leftPaneRechecked.clear();
                    applyPaneInset(activity);
                }
            } else if (dockPanels(activity).contains(tab)) {
                dockFront = tab;
                dockChanged(activity);
            } else if (inPane(activity, tab)) {
                paneTab = tab;
                paneWanted = null;
                paneRechecked.clear();
                updatePane(activity);
            }
            selectTab(activity, tab);
            return;
        }
        // A lit button is a toggle: it closes its panel, also one open behind another tab (the tab strip brings an
        // open one to the front; tapped here it used to be brought forward instead of closed).
        if (openPanels.contains(tab) && railsShown(activity) && railSide(tab) != 0
                && !(railSide(tab) < 0 ? inLeftPane(activity, tab) : inPane(activity, tab))) {
            selectTab(activity, tab);   // (under the rails: open, not in its pane: shown there)
            return;
        }
        if (openPanels.contains(tab)) {   // toggled off, unless a docked or pane panel isn't currently shown in front
            if (dockPanels(activity).contains(tab)) {
                boolean hiddenByScript = !playReady && !playStarting && (scriptOpen || Boolean.TRUE.equals(scriptShownNow));
                if (!tab.equals(dockShown(activity)) || !"view".equals(chromeTab) || hiddenByScript) {
                    dockFront = tab;
                    dockChanged(activity);
                    switchOffScriptTab(activity);
                    selectTab(activity, "view");
                    return;
                }
            } else if (inPane(activity, tab) && !tab.equals(paneTab) && !(pairTab(tab) && pairTab(paneTab) && paneStacksNow(activity))) {
                paneTab = tab;
                paneWanted = null;
                paneRechecked.clear();
                updatePane(activity);
                return;
            }
            closePanelTab(activity, tab);
            return;
        }
        clearSharedSlotPeer(activity, tab);
        if (isPanelTab(tab)) openPanels.add(tab);
        if (!"explorer".equals(tab) && !"properties".equals(tab) && !"output".equals(tab)) {
            String prefix = panelName(tab) + " ";
            toolRects.keySet().removeIf(k -> k.startsWith(prefix));
        }
        if (wideTablet(activity) && "view".equals(chromeTab) && !scriptOpen
                && ("toolbox".equals(tab) || "animation".equals(tab)))
            TurnCover.opening(activity.getLorieView(), handler, tab);
        reopenStudioPanel(tab);
        if (dockPanelNow(activity, tab)) {
            dockFront = tab;
            dockSeen.remove(panelName(tab));
            dockChanged(activity);
        } else if ((("terrain".equals(tab) || "accessory".equals(tab)) && wideBars(activity) && !railsShown(activity))
                || ("comments".equals(tab) && wideTablet(activity))) {
            paneTab = tab;
            paneWanted = null;
            paneRechecked.clear();
            applyPaneInset(activity);
        } else if ("toolbox".equals(tab) && wideTablet(activity)) {
            leftPaneWanted = null;
            leftPaneRechecked.clear();
            applyPaneInset(activity);
        }
        selectTab(activity, tab);   // (under the rails: into its rail's pane)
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
        else if ("terrain".equals(tab)) openStudioAction("toggleTerrainToolsDockAction", "Terrain Editor", tab);
        else if ("plugins".equals(tab)) openStudioAction("managePluginsAction", "Plugin Management", tab);
    }

    /** Studio's Animation Editor (its Clip Editor, Avatar > Animation Editor on a desktop): the built-in
     *  AnimationClipEditor plugin's panel, opened with Studio's own action. The plugin loads lazily: the first press
     *  of a session left the action checked and no panel (emulator, 2026-11-25), and pressed off and on again its
     *  panel came up. So if it does not appear, it is pressed twice more. Aborts promptly if the user leaves the tab. */
    private static void openAnimationEditor() {
        TOOL_WINDOWS.execute(() -> {
            String name = "Animation Editor";
            dockOpening.add("animation");
            try {
                openAnimationEditorNow(name);
            } finally {
                dockOpening.remove("animation");
            }
        });
    }

    private static void openAnimationEditorNow(String name) {
        if (!openPanels.contains("animation") || !pressStudioAction("animationEditorAction")) return;
        if (waitPanel(name, 2500, "animation") || !openPanels.contains("animation")) return;
        // Pressed off, the plugin makes its panel (closed); pressed on again ~1.5 s later, it shows it. Off and on at
        // once left it checked and still without a panel (emulator, 2026-11-25).
        org.json.JSONObject r = PluginMenus.ask("qchecked animationEditorAction");
        if (r != null && r.optBoolean("checked")) {
            // The first press can still be loading the plugin (over 2.5 s on the POCO): toggled then, the late panel
            // and the presses crossed and the editor ended closed under an open tab, black (2026-12-14).
            if (waitPanel(name, 3000, "animation") || !openPanels.contains("animation")) return;
            PluginMenus.ask("qaction animationEditorAction");
            long until = android.os.SystemClock.uptimeMillis() + 1500;
            while (android.os.SystemClock.uptimeMillis() < until) {
                if (!openPanels.contains("animation")) return;
                try {
                    Thread.sleep(200);
                } catch (InterruptedException e) {
                    return;
                }
            }
        }
        if (!openPanels.contains("animation")) return;
        // Pressed only when off: pressed while on, it closed the editor the late load had just opened.
        if (!animationEditorChecked()) PluginMenus.ask("qaction animationEditorAction");
        waitPanel(name, 12000, "animation");
    }

    private static boolean animationEditorChecked() {
        org.json.JSONObject r = PluginMenus.ask("qchecked animationEditorAction");
        return r != null && r.optBoolean("checked");
    }

    /** The band's Animation Editor gone while its tab is open (its action off in Studio): opened again, once per tab. */
    private static volatile boolean animationReopened;

    /** Studio's panel NAME opened with its checkable action ACTION (an objectName), unless it is open. */
    private static void openStudioAction(String action, String name, String tab) {
        TOOL_WINDOWS.execute(() -> {
            if (dockOnly(tab)) dockOpening.add(tab);
            try {
                if (pressStudioAction(action)) waitPanel(name, 12000, tab);
            } finally {
                dockOpening.remove(tab);
                if (("terrain".equals(tab) || "accessory".equals(tab)) && themeActivity != null) {
                    handler.post(() -> {
                        paneWanted = null;
                        updatePane(themeActivity);
                    });
                }
            }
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
        if (selName == null && !inputHasSel) {   // (Studio's action is disabled then: triggered, nothing happened)
            android.widget.Toast.makeText(activity, "Select the accessory (or model) to upload first.",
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
            if ("toolbox".equals(tab) && themeActivity != null) {
                handler.post(() -> {
                    leftPaneWanted = null;
                    updateLeftPane(themeActivity);
                });
            } else if ("comments".equals(tab) && themeActivity != null && wideTablet(themeActivity)) {
                handler.post(() -> {
                    paneWanted = null;
                    updatePane(themeActivity);
                });
            }
        });
    }

    /** The ribbon's AI button: the AI tab, with Roblox's assistant or the chat, whichever was used last. */
    private static void onAiButton(MainActivity activity) {
        onPanelButton(activity, aiTab(activity));
    }

    private static String aiTab(Context ctx) {
        return openPanels.contains("assistant") || (!openPanels.contains(AGENTS)
                && player.studiodroid.settings.AiAssistantViews.robloxNext(ctx)) ? "assistant" : AGENTS;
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
            if (tab != null && !tab.equals(chromeTab) && !((dockOnly(tab) || "terrain".equals(tab)
                    || (("toolbox".equals(tab) || "comments".equals(tab)) && themeActivity != null && wideTablet(themeActivity)))
                    && openPanels.contains(tab))) return false;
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
        boolean tablet = wideTablet(activity);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(dp(activity, tablet ? 58 : 62), -1);
        int hm = dp(activity, tablet ? 1 : 2);
        lp.setMargins(hm, 0, hm, 0);
        row.addView(cell, lp);
        ribbonCells.add(new Object[] {cell, key});
    }

    /** A ribbon button that acts on the selection through the touch plugin ("act:NAME"): the edit DataModel's, or in
     * a play test the side on screen's. */
    private static void ribbonAct(MainActivity activity, LinearLayout row, String icon, String label, String act) {
        ribbonCell(activity, row, icon, label, "act", v -> {
            if (playStarting && !playReady) return;   // (the Client side: dimmed)
            viewForPlayAction(activity);
            String command = "parts".equals(act) ? act : "act:" + act;
            if (ViewportMenus.is(command)) openMenu(activity, command, v);
            else sendCommand(activity, command);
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

    /** Adds the transform tools (inline on tablets, or the Tools bottom-row toggle on phones) and Snap grid cells
     *  shared across Home, Avatar, and Model. */
    private static void addTransformAndSnap(MainActivity activity, LinearLayout row) {
        if (Runtime.isTablet(activity)) {
            for (int i = 0; i < TOOLS.length; i++) {
                final String tool = TOOLS[i];
                ribbonCell(activity, row, tool, TOOL_LABELS[i], "tool:" + tool, v -> onTool(activity, tool));
            }
            ribbonLine(activity, row);
        } else {
            ribbonCell(activity, row, "wrench", "Tools", "toolsrow", v -> toggleBottomTools(activity));
        }
        View snap = barCell(activity, "snap", snapSummary(), false, v -> {
            if (playStarting && !playReady) return;   // (Server mode: its own snap)
            snapMode = true;
            dismissMenus(activity);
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
            ribbonCell(activity, row, "commandbar", "Cmd Bar", "cmdbar", v -> CommandBar.showOrHide(activity));
            ribbonCell(activity, row, "explorer", "Explorer", "panel:explorer", v -> onPanelButton(activity, "explorer"));
            ribbonCell(activity, row, "properties", "Properties", "panel:properties", v -> onPanelButton(activity, "properties"));
            ribbonLine(activity, row);
            ribbonCell(activity, row, "assistant", "AI", "panel:assistant", v -> onAiButton(activity));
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
            ribbonLine(activity, row);
            ribbonCell(activity, row, "terrain", "Terrain", "panel:terrain", v -> onPanelButton(activity, "terrain"));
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
            ribbonCell(activity, row, "terrain", "Terrain", "panel:terrain", v -> onPanelButton(activity, "terrain"));
            ribbonCell(activity, row, "assets", "Assets", "panel:assets", v -> onPanelButton(activity, "assets"));
            ribbonCell(activity, row, "output", "Output", "panel:output", v -> onPanelButton(activity, "output"));
            ribbonCell(activity, row, "commandbar", "Cmd Bar", "cmdbar", v -> CommandBar.showOrHide(activity));
            ribbonCell(activity, row, "comments", "Comments", "panel:comments", v -> onPanelButton(activity, "comments"));
            ribbonCell(activity, row, "zoom", "Zoom To", "zoom", v -> zoomTo(activity));
            chromeZoom = row.getChildAt(row.getChildCount() - 1);
            ribbonCell(activity, row, "viewselector", "View Cube", "viewselector", v -> toggleViewSelector(activity));
            readViewSelector(activity);
            ribbonLine(activity, row);
            ribbonCell(activity, row, "screenshot", "Capture", "screenshot", v -> ViewportCapture.screenshot(activity));
            ribbonCell(activity, row, "record", "Record", "record", v -> ViewportCapture.toggleRecording(activity));
            ribbonLine(activity, row);
            ribbonCell(activity, row, "assistant", "AI", "panel:assistant", v -> onAiButton(activity));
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

    private static Typeface codeFont;

    /** Studio's code font (its CommandBarFont and script editor's "Fira Mono"), from the installed Studio. */
    static Typeface codeFont(Context ctx) {
        if (codeFont == null) {
            codeFont = Typeface.MONOSPACE;
            for (File dir : studioVersions(ctx)) {
                File font = new File(dir, "StudioFonts/FiraMono-Regular.ttf");
                if (font.isFile()) {
                    try { codeFont = Typeface.createFromFile(font); } catch (RuntimeException ignored) { }
                    break;
                }
            }
        }
        return codeFont;
    }

    /** The bars' font, for PluginMenus' copies of Studio's menus. */
    static Typeface uiFont(Context ctx) {
        return classicFont(ctx);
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
            sendCommand(activity, chromePaused ? "resume" : "pause");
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
                    int fullW = a.width() + view.getExtraLeftInset() + view.getExtraRightInset();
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
    /** Studio's View Selector (the orientation cube in the 3D view's corner) shown, as Studio saved it; null: not
     *  read yet. Its plugin (ViewSelector.rbxm) is one studio.sh keeps in mobile mode. */
    private static volatile Boolean viewSelectorOn;
    private static long viewSelectorAskedAt;

    /** The View Cube button lit as Studio has the cube (its "Show View Selector" action, checkable and saved). Asked
     *  at most every 3 s: refreshChrome asks again until Studio is up to answer. */
    private static void readViewSelector(MainActivity activity) {
        long now = android.os.SystemClock.uptimeMillis();
        if (now - viewSelectorAskedAt < 3000) return;
        viewSelectorAskedAt = now;
        TOOL_WINDOWS.execute(() -> {
            org.json.JSONObject r = PluginMenus.ask("qchecked viewSelectorAction");
            if (r == null || !r.optBoolean("found")) return;
            boolean on = r.optBoolean("checked");
            if (Boolean.valueOf(on).equals(viewSelectorOn)) return;
            viewSelectorOn = on;
            handler.post(() -> refreshChrome(activity));
        });
    }

    /** The orientation cube shown or put away (Studio's View > Show View Selector). */
    private static void toggleViewSelector(MainActivity activity) {
        if (playStarting && !playReady) return;
        viewSelectorOn = !Boolean.TRUE.equals(viewSelectorOn);   // lit at once; Studio's own state read back below
        refreshChrome(activity);
        TOOL_WINDOWS.execute(() -> {
            PluginMenus.ask("qaction viewSelectorAction");
            android.os.SystemClock.sleep(500);   // (its plugin sets the tick a moment after the press)
            org.json.JSONObject r = PluginMenus.ask("qchecked viewSelectorAction");
            if (r == null || !r.optBoolean("found")) return;
            viewSelectorOn = r.optBoolean("checked");
            handler.post(() -> refreshChrome(activity));
        });
    }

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
        cell.setOnClickListener(v -> insertObject(activity, v));
        return cell;
    }

    private static void insertObject(MainActivity activity, View anchor) {
        if (playStarting && !playReady) return;
        // What it inserts shows in the 3D view, behind panel tabs and the script editor.
        if (!playReady && (isPanelTab(chromeTab) || scriptOpen)) selectTab(activity, "view");
        viewForPlayAction(activity);
        openMenu(activity, "insertobject", anchor);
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
        CLASSIC.put("viewselector", ribbon + "View/View-Selector.png");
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
        if ("addons".equals(name)) {
            return player.studiodroid.ui.AddonIcon.bitmap(ctx, dp(ctx, 20), !Boolean.FALSE.equals(themeDark));
        }
        if ("commandbar".equals(name)) {
            return CommandBar.iconBitmap(ctx, dp(ctx, 24), !Boolean.FALSE.equals(themeDark));
        }
        if ("screenshot".equals(name)) {
            return ViewportCapture.screenshotIcon(ctx, dp(ctx, 24), !Boolean.FALSE.equals(themeDark));
        }
        if ("record".equals(name)) {
            return ViewportCapture.recordIcon(ctx, dp(ctx, 24), !Boolean.FALSE.equals(themeDark), ViewportCapture.isRecording());
        }
        if (AGENTS.equals(name)) name = "assistant";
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
            case "animation": path = "WidgetIcons/Dark/Large/AnimationEditor"; break;
            case "accessory": path = "WidgetIcons/Dark/Large/AccessoryFittingTool"; break;
            case "terrain": path = "WidgetIcons/Dark/Large/TerrainEditor"; break;
            case "plugins": path = "WidgetIcons/Dark/Large/ManagePlugins"; break;
            case "upload": path = "InsertableObjects/Dark/Standard/PublishService"; break;
            case "script": path = "InsertableObjects/Dark/Standard/Script"; break;
            case "viewselector": path = "../Lua/Terrain/Dark/Large/TerrainBrushTypeCube"; break;   // (a cube)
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
        showRibbonTabs(activity);
        if (ribbonTabPicker != null) {
            ribbonTabPicker.setText(ribbonTabLabel(ribbonTab).toUpperCase(java.util.Locale.ROOT));
            ribbonTabPicker.setContentDescription(ribbonTab + " tab");
            if (restyle(ribbonTabPicker, shown)) {
                ribbonTabPicker.setTextColor(shown ? C_TAB_TEXT_SELECTED : C_TAB_TEXT);
                ribbonTabPicker.setBackground(shown ? tabMarker(C_TAB_SELECTED, activity)
                        : new RippleDrawable(ColorStateList.valueOf(RIPPLE), null, null));
            }
            ribbonTabPicker.setAlpha(playStarting && !playReady ? C_DISABLED : 1f);
            if (ribbonTabArrow != null) ribbonTabArrow.setAlpha(playStarting && !playReady ? C_DISABLED : 1f);
        }
        for (int i = 0; i < RIBBON_TABS.length; i++) {   // (both kept up to date: either may be shown after a turn)
            if (ribbonTabViews[i] == null) continue;
            boolean on = shown && RIBBON_TABS[i].equals(ribbonTab);
            if (restyle(ribbonTabViews[i], on)) {
                ribbonTabViews[i].setTextColor(on ? C_TAB_TEXT_SELECTED : C_TAB_TEXT);
                ribbonTabViews[i].setBackground(on ? tabMarker(C_TAB_SELECTED, activity)
                        : new RippleDrawable(ColorStateList.valueOf(RIPPLE), null, null));
            }
            ribbonTabViews[i].setAlpha(playStarting && !playReady ? C_DISABLED : 1f);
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
                int want = railsShown(activity) ? View.GONE : View.VISIBLE;   // (the left rail has the tools)
                if (cell.getVisibility() != want) cell.setVisibility(want);
                boolean toolsOff = playStarting && !playReady;
                cellStyle(cell, !toolsOff && bottomToolsShown, activity);
                cell.setAlpha(toolsOff ? C_DISABLED : 1f);
            } else if (key.startsWith("tool:")) {
                boolean toolsOff = playStarting && !playReady;
                cellStyle(cell, view && !toolsOff && key.substring(5).equals(chromeTool), activity);
                cell.setAlpha(toolsOff ? C_DISABLED : 1f);
            } else if (key.startsWith("panel:")) {
                String panel = key.substring(6);
                if ("assistant".equals(panel)) panel = aiTab(activity);
                boolean off = test && disabledInPlay(panel);
                boolean panelShown = !settingsFront() && (panel.equals(chromeTab)
                        || (dockPanelNow(activity, panel) && panel.equals(dockShown(activity)) && "view".equals(chromeTab))
                        || inPane(activity, panel)
                        || inLeftPane(activity, panel));
                cellStyle(cell, bars && !off && panelShown, activity);
                cell.setAlpha(off ? C_DISABLED : 1f);
                if ("panel:comments".equals(key)) {
                    int want = commentsShown && !test ? View.VISIBLE : View.GONE;
                    if (cell.getVisibility() != want) cell.setVisibility(want);
                }
            } else if ("act".equals(key) || "snap".equals(key) || "insert".equals(key)) {
                // Edit actions: dimmed only while a test starts. On either side they go to that side's plugin.
                cell.setAlpha(playStarting && !playReady ? C_DISABLED : 1f);
            } else if ("upload".equals(key)) {
                cell.setAlpha(test ? C_DISABLED : 1f);
            } else if ("viewselector".equals(key)) {
                if (viewSelectorOn == null && uiReady) readViewSelector(activity);
                cellStyle(cell, Boolean.TRUE.equals(viewSelectorOn), activity);
                cell.setAlpha(playStarting && !playReady ? C_DISABLED : 1f);
            } else if ("cmdbar".equals(key)) {
                cellStyle(cell, CommandBar.isOpen(), activity);
                cell.setAlpha(playStarting && !playReady ? C_DISABLED : 1f);
            } else if ("screenshot".equals(key)) {
                cell.setAlpha(playStarting && !playReady ? C_DISABLED : 1f);
            } else if ("record".equals(key)) {
                recordCell(activity, cell);
                cell.setAlpha(playStarting && !playReady ? C_DISABLED : 1f);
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
        chromeToolsRow.setVisibility(bars && toolsInBottom(activity) && !contentNotView() && !isPanelTab(chromeTab)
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

    /** The Record button. While recording it is the stop button, with the time recorded so far. */
    private static void recordCell(MainActivity activity, LinearLayout cell) {
        boolean rec = ViewportCapture.isRecording();
        cellStyle(cell, rec, activity);
        ((ImageView) cell.getChildAt(0)).setImageBitmap(ViewportCapture.recordIcon(activity, dp(activity, 24),
                !Boolean.FALSE.equals(themeDark), rec));
        TextView label = (TextView) cell.getChildAt(1);
        setTextIfChanged(label, rec ? "Stop " + ViewportCapture.elapsed() : "Record");
        label.setTextSize(rec ? 11 : 13);   // (the time fits the button's width)
        cell.setContentDescription(rec ? "Stop recording" : "Record");
    }

    private static void updateRecordCell(MainActivity activity) {
        for (Object[] c : ribbonCells)
            if ("record".equals(c[1])) recordCell(activity, (LinearLayout) c[0]);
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



    /** How much desktop mode is enlarged, in percent. The phone's own screen: to ~720 px of height. Another display
     *  (a scrcpy window on a PC, a monitor) is seen from further away with larger pixels: by its density, Studio's own
     *  size up to 200 dpi, whatever the window's size. */
    static int desktopScale(int shortSide, int density, boolean phoneScreen) {
        int scale = phoneScreen ? Math.max(130, Math.round(shortSide * 100f / 720f)) : Math.max(100, density / 2);
        return Math.round(Math.min(220, scale) / 10f) * 10;
    }

    /** A custom X screen size (mobile mode), or scaled desktop mode (null), enlarged for the display it is on. */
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
        android.view.Display display = ((android.view.WindowManager) ctx.getSystemService(Context.WINDOW_SERVICE)).getDefaultDisplay();
        int scale = desktopScale(Math.min(dm.widthPixels, dm.heightPixels), dm.densityDpi,
                display.getDisplayId() == android.view.Display.DEFAULT_DISPLAY);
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
            TextView cancel = textAction(activity, "Cancel", v -> leaveSignIn(activity));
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
                if (restartInDesktop(activity)) return;
                setMobileMode(activity, false);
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

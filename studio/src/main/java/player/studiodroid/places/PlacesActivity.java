package player.studiodroid.places;

import player.studiodroid.R;
import player.studiodroid.home.HomeActivity;
import player.studiodroid.home.LogoHandoff;
import player.studiodroid.overlay.MobileOverlay;
import player.studiodroid.runtime.Runtime;
import player.studiodroid.runtime.RuntimeService;
import player.studiodroid.settings.AddonsActivity;
import player.studiodroid.settings.FastFlagsActivity;
import player.studiodroid.settings.StudioSettingsActivity;
import player.studiodroid.ui.StudioLook;
import player.studiodroid.ui.StudioMenu;
import player.studiodroid.ui.StudioTheme;

import android.app.Activity;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.Editable;
import android.text.TextWatcher;
import android.util.Log;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.Button;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.PopupMenu;
import android.widget.PopupWindow;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Mobile mode's place picker, standing in for Studio's start page and styled like it: a side menu (New
 * File, Home, My Experiences, each group, other creators, Local Files, Templates), Home with rows of
 * recent experiences and templates, and card grids with each experience's thumbnail, privacy, modified
 * date and creator. The list comes from scripts/places.py in the rootfs (it reads the account Studio
 * signed in with); the last one is kept and shown at once while a fresh one loads.
 */
public class PlacesActivity extends Activity {
    private static final String TAG = "StudioDroid";
    // Studio's start page (dark): page and side menu, cards, borders, the FILE bar.
    /** Studio's Start page colours, dark or light (StudioTheme; set in onCreate). */
    private static int NAV, PANEL, RAISE, LINE, TEXT, TEXT2, DIM, ACCENT, WASH, FILEBAR, FIELD, COVER, BADGE, PRESS;
    private boolean builtDark;

    /** Prevent the Studio home-page watcher from putting a second picker above this one. */
    public static volatile boolean active;
    private static boolean lowMemoryPopupShown;

    /** Open the selected place in desktop mode instead of the touch layout. */
    public static final String EXTRA_DESKTOP = "desktop";
    /** The touch layout's File > New ("new") or File > Recent ("recent"). */
    public static final String EXTRA_START = "start";
    /** From the home screen's hand-off (HomeActivity.toPlaces): its background and the mark's size. */
    private boolean desktop;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private ExecutorService pool;
    private TextView templateStatus;
    /** Icon downloads and decodes, apart from pool: a page of icons queued there delayed opening a place. */
    private ExecutorService iconPool;
    /** Decoded icons by URL, for the app's life: each search keystroke redraws every card, and decoded them all
     *  again. Small (at most 384 px, RGB 565). */
    private static final android.util.LruCache<String, Bitmap> iconCache = new android.util.LruCache<String, Bitmap>(8 << 20) {
        @Override protected int sizeOf(String key, Bitmap b) { return b.getByteCount(); }
    };

    /** Evict cached place thumbnails when editing in Studio or under Android memory pressure. */
    public static void clearIconCache() {
        iconCache.evictAll();
    }
    /** The search box redraws the page once typing pauses, not on every keystroke. */
    private final Runnable searchDraw = this::draw;
    /** A load or icon fetch can finish after this screen was left; it must not touch the views or the
     *  shut-down pool then (a rejected task would kill the whole app). */
    private volatile boolean dead;
    /** A cached signed-out result is not authoritative until this launch checks Studio's registry. */
    private volatile boolean fresh;
    private float dp;
    private LinearLayout list;
    private ScrollView scroll;
    private TextView subtitle, state, pageTitle;
    private EditText search;
    private JSONObject data;
    /** The side menu's page: home, mine, group:N (section index), others, files, templates. */
    private String page = "home";
    private FrameLayout frame;
    private View drawer, scrim;
    private LinearLayout drawerItems;
    private int loadGeneration;
    private long switchingTo;
    private View switchingScreen;
    private JSONObject accountList;
    private boolean accountsLoading;
    private PopupWindow accountPopup;
    private LinearLayout accountMenu;
    private boolean offlineMode;
    private JSONObject offlineCacheStats;
    private volatile boolean cachingOffline;
    private boolean selectingFiles;
    private final java.util.LinkedHashSet<String> selectedFiles = new java.util.LinkedHashSet<>();
    private boolean fileOpRunning;
    private LinearLayout normalBar, selectionBar, fileActionBar;
    private TextView selectionCount, selectAllBtn, renameBtn, duplicateBtn, deleteBtn;

    private void applyTheme() {
        builtDark = StudioTheme.dark(this);
        StudioTheme.record(this);   // the theme Studio starts in (studio.sh): the phone's mode, for "automatic"
        NAV = StudioTheme.pick(this, 0xff1f2024, 0xfff2f2f4);
        PANEL = StudioTheme.pick(this, 0xff1f2024, 0xffffffff);
        RAISE = StudioTheme.pick(this, 0xff2b2d33, 0xffeeeff1);
        LINE = StudioTheme.pick(this, 0xff303136, 0xffdcdde1);
        TEXT = StudioTheme.pick(this, 0xffffffff, 0xff202227);
        TEXT2 = StudioTheme.pick(this, 0xffd5d7dd, 0xff494d5a);
        DIM = StudioTheme.pick(this, 0xffa2a4ab, 0xff6a6f81);
        ACCENT = StudioTheme.pick(this, 0xff335fff, 0xff335fff);
        WASH = StudioTheme.pick(this, 0xff3a3c44, 0xffdfe3f2);
        FILEBAR = StudioTheme.pick(this, 0xff353535, 0xfff3f3f3);
        FIELD = StudioTheme.pick(this, 0xff16171a, 0xfff7f7f8);
        COVER = StudioTheme.pick(this, 0xff121215, 0xffffffff);
        BADGE = StudioTheme.pick(this, 0xff35373d, 0xffe4e5e8);
        PRESS = StudioTheme.pick(this, 0x22ffffff, 0x14000000);
    }

    @Override
    protected void onStart() {
        super.onStart();
        active = true;
    }

    @Override
    protected void onResume() {
        super.onResume();
        StudioTheme.syncPending(this);
        // The theme or offline mode was changed elsewhere (File menu / Studio Settings) while behind.
        if (builtDark != StudioTheme.dark(this) || offlineMode != Runtime.offlineMode(this))
            recreate();
    }

    @Override
    protected void onStop() {
        active = false;
        super.onStop();
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        if (Runtime.isTablet(this))
            setRequestedOrientation(android.content.pm.ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE);
        StudioTheme.syncPending(this);
        applyTheme();
        active = true;
        offlineMode = Runtime.offlineMode(this);
        if (offlineMode) page = "files";
        desktop = getIntent().getBooleanExtra(EXTRA_DESKTOP, false);
        requestWindowFeature(Window.FEATURE_NO_TITLE);
        StudioTheme.systemBars(this, NAV);
        dp = getResources().getDisplayMetrics().density;
        // Avoid four simultaneous downloads and full-size icon decodes while Studio is starting.
        pool = Executors.newFixedThreadPool(Runtime.lowMemoryDevice(this) ? 1 : 2);
        iconPool = Executors.newSingleThreadExecutor();

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(PANEL);

        // Studio's thin FILE bar, then the page's own bar with the side menu button.
        LinearLayout fileBar = new LinearLayout(this);
        fileBar.setBackgroundColor(FILEBAR);
        fileBar.setGravity(Gravity.CENTER_VERTICAL);
        TextView file = text("FILE", 12, TEXT2, false);
        file.setGravity(Gravity.CENTER);
        file.setPadding(px(12), 0, px(12), 0);
        file.setBackground(pressable());
        file.setOnClickListener(v -> showFileMenu(v));
        fileBar.addView(file, new LinearLayout.LayoutParams(-2, -1));
        // Keep the popup anchor around the account label, rather than the whole remaining bar.
        fileBar.addView(new View(this), new LinearLayout.LayoutParams(0, 1, 1));
        subtitle = text(offlineMode ? "Offline mode  •  Local files" : "", 12, TEXT2, false);
        subtitle.setGravity(Gravity.END | Gravity.CENTER_VERTICAL);
        subtitle.setPadding(0, 0, px(12), 0);
        // The account: switch between the accounts Studio is signed in with.
        subtitle.setOnClickListener(v -> {
            if (!offlineMode) showAccounts(v);
        });
        fileBar.addView(subtitle, new LinearLayout.LayoutParams(-2, -1));
        root.addView(fileBar, new LinearLayout.LayoutParams(-1, px(32)));

        LinearLayout bar = new LinearLayout(this);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setBackgroundColor(NAV);
        bar.setPadding(px(4), px(6), px(12), px(6));
        TextView menu = text("\u2630", 22, TEXT, false);
        menu.setGravity(Gravity.CENTER);
        menu.setBackground(pressable());
        menu.setContentDescription("Menu");
        menu.setOnClickListener(v -> showDrawer(true));
        bar.addView(menu, new LinearLayout.LayoutParams(px(48), px(48)));
        pageTitle = text(pageName(page), 22, TEXT, true);
        pageTitle.setPadding(px(6), 0, 0, 0);
        bar.addView(pageTitle, new LinearLayout.LayoutParams(0, -2, 1));
        normalBar = bar;
        root.addView(bar);

        selectionBar = new LinearLayout(this);
        selectionBar.setGravity(Gravity.CENTER_VERTICAL);
        selectionBar.setBackgroundColor(NAV);
        selectionBar.setPadding(px(4), px(6), px(12), px(6));
        selectionBar.setVisibility(View.GONE);
        TextView cancelSelect = text("\u2715", 20, TEXT, false);
        cancelSelect.setGravity(Gravity.CENTER);
        cancelSelect.setBackground(pressable());
        cancelSelect.setContentDescription("Cancel selection");
        cancelSelect.setOnClickListener(v -> exitFileSelection());
        selectionBar.addView(cancelSelect, new LinearLayout.LayoutParams(px(48), px(48)));
        selectionCount = text("0 selected", 19, TEXT, true);
        selectionCount.setPadding(px(6), 0, px(8), 0);
        selectionBar.addView(selectionCount, new LinearLayout.LayoutParams(0, -2, 1));
        selectAllBtn = text("Select All", 14, ACCENT, true);
        selectAllBtn.setGravity(Gravity.CENTER);
        selectAllBtn.setPadding(px(12), px(10), px(12), px(10));
        selectAllBtn.setBackground(pressable());
        selectAllBtn.setOnClickListener(v -> toggleSelectAllFiles());
        selectionBar.addView(selectAllBtn, new LinearLayout.LayoutParams(-2, -2));
        root.addView(selectionBar);

        // search (filters the page)
        search = new EditText(this);
        search.setHint("Search");
        search.setHintTextColor(DIM);
        search.setTextColor(TEXT);
        search.setTextSize(15);
        search.setSingleLine(true);
        search.setBackground(round(FIELD, px(8), LINE));
        search.setPadding(px(14), px(9), px(14), px(9));
        search.addTextChangedListener(new TextWatcher() {
            public void beforeTextChanged(CharSequence s, int a, int b, int c) {}
            public void onTextChanged(CharSequence s, int a, int b, int c) {}
            public void afterTextChanged(Editable s) {
                handler.removeCallbacks(searchDraw);
                handler.postDelayed(searchDraw, 150);
            }
        });
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(-1, -2);
        slp.setMargins(px(12), px(2), px(12), px(4));
        root.addView(search, slp);
        templateStatus = text("", 14, TEXT, false);
        templateStatus.setPadding(px(16), px(8), px(16), px(8));
        templateStatus.setVisibility(View.GONE);
        root.addView(templateStatus, new LinearLayout.LayoutParams(-1, -2));

        scroll = new ScrollView(this);
        list = new LinearLayout(this);
        list.setOrientation(LinearLayout.VERTICAL);
        list.setPadding(px(12), px(4), px(12), px(28));
        scroll.addView(list);
        root.addView(scroll, new LinearLayout.LayoutParams(-1, 0, 1));

        fileActionBar = new LinearLayout(this);
        fileActionBar.setOrientation(LinearLayout.VERTICAL);
        fileActionBar.setBackgroundColor(NAV);
        fileActionBar.setVisibility(View.GONE);
        View actionDivider = new View(this);
        actionDivider.setBackgroundColor(LINE);
        fileActionBar.addView(actionDivider, new LinearLayout.LayoutParams(-1, Math.max(1, px(1))));
        LinearLayout actionRow = new LinearLayout(this);
        actionRow.setOrientation(LinearLayout.HORIZONTAL);
        actionRow.setGravity(Gravity.CENTER_VERTICAL);
        actionRow.setPadding(px(8), px(6), px(8), px(8));
        renameBtn = fileActionButton("Rename", TEXT, this::promptRenameSelected);
        duplicateBtn = fileActionButton("Duplicate", TEXT, this::duplicateSelected);
        int danger = StudioTheme.pick(this, 0xffff6b6b, 0xffd13438);
        deleteBtn = fileActionButton("Delete", danger, this::confirmDeleteSelected);
        actionRow.addView(renameBtn, new LinearLayout.LayoutParams(0, px(44), 1));
        actionRow.addView(duplicateBtn, new LinearLayout.LayoutParams(0, px(44), 1));
        actionRow.addView(deleteBtn, new LinearLayout.LayoutParams(0, px(44), 1));
        fileActionBar.addView(actionRow, new LinearLayout.LayoutParams(-1, -2));
        root.addView(fileActionBar, new LinearLayout.LayoutParams(-1, -2));

        // The side menu slides over the page, with a scrim behind it.
        frame = new FrameLayout(this);
        frame.addView(root, new FrameLayout.LayoutParams(-1, -1));
        scrim = new View(this);
        scrim.setBackgroundColor(0x99000000);
        scrim.setVisibility(View.GONE);
        scrim.setOnClickListener(v -> showDrawer(false));
        frame.addView(scrim, new FrameLayout.LayoutParams(-1, -1));
        ScrollView drawerScroll = new ScrollView(this);
        drawerScroll.setBackground(edge(NAV));
        drawerItems = new LinearLayout(this);
        drawerItems.setOrientation(LinearLayout.VERTICAL);
        drawerItems.setPadding(px(10), px(14), px(10), px(14));
        drawerScroll.addView(drawerItems);
        drawer = drawerScroll;
        drawer.setVisibility(View.GONE);
        frame.addView(drawer, new FrameLayout.LayoutParams(px(272), -1, Gravity.START));
        setContentView(frame);
        LogoHandoff.arrive(this, frame, PANEL, NAV);

        state = text("Loading your places…", 15, DIM, true);
        state.setPadding(px(12), px(16), px(12), px(16));
        File cache = cacheFile();
        // Sign-in can change the account while an older account's picker cache still exists.
        boolean useCache = !offlineMode && !getIntent().getBooleanExtra("refreshAccount", false);
        fresh = false;
        draw();
        // The last list and Studio's registry (user.reg, often megabytes) are read off the UI thread; the list
        // is shown when they are in, unless the live one came first.
        if (useCache) pool.execute(() -> {
            JSONObject cached = null;
            if (cache.exists()) {
                try {
                    cached = new JSONObject(new String(Files.readAllBytes(cache.toPath())));
                } catch (IOException | JSONException ignored) {
                }
            }
            // This is often the first result saved before Studio completed login. Do not show a stale
            // sign-out message while the live credential check is still running. If there is no credential
            // at all, the signed-in cache belongs to a previous account and is not worth showing.
            if (cached != null && (!cached.optBoolean("signedIn") || !MobileOverlay.credentialsPresent(this)))
                cached = null;
            JSONObject shown = cached;
            if (shown != null)
                handler.post(() -> {
                    if (dead || data != null || offlineMode) return;
                    data = shown;
                    fresh = true;
                    draw();
                });
        });
        load();
        if (!offlineMode) refreshAccounts();
        String start = getIntent().getStringExtra(EXTRA_START);
        if ("new".equals(start))
            createPlace(null);
        else if ("recent".equals(start) && !offlineMode)
            goTo("recent");
        maybeShowLowMemoryPopup();
    }

    /**
     * On low-memory devices (< 5 GB RAM), warn on the Places home screen that plugins may be disabled
     * automatically to save memory, and let the user toggle cloud plugins on or off right there.
     */
    private void maybeShowLowMemoryPopup() {
        if (lowMemoryPopupShown || isFinishing() || isDestroyed())
            return;
        if (!Runtime.unsupportedRam(this) && !Runtime.veryLowMemoryDevice(this))
            return;
        lowMemoryPopupShown = true;

        LinearLayout content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setPadding(px(22), px(12), px(22), px(4));

        String warning = Runtime.unsupportedRam(this)
                ? "This device has " + Runtime.totalRamGb(this) + " GB of RAM. Void Studio may or may not work "
                  + "on devices with under 4 GB of RAM: memory optimizations are enabled by default and cloud "
                  + "plugins may be disabled automatically due to low device memory."
                : "This device has " + Runtime.totalRamGb(this) + " GB of RAM. Memory optimizations are optional "
                  + "on 4\u20135 GB devices, and cloud plugins may be disabled to save memory if needed.";
        content.addView(text(warning, 14, TEXT2, false));

        View divider = new View(this);
        divider.setBackgroundColor(LINE);
        LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(-1, Math.max(1, px(1)));
        dlp.topMargin = px(14);
        dlp.bottomMargin = px(12);
        content.addView(divider, dlp);

        final boolean[] syncing = {false};

        // Optional memory optimizations row (master toggle + inline dropdown) above the cloud plugins toggle.
        LinearLayout optRow = new LinearLayout(this);
        optRow.setOrientation(LinearLayout.HORIZONTAL);
        optRow.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout optTitleBox = new LinearLayout(this);
        optTitleBox.setOrientation(LinearLayout.VERTICAL);
        optTitleBox.addView(text("Memory optimizations", 15, TEXT, true));
        TextView optSummary = text("", 12, DIM, false);
        optSummary.setPadding(0, px(2), 0, 0);
        optTitleBox.addView(optSummary);
        optRow.addView(optTitleBox, new LinearLayout.LayoutParams(0, -2, 1));

        TextView dropBtn = text("\u25be", 15, TEXT2, true);
        dropBtn.setGravity(Gravity.CENTER);
        dropBtn.setPadding(px(8), px(4), px(8), px(4));
        dropBtn.setBackground(round(RAISE, px(8), LINE));
        LinearLayout.LayoutParams dropBtnLp = new LinearLayout.LayoutParams(px(34), px(32));
        dropBtnLp.rightMargin = px(10);
        optRow.addView(dropBtn, dropBtnLp);

        android.widget.Switch optSw = new android.widget.Switch(this);
        optRow.addView(optSw);
        content.addView(optRow, new LinearLayout.LayoutParams(-1, -2));

        TextView optNote = text(Runtime.unsupportedRam(this)
                ? "Enabled by default for 3 GB or less. Reduces RAM usage across Studio."
                : "Optional on 4\u20135 GB devices. Reduces RAM usage across Studio.",
                12.5f, DIM, false);
        optNote.setPadding(0, px(4), 0, px(8));
        content.addView(optNote);

        // Tree container under Memory optimizations:
        // Collapsed:  └ • • •  →  └ Trim optional built-in plugins  →  └ Load cloud plugins
        // Expanded:   ├ Memory saver  ├ Tight DXVK slabs  ├ Smaller shader cache  ├ Trim optional  └ Load cloud plugins
        LinearLayout treeBox = new LinearLayout(this);
        treeBox.setOrientation(LinearLayout.VERTICAL);
        treeBox.setPadding(px(10), px(4), 0, 0);
        content.addView(treeBox, new LinearLayout.LayoutParams(-1, -2));

        // 1) Collapsed "└ • • •" row (tapping expands the hidden optimization rows inline, growing the dialog).
        LinearLayout dotsExpander = new LinearLayout(this);
        dotsExpander.setOrientation(LinearLayout.HORIZONTAL);
        dotsExpander.setGravity(Gravity.CENTER_VERTICAL);
        dotsExpander.setPadding(0, px(4), 0, px(8));
        TextView dotsBranch = text("\u2514 ", 14, DIM, false);
        dotsExpander.addView(dotsBranch);
        TextView dotsPill = text("\u2022 \u2022 \u2022", 13, DIM, true);
        dotsPill.setGravity(Gravity.CENTER);
        dotsPill.setPadding(px(14), px(4), px(14), px(4));
        dotsPill.setBackground(round(RAISE, px(8), LINE));
        dotsExpander.addView(dotsPill, new LinearLayout.LayoutParams(0, -2, 1));
        treeBox.addView(dotsExpander, new LinearLayout.LayoutParams(-1, -2));

        // 2) Inline expandable container for the rest of the optimizations (replaces "└ • • •" when open).
        LinearLayout optDropdown = new LinearLayout(this);
        optDropdown.setOrientation(LinearLayout.VERTICAL);
        optDropdown.setVisibility(View.GONE);
        treeBox.addView(optDropdown, new LinearLayout.LayoutParams(-1, -2));

        // 3) Always-visible "└ Trim optional built-in plugins" row.
        LinearLayout trimRow = new LinearLayout(this);
        trimRow.setOrientation(LinearLayout.HORIZONTAL);
        trimRow.setGravity(Gravity.CENTER_VERTICAL);
        trimRow.setPadding(0, px(6), 0, px(6));
        trimRow.addView(text("\u2514 ", 14, DIM, false));
        LinearLayout trimText = new LinearLayout(this);
        trimText.setOrientation(LinearLayout.VERTICAL);
        trimText.addView(text("Trim optional built-in plugins", 14, TEXT, true));
        TextView trimDesc = text("Mobile mode skips Assistant, Clothing, Comments and more; desktop mode skips Find All, Debugger, Material Manager and more.", 11.5f, DIM, false);
        trimDesc.setPadding(0, px(2), 0, 0);
        trimText.addView(trimDesc);
        trimRow.addView(trimText, new LinearLayout.LayoutParams(0, -2, 1));
        android.widget.Switch trimSw = new android.widget.Switch(this);
        trimRow.addView(trimSw);
        trimRow.setOnClickListener(v -> trimSw.toggle());
        treeBox.addView(trimRow, new LinearLayout.LayoutParams(-1, -2));

        // 4) Always-visible "└ Load cloud plugins" row at the bottom.
        LinearLayout toggleRow = new LinearLayout(this);
        toggleRow.setOrientation(LinearLayout.HORIZONTAL);
        toggleRow.setGravity(Gravity.CENTER_VERTICAL);
        toggleRow.setPadding(0, px(6), 0, px(2));
        toggleRow.addView(text("\u2514 ", 14, DIM, false));
        LinearLayout cloudText = new LinearLayout(this);
        cloudText.setOrientation(LinearLayout.VERTICAL);
        cloudText.addView(text("Load cloud plugins", 14, TEXT, true));
        TextView note = text("Loads Roblox cloud plugins automatically. Turning this on may use more memory.", 11.5f, DIM, false);
        note.setPadding(0, px(2), 0, 0);
        cloudText.addView(note);
        toggleRow.addView(cloudText, new LinearLayout.LayoutParams(0, -2, 1));
        android.widget.Switch sw = new android.widget.Switch(this);
        toggleRow.addView(sw);
        toggleRow.setOnClickListener(v -> sw.toggle());
        treeBox.addView(toggleRow, new LinearLayout.LayoutParams(-1, -2));

        android.widget.Switch[] subSwitches = new android.widget.Switch[3];
        Runnable syncSwitches = () -> {
            syncing[0] = true;
            int activeCount = (Runtime.memorySaver(this) ? 1 : 0)
                    + (Runtime.optDxvkSlabs(this) ? 1 : 0)
                    + (Runtime.optTrimPlugins(this) ? 1 : 0)
                    + (Runtime.optSmallShaderCache(this) ? 1 : 0)
                    + (!Runtime.cloudPlugins(this) ? 1 : 0);
            optSummary.setText(activeCount == 5 ? "All 5 optimizations active"
                    : activeCount == 0 ? "Normal settings"
                    : activeCount + " of 5 active");
            optSw.setChecked(activeCount == 5);
            trimSw.setChecked(Runtime.optTrimPlugins(this));
            sw.setChecked(Runtime.cloudPlugins(this));
            if (subSwitches[0] != null) subSwitches[0].setChecked(Runtime.memorySaver(this));
            if (subSwitches[1] != null) subSwitches[1].setChecked(Runtime.optDxvkSlabs(this));
            if (subSwitches[2] != null) subSwitches[2].setChecked(Runtime.optSmallShaderCache(this));
            syncing[0] = false;
        };

        String[][] subItems = {
                {"Memory saver (low-VRAM)", "Tighter VRAM budget, edit quality 3, single arena."},
                {"Tight DXVK slabs (16 MB)", "Prevents 128 MB Vulkan slab over-allocation."},
                {"Smaller shader cache (64 MB)", "Caps Mesa shader cache at 64 MB."},
        };
        for (int i = 0; i < subItems.length; i++) {
            final int idx = i;
            LinearLayout itemRow = new LinearLayout(this);
            itemRow.setOrientation(LinearLayout.HORIZONTAL);
            itemRow.setGravity(Gravity.CENTER_VERTICAL);
            itemRow.setPadding(0, px(5), 0, px(5));
            itemRow.addView(text("\u2514 ", 14, DIM, false));
            LinearLayout itemText = new LinearLayout(this);
            itemText.setOrientation(LinearLayout.VERTICAL);
            itemText.addView(text(subItems[i][0], 13.5f, TEXT, false));
            TextView subDesc = text(subItems[i][1], 11.5f, DIM, false);
            subDesc.setPadding(0, px(2), 0, 0);
            itemText.addView(subDesc);
            itemRow.addView(itemText, new LinearLayout.LayoutParams(0, -2, 1));
            android.widget.Switch subSw = new android.widget.Switch(this);
            subSwitches[i] = subSw;
            subSw.setOnCheckedChangeListener((b, on) -> {
                if (syncing[0]) return;
                if (idx == 0) Runtime.setMemorySaver(this, on);
                else if (idx == 1) Runtime.setOptDxvkSlabs(this, on);
                else if (idx == 2) Runtime.setOptSmallShaderCache(this, on);
                syncSwitches.run();
            });
            itemRow.addView(subSw);
            itemRow.setOnClickListener(v -> subSw.toggle());
            optDropdown.addView(itemRow, new LinearLayout.LayoutParams(-1, -2));
        }

        syncSwitches.run();

        final boolean[] expanded = {false};
        View.OnClickListener toggleDropdown = v -> {
            expanded[0] = !expanded[0];
            optDropdown.setVisibility(expanded[0] ? View.VISIBLE : View.GONE);
            dotsExpander.setVisibility(expanded[0] ? View.GONE : View.VISIBLE);
            dropBtn.setText(expanded[0] ? "\u25b4" : "\u25be");
        };
        dropBtn.setOnClickListener(toggleDropdown);
        optTitleBox.setOnClickListener(toggleDropdown);
        dotsExpander.setOnClickListener(toggleDropdown);

        optSw.setOnCheckedChangeListener((b, on) -> {
            if (syncing[0]) return;
            Runtime.setAllMemoryOpts(this, on);
            syncSwitches.run();
        });
        trimSw.setOnCheckedChangeListener((b, on) -> {
            if (syncing[0]) return;
            Runtime.setOptTrimPlugins(this, on);
            syncSwitches.run();
        });
        sw.setOnCheckedChangeListener((b, on) -> {
            if (syncing[0]) return;
            Runtime.setCloudPlugins(this, on);
            syncSwitches.run();
        });

        ScrollView dialogScroll = new ScrollView(this);
        dialogScroll.addView(content);

        int theme = StudioTheme.dark(this)
                ? android.R.style.Theme_Material_Dialog_Alert
                : android.R.style.Theme_Material_Light_Dialog_Alert;
        new android.app.AlertDialog.Builder(this, theme)
                .setTitle("Low device memory")
                .setView(dialogScroll)
                .setPositiveButton("Continue", null)
                .show();
    }

    @Override
    public void onBackPressed() {
        if (drawer.getVisibility() == View.VISIBLE) {
            showDrawer(false);
            return;
        }
        if (selectingFiles) {
            exitFileSelection();
            return;
        }
        String rootPage = offlineMode ? "files" : "home";
        if (!page.equals(rootPage)) {
            goTo(rootPage);
            return;
        }
        if (desktop) {
            startActivity(new Intent(this, HomeActivity.class).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP));
            finish();
            return;
        }
        // Without a place open there is nothing to go back to in mobile mode: back to the app's home.
        boolean hasOpenPlace = RuntimeService.studioRunning()
                && (MobileOverlay.opening != null || (MobileOverlay.uiReady && !MobileOverlay.atHome));
        Log.i(TAG, "places: back, studio running " + RuntimeService.studioRunning()
                + ", at home " + MobileOverlay.atHome + ", uiReady " + MobileOverlay.uiReady);
        if (!hasOpenPlace)
            startActivity(new Intent(this, HomeActivity.class).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP));
        else
            startActivity(new Intent(this, com.termux.x11.MainActivity.class)
                    .addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT | Intent.FLAG_ACTIVITY_SINGLE_TOP));
        finish();
    }

    @Override
    protected void onDestroy() {
        active = false;
        dead = true;
        handler.removeCallbacksAndMessages(null);
        pool.shutdownNow();
        iconPool.shutdownNow();
        super.onDestroy();
    }

    private File cacheFile() {
        return new File(getFilesDir(), "places.json");
    }

    private void load() {
        load(0, loadGeneration);
    }

    private void load(int attempt, int generation) {
        final boolean offline = offlineMode;
        pool.execute(() -> {
            if (attempt == 0) {
                try {
                    RuntimeService.installAssets(this, Runtime.rootfs(this));   // places.sh may be newer than the rootfs
                } catch (IOException e) {
                    Log.e(TAG, "cannot update the scripts", e);
                }
            }
            String json = offline ? run("list", "--offline") : run("list");
            JSONObject cacheStats = offline ? runOffline("status") : null;
            // (Off the UI thread: only asked when the list says signed out.)
            boolean signedIn;
            try {
                signedIn = new JSONObject(json).optBoolean("signedIn");
            } catch (JSONException | RuntimeException e) {
                signedIn = false;
            }
            boolean credentials = !offline && !signedIn && attempt < 4 && MobileOverlay.credentialsPresent(this);
            handler.post(() -> {
                if (dead || generation != loadGeneration)
                    return;
                if (cacheStats != null)
                    offlineCacheStats = cacheStats;
                try {
                    JSONObject fresh = new JSONObject(json);
                    JSONObject user = fresh.optJSONObject("user");
                    if (!offline && switchingTo != 0 && (!fresh.optBoolean("signedIn") || user == null
                            || user.optLong("id") != switchingTo))
                        throw new JSONException("account not ready");
                    boolean netFail = !offline && fresh.optBoolean("networkFailed");
                    if (netFail && data != null && !data.optBoolean("offline")) {
                        // Keep the cached online experiences rather than replacing them with empty lists.
                        mergeLocalFiles(data, fresh);
                        this.fresh = true;
                        Toast.makeText(this, "No internet connection — showing cached places & local files.",
                                Toast.LENGTH_SHORT).show();
                    } else {
                        data = fresh;
                        if (offline || fresh.optBoolean("signedIn")) {
                            this.fresh = true;
                            if (!offline && !netFail) {
                                File cache = cacheFile();
                                pool.execute(() -> {
                                    try {
                                        Files.write(cache.toPath(), json.getBytes());
                                    } catch (IOException e) {
                                        Log.w(TAG, "cannot save the place list", e);
                                    }
                                });
                            }
                        } else if (credentials) {
                            // Studio may finish login between two reads of user.reg. Retry only while a
                            // credential exists; a genuinely signed-out account should see the sign-in
                            // button on the first result instead of waiting through four retries.
                            handler.postDelayed(() -> load(attempt + 1, generation), 2500);
                            return;
                        } else {
                            this.fresh = true;
                        }
                    }
                } catch (JSONException e) {
                    if (attempt < 4) {
                        handler.postDelayed(() -> load(attempt + 1, generation), 2500);
                        return;
                    }
                    if (switchingTo != 0) {
                        switchingTo = 0;
                        hideSwitchingScreen();
                        data = null;
                    }
                    if (data == null) {
                        this.fresh = true;
                        state.setText("Couldn't load your places. Check the connection and try again.");
                    }
                }
                if (switchingTo != 0) {
                    switchingTo = 0;
                    hideSwitchingScreen();
                }
                draw();
            });
        });
    }

    /** Replace only the local "files" section in TARGET with FRESH's local files when online fetch fails. */
    private static void mergeLocalFiles(JSONObject target, JSONObject fresh) {
        JSONArray freshSecs = fresh.optJSONArray("sections");
        JSONObject freshFiles = null;
        for (int i = 0; freshSecs != null && i < freshSecs.length(); i++) {
            JSONObject s = freshSecs.optJSONObject(i);
            if (s != null && "files".equals(s.optString("kind"))) {
                freshFiles = s;
                break;
            }
        }
        if (freshFiles == null) return;
        JSONArray targetSecs = target.optJSONArray("sections");
        if (targetSecs == null) return;
        for (int i = 0; i < targetSecs.length(); i++) {
            JSONObject s = targetSecs.optJSONObject(i);
            if (s != null && "files".equals(s.optString("kind"))) {
                try {
                    targetSecs.put(i, freshFiles);
                } catch (JSONException ignored) {
                }
                return;
            }
        }
        targetSecs.put(freshFiles);
    }

    // ---------------------------------------------------------------- accounts

    /** Show immediately, even while Wine is still reading the account list. */
    private void showAccounts(View anchor) {
        if (accountPopup != null) accountPopup.dismiss();
        accountMenu = new LinearLayout(this);
        accountMenu.setOrientation(LinearLayout.VERTICAL);
        accountMenu.setPadding(px(6), px(6), px(6), px(6));
        accountMenu.setBackground(round(RAISE, px(8), LINE));
        accountPopup = new PopupWindow(accountMenu, Math.min(px(300), getResources().getDisplayMetrics().widthPixels - px(16)),
                ViewGroup.LayoutParams.WRAP_CONTENT, true);
        accountPopup.setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(Color.TRANSPARENT));
        accountPopup.setOutsideTouchable(true);
        accountPopup.setElevation(px(12));
        populateAccounts();
        accountPopup.showAsDropDown(anchor, 0, 0, Gravity.END);
        if (accountList == null) refreshAccounts();
    }

    private void refreshAccounts() {
        if (accountsLoading || dead) return;
        accountsLoading = true;
        int generation = loadGeneration;
        accountsThread(() -> {
            JSONObject found = null;
            try {
                // The picker also updates these scripts at startup. Wait for that update before executing
                // places.py, rather than racing a partially written file on slower devices.
                RuntimeService.installAssets(this, Runtime.rootfs(this));
                found = new JSONObject(run("accounts"));
            } catch (JSONException | IOException e) {
                Log.w(TAG, "could not load account list", e);
            }
            JSONObject result = found;
            handler.post(() -> {
                if (dead) return;
                accountsLoading = false;
                if (generation != loadGeneration) {
                    refreshAccounts();
                    return;
                }
                accountList = result;
                if (accountPopup != null && accountPopup.isShowing()) populateAccounts();
            });
        });
    }

    private void populateAccounts() {
        if (accountMenu == null) return;
        accountMenu.removeAllViews();
        JSONObject result = accountList;
        if (result == null) {
            TextView loading = text(accountsLoading ? "Loading accounts…" : "Couldn't load accounts. Tap to retry.", 14, DIM, false);
            loading.setPadding(px(12), px(14), px(12), px(14));
            if (!accountsLoading) loading.setOnClickListener(v -> { refreshAccounts(); populateAccounts(); });
            accountMenu.addView(loading);
        }
        JSONArray list = result != null ? result.optJSONArray("accounts") : null;
        long active = result != null ? result.optLong("active", 0) : 0;
        JSONObject previous = null;
        for (int i = 0; list != null && i < list.length(); i++) {
            JSONObject account = list.optJSONObject(i);
            if (account != null && account.optLong("id") == active) previous = account;
        }
        final JSONObject from = previous;
        for (int i = 0; list != null && i < list.length(); i++) {
            JSONObject a = list.optJSONObject(i);
            if (a == null) continue;
            long id = a.optLong("id");
            LinearLayout row = new LinearLayout(this);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setPadding(px(10), px(5), px(10), px(5));
            row.setBackground(pressable());
            ImageView avatar = new ImageView(this);
            avatar.setBackground(round(PANEL, px(18), 0));
            avatar.setClipToOutline(true);
            avatar.setScaleType(ImageView.ScaleType.CENTER_CROP);
            avatar.setImageResource(android.R.drawable.ic_menu_myplaces);
            row.addView(avatar, new LinearLayout.LayoutParams(px(36), px(36)));
            loadIcon(avatar, a.optString("picture"));
            TextView label = text("@" + a.optString("name"), 15, TEXT, false);
            label.setPadding(px(12), 0, px(8), 0);
            row.addView(label, new LinearLayout.LayoutParams(0, -2, 1));
            if (id == active) row.addView(text("✓", 18, ACCENT, true));
            row.setOnClickListener(v -> {
                if (accountPopup != null) accountPopup.dismiss();
                if (id != active) switchAccount(id, from, a);
            });
            accountMenu.addView(row, new LinearLayout.LayoutParams(-1, px(52)));
        }
        View separator = new View(this);
        separator.setBackgroundColor(LINE);
        accountMenu.addView(separator, new LinearLayout.LayoutParams(-1, Math.max(1, px(1))));
        TextView add = text("+   Add another account", 15, TEXT2, false);
        add.setGravity(Gravity.CENTER_VERTICAL);
        add.setPadding(px(12), 0, px(12), 0);
        add.setBackground(pressable());
        add.setOnClickListener(v -> {
            if (accountPopup != null) accountPopup.dismiss();
            addAccount();
        });
        accountMenu.addView(add, new LinearLayout.LayoutParams(-1, px(50)));
        if (accountPopup != null && accountPopup.isShowing()) accountPopup.update();
    }

    /** Studio reads its active account when it starts: close it, switch, and reload the places. */
    private void switchAccount(long id, JSONObject from, JSONObject to) {
        if (switchingTo != 0) return;
        int generation = ++loadGeneration;
        switchingTo = id;
        showSwitchingScreen(from, to);
        // This cache belongs to the old account, including across an interrupted switch.
        if (cacheFile().exists() && !cacheFile().delete()) Log.w(TAG, "could not invalidate places cache");
        accountsThread(() -> {
            closeStudioAndWait();
            String result = RuntimeService.studioRunning() ? "" : run("switch", String.valueOf(id));
            handler.post(() -> {
                if (dead || generation != loadGeneration) return;
                try {
                    if (!new JSONObject(result).optBoolean("ok")) throw new JSONException("switch failed");
                } catch (JSONException e) {
                    Log.w(TAG, "account switch failed: " + (result.isEmpty() ? "no reply (Studio still running?)" : result));
                    switchingTo = 0;
                    hideSwitchingScreen();
                    Toast.makeText(this, "Couldn't switch accounts. Please try again.", Toast.LENGTH_LONG).show();
                    return;
                }
                data = null;
                fresh = false;
                page = "home";
                accountList = null;
                refreshAccounts();
                load();
            });
        });
    }

    private void showSwitchingScreen(JSONObject from, JSONObject to) {
        FrameLayout cover = new FrameLayout(this);
        cover.setBackgroundColor(COVER);
        cover.setClickable(true);
        LinearLayout content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setGravity(Gravity.CENTER);
        LinearLayout avatars = new LinearLayout(this);
        avatars.setGravity(Gravity.CENTER);
        avatars.addView(accountAvatar(from));
        TextView arrow = text("→", 30, TEXT2, false);
        arrow.setGravity(Gravity.CENTER);
        avatars.addView(arrow, new LinearLayout.LayoutParams(px(70), px(80)));
        avatars.addView(accountAvatar(to));
        content.addView(avatars);
        TextView title = text("Switching accounts…", 21, TEXT, true);
        title.setGravity(Gravity.CENTER);
        title.setPadding(0, px(24), 0, px(8));
        content.addView(title);
        TextView name = text("@" + to.optString("name"), 15, TEXT2, false);
        name.setGravity(Gravity.CENTER);
        content.addView(name);
        ProgressBar progress = new ProgressBar(this);
        LinearLayout.LayoutParams progressParams = new LinearLayout.LayoutParams(px(36), px(36));
        progressParams.topMargin = px(24);
        content.addView(progress, progressParams);
        cover.addView(content, new FrameLayout.LayoutParams(-1, -2, Gravity.CENTER));
        frame.addView(cover, new FrameLayout.LayoutParams(-1, -1));
        switchingScreen = cover;
    }

    private View accountAvatar(JSONObject account) {
        ImageView image = new ImageView(this);
        image.setBackground(round(RAISE, px(40), LINE));
        image.setClipToOutline(true);
        image.setScaleType(ImageView.ScaleType.CENTER_CROP);
        image.setImageResource(android.R.drawable.ic_menu_myplaces);
        image.setLayoutParams(new LinearLayout.LayoutParams(px(80), px(80)));
        if (account != null) loadIcon(image, account.optString("picture"));
        return image;
    }

    private void hideSwitchingScreen() {
        if (switchingScreen != null) frame.removeView(switchingScreen);
        switchingScreen = null;
    }

    /** No active account: Studio's sign-in page adds the next one (the others stay signed in). */
    private void addAccount() {
        if (cacheFile().exists() && !cacheFile().delete()) Log.w(TAG, "could not invalidate places cache");
        Toast.makeText(this, "Opening the sign-in page…", Toast.LENGTH_SHORT).show();
        accountsThread(() -> {
            closeStudioAndWait();
            if (RuntimeService.studioRunning()) {
                handler.post(() -> {
                    if (!dead)
                        Toast.makeText(this, "Close Studio before adding an account.", Toast.LENGTH_LONG).show();
                });
                return;
            }
            run("addaccount");
            handler.post(() -> {
                if (dead) return;
                MobileOverlay.beginSignIn(this);
                startActivity(new Intent(this, com.termux.x11.MainActivity.class));
                finish();
            });
        });
    }

    private static void accountsThread(Runnable work) {
        new Thread(work, "accounts").start();
    }

    /** Allow time for saving. Both callers check for a live session before changing accounts. */
    private void closeStudioAndWait() {
        if (!RuntimeService.studioRunning()) return;
        startForegroundService(new Intent(this, RuntimeService.class).setAction(RuntimeService.ACTION_CLOSE));
        long end = System.currentTimeMillis() + 80_000;
        while (RuntimeService.studioRunning() && System.currentTimeMillis() < end) {
            try { Thread.sleep(300); } catch (InterruptedException e) { return; }
        }
    }

    /** scripts/offline.sh in the rootfs; its JSON output, or null on failure. */
    private JSONObject runOffline(String... args) {
        try {
            Process p = Runtime.script(this, false, "offline.sh", args).redirectErrorStream(false).start();
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            try (InputStream in = p.getInputStream()) {
                byte[] buf = new byte[8192];
                for (int n; (n = in.read(buf)) > 0; )
                    out.write(buf, 0, n);
            }
            p.waitFor();
            String text = out.toString().trim();
            int start = text.lastIndexOf('{');
            return start >= 0 ? new JSONObject(text.substring(start)) : null;
        } catch (IOException | InterruptedException | JSONException e) {
            Log.e(TAG, "offline.sh " + String.join(" ", args), e);
            return null;
        }
    }

    private void toggleOfflineMode(boolean on) {
        if (offlineMode == on) return;
        Runtime.setOfflineMode(this, on);
        offlineMode = on;
        loadGeneration++;
        data = null;
        fresh = false;
        page = on ? "files" : "home";
        pageTitle.setText(pageName(page));
        subtitle.setText(on ? "Offline mode  •  Local files" : "");
        Toast.makeText(this, on
                ? "Offline mode on — local files & cached assets only"
                : "Offline mode off — showing Roblox experiences", Toast.LENGTH_SHORT).show();
        draw();
        load();
        if (!on) refreshAccounts();
    }

    private void cacheAssetsForOffline() {
        if (cachingOffline) {
            Toast.makeText(this, "Already caching assets for offline…", Toast.LENGTH_SHORT).show();
            return;
        }
        cachingOffline = true;
        Toast.makeText(this, "Caching assets from local files for offline use…", Toast.LENGTH_LONG).show();
        pool.execute(() -> {
            try {
                RuntimeService.installAssets(this, Runtime.rootfs(this));
            } catch (IOException ignored) {
            }
            JSONObject res = runOffline("cache");
            handler.post(() -> {
                cachingOffline = false;
                if (dead) return;
                if (res == null) {
                    Toast.makeText(this, "Couldn't cache offline assets. Check your connection.", Toast.LENGTH_LONG).show();
                    return;
                }
                JSONObject st = res.optJSONObject("status");
                if (st != null) offlineCacheStats = st;
                int dl = res.optInt("downloaded", 0);
                int have = res.optInt("alreadyCached", 0);
                int fail = res.optInt("failed", 0);
                long mb = st != null ? Math.round(st.optLong("assetsBytes", 0) / (1024.0 * 1024.0)) : 0;
                Toast.makeText(this,
                        "Cached " + (dl + have) + " assets (" + mb + " MB)"
                                + (dl > 0 ? ", " + dl + " new" : "")
                                + (fail > 0 ? ", " + fail + " unavailable" : "") + ".",
                        Toast.LENGTH_LONG).show();
                if (offlineMode) draw();
            });
        });
    }

    /** scripts/places.sh in the rootfs; its JSON output. */
    private String run(String... args) {
        try {
            Process p = Runtime.script(this, false, "places.sh", args).redirectErrorStream(false).start();
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            try (InputStream in = p.getInputStream()) {
                byte[] buf = new byte[8192];
                for (int n; (n = in.read(buf)) > 0; )
                    out.write(buf, 0, n);
            }
            p.waitFor();
            return out.toString().trim();
        } catch (IOException | InterruptedException e) {
            Log.e(TAG, "places.sh " + String.join(" ", args), e);
            return "";
        }
    }

    private JSONArray sections() {
        return data == null ? null : data.optJSONArray("sections");
    }

    private JSONObject section(String kind) {
        JSONArray all = sections();
        for (int i = 0; all != null && i < all.length(); i++)
            if (kind.equals(all.optJSONObject(i).optString("kind")))
                return all.optJSONObject(i);
        return null;
    }

    private List<JSONObject> filtered(JSONArray items) {
        String q = search.getText().toString().trim().toLowerCase();
        List<JSONObject> shown = new ArrayList<>();
        for (int k = 0; items != null && k < items.length(); k++) {
            JSONObject item = items.optJSONObject(k);
            if (item != null && (q.isEmpty() || item.optString("name").toLowerCase().contains(q)))
                shown.add(item);
        }
        return shown;
    }

    private void draw() {
        if (dead)
            return;
        list.removeAllViews();
        drawDrawer();
        updateSelectionBars();
        if (!fresh) {
            state.setText(offlineMode ? "Loading local files…" : "Checking your Studio sign-in…");
            list.addView(state);
            return;
        }
        if (data == null) {
            list.addView(state);
            return;
        }
        if (!offlineMode && !data.optBoolean("signedIn")) {
            list.addView(newFileRow());
            state.setText("Sign in to Roblox to load your experiences, or switch to Offline mode for local files only.");
            list.addView(state);
            Button signIn = new Button(this);
            // Accounts Studio is still signed in with (after "Add another account" was cancelled) stay reachable.
            subtitle.setText("Accounts  \u25be");
            signIn.setText("Sign in to Roblox");
            signIn.setAllCaps(false);
            signIn.setTextSize(16);
            signIn.setTextColor(Color.WHITE);
            signIn.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
            signIn.setBackground(round(ACCENT, px(10), 0));
            signIn.setOnClickListener(v -> {
                MobileOverlay.beginSignIn(this);
                startActivity(new Intent(this, com.termux.x11.MainActivity.class));
                finish();
            });
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, px(52));
            lp.setMargins(0, px(8), 0, px(10));
            list.addView(signIn, lp);
            Button offlineBtn = new Button(this);
            offlineBtn.setText("Offline mode (local files only)");
            offlineBtn.setAllCaps(false);
            offlineBtn.setTextSize(15);
            offlineBtn.setTextColor(TEXT);
            offlineBtn.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
            offlineBtn.setBackground(round(RAISE, px(10), LINE));
            offlineBtn.setOnClickListener(v -> toggleOfflineMode(true));
            LinearLayout.LayoutParams olp = new LinearLayout.LayoutParams(-1, px(48));
            olp.setMargins(0, 0, 0, px(12));
            list.addView(offlineBtn, olp);
            return;
        }
        if (offlineMode) {
            subtitle.setText("Offline mode  •  Local files");
            if (page.equals("templates"))
                drawGrid(filtered(data.optJSONArray("templates")), true);
            else
                drawFiles(false);
            return;
        }
        JSONObject user = data.optJSONObject("user");
        if (user != null) {
            String uname = user.optString("name", "");
            String dname = user.optString("displayName", uname);
            if (!uname.isEmpty() && !"null".equals(uname))
                subtitle.setText((dname.isEmpty() || "null".equals(dname) ? uname : dname) + "  @" + uname + "  \u25be");
            else
                subtitle.setText("Accounts  \u25be");
        }
        if (page.equals("home")) drawHome();
        else if (page.equals("files")) drawFiles(false);
        else if (page.equals("templates")) drawGrid(filtered(data.optJSONArray("templates")), true);
        else if (page.equals("others")) drawOthers();
        else if (page.equals("recent")) {
            JSONObject recent = section("recent");
            drawGrid(filtered(recent == null ? null : recent.optJSONArray("items")), false);
        }
        else if (page.startsWith("group:")) {
            JSONObject g = groupSection(page);
            if (g != null) pageTitle.setText(g.optString("title", "Groups"));
            drawGrid(filtered(g == null ? null : g.optJSONArray("items")), false);
        } else {
            JSONObject mine = section("mine");
            drawGrid(filtered(mine == null ? null : mine.optJSONArray("items")), false);
        }
    }

    // ---------------------------------------------------------------- pages

    private void drawHome() {
        boolean searching = search.getText().length() > 0;
        if (!searching) {
            // The start page's own header and quick-tour tile (Studio.StartPage.Plugin.HomePage.*).
            JSONObject user = data.optJSONObject("user");
            String name = user == null ? "" : user.optString("name");
            TextView welcome = text(name.isEmpty() ? "Welcome!" : "Welcome, " + name, 26, TEXT, true);
            welcome.setPadding(0, px(10), 0, px(4));
            list.addView(welcome);
            if (!getPreferences(MODE_PRIVATE).getBoolean("tourHidden", false)) list.addView(tourTile());
        }
        JSONObject recent = section("recent");
        if (recent == null) recent = section("mine");
        List<JSONObject> experiences = filtered(recent == null ? null : recent.optJSONArray("items"));
        if (!experiences.isEmpty()) {
            list.addView(heading("My Recent Experiences", null, () -> goTo(section("recent") != null ? "recent" : "mine")));
            list.addView(cardRow(experiences, false));
        }
        List<JSONObject> templates = filtered(data.optJSONArray("templates"));
        if (!templates.isEmpty()) {
            list.addView(heading("Open a Template",
                    "See what's possible on Roblox in popular genres with our ready-made experiences, or start from scratch.",
                    () -> goTo("templates")));
            list.addView(cardRow(templates, true));
        }
        drawFiles(true);
        if (!searching) {
            list.addView(heading("Discover Studio",
                    "Level up fast with our tutorials and resources, and learn the skills to bring your ideas to life.", null));
            list.addView(discoverRow());
        }
    }

    /** "Take a quick tour": the start page's tile over its carnival screenshot, with Start Learning and a close button. */
    private View tourTile() {
        FrameLayout tile = new FrameLayout(this);
        tile.setBackground(round(RAISE, px(8), LINE));
        tile.setClipToOutline(true);
        ImageView picture = new ImageView(this);
        picture.setScaleType(ImageView.ScaleType.CENTER_CROP);
        android.graphics.Bitmap shot = StudioLook.picture(this, "Tour3Screenshot", getResources().getDisplayMetrics().widthPixels);
        if (shot != null) picture.setImageBitmap(shot);
        tile.addView(picture, new FrameLayout.LayoutParams(-1, -1));
        // The text sits on the picture's darker left side; a wash keeps it readable on a narrow phone.
        View wash = new View(this);
        wash.setBackground(new GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT,
                new int[] {0xee1f2024, 0x991f2024, 0x001f2024}));
        tile.addView(wash, new FrameLayout.LayoutParams(-1, -1));
        LinearLayout words = new LinearLayout(this);
        words.setOrientation(LinearLayout.VERTICAL);
        words.setPadding(px(18), px(18), px(18), px(18));
        // Over the picture's dark wash: white in both themes.
        words.addView(text("Take a quick tour", 21, 0xffffffff, true));
        TextView desc = body("Learn the basics of Studio by creating your first playable experience in this quick guided tour.", 13.5f, 0xffd5d7dd);
        desc.setPadding(0, px(6), 0, px(14));
        words.addView(desc, new LinearLayout.LayoutParams(px(230), -2));
        TextView start = text("Start Learning", 14, 0xffffffff, false);
        start.setGravity(Gravity.CENTER);
        start.setPadding(px(14), px(9), px(14), px(9));
        start.setBackground(round(ACCENT, px(6), 0));
        start.setOnClickListener(v -> openUrl("https://create.roblox.com/docs/tutorials"));
        words.addView(start, new LinearLayout.LayoutParams(-2, -2));
        tile.addView(words, new FrameLayout.LayoutParams(-1, -2, Gravity.CENTER_VERTICAL));
        TextView close = text("✕", 14, 0xffffffff, true);
        close.setGravity(Gravity.CENTER);
        close.setBackground(round(0x99000000, px(14), 0));
        close.setContentDescription("Close");
        close.setOnClickListener(v -> {
            getPreferences(MODE_PRIVATE).edit().putBoolean("tourHidden", true).apply();
            draw();
        });
        FrameLayout.LayoutParams cp = new FrameLayout.LayoutParams(px(28), px(28), Gravity.TOP | Gravity.END);
        cp.setMargins(0, px(10), px(10), 0);
        tile.addView(close, cp);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, px(210));
        lp.setMargins(0, px(14), 0, px(4));
        tile.setLayoutParams(lp);
        return tile;
    }

    /** Discover Studio: the start page's resource tiles (its own pictures and words), opening Roblox's docs. */
    private View discoverRow() {
        String[][] tiles = {
                {"StudioTour", "Take the Studio Tour", "Learn the basics of Studio by creating your first playable experience in this quick guided tour.", "https://create.roblox.com/docs/tutorials"},
                {"Tutorials", "Tutorials", "Get to grips with the fundamentals of Studio and learn how to create complete experiences.", "https://create.roblox.com/docs/tutorials"},
                {"Engine", "Engine Documentation", "Go deeper into Studio features with comprehensive guides, samples, and API reference.", "https://create.roblox.com/docs/reference/engine"},
                {"Avatar", "Avatar Documentation", "Create clothing, accessories, bodies and heads, and discover how to use Roblox’s rich avatar features.", "https://create.roblox.com/docs/avatar"},
                {"Datamodel", "Roblox Principles", "Discover the structure of Roblox experiences, and what happens when a user plays your creation.", "https://create.roblox.com/docs/projects/data-model"},
                {"CreatorHub", "Creator Hub", "Promote and monitor your experiences, and connect with the Roblox creator community.", "https://create.roblox.com"},
        };
        android.widget.HorizontalScrollView h = new android.widget.HorizontalScrollView(this);
        h.setHorizontalScrollBarEnabled(false);
        LinearLayout row = new LinearLayout(this);
        int width = px(200);
        for (String[] t : tiles) {
            LinearLayout c = new LinearLayout(this);
            c.setOrientation(LinearLayout.VERTICAL);
            c.setBackground(round(RAISE, px(8), 0));
            c.setPadding(px(8), px(8), px(8), px(10));
            c.setForeground(pressableForeground());
            ImageView picture = new ImageView(this);
            picture.setBackground(round(WASH, px(6), 0));
            picture.setClipToOutline(true);
            picture.setScaleType(ImageView.ScaleType.CENTER_CROP);
            android.graphics.Bitmap b = StudioLook.picture(this, t[0], width);
            if (b != null) picture.setImageBitmap(b);
            c.addView(picture, new LinearLayout.LayoutParams(-1, (width - px(16)) * 9 / 16));
            TextView title = text(t[1], 13.5f, TEXT, true);
            title.setPadding(0, px(8), 0, px(2));
            c.addView(title);
            TextView desc = body(t[2], 11.5f, DIM);
            desc.setMaxLines(3);
            desc.setEllipsize(android.text.TextUtils.TruncateAt.END);
            c.addView(desc);
            c.setOnClickListener(v -> openUrl(t[3]));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(width, -1);
            lp.rightMargin = px(10);
            row.addView(c, lp);
        }
        h.addView(row);
        return h;
    }

    private void openUrl(String url) {
        try {
            startActivity(new Intent(Intent.ACTION_VIEW, android.net.Uri.parse(url)));
        } catch (android.content.ActivityNotFoundException e) {
            Toast.makeText(this, "No browser to open " + url, Toast.LENGTH_SHORT).show();
        }
    }

    private void drawFiles(boolean onHome) {
        JSONObject files = section("files");
        List<JSONObject> shown = filtered(files == null ? null : files.optJSONArray("items"));
        if (onHome) {
            if (shown.isEmpty()) return;
            list.addView(heading("Local Files", null, () -> goTo("files")));
            shown = shown.subList(0, Math.min(4, shown.size()));
        } else {
            if (offlineMode) list.addView(offlineBanner());
            if (!selectingFiles) list.addView(newFileRow());
            if (offlineMode && !selectingFiles) {
                List<JSONObject> templates = filtered(data == null ? null : data.optJSONArray("templates"));
                if (!templates.isEmpty() && search.getText().length() == 0) {
                    list.addView(heading("Templates", null, () -> goTo("templates")));
                    list.addView(cardRow(templates, true));
                }
            }
            if (shown.isEmpty()) {
                state.setText("No place files on this phone yet.");
                list.addView(state);
            }
        }
        for (JSONObject item : shown)
            list.addView(fileRow(item, !onHome));
    }

    private View offlineBanner() {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(round(RAISE, px(10), LINE));
        card.setPadding(px(14), px(12), px(14), px(12));
        card.addView(text("Offline mode — Local files only", 15, TEXT, true));
        String info = "Opens .rbxl and .rbxlx files without internet using cached assets.";
        if (offlineCacheStats != null) {
            int assets = offlineCacheStats.optInt("assets", 0);
            long mb = Math.round(offlineCacheStats.optLong("totalBytes", 0) / (1024.0 * 1024.0));
            info = assets + " cached assets • " + mb + " MB cache ready for offline use.";
        }
        TextView sub = body(info, 12.5f, DIM);
        sub.setPadding(0, px(4), 0, px(10));
        card.addView(sub);
        LinearLayout btns = new LinearLayout(this);
        btns.setOrientation(LinearLayout.HORIZONTAL);
        TextView openBtn = text("Open from File", 13, 0xffffffff, true);
        openBtn.setGravity(Gravity.CENTER);
        openBtn.setPadding(px(12), px(8), px(12), px(8));
        openBtn.setBackground(round(ACCENT, px(7), 0));
        openBtn.setOnClickListener(v -> startActivity(new Intent(this, FilePickerActivity.class)
                .putExtra(FilePickerActivity.EXTRA_ACTION, "openfile")));
        btns.addView(openBtn, new LinearLayout.LayoutParams(-2, -2));
        TextView onlineBtn = text("Go Online", 13, TEXT2, false);
        onlineBtn.setGravity(Gravity.CENTER);
        onlineBtn.setPadding(px(12), px(8), px(12), px(8));
        onlineBtn.setBackground(round(FIELD, px(7), LINE));
        onlineBtn.setOnClickListener(v -> toggleOfflineMode(false));
        LinearLayout.LayoutParams olp = new LinearLayout.LayoutParams(-2, -2);
        olp.leftMargin = px(8);
        btns.addView(onlineBtn, olp);
        card.addView(btns);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
        lp.setMargins(0, px(6), 0, px(10));
        card.setLayoutParams(lp);
        return card;
    }

    private void drawOthers() {
        JSONArray all = sections();
        for (int i = 0; all != null && i < all.length(); i++) {
            JSONObject section = all.optJSONObject(i);
            if (!"creator".equals(section.optString("kind"))) continue;
            List<JSONObject> shown = filtered(section.optJSONArray("items"));
            if (shown.isEmpty()) continue;
            list.addView(heading(section.optString("title"), null, null));
            list.addView(grid(shown, false));
        }
    }

    private void drawGrid(List<JSONObject> items, boolean template) {
        if (items.isEmpty()) {
            state.setText(search.getText().length() > 0 ? "Nothing matches." : "Nothing here yet.");
            list.addView(state);
            return;
        }
        list.addView(grid(items, template));
    }

    private void goTo(String next) {
        page = next;
        selectingFiles = false;
        selectedFiles.clear();
        search.setText("");
        pageTitle.setText(pageName(next));
        showDrawer(false);
        draw();
        scroll.scrollTo(0, 0);
    }

    private String pageName(String p) {
        if (p.equals("home")) return "Home";
        if (p.equals("recent")) return "Recents";
        if (p.equals("mine")) return "Experiences";
        if (p.equals("others")) return "Other Creators";
        if (p.equals("files")) return "Local Files";
        if (p.equals("templates")) return "Templates";
        if (p.startsWith("group:")) {
            JSONObject g = groupSection(p);
            if (g != null) return g.optString("title");
        }
        return "Places";
    }

    /** Resolves a group page key ("group:id:<groupId>" or legacy "group:<sectionIndex>") safely across refreshes. */
    private JSONObject groupSection(String p) {
        JSONArray all = sections();
        if (all == null || !p.startsWith("group:")) return null;
        String key = p.substring(6);
        if (key.startsWith("id:")) {
            long gid;
            try {
                gid = Long.parseLong(key.substring(3));
            } catch (NumberFormatException e) {
                return null;
            }
            for (int i = 0; i < all.length(); i++) {
                JSONObject s = all.optJSONObject(i);
                if (s != null && "group".equals(s.optString("kind")) && s.optLong("groupId") == gid)
                    return s;
            }
            return null;
        }
        try {
            return all.optJSONObject(Integer.parseInt(key));
        } catch (NumberFormatException e) {
            return null;
        }
    }

    // ---------------------------------------------------------------- side menu

    private void showDrawer(boolean show) {
        drawer.setVisibility(show ? View.VISIBLE : View.GONE);
        scrim.setVisibility(show ? View.VISIBLE : View.GONE);
        if (show) {
            drawer.setTranslationX(-px(272));
            drawer.animate().translationX(0).setDuration(160).start();
        }
    }

    private void drawDrawer() {
        drawerItems.removeAllViews();
        // The start page's side menu: the Roblox Studio lockup, New Experience, then its pages.
        android.graphics.Bitmap lockup = StudioLook.picture(this, "RobloxStudioLockup@2x", 0);
        if (lockup != null) {
            ImageView logo = new ImageView(this);
            logo.setImageBitmap(lockup);
            logo.setAdjustViewBounds(true);
            logo.setScaleType(ImageView.ScaleType.FIT_START);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-2, px(24));
            lp.setMargins(px(10), px(6), 0, px(18));
            drawerItems.addView(logo, lp);
        }
        LinearLayout create = new LinearLayout(this);
        create.setGravity(Gravity.CENTER_VERTICAL);
        create.setPadding(px(8), px(8), px(8), px(8));
        create.setBackground(pressable());
        FrameLayout plus = new FrameLayout(this);
        plus.setBackground(round(ACCENT, px(12), 0));
        if (StudioLook.icon(this, "Standard/Plus") != null) {
            ImageView p = iconView("Standard/Plus", 14, Color.WHITE);
            plus.addView(p, new FrameLayout.LayoutParams(px(14), px(14), Gravity.CENTER));
        } else {
            TextView p = text("+", 17, Color.WHITE, true);
            p.setGravity(Gravity.CENTER);
            plus.addView(p, new FrameLayout.LayoutParams(-1, -1));
        }
        create.addView(plus, new LinearLayout.LayoutParams(px(24), px(24)));
        TextView label = text(offlineMode ? "New File" : "New Experience", 15, TEXT, true);
        label.setPadding(px(14), 0, 0, 0);
        create.addView(label);
        create.setOnClickListener(v -> { showDrawer(false); createPlace(v); });
        drawerItems.addView(create);
        View gap = new View(this);
        drawerItems.addView(gap, new LinearLayout.LayoutParams(1, px(10)));
        if (offlineMode) {
            drawerItems.addView(drawerHeading("Offline mode"));
            drawerItems.addView(drawerItem(null, "\u2630", "Local Files", "files"));
            if (data != null && data.optJSONArray("templates") != null && data.optJSONArray("templates").length() > 0)
                drawerItems.addView(drawerItem("Medium/Template|Large/TemplateFill", "\u25a4", "Templates", "templates"));
            View onlineRow = drawerItem(null, "\u21bb", "Switch to Online Mode", "online");
            onlineRow.setOnClickListener(v -> { showDrawer(false); toggleOfflineMode(false); });
            drawerItems.addView(onlineRow);
            return;
        }
        if (section("recent") != null) drawerItems.addView(drawerItem("Medium/Recents|Large/RecentFilled", "\u25f7", "Recents", "recent"));
        drawerItems.addView(drawerItem("Medium/Home|Large/HomeFilled", "\u2302", "Home", "home"));
        drawerItems.addView(drawerItem("Medium/Experiences|Large/ExperienceFilled", "\u25a6", "Experiences", "mine"));
        drawerItems.addView(drawerItem("Medium/Template|Large/TemplateFill", "\u25a4", "Templates", "templates"));
        JSONArray all = sections();
        boolean groups = false, others = false;
        for (int i = 0; all != null && i < all.length(); i++) {
            JSONObject section = all.optJSONObject(i);
            String kind = section.optString("kind");
            if (kind.equals("group")) {
                if (!groups) {
                    drawerItems.addView(drawerHeading("Groups"));
                    groups = true;
                }
                long gid = section.optLong("groupId");
                String target = gid > 0 ? "group:id:" + gid : "group:" + i;
                drawerItems.addView(drawerItem(null, "\u25c9", section.optString("title"), target));
            } else if (kind.equals("creator")) {
                others = true;
            }
        }
        if (others) drawerItems.addView(drawerItem(null, "\u2022", "Other Creators", "others"));
        drawerItems.addView(drawerHeading("This phone"));
        drawerItems.addView(drawerItem(null, "\u2630", "Local Files", "files"));
    }

    private View drawerHeading(String title) {
        TextView t = text(title.toUpperCase(), 11.5f, DIM, true);
        t.setPadding(px(10), px(16), px(10), px(4));
        return t;
    }

    /** A side-menu page: Studio's own icon when it has one (else a glyph), and its name. */
    private View drawerItem(String icon, String glyph, String title, String target) {
        LinearLayout row = new LinearLayout(this);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(px(10), 0, px(10), 0);
        boolean on = target.equals(page);
        // The start page marks its current page with the filled icon and white text, no box.
        row.setBackground(pressable());
        if (icon != null && icon.contains("|")) icon = icon.split("\\|")[on ? 1 : 0];
        if (icon != null && StudioLook.icon(this, icon) != null) {
            ImageView image = iconView(icon, 22, on ? TEXT : TEXT2);
            row.addView(image, new LinearLayout.LayoutParams(px(24), px(22)));
        } else {
            TextView g = text(glyph, 17, on ? TEXT : TEXT2, false);
            g.setGravity(Gravity.CENTER);
            row.addView(g, new LinearLayout.LayoutParams(px(24), -1));
        }
        TextView label = text(title, 15, on ? TEXT : TEXT2, true);
        label.setSingleLine(true);
        label.setEllipsize(android.text.TextUtils.TruncateAt.END);
        label.setPadding(px(12), 0, 0, 0);
        row.addView(label, new LinearLayout.LayoutParams(0, -2, 1));
        row.setOnClickListener(v -> goTo(target));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, px(44));
        lp.bottomMargin = px(2);
        row.setLayoutParams(lp);
        return row;
    }

    // ---------------------------------------------------------------- cards

    /** A start-page section heading, with its "See All" button. */
    private View heading(String title, String note, Runnable seeAll) {
        LinearLayout h = new LinearLayout(this);
        h.setOrientation(LinearLayout.VERTICAL);
        h.setPadding(0, px(18), 0, px(8));
        LinearLayout top = new LinearLayout(this);
        top.setGravity(Gravity.CENTER_VERTICAL);
        top.addView(text(title, 20, TEXT, true), new LinearLayout.LayoutParams(0, -2, 1));
        if (seeAll != null) {
            // The start page's "See All" is plain text, not an outlined button.
            TextView all = text("See All", 14, TEXT, false);
            all.setGravity(Gravity.CENTER);
            all.setPadding(px(10), px(6), px(2), px(6));
            all.setBackground(pressable());
            all.setOnClickListener(v -> seeAll.run());
            top.addView(all);
        }
        h.addView(top);
        if (note != null) {
            TextView n = body(note, 13.5f, TEXT2);
            n.setPadding(0, px(2), 0, 0);
            h.addView(n);
        }
        return h;
    }

    private View cardRow(List<JSONObject> items, boolean template) {
        android.widget.HorizontalScrollView h = new android.widget.HorizontalScrollView(this);
        h.setHorizontalScrollBarEnabled(false);
        LinearLayout row = new LinearLayout(this);
        int width = px(150);
        for (JSONObject item : items.subList(0, Math.min(12, items.size()))) {
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(width, -2);
            lp.rightMargin = px(10);
            row.addView(card(item, template, width), lp);
        }
        h.addView(row);
        return h;
    }

    private View grid(List<JSONObject> items, boolean template) {
        LinearLayout column = new LinearLayout(this);
        column.setOrientation(LinearLayout.VERTICAL);
        int columns = getResources().getDisplayMetrics().widthPixels > px(600) ? 3 : 2;
        int width = (getResources().getDisplayMetrics().widthPixels - px(24) - px(10) * (columns - 1)) / columns;
        LinearLayout row = null;
        for (int k = 0; k < items.size(); k++) {
            if (k % columns == 0) {
                row = new LinearLayout(this);
                LinearLayout.LayoutParams rp = new LinearLayout.LayoutParams(-1, -2);
                rp.topMargin = px(10);
                column.addView(row, rp);
            }
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(width, -2);
            if (k % columns != columns - 1) lp.rightMargin = px(10);
            row.addView(card(items.get(k), template, width), lp);
        }
        return column;
    }

    /** A start-page card: picture, privacy badge, name, modified date, creator, and a menu. */
    private View card(JSONObject item, boolean template, int width) {
        LinearLayout c = new LinearLayout(this);
        c.setOrientation(LinearLayout.VERTICAL);
        c.setBackground(round(RAISE, px(8), 0));
        c.setPadding(px(8), px(8), px(8), px(10));
        c.setClickable(true);
        c.setForeground(pressableForeground());
        ImageView picture = new ImageView(this);
        picture.setBackground(round(WASH, px(4), 0));
        picture.setClipToOutline(true);
        picture.setScaleType(ImageView.ScaleType.CENTER_CROP);
        int inner = width - px(16);
        c.addView(picture, new LinearLayout.LayoutParams(inner, inner));
        String url = item.optString("thumbnail");
        if (url.isEmpty() || url.equals("null")) url = item.optString("icon");
        loadIcon(picture, url);
        if (!template) {
            String privacy = item.optString("privacy");
            if (!privacy.isEmpty() && !privacy.equals("null")) {
                // PrivacyStatusBadge: a lock and the privacy, in a rounded chip.
                LinearLayout badge = new LinearLayout(this);
                badge.setGravity(Gravity.CENTER_VERTICAL);
                badge.setBackground(round(BADGE, px(12), 0));
                badge.setPadding(px(7), px(2), px(9), px(3));
                if (StudioLook.icon(this, "Large/LockFilled") != null) {
                    ImageView lock = iconView("Large/LockFilled", 11, TEXT2);
                    ((LinearLayout.LayoutParams) lock.getLayoutParams()).rightMargin = px(4);
                    badge.addView(lock);
                }
                badge.addView(text(privacy, 11, TEXT, false));
                LinearLayout.LayoutParams bp = new LinearLayout.LayoutParams(-2, -2);
                bp.topMargin = px(10);
                c.addView(badge, bp);
            }
        }
        LinearLayout nameRow = new LinearLayout(this);
        TextView name = text(item.optString("name"), 13.5f, TEXT, true);
        name.setMaxLines(2);
        name.setEllipsize(android.text.TextUtils.TruncateAt.END);
        nameRow.addView(name, new LinearLayout.LayoutParams(0, -2, 1));
        if (!template) {
            View more;
            if (StudioLook.icon(this, "Large/Kebab") != null) {
                ImageView kebab = iconView("Large/Kebab", 20, TEXT);
                kebab.setPadding(px(2), px(2), px(2), px(2));
                more = kebab;
            } else {
                TextView dots = text("\u22ee", 17, TEXT2, true);
                dots.setGravity(Gravity.CENTER);
                more = dots;
            }
            more.setBackground(pressable());
            more.setContentDescription("More");
            more.setOnClickListener(v -> placesMenu(v, item));
            nameRow.addView(more, new LinearLayout.LayoutParams(px(26), px(26)));
        }
        LinearLayout.LayoutParams np = new LinearLayout.LayoutParams(-1, -2);
        np.topMargin = px(template ? 10 : 4);
        c.addView(nameRow, np);
        if (!template) {
            String modified = modified(item.optString("updated"));
            if (!modified.isEmpty()) c.addView(body("Modified " + modified, 11, DIM));
            String creator = item.optString("creator");
            if (!creator.isEmpty() && !creator.equals("null")) {
                TextView by = body(creator, 11, DIM);
                by.setSingleLine(true);
                by.setEllipsize(android.text.TextUtils.TruncateAt.END);
                c.addView(by);
            }
            long universe = item.optLong("id");
            c.setOnClickListener(v -> {
                long root = item.optLong("rootPlaceId");
                if (root > 0)
                    open("roblox-studio:1+launchmode:edit+task:EditPlace+placeId:" + root + "+universeId:" + universe,
                            item.optString("name"), item.optString("icon"), item.optString("creator"));
                else
                    placesMenu(v, item);
            });
        } else {
            c.setOnClickListener(v -> openTemplate(item));
        }
        return c;
    }

    private static String modified(String iso) {
        if (iso == null || iso.length() < 16) return "";
        try {
            java.time.ZonedDateTime t = java.time.OffsetDateTime.parse(iso).atZoneSameInstant(java.time.ZoneId.systemDefault());
            return t.format(java.time.format.DateTimeFormatter.ofPattern("MM/dd/yyyy h:mm a", java.util.Locale.US));
        } catch (RuntimeException e) {
            return iso.substring(0, 10);
        }
    }

    /** The card's menu: the experience's places (each opens), as the start page's "..." menu. */
    private void placesMenu(View anchor, JSONObject item) {
        long universe = item.optLong("id");
        PopupMenu menu = new PopupMenu(this, anchor);
        menu.getMenu().add(0, 0, 0, "Loading places…").setEnabled(false);
        menu.show();
        pool.execute(() -> {
            JSONArray found = null;
            try {
                found = new JSONObject(run("places", String.valueOf(universe))).optJSONArray("places");
            } catch (JSONException ignored) {
            }
            JSONArray result = found;
            handler.post(() -> {
                if (dead) return;
                menu.dismiss();
                PopupMenu places = new PopupMenu(this, anchor);
                List<long[]> ids = new ArrayList<>();
                long rootPlaceId = item.optLong("rootPlaceId");
                if (result == null || result.length() == 0) {
                    if (rootPlaceId > 0) {
                        places.getMenu().add(0, 0, 0, "Open " + item.optString("name"));
                        ids.add(new long[] {rootPlaceId});
                    } else {
                        places.getMenu().add(0, 0, 0, "Couldn't load places").setEnabled(false);
                        ids.add(new long[] {0});
                    }
                } else {
                    for (int k = 0; k < result.length(); k++) {
                        JSONObject pl = result.optJSONObject(k);
                        boolean start = pl.optLong("id") == item.optLong("rootPlaceId");
                        places.getMenu().add(0, k, k, pl.optString("name") + (start ? "  (start place)" : ""));
                        ids.add(new long[] {pl.optLong("id")});
                    }
                }
                places.setOnMenuItemClickListener(m -> {
                    long place = ids.get(m.getItemId())[0];
                    if (place > 0)
                        open("roblox-studio:1+launchmode:edit+task:EditPlace+placeId:" + place + "+universeId:" + universe,
                                item.optString("name"), item.optString("icon"), item.optString("creator"));
                    return true;
                });
                places.show();
            });
        });
    }

    /** Studio copies a template into a new place; here the template's place file becomes a new local file. */
    private void openTemplate(JSONObject item) {
        // The list may redraw during a refresh. Keep progress and the duplicate-tap guard outside the card.
        if (templateStatus.getVisibility() == View.VISIBLE) return;
        String name = item.optString("name");
        templateStatus.setText("Copying " + name + "…");
        templateStatus.setVisibility(View.VISIBLE);
        pool.execute(() -> {
            JSONObject made = null;
            try {
                made = new JSONObject(run("template", String.valueOf(item.optLong("placeId")), item.optString("name")));
            } catch (JSONException ignored) {
            }
            JSONObject result = made;
            handler.post(() -> {
                if (dead || isFinishing()) return;
                templateStatus.setVisibility(View.GONE);
                if (result == null || result.optString("file").isEmpty()) {
                    String reason = result == null ? "" : result.optString("error");
                    Log.w(TAG, "Template " + item.optLong("placeId") + " failed: " + reason);
                    String message = offlineMode ? "This template isn't available offline. Connect to the internet and try again."
                            : reason.contains("No space left") ? "Free up some storage on this device and try again."
                            : "The template couldn't be downloaded or saved. Check your connection and try again.";
                    new android.app.AlertDialog.Builder(this, dialogTheme())
                            .setTitle("Couldn't open " + name)
                            .setMessage(message)
                            .setPositiveButton("Retry", (d, w) -> openTemplate(item))
                            .setNegativeButton("Cancel", null)
                            .show();
                    return;
                }
                open(result.optString("file"), result.optString("name"), item.optString("thumbnail"), null);
            });
        });
    }

    private View newFileRow() {
        LinearLayout row = row(px(56));
        TextView plus = text("+", 24, Color.WHITE, true);
        plus.setGravity(Gravity.CENTER);
        plus.setBackground(round(ACCENT, px(6), 0));
        row.addView(plus, new LinearLayout.LayoutParams(px(40), px(40)));
        row.addView(words("New File", "A baseplate, on this phone"), new LinearLayout.LayoutParams(0, -2, 1));
        row.setOnClickListener(this::createPlace);
        return row;
    }

    /**
     * File, as the touch layout's File menu inside Studio draws it (ui/StudioMenu), with the items that apply
     * before a place is open: no document to save or publish yet.
     */
    private void showFileMenu(View anchor) {
        StudioMenu.Colors c = new StudioMenu.Colors();
        c.panel = PANEL;
        c.edge = LINE;
        c.text = TEXT;
        c.dim = DIM;
        c.press = WASH;
        // The theme switch: a sunken track with the pick raised out of it (white on grey in the light theme).
        c.track = StudioTheme.pick(this, FIELD, BADGE);
        c.picked = StudioTheme.pick(this, RAISE, PANEL);
        String[] choices = {StudioTheme.AUTO, StudioTheme.LIGHT, StudioTheme.DARK};
        int chosen = java.util.Arrays.asList(choices).indexOf(StudioTheme.choice(this));
        StudioMenu menu = new StudioMenu(this, c)
                .item("Desktop mode", null, () -> {
                    if (!MobileOverlay.restartInDesktop(this)) {
                        MobileOverlay.useDesktopMode(this);
                        startForegroundService(new Intent(this, RuntimeService.class)
                                .setAction(RuntimeService.ACTION_STUDIO));
                    }
                    startActivity(new Intent(this, com.termux.x11.MainActivity.class)
                            .addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT));
                    finish();
                })
                .separator()
                .item("New", null, () -> createPlace(null))
                .item("Open from File", null, () -> startActivity(new Intent(this, FilePickerActivity.class)
                        .putExtra(FilePickerActivity.EXTRA_ACTION, "openfile")));
        if (!offlineMode)
            menu.item("Open from Roblox", null, () -> goTo("mine"));
        menu.item("On this phone", null, () -> goTo("files"))
                .separator()
                .choice("Offline mode", new String[] {"Off", "On"}, offlineMode ? 1 : 0,
                        i -> toggleOfflineMode(i == 1));
        if (!offlineMode)
            menu.item("Cache assets for offline", null, this::cacheAssetsForOffline);
        menu.item(offlineMode ? "Refresh local files" : "Refresh places", null, this::load)
                .separator()
                .item("Studio Settings", null, () -> startActivity(new Intent(this, StudioSettingsActivity.class)))
                .item("Fast Flags", null, () -> startActivity(new Intent(this, FastFlagsActivity.class)))
                .item("Community Add-ons", null, () -> startActivity(new Intent(this, AddonsActivity.class)))
                .choice("Theme", new String[] {"Auto", "Light", "Dark"}, Math.max(0, chosen), i -> {
                    StudioTheme.choose(this, choices[i]);
                    if (builtDark != StudioTheme.dark(this))
                        recreate();
                })
                .separator()
                .item("Home", null, () -> {
                    startActivity(new Intent(this, HomeActivity.class).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP));
                    finish();
                })
                .show(anchor);
    }

    private void createPlace(View trigger) {
        if (trigger != null) trigger.setEnabled(false);
        pool.execute(() -> {
            try {
                JSONObject made = new JSONObject(run("new"));
                handler.post(() -> {
                    if (!dead) open(made.optString("file"), made.optString("name"), null, null);
                });
            } catch (JSONException e) {
                handler.post(() -> {
                    if (dead) return;
                    if (trigger != null) trigger.setEnabled(true);
                    Toast.makeText(this, "Couldn't create a place", Toast.LENGTH_SHORT).show();
                });
            }
        });
    }

    private View fileRow(JSONObject item, boolean allowSelect) {
        LinearLayout row = row(px(56));
        String filePath = item.optString("file");
        boolean selected = allowSelect && selectingFiles && selectedFiles.contains(filePath);
        if (selected) row.setBackground(round(WASH, px(8), 0));
        if (allowSelect && selectingFiles) {
            TextView check = text(selected ? "\u2713" : "", 13, Color.WHITE, true);
            check.setGravity(Gravity.CENTER);
            check.setBackground(round(selected ? ACCENT : Color.TRANSPARENT, px(11), selected ? 0 : DIM));
            LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(px(22), px(22));
            clp.rightMargin = px(10);
            row.addView(check, clp);
        }
        TextView icon = text("\u25a7", 20, TEXT2, false);
        icon.setGravity(Gravity.CENTER);
        icon.setBackground(round(RAISE, px(6), 0));
        row.addView(icon, new LinearLayout.LayoutParams(px(40), px(40)));
        long when = item.optLong("modified");
        String sub = when > 0 ? "Modified " + java.time.Instant.ofEpochSecond(when).atZone(java.time.ZoneId.systemDefault())
                .format(java.time.format.DateTimeFormatter.ofPattern("MM/dd/yyyy h:mm a", java.util.Locale.US)) : filePath;
        row.addView(words(item.optString("name"), sub), new LinearLayout.LayoutParams(0, -2, 1));
        if (allowSelect) {
            row.setOnClickListener(v -> {
                if (selectingFiles) toggleFileSelection(filePath);
                else open(filePath, item.optString("name"));
            });
            row.setOnLongClickListener(v -> {
                v.performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS);
                if (!selectingFiles) enterFileSelection(filePath);
                else toggleFileSelection(filePath);
                return true;
            });
        } else {
            row.setOnClickListener(v -> open(filePath, item.optString("name")));
        }
        return row;
    }

    private TextView fileActionButton(String label, int color, Runnable action) {
        TextView btn = text(label, 14, color, true);
        btn.setGravity(Gravity.CENTER);
        btn.setBackground(pressable());
        btn.setOnClickListener(v -> {
            if (btn.isEnabled()) action.run();
        });
        return btn;
    }

    private List<JSONObject> visibleLocalFiles() {
        JSONObject files = section("files");
        return filtered(files == null ? null : files.optJSONArray("items"));
    }

    private JSONObject findLocalFile(String filePath) {
        JSONObject files = section("files");
        JSONArray items = files == null ? null : files.optJSONArray("items");
        for (int i = 0; items != null && i < items.length(); i++) {
            JSONObject item = items.optJSONObject(i);
            if (item != null && filePath.equals(item.optString("file"))) return item;
        }
        return null;
    }

    private void enterFileSelection(String filePath) {
        selectingFiles = true;
        selectedFiles.clear();
        if (filePath != null && !filePath.isEmpty()) selectedFiles.add(filePath);
        draw();
    }

    private void exitFileSelection() {
        selectingFiles = false;
        selectedFiles.clear();
        draw();
    }

    private void toggleFileSelection(String filePath) {
        if (selectedFiles.contains(filePath)) selectedFiles.remove(filePath);
        else selectedFiles.add(filePath);
        draw();
    }

    private void toggleSelectAllFiles() {
        List<JSONObject> visible = visibleLocalFiles();
        boolean allSelected = !visible.isEmpty();
        for (JSONObject item : visible) {
            if (!selectedFiles.contains(item.optString("file"))) {
                allSelected = false;
                break;
            }
        }
        if (allSelected) {
            for (JSONObject item : visible) selectedFiles.remove(item.optString("file"));
        } else {
            for (JSONObject item : visible) {
                String f = item.optString("file");
                if (!f.isEmpty()) selectedFiles.add(f);
            }
        }
        draw();
    }

    private void updateSelectionBars() {
        boolean show = selectingFiles && "files".equals(page);
        if (normalBar != null) normalBar.setVisibility(show ? View.GONE : View.VISIBLE);
        if (selectionBar != null) selectionBar.setVisibility(show ? View.VISIBLE : View.GONE);
        if (fileActionBar != null) fileActionBar.setVisibility(show ? View.VISIBLE : View.GONE);
        if (!show) return;

        // Only what is listed stays selected: files that are gone, and files a search hides, so that Delete
        // and Duplicate never reach a file that isn't on screen.
        List<JSONObject> visible = visibleLocalFiles();
        java.util.HashSet<String> listed = new java.util.HashSet<>();
        for (JSONObject item : visible) listed.add(item.optString("file"));
        selectedFiles.retainAll(listed);

        int count = selectedFiles.size();
        selectionCount.setText(count + " selected");
        boolean allSelected = !visible.isEmpty();
        for (JSONObject item : visible) {
            if (!selectedFiles.contains(item.optString("file"))) {
                allSelected = false;
                break;
            }
        }
        selectAllBtn.setText(allSelected ? "Deselect All" : "Select All");
        selectAllBtn.setEnabled(!visible.isEmpty() && !fileOpRunning);
        selectAllBtn.setAlpha(selectAllBtn.isEnabled() ? 1f : 0.38f);

        setActionEnabled(renameBtn, count == 1 && !fileOpRunning);
        setActionEnabled(duplicateBtn, count >= 1 && !fileOpRunning);
        setActionEnabled(deleteBtn, count >= 1 && !fileOpRunning);
    }

    private static void setActionEnabled(TextView btn, boolean enabled) {
        btn.setEnabled(enabled);
        btn.setAlpha(enabled ? 1f : 0.38f);
    }

    private int dialogTheme() {
        return StudioTheme.dark(this)
                ? android.R.style.Theme_Material_Dialog_Alert
                : android.R.style.Theme_Material_Light_Dialog_Alert;
    }

    private void confirmDeleteSelected() {
        if (fileOpRunning || selectedFiles.isEmpty()) return;
        List<String> targets = new ArrayList<>(selectedFiles);
        String title;
        if (targets.size() == 1) {
            JSONObject item = findLocalFile(targets.get(0));
            String name = item != null ? item.optString("name", "this file") : "this file";
            title = "Delete \"" + name + "\"?";
        } else {
            title = "Delete " + targets.size() + " files?";
        }
        new android.app.AlertDialog.Builder(this, dialogTheme())
                .setTitle(title)
                .setMessage("This permanently removes the selected local place "
                        + (targets.size() == 1 ? "file" : "files") + " from this phone.")
                .setPositiveButton("Delete", (d, w) -> runBatchFileOp("delete", targets))
                .setNegativeButton("Cancel", null)
                .show();
    }

    private void duplicateSelected() {
        if (fileOpRunning || selectedFiles.isEmpty()) return;
        runBatchFileOp("duplicate", new ArrayList<>(selectedFiles));
    }

    private void promptRenameSelected() {
        if (fileOpRunning || selectedFiles.size() != 1) return;
        String filePath = selectedFiles.iterator().next();
        JSONObject item = findLocalFile(filePath);
        String currentName = item != null ? item.optString("name", "") : "";

        LinearLayout wrap = new LinearLayout(this);
        wrap.setOrientation(LinearLayout.VERTICAL);
        wrap.setPadding(px(22), px(12), px(22), px(4));
        EditText input = new EditText(this);
        input.setSingleLine(true);
        input.setText(currentName);
        input.setHint("File name");
        input.setTextColor(TEXT);
        input.setHintTextColor(DIM);
        input.setSelectAllOnFocus(true);
        wrap.addView(input, new LinearLayout.LayoutParams(-1, -2));

        android.app.AlertDialog dialog = new android.app.AlertDialog.Builder(this, dialogTheme())
                .setTitle("Rename file")
                .setView(wrap)
                .setPositiveButton("Rename", (d, w) -> {
                    String next = input.getText().toString().trim();
                    if (next.isEmpty()) {
                        Toast.makeText(this, "Enter a file name", Toast.LENGTH_SHORT).show();
                        return;
                    }
                    runRenameFileOp(filePath, next);
                })
                .setNegativeButton("Cancel", null)
                .create();
        if (dialog.getWindow() != null)
            dialog.getWindow().setSoftInputMode(android.view.WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE);
        dialog.show();
        input.requestFocus();
    }

    static String batchFileOpMessage(String op, JSONObject out) {
        boolean isDelete = "delete".equals(op);
        JSONArray errs = out.optJSONArray("errors");
        int failed = errs == null ? 0 : errs.length();
        String firstErr = failed > 0 ? errs.optString(0, "") : "";
        int succeeded;
        if (isDelete) {
            succeeded = out.optInt("deleted", 0);
        } else {
            JSONArray created = out.optJSONArray("created");
            succeeded = created == null ? 0 : created.length();
        }
        String verb = isDelete ? "Deleted " : "Duplicated ";
        String fallback = isDelete ? "Couldn't delete files" : "Couldn't duplicate files";
        if (succeeded > 0) {
            String okMsg = verb + succeeded + (succeeded == 1 ? " file" : " files");
            if (failed > 0) {
                String failMsg = failed + " failed" + (firstErr.isEmpty() ? "" : ": " + firstErr);
                return okMsg + "; " + failMsg;
            }
            if (!out.optBoolean("ok", true)) {
                return okMsg + "; some files failed";
            }
            return okMsg;
        }
        if (failed > 0) {
            if (failed == 1) return firstErr.isEmpty() ? fallback : firstErr;
            return failed + " failed" + (firstErr.isEmpty() ? "" : ": " + firstErr);
        }
        return fallback;
    }

    private void runBatchFileOp(String op, List<String> targets) {
        fileOpRunning = true;
        updateSelectionBars();
        JSONArray payload = new JSONArray(targets);
        pool.execute(() -> {
            JSONObject res = null;
            try {
                res = new JSONObject(run(op, payload.toString()));
            } catch (JSONException ignored) {
            }
            JSONObject out = res;
            handler.post(() -> {
                if (dead) return;
                fileOpRunning = false;
                if (out == null) {
                    updateSelectionBars();
                    Toast.makeText(this, "Couldn't " + op + " selected files", Toast.LENGTH_SHORT).show();
                    return;
                }
                applyLocalFilesUpdate(out.optJSONArray("files"));
                boolean isDelete = "delete".equals(op);
                JSONArray created = out.optJSONArray("created");
                int succeeded = isDelete
                        ? out.optInt("deleted", 0)
                        : (created == null ? 0 : created.length());
                JSONArray errs = out.optJSONArray("errors");
                boolean hasErrors = !out.optBoolean("ok") || (errs != null && errs.length() > 0);
                if (succeeded > 0) exitFileSelection();
                else draw();
                Toast.makeText(this, batchFileOpMessage(op, out),
                        hasErrors ? Toast.LENGTH_LONG : Toast.LENGTH_SHORT).show();
            });
        });
    }

    private void runRenameFileOp(String filePath, String newName) {
        fileOpRunning = true;
        updateSelectionBars();
        pool.execute(() -> {
            JSONObject res = null;
            try {
                res = new JSONObject(run("rename", filePath, newName));
            } catch (JSONException ignored) {
            }
            JSONObject out = res;
            handler.post(() -> {
                if (dead) return;
                fileOpRunning = false;
                if (out == null) {
                    updateSelectionBars();
                    Toast.makeText(this, "Couldn't rename file", Toast.LENGTH_SHORT).show();
                    return;
                }
                applyLocalFilesUpdate(out.optJSONArray("files"));
                if (out.optBoolean("ok")) {
                    exitFileSelection();
                    Toast.makeText(this, "Renamed to " + out.optString("name", newName), Toast.LENGTH_SHORT).show();
                } else {
                    draw();
                    Toast.makeText(this, out.optString("error", "Couldn't rename file"), Toast.LENGTH_SHORT).show();
                }
            });
        });
    }

    private void applyLocalFilesUpdate(JSONArray freshItems) {
        if (freshItems == null) return;
        if (data == null) {
            data = new JSONObject();
            fresh = true;
        }
        try {
            JSONArray secs = data.optJSONArray("sections");
            if (secs == null) {
                secs = new JSONArray();
                data.put("sections", secs);
            }
            JSONObject filesSec = null;
            for (int i = 0; i < secs.length(); i++) {
                JSONObject s = secs.optJSONObject(i);
                if (s != null && "files".equals(s.optString("kind"))) {
                    filesSec = s;
                    break;
                }
            }
            if (filesSec == null) {
                filesSec = new JSONObject();
                filesSec.put("title", "Local files");
                filesSec.put("kind", "files");
                secs.put(filesSec);
            }
            filesSec.put("items", freshItems);
            if (!offlineMode) {
                String snapshot = data.toString();
                pool.execute(() -> {
                    try {
                        Files.write(cacheFile().toPath(), snapshot.getBytes());
                    } catch (IOException ignored) {
                    }
                });
            }
        } catch (JSONException ignored) {
        }
    }

    /** Opens it in Studio (started with it if need be) and goes back to the display, which covers
     *  Studio until the place's 3D view is up. */
    private void open(String target, String name) {
        open(target, name, null, null);
    }

    private void open(String target, String name, String icon, String creator) {
        if (offlineMode) {
            if (target != null && target.startsWith("roblox-studio:")) {
                Toast.makeText(this, "Offline mode only opens local files.", Toast.LENGTH_SHORT).show();
                return;
            }
        } else {
            if (!MobileOverlay.credentialsPresent(this)) {
                // Studio in online mode refuses to open even local files without credentials and
                // sits on its Login Page behind the loading cover. Prompt for sign-in (or Offline
                // mode for local files) instead of waiting forever.
                boolean cloud = target != null && target.startsWith("roblox-studio:");
                if (cloud) {
                    MobileOverlay.beginSignIn(this);
                    startActivity(new Intent(this, com.termux.x11.MainActivity.class));
                    finish();
                } else {
                    new android.app.AlertDialog.Builder(this)
                            .setTitle("Sign in required")
                            .setMessage("Roblox Studio requires a Roblox account to open places while online. Sign in, or switch to Offline mode to open local files without an account.")
                            .setPositiveButton("Sign in", (d, w) -> {
                                MobileOverlay.beginSignIn(this);
                                startActivity(new Intent(this, com.termux.x11.MainActivity.class));
                                finish();
                            })
                            .setNeutralButton("Use Offline mode", (d, w) -> {
                                toggleOfflineMode(true);
                                open(target, name, icon, creator);
                            })
                            .setNegativeButton("Cancel", null)
                            .show();
                }
                return;
            }
        }
        MobileOverlay.beginPlace();                  // wait for the new place's touch layout
        MobileOverlay.keepAwake(this, 10 * 60_000);   // a big place can take several minutes
        if (desktop)
            MobileOverlay.useDesktopMode(this);       // no cover; Studio's desktop window is the surface
        else {
            MobileOverlay.setMobileMode(this, true);
            MobileOverlay.ensureMobileModeFile(this);
            MobileOverlay.opening = name;
            MobileOverlay.placeName = name;
            MobileOverlay.openingIcon = icon;
            MobileOverlay.openingCreator = creator;
        }
        startForegroundService(new Intent(this, RuntimeService.class).setAction(RuntimeService.ACTION_OPEN)
                .putExtra("target", target)
                .putExtra("desktop", desktop)
                .putExtra("name", name));
        startActivity(new Intent(this, com.termux.x11.MainActivity.class).addFlags(
                Intent.FLAG_ACTIVITY_REORDER_TO_FRONT | Intent.FLAG_ACTIVITY_SINGLE_TOP));
        finish();
    }

    // ---------------------------------------------------------------- bits

    private LinearLayout row(int height) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setMinimumHeight(height);
        row.setPadding(px(12), px(6), px(12), px(6));
        row.setBackground(pressable());
        row.setClickable(true);
        return row;
    }

    private LinearLayout words(String main, String sub) {
        LinearLayout w = new LinearLayout(this);
        w.setOrientation(LinearLayout.VERTICAL);
        w.setPadding(px(14), 0, px(8), 0);
        TextView a = text(main, 16.5f, TEXT, true);
        a.setSingleLine(true);
        a.setEllipsize(android.text.TextUtils.TruncateAt.END);
        w.addView(a);
        if (sub != null && !sub.isEmpty()) {
            TextView b = text(sub, 13.5f, DIM, true);
            b.setSingleLine(true);
            b.setEllipsize(android.text.TextUtils.TruncateAt.END);
            w.addView(b);
        }
        return w;
    }

    private TextView text(String s, float size, int color, boolean bold) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(size);
        t.setTextColor(color);
        // Studio's own Builder Sans (from the installed Studio), else the system font.
        Typeface builder = StudioLook.font(this, bold ? "Bold" : "Medium");
        t.setTypeface(builder != null ? builder
                : bold ? Typeface.create("sans-serif", Typeface.BOLD) : Typeface.create("sans-serif-medium", Typeface.NORMAL));
        return t;
    }

    /** Builder Sans Regular for running text (descriptions), as the start page sets it. */
    private TextView body(String s, float size, int color) {
        TextView t = text(s, size, color, false);
        Typeface regular = StudioLook.font(this, "Regular");
        if (regular != null) t.setTypeface(regular);
        return t;
    }

    private ImageView iconView(String name, int sizeDp, int tint) {
        ImageView v = new ImageView(this);
        android.graphics.Bitmap b = StudioLook.icon(this, name);
        if (b != null) v.setImageBitmap(b);
        if (tint != 0) v.setColorFilter(tint);
        v.setScaleType(ImageView.ScaleType.FIT_CENTER);
        v.setLayoutParams(new LinearLayout.LayoutParams(px(sizeDp), px(sizeDp)));
        return v;
    }

    private View line() {
        View v = new View(this);
        v.setBackgroundColor(LINE);
        v.setLayoutParams(new LinearLayout.LayoutParams(-1, Math.max(1, px(1) / 2)));
        return v;
    }

    private GradientDrawable round(int fill, int radius, int stroke) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(fill);
        d.setCornerRadius(radius);
        if (stroke != 0)
            d.setStroke(Math.max(1, px(1)), stroke);
        return d;
    }

    /** The side menu's background: its fill with a 1 px border line on the right. */
    private android.graphics.drawable.Drawable edge(int fill) {
        android.graphics.drawable.LayerDrawable d = new android.graphics.drawable.LayerDrawable(
                new android.graphics.drawable.Drawable[] {new android.graphics.drawable.ColorDrawable(LINE),
                        new android.graphics.drawable.ColorDrawable(fill)});
        d.setLayerInset(1, 0, 0, Math.max(1, px(1)), 0);
        return d;
    }

    private android.graphics.drawable.Drawable pressableForeground() {
        android.graphics.drawable.StateListDrawable s = new android.graphics.drawable.StateListDrawable();
        s.addState(new int[] {android.R.attr.state_pressed}, round(PRESS, px(6), 0));
        s.addState(new int[] {}, new android.graphics.drawable.ColorDrawable(Color.TRANSPARENT));
        return s;
    }

    private android.graphics.drawable.Drawable pressable() {
        android.graphics.drawable.StateListDrawable s = new android.graphics.drawable.StateListDrawable();
        s.addState(new int[] {android.R.attr.state_pressed}, round(WASH, px(6), 0));
        s.addState(new int[] {}, round(Color.TRANSPARENT, px(6), 0));
        return s;
    }

    private void loadIcon(ImageView view, String url) {
        if (url == null || !url.startsWith("https://") || dead)
            return;
        Bitmap known = iconCache.get(url);
        if (known != null) {
            view.setImageBitmap(known);
            return;
        }
        File cached = new File(getCacheDir(), "icon-" + Integer.toHexString(url.hashCode()));
        try {
            iconPool.execute(() -> {
                try {
                    Bitmap again = iconCache.get(url);   // (another card with the same icon got it meanwhile)
                    if (again != null) {
                        handler.post(() -> {
                            if (!dead) view.setImageBitmap(again);
                        });
                        return;
                    }
                    if (!cached.exists()) {
                        if (offlineMode)
                            return;
                        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
                        c.setConnectTimeout(10000);
                        c.setReadTimeout(15000);
                        File part = new File(cached.getPath() + ".part");
                        try (InputStream in = c.getInputStream();
                             java.io.OutputStream out = Files.newOutputStream(part.toPath())) {
                            byte[] buf = new byte[8192];
                            for (int n; (n = in.read(buf)) > 0; )
                                out.write(buf, 0, n);
                            if (!part.renameTo(cached))
                                part.delete();
                        } finally {
                            c.disconnect();
                        }
                    }
                    BitmapFactory.Options bounds = new BitmapFactory.Options();
                    bounds.inJustDecodeBounds = true;
                    BitmapFactory.decodeFile(cached.getPath(), bounds);
                    BitmapFactory.Options opts = new BitmapFactory.Options();
                    int longest = Math.max(bounds.outWidth, bounds.outHeight);
                    opts.inSampleSize = 1;
                    while (longest > 384 * opts.inSampleSize)
                        opts.inSampleSize <<= 1;
                    opts.inPreferredConfig = Bitmap.Config.RGB_565;
                    Bitmap b = BitmapFactory.decodeFile(cached.getPath(), opts);
                    if (b != null) iconCache.put(url, b);
                    if (b != null)
                        handler.post(() -> {
                            if (!dead)
                                view.setImageBitmap(b);
                        });
                } catch (IOException ignored) {
                }
            });
        } catch (java.util.concurrent.RejectedExecutionException ignored) {
            // The screen was closed between the check and the submit.
        }
    }

    private int px(float v) {
        return Math.round(v * dp);
    }

}

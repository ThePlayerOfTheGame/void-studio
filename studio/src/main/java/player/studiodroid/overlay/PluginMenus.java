package player.studiodroid.overlay;

import player.studiodroid.input.TextFieldKeyboard;
import player.studiodroid.runtime.RuntimeService;
import player.studiodroid.runtime.XServerService;
import player.studiodroid.runtime.Runtime;
import player.studiodroid.ui.StudioPluginIcons;
import player.studiodroid.ui.StudioTheme;

import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;
import android.util.Log;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.PopupWindow;
import android.widget.ScrollView;
import android.widget.TextView;
import com.termux.x11.LorieView;
import com.termux.x11.MainActivity;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Studio's own menus as the app's: the Plugins tab's inline ribbon and the menus plugins show with
 * PluginMenu:ShowAsync. Studio's Qt menus are read from
 * studiomenu.dll inside Studio (127.0.0.1:8793: items, separators, submenus, checked and disabled states, where
 * Studio drew each one); Studio's menu stays behind the app, and a tap here is a click on the item Studio drew,
 * so Studio (and the plugin waiting on ShowAsync) sees its own menu being used.
 */
public final class PluginMenus {
    private static final String TAG = "studio-droid-menus";
    private static final int PORT = 8793;
    /** The touch plugin's toolbar (StudioDroidTouch.luau CreateToolbar), left out of the Plugins tab. */
    private static final String TOUCH_TOOLBAR = "Void Studio";
    /** Classic dark or light (MobileOverlay.applyTheme sets them before the bars are built). */
    private static int C_BAR = 0xff353535, C_MENU = 0xff272930, C_MENU_BORDER = 0xff1a1b20,
            C_MENU_SEP = 0xff353842, C_MENU_TEXT = 0xfff7f7f8, C_MENU_DIM = 0xff6a6f81,
            C_MENU_RIPPLE = 0x28ffffff, C_TEXT = 0xffe5e5e5, C_DIM = 0xff7a7a7a,
            C_LINE = 0xff444444, C_CHIP = 0xff404040, C_RIPPLE = 0x33ffffff;

    static void applyTheme(boolean dark) {
        C_BAR = dark ? 0xff353535 : 0xfff3f3f3;
        C_MENU = dark ? 0xff272930 : 0xffffffff;
        C_MENU_BORDER = dark ? 0xff1a1b20 : 0xffc8ccd4;
        C_MENU_SEP = dark ? 0xff353842 : 0xffe2e5ec;
        C_MENU_TEXT = dark ? 0xfff7f7f8 : 0xff191b1f;
        C_MENU_DIM = dark ? 0xff6a6f81 : 0xff8e949f;
        C_MENU_RIPPLE = dark ? 0x28ffffff : 0x18000000;
        C_TEXT = dark ? 0xffe5e5e5 : 0xff1b1b1b;
        C_DIM = dark ? 0xff7a7a7a : 0xff8a8a8a;
        C_LINE = dark ? 0xff444444 : 0xffd6d6d6;
        C_CHIP = dark ? 0xff404040 : 0xffe4e4e4;
        C_RIPPLE = dark ? 0x33ffffff : 0x22000000;
    }

    private static final ExecutorService io = Executors.newSingleThreadExecutor();
    private static final java.util.concurrent.atomic.AtomicBoolean hiding = new java.util.concurrent.atomic.AtomicBoolean();
    /** RuntimeService.studioStarts() of the Studio whose DLL took "hide 1" (-1: none yet), and when (uptime). */
    private static volatile int hiddenFor = -1;
    private static volatile long hiddenAt;
    /** Told once per Studio, then only this often in case (the DLL keeps it: it moves each menu as it is shown). */
    private static final long HIDE_REFRESH_MS = 60_000;
    /** A menus() poll is queued or running (see startWatching). */
    private static final java.util.concurrent.atomic.AtomicBoolean polling = new java.util.concurrent.atomic.AtomicBoolean();
    private static final Handler ui = new Handler(Looper.getMainLooper());

    /** The Plugins tab's content is visible below the shared header. */
    private static boolean barShown;
    private static LinearLayout chips;
    private static PopupWindow popup;
    /** The Plugins menu's items, as last read (the bar's chips). */
    private static JSONArray pluginItems = new JSONArray();
    /** A menu flow of ours is running (opening the Plugins menu, a toolbar): the watcher leaves it alone. */
    private static volatile boolean busy;
    private static Runnable watcher;
    private static long lastMenuHwnd;
    /** Inline groups, owned by MobileOverlay's ribbon area rather than another bar or window. */
    private static LinearLayout ribbonGroups;
    /** Each toolbar's buttons (its submenu in Studio's Plugins menu), read once per session. */
    private static final Map<String, JSONArray> toolbarItems = new HashMap<>();

    // ---- the DLL -------------------------------------------------------------------------------------

    private static final ThreadLocal<byte[]> ASK_BUF = ThreadLocal.withInitial(() -> new byte[8192]);

    public static JSONObject ask(String what) {
        try (Socket s = new Socket()) {
            s.connect(new InetSocketAddress("127.0.0.1", PORT), 500);
            s.setSoTimeout(3000);
            OutputStream out = s.getOutputStream();
            out.write((what + "\n").getBytes(StandardCharsets.US_ASCII));
            out.flush();
            InputStream in = s.getInputStream();
            ByteArrayOutputStream data = new ByteArrayOutputStream(512);
            byte[] buf = ASK_BUF.get();
            for (int n; (n = in.read(buf)) > 0; )
                data.write(buf, 0, n);
            return new JSONObject(data.toString("UTF-8").trim());
        } catch (Exception e) {
            return null;
        }
    }

    /** Studio's cursor (X screen) as of the last read: where a context menu opens. */
    private static volatile int[] lastCursor;
    /** Exact Android screen coordinates where the user triggered a touch right-click (used to anchor depth-1 menus). */
    private static volatile int rightClickX, rightClickY;
    private static volatile long rightClickAt;
    /** Screen rect {x, y, w, h} of the most recently shown popup (anchors depth >= 2 submenus beside their parent). */
    private static int[] lastPopupRect;

    public static void recordRightClick(int screenX, int screenY) {
        rightClickX = screenX;
        rightClickY = screenY;
        rightClickAt = android.os.SystemClock.uptimeMillis();
    }

    public static void clearRightClick() {
        rightClickAt = 0;
    }

    /** Open popup menus, topmost first (empty if none or the DLL is not up). */
    private static JSONArray menus() {
        JSONObject r = ask("read");
        JSONArray m = r != null ? r.optJSONArray("menus") : null;
        JSONArray c = r != null ? r.optJSONArray("cursor") : null;
        lastCursor = c != null && c.length() == 2 ? new int[] {c.optInt(0), c.optInt(1)} : null;
        return m != null ? m : new JSONArray();
    }

    private static JSONObject waitForMenus(int count, long timeoutMs) {
        long end = System.currentTimeMillis() + timeoutMs;
        JSONArray m;
        do {
            m = menus();
            if (m.length() >= count) {
                try { return new JSONObject().put("menus", m); } catch (JSONException e) { return null; }
            }
            try { Thread.sleep(80); } catch (InterruptedException e) { return null; }
        } while (System.currentTimeMillis() < end);
        return null;
    }

    // ---- input into Studio -----------------------------------------------------------------------------

    /** A click on a menu item where Studio drew it: mouse messages posted to that menu window by the DLL (the
     * window is off screen in mobile mode, so not an X click). Runs on {@code io}. */
    private static void click(long hwnd, JSONArray rect) {
        if (rect == null || rect.length() < 4) return;
        int x = rect.optInt(0) + rect.optInt(2) / 2, y = rect.optInt(1) + rect.optInt(3) / 2;
        ask("click " + hwnd + " " + x + " " + y);
    }

    private static void escape(MainActivity activity, int times) {
        ui.post(() -> {
            if (activity.isFinishing()) return;
            LorieView view = activity.getLorieView();
            for (int i = 0; i < times; i++) {
                view.sendKeyEvent(1, KeyEvent.KEYCODE_ESCAPE, true);
                view.sendKeyEvent(1, KeyEvent.KEYCODE_ESCAPE, false);
            }
        });
    }

    /** Closes {@code n} of Studio's menus and waits until they are gone, so the watcher does not take a menu
     * one of our flows opened for one Studio opened by itself. Runs on {@code io}. */
    private static void closeAndWait(MainActivity activity, int n) {
        if (n > 0) escape(activity, n);
        waitClosed();
    }

    private static void waitClosed() {
        long end = System.currentTimeMillis() + 1500;
        while (menus().length() > 0 && System.currentTimeMillis() < end)
            sleep(60);
        // Reset lastMenuHwnd once Studio has closed its menu so reopening a persistent QMenu (like Output's
        // All Messages / All Contexts / ... filter dropdowns, which reuse the same HWND) is detected right away.
        if (menus().length() == 0) lastMenuHwnd = 0;
    }

    private static void closeStudioMenus(MainActivity activity) {
        io.execute(() -> {
            int n = menus().length();
            if (n > 0) escape(activity, n);
        });
    }

    /** Opens Studio's Plugins menu (from its menu bar) and returns the open menus, or null. */
    private static JSONArray openPluginsMenu(MainActivity activity) {
        JSONArray open = menus();
        if (open.length() > 0) {
            escape(activity, open.length());
            sleep(150);
        }
        JSONObject done = ask("clickmenubar Plugins");
        if (done == null || !done.optBoolean("ok")) return null;
        JSONObject got = waitForMenus(1, 2500);
        return got != null ? got.optJSONArray("menus") : null;
    }

    private static void sleep(long ms) {
        try { Thread.sleep(ms); } catch (InterruptedException ignored) { }
    }

    // ---- the inline Plugins ribbon ----------------------------------------------------------------------

    /** Shares the Tools ribbon's bounds; switching tabs never covers or replaces the File/title/action row. */
    static View buildRibbon(MainActivity activity) {
        HorizontalScrollView scroll = new HorizontalScrollView(activity);
        scroll.setHorizontalScrollBarEnabled(false);
        scroll.setVisibility(View.GONE);
        scroll.setClickable(true);
        scroll.setTag("plugins-ribbon");
        chips = new LinearLayout(activity);
        chips.setOrientation(LinearLayout.HORIZONTAL);
        chips.setGravity(Gravity.CENTER_VERTICAL);
        chips.setPadding(dp(activity, 4), 0, dp(activity, 4), 0);
        scroll.addView(chips, new FrameLayout.LayoutParams(-2, -1));
        ribbonGroups = chips;
        fillChips(activity, pluginItems);
        return scroll;
    }

    /** Select the Plugins tab and read its toolbars once; crop/profile refreshes do not reopen it. */
    static void showRibbon(MainActivity activity, View ribbon) {
        ribbon.setVisibility(View.VISIBLE);
        if (barShown) return;
        barShown = true;
        fillChips(activity, pluginItems);
        busy = true;
        io.execute(() -> {
            // Studio's menus read through their actions (studiomenu.dll pluginsmenu), nothing opened: opened one by
            // one, each toolbar's menu showed for a moment.
            JSONObject all = ask("pluginsmenu");
            JSONArray read = all != null ? all.optJSONArray("items") : null;
            if (read != null) {
                takePluginsMenu(activity, read);
                busy = false;
                writeMenu(activity, read);
                watchPluginIcons(activity);
                // Read again a little later, for plugins still loading (their toolbars come late). On a thread
                // of its own: on {@code io} it held back buttons pressed meanwhile.
                String first = read.toString();
                new Thread(() -> {
                    for (long wait : new long[] {1500, 3000}) {
                        sleep(wait);
                        if (!barShown) return;
                        JSONObject again = ask("pluginsmenu");
                        JSONArray later = again != null ? again.optJSONArray("items") : null;
                        if (later != null && !later.toString().equals(first)) {
                            takePluginsMenu(activity, later);
                            writeMenu(activity, later);
                            watchPluginIcons(activity);
                            return;
                        }
                    }
                }, "plugins menu again").start();
                return;
            }
            JSONArray open = openPluginsMenu(activity);
            JSONArray items = open != null && open.length() > 0 ? open.optJSONObject(open.length() - 1).optJSONArray("items") : null;
            closeAndWait(activity, open != null ? open.length() : 0);
            Log.i(TAG, "Plugins menu: " + (items != null ? items.length() + " items" : "not read"));
            if (items != null)
                ui.post(() -> {
                    pluginItems = items;
                    if (barShown) fillChips(activity, items);
                });
            // Each toolbar's buttons, from its submenu (read once; the ribbon fills in as they arrive).
            for (int i = 0; items != null && i < items.length() && barShown; i++) {
                JSONObject item = items.optJSONObject(i);
                if (item == null || !item.optBoolean("submenu")) continue;
                String name = clean(item.optString("name"));
                synchronized (toolbarItems) {
                    if (toolbarItems.containsKey(name)) continue;
                }
                JSONObject sub = openToolbarMenu(activity, name);
                if (sub == null) continue;
                closeAndWait(activity, sub.optInt("depth"));
                synchronized (toolbarItems) {
                    toolbarItems.put(name, sub.optJSONArray("items"));
                }
                ui.post(() -> { if (barShown) fillChips(activity, pluginItems); });
            }
            busy = false;
            ui.post(() -> { if (barShown) fillChips(activity, pluginItems); });
        });
    }

    private static void takePluginsMenu(MainActivity activity, JSONArray read) {
        synchronized (toolbarItems) {
            for (int i = 0; i < read.length(); i++) {
                JSONObject item = read.optJSONObject(i);
                if (item != null && item.optBoolean("submenu"))
                    toolbarItems.put(clean(item.optString("name")), item.optJSONArray("items"));
            }
        }
        ui.post(() -> {
            pluginItems = read;
            if (barShown) fillChips(activity, read);
        });
    }

    /** Opens Studio's Plugins menu and that toolbar's submenu; the submenu (with "depth", the number of Studio
     *  menus open) or null, with nothing left open. Runs on {@code io}. */
    private static JSONObject openToolbarMenu(MainActivity activity, String name) {
        JSONArray open = openPluginsMenu(activity);
        JSONObject root = open != null && open.length() > 0 ? open.optJSONObject(open.length() - 1) : null;
        JSONObject target = root != null ? find(root.optJSONArray("items"), name) : null;
        if (target == null || !target.optBoolean("submenu")) {
            closeAndWait(activity, open != null ? open.length() : 0);
            return null;
        }
        click(root.optLong("hwnd"), target.optJSONArray("rect"));
        JSONObject got = waitForMenus(2, 2500);
        JSONArray now = got != null ? got.optJSONArray("menus") : null;
        if (now == null || now.length() < 2) {
            closeAndWait(activity, now != null ? now.length() : 1);
            return null;
        }
        try {
            return new JSONObject(now.optJSONObject(0).toString()).put("depth", now.length());
        } catch (JSONException e) {
            closeAndWait(activity, now.length());
            return null;
        }
    }

    /** A ribbon button: the item in that toolbar's submenu (or the Plugins menu itself), clicked where Studio
     *  drew it, so the plugin sees its own button pressed. */
    private static void press(MainActivity activity, String toolbar, String button) {
        // A panel the button opens stays open (the touch plugin hides other plugins' panels in mobile mode).
        MobileOverlay.sendCommand(activity, "pluginpress");
        // The button's action triggered (studiomenu.dll pluginpress), no menu opened, when the DLL read it.
        JSONArray from;
        synchronized (toolbarItems) {
            from = toolbar == null ? pluginItems : toolbarItems.get(toolbar);
        }
        JSONObject known = find(from, button);
        String path = known != null ? known.optString("path", "") : "";
        if (!path.isEmpty()) {
            io.execute(() -> {
                // Pressed once the touch plugin has "pluginpress" (it polls four times a second): pressed
                // before, the plugin's panel opened while the plugin still hid other plugins' panels.
                for (int i = 0; i < 30 && MobileOverlay.commandWaiting(activity, "pluginpress"); i++) sleep(50);
                ask("pluginpress " + path);
                refreshToggles(activity);
            });
            return;
        }
        busy = true;
        io.execute(() -> {
            try {
                if (toolbar == null) {   // Manage Plugins, Plugins Folder
                    JSONArray open = openPluginsMenu(activity);
                    JSONObject root = open != null && open.length() > 0 ? open.optJSONObject(open.length() - 1) : null;
                    JSONObject target = root != null ? find(root.optJSONArray("items"), button) : null;
                    if (target == null) { closeAndWait(activity, open != null ? open.length() : 0); return; }
                    click(root.optLong("hwnd"), target.optJSONArray("rect"));
                    waitClosed();
                    return;
                }
                JSONObject sub = openToolbarMenu(activity, toolbar);
                if (sub == null) return;
                JSONObject target = find(sub.optJSONArray("items"), button);
                if (target == null || !target.optBoolean("enabled", true)) { closeAndWait(activity, sub.optInt("depth")); return; }
                // The DLL moves Studio's menus off screen again 300 ms after a click (the submenu opened while they
                // were back): read where the submenu is now, then click the button there.
                sleep(400);
                JSONArray now = menus();
                JSONObject menu = now.length() > 0 ? now.optJSONObject(0) : null;
                JSONObject moved = menu != null ? find(menu.optJSONArray("items"), button) : null;
                if (moved == null) { closeAndWait(activity, now.length()); return; }
                click(menu.optLong("hwnd"), moved.optJSONArray("rect"));
                waitClosed();
                refreshToggles(activity);
            } finally {
                busy = false;
            }
        });
    }

    /** Studio's Plugins menu read again for the toggles, after a button press or a plugin's panel opening or closing:
     *  a plugin turns its button on or off (PluginToolbarButton:SetActive) as it handles the click, a moment later.
     *  On a thread of its own, as the later reads in {@link #showRibbon}. */
    static void refreshToggles(MainActivity activity) {
        String before = pluginItems.toString();
        new Thread(() -> {
            for (long wait : new long[] {300, 1000}) {
                sleep(wait);
                if (!barShown) return;
                JSONObject again = ask("pluginsmenu");
                JSONArray later = again != null ? again.optJSONArray("items") : null;
                if (later != null && !later.toString().equals(before)) {
                    takePluginsMenu(activity, later);
                    return;
                }
            }
        }, "plugin toggles").start();
    }

    /** One ribbon group: buttons in a row, the group's name under them, a rule after it. */
    private static void addGroup(MainActivity activity, String title, String toolbar, JSONArray buttons) {
        LinearLayout group = new LinearLayout(activity);
        group.setOrientation(LinearLayout.VERTICAL);
        group.setGravity(Gravity.CENTER_HORIZONTAL);
        LinearLayout row = new LinearLayout(activity);
        row.setOrientation(LinearLayout.HORIZONTAL);
        for (int i = 0; i < buttons.length(); i++) {
            JSONObject item = buttons.optJSONObject(i);
            // Studio's Plugins tab leaves out what cannot be used here (Save as Local Plugin, Publish as Plugin).
            if (item == null || item.optBoolean("separator") || item.optBoolean("submenu")
                    || (toolbar == null && !item.optBoolean("enabled", true))) continue;
            row.addView(ribbonButton(activity, toolbar, item));
        }
        if (row.getChildCount() == 0) return;
        // Same compact height as Tools, with a rule between plugin groups.
        group.addView(row, new LinearLayout.LayoutParams(-2, -1));
        group.setContentDescription(title);
        ribbonGroups.addView(group, new LinearLayout.LayoutParams(-2, -1));
        View rule = new View(activity);
        rule.setBackgroundColor(C_LINE);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(dp(activity, 1), dp(activity, 50));
        lp.gravity = Gravity.CENTER_VERTICAL;
        lp.setMargins(dp(activity, 3), 0, dp(activity, 3), 0);
        ribbonGroups.addView(rule, lp);
    }

    private static View ribbonButton(MainActivity activity, String toolbar, JSONObject item) {
        String name = clean(item.optString("name"));
        boolean enabled = item.optBoolean("enabled", true);
        LinearLayout b = new LinearLayout(activity);
        b.setOrientation(LinearLayout.VERTICAL);
        b.setGravity(Gravity.CENTER_HORIZONTAL);
        b.setLayoutParams(new LinearLayout.LayoutParams(dp(activity, 70), -1));
        b.setGravity(Gravity.CENTER);
        b.setPadding(dp(activity, 2), dp(activity, 3), dp(activity, 2), dp(activity, 2));
        b.setBackground(new RippleDrawable(ColorStateList.valueOf(C_RIPPLE), null, new ColorDrawable(0xffffffff)));
        b.setEnabled(enabled);
        b.setAlpha(enabled ? 1f : 0.45f);
        b.setContentDescription(name);
        Bitmap bitmap = toolbar == null ? themedIcon(activity, name) : null;
        if (bitmap == null) bitmap = icon(activity, item.optString("icon", null));
        if (bitmap == null && toolbar != null) {   // a plugin's: Studio's menu has no icon for it
            JSONObject icons = pluginIcons(activity).optJSONObject(toolbar);
            if (icons != null) bitmap = icon(activity, icons.optString(name, null));
        }
        if (bitmap != null) {
            ImageView image = new ImageView(activity);
            image.setImageBitmap(bitmap);
            image.setScaleType(ImageView.ScaleType.FIT_CENTER);
            b.addView(image, new LinearLayout.LayoutParams(dp(activity, 26), dp(activity, 26)));
        } else {   // no icon: the name's first letter, as a tile
            TextView tile = text(activity, name.isEmpty() ? "?" : name.substring(0, 1).toUpperCase(), 16, C_TEXT);
            GradientDrawable shape = new GradientDrawable();
            shape.setColor(C_CHIP);
            shape.setCornerRadius(dp(activity, 6));
            tile.setBackground(shape);
            b.addView(tile, new LinearLayout.LayoutParams(dp(activity, 26), dp(activity, 26)));
        }
        TextView label = text(activity, name, 10.5f, C_TEXT);   // two lines, as Studio wraps "Manage / Plugins"
        label.setSingleLine(false);
        label.setMaxLines(2);
        label.setLineSpacing(0, 0.88f);
        label.setGravity(Gravity.CENTER_HORIZONTAL);
        label.setEllipsize(android.text.TextUtils.TruncateAt.END);
        b.addView(label, new LinearLayout.LayoutParams(-1, -2));
        // A toggle on (studiomenu.dll "checked": PluginToolbarButton:SetActive, or Manage Plugins' panel open) looks
        // as Studio draws one, and as the Home tab's own toggles do (Tools).
        if (item.optBoolean("checked")) MobileOverlay.cellStyle(b, true, activity);
        if (enabled) b.setOnClickListener(v -> press(activity, toolbar, name));
        return b;
    }

    /** The bar redrawn when pluginicons.py has matched the plugins' own icons to the menu just read (it has most
     *  of them already: it fetches every plugin's at Studio's start). Checked on the UI thread, not on {@code io}:
     *  waiting there held back the buttons pressed meanwhile (their panels came after the touch plugin's window
     *  for them had closed, and were hidden). */
    private static Runnable iconWatch;
    private static void watchPluginIcons(MainActivity activity) {
        ui.post(() -> {
            if (iconWatch != null) ui.removeCallbacks(iconWatch);
            final long[] seen = {pluginIconsAt(activity)};
            final int[] left = {30};
            iconWatch = new Runnable() {
                @Override public void run() {
                    if (!barShown || --left[0] < 0) { iconWatch = null; return; }
                    long at = pluginIconsAt(activity);
                    if (at != seen[0]) {
                        seen[0] = at;
                        fillChips(activity, pluginItems);
                    }
                    ui.postDelayed(this, 500);
                }
            };
            ui.postDelayed(iconWatch, 300);
        });
    }

    /** The Plugins menu as read, for pluginicons.py (tmp/studio-droid-pluginsmenu.json). */
    private static void writeMenu(Context ctx, JSONArray items) {
        File dir = XServerService.tmpDir(ctx), part = new File(dir, "studio-droid-pluginsmenu.json.part");
        try (OutputStream out = new java.io.FileOutputStream(part)) {
            out.write(new JSONObject().put("items", items).toString().getBytes(StandardCharsets.UTF_8));
        } catch (Exception e) {
            return;
        }
        part.renameTo(new File(dir, "studio-droid-pluginsmenu.json"));
    }

    /** The plugins' buttons' icons, {toolbar: {button: KEY}}, as pluginicons.py found them in the plugins'
     *  files (tmp/studio-droid-icons/plugins.json); read again when it changes. */
    private static JSONObject pluginIcons = new JSONObject();
    private static long pluginIconsRead;
    private static File pluginIconsFile(Context ctx) {
        return new File(new File(XServerService.tmpDir(ctx), "studio-droid-icons"), "plugins.json");
    }
    private static long pluginIconsAt(Context ctx) {
        return pluginIconsFile(ctx).lastModified();
    }
    private static synchronized JSONObject pluginIcons(Context ctx) {
        File f = pluginIconsFile(ctx);
        long at = f.lastModified();
        if (at != pluginIconsRead) {
            pluginIconsRead = at;
            try {
                JSONObject all = new JSONObject(new String(java.nio.file.Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8));
                JSONObject toolbars = all.optJSONObject("toolbars");
                pluginIcons = toolbars != null ? toolbars : new JSONObject();
            } catch (Exception e) {
                pluginIcons = new JSONObject();
            }
        }
        return pluginIcons;
    }

    /** A button's icon, as studiomenu.dll (KEY: Qt's cache key) or pluginicons.py (a + asset id, or f + a
     *  content path) saved it: tmp/studio-droid-icons/KEY.png. Bounded so dead Qt keys never accumulate forever. */
    private static final android.util.LruCache<String, Bitmap> icons = new android.util.LruCache<String, Bitmap>(4 << 20) {
        @Override protected int sizeOf(String key, Bitmap b) { return b.getByteCount(); }
    };

    static void clearCache() {
        icons.evictAll();
        themedFiles.clear();
        themedFilesAt = -1;
    }

    static void detach() {
        detachRibbon();
        dismissPopup();
        if (watcher != null) {
            ui.removeCallbacks(watcher);
            watcher = null;
        }
    }
    /** themedIcon's file for each action and theme (null: none installed), valid while Versions/ is unchanged. */
    private static final Map<String, File> themedFiles = new HashMap<>();
    private static long themedFilesAt = -1;
    /** Qt's menu pixmaps can retain light-theme black details. Prefer Studio's actual themed artwork for its
     * own management actions; plugin-provided icons and the raw-pixmap fallback stay untouched. */
    private static Bitmap themedIcon(Context ctx, String action) {
        if (!StudioPluginIcons.themed(action)) return null;
        File versions = new File(Runtime.rootfs(ctx), "root/prefix/drive_c/users/user/AppData/Local/Roblox/Versions");
        boolean dark = StudioTheme.dark(ctx);
        // Where the icon is, remembered until Versions/ changes (an update or a removed version): listing and
        // statting every version's paths again cost the UI thread each time the ribbon was built.
        long at = versions.lastModified();
        if (at != themedFilesAt) {
            themedFiles.clear();
            themedFilesAt = at;
        }
        String fileKey = action + (dark ? "\0dark" : "\0light");
        File asset;
        if (themedFiles.containsKey(fileKey)) {
            asset = themedFiles.get(fileKey);
        } else {
            asset = StudioPluginIcons.find(versions, action, dark);
            themedFiles.put(fileKey, asset);
        }
        if (asset == null) return null;
        String key = "themed:" + asset.getPath();   // includes the version and theme: no stale icon after a switch
        Bitmap bitmap = icons.get(key);
        if (bitmap == null) {
            bitmap = BitmapFactory.decodeFile(asset.getPath());
            if (bitmap != null) icons.put(key, bitmap);
        }
        return bitmap;
    }

    private static Bitmap icon(Context ctx, String key) {
        if (key == null || !key.matches("[0-9A-Za-z_]{1,64}")) return null;
        Bitmap b = icons.get(key);
        if (b == null) {
            File f = new File(new File(XServerService.tmpDir(ctx), "studio-droid-icons"), key + ".png");
            b = f.isFile() ? BitmapFactory.decodeFile(f.getPath()) : null;
            if (b != null) icons.put(key, b);
        }
        return b;
    }

    static void hideRibbon(MainActivity activity, View ribbon) {
        ribbon.setVisibility(View.GONE);
        if (!barShown) return;
        barShown = false;
        dismissPopup();
        closeStudioMenus(activity);
    }

    /** The activity/theme rebuilt the shared chrome; do not retain its old views or icon watcher. */
    static void detachRibbon() {
        barShown = false;
        busy = false;
        lastMenuHwnd = 0;
        hiddenFor = -1;
        lastPopupRect = null;
        chips = ribbonGroups = null;
        if (iconWatch != null) ui.removeCallbacks(iconWatch);
        iconWatch = null;
        dismissPopup();
    }

    private static void fillChips(MainActivity activity, JSONArray items) {
        if (chips == null) return;
        chips.removeAllViews();
        fillRibbon(activity, items);
        if (ribbonGroups != null) {   // the buttons are in the bar; while reading, it says so after them
            if (items.length() == 0 || busy) {
                TextView wait = text(activity, "Reading plugins…", 12, C_DIM);
                wait.setPadding(dp(activity, 8), 0, dp(activity, 8), 0);
                chips.addView(wait, new LinearLayout.LayoutParams(-2, -1));
            }
            return;
        }
        if (items.length() == 0) {
            TextView wait = text(activity, "Reading plugins…", 12, C_DIM);
            wait.setPadding(dp(activity, 8), 0, dp(activity, 8), 0);
            chips.addView(wait, new LinearLayout.LayoutParams(-2, -1));
            return;
        }
        for (int i = 0; i < items.length(); i++) {
            JSONObject item = items.optJSONObject(i);
            if (item == null || item.optBoolean("separator") || !item.optBoolean("enabled", true)) continue;
            final String name = clean(item.optString("name"));
            final boolean submenu = item.optBoolean("submenu");
            TextView chip = text(activity, submenu ? name + "  ▾" : name, 12.5f, item.optBoolean("enabled", true) ? C_TEXT : C_DIM);
            chip.setPadding(dp(activity, 12), 0, dp(activity, 12), 0);
            GradientDrawable shape = new GradientDrawable();
            shape.setColor(C_CHIP);
            shape.setCornerRadius(dp(activity, 14));
            chip.setBackground(new RippleDrawable(ColorStateList.valueOf(C_RIPPLE), shape, null));
            chip.setEnabled(item.optBoolean("enabled", true));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-2, dp(activity, 30));
            lp.setMargins(dp(activity, 3), 0, dp(activity, 3), 0);
            chips.addView(chip, lp);
            chip.setOnClickListener(v -> openToolbar(activity, v, name));
        }
    }

    private static void fillRibbon(MainActivity activity, JSONArray items) {
        if (ribbonGroups == null) return;
        ribbonGroups.removeAllViews();
        // The Plugins menu's own items (Manage Plugins, Plugins Folder): Studio's "Tools" group.
        JSONArray tools = new JSONArray();
        for (int i = 0; i < items.length(); i++) {
            JSONObject item = items.optJSONObject(i);
            if (item != null && !item.optBoolean("separator") && !item.optBoolean("submenu")) tools.put(item);
        }
        addGroup(activity, "Tools", null, tools);
        for (int i = 0; i < items.length(); i++) {
            JSONObject item = items.optJSONObject(i);
            if (item == null || !item.optBoolean("submenu")) continue;
            String name = clean(item.optString("name"));
            // The touch plugin's own (StudioDroidTouch.luau "Void Studio": Touch UI) is not shown: the app keeps its
            // layout on in mobile mode, and the button did nothing there.
            if (TOUCH_TOOLBAR.equals(name)) continue;
            JSONArray buttons;
            synchronized (toolbarItems) {
                buttons = toolbarItems.get(name);
            }
            if (buttons != null) addGroup(activity, name, name, buttons);
        }
    }

    /** A toolbar chip: Studio's Plugins menu, then that toolbar's submenu; its buttons as a dropdown. */
    private static void openToolbar(MainActivity activity, View anchor, String name) {
        busy = true;
        io.execute(() -> {
            JSONArray open = openPluginsMenu(activity);
            JSONObject root = open != null && open.length() > 0 ? open.optJSONObject(open.length() - 1) : null;
            JSONObject target = root != null ? find(root.optJSONArray("items"), name) : null;
            if (target == null) {
                closeAndWait(activity, open != null ? open.length() : 0);
                busy = false;
                return;
            }
            ui.post(() -> pluginItems = root.optJSONArray("items"));
            click(root.optLong("hwnd"), target.optJSONArray("rect"));
            if (!target.optBoolean("submenu")) {   // Manage Plugins, Plugins Folder: done
                waitClosed();
                busy = false;
                return;
            }
            JSONObject got = waitForMenus(2, 2500);
            JSONArray now = got != null ? got.optJSONArray("menus") : null;
            if (now == null || now.length() < 2) {
                closeAndWait(activity, now != null ? now.length() : 1);
                busy = false;
                return;
            }
            JSONObject sub = now.optJSONObject(0);
            ui.post(() -> showMenu(activity, anchor, name, sub, now.length(), true));
        });
    }

    private static JSONObject find(JSONArray items, String name) {
        if (items == null) return null;
        for (int i = 0; i < items.length(); i++) {
            JSONObject item = items.optJSONObject(i);
            if (item != null && name.equals(clean(item.optString("name")))) return item;
        }
        return null;
    }

    // ---- a menu, drawn by the app ------------------------------------------------------------------------

    /**
     * Shows one of Studio's menus as the app's own: below {@code anchor} (a chip), or for a menu Studio opened
     * by itself (a plugin's ShowAsync, a submenu) where Studio drew it, over the plugin (see {@link #place}). {@code depth} is how many of Studio's menus are open (closed with Escape
     * when this one is dismissed without a choice).
     */
    private static void showMenu(MainActivity activity, View anchor, String title, JSONObject menu, int depth, boolean ours) {
        dismissPopup();
        busy = false;
        if (activity.isFinishing()) return;
        LinearLayout list = new LinearLayout(activity);
        list.setOrientation(LinearLayout.VERTICAL);
        list.setPadding(0, dp(activity, 4), 0, dp(activity, 4));
        final boolean[] chosen = {false};
        populateMenuRows(activity, list, anchor, title, menu, depth, ours, chosen);
        ScrollView scroll = new ScrollView(activity);
        scroll.addView(list);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(C_MENU);
        bg.setCornerRadius(dp(activity, 2));
        bg.setStroke(dp(activity, 1), C_MENU_BORDER);
        scroll.setBackground(bg);
        scroll.setClipToOutline(true);
        int screenW = activity.getResources().getDisplayMetrics().widthPixels;
        int width = Math.min(dp(activity, 276), screenW - dp(activity, 24));
        int[] at = anchor == null ? place(activity, menu, depth) : null;
        if (at != null) {
            // A Studio-proportioned context menu, as wide as its items (with icons and shortcuts), not a sheet.
            scroll.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.AT_MOST),
                    View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED));
            width = Math.min(width, Math.max(dp(activity, 176), scroll.getMeasuredWidth()));
        }
        popup = new PopupWindow(scroll, width, ViewGroup.LayoutParams.WRAP_CONTENT, true);
        popup.setElevation(dp(activity, 8));
        popup.setOutsideTouchable(true);
        popup.setBackgroundDrawable(new ColorDrawable(0));
        popup.setOnDismissListener(() -> {
            if (!chosen[0]) {
                // Dismissed: close Studio's menus too (a plugin's ShowAsync returns nil).
                busy = true;
                io.execute(() -> { busy = true; closeAndWait(activity, depth); busy = false; });
            }
        });
        View root = activity.getWindow().getDecorView();
        int maxHeight = activity.getResources().getDisplayMetrics().heightPixels * 3 / 4;
        scroll.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED));
        int naturalH = scroll.getMeasuredHeight();
        if (anchor != null && anchor.isAttachedToWindow()) {
            if (naturalH > maxHeight) popup.setHeight(maxHeight);
            popup.showAsDropDown(anchor, 0, dp(activity, 4));
        } else if (at != null) {
            int[] xyh = fit(activity, root, at, width, naturalH, maxHeight);
            if (xyh[2] < naturalH) popup.setHeight(xyh[2]);
            lastPopupRect = new int[] {xyh[0], xyh[1], width, xyh[2]};
            popup.setClippingEnabled(false);   // placed already, fully on the screen
            if (android.os.Build.VERSION.SDK_INT >= 29) popup.setIsLaidOutInScreen(true);
            popup.showAtLocation(root, Gravity.NO_GRAVITY, xyh[0], xyh[1]);
        } else {
            lastPopupRect = null;
            if (naturalH > maxHeight) popup.setHeight(maxHeight);
            popup.showAtLocation(root, Gravity.CENTER, 0, 0);
        }
    }

    /** True if a menu item has a non-empty Studio geometry (filters out hidden 0x0 QActions). */
    private static boolean hasVisibleRect(JSONObject item) {
        JSONArray rect = item.optJSONArray("rect");
        return rect == null || rect.length() < 4 || (rect.optInt(2) > 0 && rect.optInt(3) > 0);
    }

    /** Splits Qt's "Label\tShortcut" menu text into {label, shortcut}. */
    private static String[] splitLabelAndShortcut(String raw) {
        if (raw == null) return new String[]{"", ""};
        int tab = raw.indexOf('\t');
        if (tab < 0) return new String[]{clean(raw), ""};
        return new String[]{clean(raw.substring(0, tab)), clean(raw.substring(tab + 1))};
    }

    /** Fills (or refreshes in place for stay-open checkbox menus like Output's filter dropdowns) a menu's rows. */
    private static void populateMenuRows(MainActivity activity, LinearLayout list, View anchor, String title,
            JSONObject menu, int depth, boolean ours, boolean[] chosen) {
        list.removeAllViews();
        JSONArray items = menu.optJSONArray("items");
        if (title != null) {
            TextView head = text(activity, title, 11f, C_MENU_DIM);
            head.setGravity(Gravity.CENTER_VERTICAL | Gravity.START);
            head.setPadding(dp(activity, 12), dp(activity, 3), dp(activity, 12), dp(activity, 3));
            list.addView(head);
            View headLine = new View(activity);
            headLine.setBackgroundColor(C_MENU_SEP);
            LinearLayout.LayoutParams hlp = new LinearLayout.LayoutParams(-1, dp(activity, 1));
            hlp.setMargins(0, dp(activity, 2), 0, dp(activity, 3));
            list.addView(headLine, hlp);
        }
        // Check if any visible item carries a checkmark/icon (for left gutter) and measure the widest shortcut
        // so shortcuts sit in a clean left-aligned column just like Studio's native QMenu.
        boolean hasGutter = false;
        int maxShortcutW = 0;
        TextView scMeasure = null;
        for (int i = 0; items != null && i < items.length(); i++) {
            JSONObject item = items.optJSONObject(i);
            if (item == null || item.optBoolean("separator") || !hasVisibleRect(item)) continue;
            if (!hasGutter && (item.has("checked") || icon(activity, item.optString("icon", null)) != null)) {
                hasGutter = true;
            }
            String[] parts = splitLabelAndShortcut(item.optString("name"));
            String sc = clean(item.optString("shortcut", ""));
            if (sc.isEmpty()) sc = parts[1];
            if (!sc.isEmpty()) {
                if (scMeasure == null) scMeasure = text(activity, "", 11.5f, C_MENU_TEXT);
                int w = (int) Math.ceil(scMeasure.getPaint().measureText(sc));
                if (w > maxShortcutW) maxShortcutW = w;
            }
        }
        final String beforeItems = items != null ? items.toString() : "";
        final long hwnd = menu.optLong("hwnd");
        boolean hasRows = false;
        boolean pendingSep = false;
        for (int i = 0; items != null && i < items.length(); i++) {
            JSONObject item = items.optJSONObject(i);
            if (item == null || !hasVisibleRect(item)) continue;
            if (item.optBoolean("separator")) {
                if (hasRows) pendingSep = true;
                continue;
            }
            String[] parts = splitLabelAndShortcut(item.optString("name"));
            String label = parts[0];
            String shortcut = clean(item.optString("shortcut", ""));
            if (shortcut.isEmpty()) shortcut = parts[1];
            if (label.isEmpty()) continue;
            if (pendingSep) {
                View line = new View(activity);
                line.setBackgroundColor(C_MENU_SEP);
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, dp(activity, 1));
                lp.setMargins(0, dp(activity, 3), 0, dp(activity, 3));
                list.addView(line, lp);
                pendingSep = false;
            }
            hasRows = true;
            boolean enabled = item.optBoolean("enabled", true);
            boolean checked = item.optBoolean("checked", false);
            boolean submenu = item.optBoolean("submenu", false);
            Bitmap bmp = checked ? null : icon(activity, item.optString("icon", null));
            int fg = enabled ? C_MENU_TEXT : C_MENU_DIM;

            LinearLayout row = new LinearLayout(activity);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setPadding(dp(activity, hasGutter ? 8 : 20), dp(activity, 2), dp(activity, 10), dp(activity, 2));
            row.setMinimumHeight(dp(activity, 28));
            row.setBackground(new RippleDrawable(ColorStateList.valueOf(C_MENU_RIPPLE), null, new ColorDrawable(0xffffffff)));
            row.setEnabled(enabled);

            if (hasGutter) {
                FrameLayout slot = new FrameLayout(activity);
                LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(dp(activity, 18), dp(activity, 18));
                slp.setMarginEnd(dp(activity, 8));
                if (checked) {
                    TextView tick = text(activity, "✓", 12f, fg);
                    slot.addView(tick, new FrameLayout.LayoutParams(-1, -1, Gravity.CENTER));
                } else if (bmp != null) {
                    ImageView iv = new ImageView(activity);
                    iv.setImageBitmap(bmp);
                    iv.setScaleType(ImageView.ScaleType.FIT_CENTER);
                    iv.setAlpha(enabled ? 1f : 0.4f);
                    slot.addView(iv, new FrameLayout.LayoutParams(dp(activity, 14), dp(activity, 14), Gravity.CENTER));
                }
                row.addView(slot, slp);
            }

            TextView labelView = text(activity, label, 12f, fg);
            labelView.setGravity(Gravity.CENTER_VERTICAL | Gravity.START);
            labelView.setEllipsize(TextUtils.TruncateAt.END);
            row.addView(labelView, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

            if (submenu) {
                TextView chev = text(activity, "▸", 11f, fg);
                chev.setPadding(dp(activity, 12), 0, 0, 0);
                row.addView(chev, new LinearLayout.LayoutParams(-2, -2));
            } else if (!shortcut.isEmpty()) {
                TextView sc = text(activity, shortcut, 11.5f, fg);
                sc.setGravity(Gravity.CENTER_VERTICAL | Gravity.START);
                sc.setMinWidth(maxShortcutW);
                sc.setPadding(dp(activity, 18), 0, 0, 0);
                row.addView(sc, new LinearLayout.LayoutParams(-2, -2));
            } else if (maxShortcutW > 0) {
                // Keep label column width consistent when other items have shortcuts.
                View sp = new View(activity);
                row.addView(sp, new LinearLayout.LayoutParams(maxShortcutW + dp(activity, 18), 1));
            }

            final JSONObject pick = item;
            row.setOnClickListener(v -> {
                if (busy) return;
                if (!ours && !pick.optBoolean("submenu") && (pick.has("checked") || pick.optBoolean("widget"))) {
                    // Checkable QWidgetAction menus (Output's All Messages / All Contexts / ...) stay open after
                    // toggling a checkbox so multiple filters can be toggled in one visit. Refresh checkmarks in
                    // place if Studio keeps the menu open; dismiss if Studio closed it on click.
                    busy = true;
                    io.execute(() -> {
                        click(hwnd, pick.optJSONArray("rect"));
                        JSONObject latest = null;
                        int latestDepth = depth;
                        long end = System.currentTimeMillis() + 400;
                        while (true) {
                            sleep(60);
                            JSONArray open = menus();
                            latest = null;
                            for (int k = 0; k < open.length(); k++) {
                                JSONObject m = open.optJSONObject(k);
                                if (m != null && m.optLong("hwnd") == hwnd) {
                                    latest = m;
                                    latestDepth = open.length();
                                    break;
                                }
                            }
                            if (latest == null) {
                                if (open.length() == 0) lastMenuHwnd = 0;
                                ui.post(() -> {
                                    chosen[0] = true;
                                    dismissPopup();
                                });
                                busy = false;
                                return;
                            }
                            JSONArray after = latest.optJSONArray("items");
                            if ((after != null && !after.toString().equals(beforeItems))
                                    || System.currentTimeMillis() >= end)
                                break;
                        }
                        final JSONObject updated = latest;
                        final int nextDepth = latestDepth;
                        ui.post(() -> {
                            if (popup != null && popup.isShowing() && !activity.isFinishing())
                                populateMenuRows(activity, list, anchor, title, updated, nextDepth, ours, chosen);
                            busy = false;
                        });
                    });
                    return;
                }
                final String chosenLabel = label;
                busy = true;
                chosen[0] = true;
                dismissPopup();
                if (!ours && "Insert Object...".equals(chosenLabel) && MobileOverlay.onViewTab()) {
                    // Studio's ObjectInsertionContainerWidget is a frameless popup that opens outside the 3D viewport
                    // crop; route 3D-viewport Insert Object... to Void Studio's touch-native Insert Object picker.
                    io.execute(() -> {
                        closeAndWait(activity, depth);
                        busy = false;
                        ui.post(() -> MobileOverlay.sendCommand(activity, "insertobject"));
                    });
                    return;
                }
                io.execute(() -> click(hwnd, pick.optJSONArray("rect")));
                if (pick.optBoolean("submenu")) {
                    // Studio opens the submenu; show it in turn.
                    io.execute(() -> {
                        JSONObject got = waitForMenus(depth + 1, 2000);
                        JSONArray now = got != null ? got.optJSONArray("menus") : null;
                        if (now == null || now.length() == 0) {
                            closeAndWait(activity, depth);
                            busy = false;
                            return;
                        }
                        JSONObject sub = now.optJSONObject(0);
                        for (int k = 0; k < now.length(); k++) {
                            JSONObject cand = now.optJSONObject(k);
                            if (cand != null && cand.optLong("hwnd") != hwnd) { sub = cand; break; }
                        }
                        final JSONObject next = sub;
                        final int nextDepth = now.length();
                        ui.post(() -> showMenu(activity, anchor, chosenLabel, next, nextDepth, ours));
                    });
                } else {
                    io.execute(() -> {
                        waitClosed();
                        busy = false;
                        ui.post(() -> TextFieldKeyboard.checkAfterTap(activity, 250));
                    });
                }
            });
            list.addView(row, new LinearLayout.LayoutParams(-1, -2));
        }
    }

    /**
     * Where a menu Studio opened by itself goes, on the phone's screen: {x, y, snapped}, or null when that place
     * is not on the picture (the menu is then shown in the middle as before). A plugin's ShowAsync is a
     * QMenu::exec at Studio's cursor, the point the user tapped, so the menu opens there; a submenu (or a menu
     * not at the cursor) opens where Studio drew it, beside its parent. snapped: opened at the cursor.
     */
    private static int[] place(MainActivity activity, JSONObject menu, int depth) {
        if (depth <= 1 && android.os.SystemClock.uptimeMillis() - rightClickAt < 1500) {
            rightClickAt = 0;
            return new int[] {rightClickX, rightClickY, 1};
        }
        if (depth >= 2 && lastPopupRect != null) {
            // Anchor submenus neatly relative to their parent popup rather than Studio's off-crop coordinates
            // (which could jump over the top ribbon or fall back to Gravity.CENTER).
            return new int[] {lastPopupRect[0] + dp(activity, 14), lastPopupRect[1] + dp(activity, 24), 0};
        }
        JSONArray rect = menu.optJSONArray("rect");
        LorieView view = activity.getLorieView();
        if (rect == null || rect.length() < 4 || view == null) return null;
        // In mobile mode the DLL keeps the menu off screen, moved left by OFF_SCREEN (studiomenu.c).
        int x = rect.optInt(0), y = rect.optInt(1);
        if (x <= -15000) x += 30000;
        int[] c = lastCursor;
        boolean snapped = false;
        if (depth <= 1 && c != null) {
            // Qt put the menu's corner at the cursor, unless it was pushed back onto Studio's screen: either
            // way the cursor is where the user tapped.
            x = c[0];
            y = c[1];
            snapped = true;
        }
        float[] p = new float[2];
        boolean mapped = false;
        // Docked Output and the landscape side pane are drawn as separate renderer regions outside the main crop:
        // map menus opened from them through their region rectangle so the popup opens right at the tapped button.
        for (int[] region : new int[][] {MobileOverlay.outputInput(), MobileOverlay.paneInput()}) {
            if (region != null && region[2] > 0 && region[3] > 0 && region[6] > region[4] && region[7] > region[5]
                    && x >= region[0] - 8 && x <= region[0] + region[2] + 8
                    && y >= region[1] - 8 && y <= region[1] + region[3] + 8) {
                p[0] = region[4] + (x - region[0]) * (region[6] - region[4]) / (float) region[2];
                p[1] = region[5] + (y - region[1]) * (region[7] - region[5]) / (float) region[3];
                mapped = true;
                break;
            }
        }
        if (!mapped && !view.screenToView(x, y, p)) return null;
        int[] loc = new int[2];
        view.getLocationOnScreen(loc);
        int px = loc[0] + Math.round(p[0]), py = loc[1] + Math.round(p[1]);
        if (px < loc[0] || py < loc[1] || px > loc[0] + view.getWidth() || py > loc[1] + view.getHeight()) return null;
        return new int[] {px, py, snapped ? 1 : 0};
    }

    /**
     * Places the popup directly at {@code at} (the right-click point), returning {@code {x, y, height}}.
     * Opens below the point if it fits, above if it fits above, or caps the scrollable height to whichever
     * side has more room so tall menus (like the 3D viewport menu) stay anchored right at the right-click
     * instead of jumping to the top of the screen.
     */
    private static int[] fit(MainActivity activity, View root, int[] at, int w, int naturalH, int maxHeight) {
        android.graphics.Rect screen = new android.graphics.Rect();
        root.getWindowVisibleDisplayFrame(screen);
        int m = dp(activity, 4);
        int left = screen.left + m, top = screen.top + m, right = screen.right - m, bottom = screen.bottom - m;
        int x;
        if (at[0] + w <= right) {
            x = at[0];
        } else if (at[0] - w >= left) {
            x = at[0] - w;
        } else {
            x = Math.max(left, Math.min(at[0], right - w));
        }
        int spaceBelow = Math.max(0, bottom - at[1]);
        int spaceAbove = Math.max(0, at[1] - top);
        int y, h;
        int availTotal = Math.max(dp(activity, 80), bottom - top);
        int cap = Math.min(maxHeight, availTotal);
        if (naturalH <= spaceBelow) {
            h = Math.min(naturalH, cap);
            y = at[1];
        } else if (at[2] != 0 && naturalH <= spaceAbove) {
            h = Math.min(naturalH, cap);
            y = at[1] - h;
        } else if (spaceBelow >= spaceAbove || at[2] == 0) {
            h = Math.min(Math.min(naturalH, cap), Math.max(dp(activity, 200), spaceBelow));
            h = Math.min(h, availTotal);
            y = Math.min(at[1], bottom - h);
        } else {
            h = Math.min(Math.min(naturalH, cap), Math.max(dp(activity, 200), spaceAbove));
            h = Math.min(h, availTotal);
            y = Math.max(top, at[1] - h);
        }
        if (y < top) y = top;
        return new int[] {x, y, h};
    }

    static boolean showing() {
        PopupWindow p = popup;
        return p != null && p.isShowing();
    }

    private static void dismissPopup() {
        PopupWindow p = popup;
        popup = null;
        if (p != null && p.isShowing()) p.dismiss();
    }

    // ---- menus plugins show ------------------------------------------------------------------------------

    /** Watches for menus Studio opens by itself (a plugin's PluginMenu:ShowAsync, a context menu). */
    static void startWatching(MainActivity activity) {
        // Studio's menus go off screen as it shows them: the app shows them instead.
        hiddenFor = -1;
        io.execute(PluginMenus::hideMenus);
        if (watcher != null) return;
        watcher = new Runnable() {
            int ticks;
            @Override public void run() {
                if (activity.isFinishing() || activity.isDestroyed()) { watcher = null; return; }
                // Resting: no menu opens without a touch (which wakes Studio first), and each ask woke Studio's
                // UI thread 2.5 times a second through the paced container.
                if (StudioIdle.resting()) { ui.postDelayed(this, 400); return; }
                // The DLL is loaded after Studio starts (and again for a new Studio): told until it answers, then
                // again only for a new Studio (RuntimeService.studioStarts, as BatteryFrameCap), not every 4.8 s.
                // Not queued again while the last one waits (Studio answers late in a play test, and the
                // backlog delayed every other request to the DLL).
                boolean told = hiddenFor == RuntimeService.studioStarts()
                        && android.os.SystemClock.uptimeMillis() - hiddenAt < HIDE_REFRESH_MS;
                if (ticks++ % 3 == 0 && !told && hiding.compareAndSet(false, true))
                    io.execute(() -> { try { hideMenus(); } finally { hiding.set(false); } });
                // fill.py clicking an item of Studio's own File menu (the touch layout's File > Export...) is
                // not a menu to show: it opens and closes by itself.
                boolean helperMenu = new java.io.File(XServerService.tmpDir(activity), "studio-droid-menujob").exists();
                // One poll at a time: when an ask stalls (up to its 3.5 s timeout) the 400 ms ticks would
                // otherwise pile up on the single io thread and delay every plugin tap behind them.
                if (!busy && !helperMenu && (popup == null || !popup.isShowing()) && MobileOverlay.watchMenus()
                        && polling.compareAndSet(false, true))
                    io.execute(() -> {
                        try {
                            JSONArray open = menus();
                            if (open.length() == 0) { lastMenuHwnd = 0; return; }
                            JSONObject top = open.optJSONObject(0);
                            long hwnd = top.optLong("hwnd");
                            if (busy || hwnd == lastMenuHwnd) return;
                            lastMenuHwnd = hwnd;
                            Log.i(TAG, "Studio opened a menu: " + top.optJSONArray("items").length() + " items");
                            int depth = open.length();
                            ui.post(() -> showMenu(activity, null, null, top, depth, false));
                        } finally {
                            polling.set(false);
                        }
                    });
                ui.postDelayed(this, 400);
            }
        };
        ui.postDelayed(watcher, 1000);
    }

    /** "hide 1" to the DLL; remembered for this Studio once it answers. IO thread. */
    private static void hideMenus() {
        int studio = RuntimeService.studioStarts();
        JSONObject answer = ask("hide 1");
        if (answer != null && answer.optBoolean("ok")) {
            hiddenFor = studio;
            hiddenAt = android.os.SystemClock.uptimeMillis();
        }
    }

    static void stopWatching() {
        hiddenFor = -1;
        io.execute(() -> ask("hide 0"));
        if (watcher != null) ui.removeCallbacks(watcher);
        watcher = null;
        dismissPopup();
    }

    // ---- helpers ---------------------------------------------------------------------------------------

    /** Plugin button labels carry their toolbar layout ("Moon\nAnimator\n------------"): one line, no rules. */
    static String clean(String s) {
        StringBuilder b = new StringBuilder();
        for (String part : s.split("\n")) {
            String t = part.trim();
            if (t.isEmpty() || t.matches("[-_=—–.]{3,}")) continue;
            if (b.length() > 0) b.append(' ');
            b.append(t);
        }
        return b.toString();
    }

    private static TextView text(Context ctx, String s, float size, int color) {
        TextView t = new TextView(ctx);
        t.setText(s);
        t.setTextSize(size);
        t.setTextColor(color);
        t.setGravity(Gravity.CENTER);
        t.setSingleLine(true);
        t.setTypeface(Typeface.create("sans-serif", Typeface.NORMAL));
        return t;
    }

    private static int dp(Context ctx, float v) {
        return Math.round(v * ctx.getResources().getDisplayMetrics().density);
    }
}

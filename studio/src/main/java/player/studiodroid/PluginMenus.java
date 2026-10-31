package player.studiodroid;

import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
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
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Studio's own menus as the app's: the Plugins bar (the top bar turned into the plugins' toolbars, with a back
 * button) and the menus plugins show with PluginMenu:ShowAsync. Studio's Qt menus are read from
 * studiomenu.dll inside Studio (127.0.0.1:8793: items, separators, submenus, checked and disabled states, where
 * Studio drew each one); Studio's menu stays behind the app, and a tap here is a click on the item Studio drew,
 * so Studio (and the plugin waiting on ShowAsync) sees its own menu being used.
 */
final class PluginMenus {
    private static final String TAG = "studio-droid-menus";
    private static final int PORT = 8793;
    private static final int C_BAR = 0xff353535, C_MENU = 0xff2b2b2b, C_TEXT = 0xffe5e5e5, C_DIM = 0xff7a7a7a,
            C_LINE = 0xff444444, C_CHIP = 0xff404040;

    private static final ExecutorService io = Executors.newSingleThreadExecutor();
    private static final Handler ui = new Handler(Looper.getMainLooper());

    /** The Plugins bar is up (the top bar shows the plugins' toolbars). */
    static boolean barShown;
    private static LinearLayout chips;
    private static PopupWindow popup;
    /** The Plugins menu's items, as last read (the bar's chips). */
    private static JSONArray pluginItems = new JSONArray();
    /** A menu flow of ours is running (opening the Plugins menu, a toolbar): the watcher leaves it alone. */
    private static volatile boolean busy;
    private static Runnable watcher;
    private static long lastMenuHwnd;

    // ---- the DLL -------------------------------------------------------------------------------------

    static JSONObject ask(String what) {
        try (Socket s = new Socket()) {
            s.connect(new InetSocketAddress("127.0.0.1", PORT), 500);
            s.setSoTimeout(3000);
            OutputStream out = s.getOutputStream();
            out.write((what + "\n").getBytes(StandardCharsets.US_ASCII));
            out.flush();
            InputStream in = s.getInputStream();
            ByteArrayOutputStream data = new ByteArrayOutputStream();
            byte[] buf = new byte[16384];
            for (int n; (n = in.read(buf)) > 0; )
                data.write(buf, 0, n);
            return new JSONObject(data.toString("UTF-8").trim());
        } catch (Exception e) {
            return null;
        }
    }

    /** Open popup menus, topmost first (empty if none or the DLL is not up). */
    private static JSONArray menus() {
        JSONObject r = ask("read");
        JSONArray m = r != null ? r.optJSONArray("menus") : null;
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

    // ---- the Plugins bar --------------------------------------------------------------------------------

    /** The Plugins bar, laid over the top bar (gone until the Plugins button is pressed). */
    static View buildBar(MainActivity activity, Runnable onBack) {
        LinearLayout bar = new LinearLayout(activity);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setBackgroundColor(C_BAR);
        bar.setVisibility(View.GONE);
        bar.setClickable(true);
        TextView back = text(activity, "‹  PLUGINS", 13, C_TEXT);
        back.setPadding(dp(activity, 12), 0, dp(activity, 14), 0);
        back.setLayoutParams(new LinearLayout.LayoutParams(-2, -1));
        back.setBackground(new RippleDrawable(ColorStateList.valueOf(0x33ffffff), null, null));
        back.setOnClickListener(v -> onBack.run());
        bar.addView(back);
        View rule = new View(activity);
        rule.setBackgroundColor(C_LINE);
        bar.addView(rule, new LinearLayout.LayoutParams(dp(activity, 1), dp(activity, 24)));
        HorizontalScrollView scroll = new HorizontalScrollView(activity);
        scroll.setHorizontalScrollBarEnabled(false);
        chips = new LinearLayout(activity);
        chips.setOrientation(LinearLayout.HORIZONTAL);
        chips.setGravity(Gravity.CENTER_VERTICAL);
        chips.setPadding(dp(activity, 6), 0, dp(activity, 6), 0);
        scroll.addView(chips, new FrameLayout.LayoutParams(-2, -1));
        bar.addView(scroll, new LinearLayout.LayoutParams(0, -1, 1));
        bar.setTag("plugins-bar");
        return bar;
    }

    /** The Plugins button: shows the bar and reads the plugins' toolbars from Studio's Plugins menu. */
    static void showBar(MainActivity activity, View bar) {
        barShown = true;
        bar.setVisibility(View.VISIBLE);
        bar.bringToFront();
        fillChips(activity, pluginItems);
        busy = true;
        io.execute(() -> {
            JSONArray open = openPluginsMenu(activity);
            JSONArray items = open != null && open.length() > 0 ? open.optJSONObject(open.length() - 1).optJSONArray("items") : null;
            closeAndWait(activity, open != null ? open.length() : 0);
            busy = false;
            if (items != null)
                ui.post(() -> {
                    pluginItems = items;
                    if (barShown) fillChips(activity, items);
                });
        });
    }

    static void hideBar(MainActivity activity, View bar) {
        barShown = false;
        bar.setVisibility(View.GONE);
        dismissPopup();
        closeStudioMenus(activity);
    }

    private static void fillChips(MainActivity activity, JSONArray items) {
        if (chips == null) return;
        chips.removeAllViews();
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
            chip.setBackground(new RippleDrawable(ColorStateList.valueOf(0x33ffffff), shape, null));
            chip.setEnabled(item.optBoolean("enabled", true));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-2, dp(activity, 30));
            lp.setMargins(dp(activity, 3), 0, dp(activity, 3), 0);
            chips.addView(chip, lp);
            chip.setOnClickListener(v -> openToolbar(activity, v, name));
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
     * Shows one of Studio's menus as the app's own: below {@code anchor} (a chip), or in the middle of the
     * screen for a plugin's menu. {@code depth} is how many of Studio's menus are open (closed with Escape
     * when this one is dismissed without a choice).
     */
    private static void showMenu(MainActivity activity, View anchor, String title, JSONObject menu, int depth, boolean ours) {
        dismissPopup();
        if (activity.isFinishing()) { busy = false; return; }
        JSONArray items = menu.optJSONArray("items");
        LinearLayout list = new LinearLayout(activity);
        list.setOrientation(LinearLayout.VERTICAL);
        list.setPadding(0, dp(activity, 6), 0, dp(activity, 6));
        if (title != null) {
            TextView head = text(activity, title, 12, C_DIM);
            head.setGravity(Gravity.CENTER_VERTICAL | Gravity.START);
            head.setPadding(dp(activity, 16), dp(activity, 4), dp(activity, 16), dp(activity, 6));
            list.addView(head);
        }
        final boolean[] chosen = {false};
        for (int i = 0; items != null && i < items.length(); i++) {
            JSONObject item = items.optJSONObject(i);
            if (item == null) continue;
            if (item.optBoolean("separator")) {
                View line = new View(activity);
                line.setBackgroundColor(C_LINE);
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, dp(activity, 1));
                lp.setMargins(dp(activity, 12), dp(activity, 5), dp(activity, 12), dp(activity, 5));
                list.addView(line, lp);
                continue;
            }
            boolean enabled = item.optBoolean("enabled", true);
            String label = clean(item.optString("name"));
            if (item.has("checked")) label = (item.optBoolean("checked") ? "✓  " : "     ") + label;
            if (item.optBoolean("submenu")) label = label + "   ›";
            TextView row = text(activity, label, 14.5f, enabled ? C_TEXT : C_DIM);
            row.setGravity(Gravity.CENTER_VERTICAL | Gravity.START);
            row.setPadding(dp(activity, 16), 0, dp(activity, 24), 0);
            row.setMinHeight(dp(activity, 44));
            row.setBackground(new RippleDrawable(ColorStateList.valueOf(0x33ffffff), null, new ColorDrawable(0xffffffff)));
            row.setEnabled(enabled);
            final JSONObject pick = item;
            final long hwnd = menu.optLong("hwnd");
            row.setOnClickListener(v -> {
                chosen[0] = true;
                dismissPopup();
                io.execute(() -> click(hwnd, pick.optJSONArray("rect")));
                if (pick.optBoolean("submenu")) {
                    // Studio opens the submenu; show it in turn.
                    busy = true;
                    io.execute(() -> {
                        JSONObject got = waitForMenus(depth + 1, 2000);
                        JSONArray now = got != null ? got.optJSONArray("menus") : null;
                        if (now == null) { busy = false; return; }
                        JSONObject sub = now.optJSONObject(0);
                        ui.post(() -> showMenu(activity, anchor, clean(pick.optString("name")), sub, now.length(), ours));
                    });
                } else {
                    io.execute(() -> { waitClosed(); busy = false; });
                }
            });
            list.addView(row, new LinearLayout.LayoutParams(-1, -2));
        }
        ScrollView scroll = new ScrollView(activity);
        scroll.addView(list);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(C_MENU);
        bg.setCornerRadius(dp(activity, 10));
        bg.setStroke(dp(activity, 1), C_LINE);
        scroll.setBackground(bg);
        scroll.setClipToOutline(true);
        int width = Math.min(dp(activity, 300), activity.getResources().getDisplayMetrics().widthPixels - dp(activity, 24));
        popup = new PopupWindow(scroll, width, ViewGroup.LayoutParams.WRAP_CONTENT, true);
        popup.setElevation(dp(activity, 12));
        popup.setOutsideTouchable(true);
        popup.setBackgroundDrawable(new ColorDrawable(0));
        popup.setOnDismissListener(() -> {
            if (!chosen[0]) {
                // Dismissed: close Studio's menus too (a plugin's ShowAsync returns nil).
                busy = true;
                io.execute(() -> { closeAndWait(activity, depth); busy = false; });
            }
        });
        View root = activity.getWindow().getDecorView();
        int maxHeight = activity.getResources().getDisplayMetrics().heightPixels * 2 / 3;
        scroll.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(maxHeight, View.MeasureSpec.AT_MOST));
        if (scroll.getMeasuredHeight() >= maxHeight) popup.setHeight(maxHeight);
        if (anchor != null && anchor.isAttachedToWindow())
            popup.showAsDropDown(anchor, 0, dp(activity, 6));
        else
            popup.showAtLocation(root, Gravity.CENTER, 0, 0);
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
        io.execute(() -> ask("hide 1"));
        if (watcher != null) return;
        watcher = new Runnable() {
            int ticks;
            @Override public void run() {
                if (activity.isFinishing() || activity.isDestroyed()) { watcher = null; return; }
                // The DLL is loaded after Studio starts (and again for a new Studio): keep it told.
                if (ticks++ % 12 == 0) io.execute(() -> ask("hide 1"));
                if (!busy && (popup == null || !popup.isShowing()) && MobileOverlay.watchMenus())
                    io.execute(() -> {
                        JSONArray open = menus();
                        if (open.length() == 0) { lastMenuHwnd = 0; return; }
                        JSONObject top = open.optJSONObject(0);
                        long hwnd = top.optLong("hwnd");
                        if (busy || hwnd == lastMenuHwnd) return;
                        lastMenuHwnd = hwnd;
                        Log.i(TAG, "Studio opened a menu: " + top.optJSONArray("items").length() + " items");
                        int depth = open.length();
                        ui.post(() -> showMenu(activity, null, null, top, depth, false));
                    });
                ui.postDelayed(this, 400);
            }
        };
        ui.postDelayed(watcher, 1000);
    }

    static void stopWatching() {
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

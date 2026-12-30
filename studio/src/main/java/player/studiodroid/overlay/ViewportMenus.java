package player.studiodroid.overlay;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapShader;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ComposeShader;
import android.graphics.CornerPathEffect;
import android.graphics.LinearGradient;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PorterDuff;
import android.graphics.RadialGradient;
import android.graphics.Rect;
import android.graphics.Shader;
import android.graphics.SweepGradient;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.StateListDrawable;
import android.text.Editable;
import android.text.InputType;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.util.Log;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.AbsListView;
import android.widget.BaseAdapter;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.GridView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.ScrollView;
import android.widget.TextView;

import com.termux.x11.LorieView;
import com.termux.x11.MainActivity;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import player.studiodroid.runtime.Runtime;
import player.studiodroid.runtime.XServerService;
import player.studiodroid.ui.StudioLook;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * The Part, Insert Object, Material and Color menus, drawn by the app at the screen's own resolution. The touch plugin
 * has the same menus inside Studio's 3D view, but there they shrink with the resolution scale: at the 40 % a tablet
 * gets by default their text was a blur. The plugin posts what they list (StudioDroidTouch.luau menuLists) and carries
 * out what is picked ("act:pick ..."); without its lists the command goes to it as before and it opens its own.
 */
final class ViewportMenus {
    static final String STATE = "studio-droid-menustate.json";
    private static final String TAG = "ViewportMenus", LISTS = "studio-droid-menus.json";
    private static final String INSERTABLE = "content/studio_svg_textures/Shared/InsertableObjects/";
    private static final int ACCENT = 0xff3b8df5;

    /** One open menu: what it shows of the selection, once the plugin has answered. */
    private interface Menu {
        void state(JSONObject state);
    }

    private static Host host;
    private static Menu menu;
    private static String stateId = "";
    private static int asked;
    private static JSONObject lists;
    private static long listsAt = -1;
    private static final Map<String, Bitmap> pictures = new HashMap<>();
    /** The materials picked last, newest first: {material, variant}. */
    private static final List<String[]> recent = new ArrayList<>();
    private static boolean materialRows;

    private ViewportMenus() {}

    /** Whether COMMAND is one of these menus'. */
    static boolean is(String command) {
        return "parts".equals(command) || "insertobject".equals(command)
                || "act:material".equals(command) || "act:color".equals(command);
    }

    /** Opens COMMAND's menu under ANCHOR (its ribbon button; null: at the top of the 3D view). False when the plugin
     *  has not said what is in it: the command is the plugin's then. */
    static boolean open(MainActivity activity, FrameLayout root, String command, View anchor) {
        dismiss();
        JSONObject all = lists(activity);
        if (all == null || root == null) return false;
        Host h = new Host(activity, root, anchor);
        try {
            switch (command) {
                case "parts": menu = partMenu(h, all); break;
                case "insertobject": menu = new ObjectMenu(h, all); break;
                case "act:material": menu = new MaterialMenu(h, all); break;
                default: menu = new ColorMenu(h, all); break;
            }
        } catch (JSONException e) {
            Log.e(TAG, "menu lists", e);
            return false;
        }
        host = h;
        root.addView(h, new FrameLayout.LayoutParams(-1, -1));
        h.setElevation(900f);
        h.bringToFront();
        View panel = h.getChildAt(0);
        panel.setAlpha(0f);
        panel.animate().alpha(1f).setDuration(110).start();
        if (menu != null) {
            stateId = "m" + ++asked;
            MobileOverlay.sendCommand(activity, "act:pick state " + stateId);
        }
        return true;
    }

    static boolean isOpen() {
        return host != null;
    }

    static boolean dismiss() {
        if (host == null) return false;
        Host h = host;
        host = null;
        menu = null;
        stateId = "";
        View field = h.findFocus();
        if (field != null) {
            InputMethodManager imm = (InputMethodManager) h.getContext().getSystemService(Context.INPUT_METHOD_SERVICE);
            if (imm != null) imm.hideSoftInputFromWindow(h.getWindowToken(), 0);
            field.clearFocus();
        }
        if (h.getParent() instanceof ViewGroup) ((ViewGroup) h.getParent()).removeView(h);
        return true;
    }

    /** The keyboard came up or went: the open menu is fitted above it. */
    static void keyboardMoved() {
        if (host != null) host.requestLayout();
    }

    /** The plugin's answer to "act:pick state" is there. */
    static void stateArrived(Context ctx) {
        if (menu == null) return;
        try {
            JSONObject state = new JSONObject(read(new File(XServerService.tmpDir(ctx), STATE)));
            if (stateId.equals(state.optString("id"))) menu.state(state);
        } catch (IOException | JSONException e) {
            Log.w(TAG, "menu state: " + e);
        }
    }

    static void trimMemory() {
        pictures.clear();
    }

    private static void pick(MainActivity activity, String what, String arg) {
        dismiss();
        MobileOverlay.sendCommand(activity, "act:pick " + what + (arg.isEmpty() ? "" : " " + encode(arg)));
    }

    /** Percent-encoded, all but letters and digits: a variant's name can hold anything, and the command is one line that
     *  a play test's side is handed inside Luau. */
    static String encode(String s) {
        StringBuilder out = new StringBuilder();
        for (byte b : s.getBytes(StandardCharsets.UTF_8)) {
            if (b >= '0' && b <= '9' || b >= 'A' && b <= 'Z' || b >= 'a' && b <= 'z') out.append((char) b);
            else out.append(String.format(Locale.ROOT, "%%%02X", b & 0xff));
        }
        return out.toString();
    }

    private static JSONObject lists(Context ctx) {
        File f = new File(XServerService.tmpDir(ctx), LISTS);
        long at = f.lastModified();
        if (at == 0) return null;
        if (lists == null || at != listsAt) {
            try {
                lists = new JSONObject(read(f));
                listsAt = at;
            } catch (IOException | JSONException e) {
                Log.e(TAG, "menu lists", e);
                lists = null;
            }
        }
        return lists;
    }

    private static String read(File f) throws IOException {
        return new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8);
    }

    // ------------------------------------------------------------------------------------------------ the panel

    /** Over the whole screen: a tap outside the panel closes it. Places the panel under its button, above the keyboard;
     *  with too little room there (a phone on its side) it moves up over the bars instead of being cut short. */
    private static final class Host extends FrameLayout {
        final MainActivity activity;
        private final FrameLayout root;
        private final View anchor;
        LinearLayout panel;
        private int widthPx, leastPx;
        private int x, y;

        Host(MainActivity activity, FrameLayout root, View anchor) {
            super(activity);
            this.activity = activity;
            this.root = root;
            this.anchor = anchor;
            setClickable(true);
            setOnClickListener(v -> dismiss());
        }

        /** WIDTH and the LEAST height it is any use at, in dp (0: its natural height). */
        LinearLayout panel(int width, int least) {
            panel = new LinearLayout(activity);
            panel.setOrientation(LinearLayout.VERTICAL);
            panel.setClickable(true);
            int p = dp(activity, 8);
            panel.setPadding(p, p, p, p);
            GradientDrawable face = fill(MobileOverlay.C_MAIN, dp(activity, 10));
            face.setStroke(Math.max(1, dp(activity, 1)), MobileOverlay.C_BORDER);
            panel.setBackground(face);
            panel.setClipToOutline(true);
            panel.setElevation(dp(activity, 10));
            widthPx = dp(activity, width);
            leastPx = least == 0 ? Integer.MAX_VALUE : dp(activity, least);
            addView(panel);
            return panel;
        }

        boolean low() {
            return root.getHeight() < dp(activity, 480);
        }

        @Override protected void onMeasure(int widthSpec, int heightSpec) {
            int w = MeasureSpec.getSize(widthSpec), h = MeasureSpec.getSize(heightSpec);
            setMeasuredDimension(w, h);
            int gap = dp(activity, 8), top = gap, bottom = h - gap, left = gap, right = w - gap;
            int[] me = new int[2], at = new int[2];
            root.getLocationInWindow(me);
            android.view.WindowInsets insets = root.getRootWindowInsets();
            if (insets != null) {
                View window = root.getRootView();
                top = Math.max(top, insets.getSystemWindowInsetTop() - me[1] + dp(activity, 4));
                left = Math.max(left, insets.getSystemWindowInsetLeft() - me[0] + gap);
                right = Math.min(right, window.getWidth() - insets.getSystemWindowInsetRight() - me[0] - gap);
                bottom = Math.min(bottom, window.getHeight() - insets.getStableInsetBottom() - me[1] - gap);
            }
            bottom = Math.min(bottom, h - activity.getImeHeight() - gap);
            int width = Math.max(1, Math.min(widthPx, right - left));
            int from;
            if (anchor != null && anchor.isShown()) {
                anchor.getLocationInWindow(at);
                x = at[0] - me[0];
                from = at[1] - me[1] + anchor.getHeight() + dp(activity, 2);
            } else {
                Rect view = viewRect(activity, root);
                x = view.centerX() - width / 2;
                from = view.top + gap;
            }
            x = Math.max(left, Math.min(right - width, x));
            int exact = MeasureSpec.makeMeasureSpec(width, MeasureSpec.EXACTLY), all = Math.max(1, bottom - top);
            panel.measure(exact, MeasureSpec.makeMeasureSpec(all, MeasureSpec.AT_MOST));
            int least = Math.min(panel.getMeasuredHeight(), leastPx);
            y = Math.max(top, Math.min(from, bottom - least));
            if (panel.getMeasuredHeight() > bottom - y)
                panel.measure(exact, MeasureSpec.makeMeasureSpec(Math.max(1, bottom - y), MeasureSpec.AT_MOST));
        }

        @Override protected void onLayout(boolean changed, int l, int t, int r, int b) {
            panel.layout(x, y, x + panel.getMeasuredWidth(), y + panel.getMeasuredHeight());
        }
    }

    /** Where the 3D view is, in ROOT (without a docked Output's part). */
    static Rect viewRect(MainActivity activity, View root) {
        LorieView studio = activity.getLorieView();
        Rect r = ViewportCapture.viewportRect(studio);
        if (r == null) return new Rect(0, 0, root.getWidth(), root.getHeight());
        int[] at = new int[2], me = new int[2];
        studio.getLocationInWindow(at);
        root.getLocationInWindow(me);
        r.offset(at[0] - me[0], at[1] - me[1]);
        return r;
    }

    // ------------------------------------------------------------------------------------------------ Part

    private static Menu partMenu(Host h, JSONObject all) throws JSONException {
        LinearLayout panel = h.panel(190, 0);
        panel.setPadding(0, 0, 0, 0);
        ScrollView scroll = new ScrollView(h.activity);
        LinearLayout rows = new LinearLayout(h.activity);
        rows.setOrientation(LinearLayout.VERTICAL);
        int p = dp(h.activity, 6);
        rows.setPadding(p, p, p, p);
        scroll.addView(rows);
        panel.addView(scroll, new LinearLayout.LayoutParams(-1, -2));
        JSONArray parts = all.getJSONArray("parts");
        for (int i = 0; i < parts.length(); i++) {
            String name = parts.getString(i);
            String icon = "Block".equals(name) ? "RibbonPart" : "RibbonPart_" + name.replace(" ", "");
            Bitmap picture = themed(h.activity, "content/studio_svg_textures/Shared/Ribbon/%s/Medium/" + icon, "@3x");
            if (picture == null) picture = classPicture(h.activity, "Part");
            View row = row(h.activity, picture, 24, name);
            row.setOnClickListener(v -> pick(h.activity, "part", name));
            rows.addView(row, new LinearLayout.LayoutParams(-1, rowHeight(h.activity)));
        }
        return null;   // (nothing about the selection in it)
    }

    // ------------------------------------------------------------------------------------------------ Insert Object

    private static final class ObjectMenu extends BaseAdapter implements Menu {
        private static final int HEADING = 0, TILES = 1, ROW = 2, NOTE = 3, ACROSS = 4;
        private final Host h;
        private final Context ctx;
        private final List<String> classes = new ArrayList<>();
        private final List<Object[]> home = new ArrayList<>();
        private List<Object[]> shown;

        ObjectMenu(Host h, JSONObject all) throws JSONException {
            this.h = h;
            this.ctx = h.activity;
            JSONArray list = all.getJSONArray("classes"), groups = all.getJSONArray("groups");
            for (int i = 0; i < list.length(); i++) classes.add(list.getString(i));
            Set<String> can = new HashSet<>(classes);
            home.add(new Object[] {HEADING, "Common"});
            List<String> common = strings(all.getJSONArray("common"), can);
            for (int i = 0; i < common.size(); i += ACROSS)
                home.add(new Object[] {TILES, common.subList(i, Math.min(common.size(), i + ACROSS))});
            for (int i = 0; i < groups.length(); i++) {
                home.add(new Object[] {HEADING, groups.getJSONArray(i).getString(0)});
                for (String name : strings(groups.getJSONArray(i).getJSONArray(1), can)) home.add(new Object[] {ROW, name});
            }
            home.add(new Object[] {NOTE, "Search to find all " + classes.size() + " objects"});
            shown = home;

            LinearLayout panel = h.panel(400, 250);
            ListView view = new ListView(ctx);
            plain(view);
            view.setAdapter(this);
            panel.addView(search(ctx, "Search objects to insert", q -> {
                find(q);
                view.setSelection(0);
            }), new LinearLayout.LayoutParams(-1, dp(ctx, 38)));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, dp(ctx, 480), 1);
            lp.topMargin = dp(ctx, 4);
            panel.addView(view, lp);
        }

        private static List<String> strings(JSONArray from, Set<String> can) throws JSONException {
            List<String> out = new ArrayList<>();
            for (int i = 0; i < from.length(); i++) if (can.contains(from.getString(i))) out.add(from.getString(i));
            return out;
        }

        private void find(String q) {
            if (q.isEmpty()) {
                shown = home;
            } else {
                shown = new ArrayList<>();
                List<Object[]> inside = new ArrayList<>();
                for (String name : classes) {   // (names starting with it first)
                    int at = name.toLowerCase(Locale.ROOT).indexOf(q);
                    if (at == 0) shown.add(new Object[] {ROW, name});
                    else if (at > 0) inside.add(new Object[] {ROW, name});
                }
                shown.addAll(inside);
                if (shown.isEmpty()) shown.add(new Object[] {NOTE, "No objects match"});
            }
            notifyDataSetChanged();
        }

        @Override public void state(JSONObject state) {}
        @Override public int getCount() { return shown.size(); }
        @Override public Object getItem(int i) { return shown.get(i); }
        @Override public long getItemId(int i) { return i; }
        @Override public int getViewTypeCount() { return 4; }
        @Override public int getItemViewType(int i) { return (int) shown.get(i)[0]; }
        @Override public boolean areAllItemsEnabled() { return false; }
        @Override public boolean isEnabled(int i) { return false; }   // (each row takes its own taps)

        @Override public View getView(int i, View old, ViewGroup parent) {
            Object what = shown.get(i)[1];
            switch (getItemViewType(i)) {
                case HEADING: {
                    TextView t = old != null ? (TextView) old : label(ctx, 12.5f, MobileOverlay.C_TITLE_TEXT);
                    t.setText((String) what);
                    t.setPadding(dp(ctx, 8), dp(ctx, 10), 0, dp(ctx, 5));
                    return t;
                }
                case NOTE: {
                    TextView t = old != null ? (TextView) old : label(ctx, 13.5f, MobileOverlay.C_TITLE_TEXT);
                    t.setText((String) what);
                    t.setGravity(Gravity.CENTER);
                    t.setPadding(0, dp(ctx, 16), 0, dp(ctx, 16));
                    return t;
                }
                case TILES: {
                    LinearLayout line = new LinearLayout(ctx);
                    List<?> names = (List<?>) what;
                    for (int k = 0; k < ACROSS; k++) {
                        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, dp(ctx, 70), 1);
                        lp.setMargins(dp(ctx, 3), dp(ctx, 3), dp(ctx, 3), dp(ctx, 3));
                        line.addView(k < names.size() ? tile((String) names.get(k)) : new View(ctx), lp);
                    }
                    return line;
                }
                default: {
                    String name = (String) what;
                    View row = old != null ? old : row(ctx, null, 20, "");
                    ((ImageView) ((ViewGroup) row).getChildAt(0)).setImageBitmap(classPicture(ctx, name));
                    ((TextView) ((ViewGroup) row).getChildAt(1)).setText(name);
                    row.setLayoutParams(new AbsListView.LayoutParams(-1, rowHeight(ctx)));
                    row.setOnClickListener(v -> pick(h.activity, "insert", name));
                    return row;
                }
            }
        }

        private View tile(String name) {
            LinearLayout cell = new LinearLayout(ctx);
            cell.setOrientation(LinearLayout.VERTICAL);
            cell.setGravity(Gravity.CENTER);
            cell.setBackground(pressable(MobileOverlay.C_TITLEBAR, dp(ctx, 8)));
            ImageView icon = new ImageView(ctx);
            icon.setImageBitmap(classPicture(ctx, name));
            cell.addView(icon, new LinearLayout.LayoutParams(dp(ctx, 24), dp(ctx, 24)));
            TextView t = label(ctx, 12, MobileOverlay.C_TEXT);
            t.setText(name);
            t.setGravity(Gravity.CENTER);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
            lp.topMargin = dp(ctx, 6);
            cell.addView(t, lp);
            cell.setOnClickListener(v -> pick(h.activity, "insert", name));
            return cell;
        }
    }

    // ------------------------------------------------------------------------------------------------ Material

    private static final class MaterialMenu extends BaseAdapter implements Menu {
        private static final String[] FILTERS = {"Recents", "Applied", "Custom", "Default"};
        private final Host h;
        private final Context ctx;
        private final GridView grid;
        private final TextView empty;
        private final TextView[] chips = new TextView[FILTERS.length];
        private final List<String[]> all = new ArrayList<>();
        private final List<String[]> shown = new ArrayList<>();
        private JSONObject state;
        private String filter = "Default", query = "";

        MaterialMenu(Host h, JSONObject lists) throws JSONException {
            this.h = h;
            this.ctx = h.activity;
            JSONArray names = lists.getJSONArray("materials");
            for (int i = 0; i < names.length(); i++) all.add(new String[] {names.getString(i), ""});

            LinearLayout panel = h.panel(400, 270);
            LinearLayout top = new LinearLayout(ctx);
            top.addView(search(ctx, "Search materials", q -> {
                query = q;
                fill(true);
            }), new LinearLayout.LayoutParams(0, -1, 1));
            LayoutIcon look = new LayoutIcon(ctx);
            look.setOnClickListener(v -> {
                materialRows = !materialRows;
                look.invalidate();
                columns();
                fill(true);
            });
            LinearLayout.LayoutParams right = new LinearLayout.LayoutParams(dp(ctx, 38), -1);
            right.leftMargin = dp(ctx, 6);
            top.addView(look, right);
            panel.addView(top, new LinearLayout.LayoutParams(-1, dp(ctx, 38)));

            LinearLayout line = new LinearLayout(ctx);
            for (int i = 0; i < FILTERS.length; i++) {
                String name = FILTERS[i];
                TextView chip = label(ctx, 13.5f, MobileOverlay.C_TEXT);
                chip.setText(name);
                chip.setGravity(Gravity.CENTER);
                chip.setOnClickListener(v -> {
                    filter = name;
                    fill(true);
                });
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, dp(ctx, 32), 1);
                if (i > 0) lp.leftMargin = dp(ctx, 6);
                line.addView(chip, lp);
                chips[i] = chip;
            }
            LinearLayout.LayoutParams under = new LinearLayout.LayoutParams(-1, -2);
            under.topMargin = under.bottomMargin = dp(ctx, 6);
            panel.addView(line, under);

            FrameLayout body = new FrameLayout(ctx);
            grid = new GridView(ctx);
            plain(grid);
            grid.setHorizontalSpacing(dp(ctx, 6));
            grid.setVerticalSpacing(dp(ctx, 6));
            grid.setAdapter(this);
            empty = label(ctx, 14, MobileOverlay.C_TITLE_TEXT);
            empty.setGravity(Gravity.CENTER);
            body.addView(grid, new FrameLayout.LayoutParams(-1, -1));
            body.addView(empty, new FrameLayout.LayoutParams(-1, dp(ctx, 90)));
            panel.addView(body, new LinearLayout.LayoutParams(-1, dp(ctx, 390), 1));

            TextView manager = label(ctx, 14, MobileOverlay.C_TEXT);
            manager.setText("Material Manager");
            manager.setGravity(Gravity.CENTER);
            manager.setBackground(pressable(MobileOverlay.C_TITLEBAR, dp(ctx, 7)));
            manager.setOnClickListener(v -> pick(h.activity, "manager", ""));
            LinearLayout.LayoutParams foot = new LinearLayout.LayoutParams(-1, dp(ctx, 36));
            foot.topMargin = dp(ctx, 6);
            panel.addView(manager, foot);
            columns();
            fill(false);
        }

        private void columns() {
            grid.setNumColumns(materialRows ? 1 : 4);
        }

        private void fill(boolean fromTop) {
            for (int i = 0; i < FILTERS.length; i++)
                chips[i].setBackground(FILTERS[i].equals(filter) ? ViewportMenus.fill(ACCENT, dp(ctx, 7))
                        : pressable(MobileOverlay.C_TITLEBAR, dp(ctx, 7)));
            for (int i = 0; i < FILTERS.length; i++)
                chips[i].setTextColor(FILTERS[i].equals(filter) ? Color.WHITE : MobileOverlay.C_TEXT);
            List<String[]> from = "Default".equals(filter) ? all : "Recents".equals(filter) ? recent
                    : pairs(state == null ? null : state.optJSONArray("Applied".equals(filter) ? "applied" : "custom"));
            shown.clear();
            for (String[] m : from)
                if (query.isEmpty() || title(m).toLowerCase(Locale.ROOT).contains(query)
                        || m[0].toLowerCase(Locale.ROOT).contains(query)) shown.add(m);
            empty.setVisibility(shown.isEmpty() ? View.VISIBLE : View.GONE);
            boolean waiting = state == null && ("Applied".equals(filter) || "Custom".equals(filter));
            empty.setText(waiting ? "" : !query.isEmpty() ? "No materials match" : "Recents".equals(filter) ? "Materials you pick show up here"
                    : "Custom".equals(filter) ? "No custom materials in this place" : "No parts in this place yet");
            notifyDataSetChanged();
            if (fromTop) grid.setSelection(0);
        }

        private static List<String[]> pairs(JSONArray from) {
            List<String[]> out = new ArrayList<>();
            for (int i = 0; from != null && i < from.length(); i++) {
                JSONArray pair = from.optJSONArray(i);
                if (pair != null) out.add(new String[] {pair.optString(0), pair.optString(1)});
            }
            return out;
        }

        private static String title(String[] m) {
            return m[1].isEmpty() ? m[0].replaceAll("([a-z])([A-Z])", "$1 $2") : m[1];
        }

        @Override public void state(JSONObject s) {
            state = s;
            fill(false);
        }

        @Override public int getCount() { return shown.size(); }
        @Override public Object getItem(int i) { return shown.get(i); }
        @Override public long getItemId(int i) { return i; }

        @Override public View getView(int i, View old, ViewGroup parent) {
            String[] m = shown.get(i);
            boolean current = state != null && m[0].equals(state.optString("material")) && m[1].equals(state.optString("variant"));
            LinearLayout card = new LinearLayout(ctx);
            card.setOrientation(materialRows ? LinearLayout.HORIZONTAL : LinearLayout.VERTICAL);
            card.setGravity(materialRows ? Gravity.CENTER_VERTICAL : Gravity.CENTER);
            StateListDrawable face = new StateListDrawable();
            for (int k = 0; k < 2; k++) {
                GradientDrawable d = ViewportMenus.fill(k == 0 ? MobileOverlay.C_BUTTON_SELECTED : MobileOverlay.C_TITLEBAR, dp(ctx, 8));
                if (current) d.setStroke(dp(ctx, 2), ACCENT);
                face.addState(k == 0 ? new int[] {android.R.attr.state_pressed} : new int[0], d);
            }
            card.setBackground(face);
            int size = dp(ctx, materialRows ? 30 : 44);
            LinearLayout.LayoutParams ball = new LinearLayout.LayoutParams(size, size);
            if (materialRows) ball.setMargins(dp(ctx, 10), 0, dp(ctx, 12), 0);
            card.addView(new Sphere(ctx, m[0]), ball);
            TextView t = label(ctx, materialRows ? 14.5f : 11.5f, MobileOverlay.C_TEXT);
            t.setText(title(m));
            if (!materialRows) {
                t.setGravity(Gravity.CENTER);
                t.setPadding(dp(ctx, 3), dp(ctx, 5), dp(ctx, 3), 0);
            }
            card.addView(t, materialRows ? new LinearLayout.LayoutParams(0, -2, 1) : new LinearLayout.LayoutParams(-1, -2));
            card.setLayoutParams(new AbsListView.LayoutParams(-1, dp(ctx, materialRows ? 42 : 82)));
            card.setContentDescription(title(m));
            card.setOnClickListener(v -> {
                recent.removeIf(r -> r[0].equals(m[0]) && r[1].equals(m[1]));
                recent.add(0, m);
                if (recent.size() > 18) recent.remove(recent.size() - 1);
                pick(h.activity, "material", m[0] + "|" + m[1]);
            });
            return card;
        }
    }

    /** A material's ball: Studio's own small picture of it (its Material Generator's), smoothed and cut out round at the
     *  screen's resolution. The three it has none for are drawn. */
    private static final class Sphere extends View {
        private final String material;
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);

        Sphere(Context ctx, String material) {
            super(ctx);
            this.material = material;
        }

        @Override protected void onDraw(Canvas canvas) {
            float r = getWidth() / 2f;
            if (r <= 0) return;
            paint.setStyle(Paint.Style.FILL);
            Bitmap b = smooth(getContext(), material);
            if (b != null) {
                BitmapShader shader = new BitmapShader(b, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP);
                float edge = b.getWidth() / 20f;   // (its own jagged edge left outside the circle)
                Matrix m = new Matrix();
                m.setScale(2 * r / (b.getWidth() - 2 * edge), 2 * r / (b.getHeight() - 2 * edge), 0, 0);
                m.preTranslate(-edge, -edge);
                shader.setLocalMatrix(m);
                paint.setShader(shader);
                canvas.drawCircle(r, r, r - 0.5f, paint);
            } else if ("Neon".equals(material)) {
                paint.setShader(new RadialGradient(r, r, r, new int[] {0xffffffff, 0xfff4f8ff, 0x66cfe0ff, 0x00cfe0ff},
                        new float[] {0, 0.68f, 0.76f, 1}, Shader.TileMode.CLAMP));
                canvas.drawCircle(r, r, r, paint);
            } else {
                boolean field = "ForceField".equals(material);
                paint.setShader(new RadialGradient(r, r, r, field ? new int[] {0x103b9dff, 0x303b9dff, 0xff6fc0ff}
                        : new int[] {0x30cfe6f5, 0x50cfe6f5, 0xd0e6f3fb}, new float[] {0, 0.7f, 1}, Shader.TileMode.CLAMP));
                canvas.drawCircle(r, r, r - 0.5f, paint);
                paint.setShader(new RadialGradient(r * 0.65f, r * 0.6f, r * 0.4f, 0xccffffff, 0x00ffffff, Shader.TileMode.CLAMP));
                if (!field) canvas.drawCircle(r, r, r - 0.5f, paint);
            }
            paint.setShader(null);
            if (b == null && !MobileOverlay.darkTheme()) {   // (pale ones: lost on the light card without an edge)
                float line = dp(getContext(), 1);
                paint.setStyle(Paint.Style.STROKE);
                paint.setStrokeWidth(line);
                paint.setColor(0xff8fa3b5);
                canvas.drawCircle(r, r, ("Neon".equals(material) ? r * 0.72f : r) - line, paint);
            }
        }

        private static Bitmap smooth(Context ctx, String material) {
            String key = "ball:" + material;
            if (pictures.containsKey(key)) return pictures.get(key);
            Bitmap b = StudioLook.file(ctx, "StudioContent/textures/MaterialGenerator/Materials/" + material + ".png");
            if (b != null) {   // (doubled twice: each pass rounds the last one's steps off)
                Bitmap once = Bitmap.createScaledBitmap(b, b.getWidth() * 2, b.getHeight() * 2, true);
                b = Bitmap.createScaledBitmap(once, once.getWidth() * 2, once.getHeight() * 2, true);
            }
            pictures.put(key, b);
            return b;
        }
    }

    /** Grid or rows: shows the one a tap changes to. */
    private static final class LayoutIcon extends View {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);

        LayoutIcon(Context ctx) {
            super(ctx);
            setBackground(pressable(MobileOverlay.C_TITLEBAR, dp(ctx, 7)));
            setContentDescription("Grid or list");
        }

        @Override protected void onDraw(Canvas canvas) {
            paint.setColor(MobileOverlay.C_TEXT);
            float u = dp(getContext(), 1), x = getWidth() / 2f - 8 * u, y = getHeight() / 2f - 8 * u;
            for (int i = 0; i < (materialRows ? 2 : 3); i++) {
                if (materialRows) {
                    for (int k = 0; k < 2; k++)
                        canvas.drawRoundRect(x + k * 9 * u, y + i * 9 * u, x + k * 9 * u + 7 * u, y + i * 9 * u + 7 * u, u, u, paint);
                } else {
                    canvas.drawRoundRect(x, y + (2 + i * 5) * u, x + 16 * u, y + (4 + i * 5) * u, u, u, paint);
                }
            }
        }
    }

    // ------------------------------------------------------------------------------------------------ Color

    private static final class ColorMenu implements Menu {
        private final Host h;
        private final Context ctx;
        private final TextView name;
        private final Palette palette;
        private final View palettePage, customPage;
        private final TextView[] tabs = new TextView[2];
        private final Wheel wheel;
        private final Map<String, EditText> fields = new HashMap<>();
        private final float[] hsv = {0, 0, 1};
        private boolean filling, touched;

        ColorMenu(Host h, JSONObject lists) throws JSONException {
            this.h = h;
            this.ctx = h.activity;
            boolean low = h.low();
            LinearLayout panel = h.panel(low ? 520 : 400, 0);
            LinearLayout bar = new LinearLayout(ctx);
            for (int i = 0; i < 2; i++) {
                int page = i;
                tabs[i] = label(ctx, 14.5f, MobileOverlay.C_TEXT);
                tabs[i].setText(i == 0 ? "Palette" : "Custom");
                tabs[i].setGravity(Gravity.CENTER);
                tabs[i].setOnClickListener(v -> page(page));
                bar.addView(tabs[i], new LinearLayout.LayoutParams(0, -1, 1));
            }
            panel.addView(bar, new LinearLayout.LayoutParams(-1, dp(ctx, 32)));

            LinearLayout first = new LinearLayout(ctx);
            first.setOrientation(LinearLayout.VERTICAL);
            name = label(ctx, 14, MobileOverlay.C_TEXT);
            name.setGravity(Gravity.CENTER);
            name.setText("Color");
            first.addView(name, new LinearLayout.LayoutParams(-1, dp(ctx, low ? 22 : 28)));
            palette = new Palette(ctx, lists, this);
            first.addView(palette, new LinearLayout.LayoutParams(-1, -2));
            panel.addView(first, new LinearLayout.LayoutParams(-1, -2));
            palettePage = first;

            ScrollView scroll = new ScrollView(ctx);
            LinearLayout second = new LinearLayout(ctx);
            second.setOrientation(low ? LinearLayout.HORIZONTAL : LinearLayout.VERTICAL);
            second.setPadding(0, dp(ctx, 10), 0, 0);
            wheel = new Wheel(ctx, this);
            LinearLayout.LayoutParams at = new LinearLayout.LayoutParams(dp(ctx, Wheel.WIDE), dp(ctx, Wheel.HIGH));
            at.gravity = Gravity.CENTER_HORIZONTAL;
            second.addView(wheel, at);
            LinearLayout right = new LinearLayout(ctx);
            right.setOrientation(LinearLayout.VERTICAL);
            fieldRow(right, "Hex", "hex");
            fieldRow(right, "RGB", "r255", "g255", "b255");
            fieldRow(right, "Color3", "r1", "g1", "b1");
            fieldRow(right, "HSV", "h", "s", "v");
            TextView apply = label(ctx, 15, Color.WHITE);
            apply.setText("Apply");
            apply.setGravity(Gravity.CENTER);
            apply.setBackground(fill(ACCENT, dp(ctx, 7)));
            apply.setOnClickListener(v -> pick(h.activity, "color", hex(color())));
            LinearLayout.LayoutParams foot = new LinearLayout.LayoutParams(-1, dp(ctx, 36));
            foot.topMargin = dp(ctx, 8);
            right.addView(apply, foot);
            LinearLayout.LayoutParams side = low ? new LinearLayout.LayoutParams(0, -2, 1) : new LinearLayout.LayoutParams(-1, -2);
            if (low) side.leftMargin = dp(ctx, 10);
            else side.topMargin = dp(ctx, 8);
            second.addView(right, side);
            scroll.addView(second);
            panel.addView(scroll, new LinearLayout.LayoutParams(-1, -2));
            customPage = scroll;
            show(null);
            page(0);
        }

        private void page(int which) {
            palettePage.setVisibility(which == 0 ? View.VISIBLE : View.GONE);
            customPage.setVisibility(which == 1 ? View.VISIBLE : View.GONE);
            for (int i = 0; i < 2; i++) {
                tabs[i].setTextColor(i == which ? MobileOverlay.C_TAB_TEXT_SELECTED : MobileOverlay.C_TAB_TEXT);
                tabs[i].setBackground(i == which ? fill(MobileOverlay.C_BUTTON_SELECTED, dp(ctx, 7)) : null);
            }
        }

        private void fieldRow(LinearLayout into, String title, String... keys) {
            LinearLayout line = new LinearLayout(ctx);
            line.setGravity(Gravity.CENTER_VERTICAL);
            TextView t = label(ctx, 13.5f, MobileOverlay.C_TITLE_TEXT);
            t.setText(title);
            line.addView(t, new LinearLayout.LayoutParams(dp(ctx, 54), -2));
            for (String key : keys) {
                EditText f = field(ctx, 14);
                f.setInputType("hex".equals(key) ? InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
                        : InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_FLAG_DECIMAL);
                f.setSelectAllOnFocus(true);
                f.addTextChangedListener(new TextWatcher() {
                    @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) {}
                    @Override public void onTextChanged(CharSequence s, int a, int b, int c) {}
                    @Override public void afterTextChanged(Editable s) {
                        if (!filling) typed(key);
                    }
                });
                f.setOnFocusChangeListener((v, on) -> {
                    if (!on) show(null);   // (what was typed as the colour has it: 300 becomes 255)
                });
                fields.put(key, f);
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, dp(ctx, 32), 1);
                lp.leftMargin = dp(ctx, 4);
                line.addView(f, lp);
            }
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
            lp.bottomMargin = dp(ctx, 5);
            into.addView(line, lp);
        }

        private int color() {
            return Color.HSVToColor(hsv);
        }

        /** The wheel or its bar moved. */
        void moved(float hue, float sat, float value) {
            touched = true;
            hsv[0] = hue;
            hsv[1] = sat;
            hsv[2] = value;
            show(null);
        }

        private float number(String key, float most) {
            float v = Float.parseFloat(fields.get(key).getText().toString().trim());
            return Math.max(0, Math.min(most, v)) / most;
        }

        private void typed(String key) {
            touched = true;
            try {
                if ("hex".equals(key)) {
                    String s = fields.get(key).getText().toString().replaceAll("[^0-9a-fA-F]", "");
                    if (s.length() == 3) s = "" + s.charAt(0) + s.charAt(0) + s.charAt(1) + s.charAt(1) + s.charAt(2) + s.charAt(2);
                    if (s.length() != 6) return;
                    Color.colorToHSV(0xff000000 | Integer.parseInt(s, 16), hsv);
                } else if (key.length() == 1) {
                    float hue = number("h", 360) * 360, sat = number("s", 100), value = number("v", 100);
                    hsv[0] = hue >= 360 ? 0 : hue;
                    hsv[1] = sat;
                    hsv[2] = value;
                } else {
                    boolean bytes = key.endsWith("255");
                    String end = bytes ? "255" : "1";
                    float most = bytes ? 255 : 1;
                    Color.colorToHSV(Color.rgb(Math.round(number("r" + end, most) * 255), Math.round(number("g" + end, most) * 255),
                            Math.round(number("b" + end, most) * 255)), hsv);
                }
            } catch (NumberFormatException e) {
                return;   // (half typed)
            }
            show(key);
        }

        /** The colour in every field but the one being typed in. */
        private void show(String except) {
            int c = color(), r = Color.red(c), g = Color.green(c), b = Color.blue(c);
            filling = true;
            put(except, "hex", "#" + hex(c));
            put(except, "r255", "" + r);
            put(except, "g255", "" + g);
            put(except, "b255", "" + b);
            put(except, "r1", String.format(Locale.ROOT, "%.3f", r / 255f));
            put(except, "g1", String.format(Locale.ROOT, "%.3f", g / 255f));
            put(except, "b1", String.format(Locale.ROOT, "%.3f", b / 255f));
            put(except, "h", "" + Math.round(hsv[0]));
            put(except, "s", "" + Math.round(hsv[1] * 100));
            put(except, "v", "" + Math.round(hsv[2] * 100));
            filling = false;
            wheel.set(hsv);
        }

        private void put(String except, String key, String value) {
            EditText f = fields.get(key);
            if (!key.equals(except) && !value.contentEquals(f.getText())) f.setText(value);
        }

        @Override public void state(JSONObject s) {
            if (s.has("name") && !palette.pressing()) name.setText(s.optString("name"));
            palette.ring(s.optInt("brick", -1));
            if (touched || !s.has("color")) return;
            try {
                Color.colorToHSV(0xff000000 | Integer.parseInt(s.optString("color"), 16), hsv);
                show(null);
            } catch (NumberFormatException e) {
                Log.w(TAG, "colour: " + e);
            }
        }

        private static String hex(int c) {
            return String.format(Locale.ROOT, "%06X", c & 0xffffff);
        }
    }

    /** Studio's BrickColor picker as the plugin lays it out (HEX_MAIN there): the hexagons, the twelve greys in a pill
     *  below, the part's own colour ringed. Sliding shows each one's name; lifting takes it. */
    private static final class Palette extends View {
        private static final float HEX_W = 28, HEX_H = 32, STEP = 16, RING = 16, GAP = 8, PILL = 40;
        private final ColorMenu menu;
        private final List<float[]> at = new ArrayList<>();    // {x, y}, in Studio's units from the top left
        private final List<Integer> colors = new ArrayList<>(), numbers = new ArrayList<>();
        private final List<String> names = new ArrayList<>();
        private final int main;   // how many are in the diamond; the rest are the pill's
        private final float unitsW, unitsH, pillLeft, pillTop;
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path hexagon = new Path();
        private float k = 1, left;
        private int ringed = -1, pressed = -1;

        Palette(Context ctx, JSONObject lists, ColorMenu menu) throws JSONException {
            super(ctx);
            this.menu = menu;
            JSONArray hexes = lists.getJSONArray("hexes"), greys = lists.getJSONArray("greys");
            float minX = Float.MAX_VALUE, minY = Float.MAX_VALUE, maxX = -Float.MAX_VALUE, maxY = -Float.MAX_VALUE;
            for (int i = 0; i < hexes.length(); i++) {
                JSONArray one = hexes.getJSONArray(i);
                float x = (float) one.getDouble(3), y = (float) one.getDouble(4);
                add(one, x, y);
                minX = Math.min(minX, x);
                maxX = Math.max(maxX, x);
                minY = Math.min(minY, y);
                maxY = Math.max(maxY, y);
            }
            main = at.size();
            float half = RING / 2;
            for (float[] p : at) {
                p[0] += HEX_W / 2 + half - minX;
                p[1] += HEX_H / 2 + half - minY;
            }
            unitsW = maxX - minX + HEX_W + RING;
            pillLeft = half + 16;
            pillTop = maxY - minY + HEX_H + RING + GAP;
            unitsH = pillTop + PILL + 4;
            float room = unitsW - 2 * pillLeft - 16, step = room / Math.max(1, greys.length());
            for (int i = 0; i < greys.length(); i++)
                add(greys.getJSONArray(i), pillLeft + 8 + step * (i + 0.5f), pillTop + PILL / 2);
            setContentDescription("Color palette");
        }

        private void add(JSONArray one, float x, float y) throws JSONException {
            numbers.add(one.getInt(0));
            names.add(one.getString(1));
            colors.add(0xff000000 | Integer.parseInt(one.getString(2), 16));
            at.add(new float[] {x, y});
        }

        boolean pressing() {
            return pressed >= 0;
        }

        void ring(int brick) {
            ringed = numbers.indexOf(brick);
            invalidate();
        }

        @Override protected void onMeasure(int widthSpec, int heightSpec) {
            int w = MeasureSpec.getSize(widthSpec);
            k = Math.min(w / unitsW, getResources().getDisplayMetrics().density);
            if (MeasureSpec.getMode(heightSpec) != MeasureSpec.UNSPECIFIED)
                k = Math.min(k, MeasureSpec.getSize(heightSpec) / unitsH);
            left = (w - unitsW * k) / 2;
            setMeasuredDimension(w, (int) Math.floor(unitsH * k));
        }

        private void hexagon(Canvas canvas, float[] p, float grow, int color) {
            float cx = left + p[0] * k, cy = p[1] * k, hw = (HEX_W / 2 - 1.2f + grow) * k, hh = (HEX_H / 2 - 1.2f + grow) * k;
            hexagon.rewind();
            hexagon.moveTo(cx, cy - hh);
            hexagon.lineTo(cx + hw, cy - hh / 2);
            hexagon.lineTo(cx + hw, cy + hh / 2);
            hexagon.lineTo(cx, cy + hh);
            hexagon.lineTo(cx - hw, cy + hh / 2);
            hexagon.lineTo(cx - hw, cy - hh / 2);
            hexagon.close();
            paint.setColor(color);
            canvas.drawPath(hexagon, paint);
        }

        @Override protected void onDraw(Canvas canvas) {
            paint.setStyle(Paint.Style.FILL);
            paint.setPathEffect(null);
            paint.setColor(MobileOverlay.C_BUTTON_SELECTED);
            canvas.drawRoundRect(left + pillLeft * k, pillTop * k, left + (unitsW - pillLeft) * k, (pillTop + PILL) * k,
                    PILL * k / 2, PILL * k / 2, paint);
            paint.setPathEffect(new CornerPathEffect(2.5f * k));
            for (int i = 0; i < at.size(); i++) hexagon(canvas, at.get(i), 0, colors.get(i));
            int marked = pressed >= 0 ? pressed : ringed;
            if (marked >= 0) {   // (over its neighbours, which would hide all but its corners)
                hexagon(canvas, at.get(marked), 4.5f, ACCENT);
                hexagon(canvas, at.get(marked), 1, colors.get(marked));
            }
        }

        private int nearest(float x, float y) {
            x = (x - left) / k;
            y /= k;
            int best = -1;
            float least = STEP * STEP * 1.6f;
            for (int i = 0; i < at.size(); i++) {
                float[] p = at.get(i);
                float d = (x - p[0]) * (x - p[0]) + (y - p[1]) * (y - p[1]);
                if (d < least) {
                    least = d;
                    best = i;
                }
            }
            return best;
        }

        @Override public boolean onTouchEvent(MotionEvent e) {
            switch (e.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                case MotionEvent.ACTION_MOVE:
                    pressed = nearest(e.getX(), e.getY());
                    if (pressed >= 0) menu.name.setText(names.get(pressed));
                    invalidate();
                    return true;
                case MotionEvent.ACTION_UP:
                    int picked = pressed;
                    pressed = -1;
                    invalidate();
                    if (picked >= 0) pick(menu.h.activity, "brick", "" + numbers.get(picked));
                    return true;
                case MotionEvent.ACTION_CANCEL:
                    pressed = -1;
                    invalidate();
                    return true;
                default:
                    return super.onTouchEvent(e);
            }
        }
    }

    /** The custom colour's hue and saturation wheel, its brightness bar and the colour itself. */
    private static final class Wheel extends View {
        static final int WIDE = 262, HIGH = 176;
        private final ColorMenu menu;
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final float u;
        private final float cx, cy, r;
        private final Shader hues;
        private float hue, sat, value = 1;
        private int held;   // 1 the wheel, 2 the bar

        Wheel(Context ctx, ColorMenu menu) {
            super(ctx);
            this.menu = menu;
            u = ctx.getResources().getDisplayMetrics().density;
            cx = 88 * u;
            cy = 88 * u;
            r = 84 * u;
            int[] around = new int[13];   // (anticlockwise from the right, as the plugin's wheel)
            for (int i = 0; i < around.length; i++) around[i] = Color.HSVToColor(new float[] {(360 - i * 30) % 360, 1, 1});
            hues = new ComposeShader(new SweepGradient(cx, cy, around, null),
                    new RadialGradient(cx, cy, r, 0xffffffff, 0x00ffffff, Shader.TileMode.CLAMP), PorterDuff.Mode.SRC_OVER);
            setContentDescription("Color wheel");
        }

        void set(float[] hsv) {
            hue = hsv[0];
            sat = hsv[1];
            value = hsv[2];
            invalidate();
        }

        @Override protected void onDraw(Canvas canvas) {
            paint.setStyle(Paint.Style.FILL);
            paint.setShader(hues);
            canvas.drawCircle(cx, cy, r, paint);
            paint.setShader(null);
            paint.setColor(Math.round((1 - value) * 255) << 24);
            canvas.drawCircle(cx, cy, r, paint);

            float x = cx + (float) Math.cos(Math.toRadians(hue)) * sat * r, y = cy - (float) Math.sin(Math.toRadians(hue)) * sat * r;
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(4 * u);
            paint.setColor(0x80000000);
            canvas.drawCircle(x, y, 7 * u, paint);
            paint.setStrokeWidth(2 * u);
            paint.setColor(Color.WHITE);
            canvas.drawCircle(x, y, 7 * u, paint);

            float top = cy - r, bottom = cy + r, bar = 184 * u;
            paint.setStyle(Paint.Style.FILL);
            paint.setShader(new LinearGradient(0, top, 0, bottom, Color.HSVToColor(new float[] {hue, sat, 1}), Color.BLACK,
                    Shader.TileMode.CLAMP));
            canvas.drawRoundRect(bar, top, bar + 24 * u, bottom, 5 * u, 5 * u, paint);
            paint.setShader(null);
            float mark = top + (1 - value) * (bottom - top);
            paint.setColor(0xff1a1b1e);
            canvas.drawRoundRect(bar - 4 * u, mark - 4 * u, bar + 28 * u, mark + 4 * u, 3 * u, 3 * u, paint);
            paint.setColor(Color.WHITE);
            canvas.drawRoundRect(bar - 3 * u, mark - 2.5f * u, bar + 27 * u, mark + 2.5f * u, 2 * u, 2 * u, paint);

            paint.setColor(Color.HSVToColor(new float[] {hue, sat, value}));
            canvas.drawRoundRect(220 * u, top, 260 * u, bottom, 5 * u, 5 * u, paint);
        }

        @Override public boolean onTouchEvent(MotionEvent e) {
            int action = e.getActionMasked();
            if (action == MotionEvent.ACTION_DOWN) {
                held = e.getX() < 178 * u ? 1 : e.getX() < 214 * u ? 2 : 0;
                if (held == 0) return false;
                getParent().requestDisallowInterceptTouchEvent(true);
            }
            if (held != 0 && (action == MotionEvent.ACTION_DOWN || action == MotionEvent.ACTION_MOVE)) {
                if (held == 1) {
                    float dx = e.getX() - cx, dy = cy - e.getY();
                    double turn = Math.toDegrees(Math.atan2(dy, dx));
                    menu.moved((float) ((turn + 360) % 360), Math.min(1, (float) Math.hypot(dx, dy) / r), value);
                } else {
                    menu.moved(hue, sat, 1 - Math.max(0, Math.min(1, (e.getY() - (cy - r)) / (2 * r))));
                }
            }
            if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) held = 0;
            return true;
        }
    }

    // ------------------------------------------------------------------------------------------------ pieces

    private interface Typed {
        void now(String query);
    }

    private static View search(Context ctx, String hint, Typed typed) {
        EditText f = field(ctx, 14.5f);
        f.setHint(hint);
        f.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        f.setImeOptions(EditorInfo.IME_ACTION_SEARCH | EditorInfo.IME_FLAG_NO_EXTRACT_UI | EditorInfo.IME_FLAG_NO_FULLSCREEN);
        f.setPadding(dp(ctx, 12), 0, dp(ctx, 8), 0);
        f.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) {}
            @Override public void onTextChanged(CharSequence s, int a, int b, int c) {}
            @Override public void afterTextChanged(Editable s) {
                typed.now(s.toString().trim().toLowerCase(Locale.ROOT));
            }
        });
        return f;
    }

    private static EditText field(Context ctx, float size) {
        EditText f = new EditText(ctx);
        f.setSingleLine(true);
        f.setTextSize(size);
        f.setTypeface(MobileOverlay.uiFont(ctx));
        f.setTextColor(MobileOverlay.C_TEXT);
        f.setHintTextColor(MobileOverlay.C_TITLE_TEXT);
        f.setBackground(fill(MobileOverlay.C_BUTTON_SELECTED, dp(ctx, 7)));
        f.setPadding(dp(ctx, 8), 0, dp(ctx, 4), 0);
        f.setGravity(Gravity.CENTER_VERTICAL);
        f.setImeOptions(EditorInfo.IME_ACTION_DONE | EditorInfo.IME_FLAG_NO_EXTRACT_UI | EditorInfo.IME_FLAG_NO_FULLSCREEN);
        return f;
    }

    private static LinearLayout row(Context ctx, Bitmap picture, int iconDp, String name) {
        LinearLayout row = new LinearLayout(ctx);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(ctx, 10), 0, dp(ctx, 10), 0);
        row.setBackground(pressable(0, dp(ctx, 7)));
        ImageView icon = new ImageView(ctx);
        icon.setImageBitmap(picture);
        LinearLayout.LayoutParams at = new LinearLayout.LayoutParams(dp(ctx, iconDp), dp(ctx, iconDp));
        at.rightMargin = dp(ctx, 12);
        row.addView(icon, at);
        TextView t = label(ctx, 15, MobileOverlay.C_TEXT);
        t.setText(name);
        row.addView(t, new LinearLayout.LayoutParams(0, -2, 1));
        return row;
    }

    private static int rowHeight(Context ctx) {
        return dp(ctx, Runtime.isTablet(ctx) ? 38 : 44);
    }

    private static TextView label(Context ctx, float size, int color) {
        TextView t = new TextView(ctx);
        t.setTextSize(size);
        t.setTextColor(color);
        t.setTypeface(MobileOverlay.uiFont(ctx));
        t.setSingleLine(true);
        t.setEllipsize(TextUtils.TruncateAt.END);
        return t;
    }

    private static void plain(AbsListView view) {
        view.setSelector(new android.graphics.drawable.ColorDrawable(0));
        view.setCacheColorHint(0);
        view.setOverScrollMode(View.OVER_SCROLL_NEVER);
        if (view instanceof ListView) ((ListView) view).setDivider(null);
    }

    private static GradientDrawable fill(int color, int radius) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(color);
        d.setCornerRadius(radius);
        return d;
    }

    private static StateListDrawable pressable(int color, int radius) {
        StateListDrawable d = new StateListDrawable();
        d.addState(new int[] {android.R.attr.state_pressed}, fill(MobileOverlay.C_BUTTON_SELECTED, radius));
        d.addState(new int[0], fill(color, radius));
        return d;
    }

    /** A class's own icon as Studio's Explorer has it; a third of them have none: Studio's plain ones for those. */
    private static Bitmap classPicture(Context ctx, String name) {
        Bitmap b = themed(ctx, INSERTABLE + "%s/Standard/" + name, "@3x");
        return b != null ? b : themed(ctx, INSERTABLE + "%s/Standard/" + (name.endsWith("Value") ? "Value" : "Class"), "@3x");
    }

    /** One of Studio's themed pictures ("%s" in PATH: Dark or Light), kept once read. */
    private static Bitmap themed(Context ctx, String path, String density) {
        String key = String.format(path, MobileOverlay.darkTheme() ? "Dark" : "Light") + density + ".png";
        if (!pictures.containsKey(key)) {
            Bitmap b = StudioLook.file(ctx, key);
            pictures.put(key, b != null ? b : StudioLook.file(ctx, String.format(path, "Dark") + density + ".png"));
        }
        return pictures.get(key);
    }

    private static int dp(Context ctx, float v) {
        return Math.round(v * ctx.getResources().getDisplayMetrics().density);
    }
}

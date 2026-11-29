package player.studiodroid.overlay;

import com.termux.x11.MainActivity;

import android.content.Context;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.text.Editable;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Native Android UI for Studio's File > Beta Features tab.
 *
 * Studio's own BetaFeaturesDialog is a desktop 3-column QTableWidget whose checkboxes and Name column clip on phone
 * screens. This overlay sits over the Beta Features tab area, reads the live list of features from studiomenu.dll
 * ("betalist"), renders searchable stacked mobile cards (full-width Name + Switch, wrapped Description below), and
 * commits changes back through Studio's real checkboxes and Save/Cancel buttons ("betasave" / "betacancel").
 */
public final class BetaFeaturesTab {
    private BetaFeaturesTab() {}

    private static final String TAG = "beta-features-tab";
    private static final ExecutorService IO = Executors.newSingleThreadExecutor();

    private static final class Feature {
        final int index;
        final String name;
        final String desc;
        final boolean initialOn;
        boolean on;

        Feature(int index, String name, String desc, boolean on) {
            this.index = index;
            this.name = name;
            this.desc = desc;
            this.initialOn = on;
            this.on = on;
        }
    }

    private static FrameLayout root;
    private static LinearLayout listBox;
    private static TextView countView;
    private static TextView chipAll, chipEnabled;
    private static TextView saveBtn;
    private static Switch autoSwitch;
    private static LinearLayout autoRow;
    private static TextView statusView;
    private static EditText searchInput;

    private static final List<Feature> features = new ArrayList<>();
    private static boolean hasAuto, initialAuto, currentAuto;
    private static boolean loaded, loading, saving;
    private static boolean filterEnabledOnly;
    private static String searchQuery = "";
    private static boolean darkTheme = true;
    private static Runnable onClosed;

    public static boolean shown() {
        return root != null && root.getVisibility() == View.VISIBLE;
    }

    /** Show or hide the native Beta Features tab over the given bounds in chromeRoot. */
    public static void sync(MainActivity activity, FrameLayout frame, boolean show, boolean dark,
                            int left, int top, int width, int height, Runnable closeTab) {
        onClosed = closeTab;
        if (!show || frame == null || width < 100 || height < 100) {
            if (root != null && root.getVisibility() != View.GONE) {
                root.setVisibility(View.GONE);
            }
            return;
        }
        if (root == null || root.getParent() != frame || darkTheme != dark) {
            darkTheme = dark;
            build(activity, frame);
        }
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(width, height, Gravity.TOP | Gravity.START);
        lp.leftMargin = left;
        lp.topMargin = top;
        FrameLayout.LayoutParams old = (FrameLayout.LayoutParams) root.getLayoutParams();
        if (old == null || old.width != lp.width || old.height != lp.height
                || old.leftMargin != lp.leftMargin || old.topMargin != lp.topMargin) {
            root.setLayoutParams(lp);
        }
        if (root.getVisibility() != View.VISIBLE) {
            root.setVisibility(View.VISIBLE);
            root.bringToFront();
        }
        if (!loaded && !loading) {
            load(activity);
        }
    }

    /** Clear cached state when the Beta Features tab is closed or the place resets. */
    public static void reset() {
        loaded = false;
        loading = false;
        saving = false;
        filterEnabledOnly = false;
        searchQuery = "";
        features.clear();
        if (root != null) {
            if (root.getParent() instanceof ViewGroup) ((ViewGroup) root.getParent()).removeView(root);
            root = null;
        }
    }

    private static int dp(Context ctx, float v) {
        return Math.round(v * ctx.getResources().getDisplayMetrics().density);
    }

    private static GradientDrawable roundRect(int color, float radiusPx, int strokeColor, int strokePx) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(color);
        d.setCornerRadius(radiusPx);
        if (strokePx > 0) d.setStroke(strokePx, strokeColor);
        return d;
    }

    private static void build(MainActivity activity, FrameLayout frame) {
        if (root != null && root.getParent() instanceof ViewGroup) {
            ((ViewGroup) root.getParent()).removeView(root);
        }
        int bg = darkTheme ? 0xFF191A1F : 0xFFF5F6F8;
        int cardBg = darkTheme ? 0xFF23252C : 0xFFFFFFFF;
        int inputBg = darkTheme ? 0xFF131418 : 0xFFEAECEF;
        int border = darkTheme ? 0xFF333642 : 0xFFD5D8E0;
        int fg = darkTheme ? 0xFFF2F3F5 : 0xFF1A1C22;
        int fg2 = darkTheme ? 0xFFA4A9B8 : 0xFF5A6070;
        int accent = 0xFF335FFF;

        root = new FrameLayout(activity);
        root.setTag(TAG);
        root.setBackgroundColor(bg);
        root.setClickable(true);
        root.setElevation(dp(activity, 3));

        LinearLayout col = new LinearLayout(activity);
        col.setOrientation(LinearLayout.VERTICAL);
        root.addView(col, new FrameLayout.LayoutParams(-1, -1));

        // Top controls: header + count + search + filter chips
        LinearLayout top = new LinearLayout(activity);
        top.setOrientation(LinearLayout.VERTICAL);
        top.setPadding(dp(activity, 14), dp(activity, 10), dp(activity, 14), dp(activity, 8));
        col.addView(top, new LinearLayout.LayoutParams(-1, -2));

        LinearLayout titleRow = new LinearLayout(activity);
        titleRow.setOrientation(LinearLayout.HORIZONTAL);
        titleRow.setGravity(Gravity.CENTER_VERTICAL);
        top.addView(titleRow, new LinearLayout.LayoutParams(-1, -2));

        TextView title = new TextView(activity);
        title.setText("Beta Features");
        title.setTextColor(fg);
        title.setTextSize(17);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        titleRow.addView(title, new LinearLayout.LayoutParams(0, -2, 1f));

        countView = new TextView(activity);
        countView.setTextColor(fg2);
        countView.setTextSize(12);
        titleRow.addView(countView, new LinearLayout.LayoutParams(-2, -2));

        searchInput = new EditText(activity);
        searchInput.setHint("Search beta features…");
        searchInput.setHintTextColor(fg2);
        searchInput.setTextColor(fg);
        searchInput.setTextSize(14);
        searchInput.setSingleLine(true);
        searchInput.setPadding(dp(activity, 12), dp(activity, 8), dp(activity, 12), dp(activity, 8));
        searchInput.setBackground(roundRect(inputBg, dp(activity, 8), border, dp(activity, 1)));
        searchInput.setText(searchQuery);
        searchInput.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {}
            @Override public void afterTextChanged(Editable s) {
                searchQuery = s != null ? s.toString().trim() : "";
                renderList(activity);
            }
        });
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(-1, -2);
        slp.topMargin = dp(activity, 8);
        top.addView(searchInput, slp);

        // Filter chips + Auto-Enable toggle
        LinearLayout chipRow = new LinearLayout(activity);
        chipRow.setOrientation(LinearLayout.HORIZONTAL);
        chipRow.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams crlp = new LinearLayout.LayoutParams(-1, -2);
        crlp.topMargin = dp(activity, 8);
        top.addView(chipRow, crlp);

        chipAll = makeChip(activity, "All", v -> {
            filterEnabledOnly = false;
            updateChips(activity);
            renderList(activity);
        });
        chipRow.addView(chipAll);

        chipEnabled = makeChip(activity, "Enabled", v -> {
            filterEnabledOnly = true;
            updateChips(activity);
            renderList(activity);
        });
        LinearLayout.LayoutParams celp = new LinearLayout.LayoutParams(-2, -2);
        celp.leftMargin = dp(activity, 8);
        chipRow.addView(chipEnabled, celp);
        updateChips(activity);

        // Auto-Enable Upcoming Features card
        autoRow = new LinearLayout(activity);
        autoRow.setOrientation(LinearLayout.HORIZONTAL);
        autoRow.setGravity(Gravity.CENTER_VERTICAL);
        autoRow.setPadding(dp(activity, 12), dp(activity, 8), dp(activity, 12), dp(activity, 8));
        autoRow.setBackground(roundRect(cardBg, dp(activity, 10), border, dp(activity, 1)));
        autoRow.setVisibility(View.GONE);
        LinearLayout.LayoutParams arlp = new LinearLayout.LayoutParams(-1, -2);
        arlp.topMargin = dp(activity, 8);
        top.addView(autoRow, arlp);

        TextView autoLabel = new TextView(activity);
        autoLabel.setText("Auto-Enable Upcoming Features");
        autoLabel.setTextColor(fg);
        autoLabel.setTextSize(13.5f);
        autoLabel.setTypeface(Typeface.DEFAULT_BOLD);
        autoRow.addView(autoLabel, new LinearLayout.LayoutParams(0, -2, 1f));

        autoSwitch = new Switch(activity);
        autoSwitch.setOnCheckedChangeListener((b, checked) -> {
            currentAuto = checked;
            updateSaveButton(activity);
        });
        autoRow.addView(autoSwitch, new LinearLayout.LayoutParams(-2, -2));

        // Scrollable feature list
        ScrollView scroll = new ScrollView(activity);
        scroll.setFillViewport(true);
        col.addView(scroll, new LinearLayout.LayoutParams(-1, 0, 1f));

        listBox = new LinearLayout(activity);
        listBox.setOrientation(LinearLayout.VERTICAL);
        listBox.setPadding(dp(activity, 14), dp(activity, 4), dp(activity, 14), dp(activity, 12));
        scroll.addView(listBox, new FrameLayout.LayoutParams(-1, -2));

        statusView = new TextView(activity);
        statusView.setText("Loading Beta Features…");
        statusView.setTextColor(fg2);
        statusView.setTextSize(14);
        statusView.setGravity(Gravity.CENTER);
        statusView.setPadding(0, dp(activity, 32), 0, dp(activity, 32));
        listBox.addView(statusView, new LinearLayout.LayoutParams(-1, -2));

        // Sticky footer: Cancel + Save
        View div = new View(activity);
        div.setBackgroundColor(border);
        col.addView(div, new LinearLayout.LayoutParams(-1, dp(activity, 1)));

        LinearLayout footer = new LinearLayout(activity);
        footer.setOrientation(LinearLayout.HORIZONTAL);
        footer.setGravity(Gravity.END | Gravity.CENTER_VERTICAL);
        footer.setPadding(dp(activity, 14), dp(activity, 10), dp(activity, 14), dp(activity, 10));
        footer.setBackgroundColor(cardBg);
        col.addView(footer, new LinearLayout.LayoutParams(-1, -2));

        TextView cancelBtn = new TextView(activity);
        cancelBtn.setText("Cancel");
        cancelBtn.setTextColor(fg);
        cancelBtn.setTextSize(14);
        cancelBtn.setTypeface(Typeface.DEFAULT_BOLD);
        cancelBtn.setPadding(dp(activity, 18), dp(activity, 10), dp(activity, 18), dp(activity, 10));
        cancelBtn.setBackground(roundRect(inputBg, dp(activity, 8), border, dp(activity, 1)));
        cancelBtn.setOnClickListener(v -> cancel(activity));
        footer.addView(cancelBtn, new LinearLayout.LayoutParams(-2, -2));

        saveBtn = new TextView(activity);
        saveBtn.setText("Save");
        saveBtn.setTextColor(Color.WHITE);
        saveBtn.setTextSize(14);
        saveBtn.setTypeface(Typeface.DEFAULT_BOLD);
        saveBtn.setPadding(dp(activity, 20), dp(activity, 10), dp(activity, 20), dp(activity, 10));
        saveBtn.setBackground(roundRect(accent, dp(activity, 8), 0, 0));
        saveBtn.setOnClickListener(v -> save(activity));
        LinearLayout.LayoutParams svlp = new LinearLayout.LayoutParams(-2, -2);
        svlp.leftMargin = dp(activity, 10);
        footer.addView(saveBtn, svlp);

        frame.addView(root, new FrameLayout.LayoutParams(1, 1));
        if (loaded) renderList(activity);
        updateSaveButton(activity);
    }

    private static TextView makeChip(Context ctx, String label, View.OnClickListener onClick) {
        TextView tv = new TextView(ctx);
        tv.setText(label);
        tv.setTextSize(12.5f);
        tv.setTypeface(Typeface.DEFAULT_BOLD);
        tv.setPadding(dp(ctx, 14), dp(ctx, 6), dp(ctx, 14), dp(ctx, 6));
        tv.setOnClickListener(onClick);
        return tv;
    }

    private static void updateChips(Context ctx) {
        if (chipAll == null || chipEnabled == null) return;
        int accent = 0xFF335FFF;
        int offBg = darkTheme ? 0xFF23252C : 0xFFE6E8EE;
        int offFg = darkTheme ? 0xFFC5C9D6 : 0xFF383E4A;
        int border = darkTheme ? 0xFF333642 : 0xFFD0D4DC;
        chipAll.setBackground(roundRect(!filterEnabledOnly ? accent : offBg, dp(ctx, 16), !filterEnabledOnly ? 0 : border, !filterEnabledOnly ? 0 : dp(ctx, 1)));
        chipAll.setTextColor(!filterEnabledOnly ? Color.WHITE : offFg);
        chipEnabled.setBackground(roundRect(filterEnabledOnly ? accent : offBg, dp(ctx, 16), filterEnabledOnly ? 0 : border, filterEnabledOnly ? 0 : dp(ctx, 1)));
        chipEnabled.setTextColor(filterEnabledOnly ? Color.WHITE : offFg);
    }

    private static int pendingChanges() {
        int n = (hasAuto && currentAuto != initialAuto) ? 1 : 0;
        for (Feature f : features) if (f.on != f.initialOn) n++;
        return n;
    }

    private static void updateSaveButton(Context ctx) {
        if (saveBtn == null) return;
        int changes = pendingChanges();
        saveBtn.setText(saving ? "Saving…" : changes > 0 ? "Save (" + changes + ")" : "Save");
        saveBtn.setAlpha(saving ? 0.6f : changes > 0 ? 1f : 0.72f);
        int enabledCount = 0;
        for (Feature f : features) if (f.on) enabledCount++;
        if (countView != null && loaded) {
            countView.setText(enabledCount + " of " + features.size() + " enabled");
        }
    }

    private static void load(MainActivity activity) {
        loading = true;
        IO.execute(() -> {
            JSONObject r = null;
            for (int attempt = 0; attempt < 30; attempt++) {
                r = PluginMenus.ask("betalist");
                if (r != null && r.optBoolean("ok")) break;
                try { Thread.sleep(400); } catch (InterruptedException e) { break; }
            }
            final JSONObject res = r;
            activity.runOnUiThread(() -> {
                loading = false;
                if (res == null || !res.optBoolean("ok")) {
                    // Graceful fallback: hide native overlay so Studio's Qt Beta Features tab remains usable.
                    if (root != null) root.setVisibility(View.GONE);
                    return;
                }
                features.clear();
                JSONArray items = res.optJSONArray("items");
                if (items != null) {
                    for (int i = 0; i < items.length(); i++) {
                        JSONObject o = items.optJSONObject(i);
                        if (o == null) continue;
                        features.add(new Feature(
                                o.optInt("i", i),
                                o.optString("name", ""),
                                o.optString("desc", ""),
                                o.optBoolean("on", false)));
                    }
                }
                hasAuto = res.optBoolean("hasAuto", false);
                initialAuto = currentAuto = res.optBoolean("auto", false);
                loaded = true;
                if (autoRow != null && autoSwitch != null) {
                    autoRow.setVisibility(hasAuto ? View.VISIBLE : View.GONE);
                    autoSwitch.setChecked(currentAuto);
                }
                renderList(activity);
                updateSaveButton(activity);
            });
        });
    }

    private static void renderList(MainActivity activity) {
        if (listBox == null) return;
        listBox.removeAllViews();
        if (!loaded) {
            if (statusView != null) listBox.addView(statusView);
            return;
        }
        String q = searchQuery.toLowerCase(Locale.ROOT);
        int cardBg = darkTheme ? 0xFF23252C : 0xFFFFFFFF;
        int border = darkTheme ? 0xFF333642 : 0xFFD5D8E0;
        int fg = darkTheme ? 0xFFF2F3F5 : 0xFF1A1C22;
        int fg2 = darkTheme ? 0xFFA4A9B8 : 0xFF5A6070;

        int shownCount = 0;
        for (Feature f : features) {
            if (filterEnabledOnly && !f.on) continue;
            if (!q.isEmpty()
                    && !f.name.toLowerCase(Locale.ROOT).contains(q)
                    && !f.desc.toLowerCase(Locale.ROOT).contains(q)) {
                continue;
            }
            shownCount++;
            LinearLayout card = new LinearLayout(activity);
            card.setOrientation(LinearLayout.VERTICAL);
            card.setPadding(dp(activity, 12), dp(activity, 10), dp(activity, 12), dp(activity, 10));
            card.setBackground(roundRect(cardBg, dp(activity, 10), border, dp(activity, 1)));
            LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(-1, -2);
            clp.bottomMargin = dp(activity, 8);

            LinearLayout header = new LinearLayout(activity);
            header.setOrientation(LinearLayout.HORIZONTAL);
            header.setGravity(Gravity.CENTER_VERTICAL);
            card.addView(header, new LinearLayout.LayoutParams(-1, -2));

            TextView name = new TextView(activity);
            name.setText(f.name);
            name.setTextColor(fg);
            name.setTextSize(14.5f);
            name.setTypeface(Typeface.DEFAULT_BOLD);
            header.addView(name, new LinearLayout.LayoutParams(0, -2, 1f));

            Switch sw = new Switch(activity);
            sw.setChecked(f.on);
            sw.setOnCheckedChangeListener((b, checked) -> {
                f.on = checked;
                updateSaveButton(activity);
            });
            LinearLayout.LayoutParams swlp = new LinearLayout.LayoutParams(-2, -2);
            swlp.leftMargin = dp(activity, 10);
            header.addView(sw, swlp);

            if (!f.desc.isEmpty()) {
                TextView desc = new TextView(activity);
                desc.setText(f.desc);
                desc.setTextColor(fg2);
                desc.setTextSize(12.5f);
                LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(-1, -2);
                dlp.topMargin = dp(activity, 4);
                card.addView(desc, dlp);
            }

            card.setOnClickListener(v -> sw.toggle());
            listBox.addView(card, clp);
        }

        if (shownCount == 0) {
            TextView empty = new TextView(activity);
            empty.setText(filterEnabledOnly ? "No enabled beta features match." : "No beta features match.");
            empty.setTextColor(fg2);
            empty.setTextSize(14);
            empty.setGravity(Gravity.CENTER);
            empty.setPadding(0, dp(activity, 28), 0, dp(activity, 28));
            listBox.addView(empty, new LinearLayout.LayoutParams(-1, -2));
        }
    }

    private static void save(MainActivity activity) {
        if (saving) return;
        saving = true;
        updateSaveButton(activity);
        StringBuilder csv = new StringBuilder();
        for (Feature f : features) {
            if (f.on != f.initialOn) {
                if (csv.length() > 0) csv.append(',');
                csv.append(f.index);
            }
        }
        int autoToggle = (hasAuto && currentAuto != initialAuto) ? 1 : 0;
        String cmd = "betasave " + autoToggle + (csv.length() > 0 ? " " + csv : "");
        IO.execute(() -> {
            JSONObject r = PluginMenus.ask(cmd);
            boolean ok = r != null && r.optBoolean("ok");
            activity.runOnUiThread(() -> {
                saving = false;
                if (!ok) {
                    Toast.makeText(activity, "Could not save Beta Features.", Toast.LENGTH_SHORT).show();
                    updateSaveButton(activity);
                    return;
                }
                Runnable cb = onClosed;
                reset();
                if (cb != null) cb.run();
            });
        });
    }

    private static void cancel(MainActivity activity) {
        IO.execute(() -> PluginMenus.ask("betacancel"));
        Runnable cb = onClosed;
        reset();
        if (cb != null) cb.run();
    }
}

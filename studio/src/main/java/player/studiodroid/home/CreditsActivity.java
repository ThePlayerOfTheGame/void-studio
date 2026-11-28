package player.studiodroid.home;

import player.studiodroid.BuildConfig;
import player.studiodroid.R;
import player.studiodroid.ui.StudioTheme;

import android.animation.LayoutTransition;
import android.animation.ValueAnimator;
import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.net.Uri;
import android.os.Bundle;
import android.view.Gravity;
import android.view.View;
import android.view.animation.DecelerateInterpolator;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashSet;
import java.util.Set;

/**
 * Credits: everything Void Studio is built from or works with, read from third_party/credits.json (the same
 * file tools/credits.py turns into CREDITS.md), with the licence texts from third_party/licenses/. Both are
 * packed into the app's assets by the build (studio/build.gradle, copyCreditsAssets): the licences of what
 * the app ships must travel with it.
 *
 * A card per project, grouped as the file groups them; a tap opens it to what its licence asks of us, how
 * Void Studio does that, its website and its licence texts, which open on a page of their own.
 */
public class CreditsActivity extends Activity {
    private static final int GREEN = 0xff478061;
    private int BG, CARD, CARD_EDGE, LIGHT, TEXT, DIM, FAINT;
    private boolean builtDark;

    private FrameLayout root;
    private ScrollView page;
    private View licensePage;
    private int cardIndex;
    /** The hero's breathing glow: infinite, so it runs only while the page is visible. */
    private ValueAnimator breath;

    private void applyTheme() {
        builtDark = StudioTheme.dark(this);
        BG = StudioTheme.pick(this, 0xff0b110e, 0xffedf2ee);
        CARD = StudioTheme.pick(this, 0xff141c17, 0xffffffff);
        CARD_EDGE = StudioTheme.pick(this, 0xff213028, 0xffd3ddd5);
        LIGHT = StudioTheme.pick(this, 0xffabc2ab, 0xff2f5c43);
        TEXT = StudioTheme.pick(this, 0xffe8efe9, 0xff15201a);
        DIM = StudioTheme.pick(this, 0xff879a8d, 0xff56675d);
        FAINT = StudioTheme.pick(this, 0xff5d6f64, 0xff8a988f);
    }

    /** Each way a project reaches the phone gets its own colour: {dark accent, light accent}. */
    private int accent(String how) {
        switch (how) {
            case "compiled": return StudioTheme.pick(this, 0xff6fae88, 0xff2f7a52);
            case "bundled": return StudioTheme.pick(this, 0xff5fb3b0, 0xff1f7a77);
            case "device": return StudioTheme.pick(this, 0xffd9a95b, 0xff9a6a1c);
            default: return StudioTheme.pick(this, 0xffa79fd6, 0xff5f56a0);
        }
    }

    private static String howLabel(String how) {
        switch (how) {
            case "compiled": return "Built in";
            case "bundled": return "Shipped";
            case "device": return "On your phone";
            default: return "Ideas & tools";
        }
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        applyTheme();
        StudioTheme.systemBars(this, BG);

        JSONArray groups;
        try {
            groups = new JSONObject(asset("third_party/credits.json")).getJSONArray("groups");
        } catch (Exception e) {
            groups = new JSONArray();
        }

        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(20), dp(16), dp(20), dp(32));
        box.setClipChildren(false);
        box.setClipToPadding(false);

        box.addView(backRow(), new LinearLayout.LayoutParams(-1, -2));
        box.addView(hero(groups), new LinearLayout.LayoutParams(-1, -2));

        for (int g = 0; g < groups.length(); g++) {
            JSONObject group = groups.optJSONObject(g);
            if (group == null) continue;
            JSONArray items = group.optJSONArray("items");
            if (items == null || items.length() == 0) continue;
            String how = items.optJSONObject(0) != null ? items.optJSONObject(0).optString("how") : "";
            box.addView(sectionHeader(group.optString("title"), items.length(), accent(how)));
            for (int i = 0; i < items.length(); i++) {
                JSONObject item = items.optJSONObject(i);
                if (item != null) box.addView(card(item), cardParams());
            }
        }
        box.addView(footer());

        page = new ScrollView(this);
        page.setBackgroundColor(BG);
        page.setFillViewport(true);
        page.addView(box, new FrameLayout.LayoutParams(-1, -2));

        root = new FrameLayout(this);
        root.setBackgroundColor(BG);
        root.addView(page, new FrameLayout.LayoutParams(-1, -1));
        setContentView(root);
    }

    // ------------------------------------------------------------------ header

    private View backRow() {
        TextView back = text("‹  Back", 15, DIM, true);
        back.setPadding(dp(4), dp(10), dp(12), dp(10));
        back.setBackground(ripple(0, dp(12)));
        back.setOnClickListener(v -> onBackPressed());
        LinearLayout row = new LinearLayout(this);
        row.addView(back);
        return row;
    }

    /** The mark on a soft green glow that breathes, the title, and what the list adds up to. */
    private View hero(JSONArray groups) {
        int projects = 0;
        Set<String> licences = new LinkedHashSet<>();
        for (int g = 0; g < groups.length(); g++) {
            JSONArray items = groups.optJSONObject(g) == null ? null : groups.optJSONObject(g).optJSONArray("items");
            if (items == null) continue;
            projects += items.length();
            for (int i = 0; i < items.length(); i++) {
                JSONArray files = items.optJSONObject(i) == null ? null : items.optJSONObject(i).optJSONArray("licenses");
                for (int f = 0; files != null && f < files.length(); f++) licences.add(files.optString(f));
            }
        }

        LinearLayout hero = new LinearLayout(this);
        hero.setOrientation(LinearLayout.VERTICAL);
        hero.setGravity(Gravity.CENTER_HORIZONTAL);
        hero.setPadding(0, dp(4), 0, dp(8));

        FrameLayout art = new FrameLayout(this);
        View glow = new View(this);
        GradientDrawable halo = new GradientDrawable();
        halo.setGradientType(GradientDrawable.RADIAL_GRADIENT);
        halo.setColors(new int[] {(GREEN & 0x00ffffff) | (StudioTheme.dark(this) ? 0x66000000 : 0x44000000),
                (GREEN & 0x00ffffff)});
        halo.setGradientRadius(dp(100));   // gone well inside the view's edges, even swollen by breathe()
        glow.setBackground(halo);
        art.setClipChildren(false);
        art.addView(glow, new FrameLayout.LayoutParams(dp(240), dp(240), Gravity.CENTER));
        ImageView mark = new ImageView(this);
        mark.setImageResource(R.drawable.void_studio_foreground);
        art.addView(mark, new FrameLayout.LayoutParams(dp(260), dp(260), Gravity.CENTER));
        hero.setClipChildren(false);
        LinearLayout.LayoutParams artLp = new LinearLayout.LayoutParams(dp(240), dp(200));
        artLp.gravity = Gravity.CENTER_HORIZONTAL;
        hero.addView(art, artLp);
        breathe(glow, mark);

        TextView title = text("Credits", 40, TEXT, true);
        title.setLetterSpacing(-0.02f);
        title.setGravity(Gravity.CENTER);
        hero.addView(title);
        TextView sub = text("Built on the work of these projects.\nThank you to everyone who made them.",
                15, DIM, false);
        sub.setGravity(Gravity.CENTER);
        sub.setLineSpacing(0, 1.2f);
        sub.setPadding(dp(8), dp(6), dp(8), 0);
        hero.addView(sub);

        LinearLayout stats = new LinearLayout(this);
        stats.setPadding(0, dp(22), 0, 0);
        stats.addView(stat(String.valueOf(projects), "projects", accent("compiled")), statParams(0));
        stats.addView(stat(String.valueOf(licences.size()), "licence texts", accent("bundled")), statParams(1));
        stats.addView(stat("GPL-3.0", "Void Studio", accent("tooling")), statParams(2));
        hero.addView(stats, new LinearLayout.LayoutParams(-1, -2));
        return hero;
    }

    /** The glow swells and fades slowly and the mark floats with it: alive, without asking for attention. */
    private void breathe(View glow, View mark) {
        if (breath != null) breath.cancel();
        ValueAnimator a = breath = ValueAnimator.ofFloat(0f, 1f);
        a.setDuration(3600);
        a.setRepeatMode(ValueAnimator.REVERSE);
        a.setRepeatCount(ValueAnimator.INFINITE);
        a.setInterpolator(new android.view.animation.AccelerateDecelerateInterpolator());
        a.addUpdateListener(an -> {
            float f = (float) an.getAnimatedValue();
            glow.setScaleX(0.9f + 0.15f * f);
            glow.setScaleY(0.9f + 0.15f * f);
            glow.setAlpha(0.65f + 0.35f * f);
            mark.setTranslationY(-dp(5) * f);
        });
        a.start();
    }

    @Override
    protected void onStart() {
        super.onStart();
        if (breath != null && !breath.isStarted()) breath.start();
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (builtDark != StudioTheme.dark(this))
            recreate();
    }

    @Override
    protected void onStop() {
        // An infinite animator keeps its Choreographer callback (and this activity) alive forever.
        if (breath != null) breath.cancel();
        super.onStop();
    }

    @Override
    protected void onDestroy() {
        if (breath != null) {
            breath.removeAllUpdateListeners();
            breath.cancel();
            breath = null;
        }
        super.onDestroy();
    }

    private View stat(String value, String label, int color) {
        LinearLayout s = new LinearLayout(this);
        s.setOrientation(LinearLayout.VERTICAL);
        s.setGravity(Gravity.CENTER);
        s.setPadding(dp(6), dp(14), dp(6), dp(14));
        s.setBackground(rounded(CARD, dp(18), CARD_EDGE));
        TextView v = text(value, 22, color, true);
        v.setGravity(Gravity.CENTER);
        v.setSingleLine(true);
        s.addView(v);
        TextView l = text(label, 12, DIM, false);
        l.setGravity(Gravity.CENTER);
        l.setSingleLine(true);
        s.addView(l);
        return s;
    }

    private LinearLayout.LayoutParams statParams(int i) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, -2, 1);
        lp.leftMargin = i == 0 ? 0 : dp(5);
        lp.rightMargin = i == 2 ? 0 : dp(5);
        return lp;
    }

    // ------------------------------------------------------------------ list

    private View sectionHeader(String title, int count, int color) {
        LinearLayout row = new LinearLayout(this);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(4), dp(30), dp(4), dp(10));
        View dot = new View(this);
        dot.setBackground(rounded(color, dp(4), 0));
        LinearLayout.LayoutParams dotLp = new LinearLayout.LayoutParams(dp(8), dp(8));
        dotLp.rightMargin = dp(10);
        row.addView(dot, dotLp);
        TextView t = text(title.toUpperCase(java.util.Locale.ROOT), 12, color, true);
        t.setLetterSpacing(0.12f);
        row.addView(t, new LinearLayout.LayoutParams(0, -2, 1));
        TextView n = text(String.valueOf(count), 12, FAINT, true);
        row.addView(n);
        return row;
    }

    private LinearLayout.LayoutParams cardParams() {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
        lp.bottomMargin = dp(10);
        return lp;
    }

    /** One project: name, licence pill and what it does; a tap opens the rest. */
    private View card(JSONObject item) {
        String how = item.optString("how");
        int color = accent(how);

        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(dp(18), dp(16), dp(16), dp(16));
        GradientDrawable face = rounded(CARD, dp(20), CARD_EDGE);
        card.setBackground(new RippleDrawable(ColorStateList.valueOf((color & 0x00ffffff) | 0x26000000), face, null));
        LayoutTransition lt = new LayoutTransition();
        lt.enableTransitionType(LayoutTransition.CHANGING);
        lt.setDuration(220);
        card.setLayoutTransition(lt);

        LinearLayout top = new LinearLayout(this);
        top.setGravity(Gravity.CENTER_VERTICAL);
        TextView name = text(item.optString("name"), 17, TEXT, true);
        top.addView(name, new LinearLayout.LayoutParams(0, -2, 1));
        TextView chevron = text("⌄", 18, FAINT, false);
        chevron.setPadding(dp(10), 0, 0, dp(6));
        top.addView(chevron);
        card.addView(top);

        LinearLayout pills = new LinearLayout(this);
        pills.setPadding(0, dp(8), 0, 0);
        pills.addView(pill(shortLicense(item.optString("license")), color, true));
        View gap = new View(this);
        pills.addView(gap, new LinearLayout.LayoutParams(dp(6), 1));
        pills.addView(pill(howLabel(how), DIM, false));
        card.addView(pills);

        TextView use = text(item.optString("use"), 14, DIM, false);
        use.setLineSpacing(0, 1.18f);
        use.setPadding(0, dp(10), 0, 0);
        card.addView(use);

        LinearLayout more = new LinearLayout(this);
        more.setOrientation(LinearLayout.VERTICAL);
        more.setVisibility(View.GONE);
        fillMore(more, item, color);
        card.addView(more);

        card.setOnClickListener(v -> {
            boolean open = more.getVisibility() != View.VISIBLE;
            more.setVisibility(open ? View.VISIBLE : View.GONE);
            chevron.animate().rotation(open ? 180 : 0).setDuration(220).start();
        });

        // In they come, one after another (only the first screenful waits its turn).
        card.setAlpha(0f);
        card.setTranslationY(dp(18));
        card.animate().alpha(1f).translationY(0).setStartDelay(Math.min(cardIndex++, 10) * 45L + 120)
                .setDuration(380).setInterpolator(new DecelerateInterpolator(1.6f)).start();
        return card;
    }

    /** The opened part: the licence in full, what it asks, how Void Studio does it, links and texts. */
    private void fillMore(LinearLayout more, JSONObject item, int color) {
        View rule = new View(this);
        rule.setBackgroundColor(CARD_EDGE);
        LinearLayout.LayoutParams ruleLp = new LinearLayout.LayoutParams(-1, dp(1));
        ruleLp.topMargin = dp(14);
        ruleLp.bottomMargin = dp(4);
        more.addView(rule, ruleLp);

        detail(more, "Licence", item.optString("license"));
        detail(more, "What it asks", item.optString("requires"));
        detail(more, "How Void Studio does it", item.optString("complies"));

        LinearLayout buttons = new LinearLayout(this);
        buttons.setOrientation(LinearLayout.VERTICAL);
        buttons.setPadding(0, dp(12), 0, 0);
        String url = item.optString("url");
        if (!url.isEmpty())
            buttons.addView(button("Visit website  ↗", color, v -> open(url)), buttonParams(buttons));
        JSONArray files = item.optJSONArray("licenses");
        for (int f = 0; files != null && f < files.length(); f++) {
            String file = files.optString(f);
            buttons.addView(button("Read " + licenseTitle(file) + "  ›", color,
                    v -> showLicense(item.optString("name"), file)), buttonParams(buttons));
        }
        if (buttons.getChildCount() > 0) more.addView(buttons);
    }

    private void detail(LinearLayout parent, String label, String value) {
        if (value == null || value.isEmpty()) return;
        TextView l = text(label.toUpperCase(java.util.Locale.ROOT), 11, FAINT, true);
        l.setLetterSpacing(0.1f);
        l.setPadding(0, dp(12), 0, dp(3));
        parent.addView(l);
        TextView v = text(value, 14, TEXT, false);
        v.setLineSpacing(0, 1.18f);
        parent.addView(v);
    }

    private TextView pill(String label, int color, boolean filled) {
        TextView p = text(label, 12, color, true);
        p.setSingleLine(true);
        p.setPadding(dp(10), dp(4), dp(10), dp(4));
        GradientDrawable d = new GradientDrawable();
        d.setCornerRadius(dp(10));
        if (filled) d.setColor((color & 0x00ffffff) | 0x24000000);
        else d.setStroke(dp(1), (color & 0x00ffffff) | 0x55000000);
        p.setBackground(d);
        return p;
    }

    private TextView button(String label, int color, View.OnClickListener l) {
        TextView b = text(label, 15, color, true);
        b.setGravity(Gravity.CENTER_VERTICAL);
        b.setPadding(dp(14), 0, dp(14), 0);
        b.setBackground(ripple((color & 0x00ffffff) | 0x1c000000, dp(14)));
        b.setOnClickListener(l);
        return b;
    }

    private LinearLayout.LayoutParams buttonParams(LinearLayout parent) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, dp(46));
        lp.topMargin = parent.getChildCount() == 0 ? 0 : dp(8);
        return lp;
    }

    private View footer() {
        LinearLayout f = new LinearLayout(this);
        f.setOrientation(LinearLayout.VERTICAL);
        f.setGravity(Gravity.CENTER_HORIZONTAL);
        f.setPadding(dp(12), dp(36), dp(12), dp(8));
        TextView free = text("Void Studio is free software under the GPL-3.0.\nIts complete source is public, history and all.",
                13, DIM, false);
        free.setGravity(Gravity.CENTER);
        free.setLineSpacing(0, 1.2f);
        f.addView(free);
        TextView roblox = text("Roblox and Roblox Studio are trademarks of Roblox Corporation. Void Studio is not "
                + "affiliated with or endorsed by Roblox; Studio is downloaded from Roblox's own servers.",
                12, FAINT, false);
        roblox.setGravity(Gravity.CENTER);
        roblox.setLineSpacing(0, 1.2f);
        roblox.setPadding(0, dp(14), 0, 0);
        f.addView(roblox);
        TextView version = text("Void Studio " + BuildConfig.VERSION_NAME, 12, FAINT, true);
        version.setGravity(Gravity.CENTER);
        version.setPadding(0, dp(18), 0, 0);
        f.addView(version);
        return f;
    }

    // ------------------------------------------------------------------ licence page

    /** A licence text on a page of its own, sliding in over the list; Back slides it away. */
    private void showLicense(String project, String file) {
        if (licensePage != null) return;
        String body;
        try {
            body = asset("third_party/licenses/" + file);
        } catch (IOException e) {
            body = "This licence text could not be read (" + file + ").";
        }

        LinearLayout sheet = new LinearLayout(this);
        sheet.setOrientation(LinearLayout.VERTICAL);
        sheet.setBackgroundColor(BG);
        sheet.setClickable(true);   // touches stay on this page

        LinearLayout head = new LinearLayout(this);
        head.setOrientation(LinearLayout.VERTICAL);
        head.setPadding(dp(20), dp(16), dp(20), dp(14));
        TextView back = text("‹  Credits", 15, DIM, true);
        back.setPadding(dp(4), dp(10), dp(12), dp(10));
        back.setBackground(ripple(0, dp(12)));
        back.setOnClickListener(v -> hideLicense());
        LinearLayout backRow = new LinearLayout(this);
        backRow.addView(back);
        head.addView(backRow);
        TextView title = text(licenseTitle(file), 26, TEXT, true);
        title.setPadding(dp(4), dp(8), 0, 0);
        head.addView(title);
        TextView of = text(project, 14, DIM, false);
        of.setPadding(dp(4), dp(2), 0, 0);
        head.addView(of);
        sheet.addView(head);

        TextView text = text(reflow(body), 13, TEXT, false);
        text.setTextIsSelectable(true);
        text.setLineSpacing(0, 1.25f);
        text.setPadding(dp(18), dp(16), dp(18), dp(16));
        LinearLayout paper = new LinearLayout(this);
        paper.setPadding(dp(16), 0, dp(16), dp(24));
        text.setBackground(rounded(CARD, dp(18), CARD_EDGE));
        paper.addView(text, new LinearLayout.LayoutParams(-1, -2));
        ScrollView scroll = new ScrollView(this);
        scroll.addView(paper);
        sheet.addView(scroll, new LinearLayout.LayoutParams(-1, 0, 1));

        licensePage = sheet;
        root.addView(sheet, new FrameLayout.LayoutParams(-1, -1));
        sheet.setTranslationX(getResources().getDisplayMetrics().widthPixels);
        sheet.animate().translationX(0).setDuration(280).setInterpolator(new DecelerateInterpolator(1.8f)).start();
        page.animate().translationX(-dp(60)).alpha(0.6f).setDuration(280).start();
    }

    private void hideLicense() {
        View sheet = licensePage;
        if (sheet == null) return;
        licensePage = null;
        sheet.animate().translationX(getResources().getDisplayMetrics().widthPixels).setDuration(240)
                .withEndAction(() -> root.removeView(sheet)).start();
        page.animate().translationX(0).alpha(1f).setDuration(240).start();
    }

    @Override
    public void onBackPressed() {
        if (licensePage != null) hideLicense();
        else super.onBackPressed();
    }

    // ------------------------------------------------------------------ helpers

    private static final java.util.regex.Pattern LIST_ITEM =
            java.util.regex.Pattern.compile("^\\s*([-*•]|\\(?([0-9]{1,3}|[a-zA-Z])[.)])\\s+.*");

    /**
     * Licence files are wrapped at 80 columns for a terminal; on a phone each of those lines broke again.
     * Paragraphs (runs of lines between blank lines) are joined into one line each, so the screen wraps them;
     * a list item or a short centred title line keeps its own line.
     */
    static String reflow(String body) {
        StringBuilder out = new StringBuilder();
        for (String para : body.replace("\r\n", "\n").split("\n\\s*\n")) {
            StringBuilder p = new StringBuilder();
            for (String line : para.split("\n")) {
                String t = line.trim();
                if (t.isEmpty()) continue;
                boolean own = LIST_ITEM.matcher(line).matches()
                        || (line.length() - line.replaceAll("^\\s+", "").length() > 12);   // centred title
                if (p.length() > 0) p.append(own ? "\n" : " ");
                p.append(t.replaceAll("\\s{2,}", " "));
            }
            if (p.length() == 0) continue;
            if (out.length() > 0) out.append("\n\n");
            out.append(p);
        }
        return out.toString();
    }

    /** The licence's name without its fine print ("MIT, with bundled ..." is "MIT"). */
    static String shortLicense(String license) {
        int end = license.length();
        for (String cut : new String[] {" (", ";", ",", " plus", " and", " WITH"}) {
            int i = license.indexOf(cut);
            if (i > 0 && i < end) end = i;
        }
        return license.substring(0, end).trim();
    }

    /** "gpl-3.0.txt" is "GPL-3.0", "xz-java.txt" is "XZ for Java licence" and so on: a readable title. */
    static String licenseTitle(String file) {
        String base = file.replaceAll("\\.txt$", "");
        switch (base) {
            case "gpl-2.0": return "GPL-2.0";
            case "gpl-3.0": return "GPL-3.0";
            case "lgpl-3.0": return "LGPL-3.0";
            case "apache-2.0": return "Apache-2.0";
            default:
                StringBuilder b = new StringBuilder();
                for (String w : base.split("-")) {
                    if (w.isEmpty()) continue;
                    if (b.length() > 0) b.append(' ');
                    b.append(Character.toUpperCase(w.charAt(0))).append(w.substring(1));
                }
                return b + " licence";
        }
    }

    private void open(String url) {
        try {
            startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url)));
        } catch (ActivityNotFoundException ignored) {
            // No browser: nothing to do.
        }
    }

    private String asset(String path) throws IOException {
        try (InputStream in = getAssets().open(path)) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[16384];
            for (int n; (n = in.read(buf)) > 0; ) out.write(buf, 0, n);
            return out.toString(StandardCharsets.UTF_8.name());
        }
    }

    private int dp(float v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    private TextView text(String s, float size, int color, boolean bold) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(size);
        t.setTextColor(color);
        if (bold) t.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        return t;
    }

    private static GradientDrawable rounded(int color, int radius, int edge) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(color);
        d.setCornerRadius(radius);
        if (edge != 0) d.setStroke(2, edge);
        return d;
    }

    private RippleDrawable ripple(int fill, int radius) {
        GradientDrawable shape = new GradientDrawable();
        shape.setColor(fill);
        shape.setCornerRadius(radius);
        GradientDrawable mask = new GradientDrawable();
        mask.setColor(Color.WHITE);
        mask.setCornerRadius(radius);
        return new RippleDrawable(ColorStateList.valueOf((LIGHT & 0x00ffffff) | 0x30000000), shape, mask);
    }
}

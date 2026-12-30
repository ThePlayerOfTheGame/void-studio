package player.studiodroid.ui;

import android.content.Context;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.StateListDrawable;
import android.view.Gravity;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.PopupWindow;
import android.widget.ScrollView;
import android.widget.TextView;

import java.util.function.IntConsumer;

/**
 * The File menu as the touch layout draws it inside Studio (StudioDroidTouch.luau, fileItem / fileSeparator /
 * themeRow), for the app's own screens and, while a place is open, in place of that menu (MobileOverlay): one
 * flat panel with inset rows, Studio's shortcuts on the right, section captions, inset separators and the Theme
 * row's Auto / Light / Dark switch. Rows are sized for a finger.
 */
public final class StudioMenu {
    /** Row height, the panel's inner padding and its corner radius, in dp (the plugin's FILE_ROW etc.). */
    static final int ROW = 44, PAD = 6, RADIUS = 12, WIDTH = 280;

    /** The menu's colours: panel, its edge, text, shortcuts, a pressed row, the theme switch's track and pick. */
    public static final class Colors {
        public int panel, edge, text, dim, press, track, picked;
    }

    private final Context ctx;
    private final Colors c;
    private final float density;
    private final boolean tablet;
    private final int rowDp, widthDp, sepDp;
    private final float textSp, shortcutSp;
    private final LinearLayout rows;
    private PopupWindow window;

    public StudioMenu(Context ctx, Colors colors) {
        this.ctx = ctx;
        this.c = colors;
        this.density = ctx.getResources().getDisplayMetrics().density;
        this.tablet = player.studiodroid.runtime.Runtime.isTablet(ctx);
        this.rowDp = tablet ? 34 : ROW;
        this.widthDp = tablet ? 240 : WIDTH;
        this.sepDp = tablet ? 9 : 13;
        this.textSp = tablet ? 13.5f : 15f;
        this.shortcutSp = tablet ? 12f : 13f;
        rows = new LinearLayout(ctx);
        rows.setOrientation(LinearLayout.VERTICAL);
        rows.setPadding(dp(PAD), dp(PAD), dp(PAD), dp(PAD));
    }

    /** A row: LABEL, Studio's SHORTCUT for it on the right (or null), and what a tap does (the menu closes first). */
    public StudioMenu item(String label, String shortcut, Runnable action) {
        LinearLayout row = new LinearLayout(ctx);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(12), 0, dp(12), 0);
        row.setBackground(pressable());
        row.setClickable(true);
        row.addView(text(label, textSp, c.text), new LinearLayout.LayoutParams(0, -2, 1));
        if (shortcut != null) row.addView(text(shortcut, shortcutSp, c.dim));
        row.setOnClickListener(v -> {
            dismiss();
            action.run();
        });
        rows.addView(row, new LinearLayout.LayoutParams(-1, dp(rowDp)));
        return this;
    }

    /** A small heading over the rows that follow. */
    public StudioMenu caption(String label) {
        TextView t = text(label.toUpperCase(java.util.Locale.ROOT), tablet ? 10.5f : 11f, c.dim);
        t.setLetterSpacing(0.06f);
        t.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        t.setPadding(dp(12), dp(tablet ? 2 : 4), dp(12), dp(tablet ? 2 : 4));
        rows.addView(t, new LinearLayout.LayoutParams(-1, -2));
        return this;
    }

    public StudioMenu separator() {
        FrameLayout holder = new FrameLayout(ctx);
        View line = new View(ctx);
        line.setBackgroundColor(c.edge);
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(-1, Math.max(1, dp(1) / 2), Gravity.CENTER_VERTICAL);
        lp.leftMargin = dp(12);
        lp.rightMargin = dp(12);
        holder.addView(line, lp);
        rows.addView(holder, new LinearLayout.LayoutParams(-1, dp(sepDp)));
        return this;
    }

    /**
     * A row with a segmented switch (File > Theme): LABEL, then one segment per name with PICKED lit. A tap
     * lights the new segment at once, then calls PICK with its index once the menu has closed.
     */
    public StudioMenu choice(String label, String[] names, int picked, IntConsumer pick) {
        LinearLayout row = new LinearLayout(ctx);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(12), 0, dp(8), 0);   // the track's edge lines up with the shortcuts' text
        row.addView(text(label, textSp, c.text), new LinearLayout.LayoutParams(0, -2, 1));
        LinearLayout track = new LinearLayout(ctx);
        track.setPadding(dp(2), dp(2), dp(2), dp(2));
        track.setBackground(rounded(c.track, dp(7)));
        TextView[] segments = new TextView[names.length];
        for (int i = 0; i < names.length; i++) {
            TextView s = text(names[i], shortcutSp, c.dim);
            s.setGravity(Gravity.CENTER);
            s.setPadding(dp(tablet ? 8 : 10), 0, dp(tablet ? 8 : 10), 0);
            segments[i] = s;
            int index = i;
            s.setOnClickListener(v -> {
                light(segments, index);
                v.postDelayed(() -> {
                    dismiss();
                    pick.accept(index);
                }, 140);   // long enough to see the switch move
            });
            track.addView(s, new LinearLayout.LayoutParams(-2, dp(tablet ? 22 : 26)));
        }
        light(segments, picked);
        row.addView(track);
        rows.addView(row, new LinearLayout.LayoutParams(-1, dp(rowDp)));
        return this;
    }

    private void light(TextView[] segments, int picked) {
        for (int i = 0; i < segments.length; i++) {
            boolean on = i == picked;
            segments[i].setBackground(on ? rounded(c.picked, dp(5)) : null);
            segments[i].setTextColor(on ? c.text : c.dim);
            segments[i].setTypeface(Typeface.create(on ? "sans-serif-medium" : "sans-serif", Typeface.NORMAL));
        }
    }

    /** Opens below ANCHOR, its left edge on the anchor's, scrolling when the screen is too short for it. */
    public void show(View anchor) {
        ScrollView scroll = new ScrollView(ctx);
        scroll.setVerticalScrollBarEnabled(false);
        scroll.addView(rows);
        GradientDrawable face = rounded(c.panel, dp(RADIUS));
        face.setStroke(Math.max(1, dp(1) / 2 + 1), c.edge);
        scroll.setBackground(face);
        scroll.setClipToOutline(true);

        int[] at = new int[2];
        anchor.getLocationOnScreen(at);
        int screen = ctx.getResources().getDisplayMetrics().heightPixels;
        // (An anchor low on the screen, the Command Bar's: the menu opens above it instead.)
        int room = Math.max(screen - (at[1] + anchor.getHeight()), at[1]) - dp(24);
        rows.measure(View.MeasureSpec.makeMeasureSpec(dp(widthDp), View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED));
        int height = Math.min(rows.getMeasuredHeight(), Math.max(dp(160), room));
        boolean overflows = rows.getMeasuredHeight() > height;
        scroll.setVerticalScrollBarEnabled(overflows);
        scroll.setVerticalFadingEdgeEnabled(overflows);
        if (overflows) {
            scroll.setFadingEdgeLength(dp(18));
            scroll.setScrollbarFadingEnabled(false);
        }

        window = new PopupWindow(scroll, dp(widthDp), height, true);
        window.setBackgroundDrawable(new ColorDrawable(0));   // outside taps close it
        window.setElevation(dp(14));
        window.setOutsideTouchable(true);
        window.setAnimationStyle(0);
        window.showAsDropDown(anchor, dp(4), dp(2));

        // Unfolds from its corner: a quick fade and scale, as Studio's own menus appear.
        scroll.setPivotX(0);
        scroll.setPivotY(0);
        scroll.setAlpha(0f);
        scroll.setScaleX(0.94f);
        scroll.setScaleY(0.94f);
        scroll.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(140).start();
    }

    public void dismiss() {
        if (window != null && window.isShowing()) window.dismiss();
    }

    private StateListDrawable pressable() {
        StateListDrawable d = new StateListDrawable();
        d.addState(new int[] {android.R.attr.state_pressed}, rounded(c.press, dp(6)));
        d.setExitFadeDuration(150);
        return d;
    }

    private TextView text(String s, float size, int color) {
        TextView t = new TextView(ctx);
        t.setText(s);
        t.setTextSize(size);
        t.setTextColor(color);
        t.setSingleLine(true);
        return t;
    }

    private static GradientDrawable rounded(int color, int radius) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(color);
        d.setCornerRadius(radius);
        return d;
    }

    private int dp(float v) {
        return Math.round(v * density);
    }
}

package player.studiodroid.input;

import android.app.Activity;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

/**
 * Selecting several items in Explorer by touch. Studio adds a row to the selection with Ctrl+click, which a finger
 * can't make: tapping a second row only replaced the selection, so Group / Group as Model had nothing to group
 * (POCO, 2026-11-29). Explorer's context menu (hold a row) has the app's "Select multiple"; from then on every tap
 * on an Explorer row is sent as a Ctrl-click (StudioInput), adding the row or taking it out, until the bar's
 * "Done", Back, or leaving the tab ends it. The bar shows what is selected ("Baseplate", "3 selected").
 */
public final class ExplorerMultiSelect {
    private ExplorerMultiSelect() {}

    private static final String TAG = "explorer-multiselect";
    private static volatile boolean active;
    private static TextView label;

    public static boolean active() {
        return active;
    }

    public static void start(Activity activity, String selection) {
        if (activity == null || activity.isFinishing()) return;
        active = true;
        ViewGroup content = activity.findViewById(android.R.id.content);
        if (content == null || content.findViewWithTag(TAG) != null) {
            player.studiodroid.overlay.MobileOverlay.multiSelectChanged(activity);
            return;
        }
        float d = activity.getResources().getDisplayMetrics().density;
        LinearLayout bar = new LinearLayout(activity);
        bar.setTag(TAG);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setPadding(Math.round(18 * d), Math.round(6 * d), Math.round(6 * d), Math.round(6 * d));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(0xF2335FFF);
        bg.setCornerRadius(26 * d);
        bar.setBackground(bg);
        bar.setElevation(8 * d);
        bar.setClickable(true);   // (a tap on the bar's text must not fall through to Properties under it)

        label = new TextView(activity);
        label.setTextColor(Color.WHITE);
        label.setTextSize(14);
        label.setMaxLines(2);
        bar.addView(label, new LinearLayout.LayoutParams(-2, -2));
        update(selection);

        TextView done = new TextView(activity);
        done.setText("Done");
        done.setTextColor(0xFF1F3FBF);
        done.setTextSize(14);
        done.setTypeface(Typeface.DEFAULT_BOLD);
        done.setGravity(Gravity.CENTER);
        done.setPadding(Math.round(18 * d), Math.round(9 * d), Math.round(18 * d), Math.round(9 * d));
        GradientDrawable doneBg = new GradientDrawable();
        doneBg.setColor(Color.WHITE);
        doneBg.setCornerRadius(20 * d);
        done.setBackground(doneBg);
        done.setContentDescription("Done selecting multiple items");
        done.setOnClickListener(v -> stop(activity));
        LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(-2, -2);
        dlp.leftMargin = Math.round(14 * d);
        bar.addView(done, dlp);

        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
        lp.bottomMargin = Math.round(24 * d);
        lp.leftMargin = lp.rightMargin = Math.round(12 * d);
        content.addView(bar, lp);
        player.studiodroid.overlay.MobileOverlay.multiSelectChanged(activity);
    }

    /** The touch plugin's selection name ("Baseplate", "3 selected", null for none). */
    public static void update(String selection) {
        TextView l = label;
        if (l == null || !active) return;
        String what = selection == null || selection.isEmpty() ? "Nothing selected" : selection;
        l.post(() -> l.setText(what + "\nTap items to add or remove"));
    }

    public static void stop(Activity activity) {
        active = false;
        label = null;
        if (activity == null) return;
        ViewGroup content = activity.findViewById(android.R.id.content);
        View bar = content != null ? content.findViewWithTag(TAG) : null;
        if (bar != null) ((ViewGroup) bar.getParent()).removeView(bar);
        player.studiodroid.overlay.MobileOverlay.multiSelectChanged(activity);
    }
}

package player.studiodroid.settings;

import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Rect;
import android.graphics.drawable.GradientDrawable;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.animation.DecelerateInterpolator;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.PopupWindow;
import android.widget.ScrollView;
import android.widget.TextView;

/** A menu that looks like the rest of the AI screens. Opens at a view, above or below it, wherever there is room. */
final class AiMenu {
    private final Context ctx;
    private final AiUi ui;
    private final LinearLayout rows;
    private final PopupWindow window;
    private int least;

    AiMenu(Context ctx) {
        this.ctx = ctx;
        ui = new AiUi(ctx);
        rows = new LinearLayout(ctx);
        rows.setOrientation(LinearLayout.VERTICAL);
        rows.setPadding(ui.px(5), ui.px(5), ui.px(5), ui.px(5));
        window = new PopupWindow(ctx);
    }

    AiMenu title(String s) {
        TextView t = ui.text(s, 12, ui.dim, true);
        t.setPadding(ui.px(11), ui.px(8), ui.px(11), ui.px(4));
        rows.addView(t);
        return this;
    }

    AiMenu line() {
        View v = ui.line();
        v.setBackgroundColor(ui.wash);
        ((LinearLayout.LayoutParams) v.getLayoutParams()).setMargins(ui.px(6), ui.px(5), ui.px(6), ui.px(5));
        rows.addView(v);
        return this;
    }

    AiMenu add(int icon, String label, Runnable run) {
        return row(icon, label, "", ui.text, false, run);
    }

    /** Something that can't be taken back. */
    AiMenu bad(int icon, String label, Runnable run) {
        return row(icon, label, "", ui.bad, false, run);
    }

    /** One of several, or a switch. NOTE: what it means, may be empty. */
    AiMenu choice(int icon, String label, String note, boolean on, Runnable run) {
        return row(icon, label, note, ui.text, on, run);
    }

    private AiMenu row(int icon, String label, String note, int color, boolean on, Runnable run) {
        LinearLayout row = new LinearLayout(ctx);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(ui.px(11), ui.px(5), ui.px(11), ui.px(5));
        row.setMinimumHeight(ui.px(42));
        row.setBackground(ui.pressable(Color.TRANSPARENT));
        if (icon != 0) {
            ImageView v = new ImageView(ctx);
            v.setImageResource(icon);
            v.setImageTintList(ColorStateList.valueOf(color == ui.text ? ui.dim : color));
            LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(ui.px(18), ui.px(18));
            p.rightMargin = ui.px(12);
            row.addView(v, p);
        }
        LinearLayout words = new LinearLayout(ctx);
        words.setOrientation(LinearLayout.VERTICAL);
        TextView t = ui.text(label, 14.5f, color, false);
        t.setSingleLine(true);
        t.setEllipsize(TextUtils.TruncateAt.END);
        words.addView(t);
        if (!note.isEmpty()) {
            TextView n = ui.text(note, 12.5f, ui.dim, false);
            n.setMaxLines(2);
            n.setEllipsize(TextUtils.TruncateAt.END);
            words.addView(n);
        }
        row.addView(words, new LinearLayout.LayoutParams(0, -2, 1));
        TextView mark = ui.text(on ? "✓" : "", 14, ui.text, true);
        mark.setGravity(Gravity.END);
        mark.setMinWidth(ui.px(24));
        row.addView(mark);
        row.setContentDescription(label + (on ? ", chosen" : ""));
        row.setOnClickListener(v -> {
            window.dismiss();
            run.run();
        });
        rows.addView(row, new LinearLayout.LayoutParams(-1, -2));
        return this;
    }

    /** Something else than a row, WIDTH pixels wide with the menu's edges. */
    AiMenu view(View v, int width) {
        rows.addView(v);
        least = Math.max(least, width);
        return this;
    }

    void close() {
        window.dismiss();
    }

    void show(View at) {
        ScrollView all = new ScrollView(ctx);
        all.setVerticalScrollBarEnabled(false);
        GradientDrawable d = ui.round(ui.raise, 12);
        d.setStroke(Math.max(1, ui.px(1)), ui.wash);
        all.setBackground(d);
        all.setClipToOutline(true);
        all.addView(rows);

        // As wide as its longest line, within the window.
        Rect seen = new Rect();
        at.getWindowVisibleDisplayFrame(seen);
        int[] on = new int[2];
        at.getLocationOnScreen(on);
        int edge = ui.px(8), widest = 0;
        for (int i = 0; i < rows.getChildCount(); i++) {
            View row = rows.getChildAt(i);
            if (!(row instanceof LinearLayout)) continue;
            View words = ((LinearLayout) row).getChildAt(((LinearLayout) row).getChildCount() - 2);
            words.measure(View.MeasureSpec.UNSPECIFIED, View.MeasureSpec.UNSPECIFIED);
            boolean icon = ((LinearLayout) row).getChildCount() == 3;
            widest = Math.max(widest, words.getMeasuredWidth() + ui.px(22 + 24 + 10 + (icon ? 30 : 0)));
        }
        int width = Math.min(Math.max(widest, Math.max(least, ui.px(170))), Math.min(ui.px(320), seen.width() - 2 * edge));
        all.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY), View.MeasureSpec.UNSPECIFIED);
        int under = seen.bottom - edge - on[1] - at.getHeight(), over = on[1] - seen.top - edge, want = all.getMeasuredHeight();
        boolean down = want <= under || under >= over;
        int height = Math.min(want, down ? under : over);
        // On the side of the view that is nearer to the window's edge.
        boolean right = on[0] + at.getWidth() / 2 > seen.centerX();
        int x = right ? on[0] + at.getWidth() - width : on[0];
        x = Math.max(seen.left + edge, Math.min(seen.right - edge - width, x));

        window.setContentView(all);
        window.setWidth(width);
        window.setHeight(height);
        window.setFocusable(true);
        window.setOutsideTouchable(true);
        window.setInputMethodMode(PopupWindow.INPUT_METHOD_NOT_NEEDED);
        window.setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(Color.TRANSPARENT));
        window.setAnimationStyle(0);
        int[] root = new int[2], inWindow = new int[2];
        at.getLocationInWindow(inWindow);
        root[0] = on[0] - inWindow[0];
        root[1] = on[1] - inWindow[1];
        window.showAtLocation(at, Gravity.NO_GRAVITY, x - root[0], (down ? on[1] + at.getHeight() : on[1] - height) - root[1]);
        all.setAlpha(0);
        all.setTranslationY(ui.px(down ? -6 : 6));
        all.animate().alpha(1).translationY(0).setDuration(130).setInterpolator(new DecelerateInterpolator());
    }
}

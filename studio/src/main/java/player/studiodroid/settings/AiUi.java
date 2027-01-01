package player.studiodroid.settings;

import android.content.Context;
import android.graphics.Color;
import android.graphics.Rect;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.StateListDrawable;
import android.os.Build;
import android.view.Gravity;
import android.view.View;
import android.view.WindowInsets;
import android.view.inputmethod.InputMethodManager;
import android.widget.TextView;

import player.studiodroid.ui.StudioTheme;

/** The assistants' chat in the colours of Studio Settings. */
final class AiUi {
    final Context ctx;
    static final int WARN = 0xffe0a030;

    final int bar, panel, raise, line, text, dim, accent = 0xff335fff, wash, bad, good;
    private final float dp;

    AiUi(Context ctx) {
        this.ctx = ctx;
        dp = ctx.getResources().getDisplayMetrics().density;
        bar = StudioTheme.pick(ctx, 0xff1f2024, 0xfff2f2f4);
        panel = StudioTheme.pick(ctx, 0xff1f2024, 0xffffffff);
        raise = StudioTheme.pick(ctx, 0xff2b2d33, 0xffeeeff1);
        line = StudioTheme.pick(ctx, 0xff303136, 0xffdcdde1);
        text = StudioTheme.pick(ctx, 0xffffffff, 0xff202227);
        dim = StudioTheme.pick(ctx, 0xffa2a4ab, 0xff6a6f81);
        wash = StudioTheme.pick(ctx, 0xff3a3c44, 0xffdfe3f2);
        bad = StudioTheme.pick(ctx, 0xffff6b6b, 0xffd0302a);
        good = StudioTheme.pick(ctx, 0xff4cc38a, 0xff1a7f4b);
    }

    int px(float v) {
        return Math.round(v * dp);
    }

    TextView text(CharSequence s, float size, int color, boolean bold) {
        TextView t = new TextView(ctx);
        t.setText(s);
        t.setTextSize(size);
        t.setTextColor(color);
        t.setTypeface(bold ? Typeface.create("sans-serif", Typeface.BOLD) : Typeface.create("sans-serif-medium", Typeface.NORMAL));
        return t;
    }

    TextView button(String label, int fg, int bg, View.OnClickListener click) {
        TextView t = text(label, 14, fg, true);
        t.setGravity(Gravity.CENTER);
        t.setMinHeight(px(40));
        t.setPadding(px(14), px(4), px(14), px(4));
        t.setBackground(pressable(bg));
        t.setOnClickListener(click);
        return t;
    }

    TextView primary(String label, View.OnClickListener click) {
        return button(label, Color.WHITE, accent, click);
    }

    Drawable pressable(int color) {
        StateListDrawable s = new StateListDrawable();
        s.addState(new int[] {android.R.attr.state_pressed}, round(wash, 8));
        s.addState(new int[] {}, round(color, 8));
        return s;
    }

    GradientDrawable round(int color, float radius) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(color);
        d.setCornerRadius(px(radius));
        return d;
    }

    View line() {
        View v = new View(ctx);
        v.setBackgroundColor(line);
        v.setLayoutParams(new android.widget.LinearLayout.LayoutParams(-1, Math.max(1, px(1) / 2)));
        return v;
    }

    /** A question in the middle of the screen. OK null: only something to read. */
    android.app.Dialog card(String title, View content, String ok, Runnable then) {
        android.app.Dialog d = new android.app.Dialog(ctx, StudioTheme.dark(ctx) ? android.R.style.Theme_Material_Dialog_NoActionBar
                : android.R.style.Theme_Material_Light_Dialog_NoActionBar);
        android.widget.LinearLayout box = new android.widget.LinearLayout(ctx);
        box.setOrientation(android.widget.LinearLayout.VERTICAL);
        GradientDrawable back = round(panel, 14);
        back.setStroke(Math.max(1, px(1)), line);
        box.setBackground(back);
        box.setPadding(px(18), px(16), px(18), px(14));
        box.addView(text(title, 16, text, true));
        android.widget.LinearLayout.LayoutParams cp = new android.widget.LinearLayout.LayoutParams(-1, -2, 1);
        cp.topMargin = px(12);
        box.addView(content, cp);
        android.widget.LinearLayout row = new android.widget.LinearLayout(ctx);
        row.setGravity(Gravity.END);
        row.addView(button(ok == null ? "Close" : "Cancel", dim, Color.TRANSPARENT, v -> {
            hideKeyboard(box);   // (it would stay for what is behind)
            d.dismiss();
        }));
        if (ok != null) {
            android.widget.LinearLayout.LayoutParams op = new android.widget.LinearLayout.LayoutParams(-2, -2);
            op.leftMargin = px(8);
            row.addView(primary(ok, v -> {
                hideKeyboard(box);
                d.dismiss();
                then.run();
            }), op);
        }
        android.widget.LinearLayout.LayoutParams rp = new android.widget.LinearLayout.LayoutParams(-1, -2);
        rp.topMargin = px(14);
        box.addView(row, rp);
        d.setContentView(box);
        android.view.Window w = d.getWindow();
        if (w != null) {
            w.setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(Color.TRANSPARENT));
            w.setLayout(Math.min(ctx.getResources().getDisplayMetrics().widthPixels - px(32), px(420)), -2);
            w.setSoftInputMode(android.view.WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
        }
        d.show();
        return d;
    }

    /** V's bottom kept above the keyboard, which covers it where the window isn't resized for it (Studio's display).
     *  ON false: nothing in V is being typed in. */
    static void aboveKeyboard(View v, boolean on) {
        int covered = 0;
        if (on) {
            int[] at = new int[2];
            int bottom;
            WindowInsets insets = Build.VERSION.SDK_INT >= 30 ? v.getRootWindowInsets() : null;
            if (insets != null) {
                v.getLocationInWindow(at);
                bottom = v.getRootView().getHeight() - insets.getInsets(WindowInsets.Type.ime()).bottom;
            } else {
                Rect seen = new Rect();
                v.getWindowVisibleDisplayFrame(seen);
                v.getLocationOnScreen(at);
                bottom = seen.bottom;
            }
            covered = Math.max(0, at[1] + v.getHeight() - bottom);
        }
        if (covered != v.getPaddingBottom()) v.setPadding(0, 0, 0, covered);
    }

    /** Too low for more than the message being written. */
    boolean tight(int height) {
        return height < px(150);
    }

    static void hideKeyboard(View v) {
        InputMethodManager m = (InputMethodManager) v.getContext().getSystemService(Context.INPUT_METHOD_SERVICE);
        if (m != null) m.hideSoftInputFromWindow(v.getWindowToken(), 0);
    }
}

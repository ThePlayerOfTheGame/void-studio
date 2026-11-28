package player.studiodroid.overlay;

import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Rect;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.StateListDrawable;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.animation.DecelerateInterpolator;
import android.view.animation.AccelerateInterpolator;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import com.termux.x11.LorieView;
import com.termux.x11.MainActivity;
import player.studiodroid.ui.StudioLook;
import player.studiodroid.ui.StudioTheme;

/** The Assistant Settings' left sidebar as a hamburger menu, in the Assistant's own look.
 *
 * Studio draws the settings page 720 px wide with a fixed 150 px tab list down its left side, which left the page
 * too narrow on a phone. The app leaves that list out of the picture and draws, above the page, a header like the
 * Assistant's chat header ("New chat"): a hamburger button and the open section's name. The button slides the
 * list in from the left over the page, drawn as Foundation draws it (the same rows, pill and rule); a choice
 * clicks the original row on the X screen, so Studio's own page changes. Which row is selected is read off the X
 * screen by fill.py ("assistnav N").
 */
final class AssistantSettingsNavigation {
    // Foundation's tab list in the dialog's client pixels: 150 wide and a 1 px rule, 40 px rows, the first centred at
    // y 28. Keep these paired with ASSIST_SIDEBAR and ASSIST_HEADER_DP in fill.py.
    static final int SIDEBAR_WIDTH = 151;
    static final int HEADER_DP = 52;
    private static final String[] SECTIONS = {"Usage", "API Keys", "MCP Servers", "MCP Permissions", "Skills"};

    private static FrameLayout header;
    private static TextView title;
    private static Hamburger burger;
    private static FrameLayout layer;     // the open menu: shade + panel, under the header
    private static LinearLayout panel;
    private static int[] client;
    private static int selected = -1;
    private static boolean closing;
    private static final Rect bounds = new Rect();   // the room under the document tabs, in root coordinates

    private AssistantSettingsNavigation() {}

    // The Assistant's colours (Foundation's dark and light themes), as on its pages.
    private static int bg(Context c) { return StudioTheme.pick(c, 0xff191a1f, 0xffffffff); }
    private static int rule(Context c) { return StudioTheme.pick(c, 0xff2e3139, 0xffe3e3e7); }
    private static int pill(Context c) { return StudioTheme.pick(c, 0xff2e3139, 0xffe3e3e7); }
    private static int hover(Context c) { return StudioTheme.pick(c, 0x802e3139, 0x80e3e3e7); }
    private static int text(Context c) { return StudioTheme.pick(c, 0xfff7f7f8, 0xff1e1f23); }

    static void hide() {
        removeViews();
        client = null;
        selected = -1;
    }

    public static boolean isOpen() {
        return layer != null && !closing;
    }

    public static void dismiss() {
        close();
    }

    private static void removeViews() {
        removeLayer();
        if (header != null && header.getParent() instanceof ViewGroup)
            ((ViewGroup) header.getParent()).removeView(header);
        header = null;
        title = null;
        burger = null;
        // A new header gets the root's default (whole-screen) layout: lay it out again even in the same room. It
        // covered the whole screen after a tab switch, its opaque background hiding the page and the bars.
        bounds.setEmpty();
    }

    /** fill.py's "assistnav N": the row Studio has selected. */
    static void select(int row) {
        if (row == selected || row < 0 || row >= SECTIONS.length) return;
        selected = row;
        updateTitle();
        if (panel != null) markRows(panel.getContext());
    }

    /** The header in the room's top, and Studio's page without its tab list for the rest (returned); room shrinks. */
    static int[] show(MainActivity activity, FrameLayout root, LorieView view, int[] source, Rect room) {
        if (root == null || source[2] <= SIDEBAR_WIDTH) {
            hide();
            return source;
        }
        if (header == null || header.getParent() != root) {
            removeViews();   // (the selection fill.py reported stays: it came in the same report, just before)
            header = makeHeader(activity);
            root.addView(header);
        }
        client = source.clone();
        int[] viewAt = new int[2], rootAt = new int[2];
        view.getLocationInWindow(viewAt);
        root.getLocationInWindow(rootAt);
        Rect now = new Rect(room);
        now.offset(viewAt[0] - rootAt[0], viewAt[1] - rootAt[1]);
        int height = dp(activity, HEADER_DP);
        if (!now.equals(bounds)) {
            bounds.set(now);
            FrameLayout.LayoutParams p = new FrameLayout.LayoutParams(bounds.width(), height, Gravity.TOP | Gravity.LEFT);
            p.leftMargin = bounds.left;
            p.topMargin = bounds.top;
            header.setLayoutParams(p);
            if (layer != null) layer.setLayoutParams(layerParams(activity));
        }
        // bringToFront() relayouts the root: only when something was added over them since.
        if (!onTop(root)) {
            header.bringToFront();
            if (layer != null) layer.bringToFront();
        }
        room.top += height;
        return new int[] {source[0] + SIDEBAR_WIDTH, source[1], source[2] - SIDEBAR_WIDTH, source[3]};
    }

    /** The header is the root's top child, or just under the drawer layer, which is the top one. */
    private static boolean onTop(FrameLayout root) {
        int n = root.getChildCount();
        if (layer != null && layer.getParent() == root)
            return n >= 2 && root.getChildAt(n - 1) == layer && root.getChildAt(n - 2) == header;
        return n >= 1 && root.getChildAt(n - 1) == header;
    }

    private static FrameLayout makeHeader(MainActivity activity) {
        FrameLayout bar = new FrameLayout(activity);
        bar.setBackground(new RuledBackground(bg(activity), rule(activity), Math.max(1, dp(activity, 1))));
        bar.setClickable(true);   // nothing under it on the X screen to tap

        burger = new Hamburger(activity);
        burger.setContentDescription("Settings sections");
        burger.setBackground(buttonBackground(activity));
        burger.setOnClickListener(v -> toggle(activity));
        int size = dp(activity, 40);
        FrameLayout.LayoutParams bp = new FrameLayout.LayoutParams(size, size, Gravity.CENTER_VERTICAL | Gravity.LEFT);
        bp.leftMargin = dp(activity, 12);
        bar.addView(burger, bp);

        title = new TextView(activity);
        title.setTextColor(text(activity));
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 17);
        Typeface medium = StudioLook.font(activity, "Medium");
        if (medium != null) title.setTypeface(medium);
        title.setSingleLine(true);
        title.setEllipsize(android.text.TextUtils.TruncateAt.END);
        title.setGravity(Gravity.CENTER_VERTICAL);
        title.setOnClickListener(v -> toggle(activity));
        FrameLayout.LayoutParams tp = new FrameLayout.LayoutParams(-1, -1, Gravity.LEFT);
        tp.leftMargin = dp(activity, 60);
        tp.rightMargin = dp(activity, 16);
        bar.addView(title, tp);
        updateTitle();
        return bar;
    }

    private static void updateTitle() {
        if (title != null) title.setText(selected >= 0 ? SECTIONS[selected] : "Settings");
    }

    private static void toggle(MainActivity activity) {
        if (layer != null) close();
        else open(activity);
    }

    private static FrameLayout.LayoutParams layerParams(Context c) {
        int top = bounds.top + dp(c, HEADER_DP);
        FrameLayout.LayoutParams p = new FrameLayout.LayoutParams(bounds.width(), Math.max(1, bounds.bottom - top),
                Gravity.TOP | Gravity.LEFT);
        p.leftMargin = bounds.left;
        p.topMargin = top;
        return p;
    }

    private static void open(MainActivity activity) {
        if (client == null || header == null || !(header.getParent() instanceof FrameLayout)) return;
        FrameLayout root = (FrameLayout) header.getParent();
        closing = false;
        layer = new FrameLayout(activity);
        layer.setClickable(true);
        View shade = new View(activity);
        shade.setBackgroundColor(0x80000000);
        shade.setAlpha(0f);
        shade.setOnClickListener(v -> close());
        layer.addView(shade, new FrameLayout.LayoutParams(-1, -1));

        panel = new LinearLayout(activity);
        panel.setOrientation(LinearLayout.VERTICAL);
        int pad = dp(activity, 12);
        panel.setPadding(pad, dp(activity, 12), pad, dp(activity, 12));
        for (int i = 0; i < SECTIONS.length; i++) panel.addView(row(activity, i));
        markRows(activity);
        ScrollView scroll = new ScrollView(activity);
        scroll.setVerticalScrollBarEnabled(false);
        scroll.setOverScrollMode(View.OVER_SCROLL_NEVER);
        scroll.setBackground(new RuledEdge(bg(activity), rule(activity), Math.max(1, dp(activity, 1))));
        scroll.setClickable(true);
        scroll.addView(panel, new ScrollView.LayoutParams(-1, -2));
        int width = Math.min(Math.round(bounds.width() * 0.8f), dp(activity, 280));
        layer.addView(scroll, new FrameLayout.LayoutParams(width, -1, Gravity.LEFT));

        root.addView(layer, layerParams(activity));
        layer.bringToFront();
        burger.setSelected(true);
        scroll.setTranslationX(-width);
        scroll.animate().translationX(0).setDuration(220).setInterpolator(new DecelerateInterpolator(2f)).start();
        shade.animate().alpha(1f).setDuration(220).start();
    }

    private static void close() {
        if (layer == null || closing) return;
        closing = true;
        if (burger != null) burger.setSelected(false);
        View shade = layer.getChildAt(0), scroll = layer.getChildAt(1);
        final FrameLayout gone = layer;
        shade.animate().alpha(0f).setDuration(160).start();
        scroll.animate().translationX(-scroll.getWidth()).setDuration(160).setInterpolator(new AccelerateInterpolator(1.5f))
                .setListener(new AnimatorListenerAdapter() {
                    @Override public void onAnimationEnd(Animator a) {
                        if (layer == gone) removeLayer();
                        else if (gone.getParent() instanceof ViewGroup) ((ViewGroup) gone.getParent()).removeView(gone);
                    }
                }).start();
    }

    private static void removeLayer() {
        if (layer != null && layer.getParent() instanceof ViewGroup) ((ViewGroup) layer.getParent()).removeView(layer);
        layer = null;
        panel = null;
        closing = false;
        if (burger != null) burger.setSelected(false);
    }

    /** A row: the whole width takes the tap, the pill hugs the label (as Foundation's tab list draws it). */
    private static FrameLayout row(MainActivity activity, int i) {
        FrameLayout row = new FrameLayout(activity);
        TextView label = new TextView(activity);
        label.setText(SECTIONS[i]);
        label.setTextColor(text(activity));
        label.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        Typeface medium = StudioLook.font(activity, "Medium");
        if (medium != null) label.setTypeface(medium);
        label.setSingleLine(true);
        label.setGravity(Gravity.CENTER_VERTICAL);
        label.setPadding(dp(activity, 12), 0, dp(activity, 12), 0);
        label.setDuplicateParentStateEnabled(true);   // pressed with the row
        row.addView(label, new FrameLayout.LayoutParams(-2, -1, Gravity.LEFT));
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(-1, dp(activity, 40));
        p.bottomMargin = dp(activity, 4);
        row.setLayoutParams(p);
        row.setOnClickListener(v -> {
            if (client != null) {
                // Studio's own row, in its client pixels (independent of the phone's text scale). "dialog nav": a
                // quick click (fill.py), not a dialog tap's hold for a dropdown, which delayed every page.
                String nav = "dialog nav " + (client[0] + 40) + " " + (client[1] + 28 + i * 40);
                new Thread(() -> {
                    StudioIdle.wakeNow();   // (resting, Qt would take the click only as activating the window)
                    activity.runOnUiThread(() -> MobileOverlay.sendCommand(activity, nav));
                }, "assistant nav").start();
            }
            select(i);   // at once; fill.py confirms it from the X screen
            close();
        });
        return row;
    }

    private static void markRows(Context c) {
        for (int i = 0; i < panel.getChildCount(); i++) {
            View label = ((ViewGroup) panel.getChildAt(i)).getChildAt(0);
            boolean on = i == selected;
            StateListDrawable states = new StateListDrawable();
            states.addState(new int[] {android.R.attr.state_pressed}, rounded(c, on ? pill(c) : hover(c)));
            states.addState(new int[0], on ? rounded(c, pill(c)) : new ColorDrawable(0));
            label.setBackground(states);
        }
    }

    private static GradientDrawable rounded(Context c, int color) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(color);
        d.setCornerRadius(dp(c, 8));
        return d;
    }

    /** Like the Assistant's "..." button: a rounded square when pressed or while its menu is open. */
    private static StateListDrawable buttonBackground(Context c) {
        StateListDrawable s = new StateListDrawable();
        s.addState(new int[] {android.R.attr.state_pressed}, rounded(c, pill(c)));
        s.addState(new int[] {android.R.attr.state_selected}, rounded(c, pill(c)));
        s.addState(new int[0], new ColorDrawable(0));
        return s;
    }

    private static int dp(Context c, int value) {
        return Math.round(value * c.getResources().getDisplayMetrics().density);
    }

    /** Three lines, as Studio's own hamburger (its Start page). */
    private static final class Hamburger extends View {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);

        Hamburger(Context c) {
            super(c);
            paint.setColor(text(c));
            paint.setStrokeCap(Paint.Cap.ROUND);
            paint.setStrokeWidth(c.getResources().getDisplayMetrics().density * 1.75f);
            setClickable(true);
        }

        @Override protected void onDraw(Canvas canvas) {
            float d = getResources().getDisplayMetrics().density;
            float cx = getWidth() / 2f, cy = getHeight() / 2f, half = 9 * d, gap = 6 * d;
            for (int i = -1; i <= 1; i++) canvas.drawLine(cx - half, cy + i * gap, cx + half, cy + i * gap, paint);
        }
    }

    /** A fill with a rule along its bottom edge (the Assistant's header). */
    private static final class RuledBackground extends ColorDrawable {
        private final Paint line = new Paint();
        private final int px;

        RuledBackground(int color, int rule, int px) {
            super(color);
            line.setColor(rule);
            this.px = px;
        }

        @Override public void draw(Canvas canvas) {
            super.draw(canvas);
            Rect b = getBounds();
            canvas.drawRect(b.left, b.bottom - px, b.right, b.bottom, line);
        }
    }

    /** A fill with a rule along its right edge (the sidebar's, beside the page). */
    private static final class RuledEdge extends ColorDrawable {
        private final Paint line = new Paint();
        private final int px;

        RuledEdge(int color, int rule, int px) {
            super(color);
            line.setColor(rule);
            this.px = px;
        }

        @Override public void draw(Canvas canvas) {
            super.draw(canvas);
            Rect b = getBounds();
            canvas.drawRect(b.right - px, b.top, b.right, b.bottom, line);
        }
    }
}

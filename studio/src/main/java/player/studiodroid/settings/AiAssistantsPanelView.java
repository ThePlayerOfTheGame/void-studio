package player.studiodroid.settings;

import android.app.Activity;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.StateListDrawable;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;

import java.util.function.Consumer;

import player.studiodroid.R;
import player.studiodroid.runtime.RuntimeService;
import player.studiodroid.ui.StudioTheme;

/** The AI Assistants list: what can be installed, what is, and how an install is going. Looks like Studio Settings. */
final class AiAssistantsPanelView extends LinearLayout {
    private final Consumer<AiAssistantCatalog.Assistant> open;
    private final float dp = getResources().getDisplayMetrics().density;
    private final int NAV, PANEL, RAISE, LINE, TEXT, DIM, ACCENT, WASH, BAD;
    private final LinearLayout list;
    private final Runnable refresh = this::draw, local;

    /** BACK null: as a tab in Studio, which has the title and close button. LOCAL: to set up the user's own models. */
    AiAssistantsPanelView(Activity a, Consumer<AiAssistantCatalog.Assistant> open, Runnable back, Runnable local) {
        super(a);
        this.open = open;
        this.local = local;
        // (StudioSettingsActivity's colours.)
        NAV = StudioTheme.pick(a, 0xff1f2024, 0xfff2f2f4);
        PANEL = StudioTheme.pick(a, 0xff1f2024, 0xffffffff);
        RAISE = StudioTheme.pick(a, 0xff2b2d33, 0xffeeeff1);
        LINE = StudioTheme.pick(a, 0xff303136, 0xffdcdde1);
        TEXT = StudioTheme.pick(a, 0xffffffff, 0xff202227);
        DIM = StudioTheme.pick(a, 0xffa2a4ab, 0xff6a6f81);
        ACCENT = 0xff335fff;
        WASH = StudioTheme.pick(a, 0xff3a3c44, 0xffdfe3f2);
        BAD = StudioTheme.pick(a, 0xffff6b6b, 0xffd0302a);
        setOrientation(VERTICAL);
        setBackgroundColor(PANEL);
        setClickable(true);   // (touches never reach Studio's picture under it)

        if (back != null) addBar(a, back);

        ScrollView scroll = new ScrollView(a);
        list = new LinearLayout(a);
        list.setOrientation(VERTICAL);
        list.setPadding(0, 0, 0, px(32));
        scroll.addView(list);
        addView(scroll, new LayoutParams(-1, 0, 1));
        draw();
    }

    private void addBar(Activity a, Runnable back) {
        LinearLayout bar = new LinearLayout(a);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setBackgroundColor(NAV);
        bar.setPadding(px(4), px(6), px(10), px(6));
        TextView left = text("←", 22, TEXT, false);
        left.setGravity(Gravity.CENTER);
        left.setBackground(pressable(Color.TRANSPARENT));
        left.setContentDescription("Back");
        left.setOnClickListener(v -> back.run());
        bar.addView(left, new LayoutParams(px(48), px(48)));
        TextView title = text("AI Assistants", 20, TEXT, true);
        title.setPadding(px(6), 0, px(8), 0);
        bar.addView(title, new LayoutParams(0, -2, 1));
        addView(bar);
        addView(line(0));
    }

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        AiAssistantJobs.listen(refresh);
        draw();
    }

    @Override
    public void onVisibilityAggregated(boolean visible) {
        super.onVisibilityAggregated(visible);
        if (visible && list != null) draw();   // (what runs has changed meanwhile)
    }

    @Override
    protected void onDetachedFromWindow() {
        AiAssistantJobs.unlisten(refresh);
        super.onDetachedFromWindow();
    }

    void draw() {
        list.removeAllViews();
        boolean ready = RuntimeService.ready(getContext());
        if (!ready) {
            TextView wait = text("Finish setting up Void Studio on the home screen first. Then you can install these.", 14, DIM, false);
            wait.setPadding(px(16), px(14), px(16), px(12));
            list.addView(wait);
        }
        AiAssistantCatalog.Group group = null;
        for (AiAssistantCatalog.Assistant a : AiAssistantCatalog.ALL) {
            if (a.group != group) {
                if (group == AiAssistantCatalog.Group.RECOMMENDED) {
                    list.addView(localRow());
                    list.addView(line(px(60)));
                }
                heading(group = a.group);
            }
            list.addView(row(a, ready));
            list.addView(line(px(60)));
        }
    }

    /** Not an assistant: models from the user's own server, which OpenCode then offers. */
    private View localRow() {
        boolean installed = AiAssistantCatalog.isInstalled(getContext(), AiLocalModels.assistant());
        LinearLayout row = new LinearLayout(getContext());
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(px(16), px(12), px(8), px(12));
        row.setMinimumHeight(px(68));
        ImageView icon = new ImageView(getContext());
        icon.setImageResource(R.drawable.ic_ai_server);
        icon.setImageTintList(ColorStateList.valueOf(TEXT));
        LayoutParams ip = new LayoutParams(px(26), px(26));
        ip.rightMargin = px(18);
        row.addView(icon, ip);
        LinearLayout words = new LinearLayout(getContext());
        words.setOrientation(VERTICAL);
        words.addView(text("Local models", 16, TEXT, false));
        TextView detail = text(installed ? "From your computer or this device, in OpenCode" : "Install OpenCode first to use your own", 13, DIM, false);
        detail.setPadding(0, px(2), 0, 0);
        words.addView(detail);
        row.addView(words, new LayoutParams(0, -2, 1));
        TextView set = button("Set up", TEXT, RAISE, v -> local.run());
        set.setEnabled(installed);
        set.setAlpha(installed ? 1 : 0.4f);
        LayoutParams bp = new LayoutParams(-2, px(40));
        bp.leftMargin = px(12);
        bp.rightMargin = px(36);   // (under the other buttons)
        row.addView(set, bp);
        return row;
    }

    private void heading(AiAssistantCatalog.Group group) {
        TextView title = text(group.title, 13, DIM, true);
        title.setAccessibilityHeading(true);
        title.setPadding(px(16), px(18), px(16), px(group.notice == null ? 4 : 0));
        list.addView(title);
        if (group.notice == null) return;
        TextView notice = text(group.notice, 13, DIM, false);
        notice.setPadding(px(16), px(4), px(16), px(4));
        list.addView(notice);
    }

    private View row(AiAssistantCatalog.Assistant a, boolean ready) {
        AiAssistantJobs.Job job = AiAssistantJobs.of(a);
        boolean busy = job != null && job.error == null, failed = job != null && job.error != null;
        boolean installed = AiAssistantCatalog.isInstalled(getContext(), a);
        boolean running = AiAssistantSessions.running(a) || AiChat.running(a);

        LinearLayout row = new LinearLayout(getContext());
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(px(16), px(12), px(8), px(12));
        row.setMinimumHeight(px(68));

        ImageView icon = new ImageView(getContext());
        icon.setImageResource(a.icon);
        if (a.tinted) icon.setImageTintList(ColorStateList.valueOf(TEXT));
        LayoutParams ip = new LayoutParams(px(26), px(26));
        ip.rightMargin = px(18);
        row.addView(icon, ip);

        LinearLayout words = new LinearLayout(getContext());
        words.setOrientation(VERTICAL);
        words.addView(text(a.name, 16, TEXT, false));
        TextView detail = text(failed ? job.error : busy ? job.step + "…" : running ? "Running"
                : a.maker + (installed ? "" : " · " + a.size()), 13, failed ? BAD : DIM, false);
        detail.setPadding(0, px(2), 0, 0);
        words.addView(detail);
        if (busy && job.started) {
            ProgressBar bar = new ProgressBar(getContext(), null, android.R.attr.progressBarStyleHorizontal);
            bar.setIndeterminate(true);
            bar.setIndeterminateTintList(ColorStateList.valueOf(ACCENT));
            LayoutParams bp = new LayoutParams(-1, px(4));
            bp.topMargin = px(8);
            words.addView(bar, bp);
        }
        if (failed && job.log.length() > 0) {
            TextView log = text("Show log", 13, TEXT, true);
            log.setPadding(0, px(8), px(16), px(4));
            log.setOnClickListener(v -> showLog(a, job.log.toString()));
            words.addView(log, new LayoutParams(-2, -2));
        }
        row.addView(words, new LayoutParams(0, -2, 1));

        LayoutParams bp = new LayoutParams(-2, px(40));
        bp.leftMargin = px(12);
        if (busy) {
            row.addView(button("Cancel", TEXT, RAISE, v -> AiAssistantJobs.cancel(a)), bp);
        } else if (installed) {
            row.addView(button("Open", Color.WHITE, ACCENT, v -> open.accept(a)), bp);
        } else {
            TextView install = button(failed ? "Retry" : "Install", TEXT, RAISE,
                    v -> install(a));
            install.setEnabled(ready);
            install.setAlpha(ready ? 1 : 0.4f);
            row.addView(install, bp);
        }
        TextView more = text("⋮", 20, DIM, false);
        more.setGravity(Gravity.CENTER);
        more.setBackground(pressable(Color.TRANSPARENT));
        more.setContentDescription(a.name + " options");
        more.setOnClickListener(v -> menu(v, a, running));
        // Kept (invisible) on the other rows, so the buttons line up.
        more.setVisibility(installed && !busy ? VISIBLE : INVISIBLE);
        row.addView(more, new LayoutParams(px(36), px(44)));
        return row;
    }

    /** Studio and an install at once are too much for many phones: Android then ends one of them. */
    private void install(AiAssistantCatalog.Assistant a) {
        Runnable go = () -> AiAssistantJobs.start(getContext(), a, true);
        if (!RuntimeService.studioRunning()) {
            go.run();
            return;
        }
        AiUi ui = new AiUi(getContext());
        ui.card("A place is open", ui.text("Installing " + a.name + " needs a lot of memory, and Android may close Studio to "
                + "make room. Save your place first, or close it and install from the home screen.", 14, ui.dim, false),
                "Install anyway", go);
    }

    private void menu(View anchor, AiAssistantCatalog.Assistant a, boolean running) {
        AiMenu menu = new AiMenu(getContext());
        if (running) menu.add(R.drawable.ic_ai_stop, "Stop", () -> change(a, 1));
        menu.add(R.drawable.ic_ai_update, "Update", () -> change(a, 2));
        menu.line().bad(R.drawable.ic_ai_trash, "Remove", () -> change(a, 3)).show(anchor);
    }

    /** 1: stop, 2: update, 3: remove. */
    private void change(AiAssistantCatalog.Assistant a, int how) {
        AiAssistantSessions.stop(a);
        AiChat.close(a);
        if (how == 3) AiChat.of(getContext(), a).saveKey("");
        if (how == 2) install(a);
        if (how == 3) AiAssistantJobs.start(getContext(), a, false);
        draw();
    }

    private void showLog(AiAssistantCatalog.Assistant a, String log) {
        TextView t = text(log, 11, TEXT, false);
        t.setTypeface(Typeface.MONOSPACE);
        t.setTextIsSelectable(true);
        ScrollView s = new ScrollView(getContext());
        s.addView(t);
        s.post(() -> s.fullScroll(View.FOCUS_DOWN));
        new AiUi(getContext()).card(a.name + " log", s, null, null);
    }

    private TextView button(String label, int fg, int bg, OnClickListener click) {
        TextView t = text(label, 14, fg, true);
        t.setGravity(Gravity.CENTER);
        t.setMinWidth(px(76));
        t.setPadding(px(14), 0, px(14), 0);
        t.setBackground(pressable(bg));
        t.setOnClickListener(click);
        return t;
    }

    private TextView text(String s, float size, int color, boolean bold) {
        TextView t = new TextView(getContext());
        t.setText(s);
        t.setTextSize(size);
        t.setTextColor(color);
        t.setTypeface(bold ? Typeface.create("sans-serif", Typeface.BOLD) : Typeface.create("sans-serif-medium", Typeface.NORMAL));
        t.setEllipsize(TextUtils.TruncateAt.END);
        return t;
    }

    private View line(int inset) {
        View v = new View(getContext());
        v.setBackgroundColor(LINE);
        LayoutParams p = new LayoutParams(-1, Math.max(1, px(1) / 2));
        p.leftMargin = inset;
        v.setLayoutParams(p);
        return v;
    }

    private Drawable pressable(int color) {
        StateListDrawable s = new StateListDrawable();
        s.addState(new int[] {android.R.attr.state_pressed}, round(WASH));
        s.addState(new int[] {}, round(color));
        return s;
    }

    private GradientDrawable round(int color) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(color);
        d.setCornerRadius(px(8));
        return d;
    }

    private int px(float v) {
        return Math.round(v * dp);
    }
}

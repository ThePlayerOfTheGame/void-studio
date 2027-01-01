package player.studiodroid.settings;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.text.InputType;
import android.text.TextUtils;
import android.text.format.DateFormat;
import android.view.Gravity;
import android.view.View;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.TimeZone;

import player.studiodroid.R;

/** The accounts of every installed assistant in one place: who is in use, what their plans have left, and changing
 *  between them. Covers its parent. */
@SuppressLint("ViewConstructor")
final class AiAccountsView extends FrameLayout {
    interface Host {
        /** This account from now on, in the same chat. */
        void use(AiAssistantCatalog.Assistant a, AiAccounts.Account to);

        /** Another one next to those there are. */
        void add(AiAssistantCatalog.Assistant a);

        /** The one in use, once more. */
        void signIn(AiAssistantCatalog.Assistant a);

        void close();
    }


    private final Activity activity;
    private final AiAssistantCatalog.Assistant open;
    private final Host host;
    private final AiUi ui;
    private final LinearLayout list;
    private final List<AiAssistantCatalog.Assistant> which = new ArrayList<>();
    private final Runnable redraw = this::draw;

    AiAccountsView(Activity activity, AiAssistantCatalog.Assistant open, Host host) {
        super(activity);
        this.activity = activity;
        this.open = open;
        this.host = host;
        ui = new AiUi(activity);
        setBackgroundColor(0x66000000);
        setOnClickListener(v -> host.close());

        LinearLayout panel = new LinearLayout(activity);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setClickable(true);
        GradientDrawable d = ui.round(ui.panel, 14);
        d.setStroke(Math.max(1, ui.px(1)), ui.line);
        panel.setBackground(d);
        panel.setClipToOutline(true);
        LayoutParams pp = new LayoutParams(-1, -2, Gravity.BOTTOM | Gravity.START);
        pp.setMargins(ui.px(10), ui.px(10), ui.px(10), ui.px(10));
        addView(panel, pp);

        LinearLayout head = new LinearLayout(activity);
        head.setGravity(Gravity.CENTER_VERTICAL);
        head.setPadding(ui.px(16), ui.px(6), ui.px(6), ui.px(6));
        TextView title = ui.text("Accounts", 16, ui.text, true);
        title.setAccessibilityHeading(true);
        head.addView(title, new LinearLayout.LayoutParams(0, -2, 1));
        head.addView(icon(R.drawable.ic_ai_close, "Close", v -> host.close()), new LinearLayout.LayoutParams(ui.px(40), ui.px(40)));
        panel.addView(head);
        panel.addView(ui.line());
        ScrollView scroll = new ScrollView(activity);
        scroll.setVerticalScrollBarEnabled(false);
        list = new LinearLayout(activity);
        list.setOrientation(LinearLayout.VERTICAL);
        list.setPadding(ui.px(8), ui.px(4), ui.px(8), ui.px(10));
        scroll.addView(list);
        panel.addView(scroll, new LinearLayout.LayoutParams(-1, -2, 1));

        which.add(open);
        for (AiAssistantCatalog.Assistant a : AiAssistantCatalog.ALL)
            if (a != open && AiAssistantCatalog.isInstalled(activity, a)) which.add(a);
        draw();
        AiAccounts.load(activity.getApplicationContext(), which, redraw);
    }

    @Override
    protected void onMeasure(int w, int h) {
        getChildAt(0).getLayoutParams().width = Math.min(MeasureSpec.getSize(w) - ui.px(20), ui.px(440));
        super.onMeasure(w, h);
    }

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        AiChat.LISTENERS.add(redraw);
    }

    @Override
    protected void onDetachedFromWindow() {
        AiChat.LISTENERS.remove(redraw);
        super.onDetachedFromWindow();
    }

    private String drawn = "";

    private void draw() {
        // (A chat tells of every word that comes: only what is shown here counts.)
        long now = System.currentTimeMillis();
        StringBuilder look = new StringBuilder().append(AiAccounts.auto(activity)).append(now / 60_000);
        for (AiAssistantCatalog.Assistant a : which) {
            look.append('|').append(a.id).append(AiAccounts.error(a)).append(AiChat.of(activity, a).changing());
            if (AiAccounts.of(a) == null) continue;
            look.append('+');
            for (AiAccounts.Account x : AiAccounts.of(a)) {
                look.append(x.id).append(x.title()).append(x.detail()).append(x.current).append(x.ready).append(x.skip).append(x.lost).append(x.full);
                for (AiAccounts.Meter m : x.meters) look.append(m.used).append(m.resets);
            }
        }
        if (look.toString().equals(drawn)) return;
        drawn = look.toString();
        list.removeAllViews();
        boolean several = false;
        for (AiAssistantCatalog.Assistant a : which) {
            section(a);
            several |= AiAccounts.of(a) != null && AiAccounts.of(a).size() > 1;
        }
        if (several) auto();
    }

    private void section(AiAssistantCatalog.Assistant a) {
        LinearLayout head = new LinearLayout(activity);
        head.setGravity(Gravity.CENTER_VERTICAL);
        head.setPadding(ui.px(8), ui.px(12), ui.px(4), ui.px(2));
        ImageView logo = new ImageView(activity);
        logo.setImageDrawable(AiBar.picture(activity, ui, a));
        head.addView(logo, new LinearLayout.LayoutParams(ui.px(17), ui.px(17)));
        TextView name = ui.text(a.name, 13.5f, ui.dim, true);
        name.setPadding(ui.px(8), 0, 0, 0);
        name.setAccessibilityHeading(true);
        head.addView(name, new LinearLayout.LayoutParams(0, -2, 1));
        list.addView(head);

        List<AiAccounts.Account> all = AiAccounts.of(a);
        String error = AiAccounts.error(a);
        if (AiChat.of(activity, a).changing()) {
            note("Changing the account…", ui.dim);
            return;
        }
        if (error != null) {
            note(error, ui.bad);
            return;
        }
        if (all == null) {
            note(!AiAccounts.takes(a) || !drawnOnce(a) ? a.chatName + " keeps several accounts itself. Add them in its terminal." : "Looking…", ui.dim);
            return;
        }
        for (AiAccounts.Account x : all) list.addView(row(a, x, all.size() > 1));
        TextView add = ui.button(all.isEmpty() ? "+  Sign in" : "+  Add account", ui.text, Color.TRANSPARENT, v -> add(a, !all.isEmpty()));
        add.setGravity(Gravity.CENTER_VERTICAL);
        add.setPadding(ui.px(10), 0, ui.px(12), 0);
        list.addView(add, new LinearLayout.LayoutParams(-1, ui.px(42)));
    }

    /** False: it was asked about and there is no list: OpenCode 2. */
    private boolean drawnOnce(AiAssistantCatalog.Assistant a) {
        for (AiAssistantCatalog.Assistant b : which) if (b != a && AiAccounts.takes(b) && AiAccounts.of(b) != null) return false;
        return true;
    }

    private void note(String s, int color) {
        TextView t = ui.text(s, 13, color, false);
        t.setPadding(ui.px(10), ui.px(4), ui.px(10), ui.px(6));
        list.addView(t);
    }

    private View row(AiAssistantCatalog.Assistant a, AiAccounts.Account x, boolean several) {
        long now = System.currentTimeMillis();
        LinearLayout row = new LinearLayout(activity);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(ui.px(10), ui.px(8), 0, ui.px(8));
        row.setBackground(x.current ? ui.round(ui.raise, 10) : ui.pressable(Color.TRANSPARENT));
        LinearLayout words = new LinearLayout(activity);
        words.setOrientation(LinearLayout.VERTICAL);
        LinearLayout first = new LinearLayout(activity);
        first.setGravity(Gravity.CENTER_VERTICAL);
        TextView name = ui.text(x.title(), 15, x.ready ? ui.text : ui.dim, x.current);
        name.setSingleLine(true);
        name.setEllipsize(TextUtils.TruncateAt.MIDDLE);
        first.addView(name, new LinearLayout.LayoutParams(-2, -2, 0));
        words.addView(first);
        String detail = x.detail();
        if (!x.ready) detail = "Signed out. Tap to sign in again.";
        else if (x.signInAgain(now) && !x.current) detail = "The sign-in has run out. Tap to sign in again.";
        else if (x.skip) detail += (detail.isEmpty() ? "" : " · ") + "Left out of automatic changes";
        if (!detail.isEmpty()) {
            TextView t = ui.text(detail, 12.5f, ui.dim, false);
            t.setMaxLines(2);
            t.setEllipsize(TextUtils.TruncateAt.END);
            words.addView(t);
        }
        StringBuilder said = new StringBuilder(x.title()).append(x.current ? ", in use" : "").append(detail.isEmpty() ? "" : ", " + detail);
        if (x.ready) for (AiAccounts.Meter m : x.meters) {
            words.addView(meter(m, now), top(6));
            said.append(", ").append(m.label).append(' ').append(Math.round(m.used(now))).append("% used");
        }
        if (x.ready && x.full > now && x.used(now) >= 100 && x.meters.stream().noneMatch(m -> m.used(now) >= 100))
            words.addView(ui.text("Its limit was reached. " + AiChat.of(activity, a).assistant.chatName + " didn't say until when.", 12.5f, ui.bad, false), top(4));
        row.addView(words, new LinearLayout.LayoutParams(0, -2, 1));
        if (x.current) {
            TextView mark = ui.text("✓", 15, ui.text, true);
            mark.setPadding(ui.px(8), 0, 0, 0);
            row.addView(mark);
        }
        row.addView(icon(R.drawable.ic_ai_more, "Options for " + x.title(), v -> options(v, a, x, several)),
                new LinearLayout.LayoutParams(ui.px(40), ui.px(40)));
        row.setContentDescription(said);
        row.setOnClickListener(v -> {
            if (x.signInAgain(System.currentTimeMillis()) && (!x.current || a != open)) again(a, x);
            else if (!x.current) use(a, x);
            else if (a == open) host.close();
        });
        LinearLayout.LayoutParams p = top(2);
        row.setLayoutParams(p);
        return row;
    }

    /** "5-hour limit   42% · 2:00 PM", over a bar. */
    private View meter(AiAccounts.Meter m, long now) {
        double used = Math.max(0, Math.min(100, m.used(now)));
        int color = used >= 100 ? ui.bad : used >= AiLimits.NEARLY ? AiUi.WARN : ui.accent;
        LinearLayout box = new LinearLayout(activity);
        box.setOrientation(LinearLayout.VERTICAL);
        LinearLayout line = new LinearLayout(activity);
        line.addView(ui.text(m.label, 12, ui.dim, false), new LinearLayout.LayoutParams(0, -2, 1));
        String when = AiLimits.when(m.resets, now, DateFormat.is24HourFormat(activity), TimeZone.getDefault(), Locale.getDefault());
        line.addView(ui.text(Math.round(used) + "% used" + (when.isEmpty() ? "" : " · resets " + when), 12, used >= 100 ? ui.bad : ui.dim, false));
        box.addView(line);
        LinearLayout bar = new LinearLayout(activity);
        bar.setBackground(ui.round(ui.wash, 2));
        bar.setClipToOutline(true);
        View full = new View(activity);
        full.setBackground(ui.round(color, 2));
        bar.addView(full, new LinearLayout.LayoutParams(0, -1, (float) used));
        bar.addView(new View(activity), new LinearLayout.LayoutParams(0, -1, (float) (100 - used)));
        LinearLayout.LayoutParams bp = new LinearLayout.LayoutParams(-1, ui.px(4));
        bp.topMargin = ui.px(3);
        box.addView(bar, bp);
        return box;
    }

    private void auto() {
        boolean on = AiAccounts.auto(activity);
        View line = ui.line();
        ((LinearLayout.LayoutParams) line.getLayoutParams()).setMargins(ui.px(8), ui.px(10), ui.px(8), ui.px(4));
        list.addView(line);
        LinearLayout row = new LinearLayout(activity);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(ui.px(10), ui.px(8), ui.px(10), ui.px(8));
        row.setBackground(ui.pressable(Color.TRANSPARENT));
        LinearLayout words = new LinearLayout(activity);
        words.setOrientation(LinearLayout.VERTICAL);
        words.addView(ui.text("Change accounts automatically", 15, ui.text, false));
        words.addView(ui.text("At a limit, go on with the account that has the most left. Check that your plans allow this: "
                + "some makers don't want several accounts used to get around a limit.", 12.5f, ui.dim, false), top(2));
        row.addView(words, new LinearLayout.LayoutParams(0, -2, 1));
        android.widget.Switch s = new android.widget.Switch(activity);
        s.setChecked(on);
        s.setClickable(false);
        s.setFocusable(false);
        s.setThumbTintList(ColorStateList.valueOf(on ? Color.WHITE : ui.dim));
        s.setTrackTintList(ColorStateList.valueOf(on ? ui.accent : ui.wash));
        s.setTrackTintMode(android.graphics.PorterDuff.Mode.SRC_IN);
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(-2, -2);
        p.leftMargin = ui.px(12);
        row.addView(s, p);
        row.setContentDescription("Change accounts automatically, " + (on ? "on" : "off"));
        row.setOnClickListener(v -> {
            AiAccounts.auto(activity, !on);
            draw();
        });
        list.addView(row);
    }

    private LinearLayout.LayoutParams top(int dp) {
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(-1, -2);
        p.topMargin = ui.px(dp);
        return p;
    }

    private ImageView icon(int image, String name, OnClickListener click) {
        ImageView v = new ImageView(activity);
        v.setImageResource(image);
        v.setImageTintList(ColorStateList.valueOf(ui.dim));
        v.setPadding(ui.px(10), ui.px(10), ui.px(10), ui.px(10));
        v.setBackground(ui.pressable(Color.TRANSPARENT));
        v.setContentDescription(name);
        v.setOnClickListener(click);
        return v;
    }

    // ---------------------------------------------------------------- what can be done
    private void options(View at, AiAssistantCatalog.Assistant a, AiAccounts.Account x, boolean several) {
        AiMenu menu = new AiMenu(activity).title(x.title());
        if (x.ready && !x.current) menu.add(R.drawable.ic_ai_accounts, "Use this account", () -> use(a, x));
        menu.add(R.drawable.ic_ai_edit, "Rename", () -> rename(a, x));
        menu.add(R.drawable.ic_ai_key, "Sign in again", () -> again(a, x));
        if (several) menu.choice(0, "Leave out", "Automatic changes never go to this account", x.skip,
                () -> ask("skip", a.binary, x.id, x.skip ? "0" : "1"));
        menu.line().bad(R.drawable.ic_ai_trash, "Remove", () -> remove(a, x));
        menu.show(at);
    }

    /** RUN at once, or after a question if the assistant would be stopped at its work. */
    private void unlessWorking(AiAssistantCatalog.Assistant a, Runnable run) {
        if (AiChat.of(activity, a).state != AiChat.State.WORKING && !AiAssistantSessions.running(a)) run.run();
        else ui.card("Stop " + a.chatName + "?", ui.text(a.chatName + " is running. It has to be stopped to change its account.",
                14, ui.dim, false), "Stop and change", run);
    }

    private void use(AiAssistantCatalog.Assistant a, AiAccounts.Account x) {
        unlessWorking(a, () -> host.use(a, x));
    }

    private void add(AiAssistantCatalog.Assistant a, boolean another) {
        if (!another) {
            host.add(a);
            return;
        }
        String what = AiAccounts.inTerminal(a) ? "You start with no providers and connect the ones you want in the terminal. The set you have now stays in this list."
                : "You sign in to the other account next. The ones you have stay in this list.\n\nYour browser may still be signed in to the "
                + "account you use now: choose the other one there. Don't sign out of the first one, that can end its sign-in here too.";
        ui.card("Add a " + a.chatName + " account", ui.text(what, 14, ui.dim, false), "Continue", () -> unlessWorking(a, () -> host.add(a)));
    }

    private void again(AiAssistantCatalog.Assistant a, AiAccounts.Account x) {
        unlessWorking(a, () -> {
            if (x.current) host.signIn(a);
            else host.add(a);   // (the same account: it is recognized, and its entry renewed)
        });
    }

    private void rename(AiAssistantCatalog.Assistant a, AiAccounts.Account x) {
        EditText name = new EditText(activity);
        name.setImeOptions(android.view.inputmethod.EditorInfo.IME_FLAG_NO_EXTRACT_UI
                | android.view.inputmethod.EditorInfo.IME_FLAG_NO_FULLSCREEN);
        name.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);
        name.setHint("Work, personal…");
        name.setText(x.name);
        name.setSelection(name.length());
        name.setTextColor(ui.text);
        name.setHintTextColor(ui.dim);
        name.setTextSize(15);
        name.setBackground(ui.round(ui.raise, 10));
        name.setPadding(ui.px(12), ui.px(12), ui.px(12), ui.px(12));
        ui.card("Name for this account", name, "Save", () -> ask("rename", a.binary, x.id, name.getText().toString()));
        name.requestFocus();
    }

    private void remove(AiAssistantCatalog.Assistant a, AiAccounts.Account x) {
        ui.card("Remove " + x.title() + "?", ui.text("Its sign-in is deleted from this device. Your chats stay. "
                + "To use the account again you sign in again.", 14, ui.dim, false), "Remove", () -> {
                    if (!x.current) ask("remove", a.binary, x.id);
                    else unlessWorking(a, () -> AiChat.of(activity, a).changeAccount(false, this::failed, "remove", a.binary, x.id));
                });
    }

    private void ask(String... args) {
        AiAccounts.ask(activity.getApplicationContext(), why -> {
            failed(why);
            draw();
        }, args);
    }

    private void failed(String why) {
        if (why != null) android.widget.Toast.makeText(activity, why, android.widget.Toast.LENGTH_LONG).show();
    }
}

package player.studiodroid.settings;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.text.Editable;
import android.text.InputType;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.text.format.DateFormat;
import android.view.Gravity;
import android.view.View;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.Calendar;
import java.util.List;
import java.util.Locale;
import java.util.function.Consumer;

import player.studiodroid.R;

/** The earlier chats of all assistants: search, and a list by day. Covers its parent. */
@SuppressLint("ViewConstructor")
final class AiHistoryView extends FrameLayout {
    private final Activity activity;
    private final AiChat here;
    private final Consumer<AiChatHistory.Entry> open;
    private final Runnable close;
    private final AiUi ui;
    private final LinearLayout panel, list;
    private final EditText search;
    private List<AiChatHistory.Entry> all;
    /** What the assistant in use lists itself: also what was said in its terminal. */
    private List<AiChatHistory.Entry> found = new ArrayList<>();
    /** The row being renamed or asked about. */
    private AiChatHistory.Entry renaming, deleting;

    AiHistoryView(Activity activity, AiChat here, Consumer<AiChatHistory.Entry> open, Runnable close) {
        super(activity);
        this.activity = activity;
        this.here = here;
        this.open = open;
        this.close = close;
        ui = new AiUi(activity);
        setBackgroundColor(0x66000000);
        setOnClickListener(v -> close.run());

        panel = new LinearLayout(activity);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setClickable(true);
        GradientDrawable d = ui.round(ui.panel, 14);
        d.setStroke(Math.max(1, ui.px(1)), ui.line);
        panel.setBackground(d);
        panel.setClipToOutline(true);
        LayoutParams pp = new LayoutParams(-1, -2, Gravity.TOP | Gravity.END);
        pp.setMargins(ui.px(10), ui.px(6), ui.px(10), ui.px(10));
        addView(panel, pp);

        LinearLayout top = new LinearLayout(activity);
        top.setGravity(Gravity.CENTER_VERTICAL);
        top.setPadding(ui.px(16), 0, ui.px(8), 0);
        ImageView glass = new ImageView(activity);
        glass.setImageResource(R.drawable.ic_ai_search);
        glass.setImageTintList(ColorStateList.valueOf(ui.dim));
        top.addView(glass, new LinearLayout.LayoutParams(ui.px(18), ui.px(18)));
        search = field("Search chats");
        search.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {}
            @Override public void afterTextChanged(Editable s) {
                draw();
            }
        });
        LinearLayout.LayoutParams sp = new LinearLayout.LayoutParams(0, ui.px(48), 1);
        sp.leftMargin = ui.px(10);
        top.addView(search, sp);
        panel.addView(top);

        ScrollView scroll = new ScrollView(activity);
        scroll.setVerticalScrollBarEnabled(false);
        list = new LinearLayout(activity);
        list.setOrientation(LinearLayout.VERTICAL);
        list.setPadding(ui.px(6), 0, ui.px(6), ui.px(8));
        scroll.addView(list);
        panel.addView(scroll, new LinearLayout.LayoutParams(-1, -2, 1));
        load();
        if (here.canList && here.state == AiChat.State.READY) here.past(l -> {
            found = l;
            if (isAttachedToWindow() && renaming == null && deleting == null) load();
        });
        panel.setAlpha(0);
        panel.setTranslationY(ui.px(-6));
        panel.animate().alpha(1).translationY(0).setDuration(130);
    }

    @Override
    protected void onMeasure(int w, int h) {
        panel.getLayoutParams().width = Math.min(MeasureSpec.getSize(w) - ui.px(20), ui.px(460));
        super.onMeasure(w, h);
    }

    private EditText field(String hint) {
        EditText t = new EditText(activity);
        t.setBackground(null);
        t.setPadding(0, 0, 0, 0);
        t.setHint(hint);
        t.setTextColor(ui.text);
        t.setHintTextColor(ui.dim);
        t.setTextSize(15);
        t.setSingleLine(true);
        t.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);
        t.setImeOptions(EditorInfo.IME_FLAG_NO_EXTRACT_UI | EditorInfo.IME_ACTION_DONE);
        return t;
    }

    private void load() {
        all = AiChatHistory.all(activity, found);
        draw();
    }

    private void draw() {
        list.removeAllViews();
        String query = search.getText().toString().trim(), day = null;
        for (AiChatHistory.Entry e : all) {
            if (!query.isEmpty() && !AiModels.matches(query, e.title, e.assistant.name)) continue;
            String its = day(e.at);
            if (!its.equals(day)) {
                TextView t = ui.text(its, 12, ui.dim, true);
                t.setPadding(ui.px(11), ui.px(day == null ? 4 : 14), ui.px(11), ui.px(4));
                list.addView(t);
                day = its;
            }
            list.addView(row(e));
        }
        if (day != null) return;
        TextView t = ui.text(all.isEmpty() ? "No chats yet." : "No chat matches “" + query + "”.", 14, ui.dim, false);
        t.setPadding(ui.px(11), ui.px(6), ui.px(11), ui.px(12));
        list.addView(t);
    }

    private String day(long at) {
        if (at == 0) return "Earlier";
        Calendar then = Calendar.getInstance(), now = Calendar.getInstance();
        then.setTimeInMillis(at);
        if (same(then, now)) return "Today";
        now.add(Calendar.DAY_OF_YEAR, -1);
        if (same(then, now)) return "Yesterday";
        boolean year = then.get(Calendar.YEAR) == Calendar.getInstance().get(Calendar.YEAR);
        return DateFormat.format(DateFormat.getBestDateTimePattern(Locale.getDefault(), year ? "EEEMMMd" : "EEEMMMdyyyy"), then).toString();
    }

    private static boolean same(Calendar a, Calendar b) {
        return a.get(Calendar.YEAR) == b.get(Calendar.YEAR) && a.get(Calendar.DAY_OF_YEAR) == b.get(Calendar.DAY_OF_YEAR);
    }

    private View row(AiChatHistory.Entry e) {
        boolean on = e.assistant == here.assistant && here.has(e.id);
        LinearLayout row = new LinearLayout(activity);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(ui.px(11), 0, 0, 0);
        row.setMinimumHeight(ui.px(44));
        row.setBackground(ui.pressable(on ? ui.raise : Color.TRANSPARENT));
        ImageView icon = new ImageView(activity);
        icon.setImageResource(e.assistant.icon);
        if (e.assistant.tinted) icon.setImageTintList(ColorStateList.valueOf(ui.text));
        icon.setContentDescription(e.assistant.name);
        LinearLayout.LayoutParams ip = new LinearLayout.LayoutParams(ui.px(18), ui.px(18));
        ip.rightMargin = ui.px(12);
        row.addView(icon, ip);

        if (renaming != null && renaming.same(e)) {
            EditText name = field("Name");
            name.setText(e.title);
            name.selectAll();
            Runnable save = () -> {
                String s = name.getText().toString().trim();
                renaming = null;
                if (!s.isEmpty() && !s.equals(e.title)) AiChatHistory.rename(activity, e, s);
                AiUi.hideKeyboard(this);
                load();
                here.told();
            };
            name.setOnEditorActionListener((v, action, key) -> {
                if (key != null && key.getAction() != android.view.KeyEvent.ACTION_DOWN) return true;
                save.run();
                return true;
            });
            row.addView(name, new LinearLayout.LayoutParams(0, ui.px(44), 1));
            row.addView(small("Save", ui.text, save));
            // (after the menu has closed and Studio, which takes the keys whenever its window gets them back)
            name.postDelayed(() -> {
                name.requestFocus();
                InputMethodManager m = (InputMethodManager) activity.getSystemService(android.content.Context.INPUT_METHOD_SERVICE);
                if (m != null) m.showSoftInput(name, 0);
            }, 200);
            return row;
        }
        TextView name = ui.text(e.title, 15, ui.text, false);
        name.setSingleLine(true);
        name.setEllipsize(TextUtils.TruncateAt.END);
        row.addView(name, new LinearLayout.LayoutParams(0, -2, 1));
        // Only the assistant itself can delete a chat for good, and only some do.
        boolean gone = AiChat.of(activity, e.assistant).canDelete();
        if (deleting != null && deleting.same(e)) {
            row.addView(small("Cancel", ui.dim, () -> {
                deleting = null;
                draw();
            }));
            row.addView(small(gone ? "Delete" : "Remove", ui.bad, () -> {
                deleting = null;
                if (gone) AiChat.of(activity, e.assistant).delete(e.id);
                AiChatHistory.hide(activity, e);
                if (on) here.newSession();
                load();
            }));
            return row;
        }
        row.setContentDescription(e.title + ", " + e.assistant.name + (on ? ", open" : ""));
        row.setOnClickListener(v -> {
            if (on) close.run();
            else open.accept(e);
        });
        TextView more = ui.text("⋮", 17, ui.dim, false);
        more.setGravity(Gravity.CENTER);
        more.setContentDescription("Options for " + e.title);
        more.setBackground(ui.pressable(Color.TRANSPARENT));
        Runnable options = () -> new AiMenu(activity).add(R.drawable.ic_ai_edit, "Rename", () -> {
            renaming = e;
            deleting = null;
            draw();
        }).bad(R.drawable.ic_ai_trash, gone ? "Delete" : "Remove from list", () -> {
            deleting = e;
            renaming = null;
            draw();
        }).show(more);
        more.setOnClickListener(v -> options.run());
        row.setOnLongClickListener(v -> {
            options.run();
            return true;
        });
        row.addView(more, new LinearLayout.LayoutParams(ui.px(38), ui.px(44)));
        return row;
    }

    private TextView small(String label, int color, Runnable run) {
        TextView t = ui.text(label, 14, color, true);
        t.setGravity(Gravity.CENTER);
        t.setPadding(ui.px(11), 0, ui.px(11), 0);
        t.setMinHeight(ui.px(44));
        t.setBackground(ui.pressable(Color.TRANSPARENT));
        t.setOnClickListener(v -> run.run());
        return t;
    }
}

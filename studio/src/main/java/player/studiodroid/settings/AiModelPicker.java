package player.studiodroid.settings;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.content.res.ColorStateList;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.drawable.GradientDrawable;
import android.text.Editable;
import android.text.InputType;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.accessibility.AccessibilityNodeInfo;
import android.widget.BaseAdapter;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.ScrollView;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.List;

import player.studiodroid.R;

/** Every installed assistant's models in one place: search, the assistants down the side, effort below. Covers its parent. */
@SuppressLint("ViewConstructor")
final class AiModelPicker extends FrameLayout {
    interface Host {
        /** VALUE null: the assistant as it is, to be set up. */
        void picked(AiAssistantCatalog.Assistant a, String value);

        void roblox();

        void addAssistants();

        /** A model server of the user's own, for OpenCode. */
        void localModels();

        void close();
    }

    static final String ROBLOX = "Roblox Assistant";

    /** CHAT null: Roblox's own. MODEL and HEADER null: the way to the user's own models. */
    private static final class Row {
        final AiChat chat;
        final AiModels.Model model;
        final String header;

        Row(AiChat chat, AiModels.Model model, String header) {
            this.chat = chat;
            this.model = model;
            this.header = header;
        }
    }

    private final Activity activity;
    private final Host host;
    private final AiUi ui;
    private final AiChat current;
    private final LinearLayout panel, rail, message, foot;
    private final EditText search;
    private final ListView list;
    private final Rows rows = new Rows();
    /** Started only to ask for their models. */
    private final List<AiChat> asked = new ArrayList<>();
    /** Null: Roblox's own. */
    private AiChat side;
    private final AiAssistantViews.Studio studio;
    private String drawn = "";
    private Steps steps;

    /** CURRENT null: Roblox's own assistant. STUDIO null: from Home, without that one. */
    AiModelPicker(Activity activity, AiChat current, AiAssistantViews.Studio studio, Host host) {
        super(activity);
        this.activity = activity;
        this.current = side = current;
        this.host = host;
        this.studio = studio;
        ui = new AiUi(activity);
        setBackgroundColor(0x66000000);
        setOnClickListener(v -> host.close());

        panel = new LinearLayout(activity);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setClickable(true);
        GradientDrawable d = ui.round(ui.panel, 14);
        d.setStroke(Math.max(1, ui.px(1)), ui.line);
        panel.setBackground(d);
        panel.setClipToOutline(true);
        LayoutParams pp = new LayoutParams(-1, -1, Gravity.BOTTOM | Gravity.START);
        pp.setMargins(ui.px(10), ui.px(10), ui.px(10), ui.px(10));
        addView(panel, pp);

        LinearLayout top = new LinearLayout(activity);
        top.setGravity(Gravity.CENTER_VERTICAL);
        top.setPadding(ui.px(14), 0, ui.px(8), 0);
        ImageView glass = new ImageView(activity);
        glass.setImageResource(R.drawable.ic_ai_search);
        glass.setImageTintList(ColorStateList.valueOf(ui.dim));
        top.addView(glass, new LinearLayout.LayoutParams(ui.px(20), ui.px(20)));
        search = new EditText(activity);
        search.setBackground(null);
        search.setHint("Search all models");
        search.setTextColor(ui.text);
        search.setHintTextColor(ui.dim);
        search.setTextSize(15);
        search.setSingleLine(true);
        search.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        // (landscape: not the full-screen editor)
        search.setImeOptions(android.view.inputmethod.EditorInfo.IME_FLAG_NO_EXTRACT_UI
                | android.view.inputmethod.EditorInfo.IME_ACTION_DONE);
        search.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {}
            @Override public void afterTextChanged(Editable s) {
                draw(true);
            }
        });
        top.addView(search, new LinearLayout.LayoutParams(0, ui.px(46), 1));
        panel.addView(top);
        panel.addView(ui.line());

        LinearLayout middle = new LinearLayout(activity);
        ScrollView side = new ScrollView(activity);
        side.setVerticalScrollBarEnabled(false);
        rail = new LinearLayout(activity);
        rail.setOrientation(LinearLayout.VERTICAL);
        rail.setPadding(ui.px(5), ui.px(5), ui.px(5), ui.px(5));
        side.addView(rail);
        middle.addView(side, new LinearLayout.LayoutParams(ui.px(54), -1));
        View edge = new View(activity);
        edge.setBackgroundColor(ui.line);
        middle.addView(edge, new LinearLayout.LayoutParams(Math.max(1, ui.px(1) / 2), -1));
        FrameLayout right = new FrameLayout(activity);
        list = new ListView(activity);
        list.setDivider(null);
        list.setPadding(ui.px(5), ui.px(5), ui.px(5), ui.px(5));
        list.setClipToPadding(false);
        list.setSelector(new android.graphics.drawable.ColorDrawable(Color.TRANSPARENT));
        list.setAdapter(rows);
        right.addView(list, new LayoutParams(-1, -1));
        message = new LinearLayout(activity);
        message.setOrientation(LinearLayout.VERTICAL);
        message.setPadding(ui.px(16), ui.px(16), ui.px(16), ui.px(16));
        right.addView(message, new LayoutParams(-1, -2));
        middle.addView(right, new LinearLayout.LayoutParams(0, -1, 1));
        panel.addView(middle, new LinearLayout.LayoutParams(-1, 0, 1));

        foot = new LinearLayout(activity);
        foot.setOrientation(LinearLayout.VERTICAL);
        panel.addView(foot);
        draw(true);
    }

    @Override
    protected void onMeasure(int w, int h) {
        LayoutParams p = (LayoutParams) panel.getLayoutParams();
        p.width = Math.min(MeasureSpec.getSize(w) - ui.px(20), ui.px(440));
        p.height = Math.min(MeasureSpec.getSize(h) - ui.px(20), ui.px(430));
        super.onMeasure(w, h);
    }

    /** Closed: what was started only for its list ends again. */
    void done(AiChat kept) {
        for (AiChat c : asked)
            if (c != kept && !c.signingIn) {
                if (c.items.isEmpty()) c.stop();
                else c.unload();
            }
    }

    private void show(AiChat c) {
        side = c;
        if (search.length() > 0) search.setText("");
        if (c != null && c.models() == null && c.state == AiChat.State.OFF) {
            asked.add(c);
            c.start();
        }
        draw(true);
    }

    void draw(boolean force) {
        String query = search.getText().toString().trim();
        List<AiModels.Model> models = side == null ? null : side.models();
        String now = (side == null ? "" : side.assistant.id + side.state + side.error) + (models == null ? "" : models.size())
                + (current == null ? "" : modelInUse());
        if (!force && now.equals(drawn)) {
            drawFoot(query.isEmpty() && current != null && side == current);
            return;
        }
        drawn = now;
        drawRail(query.isEmpty());
        rows.all.clear();
        message.removeAllViews();
        if (!query.isEmpty()) {
            for (AiAssistantCatalog.Assistant a : installed()) add(AiChat.of(activity, a), query);
            if (studio != null && AiModels.matches(query, ROBLOX)) rows.all.add(new Row(null, null, null));
            if (rows.all.isEmpty()) message.addView(ui.text("No model matches “" + query + "”.", 14, ui.dim, false));
        } else if (side == null) {
            rows.all.add(new Row(null, null, null));
        } else if (models != null) {
            if (AiLocalModels.takes(side.assistant)) rows.all.add(new Row(side, null, null));
            add(side, "");
        } else {
            drawMessage();
        }
        rows.notifyDataSetChanged();
        if (query.isEmpty() && force) {
            for (int i = 0; i < rows.all.size(); i++) if (chosen(rows.all.get(i))) list.setSelection(i < 6 ? 0 : i - 2);
        }
        drawFoot(query.isEmpty() && current != null && side == current);
    }

    private List<AiAssistantCatalog.Assistant> installed() {
        List<AiAssistantCatalog.Assistant> l = new ArrayList<>();
        for (AiAssistantCatalog.Assistant a : AiAssistantCatalog.ALL) if (AiAssistantCatalog.isInstalled(activity, a)) l.add(a);
        return l;
    }

    private void add(AiChat c, String query) {
        List<AiModels.Model> models = c.models();
        if (models == null) return;
        // By provider, each where it first comes up; the user's own under the row that changes them.
        List<String> providers = new ArrayList<>();
        for (AiModels.Model m : models)
            if (!providers.contains(m.provider)) providers.add(AiLocalModels.isOne(m) ? 0 : providers.size(), m.provider);
        for (String p : providers) {
            boolean first = true;
            for (AiModels.Model m : models) {
                if (!m.provider.equals(p)) continue;
                if (!query.isEmpty() && !AiModels.matches(query, m.name, m.provider, c.assistant.name, c.assistant.maker)) continue;
                if (first && query.isEmpty() && !p.isEmpty()) rows.all.add(new Row(c, null, p));
                first = false;
                rows.all.add(new Row(c, m, null));
            }
        }
    }

    private void drawRail(boolean mark) {
        rail.removeAllViews();
        for (AiAssistantCatalog.Assistant a : installed()) {
            ImageView v = new ImageView(activity);
            v.setImageResource(a.icon);
            if (a.tinted) v.setImageTintList(ColorStateList.valueOf(ui.text));
            tile(v, a.name, mark && side != null && a == side.assistant, 11);
            v.setOnClickListener(x -> show(AiChat.of(activity, a)));
        }
        if (studio != null) {
            ImageView v = new ImageView(activity);
            v.setImageBitmap(studio.icon());
            tile(v, ROBLOX, mark && side == null, 11);
            v.setOnClickListener(x -> show(null));
        }
        ImageView more = new ImageView(activity);
        more.setImageResource(R.drawable.ic_ai_new);
        more.setImageTintList(ColorStateList.valueOf(ui.dim));
        tile(more, "Add or remove assistants", false, 11);
        more.setOnClickListener(x -> host.addAssistants());
    }

    private void tile(ImageView v, String name, boolean on, int pad) {
        v.setPadding(ui.px(pad), ui.px(pad), ui.px(pad), ui.px(pad));
        v.setBackground(ui.pressable(on ? ui.raise : Color.TRANSPARENT));
        v.setContentDescription(name);
        v.setSelected(on);
        rail.addView(v, new LinearLayout.LayoutParams(ui.px(44), ui.px(44)));
    }

    /** Its models aren't known: why, and what helps. */
    private void drawMessage() {
        AiAssistantCatalog.Assistant a = side.assistant;
        LinearLayout.LayoutParams below = new LinearLayout.LayoutParams(-2, -2);
        below.topMargin = ui.px(12);
        message.addView(ui.text(a.chatName, 16, ui.text, true));
        String say, button = null;
        if (side.state == AiChat.State.STARTING || side.state == AiChat.State.OFF) {
            say = "Getting its models…";
        } else if (side.state == AiChat.State.SIGN_IN) {
            say = "Sign in to see its models.";
            button = "Sign in";
        } else if (side.state == AiChat.State.FAILED) {
            say = AiRefusal.is(side.assistant.id, side.error) ? AiRefusal.COPILOT : side.error;
            button = "Open";
        } else {
            say = "It chooses the model itself.";
            button = "Use " + a.chatName;
        }
        TextView t = ui.text(say, 14, ui.dim, false);
        t.setMaxLines(6);
        t.setEllipsize(TextUtils.TruncateAt.END);
        t.setPadding(0, ui.px(4), 0, 0);
        message.addView(t);
        if (button != null) message.addView(ui.primary(button, v -> host.picked(a, null)), below);
        if (AiLocalModels.takes(a) && side.state != AiChat.State.STARTING && side.state != AiChat.State.OFF)
            message.addView(ui.button(AiLocalModels.label(activity), ui.text, ui.raise, v -> host.localModels()), below);
    }

    /** Whatever its effort: that alone doesn't draw the list again. */
    private String modelInUse() {
        List<AiModels.Model> models = current.models();
        AiModels.Model m = models == null ? null : AiModels.with(models, current.modelNow());
        return m == null ? String.valueOf(current.modelNow()) : m.values.toString();
    }

    private static boolean chosen(Row r) {
        return r.model != null && r.model.values.contains(r.chat.modelNow());
    }

    private boolean inUse(Row r) {
        return r.chat == current && chosen(r);
    }

    // ---------------------------------------------------------------- effort
    private void drawFoot(boolean show) {
        List<String> values = new ArrayList<>(), names = new ArrayList<>();
        String on = null;
        boolean ofModel = false;
        if (show) {
            AiChat.Choice c = current.effort();
            List<AiModels.Model> models = current.models();
            AiModels.Model m = models == null ? null : AiModels.with(models, current.modelNow());
            if (c != null) {
                for (int i = 0; i < c.values.size(); i++) {
                    String name = AiModels.effortName(c.names.get(i));
                    int at = 0;
                    while (at < names.size() && AiModels.rank(names.get(at)) <= AiModels.rank(name)) at++;
                    names.add(at, name);
                    values.add(at, c.values.get(i));
                }
                on = c.current;
            } else if (m != null) {
                names.addAll(m.levels.keySet());
                values.addAll(m.levels.values());
                on = current.modelNow();
                ofModel = true;
            }
        }
        int at = Math.max(0, values.indexOf(on));
        // The same levels: the knob goes there, unless a finger has it.
        String key = values + "|" + names;
        if (key.equals(foot.getTag())) {
            if (steps != null) steps.set(at);
            return;
        }
        foot.setTag(key);
        foot.removeAllViews();
        steps = null;
        if (values.size() < 2) return;
        foot.addView(ui.line());
        LinearLayout row = new LinearLayout(activity);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(ui.px(14), ui.px(4), ui.px(12), ui.px(4));
        TextView name = ui.text(names.get(at), 14, ui.text, true);
        name.setSingleLine(true);
        row.addView(name, new LinearLayout.LayoutParams(ui.px(76), -2));
        boolean byModel = ofModel;
        steps = new Steps(names, at, name, i -> {
            if (byModel) current.pickModel(values.get(i));
            else current.pickEffort(values.get(i));
        });
        row.addView(steps, new LinearLayout.LayoutParams(0, ui.px(44), 1));
        foot.addView(row);
    }

    private interface Chosen {
        void at(int i);
    }

    /** A track with a stop for each level. The knob is wherever the finger is, and glides to the nearest stop. */
    private final class Steps extends View {
        private final List<String> names;
        private final TextView label;
        private final Chosen chosen;
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final float r = ui.px(13);
        private final boolean still = !android.animation.ValueAnimator.areAnimatorsEnabled();
        /** The level; the last one told; the last one heard back. */
        private int at, sent, known;
        /** In stops: where the knob is, and where it is going. */
        private float pos, goal;
        private float grab;
        private boolean held;
        private long frame;

        Steps(List<String> names, int at, TextView label, Chosen chosen) {
            super(activity);
            this.names = names;
            this.at = sent = known = at;
            pos = goal = at;
            this.label = label;
            this.chosen = chosen;
            setFocusable(true);
            setContentDescription("Effort: " + names.get(at));
        }

        /** What the assistant says it is. */
        void set(int i) {
            if (i == known) return;
            known = i;
            if (held || i == at) return;
            sent = i;
            move(i);
        }

        private float x(float stop) {
            return r + (getWidth() - 2 * r) * stop / (names.size() - 1);
        }

        @Override
        protected void onDraw(Canvas c) {
            long now = android.os.SystemClock.uptimeMillis();
            if (pos != goal) {
                // A share of the way each frame, by time: it follows a goal that moves without ever jumping.
                float passed = frame == 0 ? 16 : Math.min(50, now - frame);
                pos += (goal - pos) * (1 - (float) Math.exp(-passed / (held ? 22 : 55)));
                if (still || Math.abs(goal - pos) < 0.002f) pos = goal;
            }
            frame = pos == goal ? 0 : now;
            float y = getHeight() / 2f, h = ui.px(8), knob = x(pos);
            paint.setColor(ui.wash);
            c.drawRoundRect(0, y - h, getWidth(), y + h, h, h, paint);
            paint.setColor(ui.accent);
            c.drawRoundRect(0, y - h, knob + h, y + h, h, h, paint);
            for (int i = 0; i < names.size(); i++) {
                paint.setColor(i < pos ? 0xb0ffffff : ui.dim);
                c.drawCircle(x(i), y, ui.px(2), paint);
            }
            paint.setColor(ui.accent);
            c.drawCircle(knob, y, r, paint);
            paint.setColor(Color.WHITE);
            c.drawCircle(knob, y, r - ui.px(3), paint);
            if (pos != goal) postInvalidateOnAnimation();
        }

        @SuppressLint("ClickableViewAccessibility")
        @Override
        public boolean onTouchEvent(MotionEvent e) {
            switch (e.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    getParent().requestDisallowInterceptTouchEvent(true);
                    held = true;
                    // Taken by the knob it stays under the same part of the finger.
                    grab = Math.abs(e.getX() - x(pos)) < ui.px(22) ? x(pos) - e.getX() : 0;
                    break;
                case MotionEvent.ACTION_MOVE:
                    break;
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL:
                    held = false;
                    move(at);
                    send();
                    return true;
                default:
                    return true;
            }
            float stop = (e.getX() + grab - r) / (getWidth() - 2 * r) * (names.size() - 1);
            goal = Math.max(0, Math.min(names.size() - 1, stop));
            int near = Math.round(goal);
            if (near != at) {
                name(near);
                performHapticFeedback(android.view.HapticFeedbackConstants.CLOCK_TICK);
            }
            invalidate();
            return true;
        }

        private void name(int i) {
            at = i;
            label.setText(names.get(at));
            setContentDescription("Effort: " + names.get(at));
        }

        private void move(int i) {
            name(Math.max(0, Math.min(names.size() - 1, i)));
            goal = at;
            invalidate();
        }

        private void send() {
            if (at != sent) chosen.at(sent = at);
        }

        // Left and right on a keyboard, and the same for screen readers.
        @Override
        public boolean onKeyDown(int code, android.view.KeyEvent e) {
            int by = code == android.view.KeyEvent.KEYCODE_DPAD_LEFT ? -1 : code == android.view.KeyEvent.KEYCODE_DPAD_RIGHT ? 1 : 0;
            if (by == 0) return super.onKeyDown(code, e);
            move(at + by);
            send();
            return true;
        }

        @Override
        public void onInitializeAccessibilityNodeInfo(AccessibilityNodeInfo info) {
            super.onInitializeAccessibilityNodeInfo(info);
            info.setClassName("android.widget.SeekBar");
            info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_FORWARD);
            info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_BACKWARD);
        }

        @Override
        public boolean performAccessibilityAction(int action, android.os.Bundle args) {
            int by = action == AccessibilityNodeInfo.ACTION_SCROLL_FORWARD ? 1
                    : action == AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD ? -1 : 0;
            if (by == 0) return super.performAccessibilityAction(action, args);
            move(at + by);
            send();
            return true;
        }
    }

    // ---------------------------------------------------------------- the rows
    private final class Rows extends BaseAdapter {
        final List<Row> all = new ArrayList<>();

        @Override public int getCount() { return all.size(); }
        @Override public Object getItem(int i) { return all.get(i); }
        @Override public long getItemId(int i) { return i; }

        private View local() {
            LinearLayout row = new LinearLayout(activity);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setPadding(ui.px(10), 0, ui.px(12), 0);
            row.setMinimumHeight(ui.px(44));
            row.setBackground(ui.pressable(Color.TRANSPARENT));
            ImageView icon = new ImageView(activity);
            icon.setImageResource(R.drawable.ic_ai_server);
            icon.setImageTintList(ColorStateList.valueOf(ui.dim));
            LinearLayout.LayoutParams ip = new LinearLayout.LayoutParams(ui.px(18), ui.px(18));
            ip.rightMargin = ui.px(12);
            row.addView(icon, ip);
            row.addView(ui.text(AiLocalModels.label(activity), 15, ui.text, false));
            row.setOnClickListener(v -> host.localModels());
            return row;
        }

        @Override
        public View getView(int i, View old, ViewGroup parent) {
            Row r = all.get(i);
            if (r.header != null) {
                TextView t = ui.text(r.header, 12, ui.dim, true);
                t.setPadding(ui.px(10), ui.px(i == 0 ? 6 : 14), ui.px(10), ui.px(4));
                return t;
            }
            if (r.chat != null && r.model == null) return local();
            boolean roblox = r.chat == null, on = roblox ? current == null : inUse(r), searching = search.length() > 0;
            LinearLayout row = new LinearLayout(activity);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setPadding(ui.px(10), 0, ui.px(12), 0);
            row.setMinimumHeight(ui.px(44));
            row.setBackground(ui.pressable(on ? ui.raise : Color.TRANSPARENT));
            if (searching) {
                ImageView icon = new ImageView(activity);
                if (roblox) icon.setImageBitmap(studio.icon());
                else icon.setImageResource(r.chat.assistant.icon);
                if (!roblox && r.chat.assistant.tinted) icon.setImageTintList(ColorStateList.valueOf(ui.text));
                LinearLayout.LayoutParams ip = new LinearLayout.LayoutParams(ui.px(18), ui.px(18));
                ip.rightMargin = ui.px(12);
                row.addView(icon, ip);
            }
            TextView name = ui.text(roblox ? ROBLOX : r.model.name, 15, ui.text, false);
            name.setSingleLine(true);
            name.setEllipsize(TextUtils.TruncateAt.MIDDLE);
            row.addView(name, new LinearLayout.LayoutParams(0, -2, 1));
            String note = roblox ? "" : searching ? (r.model.provider.isEmpty() ? r.chat.assistant.chatName : r.model.provider)
                    : r.model.isDefault ? "Default" : "";
            if (!note.isEmpty()) {
                TextView t = ui.text(note, 13, ui.dim, false);
                t.setSingleLine(true);
                t.setMaxWidth(ui.px(130));
                t.setEllipsize(TextUtils.TruncateAt.END);
                t.setPadding(ui.px(8), 0, 0, 0);
                row.addView(t);
            }
            if (on) {
                TextView t = ui.text("✓", 15, ui.text, true);
                t.setPadding(ui.px(10), 0, 0, 0);
                row.addView(t);
            }
            row.setContentDescription(name.getText() + (on ? ", in use" : ""));
            row.setOnClickListener(v -> {
                if (roblox) {
                    host.roblox();
                    return;
                }
                AiModels.Model was = r.chat.models() == null ? null : AiModels.with(r.chat.models(), r.chat.modelNow());
                String level = was == null ? null : was.level(r.chat.modelNow());
                host.picked(r.chat.assistant, on ? r.chat.modelNow() : r.model.value(level));
            });
            return row;
        }
    }
}

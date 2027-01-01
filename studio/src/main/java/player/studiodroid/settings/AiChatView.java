package player.studiodroid.settings;

import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Typeface;
import android.text.Editable;
import android.text.InputType;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import player.studiodroid.R;

import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

import io.noties.markwon.Markwon;
import io.noties.markwon.core.MarkwonTheme;
import io.noties.markwon.AbstractMarkwonPlugin;
import io.noties.markwon.ext.tables.TablePlugin;

/** The chat with one assistant: the same for all of them (AiChat). */
final class AiChatView extends LinearLayout {
    private static final long REDRAW = 80;   // (text streams in faster than it can be read)
    /** What was typed and not sent, whichever model it ends up going to: the tab may be closed meanwhile. */
    private static String draft = "";

    private final Activity activity;
    private final AiChat chat;
    private final Runnable terminal, login, models, accounts;
    private final AiUi ui;
    private final Markwon markwon;
    private final ScrollView scroll;
    private final LinearLayout messages, choices;
    private final EditText input;
    private final ImageView send, mic;
    private final AiContextRing ring;
    /** The model's name, which gives way when the row is full. */
    private TextView modelName;
    private final LinearLayout files, box, under;
    private final HorizontalScrollView fs, hs;
    private final View attach;
    private boolean tight;
    private final View working;
    private final List<Block> shown = new ArrayList<>();
    /** Counts the seconds while it works. */
    private TextView clock;
    private long clockFrom;
    /** Why there is no answer yet. */
    private TextView retrying;
    private final Runnable tick = this::tick;
    private View card;
    private String choicesFor = "";
    private String cardFor = "";
    private boolean queued;
    /** Following the end of the conversation, also while it is laid out again (a table, the keyboard). */
    private boolean toEnd = true;
    private final Runnable redraw = this::draw;

    /** TERMINAL: opens the assistant's terminal instead. LOGIN: its own sign-in there. MODELS: the picker.
     *  ACCOUNTS: the list of them. */
    AiChatView(Activity activity, AiAssistantCatalog.Assistant a, Runnable terminal, Runnable login, Runnable models,
               Runnable accounts) {
        super(activity);
        this.activity = activity;
        this.terminal = terminal;
        this.login = login;
        this.models = models;
        this.accounts = accounts;
        chat = AiChat.of(activity, a);
        ui = new AiUi(activity);
        setOrientation(VERTICAL);
        setBackgroundColor(ui.panel);
        markwon = Markwon.builder(activity).usePlugin(TablePlugin.create(activity)).usePlugin(new AbstractMarkwonPlugin() {
            @Override
            public void configureTheme(MarkwonTheme.Builder b) {
                b.codeBackgroundColor(ui.raise).codeTextColor(ui.text).codeBlockBackgroundColor(ui.raise)
                        .codeTextSize(ui.px(12.5f)).linkColor(0xff5b8cff).headingBreakHeight(0).bulletWidth(ui.px(5))
                        .headingTextSizeMultipliers(new float[] {1.3f, 1.2f, 1.1f, 1, 1, 1});
            }
        }).build();

        scroll = new ScrollView(activity);
        scroll.setFillViewport(true);
        messages = new LinearLayout(activity);
        messages.setOrientation(VERTICAL);
        messages.setPadding(ui.px(16), ui.px(12), ui.px(16), ui.px(12));
        scroll.addView(messages);
        OnLayoutChangeListener follow = (v, l, t, r, b, ol, ot, or, ob) -> {
            if (toEnd && b - t != ob - ot) scroll.post(() -> scroll.scrollTo(0, messages.getHeight()));
        };
        messages.addOnLayoutChangeListener(follow);
        scroll.addOnLayoutChangeListener(follow);
        addView(scroll, new LayoutParams(-1, 0, 1));

        ProgressBar bar = new ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal);
        bar.setIndeterminate(true);
        bar.setIndeterminateTintList(ColorStateList.valueOf(ui.accent));
        working = bar;
        addView(working, new LayoutParams(-1, ui.px(3)));

        box = new LinearLayout(activity);
        box.setOrientation(VERTICAL);
        box.setBackground(ui.round(ui.raise, 14));
        box.setPadding(ui.px(6), ui.px(4), ui.px(6), ui.px(6));
        LayoutParams xp = new LayoutParams(-1, -2);
        xp.setMargins(ui.px(10), ui.px(6), ui.px(10), ui.px(10));
        input = new AiMessageField(activity, () -> {   // (no room to show it above the text)
            if (tight) Toast.makeText(activity, "Picture attached", Toast.LENGTH_SHORT).show();
        });
        // (sideways, Android would otherwise cover the whole app with a text box of its own)
        input.setImeOptions(android.view.inputmethod.EditorInfo.IME_FLAG_NO_EXTRACT_UI
                | android.view.inputmethod.EditorInfo.IME_FLAG_NO_FULLSCREEN);
        input.setBackground(null);
        input.setTextColor(ui.text);
        input.setHintTextColor(ui.dim);
        input.setTextSize(16);
        input.setHint("Message " + a.chatName);
        input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);
        input.setMaxLines(6);
        input.setPadding(ui.px(8), ui.px(8), ui.px(8), ui.px(8));
        input.setText(draft);
        input.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {}
            @Override public void afterTextChanged(Editable s) {
                draft = s.toString();
                drawSend();
            }
        });
        // A real keyboard: Enter sends, Shift+Enter is a new line.
        input.setOnKeyListener((v, code, e) -> {
            if (code != android.view.KeyEvent.KEYCODE_ENTER || e.isShiftPressed()
                    || e.getDevice() == null || e.getDevice().isVirtual()) return false;
            if (e.getAction() == android.view.KeyEvent.ACTION_DOWN && chat.state != AiChat.State.WORKING) submit();
            return true;
        });
        files = new LinearLayout(activity);
        fs = new HorizontalScrollView(activity);
        fs.setHorizontalScrollBarEnabled(false);
        fs.addView(files);
        box.addView(fs, new LayoutParams(-1, -2));
        box.addView(input, new LayoutParams(-1, -2));
        under = new LinearLayout(activity);
        under.setGravity(Gravity.CENTER_VERTICAL);
        attach = icon(R.drawable.ic_ai_new, "Attach", this::attach);
        under.addView(attach, new LayoutParams(ui.px(40), ui.px(40)));
        hs = new HorizontalScrollView(activity) {
            @Override
            protected void onMeasure(int w, int h) {
                fitName(MeasureSpec.getSize(w), h);
                super.onMeasure(w, h);
            }
        };
        hs.setHorizontalScrollBarEnabled(false);
        // (only with a very narrow panel: more to the side)
        hs.setHorizontalFadingEdgeEnabled(true);
        hs.setFadingEdgeLength(ui.px(20));
        choices = new LinearLayout(activity);
        hs.addView(choices);
        under.addView(hs, new LayoutParams(0, -2, 1));
        ring = new AiContextRing(activity, chat);
        under.addView(ring, new LayoutParams(ui.px(36), ui.px(40)));
        mic = icon(R.drawable.ic_ai_mic, "Voice message", v -> record());
        under.addView(mic, new LayoutParams(ui.px(40), ui.px(40)));
        send = icon(R.drawable.ic_ai_send, "Send", v -> {
            if (chat.state == AiChat.State.WORKING) chat.cancel();
            else submit();
        });
        LayoutParams sp = new LayoutParams(ui.px(40), ui.px(40));
        sp.leftMargin = ui.px(4);
        under.addView(send, sp);
        box.addView(under, new LayoutParams(-1, -2));
        addView(box, xp);
        draw();
        if (chat.state == AiChat.State.OFF) chat.start();
        // Back from the terminal, maybe signed in there.
        else if (chat.state == AiChat.State.SIGN_IN && !chat.signingIn) {
            chat.stop();
            chat.start();
        }
    }

    /** A phone held sideways with the keyboard open leaves about 80 dp: then only the text with Send next to it. */
    @Override
    protected void onMeasure(int w, int h) {
        boolean now = MeasureSpec.getMode(h) == MeasureSpec.EXACTLY && ui.tight(MeasureSpec.getSize(h));
        if (now != tight) {
            tight = now;
            box.setOrientation(now ? HORIZONTAL : VERTICAL);
            input.setLayoutParams(new LayoutParams(now ? 0 : -1, -2, now ? 1 : 0));
            input.setMaxLines(now ? 2 : 6);
            under.setLayoutParams(new LayoutParams(now ? -2 : -1, -2));
            for (View v : new View[] {fs, hs, attach}) v.setVisibility(now ? GONE : VISIBLE);
            LayoutParams p = (LayoutParams) box.getLayoutParams();
            p.topMargin = ui.px(now ? 2 : 6);
            p.bottomMargin = ui.px(now ? 4 : 10);
        }
        super.onMeasure(w, h);
    }

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        chat.changed = this::changed;
        AiFiles.changed = this::drawFiles;
        drawFiles();
        changed();
    }

    @Override
    public void onVisibilityAggregated(boolean visible) {
        super.onVisibilityAggregated(visible);
        if (chat != null) chat.shown(visible);
    }

    private void changed() {
        if (queued) return;
        queued = true;
        postDelayed(redraw, REDRAW);
    }

    private void submit() {
        String text = input.getText().toString().trim();
        if ((text.isEmpty() && AiFiles.PENDING.isEmpty()) || !canSend()) return;
        input.setText("");
        chat.prompt(text, AiFiles.take());
        sent();
    }

    private void sent() {
        toEnd = true;
        scroll.scrollTo(0, messages.getHeight());
    }

    private boolean canSend() {
        return AiFiles.coming == 0 && (chat.state == AiChat.State.READY || chat.state == AiChat.State.OFF || chat.state == AiChat.State.FAILED);
    }

    private void drawSend() {
        ring.update();
        boolean stop = chat.state == AiChat.State.WORKING;
        send.setImageResource(stop ? R.drawable.ic_ai_stop : R.drawable.ic_ai_send);
        send.setImageTintList(ColorStateList.valueOf(stop ? ui.text : Color.WHITE));
        send.setContentDescription(stop ? "Stop" : "Send");
        send.setBackground(ui.round(stop ? ui.wash : ui.accent, 20));
        boolean on = stop || (canSend() && (input.getText().toString().trim().length() > 0 || !AiFiles.PENDING.isEmpty()));
        send.setEnabled(on);
        send.setAlpha(on ? 1 : 0.4f);
        boolean recording = AiVoice.recording();
        mic.setVisibility(recording || (chat.hears() && chat.state == AiChat.State.READY) ? VISIBLE : GONE);
        mic.setImageTintList(ColorStateList.valueOf(recording ? Color.WHITE : ui.dim));
        mic.setBackground(ui.pressable(recording ? 0xffd0302a : Color.TRANSPARENT));
        mic.setContentDescription(recording ? "Send voice message" : "Voice message");
        input.setHint(recording ? "Listening… Tap the microphone to send." : "Message " + chat.assistant.chatName);
    }

    private ImageView icon(int image, String name, OnClickListener click) {
        ImageView v = new ImageView(activity);
        v.setImageResource(image);
        v.setImageTintList(ColorStateList.valueOf(ui.dim));
        v.setPadding(ui.px(9), ui.px(9), ui.px(9), ui.px(9));
        v.setBackground(ui.pressable(Color.TRANSPARENT));
        v.setContentDescription(name);
        v.setOnClickListener(click);
        return v;
    }

    // ---------------------------------------------------------------- files and voice
    private void attach(View anchor) {
        boolean copied = AiMessageField.pictureCopied(activity);
        if (!chat.takesImages() && !copied) {   // (or not known yet: then a picture goes as a file)
            pickFiles(false);
            return;
        }
        AiMenu menu = new AiMenu(activity);
        if (copied) menu.add(R.drawable.ic_ai_paste, "Paste picture", () -> AiMessageField.paste(activity));
        if (chat.takesImages()) menu.add(R.drawable.ic_ai_photo, "Photos", () -> pickFiles(true));
        menu.add(R.drawable.ic_ai_file, "Files", () -> pickFiles(false)).show(anchor);
    }

    private void pickFiles(boolean photos) {
        activity.startActivity(new android.content.Intent(activity, AiAttachActivity.class).putExtra(AiAttachActivity.PHOTOS, photos));
    }

    private void record() {
        if (AiVoice.recording()) {
            AiVoice.stop(true);
            return;
        }
        AiVoice.start(activity, got -> {
            if (got != null && isAttachedToWindow() && canSend()) {
                chat.prompt("", java.util.Collections.singletonList(got));
                sent();
            }
            drawSend();
        });
        drawSend();
    }

    private void drawFiles() {
        files.removeAllViews();
        for (AiFiles.Attached a : AiFiles.PENDING) {
            LayoutParams p = new LayoutParams(-2, -2);
            p.setMargins(ui.px(4), ui.px(6), ui.px(4), 0);
            View chip = AiFileCard.waiting(ui, a, () -> AiFiles.drop(a));
            files.addView(chip, p);
        }
        for (int i = 0; i < AiFiles.coming; i++) {
            LayoutParams p = new LayoutParams(-2, -2);
            p.setMargins(ui.px(4), ui.px(6), ui.px(4), 0);
            files.addView(AiFileCard.coming(ui), p);
        }
        drawSend();
    }

    // ---------------------------------------------------------------- drawing
    private void draw() {
        queued = false;
        boolean atEnd = scroll.getScrollY() + scroll.getHeight() >= messages.getHeight() - ui.px(60);
        List<Block> now = blocks();
        for (int i = shown.size() - 1; i >= 0; i--) {
            Object key = shown.get(i).key;
            if (now.stream().noneMatch(x -> x.key.equals(key))) messages.removeView(shown.remove(i).view);
        }
        for (int i = 0; i < now.size(); i++) {
            Block x = now.get(i), old = i < shown.size() ? shown.get(i) : null;
            boolean same = old != null && old.key.equals(x.key);
            if (same && old.look.equals(x.look)) continue;
            if (same && x.item != null && x.item.kind == AiChat.Kind.AGENT) {   // text that grows keeps its view
                markwon.setMarkdown((TextView) old.view, AiVoiceText.shown(x.item.text.toString()));
                old.look = x.look;
                continue;
            }
            if (same) messages.removeView(shown.remove(i).view);
            x.view = x.make.get();
            shown.add(i, x);
            messages.addView(x.view, i);
        }
        tick();
        drawCard();
        drawChoices();
        drawSend();
        boolean busy = chat.state == AiChat.State.STARTING;   // (at work, the steps show it)
        working.setVisibility(busy ? VISIBLE : INVISIBLE);
        toEnd = atEnd;
    }

    // ---------------------------------------------------------------- the steps to an answer
    /** One view in the conversation: a message, a row of tools, what a message took. */
    private static final class Block {
        final Object key;
        /** Drawn again when it changes. */
        String look;
        final AiChat.Item item;
        final java.util.function.Supplier<View> make;
        View view;

        Block(Object key, String look, AiChat.Item item, java.util.function.Supplier<View> make) {
            this.key = key;
            this.look = look;
            this.item = item;
            this.make = make;
        }
    }

    private List<Block> blocks() {
        List<Block> out = new ArrayList<>();
        List<AiChat.Item> all = chat.items;
        for (int i = 0; i < all.size(); ) {
            int end = i + 1;
            while (end < all.size() && all.get(end).kind != AiChat.Kind.USER) end++;
            turn(out, all.subList(i, end), end == all.size() && chat.state == AiChat.State.WORKING);
            i = end;
        }
        return out;
    }

    /** What was said, how long it took, the steps, the answer. */
    private void turn(List<Block> out, List<AiChat.Item> turn, boolean running) {
        AiChat.Item said = turn.get(0);
        int from = 0;
        if (said.kind == AiChat.Kind.USER) {
            out.add(message(said));
            from = 1;
        }
        int answer = turn.size();   // what comes after the last step
        while (answer > from && (turn.get(answer - 1).kind == AiChat.Kind.AGENT || turn.get(answer - 1).kind == AiChat.Kind.ERROR)) answer--;
        boolean steps = answer > from, open = !steps || said.fold == 1 || (said.fold == 0 && (running || answer == turn.size()));
        if (from == 1 && (steps || said.began > 0)) {
            String time = running ? "" : said.ended > 0 ? (said.stopped ? "Stopped after " : "Worked for ") + AiSteps.time(said.ended - said.began) : "Worked";
            out.add(new Block(java.util.Arrays.asList(said, "time"), time + steps + open, null, () -> worked(said, time, steps, open)));
        }
        for (int i = from; i < turn.size(); i++) {
            AiChat.Item item = turn.get(i);
            boolean asks = item.kind == AiChat.Kind.PERMISSION && item.answer == null;
            if (i < answer && !open && !asks) continue;
            if (item.kind == AiChat.Kind.PERMISSION && !asks) continue;   // (the tool shows how it went)
            if (item.kind == AiChat.Kind.THOUGHT) {
                boolean now = running && i == turn.size() - 1;
                out.add(new Block(item, now + "|" + item.ended + "|" + item.open + (item.open ? item.revision : ""), item, () -> thought(item, now)));
            } else if (item.kind == AiChat.Kind.TOOL) {
                List<AiChat.Item> tools = new ArrayList<>();
                StringBuilder look = new StringBuilder().append(item.fold);
                for (; i < turn.size(); i++) {
                    AiChat.Item t = turn.get(i);
                    if (t.kind == AiChat.Kind.PERMISSION && t.answer != null) continue;
                    if (t.kind != AiChat.Kind.TOOL) break;
                    tools.add(t);
                    look.append('|').append(t.revision);
                }
                i--;
                out.add(new Block(item, look.toString(), item, () -> tools(tools)));
            } else {
                out.add(message(item));
            }
        }
        if (running && chat.retryWhy != null)
            out.add(new Block(java.util.Arrays.asList(said, "retry"), chat.retryWhy, null, this::retrying));
    }

    private View retrying() {
        retrying = ui.text("", 14, ui.dim, false);
        retrying.setLayoutParams(below(6));
        return retrying;
    }

    private Block message(AiChat.Item item) {
        if (item.limit || item.kind == AiChat.Kind.AGENT && AiLimits.answer(item.text.toString())) return limit(item);
        return new Block(item, String.valueOf(item.revision), item, () -> view(item));
    }

    private View worked(AiChat.Item said, String time, boolean steps, boolean open) {
        LinearLayout row = step(0, time, false, steps ? open : null, () -> said.fold = open ? -1 : 1);
        row.setLayoutParams(below(6));
        if (time.isEmpty()) {
            clock = (TextView) row.getChildAt(0);
            clockFrom = said.began;
        }
        return row;
    }

    private void tick() {
        removeCallbacks(tick);
        if (chat.state != AiChat.State.WORKING || clock == null) {
            clock = null;
            return;
        }
        clock.setText("Working for " + AiSteps.time(android.os.SystemClock.elapsedRealtime() - clockFrom));
        if (retrying != null && chat.retryWhy != null)
            retrying.setText(AiSteps.retry(chat.retryWhy, chat.retryAt == 0 ? 0 : chat.retryAt - android.os.SystemClock.elapsedRealtime()));
        if (isAttachedToWindow()) postDelayed(tick, 1000);
    }

    private View thought(AiChat.Item item, boolean now) {
        String text = item.text.toString().trim();
        String title = now ? "Thinking" : item.ended > 0 ? "Thought for " + AiSteps.time(item.ended - item.began) : "Thought";
        LinearLayout box = column();
        box.addView(step(R.drawable.ic_ai_think, title, now, text.isEmpty() ? null : item.open, () -> item.open = !item.open));
        if (!item.open || text.isEmpty()) return box;
        TextView t = ui.text(text, 14, ui.dim, false);
        t.setTypeface(Typeface.SANS_SERIF);
        t.setLineSpacing(0, 1.1f);
        box.addView(copyable(t, item), inside());
        return box;
    }

    /** Tools used one after the other: one line, that opens to each of them. */
    private View tools(List<AiChat.Item> tools) {
        AiChat.Item first = tools.get(0), now = null;
        List<String> titles = new ArrayList<>(), kinds = new ArrayList<>();
        int failed = 0;
        for (AiChat.Item t : tools) {
            titles.add(t.text.toString());
            kinds.add(t.tool);
            if ("failed".equals(t.status)) failed++;
            if (!AiChat.finished(t)) now = t;
        }
        boolean one = tools.size() == 1, open = one ? first.open : first.fold == 1;
        boolean more = !one || !first.input.isEmpty() || !first.output.isEmpty();
        LinearLayout box = column();
        LinearLayout head = step(R.drawable.ic_ai_tool, now != null ? AiSteps.title(now.text.toString()) : AiSteps.summary(titles, kinds),
                now != null, more ? open : null, () -> {
                    if (one) first.open = !open;
                    else first.fold = open ? 0 : 1;
                    first.revision++;
                });
        if (now == null) mark(head, failed == 0 ? "✓" : failed == tools.size() ? "✕" : failed + " failed", failed > 0);
        box.addView(head);
        if (open && one) {
            detail(box, first);
        } else if (open) {
            for (AiChat.Item t : tools) {
                LinearLayout row = step(0, AiSteps.title(t.text.toString()), !AiChat.finished(t),
                        t.input.isEmpty() && t.output.isEmpty() ? null : t.open, () -> {
                            t.open = !t.open;
                            first.revision++;
                        });
                if (AiChat.finished(t)) mark(row, "failed".equals(t.status) ? "✕" : "✓", "failed".equals(t.status));
                LayoutParams p = inside();
                p.topMargin = 0;
                box.addView(row, p);
                if (t.open) detail(box, t);
            }
        }
        for (AiChat.Item t : tools) {
            if (t.image == null) continue;
            ImageView v = new ImageView(activity);
            v.setImageBitmap(t.image);
            v.setAdjustViewBounds(true);
            v.setMaxHeight(ui.px(260));
            v.setScaleType(ImageView.ScaleType.FIT_START);
            box.addView(v, inside());
        }
        return box;
    }

    private void detail(LinearLayout box, AiChat.Item t) {
        if (!t.input.isEmpty()) box.addView(code(t.input), inside());
        if (!t.output.isEmpty()) box.addView(code(t.output), inside());
    }

    private LinearLayout column() {
        LinearLayout box = new LinearLayout(activity);
        box.setOrientation(VERTICAL);
        box.setLayoutParams(below(2));
        return box;
    }

    /** Under a step's title, past its icon. */
    private LayoutParams inside() {
        LayoutParams p = below(4);
        p.leftMargin = ui.px(26);
        return p;
    }

    /** ICON 0: none. NOW: it is at it. OPEN null: there is nothing more to show. */
    private LinearLayout step(int icon, String title, boolean now, Boolean open, Runnable toggle) {
        TextView t = ui.text(title, 14, ui.dim, false);
        // As wide as its words, and a long one gives way to what follows it.
        LinearLayout row = new LinearLayout(activity) {
            @Override
            protected void onMeasure(int w, int h) {
                super.onMeasure(MeasureSpec.UNSPECIFIED, h);
                int most = Math.max(0, MeasureSpec.getSize(w) - getMeasuredWidth() + t.getMeasuredWidth());
                int need = (int) Math.ceil(t.getPaint().measureText(t.getText().toString())) + 1;
                if (need > most || t.getMaxWidth() < need) t.setMaxWidth(Math.min(need, most));
                super.onMeasure(w, h);
            }
        };
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setMinimumHeight(ui.px(36));
        if (icon != 0) {
            ImageView v = new ImageView(activity);
            v.setImageResource(icon);
            v.setImageTintList(ColorStateList.valueOf(ui.dim));
            LayoutParams p = new LayoutParams(ui.px(18), ui.px(18));
            p.rightMargin = ui.px(8);
            row.addView(v, p);
        }
        t.setSingleLine(true);
        t.setEllipsize(TextUtils.TruncateAt.END);
        row.addView(t, new LayoutParams(-2, -2));
        if (now) {
            android.view.animation.AlphaAnimation a = new android.view.animation.AlphaAnimation(1, 0.4f);
            a.setDuration(700);
            a.setRepeatMode(android.view.animation.Animation.REVERSE);
            a.setRepeatCount(android.view.animation.Animation.INFINITE);
            t.startAnimation(a);
        }
        if (open == null) return row;
        ImageView v = new ImageView(activity);
        v.setImageResource(R.drawable.ic_ai_open);
        v.setImageTintList(ColorStateList.valueOf(ui.dim));
        v.setRotation(open ? 90 : 0);
        LayoutParams p = new LayoutParams(ui.px(16), ui.px(16));
        p.leftMargin = ui.px(4);
        row.addView(v, p);
        row.setBackground(ui.pressable(Color.TRANSPARENT));
        row.setContentDescription(title.isEmpty() ? "Steps" : title + (open ? ", open" : ", closed"));
        row.setOnClickListener(x -> {
            toggle.run();
            draw();
            toEnd = false;
        });
        return row;
    }

    /** How it went, right after the title. */
    private void mark(LinearLayout row, String how, boolean failed) {
        TextView t = ui.text(how, 13, failed ? ui.bad : ui.good, true);
        t.setPadding(ui.px(8), 0, ui.px(2), 0);
        int at = 0;
        while (!(row.getChildAt(at) instanceof TextView)) at++;
        row.addView(t, at + 1);
    }

    private LayoutParams below(int top) {
        LayoutParams p = new LayoutParams(-1, -2);
        p.topMargin = ui.px(top);
        return p;
    }

    private View view(AiChat.Item item) {
        switch (item.kind) {
            case USER: {
                TextView t = ui.text(AiVoiceText.asked(item.text.toString()).trim(), 15, ui.text, false);
                t.setBackground(ui.round(ui.wash, 14));
                t.setPadding(ui.px(14), ui.px(9), ui.px(14), ui.px(9));
                LayoutParams p = new LayoutParams(-2, -2);
                p.gravity = Gravity.END;
                p.setMargins(ui.px(40), ui.px(14), 0, ui.px(4));
                t.setLayoutParams(p);
                if (item.files.isEmpty()) return copyable(t, item);
                LinearLayout all = new LinearLayout(activity);
                all.setOrientation(VERTICAL);
                all.setLayoutParams(below(14));
                for (AiFiles.Attached a : item.files) {
                    LayoutParams fp = new LayoutParams(-2, -2);
                    fp.gravity = Gravity.END;
                    fp.topMargin = ui.px(6);
                    all.addView(AiFileCard.sent(ui, a), fp);
                }
                p.topMargin = ui.px(6);
                if (item.text.length() > 0) all.addView(copyable(t, item));
                return all;
            }
            case AGENT: {
                TextView t = ui.text("", 15, ui.text, false);
                t.setTypeface(Typeface.SANS_SERIF);
                t.setLineSpacing(0, 1.12f);
                markwon.setMarkdown(t, AiVoiceText.shown(item.text.toString()));
                t.setLayoutParams(below(10));
                return copyable(t, item);
            }
            case PLAN: {
                TextView t = ui.text(item.text, 14, ui.text, false);
                t.setBackground(ui.round(ui.raise, 10));
                t.setPadding(ui.px(12), ui.px(10), ui.px(12), ui.px(10));
                t.setLineSpacing(ui.px(3), 1);
                t.setLayoutParams(below(10));
                return t;
            }
            case PERMISSION: return permission(item);
            default: {
                TextView t = ui.text(item.text, 14, ui.bad, false);
                t.setLayoutParams(below(10));
                return copyable(t, item);
            }
        }
    }

    /** The account's plan is used up. Said a while ago, or the last thing here: then also what to do about it. */
    private Block limit(AiChat.Item item) {
        List<AiChat.Item> all = chat.items;
        AiAccounts.Account now = AiAccounts.current(chat.assistant);
        boolean still = item == all.get(all.size() - 1) && chat.state == AiChat.State.READY && AiAccounts.takes(chat.assistant)
                && AiAccounts.of(chat.assistant) != null && (item.limit || now != null && now.full > System.currentTimeMillis());
        AiAccounts.Account to = still && chat.canGoOn() ? AiAccounts.next(chat.assistant, 100) : null;
        return new Block(java.util.Arrays.asList(item, "limit"), item.revision + "|" + still + "|" + (to == null ? "" : to.id + to.title()), null,
                () -> limit(item, still, to));
    }

    private View limit(AiChat.Item item, boolean still, AiAccounts.Account to) {
        String[] says = AiLimits.notice(item.text.toString(), java.util.TimeZone.getDefault().getID());
        LinearLayout box = new LinearLayout(activity);
        box.setOrientation(VERTICAL);
        box.setPadding(ui.px(12), ui.px(11), ui.px(12), ui.px(still ? 12 : 11));
        box.setBackground(ui.round(ui.raise, 12));
        box.setLayoutParams(below(10));
        LinearLayout row = new LinearLayout(activity);
        ImageView clock = new ImageView(activity);
        clock.setImageResource(R.drawable.ic_ai_limit);
        clock.setColorFilter(AiUi.WARN);
        LayoutParams cp = new LayoutParams(ui.px(20), ui.px(20));
        cp.rightMargin = ui.px(10);
        row.addView(clock, cp);
        LinearLayout words = new LinearLayout(activity);
        words.setOrientation(VERTICAL);
        words.addView(ui.text(says[0], 15, ui.text, true));
        if (!says[1].isEmpty()) {
            TextView more = ui.text(says[1], 13.5f, ui.dim, false);
            more.setPadding(0, ui.px(2), 0, 0);
            words.addView(more);
        }
        row.addView(words, new LayoutParams(0, -2, 1));
        box.addView(row);
        box.setOnLongClickListener(v -> copy(item));
        if (!still) return box;
        LinearLayout act = new LinearLayout(activity);
        TextView all = ui.button("Accounts", ui.text, ui.wash, v -> accounts.run());
        if (to != null) {
            TextView go = ui.primary("Continue as " + brief(to), v -> {
                if (chat.state == AiChat.State.READY) use(to, true);
            });
            go.setMaxLines(1);
            go.setEllipsize(TextUtils.TruncateAt.MIDDLE);
            all.measure(0, 0);
            go.setMaxWidth(Math.max(ui.px(150), messages.getWidth() - messages.getPaddingLeft() - messages.getPaddingRight()
                    - all.getMeasuredWidth() - ui.px(32)));
            LayoutParams p = new LayoutParams(-2, -2);
            p.rightMargin = ui.px(8);
            act.addView(go, p);
        }
        act.addView(all);
        LayoutParams ap = new LayoutParams(-1, -2);
        ap.topMargin = ui.px(12);
        box.addView(act, ap);
        return box;
    }

    /** An address without what comes after the @, if that still says which one. */
    private String brief(AiAccounts.Account to) {
        String s = to.title();
        int at = s.indexOf('@');
        if (at <= 0) return s;
        for (AiAccounts.Account x : AiAccounts.of(chat.assistant)) if (x != to && x.title().startsWith(s.substring(0, at + 1))) return s;
        return s.substring(0, at);
    }

    private void use(AiAccounts.Account to, boolean goOn) {
        chat.changeAccount(goOn, why -> {
            if (why != null) Toast.makeText(activity, why, Toast.LENGTH_LONG).show();
        }, "switch", chat.assistant.binary, to.id);
    }

    private TextView copyable(TextView t, AiChat.Item item) {
        t.setOnLongClickListener(v -> copy(item));
        return t;
    }

    private boolean copy(AiChat.Item item) {
        ClipboardManager c = (ClipboardManager) activity.getSystemService(Context.CLIPBOARD_SERVICE);
        if (c != null) c.setPrimaryClip(ClipData.newPlainText("message", AiVoiceText.shown(item.text.toString())));
        Toast.makeText(activity, "Copied", Toast.LENGTH_SHORT).show();
        return true;
    }

    private TextView code(String s) {
        TextView t = ui.text(s, 12, ui.text, false);
        t.setTypeface(Typeface.MONOSPACE);
        t.setBackground(ui.round(ui.raise, 8));
        t.setPadding(ui.px(10), ui.px(8), ui.px(10), ui.px(8));
        return t;
    }

    private View permission(AiChat.Item item) {
        LinearLayout box = new LinearLayout(activity);
        box.setOrientation(VERTICAL);
        box.setLayoutParams(below(10));
        box.setPadding(ui.px(12), ui.px(10), ui.px(12), ui.px(12));
        android.graphics.drawable.GradientDrawable d = ui.round(ui.panel, 10);
        d.setStroke(ui.px(1), ui.accent);
        box.setBackground(d);
        box.addView(ui.text(item.text, 15, ui.text, true));
        if (!item.input.isEmpty()) {
            TextView code = code(item.input);
            code.setMaxLines(14);
            code.setEllipsize(TextUtils.TruncateAt.END);
            code.setOnClickListener(v -> code.setMaxLines(code.getMaxLines() == 14 ? Integer.MAX_VALUE : 14));
            box.addView(code, below(8));
        } else {   // (OpenCode sends what it is about to run only afterwards)
            box.addView(ui.text(chat.assistant.chatName + " doesn't say what exactly it will do.", 13, ui.dim, false), below(4));
        }
        // Side by side at the right, "Allow once" last; under each other when an assistant's own words are too long.
        List<JSONObject> options = new ArrayList<>();
        for (int i = item.options.length() - 1; i >= 0; i--)
            if (item.options.optJSONObject(i) != null) options.add(item.options.optJSONObject(i));
        options.sort((x, y) -> Boolean.compare(once(x), once(y)));
        LinearLayout row = new LinearLayout(activity) {
            @Override
            protected void onMeasure(int w, int h) {
                int wide = 0;
                for (int i = 0; i < getChildCount(); i++) {
                    getChildAt(i).measure(MeasureSpec.UNSPECIFIED, MeasureSpec.UNSPECIFIED);
                    wide += getChildAt(i).getMeasuredWidth() + ui.px(8);
                }
                int way = wide <= MeasureSpec.getSize(w) ? HORIZONTAL : VERTICAL;
                if (way != getOrientation()) setOrientation(way);
                super.onMeasure(w, h);
            }
        };
        row.setGravity(Gravity.END);
        for (JSONObject o : options) {
            LayoutParams p = new LayoutParams(-2, -2);
            p.setMargins(ui.px(8), ui.px(8), 0, 0);
            row.addView(ui.button(o.optString("name"), once(o) ? Color.WHITE : ui.text, once(o) ? ui.accent : ui.raise,
                    v -> chat.answer(item, o)), p);
        }
        box.addView(row, new LayoutParams(-1, -2));
        return box;
    }

    private static boolean once(JSONObject option) {
        return "allow_once".equals(option.optString("kind"));
    }

    /** Below the messages: what has to be done before the chat goes on. */
    private void drawCard() {
        boolean wanted = chat.state == AiChat.State.SIGN_IN || chat.state == AiChat.State.FAILED;
        String now = !wanted ? "" : chat.state + "|" + chat.signingIn + "|" + chat.error + "|" + chat.signIns + "|" + chat.hasKey() + "|" + others().size();
        if (card != null && !now.equals(cardFor)) {
            messages.removeView(card);
            card = null;
        }
        if (!wanted) {
            cardFor = "";
            return;
        }
        if (card == null) {
            LinearLayout box = new LinearLayout(activity);
            box.setOrientation(VERTICAL);
            box.setLayoutParams(below(16));
            if (chat.state == AiChat.State.FAILED) failed(box);
            else {
                signIn(box);
                if (!chat.signingIn) others(box);
            }
            card = box;
            messages.addView(card);
        }
        cardFor = now;
    }

    /** Accounts to go back to instead of signing in. */
    private List<AiAccounts.Account> others() {
        List<AiAccounts.Account> found = new ArrayList<>();
        if (AiAccounts.of(chat.assistant) != null)
            for (AiAccounts.Account x : AiAccounts.of(chat.assistant)) if (x.ready && !x.current) found.add(x);
        return found;
    }

    private void others(LinearLayout box) {
        List<AiAccounts.Account> all = others();
        if (all.isEmpty()) return;
        box.addView(ui.text("Or go on with", 13, ui.dim, false), below(16));
        for (AiAccounts.Account x : all) {
            TextView b = ui.button(x.title(), ui.text, ui.raise, v -> use(x, false));
            b.setMaxLines(1);
            b.setEllipsize(TextUtils.TruncateAt.MIDDLE);
            box.addView(b, below(8));
        }
    }

    /** Signed in, but the account may not use it: what to check, instead of only GitHub's 403. */
    private void refused(LinearLayout box) {
        box.addView(ui.text(AiRefusal.COPILOT, 17, ui.text, true));
        box.addView(ui.text(AiRefusal.COPILOT_HELP, 14, ui.dim, false), below(6));
        LinearLayout row = new LinearLayout(activity);
        row.addView(ui.primary("Copilot settings", v -> {
            try {
                activity.startActivity(new android.content.Intent(android.content.Intent.ACTION_VIEW,
                        android.net.Uri.parse(AiRefusal.COPILOT_SETTINGS)));
            } catch (android.content.ActivityNotFoundException e) {
                android.widget.Toast.makeText(activity, AiRefusal.COPILOT_SETTINGS, android.widget.Toast.LENGTH_LONG).show();
            }
        }));
        LayoutParams p = new LayoutParams(-2, -2);
        p.leftMargin = ui.px(8);
        row.addView(ui.button("Try again", ui.text, ui.raise, v -> chat.start()), p);
        box.addView(row, below(12));
        LayoutParams wide = below(8);
        wide.width = -2;
        box.addView(ui.button("Use another account", ui.text, ui.raise, v -> login.run()), wide);
        TextView said = ui.text("GitHub's answer: " + chat.error.trim(), 12, ui.dim, false);
        said.setTextIsSelectable(true);
        box.addView(said, below(12));
    }

    private void failed(LinearLayout box) {
        if (AiRefusal.is(chat.assistant.id, chat.error)) {
            refused(box);
            return;
        }
        TextView t = ui.text(chat.error, 14, ui.bad, false);
        t.setTextIsSelectable(true);
        box.addView(t);
        LinearLayout row = new LinearLayout(activity);
        row.addView(ui.primary("Try again", v -> chat.start()));
        LayoutParams p = new LayoutParams(-2, -2);
        p.leftMargin = ui.px(8);
        row.addView(ui.button("Open terminal", ui.text, ui.raise, v -> terminal.run()), p);
        box.addView(row, below(12));
        if (chat.hasKey()) box.addView(keyButton("Change API key", null, true), below(8));
    }

    private void signIn(LinearLayout box) {
        AiAssistantCatalog.Assistant a = chat.assistant;
        box.addView(ui.text((a.group == AiAssistantCatalog.Group.MORE_SETUP ? "Set up " : "Sign in to ") + a.chatName, 17, ui.text, true));
        if (chat.signingIn) {
            box.addView(ui.text("Finish in your browser, then come back here.", 14, ui.dim, false), below(6));
            box.addView(ui.button("Cancel", ui.text, ui.raise, v -> {
                chat.stop();
                chat.start();
            }), below(12));
            return;
        }
        if (!chat.error.isEmpty()) box.addView(ui.text(chat.error, 14, ui.bad, false), below(6));
        if (a.id.equals("claude")) {   // (Claude Code signs in, not this app)
            box.addView(ui.text("With your Claude account, in your browser. Claude Code does this itself.", 14, ui.dim, false), below(6));
            box.addView(ui.primary("Sign in with Claude", v -> login.run()), below(12));
            box.addView(keyButton("Use an API key", null, false), below(8));
            return;
        }
        String how = AiAssistantCatalog.signInHow(a);
        if (how != null) {   // (its own command, on a terminal: AiAssistantHubView.signIn)
            box.addView(ui.text(how, 14, ui.dim, false), below(6));
            boolean setup = a.group == AiAssistantCatalog.Group.MORE_SETUP;
            box.addView(ui.primary(setup ? "Choose a provider" : "Sign in", v -> login.run()), below(12));
            return;
        }
        boolean first = true;
        for (JSONObject m : ordered(chat.signIns)) {
            String id = m.optString("id"), name = m.optString("name");
            View b;
            if (id.contains("api-key")) {
                b = keyButton("Use an API key", m, false);
            } else if (!a.id.equals("codex") && !a.id.equals("agy")) {
                b = ui.button("Sign in in the terminal", first ? Color.WHITE : ui.text, first ? ui.accent : ui.raise, v -> terminal.run());
            } else {
                // ("ChatGPT", but also "Continue with Google")
                b = ui.button(name.contains(" with ") ? name : "Sign in with " + name, first ? Color.WHITE : ui.text,
                        first ? ui.accent : ui.raise, v -> chat.signIn(m, null));
            }
            box.addView(b, below(first ? 12 : 8));
            first = false;
        }
        if (first) box.addView(ui.primary("Open terminal", v -> terminal.run()), below(12));
    }

    /** Accounts before API keys. */
    private static List<JSONObject> ordered(org.json.JSONArray methods) {
        List<JSONObject> accounts = new ArrayList<>(), keys = new ArrayList<>();
        for (int i = 0; i < methods.length(); i++) {
            JSONObject m = methods.optJSONObject(i);
            if (m != null) (m.optString("id").contains("api-key") ? keys : accounts).add(m);
        }
        accounts.addAll(keys);
        return accounts;
    }

    /** METHOD null: the key goes to the assistant when it starts. */
    private TextView keyButton(String label, JSONObject method, boolean main) {
        return ui.button(label, main ? Color.WHITE : ui.text, main ? ui.accent : ui.raise, v -> {
            EditText key = new EditText(activity);
            key.setImeOptions(android.view.inputmethod.EditorInfo.IME_FLAG_NO_EXTRACT_UI
                    | android.view.inputmethod.EditorInfo.IME_FLAG_NO_FULLSCREEN);
            key.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
            key.setHint("Paste it here");
            key.setTextColor(ui.text);
            key.setHintTextColor(ui.dim);
            key.setTextSize(15);
            key.setBackground(ui.round(ui.raise, 10));
            key.setPadding(ui.px(12), ui.px(12), ui.px(12), ui.px(12));
            ui.card(chat.assistant.maker + " API key", key, "Save", () -> {
                String k = key.getText().toString().trim();
                if (k.isEmpty()) return;
                if (method != null) {
                    chat.signIn(method, k);
                } else {
                    chat.saveKey(k);
                    chat.stop();
                    chat.start();
                }
            });
            key.requestFocus();
        });
    }

    /** The model, with its effort, then whatever else the assistant lets one choose. */
    private void drawChoices() {
        AiAssistantCatalog.Assistant a = chat.assistant;
        String value = chat.modelNow(), name = a.chatName, level = null;
        List<AiModels.Model> all = value == null ? null : chat.models();
        AiModels.Model m = all == null ? null : AiModels.with(all, value);
        if (m != null) {
            name = m.name;
            level = m.level(value);
        }
        AiChat.Choice effort = chat.effort();
        if (effort != null) level = AiModels.effortName(effort.currentName());
        if (level != null && level.equalsIgnoreCase("default")) level = null;
        StringBuilder now = new StringBuilder(name + "|" + level);
        for (AiChat.Choice c : chat.choices) now.append('|').append(c.label()).append(c.values);
        if (now.toString().equals(choicesFor)) return;   // (a tap on one isn't lost while text streams in)
        choicesFor = now.toString();

        choices.removeAllViews();
        LinearLayout model = new LinearLayout(activity);
        model.setGravity(Gravity.CENTER_VERTICAL);
        model.setPadding(ui.px(8), 0, ui.px(8), 0);
        model.setBackground(ui.pressable(Color.TRANSPARENT));
        ImageView icon = new ImageView(activity);
        icon.setImageResource(a.icon);
        if (a.tinted) icon.setImageTintList(ColorStateList.valueOf(ui.text));
        model.addView(icon, new LayoutParams(ui.px(17), ui.px(17)));
        TextView t = modelName = chip(name, ui.text);
        t.setPadding(ui.px(8), 0, 0, 0);
        model.addView(t);
        if (level != null) {
            TextView l = chip(level, ui.dim);
            l.setPadding(ui.px(6), 0, 0, 0);
            model.addView(l);
        }
        TextView down = chip("▾", ui.dim);
        down.setPadding(ui.px(5), 0, 0, 0);
        model.addView(down);
        model.setContentDescription("Model: " + name + (level == null ? "" : ", " + level) + ", " + a.chatName);
        model.setOnClickListener(v -> models.run());
        choices.addView(model, new ViewGroup.LayoutParams(-2, ui.px(40)));

        for (AiChat.Choice c : chat.choices) {
            if (c == chat.model() || c == effort) continue;
            String label = c.label();   // ("build")
            TextView v = chip(label.substring(0, 1).toUpperCase(java.util.Locale.ROOT) + label.substring(1), ui.dim);
            v.setPadding(ui.px(8), 0, ui.px(8), 0);
            v.setContentDescription(c.name + ": " + c.currentName());
            v.setBackground(ui.pressable(Color.TRANSPARENT));
            v.setOnClickListener(x -> {
                AiMenu menu = new AiMenu(activity).title(c.name);
                for (int i = 0; i < c.values.size(); i++) {
                    String to = c.values.get(i), n = c.names.get(i);
                    menu.choice(0, n.isEmpty() ? to : n.substring(0, 1).toUpperCase(java.util.Locale.ROOT) + n.substring(1),
                            c.notes.get(i), to.equals(c.current), () -> {
                                if (!to.equals(c.current)) chat.choose(c, to);
                            });
                }
                menu.show(v);
            });
            choices.addView(v, new ViewGroup.LayoutParams(-2, ui.px(40)));
        }
    }

    /** The model's name as long as there is room for it next to the others. */
    private void fitName(int room, int h) {
        if (modelName == null || room == 0) return;
        choices.measure(MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED), h);
        int others = choices.getMeasuredWidth() - modelName.getMeasuredWidth();
        int most = Math.max(ui.px(70), Math.min(ui.px(170), room - others));
        if (most != modelName.getMaxWidth()) modelName.setMaxWidth(most);
    }

    private TextView chip(String s, int color) {
        TextView t = ui.text(s, 13, color, false);
        t.setGravity(Gravity.CENTER);
        t.setMaxWidth(ui.px(170));
        t.setSingleLine(true);
        t.setEllipsize(TextUtils.TruncateAt.MIDDLE);
        return t;
    }

    @Override
    protected void onWindowVisibilityChanged(int visibility) {
        super.onWindowVisibilityChanged(visibility);
        if (visibility != VISIBLE) AiVoice.stop(false);   // (never listens from the background)
    }

    @Override
    protected void onDetachedFromWindow() {
        AiVoice.stop(false);
        removeCallbacks(tick);
        super.onDetachedFromWindow();
    }
}

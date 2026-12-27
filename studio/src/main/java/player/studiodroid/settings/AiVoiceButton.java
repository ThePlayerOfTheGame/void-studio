package player.studiodroid.settings;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.os.SystemClock;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import player.studiodroid.R;

/** Voice mode: the assistant's icon floats over Studio. A tap starts talking, the next ones mute and unmute; beside it
 *  is what was said, for as long as it matters. Can be dragged anywhere. Lets touches through everywhere else. */
@SuppressLint("ViewConstructor")
final class AiVoiceButton extends FrameLayout {
    private static final int SIZE = 72, CARD = 264, OVER_BOX = 150;
    private static final long LINGER = 7000;
    /** Where it was left, as parts of the room: the bars change it. At first in the corner, over the Output. */
    private static float atX = 1, atY = 1;

    private final Activity activity;
    private final AiChat chat;
    private final Runnable openChat;
    private final AiUi ui;
    private final AiVoiceTalk talk;
    private final AiVoiceIcon icon;
    private final LinearLayout card;
    private final LinearLayout choices;
    private final TextView line, answer;
    private final ScrollView scroll;
    private final ImageView sound, stop;
    private final TextView[] actions = new TextView[2];
    private String last = "";
    private long until;
    private boolean queued, chatBeside;
    private final Runnable draw = this::draw;
    private final Runnable listener;

    AiVoiceButton(Activity activity, AiAssistantCatalog.Assistant a, Runnable openChat) {
        super(activity);
        this.activity = activity;
        this.openChat = openChat;
        chat = AiChat.of(activity, a);
        ui = new AiUi(activity);
        talk = new AiVoiceTalk(activity, chat, this::soon);
        listener = () -> {
            talk.chatChanged();
            soon();
        };

        card = new LinearLayout(activity);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setClickable(true);
        card.setPadding(ui.px(12), ui.px(1), ui.px(3), ui.px(1));
        GradientDrawable d = ui.round(ui.panel, 17);
        d.setStroke(Math.max(1, ui.px(1)), ui.line);
        card.setBackground(d);
        LinearLayout top = new LinearLayout(activity);
        top.setGravity(Gravity.CENTER_VERTICAL);
        line = ui.text("", 12.5f, ui.dim, false);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, -2, 1);
        lp.rightMargin = ui.px(6);
        top.addView(line, lp);
        stop = small(R.drawable.ic_ai_stop, "Stop", v -> chat.cancel());
        stop.setImageTintList(ColorStateList.valueOf(ui.text));
        sound = small(R.drawable.ic_ai_sound, "", v -> talk.setSilent(!talk.silent()));
        for (ImageView v : new ImageView[] {stop, sound, small(R.drawable.ic_ai_chat, "Open chat", v -> openChat.run()),
                small(R.drawable.ic_ai_close, "End the conversation", v -> {
                    until = 0;
                    talk.end();
                })}) top.addView(v, new LinearLayout.LayoutParams(ui.px(32), ui.px(32)));
        card.addView(top, new LinearLayout.LayoutParams(-1, -2));
        answer = ui.text("", 14, ui.text, false);
        answer.setPadding(0, 0, ui.px(9), ui.px(8));
        scroll = new ScrollView(activity) {
            @Override
            protected void onMeasure(int w, int h) {
                super.onMeasure(w, MeasureSpec.makeMeasureSpec(ui.px(120), MeasureSpec.AT_MOST));
            }
        };
        scroll.addView(answer);
        card.addView(scroll, new LinearLayout.LayoutParams(-2, -2));
        choices = new LinearLayout(activity);
        choices.setPadding(0, 0, ui.px(6), ui.px(7));
        for (int i = 1; i >= 0; i--) {
            actions[i] = ui.button("", i == 0 ? Color.WHITE : ui.text, i == 0 ? ui.accent : ui.raise, null);
            actions[i].setTextSize(13);
            actions[i].setMinHeight(ui.px(34));
            LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(-2, ui.px(34));
            p.leftMargin = i == 0 ? ui.px(6) : 0;
            choices.addView(actions[i], p);
        }
        LinearLayout.LayoutParams cp = new LinearLayout.LayoutParams(-2, -2);
        cp.gravity = Gravity.END;
        card.addView(choices, cp);
        addView(card, new LayoutParams(-2, -2));

        icon = new AiVoiceIcon(activity, a);
        icon.setOnClickListener(v -> tap());
        icon.setOnTouchListener(new Drag());
        addView(icon, new LayoutParams(ui.px(SIZE), ui.px(SIZE)));
        draw();
    }

    private ImageView small(int image, String name, OnClickListener click) {
        ImageView v = new ImageView(activity);
        v.setImageResource(image);
        v.setImageTintList(ColorStateList.valueOf(ui.dim));
        v.setPadding(ui.px(8), ui.px(8), ui.px(8), ui.px(8));
        v.setBackground(ui.pressable(Color.TRANSPARENT));
        v.setContentDescription(name);
        v.setOnClickListener(click);
        return v;
    }

    boolean talking() {
        return talk.active();
    }

    /** The chat itself is on screen: only the icon then, which shows that the microphone is on. */
    void chatBeside(boolean on) {
        if (chatBeside == on) return;
        chatBeside = on;
        draw();
    }

    private void tap() {
        if (talk.state() == AiVoiceTalk.State.SIGN_IN) {
            openChat.run();
            return;
        }
        until = SystemClock.uptimeMillis() + LINGER;
        if (talk.state() == AiVoiceTalk.State.ASKING) draw();
        else talk.tap();
    }

    private void soon() {
        if (queued) return;
        queued = true;
        postDelayed(draw, 40);
    }

    private void draw() {
        queued = false;
        removeCallbacks(draw);
        AiVoiceTalk.State s = talk.state();
        icon.show(s, talk.muted(), talk.level);
        icon.setContentDescription(chat.assistant.chatName + ", voice: " + AiVoiceIcon.name(s) + ". " + AiVoiceIcon.tap(s, talk.muted()));
        AiChat.Item tool = chat.toolNow(), ask = null;
        for (AiChat.Item it : chat.items) if (it.kind == AiChat.Kind.PERMISSION && it.answer == null) ask = it;

        // One line on top: what was said, or what is going on where that says more. The icon shows the rest.
        String told = AiVoiceIcon.name(s), reply = talk.answer;
        boolean words = !talk.asked.isEmpty() && (s == AiVoiceTalk.State.HEARING || s == AiVoiceTalk.State.LISTENING
                || s == AiVoiceTalk.State.LOADING || s == AiVoiceTalk.State.SPEAKING || s == AiVoiceTalk.State.MUTED && !talk.sleeping());
        if (words) told = talk.asked;
        else if (s == AiVoiceTalk.State.WORKING && tool != null) told = AiSteps.title(tool.text.toString());
        else if (s == AiVoiceTalk.State.MUTED && talk.sleeping()) reply = "The microphone went off after a quiet moment. Tap to go on.";
        else if (s == AiVoiceTalk.State.ASKING && ask != null) reply = AiSteps.title(ask.text.toString());
        else if (s == AiVoiceTalk.State.SIGN_IN) reply = "Open the chat to sign in to " + chat.assistant.chatName + ".";
        else if (s == AiVoiceTalk.State.ERROR) reply = talk.problem != null ? talk.problem : chat.error;
        if (reply == null) reply = "";
        boolean hearing = words && s == AiVoiceTalk.State.HEARING;   // (the newest words, as they come)
        line.setMaxLines(hearing ? 3 : 1);
        line.setEllipsize(hearing ? TextUtils.TruncateAt.START : TextUtils.TruncateAt.END);
        line.setTextColor(hearing ? ui.text : ui.dim);
        line.setText(told);
        answer.setText(reply);
        scroll.setVisibility(reply.isEmpty() ? GONE : VISIBLE);
        sound.setImageResource(talk.silent() ? R.drawable.ic_ai_sound_off : R.drawable.ic_ai_sound);
        sound.setContentDescription(talk.silent() ? "Read answers aloud" : "Don't read answers aloud");
        actions[0].setVisibility(GONE);
        actions[1].setVisibility(GONE);
        choices.setVisibility(s == AiVoiceTalk.State.ASKING && ask != null ? VISIBLE : GONE);
        if (s == AiVoiceTalk.State.ASKING && ask != null) {
            AiChat.Item item = ask;
            for (int i = 0; i < item.options.length(); i++) {
                org.json.JSONObject o = item.options.optJSONObject(i);
                int at = o == null ? -1 : "allow_once".equals(o.optString("kind")) ? 0 : "reject_once".equals(o.optString("kind")) ? 1 : -1;
                if (at < 0) continue;
                actions[at].setText(o.optString("name"));
                actions[at].setOnClickListener(v -> chat.answer(item, o));
                actions[at].setVisibility(VISIBLE);
            }
        }
        stop.setVisibility(s == AiVoiceTalk.State.THINKING || s == AiVoiceTalk.State.WORKING ? VISIBLE : GONE);

        // Out of the way again once there is nothing new to read.
        long now = SystemClock.uptimeMillis();
        String all = (s == AiVoiceTalk.State.LISTENING || s == AiVoiceTalk.State.LOADING ? "" : s) + talk.asked + "\n" + reply;
        if (!all.equals(last)) {
            last = all;
            if (talk.active()) until = now + Math.max(LINGER, 60L * reply.length());   // (time to read it)
        }
        boolean stays = s == AiVoiceTalk.State.HEARING || s == AiVoiceTalk.State.SPEAKING || s == AiVoiceTalk.State.ASKING
                || s == AiVoiceTalk.State.SIGN_IN || s == AiVoiceTalk.State.ERROR;
        boolean show = !chatBeside && (talk.active() || s == AiVoiceTalk.State.ERROR) && (stays || now < until);
        card.setVisibility(show ? VISIBLE : GONE);
        if (show && !stays) postDelayed(draw, until - now + 20);
        else if (s == AiVoiceTalk.State.HEARING) postDelayed(draw, 60);   // (how loud)
        place();
    }

    private void place() {
        int w = getWidth(), h = getHeight(), gap = ui.px(4), size = ui.px(SIZE);
        if (w == 0 || h == 0) return;
        float x = gap + atX * Math.max(0, w - size - 2 * gap), y = gap + atY * Math.max(0, h - size - 2 * gap);
        if (chatBeside) y = Math.max(gap, Math.min(y, h - size - ui.px(OVER_BOX)));   // (not on the box and its Send)
        icon.setX(x);
        icon.setY(y);
        int cw = Math.min(ui.px(CARD), w - 2 * gap);
        card.measure(MeasureSpec.makeMeasureSpec(cw, MeasureSpec.AT_MOST), MeasureSpec.makeMeasureSpec(h, MeasureSpec.AT_MOST));
        cw = card.getMeasuredWidth();
        card.layout(0, 0, cw, card.getMeasuredHeight());
        int ch = card.getMeasuredHeight();
        // Beside the icon where there is room, else over or under it.
        boolean left = x - gap - cw >= gap, right = x + size + gap + cw <= w - gap;
        card.setX(left ? x - gap - cw : right ? x + size + gap : Math.max(gap, Math.min(w - gap - cw, x + size - cw)));
        float cy = left || right ? y + size / 2f - ch / 2f : y - gap - ch >= gap ? y - gap - ch : y + size + gap;
        card.setY(Math.max(gap, Math.min(h - gap - ch, cy)));
    }

    @Override
    protected void onLayout(boolean changed, int l, int t, int r, int b) {
        super.onLayout(changed, l, t, r, b);
        place();
    }

    private final class Drag implements OnTouchListener {
        private float downX, downY, fromX, fromY;
        private boolean moved;

        @SuppressLint("ClickableViewAccessibility")
        @Override
        public boolean onTouch(View v, MotionEvent e) {
            switch (e.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    downX = e.getRawX();
                    downY = e.getRawY();
                    fromX = icon.getX();
                    fromY = icon.getY();
                    moved = false;
                    return true;
                case MotionEvent.ACTION_MOVE: {
                    float dx = e.getRawX() - downX, dy = e.getRawY() - downY;
                    if (!moved && Math.hypot(dx, dy) < ViewConfiguration.get(activity).getScaledTouchSlop()) return true;
                    moved = true;
                    int gap = ui.px(4), size = ui.px(SIZE);
                    atX = Math.max(0, Math.min(1, (fromX + dx - gap) / Math.max(1, getWidth() - size - 2 * gap)));
                    atY = Math.max(0, Math.min(1, (fromY + dy - gap) / Math.max(1, getHeight() - size - 2 * gap)));
                    place();
                    return true;
                }
                case MotionEvent.ACTION_UP:
                    if (!moved) v.performClick();
                    return true;
                default: return true;
            }
        }
    }

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        AiChat.LISTENERS.add(listener);
        draw();
    }

    @Override
    protected void onDetachedFromWindow() {
        AiChat.LISTENERS.remove(listener);
        removeCallbacks(draw);
        talk.end();
        super.onDetachedFromWindow();
    }

    /** Never listens unseen: not from the background, and not with something else in its place. */
    @Override
    public void onVisibilityAggregated(boolean visible) {
        super.onVisibilityAggregated(visible);
        if (!visible && talk != null && talk.active()) talk.end();
    }
}

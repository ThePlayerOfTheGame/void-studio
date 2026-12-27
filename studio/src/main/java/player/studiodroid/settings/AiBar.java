package player.studiodroid.settings;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.drawable.Drawable;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.widget.GridLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import player.studiodroid.R;

/** The bar on top of the AI tab, the same over the chat, the terminal and Roblox's own assistant: who it is, and the
 *  same buttons in the same places. */
@SuppressLint("ViewConstructor")
final class AiBar extends LinearLayout {
    static final int HEIGHT_DP = 48;
    private static final int BUTTON_DP = 40;

    interface Host {
        /** Between the chat and the terminal; from Roblox's to the chat. */
        void swap();

        void newChat();

        void earlier();

        void options(View at);
    }

    private final Activity activity;
    private final AiUi ui;
    private final TextView title;
    private final ImageView icon;
    private final AiAvatar.Picture avatar;
    private final AiAssistantViews.Studio studio;
    private AiAssistantCatalog.Assistant who;

    /** BACK null: nowhere to go back to. PICK null: the title is only a title. TO_CHAT: what swap leads to. */
    AiBar(Activity activity, AiAssistantViews.Studio studio, boolean toChat, Runnable back, Runnable pick, Host host) {
        super(activity);
        this.activity = activity;
        this.studio = studio;
        ui = new AiUi(activity);
        setGravity(Gravity.CENTER_VERTICAL);
        setBackgroundColor(ui.bar);
        setPadding(ui.px(4), 0, ui.px(4), 0);
        setClickable(true);
        if (back != null) addView(button(R.drawable.ic_ai_back, "Back", v -> back.run()), size());

        LinearLayout name = new LinearLayout(activity);
        name.setGravity(Gravity.CENTER_VERTICAL);
        name.setPadding(ui.px(8), 0, ui.px(8), 0);
        icon = new ImageView(activity);
        name.addView(icon, new LayoutParams(ui.px(18), ui.px(18)));
        title = ui.text("", 15.5f, ui.text, true);
        title.setPadding(ui.px(9), 0, 0, 0);
        title.setSingleLine(true);
        title.setEllipsize(TextUtils.TruncateAt.END);
        name.addView(title, new LayoutParams(pick != null ? -2 : 0, -2, pick != null ? 0 : 1));
        if (pick != null) {
            TextView down = ui.text(" ▾", 14, ui.dim, false);
            name.addView(down);
            name.setBackground(ui.pressable(Color.TRANSPARENT));
            name.setOnClickListener(v -> pick.run());
        }
        LinearLayout room = new LinearLayout(activity);
        room.addView(name, new LayoutParams(pick != null ? -2 : -1, ui.px(BUTTON_DP)));
        addView(room, new LayoutParams(0, -2, 1));

        avatar = new AiAvatar.Picture(activity, ui.px(9));
        if (studio != null) {
            avatar.setBackground(ui.pressable(Color.TRANSPARENT));
            avatar.setContentDescription("Avatars in Studio");
            avatar.setOnClickListener(this::avatars);
            addView(avatar, size());
        }
        addView(toChat ? button(R.drawable.ic_ai_chat, "Chat", v -> host.swap())
                : button(R.drawable.ic_ai_terminal, "Terminal", v -> host.swap()), size());
        addView(button(R.drawable.ic_ai_new, "New chat", v -> host.newChat()), size());
        addView(button(R.drawable.ic_ai_history, "Earlier chats", v -> host.earlier()), size());
        addView(button(R.drawable.ic_ai_more, "Options", host::options), size());
    }

    private LayoutParams size() {
        return new LayoutParams(ui.px(BUTTON_DP), ui.px(BUTTON_DP));
    }

    private ImageView button(int image, String name, OnClickListener click) {
        ImageView v = new ImageView(activity);
        v.setImageResource(image);
        v.setImageTintList(ColorStateList.valueOf(ui.dim));
        v.setPadding(ui.px(10), ui.px(10), ui.px(10), ui.px(10));
        v.setBackground(ui.pressable(Color.TRANSPARENT));
        v.setContentDescription(name);
        v.setOnClickListener(click);
        return v;
    }

    /** FIGURE: whose avatar the button shows; null: none can have one (nothing is installed). */
    void show(String text, Drawable picture, AiAssistantCatalog.Assistant figure) {
        if (!text.contentEquals(title.getText())) title.setText(text);
        icon.setImageDrawable(picture);
        who = figure;
        drawAvatar();
    }

    void show(String text) {
        if (!text.contentEquals(title.getText())) title.setText(text);
    }

    static Drawable picture(Activity activity, AiUi ui, AiAssistantCatalog.Assistant a) {
        Drawable d = activity.getDrawable(a.icon).mutate();
        if (a.tinted) d.setTint(ui.text);
        return d;
    }

    // ---------------------------------------------------------------- avatars
    private void drawAvatar() {
        avatar.setVisibility(who == null ? GONE : VISIBLE);
        if (who == null) return;
        boolean on = AiAvatars.on(activity);
        Drawable logo = logo();
        if (!on) logo.setTint(ui.dim);
        avatar.show(AiAvatar.shape(activity, who), on ? AiAvatar.color(who) : ui.dim, logo);
    }

    private Drawable logo() {
        Drawable d = activity.getDrawable(who.icon).mutate();
        if (who.tinted) d.setTint(ui.text);
        return d;
    }

    private void avatars(View at) {
        boolean on = AiAvatars.on(activity);
        AiMenu menu = new AiMenu(activity);
        menu.choice(0, "Avatars in Studio", "Assistants show up in the 3D view where they are working.", on, () -> {
            AiAvatars.turn(activity, !on);
            drawAvatar();
        });
        menu.line();
        menu.title(who.chatName + " looks like");
        GridLayout grid = new GridLayout(activity);
        grid.setColumnCount(4);
        grid.setPadding(ui.px(4), 0, ui.px(4), ui.px(4));
        int now = AiAvatar.shape(activity, who);
        for (int n = 0; n < AiAvatar.NAMES.length; n++) {
            int i = n == 0 ? AiAvatar.ICON : n == 1 ? AiAvatar.FACE : n - 2, shape = i;   // (its own logo first)
            AiAvatar.Picture p = new AiAvatar.Picture(activity, ui.px(8));
            p.show(i, AiAvatar.color(who), logo());
            p.setBackground(i == now ? ui.round(ui.wash, 10) : ui.pressable(Color.TRANSPARENT));
            p.setContentDescription(AiAvatar.NAMES[i] + (i == now ? ", chosen" : ""));
            p.setOnClickListener(v -> {
                AiChat.prefs(activity).edit().putInt("avatar." + who.id, shape).apply();
                AiAvatars.turn(activity, true);
                menu.close();
                drawAvatar();
            });
            GridLayout.LayoutParams gp = new GridLayout.LayoutParams();
            gp.width = gp.height = ui.px(46);
            gp.setMargins(ui.px(1), ui.px(1), ui.px(1), ui.px(1));
            grid.addView(p, gp);
        }
        menu.view(grid, ui.px(4 * 48 + 8 + 10));
        menu.show(at);
    }

    /** What every ⋮ begins with. A: whom voice mode would talk to. */
    static void voice(AiMenu menu, Activity activity, AiAssistantViews.Studio studio, AiAssistantCatalog.Assistant a) {
        if (studio == null || a == null) return;
        boolean on = a == AiAssistantViews.voice(activity);
        menu.choice(R.drawable.ic_ai_mic, "Voice mode", "Talk to " + a.chatName + " while you look at your place", on, () -> {
            AiChat.prefs(activity).edit().putString("voice", on ? "" : a.id).apply();
            studio.voiceChanged();
        });
    }
}

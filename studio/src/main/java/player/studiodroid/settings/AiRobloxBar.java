package player.studiodroid.settings;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.graphics.drawable.BitmapDrawable;
import android.view.View;
import android.view.ViewTreeObserver;
import android.widget.FrameLayout;

import player.studiodroid.R;

/** Over Roblox's own Assistant, Studio's panel: the bar the chat has too. Its title picks another model. Below the bar
 *  it is empty and lets touches through, but for the picker. */
@SuppressLint("ViewConstructor")
final class AiRobloxBar extends FrameLayout {
    static final int HEIGHT_DP = AiBar.HEIGHT_DP;

    private final Activity activity;
    private final AiAssistantViews.Studio studio;
    private AiModelPicker picker;
    private final Runnable chats = () -> {
        if (picker != null) picker.draw(false);
    };
    private final ViewTreeObserver.OnGlobalLayoutListener layout = () -> AiUi.aboveKeyboard(this, picker != null);

    AiRobloxBar(Activity activity, AiAssistantViews.Studio studio) {
        super(activity);
        this.activity = activity;
        this.studio = studio;
        AiAssistantCatalog.Assistant other = AiAssistantHubView.lastUsed(activity);
        AiBar bar = new AiBar(activity, studio, true, null, this::open, new AiBar.Host() {
            @Override
            public void swap() {
                chat(null);
            }

            @Override
            public void newChat() {
                chat(AiAssistantHubView::newChat);
            }

            @Override
            public void earlier() {
                chat(AiAssistantHubView::earlier);
            }

            @Override
            public void options(View at) {
                AiMenu menu = new AiMenu(activity);
                AiBar.voice(menu, activity, studio, other);
                menu.add(R.drawable.ic_ai_new, "Add or remove assistants", () -> {
                    closePicker(null);
                    studio.openChat(true);
                });
                menu.show(at);
            }
        });
        bar.show(AiModelPicker.ROBLOX, new BitmapDrawable(getResources(), studio.icon()), other);
        addView(bar, new LayoutParams(-1, new AiUi(activity).px(HEIGHT_DP)));
    }

    private void chat(java.util.function.Consumer<AiAssistantHubView> then) {
        closePicker(null);
        AiAssistantHubView.next = then;
        studio.openChat(false);
    }

    private void open() {
        if (picker != null) return;
        picker = new AiModelPicker(activity, null, studio, new AiModelPicker.Host() {
            @Override
            public void picked(AiAssistantCatalog.Assistant a, String value) {
                AiChat.makeRoom(activity, a, () -> {
                    AiChat to = AiChat.of(activity, a);
                    if (value != null && !value.equals(to.modelNow())) to.pickModel(value);
                    closePicker(to);
                    AiAssistantHubView.opensWith(a);
                    studio.openChat(false);
                });
            }

            @Override
            public void roblox() {
                closePicker(null);
            }

            @Override
            public void addAssistants() {
                closePicker(null);
                studio.openChat(true);
            }

            @Override
            public void localModels() {
                AiAssistantHubView.opensWith(AiLocalModels.assistant());
                chat(AiAssistantHubView::localModels);
            }

            @Override
            public void close() {
                closePicker(null);
            }
        });
        addView(picker, new LayoutParams(-1, -1));
    }

    boolean goBack() {
        if (picker == null) return false;
        closePicker(null);
        return true;
    }

    void closePicker(AiChat kept) {
        if (picker == null) return;
        AiModelPicker p = picker;
        picker = null;
        boolean typing = p.hasFocus();
        if (typing) AiUi.hideKeyboard(p);
        removeView(p);
        p.done(kept);
        if (typing) studio.focusStudio();
        setPadding(0, 0, 0, 0);
    }

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        AiChat.LISTENERS.add(chats);
        getViewTreeObserver().addOnGlobalLayoutListener(layout);
    }

    @Override
    protected void onDetachedFromWindow() {
        closePicker(null);
        AiChat.LISTENERS.remove(chats);
        getViewTreeObserver().removeOnGlobalLayoutListener(layout);
        super.onDetachedFromWindow();
    }
}

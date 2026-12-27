package player.studiodroid.settings;

import android.app.Activity;
import android.content.Context;
import android.graphics.Bitmap;
import android.view.View;

/** AI Assistants as a tab inside Studio (MobileOverlay). */
public final class AiAssistantViews {
    private AiAssistantViews() {}

    /** What only Studio has: Roblox's own assistant, a panel of Studio's that takes turns with the chat in the AI tab. */
    public interface Studio {
        Bitmap icon();

        void openRoblox();

        /** LIST: to add or remove assistants. */
        void openChat(boolean list);

        /** The floating voice button was turned on or off. */
        void voiceChanged();

        /** The keys back to Studio. */
        void focusStudio();
    }

    public static View hub(Activity activity, Studio studio) {
        return new AiAssistantHubView(activity, null, studio);
    }

    public static void showList(View hub) {
        ((AiAssistantHubView) hub).showList();
    }

    /** Back, for the hub or Roblox's bar: true if there was something in it to leave. */
    public static boolean back(View v) {
        if (v == null || !v.isShown()) return false;
        return v instanceof AiAssistantHubView ? ((AiAssistantHubView) v).goBack() : v instanceof AiRobloxBar && ((AiRobloxBar) v).goBack();
    }

    /** Over Roblox's assistant, over the whole room of the tab; BAR_DP of it belong to the bar. */
    public static View robloxBar(Activity activity, Studio studio) {
        return new AiRobloxBar(activity, studio);
    }

    /** Whom the floating voice button talks to; null: it is off. */
    static AiAssistantCatalog.Assistant voice(Context ctx) {
        AiAssistantCatalog.Assistant a = AiAssistantCatalog.byId(AiChat.prefs(ctx).getString("voice", ""));
        return a != null && AiAssistantCatalog.isInstalled(ctx, a) ? a : null;
    }

    /** Over Studio's whole picture, or null while it is off. */
    public static View voiceButton(Activity activity, Studio studio) {
        AiAssistantCatalog.Assistant a = voice(activity);
        return a == null ? null : new AiVoiceButton(activity, a, () -> {
            AiAssistantHubView.opensWith(a);
            studio.openChat(false);
        });
    }

    /** A conversation by voice is on: its button stays, over the chat too. */
    public static boolean talking(View voiceButton) {
        return voiceButton instanceof AiVoiceButton && ((AiVoiceButton) voiceButton).talking();
    }

    public static void chatBeside(View voiceButton, boolean on) {
        ((AiVoiceButton) voiceButton).chatBeside(on);
    }

    public static boolean voiceOn(Context ctx) {
        return voice(ctx) != null;
    }

    public static final int BAR_DP = AiRobloxBar.HEIGHT_DP;

    /** The AI tab opens with Roblox's: it was used last, or there is no other. */
    public static boolean robloxNext(Context ctx) {
        if ("roblox".equals(AiChat.prefs(ctx).getString("last", ""))) return true;
        for (AiAssistantCatalog.Assistant a : AiAssistantCatalog.ALL) if (AiAssistantCatalog.isInstalled(ctx, a)) return false;
        return true;
    }

    public static void robloxUsed(Context ctx) {
        AiChat.prefs(ctx).edit().putString("last", "roblox").apply();
    }

    /** Android asks for memory back. */
    public static void memoryLow() {
        AiChat.watch();
    }
}

package player.studiodroid.input;

import android.app.Activity;

/**
 * Selecting several items in Explorer by touch. Studio adds a row to the selection with Ctrl+click, which a finger
 * can't make: tapping a second row only replaced the selection, so Group / Group as Model had nothing to group
 * (POCO, 2026-11-29). Explorer's native Multi-Select button (via fill.py /multiselect/on|off) or the hold menu's
 * "Select multiple" turns it on; from then on every tap on an Explorer row is sent as a Ctrl-click (StudioInput),
 * adding the row or taking it out, until the button, Back, leaving the tab or a menu action ends it.
 */
public final class ExplorerMultiSelect {
    private ExplorerMultiSelect() {}

    private static volatile boolean active;

    public static boolean active() {
        return active;
    }

    public static void start(Activity activity, String selection) {
        if (activity == null || activity.isFinishing()) return;
        boolean changed = !active;
        active = true;
        if (changed) player.studiodroid.overlay.MobileOverlay.syncMultiSelect(true);
    }

    public static void startFromPlugin(Activity activity, String selection) {
        if (activity == null || activity.isFinishing()) return;
        active = true;
    }

    /** The touch plugin's selection name ("Baseplate", "3 selected", null for none): nothing shows it now. */
    public static void update(String selection) {
    }

    public static void stop(Activity activity) {
        boolean changed = active;
        active = false;
        if (changed) player.studiodroid.overlay.MobileOverlay.syncMultiSelect(false);
    }

    public static void stopFromPlugin(Activity activity) {
        active = false;
    }
}

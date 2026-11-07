package player.studiodroid.ui;

import player.studiodroid.overlay.MobileOverlay;
import player.studiodroid.runtime.XServerService;

import android.content.Context;
import android.content.res.Configuration;
import android.content.res.Resources;
import android.util.Log;
import android.view.View;
import java.io.File;
import java.io.IOException;
import java.nio.file.Files;

/**
 * Light or dark for the app's screens and the touch plugin: "auto" (the default) follows the phone's dark
 * theme setting, "light" and "dark" fix it. The choice is made in the places screen's File menu or in the touch
 * layout's File menu (the plugin asks through fill.py, MobileOverlay.handleRequest). The effective theme
 * is written to /tmp/studio-droid-theme, which fill.py hands to the plugin with the mode.
 */
public final class StudioTheme {
    public static final String AUTO = "auto", LIGHT = "light", DARK = "dark";
    private static final String TAG = "StudioTheme";
    private static final String FILE = "studio-droid-theme";

    private StudioTheme() {}

    public static String choice(Context ctx) {
        String c = ctx.getSharedPreferences("runtime", Context.MODE_PRIVATE).getString("theme", AUTO);
        return LIGHT.equals(c) || DARK.equals(c) ? c : AUTO;
    }

    public static void choose(Context ctx, String choice) {
        ctx.getSharedPreferences("runtime", Context.MODE_PRIVATE).edit().putString("theme", choice).apply();
        record(ctx);
    }

    /** The phone's own setting: the system configuration, which an app-level night mode cannot override. */
    static boolean systemDark() {
        return (Resources.getSystem().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK)
                == Configuration.UI_MODE_NIGHT_YES;
    }

    public static boolean dark(Context ctx) {
        String c = choice(ctx);
        return AUTO.equals(c) ? systemDark() : DARK.equals(c);
    }

    public static int pick(Context ctx, int dark, int light) {
        return dark(ctx) ? dark : light;
    }

    /** Colour the status and navigation bars, with dark icons on a light theme. */
    @SuppressWarnings("deprecation")
    public static void systemBars(android.app.Activity a, int color) {
        android.view.Window w = a.getWindow();
        w.setStatusBarColor(color);
        w.setNavigationBarColor(color);
        View decor = w.getDecorView();
        int flags = decor.getSystemUiVisibility() & ~(View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR | View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR);
        if (!dark(a))
            flags |= View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR | View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR;
        decor.setSystemUiVisibility(flags);
    }

    /** Write the effective theme for the plugin ("dark" or "light", then the choice). */
    public static void record(Context ctx) {
        String text = (dark(ctx) ? DARK : LIGHT) + " " + choice(ctx);
        try {
            File tmp = XServerService.tmpDir(ctx);
            File part = new File(tmp, FILE + ".part");
            Files.write(part.toPath(), text.getBytes());
            if (!part.renameTo(new File(tmp, FILE)))
                throw new IOException("cannot replace " + FILE);
        } catch (IOException e) {
            Log.e(TAG, "cannot record the theme", e);
        }
    }
}

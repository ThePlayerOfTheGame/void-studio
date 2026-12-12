package player.studiodroid.ui;

import player.studiodroid.overlay.MobileOverlay;
import player.studiodroid.runtime.Runtime;
import player.studiodroid.runtime.RuntimeService;
import player.studiodroid.runtime.XServerService;

import android.content.Context;
import android.content.res.Configuration;
import android.content.res.Resources;
import android.util.Log;
import android.view.View;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Light or dark for the app's screens and the touch plugin: "auto" (the default) follows the phone's dark
 * theme setting, "light" and "dark" fix it. The choice is made in the places screen's File menu, in the touch
 * layout's File menu, or in Studio Settings (and synced live when changed inside Roblox Studio). The effective theme
 * is written to /tmp/studio-droid-theme (for fill.py / StudioDroidTouch) and synced to Studio's user.reg.
 */
public final class StudioTheme {
    public static final String AUTO = "auto", LIGHT = "light", DARK = "dark";
    private static final String TAG = "StudioTheme";
    private static final String FILE = "studio-droid-theme";
    private static final String REQUEST = "studio-droid-request";
    private static final Pattern THEMES_SECTION = Pattern.compile(
            "^(\\[Software\\\\\\\\Roblox\\\\\\\\RobloxStudio\\\\\\\\Themes\\][^\\n]*(?:\\n|\\z)(?:\\n|(?!\\[)[^\\n]+(?:\\n|\\z))*)",
            Pattern.MULTILINE);
    private static final Pattern CURRENT_THEME_LINE = Pattern.compile("^\"CurrentTheme\"=.*$", Pattern.MULTILINE);
    private static final ExecutorService REG_SYNC = Executors.newSingleThreadExecutor();
    private static final AtomicReference<String> pendingRegTheme = new AtomicReference<>();
    private static final AtomicBoolean regSyncQueued = new AtomicBoolean();

    private StudioTheme() {}

    public static String choice(Context ctx) {
        String c = ctx.getSharedPreferences("runtime", Context.MODE_PRIVATE).getString("theme", AUTO);
        return LIGHT.equals(c) || DARK.equals(c) ? c : AUTO;
    }

    public static void choose(Context ctx, String choice) {
        choose(ctx, choice, true);
    }

    /** Apply a theme change reported by Roblox Studio itself without echoing back to user.reg. */
    public static void chooseFromStudio(Context ctx, String choice) {
        choose(ctx, choice, false);
    }

    public static void choose(Context ctx, String choice, boolean syncStudio) {
        String normalized = LIGHT.equals(choice) || DARK.equals(choice) ? choice : AUTO;
        ctx.getSharedPreferences("runtime", Context.MODE_PRIVATE).edit().putString("theme", normalized).apply();
        record(ctx);
        if (syncStudio)
            syncStudioTheme(ctx);
    }

    /** Studio's registry theme name ("Dark" or "Light") for the current effective theme. */
    public static String studioThemeName(Context ctx) {
        return dark(ctx) ? "Dark" : "Light";
    }

    /** Apply any pending Studio -> Mobile theme request (e.g. written while in Desktop mode). */
    public static boolean syncPending(Context ctx) {
        File request = new File(XServerService.tmpDir(ctx), REQUEST);
        if (!request.isFile())
            return false;
        try {
            String action = new String(Files.readAllBytes(request.toPath()), StandardCharsets.UTF_8).trim();
            if (action.matches("studiotheme (light|dark)")) {
                //noinspection ResultOfMethodCallIgnored
                request.delete();
                chooseFromStudio(ctx, action.substring(12));
                return true;
            }
        } catch (IOException e) {
            Log.e(TAG, "cannot read pending Studio theme", e);
        }
        return false;
    }

    /** Persist the effective theme into Studio's Wine registry (HKCU\Software\Roblox\RobloxStudio\Themes). */
    public static void syncStudioTheme(Context ctx) {
        Context app = ctx.getApplicationContext();
        pendingRegTheme.set(studioThemeName(app));
        if (!regSyncQueued.compareAndSet(false, true))
            return;
        REG_SYNC.execute(() -> {
            while (true) {
                regSyncQueued.set(false);
                String target = pendingRegTheme.getAndSet(null);
                if (target == null)
                    break;
                writeStudioThemeToRegistry(app, target);
                if (pendingRegTheme.get() == null)
                    break;
            }
        });
    }

    private static void writeStudioThemeToRegistry(Context ctx, String target) {
        // Live switch first (works from any app process, including MainActivity's process where
        // RuntimeService.studioRunning() is false): studiomenu.dll only listens while Studio is running.
        boolean studioResponded = false;
        try {
            org.json.JSONObject r = null;
            for (int attempt = 0; attempt < 3; attempt++) {
                r = player.studiodroid.overlay.PluginMenus.ask("settheme " + target);
                if (r != null) break;
                Thread.sleep(500);
            }
            if (r != null) studioResponded = true;
            if (r != null && (r.optBoolean("ok") || r.optBoolean("found")))
                return;
            if (r != null && r.has("found")) {
                player.studiodroid.overlay.PluginMenus.ask("qaction settingsAction");
                Thread.sleep(500);
                for (int i = 0; i < 15; i++) {
                    r = player.studiodroid.overlay.PluginMenus.ask("settheme close " + target);
                    // Empty/null response means the Qt UI thread is busy repainting Studio's theme stylesheets (success).
                    if (r == null || r.optBoolean("ok") || !r.has("found"))
                        return;
                    Thread.sleep(200);
                }
                // Close any off-screen SettingsDialog and clear silent interception if retries timed out.
                player.studiodroid.overlay.PluginMenus.ask("settheme abort");
            }
        } catch (Throwable e) {
            Log.e(TAG, "live settheme failed", e);
        }
        if (!studioResponded && !RuntimeService.studioRunning() && !RuntimeService.studioStarting()) {
            File reg = new File(Runtime.rootfs(ctx), "root/prefix/user.reg");
            if (!reg.isFile())
                return;
            try {
                updateUserRegTheme(reg, target);
            } catch (IOException e) {
                Log.e(TAG, "cannot update user.reg theme", e);
            }
            return;
        }
        if (!RuntimeService.ready(ctx))
            return;
        try {
            Process p = Runtime.script(ctx, false, "places.sh", "settheme", target)
                    .redirectErrorStream(true).start();
            try (InputStream in = p.getInputStream()) {
                byte[] buf = new byte[1024];
                while (in.read(buf) > 0) {
                    // Drain stdout/stderr so reg.exe cannot block on a full pipe.
                }
            }
            p.waitFor(60, TimeUnit.SECONDS);
        } catch (IOException | InterruptedException e) {
            Log.e(TAG, "cannot sync Studio theme via places.sh", e);
        }
    }

    /** Update HKCU\Software\Roblox\RobloxStudio\Themes\CurrentTheme in user.reg atomically. */
    public static boolean updateUserRegTheme(File regFile, String themeName) throws IOException {
        if (!"Light".equals(themeName) && !"Dark".equals(themeName) && !"Default".equals(themeName))
            throw new IllegalArgumentException("unknown theme: " + themeName);
        String text = new String(Files.readAllBytes(regFile.toPath()), StandardCharsets.UTF_8);
        String value = "\"CurrentTheme\"=\"" + themeName + "\"";
        Matcher sec = THEMES_SECTION.matcher(text);
        String updated;
        if (sec.find()) {
            String block = sec.group(1);
            Matcher line = CURRENT_THEME_LINE.matcher(block);
            String newBlock;
            if (line.find()) {
                if (value.equals(line.group(0)))
                    return false;
                newBlock = line.replaceFirst(Matcher.quoteReplacement(value));
            } else {
                newBlock = (block.endsWith("\n") ? block : block + "\n") + value + "\n";
            }
            updated = text.substring(0, sec.start(1)) + newBlock + text.substring(sec.end(1));
        } else {
            String sep = text.isEmpty() ? "" : text.endsWith("\n") ? "\n" : "\n\n";
            updated = text + sep + "[Software\\\\Roblox\\\\RobloxStudio\\\\Themes] "
                    + (System.currentTimeMillis() / 1000L) + "\n" + value + "\n";
        }
        File part = new File(regFile.getParentFile(), regFile.getName() + ".part");
        Files.write(part.toPath(), updated.getBytes(StandardCharsets.UTF_8));
        if (!part.renameTo(regFile))
            throw new IOException("cannot replace " + regFile.getName());
        return true;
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

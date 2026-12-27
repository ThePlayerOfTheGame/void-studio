package player.studiodroid.runtime;

import android.app.ActivityManager;
import android.content.Context;
import android.os.Build;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

import player.studiodroid.BuildConfig;
import player.studiodroid.overlay.PluginMenus;

/** What the sign-in screen's "Copy log" gives, for a bug report: the phone, then the ends of the launcher's,
 *  Studio's and the window helper's logs and what the graphics paths said, with private values masked. */
public final class SignInReport {
    private SignInReport() {
    }

    /** {@code screen}: the sign-in X screen ("WxH"); {@code waitedMs}: since sign-in started. Reads files and runs
     *  logcat: not for the main thread. */
    public static String build(Context ctx, String screen, long waitedMs) {
        ActivityManager.MemoryInfo memory = new ActivityManager.MemoryInfo();
        ((ActivityManager) ctx.getSystemService(Context.ACTIVITY_SERVICE)).getMemoryInfo(memory);
        boolean turnip = new File("/dev/kgsl-3d0").exists()
                && new File(Runtime.rootfs(ctx), "opt/turnip/share/vulkan/icd.d/freedreno_icd.aarch64.json").exists();
        File lastGpu = new File(Runtime.rootfs(ctx), "root/.studio-droid-panvk-last");
        boolean panVk = !turnip && lastGpu.isFile() && "selected".equals(tail(lastGpu, 32).trim());
        File exit = new File(XServerService.tmpDir(ctx), "studio-droid-exit");
        File studio = newestLog(new File(Runtime.rootfs(ctx), "root/prefix/drive_c/users/user/AppData/Local/Roblox/logs"));
        String studioLog = studio == null ? "" : tail(studio, 1 << 20);
        // studio.sh stamps each start; until Studio makes its log, the newest is an earlier run's.
        boolean earlier = studio != null && studio.lastModified()
                < new File(XServerService.tmpDir(ctx), "studio-droid-studio-start").lastModified() - 2000;

        StringBuilder out = new StringBuilder();
        out.append("Void Studio ").append(BuildConfig.VERSION_NAME).append(" (").append(BuildConfig.VERSION_CODE)
                .append(") sign-in report\n");
        out.append("Phone: ").append(Build.MANUFACTURER).append(' ').append(Build.MODEL)
                .append(", Android ").append(Build.VERSION.RELEASE).append(", chip ").append(Build.HARDWARE);
        if (Build.VERSION.SDK_INT >= 31)
            out.append(' ').append(Build.SOC_MODEL);
        out.append(String.format(Locale.US, "%nRAM: %.1f GB, %.1f GB free%n",
                memory.totalMem / 1073741824.0, memory.availMem / 1073741824.0));
        out.append("Translator: ").append(Runtime.engine(ctx))
                .append(", drawing: ").append(turnip ? "Adreno (Turnip)" : panVk ? "Mali (PanVK)" : "software (lavapipe)").append('\n');
        out.append("Screen: ").append(ctx.getResources().getDisplayMetrics().densityDpi).append(" dpi, Studio at ")
                .append(Runtime.studioDpi(ctx)).append(" DPI on ").append(screen).append('\n');
        out.append("Waited: ").append(waitedMs / 60_000).append(" min ").append(waitedMs / 1000 % 60)
                .append(" s. Studio is ").append(RuntimeService.studioRunning() ? "running" : "not running");
        if (exit.lastModified() >= System.currentTimeMillis() - waitedMs)
            out.append(" (exit code ").append(RuntimeService.lastStudioExitCode(ctx)).append(')');
        out.append(".\nSign-in page loaded: ")
                .append(!earlier && studioLog.contains("Running plugin sabuiltin_LoginPage.rbxm") ? "yes" : "no")
                .append('\n');

        section(out, "Launcher", redact(tail(Runtime.logFile(ctx, "studio"), 4000)));
        section(out, studio == null ? "Studio (no log)"
                        : "Studio, " + studio.getName() + (earlier ? " (from before this start)" : ""),
                excerpt(withoutRepeats(studioLog, '['), 12000));
        section(out, "Window helper",
                redact(tail(new File(XServerService.tmpDir(ctx), "studio-droid-fill.log"), 3000)));
        section(out, "Lavapipe lock", turnip || panVk ? "not used with hardware rendering" : redact(lock(ctx)));
        boolean legacy = ctx.getSharedPreferences("runtime", Context.MODE_PRIVATE).getBoolean("legacyDrawing", false);
        section(out, "Display server", "Compatibility display: " + (legacy ? "on" : "off") + '\n'
                + excerpt(withoutAudit(tail(new File(ctx.getFilesDir(), "xserver.log"), 1 << 20)), 2000));
        // Only this app's own lines: the X server's renderer, and crashes of the app's processes.
        section(out, "Display, Android log", excerpt(withoutRepeats(output(32000, "/system/bin/logcat", "-d", "-v",
                "time", "-s", "gles-renderer:V", "Xlorie:V", "LorieNative:W", "libc:F", "AndroidRuntime:E"), '/'), 4000));
        return out.toString();
    }

    /** The end of a log, masked. Cut at a line twice: once roughly (masking a whole log is slow), then to size. */
    private static String excerpt(String log, int chars) {
        return last(redact(last(log, 2 * chars)), chars);
    }

    /** Studio repeats some warnings every second (a minute of one filled the whole excerpt): each message is kept
     *  its last three times. A line's message is what follows {@code from}, after its time. */
    static String withoutRepeats(String log, char from) {
        String[] lines = log.split("\n");
        boolean[] keep = new boolean[lines.length];
        Map<String, Integer> seen = new HashMap<>();
        int left = 0;
        for (int i = lines.length - 1; i >= 0; i--) {
            int at = lines[i].indexOf(from);
            keep[i] = seen.merge(at < 0 ? lines[i] : lines[i].substring(at), 1, Integer::sum) <= 3;
            if (!keep[i])
                left++;
        }
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < lines.length; i++)
            if (keep[i])
                out.append(lines[i]).append('\n');
        if (left > 0)
            out.append('(').append(left).append(" repeats of the lines above left out)\n");
        return out.toString();
    }

    /** The lock around lavapipe's calls: what the Vulkan layer wrote (tools/vklayer), and studiomenu.dll's, when
     *  Studio has it loaded. */
    private static String lock(Context ctx) {
        String layer = tail(new File(XServerService.tmpDir(ctx), "studio-droid-lvpsync.log"), 2000);
        JSONObject helper = PluginMenus.ask("lvpsync");
        return (layer.isEmpty() ? "Layer: nothing drawn with Vulkan yet\n" : layer)
                + "Studio-side lock: " + (helper == null ? "helper not loaded" : helper.toString());
    }

    /** The X server logs every client that connects ("AUDIT: ..."): what is left is its start and its errors. */
    private static String withoutAudit(String log) {
        StringBuilder out = new StringBuilder();
        for (String line : log.split("\n"))
            if (!line.startsWith("AUDIT:"))
                out.append(line).append('\n');
        return out.toString();
    }

    /** At most the last {@code chars} characters a command prints; empty if it cannot be run. */
    private static String output(int chars, String... command) {
        try {
            Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
            ByteArrayOutputStream data = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            try (InputStream in = process.getInputStream()) {
                for (int n; (n = in.read(buf)) > 0; ) {
                    data.write(buf, 0, n);
                    if (data.size() > 8 * chars) {
                        byte[] all = data.toByteArray();
                        data.reset();
                        data.write(all, all.length - 4 * chars, 4 * chars);
                    }
                }
            } finally {
                process.destroy();
            }
            return last(data.toString("UTF-8"), chars);
        } catch (Exception e) {
            return "";
        }
    }

    /** Names whose values are a sign-in code (not errorCode and the like, which say what failed). */
    private static final String CODE =
            "(?:code|[a-z_-]*(?:device|login|auth|authorization|verification|invite|link|user)[a-z_-]*code)";
    private static final String SECRET =
            "(?:[a-z_-]*token|[a-z_-]*ticket|[a-z_-]*secret|password|sessionid|cookie|authorization|gameinfo)";
    private static final String KEY = "[a-z_-]*key";
    private static final String WHO = "(?:user_?name|display_?name)";

    /** Masks what logs hold that must not be passed on: the quick sign-in code and its private key (Studio logs both
     *  in plain text), tickets, tokens, cookies, account and place ids, names, addresses and the user's files. Give
     *  it whole lines: a value cut off from its name would stay. */
    static String redact(String s) {
        s = s.replaceAll("-----BEGIN [A-Z ]*-----[\\s\\S]*?(-----END [A-Z ]*-----|\\z)", "…");
        s = s.replaceAll("(?i)\\b(authorization|set-cookie|cookie|x-csrf-token|rbx-authentication-ticket)"
                + "(\\s*:\\s*)[^\\r\\n]+", "$1$2…");
        s = s.replaceAll("(?i)\\bbearer\\s+[A-Za-z0-9._~+/=-]+", "Bearer …");
        s = s.replaceAll("_\\|WARNING:-DO-NOT-SHARE[^\\s\"';]*", "…");
        s = s.replaceAll("(?i)(\\.ROBLOSECURITY|RBXSessionTracker|RBXEventTracker(?:V2)?|rbxas|GuestData)="
                + "[^\\s\"';&]+", "$1=…");
        // "name": "value", also in JSON that is itself a string (\"name\": \"value\").
        s = s.replaceAll("(?i)(\\\\*\"(?:" + CODE + "|" + SECRET + "|" + KEY + "|" + WHO + ")\\\\*\"\\s*:\\s*\\\\*\")"
                + "[^\"\\\\\\r\\n]+", "$1…");
        // name=value and name: value.
        s = s.replaceAll("(?i)\\b((?:" + SECRET + "|" + KEY + ")=)[^&\\s\\\\\",}']+", "$1…");
        s = s.replaceAll("(?i)\\b(" + SECRET + "[\"']?\\s*:\\s*[\"']?)[^\\s\"',;&}\\]\\\\…]{4,}", "$1…");
        s = s.replaceAll("(?i)\\b(" + KEY + "[\"']?\\s*:\\s*[\"']?)[A-Za-z0-9+/_=-]{16,}", "$1…");
        s = s.replaceAll("(?i)\\b(" + CODE + "=)[^&\\s\\\\\",}'…]{5,}", "$1…");
        s = s.replaceAll("(?i)\\b(" + CODE + "[\"']?\\s*:\\s*[\"']?)(?!0x)(?=[A-Za-z0-9_-]*[A-Za-z])[A-Za-z0-9_-]{5,}",
                "$1…");
        s = s.replaceAll("(?i)\\b(" + WHO + "[\"']?\\s*[:=]\\s*)[^\\s,;&}\\]\"'…][^,;&}\\]\"'\\r\\n…]*", "$1…");
        // Accounts and places.
        s = s.replaceAll("(?i)((?:user|account|creator|group|owner|author|place|universe|game)[ _-]?ids?"
                + "[\"']?\\s*[:=]\\s*[\"']?)\\d+", "$1…");
        s = s.replaceAll("(?i)\\b((?:dst)?(?:user|place|universe)\\s*[:=]\\s*)\\d{5,}", "$1…");
        s = s.replaceAll("(?i)/(users|groups|places|universes|games|accounts)/\\d+", "/$1/…");
        s = s.replaceAll("(\"id\"\\s*:\\s*)\\d{6,}", "$1…");
        s = s.replaceAll("[\\w.+-]+@[A-Za-z0-9-]+(\\.[A-Za-z0-9-]+)+", "…@…");
        // The user's files: what the window helper opened or exported, shared storage, and place files anywhere.
        s = s.replaceAll("(file (?:dialog|menu): (?:answered the file dialog with|answered with|copied|exported) )"
                + "[^\\r\\n]+", "$1…");
        s = s.replaceAll("(?i)([\\\\/]+(?:storage|sdcard|documents|downloads?|desktop)[\\\\/]+)[^\"'\\r\\n…]+", "$1…");
        s = s.replaceAll("(?i)[^\\\\/\"'\\r\\n:=…]{1,100}(\\.rbxlx?)\\b", "…$1");
        // Anything else long, unbroken and with a digit in it: keys, tickets, blobs (base64 has + and = too).
        s = s.replaceAll("(?<![A-Za-z0-9+_-])(?=[A-Za-z+_-]*[0-9])[A-Za-z0-9+_-]{32,}={0,2}", "…");
        s = s.replaceAll("(?<![A-Za-z0-9+/_-])(?=[A-Za-z0-9/_-]*\\+)(?=[A-Za-z+/_-]*[0-9])"
                + "[A-Za-z0-9+/_-]{32,}={0,2}", "…");
        return s.replaceAll("(?<![A-Za-z0-9+/_-])(?=[A-Za-z+/_-]*[0-9])[A-Za-z0-9+/_-]{32,}={1,2}", "…");
    }

    /** Recent redacted lines from whichever launcher/helper/Studio log is actively updating, for the loading screen's
     *  bottom status feed. Reads small file tails: not for the main thread. */
    public static String loadingLines(Context ctx, int maxLines) {
        File tmp = XServerService.tmpDir(ctx);
        long startAt = new File(tmp, "studio-droid-studio-start").lastModified();
        File studio = newestLog(new File(Runtime.rootfs(ctx), "root/prefix/drive_c/users/user/AppData/Local/Roblox/logs"));
        File[] candidates = {
                Runtime.logFile(ctx, "studio"),
                new File(tmp, "studio-droid-fill.log"),
                studio
        };
        File newest = null;
        for (File f : candidates)
            if (f != null && f.isFile() && f.length() > 0
                    && (startAt == 0 || f.lastModified() >= startAt - 2000)
                    && (newest == null || f.lastModified() > newest.lastModified()))
                newest = f;
        if (newest == null)
            return "";
        return formatLoadingLines(redact(tail(newest, 4096)), maxLines);
    }

    /** Formats a raw log tail into at most {@code maxLines} short, readable lines for the loading screen feed. */
    static String formatLoadingLines(String raw, int maxLines) {
        if (raw == null || raw.isEmpty() || maxLines <= 0)
            return "";
        java.util.List<String> filtered = new java.util.ArrayList<>();
        java.util.List<String> fallback = new java.util.ArrayList<>();
        for (String line : raw.split("\n")) {
            String clean = line.replaceAll("\u001B\\[[0-9;]*[A-Za-z]", "").trim();
            if (clean.isEmpty())
                continue;
            clean = clean.replaceFirst("^\\d{4}-\\d{2}-\\d{2}T[0-9:.]+Z,[0-9.]+,[0-9a-fA-F]+,\\d+(?:,[A-Za-z]+)?\\s+", "");
            if (clean.startsWith("[studio-droid] "))
                clean = clean.substring(15);
            clean = clean.replaceAll("\\s+", " ").trim();
            if (clean.isEmpty())
                continue;
            if (clean.length() > 52)
                clean = clean.substring(0, 51) + "…";
            if (fallback.isEmpty() || !fallback.get(fallback.size() - 1).equals(clean))
                fallback.add(clean);
            if (isLoadingNoise(clean))
                continue;
            if (filtered.isEmpty() || !filtered.get(filtered.size() - 1).equals(clean))
                filtered.add(clean);
        }
        java.util.List<String> picked = filtered.isEmpty() ? fallback : filtered;
        int from = Math.max(0, picked.size() - maxLines);
        StringBuilder out = new StringBuilder();
        for (int i = from; i < picked.size(); i++) {
            if (i > from) out.append('\n');
            out.append(picked.get(i));
        }
        return out.toString();
    }

    /**
     * Harmless warnings from Box64, Wine, PRoot, or missing /etc/machine-id that have no effect on
     * Void Studio. Filtered from user-facing status/details views while raw logs remain intact on disk.
     */
    public static boolean isLoadingNoise(String line) {
        if (line == null) return false;
        String s = line.trim();
        return s.contains(":fixme:")
                || s.contains("err:seh:install_bpf")
                || s.startsWith("[BOX64] Using ")
                || s.startsWith("[BOX64] Rename process")
                || s.startsWith("[BOX64] Warning:")
                || s.startsWith("[BOX64] Error initializing native libGL.so")
                || s.startsWith("[BOX64] Error initializing native libSDL2")
                || s.startsWith("[BOX64] Error initializing native libusb")
                || s.startsWith("Failed to open /etc/machine-id")
                || s.startsWith("proot warning:")
                || s.equals("wineserver: using server-side synchronization.");
    }

    /** Strip known harmless warning lines for user-facing log boxes (raw log files are untouched). */
    public static String filterLogForDisplay(String text) {
        if (text == null || text.isEmpty()) return "";
        StringBuilder out = new StringBuilder(text.length());
        for (String line : text.split("\n", -1)) {
            if (isLoadingNoise(line)) continue;
            if (out.length() > 0) out.append('\n');
            out.append(line);
        }
        return out.toString();
    }

    private static void section(StringBuilder out, String name, String text) {
        out.append("\n--- ").append(name).append(" ---\n").append(text);
        if (!text.isEmpty() && !text.endsWith("\n"))
            out.append('\n');
    }

    /** Studio's newest log, picked as studiolog.py picks it. */
    private static File newestLog(File dir) {
        File newest = null;
        File[] logs = dir.listFiles((d, name) -> name.endsWith("_last.log") && name.contains("_Studio_"));
        if (logs != null)
            for (File log : logs)
                if (newest == null || log.lastModified() > newest.lastModified())
                    newest = log;
        return newest;
    }

    /** At most the last {@code chars} characters of {@code text}, from the start of a line. */
    private static String last(String text, int chars) {
        if (text.length() <= chars)
            return text;
        int line = text.indexOf('\n', text.length() - chars);
        return text.substring(line < 0 ? text.length() - chars : line + 1);
    }

    /** The last {@code bytes} of a file, without a line cut in half at the start. */
    private static String tail(File f, int bytes) {
        try (RandomAccessFile r = new RandomAccessFile(f, "r")) {
            long start = Math.max(0, r.length() - bytes);
            r.seek(start);
            byte[] buf = new byte[(int) (r.length() - start)];
            r.readFully(buf);
            String text = new String(buf, StandardCharsets.UTF_8);
            return start == 0 ? text : text.substring(text.indexOf('\n') < 0 ? text.length() : text.indexOf('\n') + 1);
        } catch (Exception e) {
            return "";
        }
    }
}

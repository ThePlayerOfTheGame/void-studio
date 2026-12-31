package player.studiodroid.runtime;

import android.content.Context;
import android.app.ActivityManager;
import android.os.Build;

import java.io.File;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

/** Where the Linux runtime lives inside the app, and how commands are started in it through PRoot. */
public final class Runtime {
    // Note: java.lang.Runtime is shadowed in this package; use its full name if ever needed.
    private Runtime() {}

    static String arch() {
        return Build.SUPPORTED_ABIS[0].startsWith("arm64") ? "aarch64" : "x86_64";
    }

    private static Boolean lseAtomics;

    private static byte[] readVirtualFile(String path) throws java.io.IOException {
        try (java.io.InputStream in = new java.io.FileInputStream(path);
             java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream()) {
            byte[] buf = new byte[4096];
            for (int n; (n = in.read(buf)) != -1; )
                out.write(buf, 0, n);
            return out.toByteArray();
        }
    }

    static Boolean auxvHasLseAtomics(byte[] auxv) {
        if (auxv == null || auxv.length < 16)
            return null;
        java.nio.ByteBuffer b = java.nio.ByteBuffer.wrap(auxv).order(java.nio.ByteOrder.LITTLE_ENDIAN);
        while (b.remaining() >= 16) {
            long type = b.getLong(), value = b.getLong();
            if (type == 0) break;   // AT_NULL
            if (type == 16)         // AT_HWCAP
                return (value & (1L << 8)) != 0;
        }
        return null;
    }

    static boolean cpuinfoHasLseAtomics(String cpuinfo) {
        if (cpuinfo == null || cpuinfo.isEmpty())
            return false;
        boolean sawFeatures = false;
        for (String line : cpuinfo.split("\n")) {
            int colon = line.indexOf(':');
            if (colon < 0) continue;
            if (!line.substring(0, colon).trim().equalsIgnoreCase("Features")) continue;
            sawFeatures = true;
            boolean hasAtomics = false;
            for (String token : line.substring(colon + 1).trim().split("\\s+")) {
                if (token.equals("atomics")) {
                    hasAtomics = true;
                    break;
                }
            }
            if (!hasAtomics)
                return false;
        }
        return sawFeatures;
    }

    /**
     * ARMv8.1 LSE atomics (HWCAP_ATOMICS). Wine's ARM64 build uses them unconditionally (its
     * ntdll contains `casal`), so it dies with SIGILL on ARMv8.0 CPUs such as the Cortex-A53 in a
     * Galaxy A20. Release APKs run with PR_SET_DUMPABLE=0 so /proc/self/auxv is unreadable
     * (EACCES); fall back to /proc/cpuinfo where Linux arm64 exposes HWCAP_ATOMICS as "atomics".
     */
    static synchronized boolean lseAtomics() {
        if (lseAtomics != null)
            return lseAtomics;
        try {
            Boolean fromAuxv = auxvHasLseAtomics(readVirtualFile("/proc/self/auxv"));
            if (fromAuxv != null)
                return lseAtomics = fromAuxv;
        } catch (Exception ignored) {
            // Release builds set PR_SET_DUMPABLE=0, denying /proc/self/auxv; fall back below.
        }
        boolean supported = false;
        try {
            String cpuinfo = new String(readVirtualFile("/proc/cpuinfo"), java.nio.charset.StandardCharsets.UTF_8);
            supported = cpuinfoHasLseAtomics(cpuinfo);
        } catch (Exception ignored) {
            // Unreadable cpuinfo: box64 is the safe choice, it runs on every ARMv8 phone.
        }
        return lseAtomics = supported;
    }

    /** How x86 Windows code runs: natively on x86_64, translated by box64 or FEX on ARM. */
    static String engine(Context ctx) {
        String chosen = ctx.getSharedPreferences("runtime", Context.MODE_PRIVATE).getString("engine", null);
        boolean arm = arch().equals("aarch64");
        // "native" only exists for x86_64; ignore a preference left over from another install.
        if (arm && "native".equals(chosen))
            chosen = null;
        // FEX runs Soda's ARM64EC Wine, but that build requires ARMv8.1 LSE atomics. On older
        // CPUs (A53/A57/A72/A73) use box64 with the x86_64 build instead of crashing in wineboot.
        if (chosen != null && !(arm && chosen.equals("fex") && !lseAtomics()))
            return chosen;
        // Keep the preference override for devices where a particular Studio build needs box64.
        return !arm ? "native" : lseAtomics() ? "fex" : "box64";
    }

    /** Avoid starting an empty, WebView2-backed Studio while a constrained phone shows Places. */
    public static boolean lowMemoryDevice(Context ctx) {
        ActivityManager am = (ActivityManager) ctx.getSystemService(Context.ACTIVITY_SERVICE);
        ActivityManager.MemoryInfo info = new ActivityManager.MemoryInfo();
        if (am != null)
            am.getMemoryInfo(info);
        return (am != null && am.isLowRamDevice())
                || (info.totalMem > 0 && info.totalMem <= 8L * 1024L * 1024L * 1024L);
    }

    /** 0: enough memory for MORE_MB on top; 1: Android would soon end apps, large ones like this first; 2: it is doing so. */
    public static int memoryShort(Context ctx, int moreMb) {
        ActivityManager am = (ActivityManager) ctx.getSystemService(Context.ACTIVITY_SERVICE);
        if (am == null) return 0;
        // (To try it on a computer's emulator: a file with the number.)
        File pretend = new File(ctx.getFilesDir(), "memory-short");
        if (player.studiodroid.BuildConfig.DEBUG && pretend.exists()) return (int) pretend.length();
        ActivityManager.MemoryInfo info = new ActivityManager.MemoryInfo();
        am.getMemoryInfo(info);
        return info.lowMemory ? 2 : info.availMem - moreMb * 1024L * 1024L < 2 * info.threshold ? 1 : 0;
    }

    /**
     * Phones with less RAM than a 6 GB POCO F1, the smallest phone Studio was tuned on (Android
     * reports a 6 GB phone as about 5.5 GB). On a 3 GB Galaxy A20 Studio filled RAM and 2 GB of
     * swap at the sign-in screen, so these get the strictest trims (SD_LOW_MEMORY=2).
     */
    public static boolean veryLowMemoryDevice(Context ctx) {
        ActivityManager am = (ActivityManager) ctx.getSystemService(Context.ACTIVITY_SERVICE);
        ActivityManager.MemoryInfo info = new ActivityManager.MemoryInfo();
        if (am != null)
            am.getMemoryInfo(info);
        return info.totalMem > 0 && info.totalMem < 5L * 1024L * 1024L * 1024L;
    }

    /**
     * "Memory saver" (Studio settings): the strictest trims (SD_LOW_MEMORY=2). Default ON for
     * 3 GB devices and smaller (unsupportedRam); optional (default OFF) for 4-5 GB and 6 GB+ phones.
     */
    public static boolean memorySaver(Context ctx) {
        android.content.SharedPreferences p = ctx.getSharedPreferences("runtime", Context.MODE_PRIVATE);
        if (p.contains("memorySaver"))
            return p.getBoolean("memorySaver", false);
        return unsupportedRam(ctx);
    }

    public static void setMemorySaver(Context ctx, boolean on) {
        ctx.getSharedPreferences("runtime", Context.MODE_PRIVATE).edit().putBoolean("memorySaver", on).apply();
    }

    /** Tighter DXVK Vulkan memory slabs (16 MB chunks, 192 MB cap). Default ON for <= 3 GB, optional for 4 GB+. */
    public static boolean optDxvkSlabs(Context ctx) {
        android.content.SharedPreferences p = ctx.getSharedPreferences("runtime", Context.MODE_PRIVATE);
        if (p.contains("optDxvkSlabs"))
            return p.getBoolean("optDxvkSlabs", false);
        return unsupportedRam(ctx);
    }

    public static void setOptDxvkSlabs(Context ctx, boolean on) {
        ctx.getSharedPreferences("runtime", Context.MODE_PRIVATE).edit().putBoolean("optDxvkSlabs", on).apply();
    }

    /** Trim heavy optional built-in React/Roact plugins (studio.sh: 10 in mobile mode, ~75 in desktop mode). Default ON for <= 3 GB, optional for 4 GB+. */
    public static boolean optTrimPlugins(Context ctx) {
        android.content.SharedPreferences p = ctx.getSharedPreferences("runtime", Context.MODE_PRIVATE);
        if (p.contains("optTrimPlugins"))
            return p.getBoolean("optTrimPlugins", false);
        return unsupportedRam(ctx);
    }

    public static void setOptTrimPlugins(Context ctx, boolean on) {
        ctx.getSharedPreferences("runtime", Context.MODE_PRIVATE).edit().putBoolean("optTrimPlugins", on).apply();
    }

    /** Desktop mode trims them by itself when memory is short as it starts ("Trim automatically", on by default). */
    public static boolean autoTrimDesktop(Context ctx) {
        return ctx.getSharedPreferences("runtime", Context.MODE_PRIVATE).getBoolean("autoTrimDesktop", true);
    }

    public static void setAutoTrimDesktop(Context ctx, boolean on) {
        ctx.getSharedPreferences("runtime", Context.MODE_PRIVATE).edit().putBoolean("autoTrimDesktop", on).apply();
    }

    /** Free RAM and swap desktop mode should start with: Play of a Baseplate takes about 4 GB of it with every
     * built-in plugin (POCO F1, 2026-12-31), and a real place needs room on top. */
    static final int DESKTOP_NEEDS_MB = 6000;
    /** The Studio being started is a desktop one that memory is short for. */
    static volatile boolean desktopShort;

    /** MEMINFO: the lines of /proc/meminfo. RANSHORT: Android asked for memory back in the last desktop session. */
    static boolean desktopShort(java.util.List<String> meminfo, boolean ranShort) {
        long kb = 0;
        boolean known = false;
        for (String line : meminfo) {
            if (!line.startsWith("MemAvailable:") && !line.startsWith("SwapFree:")) continue;
            known |= line.startsWith("MemAvailable:");
            kb += Long.parseLong(line.replaceAll("\\D", ""));
        }
        return ranShort || known && kb < DESKTOP_NEEDS_MB * 1024L;
    }

    /** Before Studio starts. True: a desktop Studio starts without the optional plugins because memory is short. */
    static boolean checkDesktopMemory(Context ctx, boolean mobile) {
        desktopShort = false;
        if (mobile || !autoTrimDesktop(ctx) || optTrimPlugins(ctx) || memorySaver(ctx)) return false;
        android.content.SharedPreferences p = ctx.getSharedPreferences("runtime", Context.MODE_PRIVATE);
        boolean ranShort = p.getBoolean("desktopRanShort", false);
        if (ranShort) p.edit().remove("desktopRanShort").apply();
        java.util.List<String> meminfo = new ArrayList<>();
        try {
            meminfo = java.nio.file.Files.readAllLines(new File("/proc/meminfo").toPath());
        } catch (java.io.IOException e) {
            android.util.Log.w("Runtime", "meminfo: " + e);
        }
        return desktopShort = desktopShort(meminfo, ranShort);
    }

    /** Android wants memory back while desktop mode runs: Studio can't unload plugins, so its next start leaves them out. */
    public static void desktopRanShort(Context ctx) {
        ctx.getSharedPreferences("runtime", Context.MODE_PRIVATE).edit().putBoolean("desktopRanShort", true).apply();
    }

    /** Cap Mesa shader cache at 64 MB instead of 128 MB. Default ON for <= 3 GB, optional for 4 GB+. */
    public static boolean optSmallShaderCache(Context ctx) {
        android.content.SharedPreferences p = ctx.getSharedPreferences("runtime", Context.MODE_PRIVATE);
        if (p.contains("optSmallShaderCache"))
            return p.getBoolean("optSmallShaderCache", false);
        return unsupportedRam(ctx);
    }

    public static void setOptSmallShaderCache(Context ctx, boolean on) {
        ctx.getSharedPreferences("runtime", Context.MODE_PRIVATE).edit().putBoolean("optSmallShaderCache", on).apply();
    }

    /** True when every optional memory optimization is enabled (including cloud plugins disabled). */
    public static boolean allMemoryOptsEnabled(Context ctx) {
        return memorySaver(ctx) && optDxvkSlabs(ctx) && optTrimPlugins(ctx)
                && optSmallShaderCache(ctx) && !cloudPlugins(ctx);
    }

    /** Apply or clear all memory optimizations at once. */
    public static void setAllMemoryOpts(Context ctx, boolean on) {
        ctx.getSharedPreferences("runtime", Context.MODE_PRIVATE).edit()
                .putBoolean("memorySaver", on)
                .putBoolean("optDxvkSlabs", on)
                .putBoolean("optTrimPlugins", on)
                .putBoolean("optSmallShaderCache", on)
                .putBoolean("cloudPlugins", !on)
                .apply();
    }

    /**
     * Whether Studio loads the user's Roblox cloud plugins automatically in mobile mode.
     * Enabled by default on 4 GB+ devices; disabled by default on <= 3 GB devices
     * (where the Places low-memory popup and Settings let the user toggle it on or off).
     */
    public static boolean cloudPlugins(Context ctx) {
        android.content.SharedPreferences p = ctx.getSharedPreferences("runtime", Context.MODE_PRIVATE);
        if (p.contains("cloudPlugins"))
            return p.getBoolean("cloudPlugins", true);
        return !unsupportedRam(ctx);
    }

    public static void setCloudPlugins(Context ctx, boolean on) {
        ctx.getSharedPreferences("runtime", Context.MODE_PRIVATE).edit().putBoolean("cloudPlugins", on).apply();
    }

    /**
     * "Offline mode" (local files only): skips Roblox cloud APIs/updates and routes Studio's internal
     * requests through a loopback cache proxy so local .rbxl/.rbxlx files open and render offline.
     */
    public static boolean offlineMode(Context ctx) {
        boolean on = ctx.getSharedPreferences("runtime", Context.MODE_PRIVATE).getBoolean("offlineMode", false);
        syncOfflineMarker(ctx, on);
        return on;
    }

    public static void setOfflineMode(Context ctx, boolean on) {
        ctx.getSharedPreferences("runtime", Context.MODE_PRIVATE).edit().putBoolean("offlineMode", on).apply();
        syncOfflineMarker(ctx, on);
    }

    private static void syncOfflineMarker(Context ctx, boolean on) {
        try {
            File marker = new File(rootfs(ctx), "root/.studio-droid-offline");
            if (on) {
                if (!marker.exists() && marker.getParentFile() != null && marker.getParentFile().isDirectory())
                    java.nio.file.Files.write(marker.toPath(), "1\n".getBytes(java.nio.charset.StandardCharsets.UTF_8));
            } else if (marker.exists()) {
                //noinspection ResultOfMethodCallIgnored
                marker.delete();
            }
        } catch (Exception ignored) {
        }
    }

    /**
     * 3 GB phones and smaller: unsupported. Studio peaks at about 2 GB (more under box64); a 2.7 GB
     * Galaxy A20 was killed at the sign-in page, and a simulated 3 GB emulator took 7 minutes to open
     * a place. Android reports 4 GB phones as about 3.5-3.8 GB and 3 GB phones as 2.7-2.9 GB, so the
     * line sits between them. The app still runs; it only warns.
     */
    public static boolean unsupportedRam(Context ctx) {
        ActivityManager am = (ActivityManager) ctx.getSystemService(Context.ACTIVITY_SERVICE);
        ActivityManager.MemoryInfo info = new ActivityManager.MemoryInfo();
        if (am != null)
            am.getMemoryInfo(info);
        return info.totalMem > 0 && info.totalMem < 3300L * 1024L * 1024L;
    }

    /** The phone's RAM as Android reports it, in GB with one decimal ("2.7"). */
    public static String totalRamGb(Context ctx) {
        ActivityManager am = (ActivityManager) ctx.getSystemService(Context.ACTIVITY_SERVICE);
        ActivityManager.MemoryInfo info = new ActivityManager.MemoryInfo();
        if (am != null)
            am.getMemoryInfo(info);
        return String.format(java.util.Locale.US, "%.1f", info.totalMem / (1024.0 * 1024.0 * 1024.0));
    }

    /** True on tablets (smallest width >= 600 dp). Used to lock landscape and keep tablet scaling snappy. */
    public static boolean isTablet(Context ctx) {
        return ctx.getResources().getConfiguration().smallestScreenWidthDp >= 600;
    }

    /** True when Adreno/Turnip hardware Vulkan is available; false on Mali, PowerVR, and x86_64 software Vulkan. */
    public static boolean hasTurnip() {
        return arch().equals("aarch64") && new File("/dev/kgsl-3d0").exists();
    }

    public static boolean hasMaliNode() {
        return arch().equals("aarch64") && !hasTurnip() && new File("/dev/mali0").exists();
    }

    // Some phones report only an MT chipset ID, particularly before Android 12.
    // env.sh still checks the actual GPU, page size and Vulkan device before use.
    static boolean mediaTek(String manufacturer, String model, String hardware) {
        return manufacturer.regionMatches(true, 0, "MediaTek", 0, 8)
                || model.matches("(?i)mt[0-9]{4}.*") || hardware.matches("(?i)mt[0-9]{4}.*");
    }

    public static boolean panVkEnabled(Context ctx) {
        if (!hasMaliNode()) return false;
        boolean auto = Build.VERSION.SDK_INT >= 31
                ? mediaTek(Build.SOC_MANUFACTURER, Build.SOC_MODEL, Build.HARDWARE)
                : mediaTek("", "", Build.HARDWARE);
        // A user who explicitly switched back to software stays on software after an update.
        return ctx.getSharedPreferences("runtime", Context.MODE_PRIVATE).getBoolean("panVkG57", auto);
    }

    public static void setPanVkEnabled(Context ctx, boolean enabled) {
        ctx.getSharedPreferences("runtime", Context.MODE_PRIVATE).edit().putBoolean("panVkG57", enabled).apply();
    }

    /** Supported resolution scale percentages (0 = Auto). Any percent in the custom range is also accepted. */
    public static final int[] RESOLUTION_SCALES = {0, 40, 50, 60, 75, 100};
    public static final int MIN_RESOLUTION_SCALE = 10;
    public static final int MAX_RESOLUTION_SCALE = 100;

    /** User's chosen resolution scale percent (0 = Auto, else 10..100). */
    public static int resolutionScale(Context ctx) {
        int v = ctx.getSharedPreferences("runtime", Context.MODE_PRIVATE).getInt("resolutionScale", 0);
        return v == 0 || (v >= MIN_RESOLUTION_SCALE && v <= MAX_RESOLUTION_SCALE) ? v : 0;
    }

    public static void setResolutionScale(Context ctx, int percent) {
        int save = percent == 0 || (percent >= MIN_RESOLUTION_SCALE && percent <= MAX_RESOLUTION_SCALE)
                ? percent : 0;
        ctx.getSharedPreferences("runtime", Context.MODE_PRIVATE).edit().putInt("resolutionScale", save).apply();
    }

    /** Automatic resolution scale percent for this device when Resolution scale is set to Auto. */
    public static int autoResolutionScalePercent(Context ctx) {
        if (!hasTurnip())
            return isTablet(ctx) ? 40 : 45;
        if (isTablet(ctx))
            return 50;
        return lowMemoryDevice(ctx) ? 60 : 100;
    }

    /** Effective linear scale factor (0.10..1.00) applied to mobile viewport pixels. */
    public static float effectiveResolutionScale(Context ctx) {
        int chosen = resolutionScale(ctx);
        return screenScale(chosen > 0 ? chosen : autoResolutionScalePercent(ctx),
                android.util.DisplayMetrics.DENSITY_DEVICE_STABLE,
                ctx.getResources().getDisplayMetrics().densityDpi) / 100f;
    }

    /** PERCENT is meant for the phone's own screen. A window on a PC (scrcpy) or a monitor has far larger pixels:
     *  at 40% a game's buttons, sized in pixels, came out 2.5 times too big there and blurred. As many pixels an inch
     *  as on the phone. (The phone's own "Display size" setting changes the density too, by less: no change for it.) */
    static int screenScale(int percent, int phoneDensity, int density) {
        if (density <= 0 || phoneDensity < density * 1.4f) return percent;
        return Math.min(100, Math.round(percent * phoneDensity / (float) density));
    }

    /** What Studio is started with: 0 (Auto, no limit of its own) or the percent for the screen the app is on. */
    static int startResolutionScale(Context ctx) {
        return resolutionScale(ctx) == 0 ? 0 : Math.round(effectiveResolutionScale(ctx) * 100);
    }

    /** Internal X11 size for mobile mode; the renderer scales this back to the phone's full view. */
    public static int mobilePixels(Context ctx, int pixels) {
        return Math.max(1, Math.round(pixels * effectiveResolutionScale(ctx)));
    }

    /**
     * PRoot and its libraries, copied from the APK's assets into the app's files (where a targetSdk 28
     * app may execute them) whenever the APK changes.
     */
    static synchronized File bin(Context ctx) {
        File dir = new File(ctx.getFilesDir(), "bin");
        File stamp = new File(dir, ".apk");
        String apk = String.valueOf(new File(ctx.getApplicationInfo().sourceDir).lastModified());
        try {
            if (stamp.exists() && apk.equals(new String(java.nio.file.Files.readAllBytes(stamp.toPath()))))
                return dir;
            //noinspection ResultOfMethodCallIgnored
            dir.mkdirs();
            String abi = arch().equals("aarch64") ? "arm64-v8a" : "x86_64";
            for (String name : ctx.getAssets().list("bin/" + abi)) {
                // Write a new file and rename it over the old one: the old one may be running
                // (Studio's PRoot), and overwriting a running program fails with "text file busy".
                File out = new File(dir, name), part = new File(dir, name + ".part");
                try (java.io.InputStream in = ctx.getAssets().open("bin/" + abi + "/" + name);
                     java.io.OutputStream os = new java.io.FileOutputStream(part)) {
                    byte[] buf = new byte[1 << 16];
                    for (int n; (n = in.read(buf)) > 0; )
                        os.write(buf, 0, n);
                }
                android.system.Os.chmod(part.getPath(), 0700);
                android.system.Os.rename(part.getPath(), out.getPath());
            }
            java.nio.file.Files.write(stamp.toPath(), apk.getBytes());
        } catch (Exception e) {
            throw new RuntimeException("cannot install PRoot", e);
        }
        return dir;
    }

    /**
     * Studio's UI scale as a DPI: 60% of Android's own scale reads like a desktop app held at phone
     * distance (420 dpi phone -> 144 DPI, 150%). The X server reports the same DPI, since Wine scales
     * windows by the ratio between the display's DPI and Windows' DPI when they differ.
     */
    /** The display's full size in pixels (system bars included). */
    public static android.graphics.Point realSize(Context ctx) {
        android.graphics.Point p = new android.graphics.Point();
        ((android.view.WindowManager) ctx.getSystemService(Context.WINDOW_SERVICE)).getDefaultDisplay().getRealSize(p);
        return p;
    }

    static int studioDpiFor(int density, boolean compact) {
        // Compact layouts scale panels on Android. At 120 DPI Qt reports logical
        // coordinates but Wine draws at 125%, shifting the crop and touch targets.
        if (compact) return 96;
        return Math.max(96, Math.min(240, Math.round(96f * density / 160 * 0.6f / 24) * 24));
    }

    public static int studioDpi(Context ctx) {
        int density = ctx.getResources().getDisplayMetrics().densityDpi;
        return studioDpiFor(density, lowMemoryDevice(ctx) || !isTablet(ctx));
    }

    public static File rootfs(Context ctx) {
        // Never unpack Void over an existing Arch runtime or an interrupted Arch download.
        return new File(ctx.getFilesDir(), "rootfs-void");
    }

    public static File logFile(Context ctx, String name) {
        File dir = new File(ctx.getFilesDir(), "logs");
        //noinspection ResultOfMethodCallIgnored
        dir.mkdirs();
        return new File(dir, name + ".log");
    }

    /**
     * The rootfs's /dev/shm. Android has none, and Wine's fsync keeps its shared memory there (shm_open): without it
     * env.sh's probe (winesync.py) found fsync unusable on kernels that have futex_waitv. Wine's server unlinks its
     * old file of a prefix when it starts, so nothing in here outlives the next run.
     */
    static File shmDir(Context ctx) {
        File dir = new File(ctx.getFilesDir(), "shm");
        //noinspection ResultOfMethodCallIgnored
        dir.mkdirs();
        return dir;
    }

    /**
     * The kernel's release (uname -r) for env.sh's fast-sync cache key: Android's SELinux denies apps
     * /proc/sys/kernel/osrelease and /proc/version, and uname() costs no process here.
     */
    static String kernelRelease() {
        try {
            return android.system.Os.uname().release;
        } catch (Exception e) {
            return "";
        }
    }

    /**
     * A process running `bash /opt/studio-droid/scripts/SCRIPT ARGS...` inside the rootfs.
     * fakeRoot makes PRoot report uid 0 (XBPS needs it); everything else runs as the app's user.
     */
    public static ProcessBuilder script(Context ctx, boolean fakeRoot, String script, String... args) {
        String lib = bin(ctx).getAbsolutePath();
        File tmp = XServerService.tmpDir(ctx);
        List<String> cmd = new ArrayList<>(Arrays.asList(lib + "/libproot.so", "--kill-on-exit"));
        if (fakeRoot) {
            cmd.add("-0");
            // Android apps can't create hard links, and Void packages ship some (glibc's getconf
            // entries): XBPS failed with "Permission denied". PRoot stands in with symlinks.
            cmd.add("--link2symlink");
        }
        cmd.addAll(Arrays.asList("-r", rootfs(ctx).getAbsolutePath(), "-w", "/root",
                "-b", "/dev", "-b", shmDir(ctx).getAbsolutePath() + ":/dev/shm",
                "-b", "/proc", "-b", "/sys", "-b", tmp.getAbsolutePath() + ":/tmp",
                "-b", "/system", "-b", "/vendor"));
        if (new File("/apex").isDirectory())
            cmd.addAll(Arrays.asList("-b", "/apex"));
        cmd.addAll(Arrays.asList("/usr/bin/env", "-i",
                "SD_PANVK_REQUESTED=" + (panVkEnabled(ctx) ? "1" : "0"),
                "SD_SOC_MODEL=" + (Build.VERSION.SDK_INT >= 31 ? Build.SOC_MODEL : Build.HARDWARE),
                "SD_BOARD_PLATFORM=" + Build.HARDWARE,
                "SD_ARCH=" + arch(), "SD_ENGINE=" + engine(ctx),
                "SD_LOW_MEMORY=" + (memorySaver(ctx) ? "2" : lowMemoryDevice(ctx) ? "1" : "0"),
                "SD_CLOUD_PLUGINS=" + (cloudPlugins(ctx) ? "1" : "0"),
                "SD_OPT_DXVK_SLABS=" + (optDxvkSlabs(ctx) ? "1" : "0"),
                "SD_OPT_TRIM_PLUGINS=" + (optTrimPlugins(ctx) || desktopShort ? "1" : "0"),
                "SD_OPT_SMALL_SHADER_CACHE=" + (optSmallShaderCache(ctx) ? "1" : "0"),
                "SD_RES_SCALE=" + startResolutionScale(ctx),
                "SD_OFFLINE=" + (offlineMode(ctx) ? "1" : "0"),
                "SD_TZ=" + java.util.TimeZone.getDefault().getID(),
                "SD_DPI=" + studioDpi(ctx),
                "SD_DENSITY=" + ctx.getResources().getDisplayMetrics().densityDpi,
                "SD_TABLET=" + (isTablet(ctx) ? "1" : "0"),
                "SD_DISPLAY_W=" + realSize(ctx).x, "SD_DISPLAY_H=" + realSize(ctx).y,
                "SD_KERNEL=" + kernelRelease(),
                "/bin/bash", "/opt/studio-droid/scripts/" + script));
        cmd.addAll(Arrays.asList(args));

        ProcessBuilder pb = new ProcessBuilder(cmd);
        Map<String, String> env = pb.environment();
        env.put("PROOT_TMP_DIR", tmp.getAbsolutePath());
        env.put("PROOT_LOADER", lib + "/libproot_loader.so");
        // 32-bit x86 programs (Wine's WoW64 side, e.g. WebView2's setup) need PRoot's 32-bit loader.
        if (new File(lib, "libproot_loader32.so").exists())
            env.put("PROOT_LOADER_32", lib + "/libproot_loader32.so");
        env.put("LD_LIBRARY_PATH", lib);
        env.put("TMPDIR", tmp.getAbsolutePath());
        pb.redirectErrorStream(true);
        return pb;
    }
}

package player.studiodroid.runtime;

import player.studiodroid.BuildConfig;
import android.app.Service;
import android.content.Intent;
import android.os.IBinder;
import android.util.Log;

import java.io.File;
import java.io.IOException;
import java.util.Map;

/**
 * Keeps the embedded Termux:X11 server running in a child process of this app.
 *
 * The server is lorie's CmdEntryPoint started through app_process with this APK as its class
 * path, the same way the `termux-x11` command starts it, but as this app's own uid and SELinux
 * domain, so the display activity can talk to it over binder.
 */
public class XServerService extends Service {
    private static final String TAG = "StudioDroid";
    static final String DISPLAY = ":0";

    private volatile Process server;
    private static volatile Process liveServer;
    private volatile boolean destroyed;

    public static boolean isServerAlive() {
        Process p = liveServer;
        return p != null && p.isAlive();
    }
    /** Starts the server off the main thread: the stale-server /proc scan and the xkb unpack are disk work. */
    private final java.util.concurrent.ExecutorService starter = java.util.concurrent.Executors.newSingleThreadExecutor();

    /**
     * Lorie's tuning knobs. env.sh exports the same LORIE_* names, but only inside PRoot, which
     * neither this app's renderer nor the app_process X server inherits. Same defaults and the same
     * experiment files (/root/.studio-droid-*) as env.sh, read here for the Android processes.
     */
    static Map<String, String> lorieTuning(android.content.Context ctx) {
        Map<String, String> env = new java.util.LinkedHashMap<>();
        File root = new File(Runtime.rootfs(ctx), "root");
        env.put("LORIE_DRAW_ON_DEMAND", knob(root, ".studio-droid-draw-on-demand", "0"));
        env.put("LORIE_POST_SWAP_CLEAR", knob(root, ".studio-droid-post-swap-clear", "1"));
        // Still-screen Choreographer backoff (10 Hz over a picture with nothing to draw, woken by any change).
        env.put("LORIE_IDLE_BACKOFF", knob(root, ".studio-droid-idle-backoff", "1"));
        String relock = knob(root, ".studio-droid-frame-relock", null);
        if (relock != null)
            env.put("LORIE_FRAME_AHB_RELOCK", relock);
        return env;
    }

    private static String knob(File root, String name, String fallback) {
        try {
            String v = new String(java.nio.file.Files.readAllBytes(new File(root, name).toPath())).trim();
            return v.matches("-?\\d+") ? v : fallback;
        } catch (IOException | RuntimeException e) {
            return fallback;
        }
    }

    /** The renderer (this process) reads the knobs once, at its first frame. */
    private static void applyTuning(Map<String, String> env) {
        for (Map.Entry<String, String> e : env.entrySet()) {
            try {
                android.system.Os.setenv(e.getKey(), e.getValue(), true);
            } catch (android.system.ErrnoException ignored) {
            }
        }
    }

    /** Directory used as the server's TMPDIR: the socket is $TMPDIR/.X11-unix/X0. */
    public static File tmpDir(android.content.Context ctx) {
        File dir = new File(ctx.getFilesDir(), "tmp");
        //noinspection ResultOfMethodCallIgnored
        dir.mkdirs();
        return dir;
    }

    @Override
    public void onCreate() {
        super.onCreate();
        startForeground(RunningNotification.ID, RunningNotification.create(this));
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        starter.execute(this::startServer);
        // Not sticky: a revived service would start an idle ~150 MB X server with no app to show it.
        // HomeActivity starts it again whenever the display is needed.
        return START_NOT_STICKY;
    }

    /** Keyboard layouts for the server (xkeyboard-config), unpacked from assets once per version. */
    private File xkbDir() throws IOException {
        File dir = new File(getFilesDir(), "xkb");
        File stamp = new File(dir, ".version");
        String version = String.valueOf(BuildConfig.VERSION_CODE);
        if (stamp.exists() && version.equals(new String(java.nio.file.Files.readAllBytes(stamp.toPath()))))
            return dir;
        try (java.util.zip.ZipInputStream zip = new java.util.zip.ZipInputStream(getAssets().open("xkb.zip"))) {
            java.util.zip.ZipEntry e;
            byte[] buf = new byte[65536];
            while ((e = zip.getNextEntry()) != null) {
                File out = new File(dir, e.getName());
                //noinspection ResultOfMethodCallIgnored
                out.getParentFile().mkdirs();
                try (java.io.FileOutputStream os = new java.io.FileOutputStream(out)) {
                    for (int n; (n = zip.read(buf)) > 0; )
                        os.write(buf, 0, n);
                }
            }
        }
        java.nio.file.Files.write(stamp.toPath(), version.getBytes());
        return dir;
    }

    private synchronized void startServer() {
        if (destroyed || (server != null && server.isAlive()))
            return;
        // A server from an earlier app process (killed by the system) still holds the display socket
        // and ~150 MB. This process starts its own, so any other one is stale.
        killStaleServers();
        File xkb;
        try {
            xkb = xkbDir();
        } catch (IOException e) {
            Log.e(TAG, "Failed to unpack keyboard layouts", e);
            return;
        }
        File tmp = tmpDir(this);
        // A stale socket or lock from a killed server makes the new one refuse to start.
        new File(tmp, ".X11-unix/X0").delete();
        new File(tmp, ".X0-lock").delete();

        String apk = getApplicationInfo().sourceDir;
        java.util.ArrayList<String> command = new java.util.ArrayList<>(java.util.Arrays.asList(
                "/system/bin/app_process", "-Xnoimage-dex2oat", "-Djava.class.path=" + apk, "/system/bin",
                "com.termux.x11.CmdEntryPoint", DISPLAY, "-ac", "-audit", "4",
                "-dpi", String.valueOf(Runtime.studioDpi(this))));
        // Let Lorie probe AHardwareBuffer support. It avoids a CPU framebuffer copy and falls back
        // in native code on drivers that cannot share those buffers safely.
        if (getSharedPreferences("runtime", MODE_PRIVATE).getBoolean("legacyDrawing", false))
            command.add(command.size() - 2, "-legacy-drawing");
        ProcessBuilder pb = new ProcessBuilder(command);
        Map<String, String> env = pb.environment();
        Map<String, String> tuning = lorieTuning(this);
        applyTuning(tuning);
        env.putAll(tuning);
        env.put("TMPDIR", tmp.getAbsolutePath());
        env.put("XKB_CONFIG_ROOT", xkb.getAbsolutePath());
        env.put("CLASSPATH", apk);
        pb.redirectErrorStream(true);
        pb.redirectOutput(new File(getFilesDir(), "xserver.log"));
        try {
            server = pb.start();
            liveServer = server;
            if (destroyed) {
                server.destroy();
                liveServer = null;
                return;
            }
            Log.i(TAG, "X server started, TMPDIR=" + tmp);
        } catch (IOException e) {
            Log.e(TAG, "Failed to start the X server", e);
        }
    }

    /** A display server left behind by an earlier app process has no clients and no surface; it just
     *  holds the socket and its framebuffer memory. */
    private static void killStaleServers() {
        File[] entries = new File("/proc").listFiles();
        if (entries == null)
            return;
        int self = android.os.Process.myPid();
        for (File entry : entries) {
            String name = entry.getName();
            if (name.isEmpty() || !Character.isDigit(name.charAt(0)))
                continue;
            int pid;
            try {
                pid = Integer.parseInt(name);
            } catch (NumberFormatException e) {
                continue;
            }
            if (pid == self)
                continue;
            String cmd;
            try {
                cmd = new String(java.nio.file.Files.readAllBytes(new File(entry, "cmdline").toPath()));
            } catch (Exception e) {
                continue;
            }
            if (cmd.contains("com.termux.x11.CmdEntryPoint"))
                android.os.Process.killProcess(pid);
        }
    }

    @Override
    public void onDestroy() {
        destroyed = true;
        starter.shutdownNow();
        Process p = server;
        if (p != null)
            p.destroy();
        if (liveServer == p)
            liveServer = null;
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}

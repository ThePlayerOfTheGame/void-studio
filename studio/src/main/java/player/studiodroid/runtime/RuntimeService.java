package player.studiodroid.runtime;

import player.studiodroid.BuildConfig;
import player.studiodroid.overlay.MobileOverlay;

import android.app.ActivityManager;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.os.IBinder;
import android.os.StatFs;
import android.util.Log;

import org.tukaani.xz.XZInputStream;

import java.io.BufferedInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PrintStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.Locale;
import java.util.zip.GZIPInputStream;

/**
 * Runs the long jobs in the background while the app may be out of view: first-time setup of the
 * Linux runtime, installing Roblox Studio with Roblox's own installer, and running Studio and the
 * touch editor. Progress goes to files/logs/*.log, which the home screen shows.
 */
public class RuntimeService extends Service {
    public static final String ACTION_SETUP = "setup";        // runtime + Studio install
    public static final String ACTION_SETUP_RUNTIME = "setup_runtime"; // runtime only; no Studio installer
    public static final String ACTION_STUDIO = "studio";      // start Studio (if not running)
    static final String ACTION_LINK = "link";            // pass a roblox-studio(-auth): link to Studio
    public static final String ACTION_OPEN = "open";            // open a place (link or file) from the place picker
    public static final String ACTION_CLOSE = "close";          // close the current Studio session
    public static final String ACTION_DESKTOP = "desktop";      // the running mobile Studio again, in desktop mode
    public static final String ACTION_CLOSE_PLACE = "close_place"; // ask Studio to close; never force unsaved work
    static final String ACTION_QUIT = "quit";                   // the notification's Close
    private static final String ACTION_FORCE_QUIT = "force_quit"; // its "Force close", once Studio stayed open
    private static final String TAG = "StudioDroid";

    // Void's dated, glibc ROOTFS images (not musl or full live/PLATFORMFS images).
    // Digests are pinned from the release's sha256sum.txt, not downloaded with each image.
    private static final String ROOTFS_ID = "void-glibc-20250202";
    private static final String VOID_BASE_URL = "https://repo-default.voidlinux.org/live/20250202/";
    private static final String VOID_AARCH64_SHA = "01a30f17ae06d4d5b322cd579ca971bc479e02cc284ec1e5a4255bea6bac3ce6";
    private static final String VOID_X86_64_SHA = "3f48e6673ac5907a897d913c97eb96edbfb230162731b4016562c51b3b8f1876";

    private static Thread setupThread;
    /** Counts setup runs, each with its own log: what a screen remembers of one is not the next's. */
    private static int setupRun;
    private static Process studio;
    /** Prevent the background warm launch from winning a service queue race with a place request. */
    private static volatile boolean placeOpenPending;

    public static synchronized boolean busy() {
        return setupThread != null && setupThread.isAlive();
    }

    public static synchronized int setupRun() {
        return setupRun;
    }

    public static synchronized boolean studioRunning() {
        return studio != null && studio.isAlive();
    }

    /** Counts Studio launches: a changed count means a new Studio (its DLLs loaded afresh). */
    private static volatile int studioStarts;

    public static int studioStarts() {
        return studioStarts;
    }

    public static synchronized boolean placePending() {
        return placeOpenPending;
    }

    /** A Studio launch is queued or unpacking the app's assets (startStudio, off the main thread). */
    private static volatile boolean studioStarting;
    /** Last place target handed to Studio (for Reopen after an unexpected exit / OOM kill). */
    private static volatile String lastTarget;

    /** The running Studio was started for mobile mode: without the ribbon and most other built-in plugins (studio.sh
     *  trim_mobile_plugins), its panels floated off screen. Desktop mode needs a Studio started for it. */
    private static volatile boolean startedMobile;

    public static boolean desktopNeedsRestart() {
        return startedMobile && (studioRunning() || studioStarting);
    }

    public static boolean studioStarting() {
        return studioStarting;
    }

    public static String lastTarget() {
        return lastTarget;
    }

    /** When the app last asked Studio to close (Home's Close Studio, Repair Void, an account switch, Studio Settings'
     *  apply, File > Close), uptime ms; 0 since Studio last started. */
    private static volatile long closeRequestedAt;

    /** Studio's last exit was asked for (within 2 minutes of the request), not a crash or Android's OOM kill. */
    public static boolean closedOnPurpose() {
        long at = closeRequestedAt;
        return at != 0 && android.os.SystemClock.uptimeMillis() - at < 120_000;
    }

    /** Exit code of the last RobloxStudioBeta.exe run (written by studio.sh), or -1 if unknown. */
    public static int lastStudioExitCode(Context ctx) {
        File f = new File(XServerService.tmpDir(ctx), "studio-droid-exit");
        if (!f.isFile()) return -1;
        try {
            return Integer.parseInt(new String(java.nio.file.Files.readAllBytes(f.toPath())).trim());
        } catch (Exception ignored) {
            return -1;
        }
    }

    /** Runs launches off the main thread: after an app update installAssets unpacks scripts and the ARM extras. */
    private final java.util.concurrent.ExecutorService starter = java.util.concurrent.Executors.newSingleThreadExecutor();

    public static boolean ready(Context ctx) {
        File root = Runtime.rootfs(ctx);
        File ready = new File(root, "opt/studio-droid/.ready");
        File engine = new File(root, "opt/studio-droid/.engine");
        File image = new File(root, "opt/studio-droid/.rootfs");
        if (!ready.exists() || !engine.exists() || !image.exists())
            return false;
        try {
            return ROOTFS_ID.equals(new String(java.nio.file.Files.readAllBytes(image.toPath())).trim())
                    && Runtime.engine(ctx).equals(new String(java.nio.file.Files.readAllBytes(engine.toPath())).trim());
        } catch (IOException e) {
            return false;
        }
    }

    /** Links Studio asks to open (xdg-open in the rootfs drops them here) go to Android's browser. */
    private android.os.FileObserver linkWatcher;

    private void watchLinks() {
        File dir = new File(XServerService.tmpDir(this), "studio-droid-open");
        //noinspection ResultOfMethodCallIgnored
        dir.mkdirs();
        linkWatcher = new android.os.FileObserver(dir.getAbsolutePath(), android.os.FileObserver.MOVED_TO) {
            @Override
            public void onEvent(int event, String name) {
                if (name == null || !name.endsWith(".url"))
                    return;
                File f = new File(dir, name);
                try {
                    String url = new String(java.nio.file.Files.readAllBytes(f.toPath())).trim();
                    //noinspection ResultOfMethodCallIgnored
                    f.delete();
                    if (url.startsWith("https://") || url.startsWith("http://"))
                        startActivity(new Intent(Intent.ACTION_VIEW, android.net.Uri.parse(url))
                                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
                    else if (url.startsWith("roblox-studio"))
                        passLink(url);
                } catch (Exception e) {
                    Log.e(TAG, "cannot open link", e);
                }
            }
        };
        linkWatcher.startWatching();
    }

    /**
     * A place from the place picker. One place at a time: each open place is a Studio process of its own
     * (over 2 GB), and two of them get the app killed for memory. So the open one is closed first, the
     * way its close button would (Studio asks about unsaved changes), and Studio starts again with the
     * new place once it has exited. If the user keeps the open place (Cancel), nothing else opens.
     */
    private void open(String target) {
        if (target == null || !ready(this))
            return;
        if (placeOpenPending)
            return;
        placeOpenPending = true;
        Log.i(TAG, "open requested");
        new Thread(() -> {
            try {
                if (!closedForAnother()) {
                    Log.i(TAG, "Studio is still open, cancelling the place switch");
                    MobileOverlay.cancelPlaceSwitch();
                    return;
                }
                if (!closePressed)
                    startStudio(target);
            } catch (IOException | InterruptedException e) {
                Log.e(TAG, "cannot close the open place", e);
                MobileOverlay.cancelPlaceSwitch();
            } finally {
                placeOpenPending = false;
            }
        }, "open place").start();
    }

    /** The running Studio asked to close so another can start; false when it stayed open (Cancel, a slow save). */
    private boolean closedForAnother() throws IOException, InterruptedException {
        Process running;
        synchronized (RuntimeService.class) {
            running = studio;
        }
        if (running == null || !running.isAlive())
            return true;
        if (!running.waitFor(askToClose() ? 35 : 3, java.util.concurrent.TimeUnit.SECONDS) && !closedByPrompt(running))
            return false;
        synchronized (RuntimeService.class) {
            if (studio == running)
                studio = null;
        }
        return true;
    }

    /** Studio's save prompt still up after the wait: its answer counts, however long the user takes over it. Studio
     *  can then take half a minute to exit (a save, or a hung shutdown fill.py ends); the place back in view for a
     *  while instead means Cancel. */
    private static boolean closedByPrompt(Process running) throws InterruptedException {
        if (!MobileOverlay.dialogShown())
            return false;
        long now = android.os.SystemClock.uptimeMillis(), answered = now, backSince = 0;
        while (now - answered < 60_000 && (backSince == 0 || now - backSince < 15_000)) {
            if (running.waitFor(500, java.util.concurrent.TimeUnit.MILLISECONDS))
                return true;
            now = android.os.SystemClock.uptimeMillis();
            if (MobileOverlay.dialogShown()) {
                answered = now;
                backSince = 0;
            } else if (!MobileOverlay.uiReady)
                backSince = 0;
            else if (backSince == 0)
                backSince = now;
        }
        return false;
    }

    /** restartInDesktop is waiting for Studio to close. */
    private static volatile boolean desktopPending;

    public static boolean desktopPending() {
        return desktopPending;
    }

    /**
     * Desktop mode for a Studio started in mobile mode: closed as its close button would (Studio asks about unsaved
     * changes), then started again in desktop mode with the place it had open. The app stays in mobile mode until
     * Studio has exited, so its save prompt shows as usual, and Cancel leaves everything as it was.
     */
    private void restartInDesktop(String target) {
        if (desktopPending) {   // asked again after Cancel, while the first request still waits: the prompt again
            closePlace();
            return;
        }
        if (placeOpenPending || !ready(this))
            return;
        placeOpenPending = desktopPending = true;
        starter.execute(() -> {   // (after a launch still under way)
            try {
                if (!closedForAnother()) {
                    Log.i(TAG, "Studio is still open, staying in mobile mode");
                    MobileOverlay.cancelPlaceSwitch();
                    return;
                }
                if (closePressed)
                    return;
                MobileOverlay.useDesktopMode(this);
                startStudio(target);
                MobileOverlay.reattach();
            } catch (IOException | InterruptedException e) {
                Log.e(TAG, "cannot restart Studio in desktop mode", e);
                MobileOverlay.cancelPlaceSwitch();
            } finally {
                placeOpenPending = desktopPending = false;
            }
        });
    }

    /** Close the current Studio session, e.g. the temporary start page used for sign-in. */
    private void closeStudio(boolean immediate) {
        new Thread(() -> {
            Process running;
            synchronized (RuntimeService.class) {
                running = studio;
            }
            if (running == null || !running.isAlive())
                return;
            try {
                if (immediate) {
                    // Sign-in Studio has no open place; send a brief close request and then terminate
                    // the Wine session promptly so its ~1.2 GB RAM is freed before Places opens a game.
                    Process closer = Runtime.script(this, false, "studio.sh", "close")
                            .redirectOutput(Runtime.logFile(this, "close")).start();
                    if (!closer.waitFor(4, java.util.concurrent.TimeUnit.SECONDS))
                        closer.destroyForcibly();
                    if (!running.waitFor(4, java.util.concurrent.TimeUnit.SECONDS))
                        stopSession(running);
                } else if (!running.waitFor(askToClose() ? 35 : 3, java.util.concurrent.TimeUnit.SECONDS)) {
                    return; // Cancel, a slow save or no window. Keep tracking the live session.
                }
            } catch (IOException | InterruptedException e) {
                Log.e(TAG, "cannot close Studio", e);
                return;
            }
            synchronized (RuntimeService.class) {
                if (studio == running)
                    studio = null;
            }
        }, "close Studio").start();
    }

    /** Studio did not close when asked: its Wine session ended (studio.sh stop), then the launcher's process. Killing
     *  only that process left RobloxStudioBeta.exe running behind PRoot (its save prompt up, 1+ GB) while the app
     *  said Studio was closed (emulator, 2026-11-28). */
    private void stopSession(Process running) throws IOException, InterruptedException {
        Process stopper = Runtime.script(this, false, "studio.sh", "stop")
                .redirectOutput(Runtime.logFile(this, "close")).start();
        if (!stopper.waitFor(15, java.util.concurrent.TimeUnit.SECONDS))
            stopper.destroyForcibly();
        if (!running.waitFor(10, java.util.concurrent.TimeUnit.SECONDS)) {
            running.destroyForcibly();
            running.waitFor(5, java.util.concurrent.TimeUnit.SECONDS);
        }
    }

    /** Request Studio's own close, without a timeout that could discard unsaved changes or ignore Cancel. */
    private void closePlace() {
        new Thread(() -> {
            if (!studioRunning()) return;
            try {
                askToClose();
            } catch (IOException | InterruptedException e) {
                Log.e(TAG, "cannot request close of the place", e);
            }
        }, "request close place").start();
    }

    /** Studio's own close button, so unsaved changes are asked about. False if Studio had no window to ask. */
    private boolean askToClose() throws IOException, InterruptedException {
        Process closer = Runtime.script(this, false, "studio.sh", "close")
                .redirectOutput(Runtime.logFile(this, "close")).start();
        if (!closer.waitFor(12, java.util.concurrent.TimeUnit.SECONDS)) {
            closer.destroyForcibly(); // Only the helper, never the Studio process or its save dialog.
            return true;
        }
        return closer.exitValue() != 1;
    }

    /** The notification's Close while it is under way; a later request to open Studio ends it. */
    private volatile Thread quitter;
    /** Close was pressed and nothing has asked for Studio since: a place still waiting to open is dropped. */
    private volatile boolean closePressed;

    private void cancelQuit() {
        closePressed = false;
        if (quitter == null)
            return;
        quitter.interrupt();
        quitter = null;
        show("Running", "Close", ACTION_QUIT);
    }

    /** The notification's Close. Studio is asked to close, and once it has, so does the app: its screens are finished
     *  and both services stopped, which takes the notification down. Studio is never forced without Force close: with
     *  a save prompt up, or a window that cannot be asked, it stays, and the notification says so and offers it. */
    private void quit(boolean force) {
        if (busy()) {   // stopping now would cut the download or install off half way
            show("Setup is still running. Close again once it is done.", "Close", ACTION_QUIT);
            return;
        }
        if (quitter != null)
            quitter.interrupt();
        closePressed = true;
        boolean pressedInApp = inFront();
        // Off the screen Studio is paced to a twentieth of its speed: too slow to close.
        MobileOverlay.holdStudioAwake(60_000);
        quitter = new Thread(() -> {
            try {
                while (studioStarting || !force && placeOpenPending)
                    Thread.sleep(200);
                Process running;
                synchronized (RuntimeService.class) {
                    running = studio;
                }
                boolean stay = false;
                if (running != null && running.isAlive()) {
                    closeRequestedAt = android.os.SystemClock.uptimeMillis();
                    show("Closing Studio…", null, null);
                    if (force) {
                        stopSession(running);
                    } else {
                        // No window to ask (still starting, or one the helper cannot find) is asked again a few
                        // times; it never ends the session, which could hold unsaved work.
                        for (int i = 0; i < 4 && !askToClose(); i++)
                            if (running.waitFor(3, java.util.concurrent.TimeUnit.SECONDS))
                                break;
                    }
                    if (!running.waitFor(20, java.util.concurrent.TimeUnit.SECONDS)) {
                        show("Studio is still open, maybe asking you to save. Tap to see. "
                                + "Force close loses unsaved changes.", "Force close", ACTION_FORCE_QUIT);
                        // Until it goes, or the user, having been away, is back in the app and deals with it there.
                        boolean away = !pressedInApp;
                        while (!stay && !running.waitFor(1, java.util.concurrent.TimeUnit.SECONDS)) {
                            if (inFront())
                                stay = away;
                            else
                                away = true;
                        }
                    }
                }
                boolean keep = stay;
                Thread self = Thread.currentThread();
                new android.os.Handler(android.os.Looper.getMainLooper()).post(() -> {
                    if (quitter != self)   // Studio was asked for again meanwhile
                        return;
                    quitter = null;
                    if (keep || !pressedInApp && inFront())   // the app was opened again: leave it open
                        show("Running", "Close", ACTION_QUIT);
                    else
                        finishApp();
                });
            } catch (IOException e) {
                Log.e(TAG, "cannot close from the notification", e);
                show("Running", "Close", ACTION_QUIT);
            } catch (InterruptedException ignored) {
                // another press took over
            }
        }, "quit");
        quitter.start();
    }

    private void finishApp() {
        for (ActivityManager.AppTask task : getSystemService(ActivityManager.class).getAppTasks())
            task.finishAndRemoveTask();
        MobileOverlay.endSignIn(this);
        stopService(new Intent(this, XServerService.class));
        stopSelf();   // not the Close's start id: any later start (a link) would have kept the service up
    }

    /** One of the app's screens is in front (a running service alone does not count). */
    private static boolean inFront() {
        ActivityManager.RunningAppProcessInfo info = new ActivityManager.RunningAppProcessInfo();
        ActivityManager.getMyMemoryState(info);
        return info.importance <= ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND;
    }

    private void show(String text, String label, String action) {
        getSystemService(NotificationManager.class).notify(RunningNotification.ID,
                RunningNotification.create(this, text, label, action));
    }

    private void passLink(String uri) {
        if (uri == null || !(uri.startsWith("roblox-studio:") || uri.startsWith("roblox-studio-auth:")) || !ready(this))
            return;
        try {
            Runtime.script(this, false, "studio.sh", "link", uri)
                    .redirectOutput(Runtime.logFile(this, "link")).start();
        } catch (IOException e) {
            Log.e(TAG, "cannot pass link to Studio", e);
        }
    }

    @Override
    public void onCreate() {
        super.onCreate();
        MobileOverlay.syncModeFromPrefs(this);
        MobileOverlay.install();
        watchLinks();
        StudioAudio.install(this);   // installs set up before Studio had sound
        startForeground(RunningNotification.ID, RunningNotification.create(this));
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent != null ? intent.getAction() : null;
        if (ACTION_STUDIO.equals(action) || ACTION_OPEN.equals(action) || ACTION_LINK.equals(action)
                || ACTION_DESKTOP.equals(action))
            cancelQuit();
        if (ACTION_SETUP.equals(action))
            startSetup(true);
        else if (ACTION_SETUP_RUNTIME.equals(action))
            startSetup(false);
        else if (ACTION_STUDIO.equals(action) && !placeOpenPending) {
            String arg = intent.getStringExtra("arg");
            studioStarting = true;
            starter.execute(() -> {
                try {
                    startStudio(arg);
                } finally {
                    studioStarting = false;
                }
            });
        }
        else if (ACTION_LINK.equals(action))
            passLink(intent.getStringExtra("uri"));
        else if (ACTION_DESKTOP.equals(action)) {
            closeRequestedAt = android.os.SystemClock.uptimeMillis();
            MobileOverlay.prepareClosePrompt();
            restartInDesktop(intent.getStringExtra("target"));
        }
        else if (ACTION_CLOSE.equals(action)) {
            closeRequestedAt = android.os.SystemClock.uptimeMillis();
            MobileOverlay.holdStudioAwake(60_000);   // (pressed at Home, Studio is off the screen: as in quit)
            closeStudio(intent.getBooleanExtra("immediate", false));
        } else if (ACTION_CLOSE_PLACE.equals(action)) {
            closeRequestedAt = android.os.SystemClock.uptimeMillis();
            MobileOverlay.prepareClosePrompt();
            closePlace();
        }
        else if (ACTION_QUIT.equals(action))
            quit(false);
        else if (ACTION_FORCE_QUIT.equals(action))
            quit(true);
        else if (ACTION_OPEN.equals(action)) {
            if (intent.getBooleanExtra("desktop", false)) {
                MobileOverlay.useDesktopMode(this);
            } else {
                MobileOverlay.setMobileMode(this, true);
                MobileOverlay.ensureMobileModeFile(this);
                String name = intent.getStringExtra("name");
                if (name != null && MobileOverlay.opening == null) {
                    MobileOverlay.opening = name;
                    MobileOverlay.placeName = name;
                }
            }
            open(intent.getStringExtra("target"));
        }
        return START_NOT_STICKY;
    }

    private synchronized void startSetup(boolean installStudio) {
        if (busy())
            return;
        setupRun++;
        setupThread = new Thread(() -> {
            File log = Runtime.logFile(this, "setup");
            // Keep the failed run: tapping Continue used to erase the only record of why it failed.
            File previous = Runtime.logFile(this, "setup.prev");
            if (log.exists() && (previous.delete() || !previous.exists()))
                //noinspection ResultOfMethodCallIgnored
                log.renameTo(previous);
            try (PrintStream out = new PrintStream(new FileOutputStream(log, false), true)) {
                try {
                    setup(out, installStudio);
                    out.println("[studio-droid] setup finished");
                } catch (Throwable e) {  // Errors too: a crash here would take the whole app down
                    out.println("[studio-droid] setup failed: " + e);
                    logSetupContext(out);
                    Log.e(TAG, "setup failed", e);
                }
            } catch (IOException e) {
                Log.e(TAG, "cannot write setup log", e);
            }
        }, "setup");
        setupThread.start();
    }

    /** Device, runtime and prefix state for setup logs (written at start and after any failure so tail() keeps it). */
    private void logSetupContext(PrintStream out) {
        try {
            ActivityManager.MemoryInfo mem = new ActivityManager.MemoryInfo();
            ActivityManager am = (ActivityManager) getSystemService(Context.ACTIVITY_SERVICE);
            if (am != null) am.getMemoryInfo(mem);
            long freeMb = -1;
            try {
                freeMb = new StatFs(getFilesDir().getPath()).getAvailableBytes() / (1024L * 1024L);
            } catch (Exception ignored) {}
            String soc = Build.VERSION.SDK_INT >= 31 ? " " + Build.SOC_MODEL : "";
            String chosen = getSharedPreferences("runtime", Context.MODE_PRIVATE).getString("engine", null);
            File root = Runtime.rootfs(this);
            File engineFile = new File(root, "opt/studio-droid/.engine");
            String prevEngine = "none";
            if (engineFile.exists()) {
                try {
                    prevEngine = new String(java.nio.file.Files.readAllBytes(engineFile.toPath())).trim();
                } catch (Exception ignored) {
                    prevEngine = "unreadable";
                }
            }
            String[] sodaList = new File(root, "opt/soda/lib/wine").list();
            if (sodaList != null) Arrays.sort(sodaList);
            File prefix = new File(root, "root/prefix");
            boolean turnip = new File("/dev/kgsl-3d0").exists()
                    && new File(root, "opt/turnip/share/vulkan/icd.d/freedreno_icd.aarch64.json").exists();
            int lowMem = Runtime.veryLowMemoryDevice(this) ? 2 : Runtime.lowMemoryDevice(this) ? 1 : 0;
            out.println("[studio-droid] app=" + BuildConfig.VERSION_NAME + " (" + BuildConfig.VERSION_CODE + ") "
                    + "device=" + Build.MANUFACTURER + " " + Build.MODEL
                    + " Android " + Build.VERSION.RELEASE + " (API " + Build.VERSION.SDK_INT + ") "
                    + "chip=" + Build.HARDWARE + soc + " abis=" + Arrays.toString(Build.SUPPORTED_ABIS));
            out.println(String.format(Locale.US,
                    "[studio-droid] ram=%.1f/%.1f GB freeStorage=%d MB arch=%s engine=%s (chosen=%s, lse=%s) gpu=%s lowMem=%d",
                    mem.availMem / 1073741824.0, mem.totalMem / 1073741824.0, freeMb,
                    Runtime.arch(), Runtime.engine(this), chosen == null ? "auto" : chosen,
                    Runtime.lseAtomics(), turnip ? "turnip" : Runtime.panVkEnabled(this) ? "panvk-requested" : "lavapipe", lowMem));
            out.println("[studio-droid] state: rootfs=" + new File(root, "opt/studio-droid/.rootfs").exists()
                    + " prevEngine=" + prevEngine
                    + " soda=" + (sodaList == null ? "none" : String.join(",", sodaList))
                    + " prefixWindows=" + new File(prefix, "drive_c/windows").exists()
                    + " systemReg=" + new File(prefix, "system.reg").exists()
                    + " pending=" + new File(prefix, ".studio-droid-prefix-pending").exists());
        } catch (Throwable ignored) {
            // Never hide the actual setup failure.
        }
    }

    private void setup(PrintStream out, boolean installStudio) throws Exception {
        out.println("[studio-droid] Void Linux glibc setup started (" + Runtime.arch() + ", " + Runtime.engine(this) + ")");
        logSetupContext(out);
        File root = Runtime.rootfs(this);
        File marker = new File(root, "opt/studio-droid/.rootfs");
        startForegroundService(new Intent(this, XServerService.class));
        if (!marker.exists()) {
            File dl = new File(getFilesDir(), "downloads");
            //noinspection ResultOfMethodCallIgnored
            dl.mkdirs();
            String name = "void-" + Runtime.arch() + "-ROOTFS-20250202.tar.xz";
            File archive = new File(dl, name);
            download(VOID_BASE_URL + name, archive,
                    Runtime.arch().equals("x86_64") ? VOID_X86_64_SHA : VOID_AARCH64_SHA, "SHA-256", out);
            out.println("[studio-droid] unpacking the Void Linux runtime");
            try (InputStream raw = new BufferedInputStream(new FileInputStream(archive), 1 << 16);
                 InputStream in = new XZInputStream(raw, 128 * 1024)) {
                final int[] count = {0};
                new TarExtractor(root, 0).extract(in, entry -> {
                    if (++count[0] % 5000 == 0)
                        out.println("[studio-droid]   " + count[0] + " files");
                });
            }
            //noinspection ResultOfMethodCallIgnored
            archive.delete();
            //noinspection ResultOfMethodCallIgnored
            marker.getParentFile().mkdirs();
            //noinspection ResultOfMethodCallIgnored
            java.nio.file.Files.write(marker.toPath(), ROOTFS_ID.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        } else if (!ROOTFS_ID.equals(new String(java.nio.file.Files.readAllBytes(marker.toPath())).trim())) {
            throw new IOException("This runtime is not the expected Void glibc image; refusing to mix distributions");
        }
        installAssets(this, root);
        if (Runtime.arch().equals("aarch64")) {
            // box64, Turnip (kgsl) and FEX parts built for this app; not in any distro repository.
            out.println("[studio-droid] unpacking box64, Turnip and FEX");
            try (InputStream in = new GZIPInputStream(getAssets().open("rootfs-extra-void-aarch64.tgz"))) {
                new TarExtractor(root, 0).extract(in, null);
            }
            // Stamped like installAssets does, or the first Studio start after setup unpacked it all again.
            java.nio.file.Files.write(new File(root, "opt/studio-droid/.extra-version").toPath(),
                    assetsVersion(this).getBytes());
        }
        run(out, true, "setup.sh", "packages");
        run(out, false, "setup.sh", "components");
        //noinspection ResultOfMethodCallIgnored
        new File(root, "opt/studio-droid/.ready").createNewFile();
        if (installStudio && (!studioInstalled(root) || !webView2Installed(root))) {
            // studioinstall.py downloads Studio's packages (progress in the studio log, which the setup
            // screen shows); the screen switches to mobile sign-in when Studio starts.
            out.println("[studio-droid] installing Roblox Studio");
            // Default to mobile mode before studio.sh install runs studio.sh run, so first-time launch
            // uses mobile DPI, trimmed plugins, and the mobile sign-in layer instead of desktop X11.
            if (!MobileOverlay.credentialsPresent(this) && !Runtime.offlineMode(this))
                MobileOverlay.prepareSignIn(this);
            else
                MobileOverlay.prepareMobileMode(this);
            synchronized (RuntimeService.class) {
                studio = Runtime.script(this, false, "studio.sh", "install")
                        .redirectOutput(Runtime.logFile(this, "studio")).start();
            }
        }
    }

    public static boolean studioInstalled(File root) {
        File users = new File(root, "root/prefix/drive_c/users");
        File[] versions = new File(users, "user/AppData/Local/Roblox/Versions").listFiles();
        if (versions != null)
            for (File v : versions)
                if (new File(v, "RobloxStudioBeta.exe").exists())
                    return true;
        return false;
    }

    /** Studio's sign-in page needs the WebView2 runtime, which Roblox's installer sets up (and redoes). */
    static boolean webView2Installed(File root) {
        File dir = new File(root, "root/prefix/drive_c/Program Files (x86)/Microsoft/EdgeWebView/Application");
        String[] versions = dir.list();
        if (versions != null && versions.length > 0)
            return true;
        // Microsoft's Fixed Version runtime, unpacked by setup where the installer cannot run (ARM).
        File[] fixed = new File(root, "root/prefix/drive_c/webview2").listFiles();
        if (fixed != null)
            for (File f : fixed)
                if (new File(f, "msedgewebview2.exe").exists())
                    return true;
        return false;
    }

    /** The installed build: changes exactly when a new APK is installed. */
    private static String assetsVersion(Context ctx) {
        return BuildConfig.VERSION_CODE + "-" + new File(ctx.getApplicationInfo().sourceDir).lastModified();
    }

    /** Scripts and the touch editor ship inside the APK; refresh them in the rootfs on every start. */
    public static synchronized void installAssets(Context ctx, File root) throws IOException {
        File scripts = new File(root, "opt/studio-droid/scripts");
        //noinspection ResultOfMethodCallIgnored
        scripts.mkdirs();
        String version = assetsVersion(ctx);
        // Rewriting every script on every launch costs 50-100 ms and churns dentries through PRoot.
        // The APK version + source mtime changes exactly when a new build is installed.
        File scriptStamp = new File(scripts, ".studio-droid-scripts-version");
        if (!scriptStamp.exists() || !version.equals(new String(java.nio.file.Files.readAllBytes(scriptStamp.toPath())))) {
            // Each file is written beside and renamed over the old one: a running bash script (studio.sh while
            // Studio runs) keeps reading its own copy instead of a file changing under it.
            for (String name : ctx.getAssets().list("scripts")) {
                File part = new File(scripts, name + ".part");
                try (InputStream in = ctx.getAssets().open("scripts/" + name);
                     OutputStream os = new FileOutputStream(part)) {
                    copy(in, os);
                }
                if (!part.renameTo(new File(scripts, name)))
                    throw new IOException("cannot replace " + name);
            }
            // Place ./debug-void-studio.sh in /root so users can run it directly from the built-in Terminal.
            File debugSrc = new File(scripts, "debug-void-studio.sh");
            File home = new File(root, "root");
            java.nio.file.Files.createDirectories(home.toPath());
            File part = File.createTempFile("debug-void-studio", ".part", home);
            try {
                java.nio.file.Files.copy(debugSrc.toPath(), part.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                android.system.Os.chmod(part.getPath(), 0755);
                if (!part.renameTo(new File(home, "debug-void-studio.sh")))
                    throw new IOException("cannot install diagnostic script");
            } catch (android.system.ErrnoException e) {
                throw new IOException("cannot make diagnostic script executable", e);
            } finally {
                java.nio.file.Files.deleteIfExists(part.toPath());
            }
            java.nio.file.Files.write(scriptStamp.toPath(), version.getBytes());
        }
        // WebStudio's studiotheme.py is used by studio.sh to build the touch plugin's theme tokens.
        File web = new File(root, "opt/webstudio");
        File webStamp = new File(web, ".version");
        if (!webStamp.exists() || !version.equals(new String(java.nio.file.Files.readAllBytes(webStamp.toPath())))) {
            try (InputStream in = new GZIPInputStream(ctx.getAssets().open("webstudio.tgz"))) {
                new TarExtractor(web, 0).extract(in, null);
            }
            java.nio.file.Files.write(webStamp.toPath(), version.getBytes());
        }
        // The ARM extras (box64, Turnip, FEX) were only unpacked by setup, so an app update never
        // reached an existing install (a patched Turnip, say). Unpack them again whenever the app
        // changes. Each file is deleted before it is rewritten, so a running Studio keeps its copy.
        File extraStamp = new File(root, "opt/studio-droid/.extra-version");
        if (Runtime.arch().equals("aarch64") && new File(root, "opt/studio-droid/.ready").exists()
                && (!extraStamp.exists() || !version.equals(new String(java.nio.file.Files.readAllBytes(extraStamp.toPath()))))) {
            try (InputStream in = new GZIPInputStream(ctx.getAssets().open("rootfs-extra-void-aarch64.tgz"))) {
                new TarExtractor(root, 0).extract(in, null);
            }
            java.nio.file.Files.write(extraStamp.toPath(), version.getBytes());
        }
    }

    private void run(PrintStream out, boolean fakeRoot, String script, String... args) throws Exception {
        out.println("[studio-droid] " + script + " " + String.join(" ", args));
        Process p = Runtime.script(this, fakeRoot, script, args).start();
        try (InputStream in = p.getInputStream()) {
            copy(in, out);
        }
        int rc = p.waitFor();
        if (rc != 0)
            throw new IOException(script + " " + String.join(" ", args) + " failed (" + rc + ")");
    }

    /** Once: tools such as Find All are missing then, and where that is set. */
    private void sayTrimmed() {
        android.content.SharedPreferences p = getSharedPreferences("runtime", MODE_PRIVATE);
        if (p.getBoolean("saidDesktopTrim", false)) return;
        p.edit().putBoolean("saidDesktopTrim", true).apply();
        // (Once Studio's screen is there: the service's own toasts go to the phone's screen, not to the app's window.)
        new android.os.Handler(android.os.Looper.getMainLooper()).postDelayed(() -> MobileOverlay.say(this,
                "Low memory: Find All, Debugger and more are off. See Settings > Memory optimizations."), 4000);
    }

    private synchronized void startStudio(String arg) {
        if (studioRunning() || !ready(this))
            return;
        if (arg != null && !arg.isEmpty())
            lastTarget = arg;
        closeRequestedAt = 0;
        Log.i(TAG, arg == null ? "starting Studio" : "starting Studio with a place");
        startForegroundService(new Intent(this, XServerService.class));
        try {
            installAssets(this, Runtime.rootfs(this));
            AppExits.write(this);   // for a report exported from the Terminal
            if (Runtime.checkDesktopMemory(this, MobileOverlay.enabled)) {
                Log.i(TAG, "memory is short for desktop mode: starting without the optional plugins");
                sayTrimmed();
            }
            studio = (arg == null ? Runtime.script(this, false, "studio.sh", "run")
                    : Runtime.script(this, false, "studio.sh", "run", arg))
                    .redirectOutput(Runtime.logFile(this, "studio")).start();
            studioStarts++;
            startedMobile = MobileOverlay.enabled;
            StudioAudio.start(this);
        } catch (IOException e) {
            Log.e(TAG, "cannot start Studio", e);
        }
    }


    /**
     * Downloads with resume: the bytes so far stay in TO.part, and each attempt (and a later run of
     * setup, after the connection dropped or the network changed) continues them with a Range request.
     */
    private static void download(String url, File to, String digest, String algorithm, PrintStream out) throws Exception {
        out.println("[studio-droid] downloading " + url);
        File part = new File(to.getPath() + ".part");
        // A finished download from an earlier run (unpacking failed after it) is checked, not fetched again.
        if (to.exists() && !part.exists() && !to.renameTo(part))
            throw new IOException("cannot reuse " + to);
        IOException last = null;
        for (int attempt = 1; attempt <= 5; attempt++) {
            try {
                downloadOnce(url, part, out);
                last = null;
                break;
            } catch (IOException e) {
                last = e;
                out.println("[studio-droid] connection lost (" + e.getMessage() + "); resuming");
                Thread.sleep(3000L * attempt);
            }
        }
        if (last != null)
            throw new IOException("download interrupted (connection lost?); run setup again to continue", last);
        MessageDigest md = MessageDigest.getInstance(algorithm);
        try (InputStream in = new java.io.FileInputStream(part)) {
            byte[] buf = new byte[1 << 16];
            for (int n; (n = in.read(buf)) > 0; )
                md.update(buf, 0, n);
        }
        StringBuilder hex = new StringBuilder();
        for (byte b : md.digest())
            hex.append(String.format("%02x", b));
        if (!hex.toString().equalsIgnoreCase(digest)) {
            //noinspection ResultOfMethodCallIgnored
            part.delete();
            throw new IOException("checksum mismatch for " + url);
        }
        //noinspection ResultOfMethodCallIgnored
        to.delete();
        if (!part.renameTo(to))
            throw new IOException("cannot finish " + to);
    }

    private static void downloadOnce(String url, File part, PrintStream out) throws IOException {
        long have = part.length();
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setInstanceFollowRedirects(true);
        c.setConnectTimeout(30000);
        c.setReadTimeout(30000);   // a stalled connection fails fast and the next attempt resumes
        if (have > 0)
            c.setRequestProperty("Range", "bytes=" + have + "-");
        try {
            int code = c.getResponseCode();
            if (code == 416)           // nothing left to fetch: the file is complete
                return;
            boolean resumed = code == 206;
            if (!resumed)
                have = 0;              // the server sent the whole file again
            if (code != 200 && code != 206)
                throw new IOException("HTTP " + code);
            long total = c.getContentLengthLong() < 0 ? -1 : c.getContentLengthLong() + have, got = have, shown = have;
            try (InputStream in = c.getInputStream(); OutputStream os = new FileOutputStream(part, resumed)) {
                byte[] buf = new byte[1 << 16];
                for (int n; (n = in.read(buf)) > 0; ) {
                    os.write(buf, 0, n);
                    got += n;
                    if (got - shown > 32 << 20) {
                        shown = got;
                        out.println("[studio-droid]   " + (got >> 20) + " / " + (total >> 20) + " MB");
                    }
                }
            }
            if (total > 0 && got < total)
                throw new IOException("connection closed early");
        } finally {
            c.disconnect();
        }
    }

    private static void copy(InputStream in, OutputStream out) throws IOException {
        byte[] buf = new byte[1 << 16];
        for (int n; (n = in.read(buf)) > 0; )
            out.write(buf, 0, n);
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}

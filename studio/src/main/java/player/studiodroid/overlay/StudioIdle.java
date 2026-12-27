package player.studiodroid.overlay;

import player.studiodroid.runtime.RuntimeService;
import player.studiodroid.runtime.StudioAudio;
import player.studiodroid.runtime.XServerService;

import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;

import com.termux.x11.MainActivity;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.function.BooleanSupplier;

/**
 * Lets Studio rest while nobody uses it. Studio draws its 3D view nonstop, even when nothing moves: on a POCO
 * F1 an idle blank place kept the big cores busy until the phone reached 75 °C and throttled them to half speed,
 * which then made everything slow once the user came back. Studio already has a render throttle for when its
 * window loses the focus (RBX::Studio::RenderThrottler); studiomenu.dll's "idle 1" starts it by telling Qt the
 * application is inactive, "idle 0" ends it. Sent after IDLE_MS without a touch while editing (never in a play
 * test, where the game runs on its own), and at once when the app leaves the screen.
 *
 * That throttle still draws one frame in four (RenderThrottleModel, hard-coded), so on lavapipe Studio stayed at
 * ~110% CPU over a still place. When the app leaves the screen it sends "idle 2", which also reports the monitor
 * off (a WM_POWERBROADCAST that Studio's Win32HardwareSleepListener turns into a "skip render" state): no frames at
 * all. Emulator, 2026-11-16: everything the app runs 146% -> 34% of a core. Not while the app is open: the user
 * wants the view to keep drawing there, so an idle open app only throttles.
 *
 * On a phone's GPU that throttle saves little (POCO F1, 2026-11-12: only DXVK's submit thread stops). Studio
 * idles at ~190% CPU anyway: its main and HttpClient threads wake ~800 and ~5,700 times a second, each wake a
 * wineserver round trip under FEX. So while it rests the whole container is also paced: Studio's PRoot
 * tracer is stopped STOP_MS out of every STOP_MS + RUN_MS, which holds every traced process at its next
 * system call (a SIGSTOP to Studio itself is swallowed by the tracer). Measured: Studio 190% -> 79%, wineserver
 * 35% -> 6%, and it answers at once when let go. The audio container (studio.sh audio) is left alone.
 */
final class StudioIdle {
    private static final String TAG = "StudioDroid";
    private static final long IDLE_MS = 20_000, CHECK_MS = 2_000, STOP_MS = 150, RUN_MS = 50;
    /** Off the screen ("idle 2", nothing drawn) the container is held longer per cycle: one wake a second
     *  instead of ten, and a touch or the app's return still lets it go at once. */
    private static final long DARK_STOP_MS = 950;
    /** After finding no Studio PRoot, don't scan /proc for it again before this. */
    private static final long NO_TRACER_MS = 10_000;
    /** How often the pacer re-checks that its pid is still Studio's PRoot (pids are reused). */
    private static final long VERIFY_MS = 2_000;
    private static final int SIGCONT = 18, SIGSTOP = 19;
    private static final Handler handler = new Handler(Looper.getMainLooper());

    /** Not put to rest before this (uptime): see holdAwake. */
    private static long awakeUntil;

    /** Editing a place (not signing in, not a play test): set by MobileOverlay. */
    static BooleanSupplier editing = () -> false;

    private static long lastTouch = SystemClock.uptimeMillis();
    /** A finger on the screen: never idle meanwhile, and the IDLE_MS count starts when it lifts. A camera drag held
     *  past IDLE_MS (one ACTION_DOWN) used to put Studio to rest under the finger: the view then turned 2-3 times a
     *  second, paced, until the next touch (POCO F1, 2026-12-11). */
    private static volatile boolean fingerDown;
    private static boolean front = true, started, wasEditing;
    /** What Studio was last told: null before the first answer. */
    private static Boolean sent;
    /** Whether Studio was last told the monitor is off too (it then draws nothing): only while the app is away. */
    private static boolean sentDark;
    private static boolean sending;
    /** The last request got no answer. studiomenu.dll takes requests one at a time and still carries out one whose
     *  asker gave up: a late "idle 2" landed after the user had come back, Studio stopped drawing, and with SENT still
     *  "awake" nothing woke it (reproduced with the container frozen for 7 s, as on a phone out of memory). What Studio
     *  should be doing is sent again until it answers; it answers in order, so its answer covers the late ones. */
    private static boolean unsure;
    /** The pacing thread while Studio rests, else null. */
    private static volatile Thread pacer;
    /** The pacer holds the container longer per cycle (the app is off the screen). */
    private static volatile boolean pacingDark;
    /** No tracer was found before this (uptime): pace() doesn't look again until then. */
    private static volatile long noTracerUntil;

    private static final Runnable check = new Runnable() {
        @Override public void run() {
            update();
            handler.postDelayed(this, CHECK_MS);
        }
    };

    /** Run once on the main thread when Studio is let go again (a touch, or the app back on the screen). */
    private static final java.util.ArrayList<Runnable> onWake = new java.util.ArrayList<>();

    /**
     * RUN, once, on the main thread the next time Studio stops resting: for a watcher that stops asking Studio while
     * it rests (each ask is a request on Studio's UI thread) and carries on after. Any thread.
     */
    static void onWake(Runnable run) {
        synchronized (onWake) {
            if (!onWake.contains(run)) onWake.add(run);
        }
    }

    /** Hands the waiting onWake runnables to the main thread. Any thread (touches come in on the UI thread). */
    private static void woken() {
        Runnable[] waiting;
        synchronized (onWake) {
            if (onWake.isEmpty()) return;
            waiting = onWake.toArray(new Runnable[0]);
            onWake.clear();
        }
        for (Runnable r : waiting) handler.post(r);
    }

    static void touched() {
        lastTouch = SystemClock.uptimeMillis();
        unpace();
        woken();
        start();
        if (unsure || Boolean.TRUE.equals(sent)) update();   // awake at once: the first finger already sees a live view
    }

    /** The first finger down (true) or the last one up (false). UI thread. */
    static void fingers(boolean down) {
        fingerDown = down;
        lastTouch = SystemClock.uptimeMillis();
    }

    /** Let go for MS, off the screen too: Studio asked to close from the notification answers at its own speed.
     *  Main thread. */
    static void holdAwake(long ms) {
        awakeUntil = SystemClock.uptimeMillis() + ms;
        unpace();
        start();
        update();
    }

    static void foreground(boolean shown) {
        front = shown;
        StudioAudio.foreground(shown);   // no sound read or played while the app is off the screen
        markAway(!shown);
        if (shown) {
            lastTouch = SystemClock.uptimeMillis();
            unpace();
            woken();
        }
        start();
        update();
    }

    /**
     * Awake now, before something that needs Studio active (a click on one of its dialogs: on an app Qt thinks
     * inactive the first click only activates it). Blocking: call off the main thread.
     */
    static void wakeNow() {
        lastTouch = SystemClock.uptimeMillis();
        unpace();
        if (Boolean.FALSE.equals(sent) && !unsure) return;
        org.json.JSONObject answer = PluginMenus.ask("idle 0");
        if (answer != null && answer.optBoolean("ok"))
            handler.post(() -> {
                sent = false;
                sentDark = false;
                unsure = false;
                Log.i(TAG, "Studio awake (for a click)");
            });
    }

    /**
     * /tmp/studio-droid-away while the app is off the screen: fill.py's main loop then looks every 10 s instead of
     * every second (its X tree walk, Studio's log, its asks), and its /tmp watch wakes it the moment the file goes.
     * Written before Studio is told "idle 2", removed before "idle 0", so the loop is never slow on the screen.
     */
    private static void markAway(boolean away) {
        MainActivity a = MainActivity.getFocusedOrAnyInstance();
        if (a == null) return;
        File f = new File(XServerService.tmpDir(a), "studio-droid-away");
        try {
            if (away) {
                //noinspection ResultOfMethodCallIgnored
                f.createNewFile();
            } else {
                //noinspection ResultOfMethodCallIgnored
                f.delete();
            }
        } catch (java.io.IOException e) {
            Log.w(TAG, "away marker: " + e);
        }
    }

    private static void start() {
        if (started) return;
        started = true;
        handler.postDelayed(check, CHECK_MS);
    }

    private static void update() {
        if (!RuntimeService.studioRunning()) {
            // Nothing to tell: no TCP thread every 2 s at a closed port, no pacing. A new Studio starts awake.
            unpace();
            if (!sending) {
                sent = null;
                sentDark = false;
                unsure = false;
            }
            return;
        }
        boolean edit = editing.getAsBoolean();
        // The 20 s count starts when editing does (a place just opened, a play test ended, a dialog closed), not at
        // the last touch before it: a place that took over 20 s to load was put to rest the moment it was shown,
        // and its first layout only drew at the throttle's rate until the next touch.
        if (edit && !wasEditing) lastTouch = SystemClock.uptimeMillis();
        wasEditing = edit;
        long still = SystemClock.uptimeMillis() - lastTouch;
        // (A finger counts for 10 minutes at most: a lost ACTION_UP must not keep Studio awake for good.)
        boolean idle = SystemClock.uptimeMillis() >= awakeUntil
                && (!front || (edit && still > IDLE_MS && !(fingerDown && still < 600_000)));
        // Only an editing session is ever put to rest; anything else is woken if it was.
        if (!edit && front && !unsure && !Boolean.TRUE.equals(sent)) return;
        if (!idle) unpace();
        // Off the screen Studio stops drawing altogether ("idle 2": the monitor reported off). On the screen it only
        // throttles ("idle 1"): the user asked that the view never freeze while the app is open.
        boolean dark = idle && !front;
        if (sending || (!unsure && sent != null && sent == idle && sentDark == dark)) {
            if (idle && Boolean.TRUE.equals(sent)) pace(sentDark);
            return;
        }
        sending = true;
        new Thread(() -> {
            org.json.JSONObject answer = PluginMenus.ask(dark ? "idle 2" : idle ? "idle 1" : "idle 0");
            handler.post(() -> {
                sending = false;
                unsure = answer == null || !answer.optBoolean("ok");
                if (answer != null && answer.optBoolean("ok")) {
                    sent = idle;
                    sentDark = dark;
                    Log.i(TAG, "Studio " + (dark ? "resting, not drawing" : idle ? "resting" : "awake"));
                    if (idle) pace(dark);
                }
            });
        }, "studio idle").start();
    }

    /**
     * Starts pacing Studio's container, unless it already is. DARK: the app is off the screen (longer stops).
     * Main thread; the /proc scan for the tracer runs on the pacing thread itself.
     */
    private static void pace(boolean dark) {
        pacingDark = dark;
        Thread t;
        synchronized (StudioIdle.class) {
            if (pacer != null || SystemClock.uptimeMillis() < noTracerUntil) return;
            t = new Thread(StudioIdle::paceLoop, "studio pacer");
            pacer = t;
        }
        t.start();
    }

    private static void paceLoop() {
        Thread self = Thread.currentThread();
        int pid = studioTracer();
        if (pid <= 0) {
            noTracerUntil = SystemClock.uptimeMillis() + NO_TRACER_MS;
            synchronized (StudioIdle.class) {
                if (pacer == self) pacer = null;
            }
            return;
        }
        long verified = SystemClock.uptimeMillis();
        boolean alive = true;
        try {
            while (pacer == self) {
                if (SystemClock.uptimeMillis() - verified > VERIFY_MS) {
                    // Gone (Studio closed), and the pid may already be someone else's: stop signalling it.
                    if (!(alive = isStudioTracer(pid))) break;
                    verified = SystemClock.uptimeMillis();
                }
                if (!(alive = signal(pid, SIGSTOP))) break;
                try {
                    Thread.sleep(pacingDark ? DARK_STOP_MS : STOP_MS);
                } finally {
                    alive = signal(pid, SIGCONT);
                }
                if (!alive) break;
                Thread.sleep(RUN_MS);
            }
        } catch (InterruptedException ignored) {
        } finally {
            if (alive) signal(pid, SIGCONT);
            synchronized (StudioIdle.class) {
                if (pacer == self) pacer = null;
            }
        }
    }

    /** Sends SIG to PID; false once it no longer exists (ESRCH), so a dead tracer's pid is left alone. */
    private static boolean signal(int pid, int sig) {
        try {
            android.system.Os.kill(pid, sig);
            return true;
        } catch (android.system.ErrnoException e) {
            return e.errno != android.system.OsConstants.ESRCH;
        }
    }

    /** Studio is resting (told "idle 1" and paced): nothing on screen changes until the next touch. */
    static boolean resting() {
        return pacer != null;
    }

    /** Lets Studio's container run freely again, at once (the pacer sends SIGCONT as it ends). */
    private static void unpace() {
        Thread t;
        synchronized (StudioIdle.class) {
            t = pacer;
            pacer = null;
        }
        if (t != null) t.interrupt();
    }

    /** Pid of the PRoot that runs Studio (studio.sh run), one of this app's processes; 0 if none. */
    private static int studioTracer() {
        File[] procs = new File("/proc").listFiles();
        if (procs == null) return 0;
        for (File dir : procs) {
            String name = dir.getName();
            if (name.isEmpty() || !Character.isDigit(name.charAt(0))) continue;
            try {
                int pid = Integer.parseInt(name);
                if (isStudioTracer(pid)) return pid;
            } catch (NumberFormatException ignored) {
            }
        }
        return 0;
    }

    private static boolean isStudioTracer(int pid) {
        try {
            String cmd = new String(Files.readAllBytes(new File("/proc/" + pid + "/cmdline").toPath()),
                    StandardCharsets.UTF_8).replace('\0', ' ');
            return cmd.contains("libproot.so") && cmd.contains("studio.sh run");
        } catch (Exception ignored) {
            return false;   // gone, or not ours
        }
    }

    private StudioIdle() {
    }
}

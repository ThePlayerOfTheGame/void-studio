package player.studiodroid.overlay;

import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;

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
    private static final int SIGCONT = 18, SIGSTOP = 19;
    private static final Handler handler = new Handler(Looper.getMainLooper());

    /** Editing a place (not signing in, not a play test): set by MobileOverlay. */
    static BooleanSupplier editing = () -> false;

    private static long lastTouch = SystemClock.uptimeMillis();
    private static boolean front = true, started;
    /** What Studio was last told: null before the first answer. */
    private static Boolean sent;
    private static boolean sending;
    /** The pacing thread while Studio rests, else null. */
    private static volatile Thread pacer;

    private static final Runnable check = new Runnable() {
        @Override public void run() {
            update();
            handler.postDelayed(this, CHECK_MS);
        }
    };

    static void touched() {
        lastTouch = SystemClock.uptimeMillis();
        unpace();
        start();
        if (Boolean.TRUE.equals(sent)) update();   // awake at once: the first finger already sees a live view
    }

    static void foreground(boolean shown) {
        front = shown;
        if (shown) {
            lastTouch = SystemClock.uptimeMillis();
            unpace();
        }
        start();
        update();
    }

    private static void start() {
        if (started) return;
        started = true;
        handler.postDelayed(check, CHECK_MS);
    }

    private static void update() {
        boolean edit = editing.getAsBoolean();
        boolean idle = !front || (edit && SystemClock.uptimeMillis() - lastTouch > IDLE_MS);
        // Only an editing session is ever put to rest; anything else is woken if it was.
        if (!edit && front && !Boolean.TRUE.equals(sent)) return;
        if (!idle) unpace();
        if (sending || (sent != null && sent == idle)) {
            if (idle && Boolean.TRUE.equals(sent)) pace();
            return;
        }
        sending = true;
        new Thread(() -> {
            org.json.JSONObject answer = PluginMenus.ask(idle ? "idle 1" : "idle 0");
            handler.post(() -> {
                sending = false;
                if (answer != null && answer.optBoolean("ok")) {
                    sent = idle;
                    Log.i(TAG, "Studio " + (idle ? "resting" : "awake"));
                    if (idle) pace();
                }
            });
        }, "studio idle").start();
    }

    /** Starts pacing Studio's container, unless it already is. */
    private static synchronized void pace() {
        if (pacer != null) return;
        int pid = studioTracer();
        if (pid <= 0) return;
        Thread t = new Thread(() -> {
            try {
                while (pacer == Thread.currentThread()) {
                    android.os.Process.sendSignal(pid, SIGSTOP);
                    try {
                        Thread.sleep(STOP_MS);
                    } finally {
                        android.os.Process.sendSignal(pid, SIGCONT);
                    }
                    Thread.sleep(RUN_MS);
                }
            } catch (InterruptedException ignored) {
            } finally {
                android.os.Process.sendSignal(pid, SIGCONT);
            }
        }, "studio pacer");
        pacer = t;
        t.start();
    }

    /** Lets Studio's container run freely again, at once. */
    private static synchronized void unpace() {
        Thread t = pacer;
        pacer = null;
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
                String cmd = new String(Files.readAllBytes(new File(dir, "cmdline").toPath()),
                        StandardCharsets.UTF_8).replace('\0', ' ');
                if (cmd.contains("libproot.so") && cmd.contains("studio.sh run")) return Integer.parseInt(name);
            } catch (Exception ignored) {
                // gone, or not ours
            }
        }
        return 0;
    }

    private StudioIdle() {
    }
}

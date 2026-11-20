package player.studiodroid.overlay;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.BatteryManager;
import android.os.Handler;
import android.os.HandlerThread;
import android.util.Log;
import org.json.JSONObject;
import player.studiodroid.runtime.RuntimeService;

/** Low-battery frame cap (Settings > Performance): below LOW_PERCENT and not charging, Studio is capped at CAP_FPS
 * through studiomenu.dll's "framecap" (a pause before each of Studio's presents, so it renders that much less often
 * and uses that much less CPU). Switched live as the battery crosses the line; no Studio restart. A new Studio (its
 * DLL loaded afresh) starts uncapped, so the cap is sent again when one starts (checked every few seconds). Nothing
 * is asked between changes otherwise (each ask wakes Studio's UI thread), nor while Studio is closed or resting
 * (StudioIdle: a resting Studio is woken by the first touch, and the cap is sent then). */
public final class BatteryFrameCap {
    private static final String TAG = "StudioDroid";
    public static final String PREF = "lowBatteryFpsCap";
    public static final int LOW_PERCENT = 45, CAP_FPS = 30;
    private static final long RESEND_MS = 5_000;
    /** While capping, ask again this often anyway: Studio could have been relaunched inside the same run. */
    private static final long REFRESH_MS = 60_000;
    private static long sentAt;

    private static Context app;
    private static Handler worker;
    private static volatile int percent = 100;
    private static volatile boolean charging = true;
    private static int sent = -1;   // the cap studiomenu.dll last took (-1: not yet)
    private static int sentTo = -1; // RuntimeService.studioStarts() of the Studio that took it
    private static int logged = 0;

    private BatteryFrameCap() {}

    /** On by default; Settings turns it off. */
    public static boolean enabled(Context ctx) {
        return ctx.getSharedPreferences("runtime", Context.MODE_PRIVATE).getBoolean(PREF, true);
    }

    public static void setEnabled(Context ctx, boolean on) {
        ctx.getSharedPreferences("runtime", Context.MODE_PRIVATE).edit().putBoolean(PREF, on).apply();
        if (worker != null) worker.post(BatteryFrameCap::apply);
    }

    /** Started once with the app's overlay; keeps watching the battery for the app's life. */
    public static synchronized void start(Context ctx) {
        if (app != null) return;
        app = ctx.getApplicationContext();
        HandlerThread thread = new HandlerThread("battery frame cap");
        thread.start();
        worker = new Handler(thread.getLooper());
        Intent sticky = app.registerReceiver(new BroadcastReceiver() {
            @Override public void onReceive(Context c, Intent i) {
                read(i);
                worker.post(BatteryFrameCap::apply);
            }
        }, new IntentFilter(Intent.ACTION_BATTERY_CHANGED), null, worker);
        if (sticky != null) read(sticky);
        worker.post(new Runnable() {
            @Override public void run() {
                apply();
                worker.postDelayed(this, RESEND_MS);
            }
        });
    }

    private static void read(Intent i) {
        int level = i.getIntExtra(BatteryManager.EXTRA_LEVEL, -1), scale = i.getIntExtra(BatteryManager.EXTRA_SCALE, 100);
        if (level >= 0 && scale > 0) percent = level * 100 / scale;
        int status = i.getIntExtra(BatteryManager.EXTRA_STATUS, -1);
        charging = status == BatteryManager.BATTERY_STATUS_CHARGING || status == BatteryManager.BATTERY_STATUS_FULL;
    }

    /** The cap wanted now: CAP_FPS on low battery (setting on, not charging), else 0. */
    static int wanted() {
        return app != null && enabled(app) && !charging && percent < LOW_PERCENT ? CAP_FPS : 0;
    }

    private static void apply() {
        if (!RuntimeService.studioRunning()) return;   // no one to ask; the next Studio is asked when it runs
        if (RuntimeService.studioStarts() != sentTo) sent = -1;   // a new Studio: it starts uncapped
        int want = wanted();
        if (want > 0 && want == sent && android.os.SystemClock.uptimeMillis() - sentAt > REFRESH_MS) sent = -1;
        if (want == sent) return;
        if (StudioIdle.resting()) return;   // don't wake it for this; asked again after the next touch
        int studio = RuntimeService.studioStarts();
        if (want == 0 && sent <= 0) {   // never capped (this Studio starts uncapped): nothing to undo
            sent = 0;
            sentTo = studio;
            return;
        }
        JSONObject answer = PluginMenus.ask("framecap " + want);
        if (answer != null && answer.optBoolean("ok")) {
            sentTo = studio;
            sentAt = android.os.SystemClock.uptimeMillis();
            if (logged != want) Log.i(TAG, "frame cap " + (want > 0 ? want + " fps (battery " + percent + "%)" : "off"));
            logged = sent = want;
        }
    }
}

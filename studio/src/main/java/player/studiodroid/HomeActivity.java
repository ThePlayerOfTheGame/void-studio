package player.studiodroid;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.provider.Settings;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.io.File;
import java.io.RandomAccessFile;

/** Launcher screen: set up the runtime, install Studio, and open it in desktop or mobile mode. */
public class HomeActivity extends Activity {
    private final Handler handler = new Handler(Looper.getMainLooper());
    private TextView status, log;
    private Button setup, desktop, mobile, close;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        MobileOverlay.install();
        // A sign-in left over from a killed app process must not disable stray-window cleanup forever.
        //noinspection ResultOfMethodCallIgnored
        new File(XServerService.tmpDir(this), "studio-droid-signin").delete();
        int pad = (int) (16 * getResources().getDisplayMetrics().density);
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(pad, pad * 2, pad, pad);
        box.setBackgroundColor(0xff1b1d23);

        TextView title = new TextView(this);
        title.setText(R.string.lorie_app_name);
        title.setTextSize(24);
        title.setTextColor(Color.WHITE);
        box.addView(title);

        status = new TextView(this);
        status.setTextColor(0xffb8bcc6);
        status.setPadding(0, pad / 2, 0, pad);
        box.addView(status);

        setup = button("Set up and install Roblox Studio", v -> service(RuntimeService.ACTION_SETUP));
        desktop = button("Open Studio (desktop mode)", v -> openDesktop());
        mobile = button("Open Studio (mobile mode)", v -> openMobile());
        close = button("Close Roblox Studio", v -> {
            service(RuntimeService.ACTION_CLOSE);
            refresh();
        });
        box.addView(setup);
        box.addView(desktop);
        box.addView(mobile);
        box.addView(close);

        log = new TextView(this);
        log.setTypeface(Typeface.MONOSPACE);
        log.setTextSize(11);
        log.setTextColor(0xff8fa0b5);
        ScrollView scroll = new ScrollView(this);
        scroll.addView(log);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, 0, 1);
        lp.topMargin = pad;
        box.addView(scroll, lp);
        setContentView(box);

        // Studio is a mouse program: a tap should click where the finger is (Termux:X11's default is
        // a trackpad, where taps click at the cursor). Only the first run; the user can change it.
        android.content.SharedPreferences prefs = android.preference.PreferenceManager.getDefaultSharedPreferences(this);
        if (!prefs.contains("touchMode"))
            prefs.edit().putString("touchMode", "2").apply();

        startForegroundService(new Intent(this, XServerService.class));
    }

    private Button button(String text, View.OnClickListener l) {
        Button b = new Button(this);
        b.setText(text);
        b.setAllCaps(false);
        b.setGravity(Gravity.CENTER);
        b.setOnClickListener(l);
        return b;
    }

    private void service(String action) {
        startForegroundService(new Intent(this, RuntimeService.class).setAction(action));
        refresh();
    }

    private void openDisplay() {
        startActivity(new Intent(this, com.termux.x11.MainActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT | Intent.FLAG_ACTIVITY_SINGLE_TOP));
    }

    private void openDesktop() {
        MobileOverlay.useDesktopMode(this);
        MobileOverlay.keepAwake(this, 5 * 60_000);
        // On a constrained phone Studio's own start page (WebView2) spends most of the headroom before
        // a place is even chosen. Use the app's picker and start Studio with the selected place.
        if (Runtime.lowMemoryDevice(this) && !RuntimeService.studioRunning()) {
            startActivity(new Intent(this, PlacesActivity.class).putExtra(PlacesActivity.EXTRA_DESKTOP, true));
            return;
        }
        service(RuntimeService.ACTION_STUDIO);
        openDisplay();
    }

    /** Mobile mode warms Studio while the place picker shows the cached list. */
    private void openMobile() {
        MobileOverlay.enabled = true;
        MobileOverlay.uiReady = false;
        MobileOverlay.keepAwake(this, 5 * 60_000);
        // The empty start page creates WebView2 before the user has chosen a place. Avoid that
        // multi-process memory spike on constrained phones; the selected place starts directly.
        if (!Runtime.lowMemoryDevice(this) && !RuntimeService.studioRunning())
            startForegroundService(new Intent(this, RuntimeService.class).setAction(RuntimeService.ACTION_STUDIO));
        openDisplay();
        startActivity(new Intent(this, PlacesActivity.class));
    }

    private final Runnable tick = new Runnable() {
        @Override
        public void run() {
            refresh();
            handler.postDelayed(this, 1000);
        }
    };

    private void refresh() {
        boolean ready = RuntimeService.ready(this);
        boolean installed = RuntimeService.studioInstalled(Runtime.rootfs(this));
        boolean busy = RuntimeService.busy();
        boolean running = RuntimeService.studioRunning();
        if (busy)   // the setup log is what the user is watching; don't let the screen sleep on it
            MobileOverlay.keepAwake(this, 60_000);
        status.setText(busy ? "Setting up… (" + Runtime.arch() + ", " + Runtime.engine(this) + ")"
                : !ready ? "Not set up yet. This downloads about 1 GB."
                : !installed ? "Runtime ready. Roblox Studio is not installed yet."
                : running ? "Roblox Studio is running." : "Ready.");
        setup.setEnabled(!busy);
        setup.setText(ready && installed ? "Repair setup" : "Set up and install Roblox Studio");
        desktop.setEnabled(ready && installed);
        mobile.setEnabled(ready && installed);
        close.setVisibility(running ? View.VISIBLE : View.GONE);
        close.setEnabled(running);
        log.setText(tail(Runtime.logFile(this, busy || !installed ? "setup" : "studio"), 6000));
        if (ready && installed && !busy)
            maybeAskBatteryOptimization();
    }

    /**
     * Ask once to be exempt from battery optimization. This is the strongest background protection a
     * normal app can request, and it complements the foreground services; it does not change LMK
     * priority or make Studio unkillable. Never ask again after the first answer.
     */
    private void maybeAskBatteryOptimization() {
        if (isFinishing() || isDestroyed())
            return;
        SharedPreferences prefs = getSharedPreferences("runtime", MODE_PRIVATE);
        if (prefs.getBoolean("batteryPromptShown", false))
            return;
        PowerManager pm = getSystemService(PowerManager.class);
        if (pm == null || pm.isIgnoringBatteryOptimizations(getPackageName()))
            return;
        prefs.edit().putBoolean("batteryPromptShown", true).apply();
        new AlertDialog.Builder(this)
                .setTitle("Keep Studio running")
                .setMessage("Android can stop StudioDroid while a place is loading. Allow it to run without battery restrictions?")
                .setPositiveButton("Allow", (dialog, which) -> requestBatteryExemption())
                .setNegativeButton("Not now", null)
                .show();
    }

    private void requestBatteryExemption() {
        try {
            startActivity(new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                    Uri.parse("package:" + getPackageName())));
        } catch (ActivityNotFoundException | SecurityException e) {
            startActivity(new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS));
        }
    }

    private static String tail(File f, int bytes) {
        try (RandomAccessFile r = new RandomAccessFile(f, "r")) {
            long start = Math.max(0, r.length() - bytes);
            r.seek(start);
            byte[] buf = new byte[(int) (r.length() - start)];
            r.readFully(buf);
            return new String(buf);
        } catch (Exception e) {
            return "";
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        handler.post(tick);
    }

    @Override
    protected void onPause() {
        handler.removeCallbacks(tick);
        super.onPause();
    }
}

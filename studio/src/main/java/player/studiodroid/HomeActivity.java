package player.studiodroid;

import android.app.Activity;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.Typeface;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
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
    private Button setup, desktop, mobile;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        MobileOverlay.install();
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
        box.addView(setup);
        box.addView(desktop);
        box.addView(mobile);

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

    private void openDesktop() {
        MobileOverlay.enabled = false;
        service(RuntimeService.ACTION_STUDIO);
        startActivity(new Intent(this, com.termux.x11.MainActivity.class));
    }

    private void openMobile() {
        service(RuntimeService.ACTION_STUDIO);
        service(RuntimeService.ACTION_WEBSTUDIO);
        MobileOverlay.enabled = true;
        startActivity(new Intent(this, com.termux.x11.MainActivity.class));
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
        status.setText(busy ? "Setting up… (" + Runtime.arch() + ", " + Runtime.engine(this) + ")"
                : !ready ? "Not set up yet. This downloads about 1 GB."
                : !installed ? "Runtime ready. Roblox Studio is not installed yet."
                : RuntimeService.studioRunning() ? "Roblox Studio is running." : "Ready.");
        setup.setEnabled(!busy);
        setup.setText(ready && installed ? "Repair setup" : "Set up and install Roblox Studio");
        desktop.setEnabled(ready && installed);
        mobile.setEnabled(ready && installed);
        log.setText(tail(Runtime.logFile(this, busy || !installed ? "setup" : "studio"), 6000));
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

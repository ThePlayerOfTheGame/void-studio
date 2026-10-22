package player.studiodroid;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.FileObserver;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;

import com.termux.x11.LorieView;
import com.termux.x11.MainActivity;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;

/**
 * Desktop and mobile mode on the display.
 *
 * Desktop mode shows Studio's whole window, fitted to the screen by fill.py. Mobile mode shows only
 * Studio's 3D view, edge to edge and pixel for pixel, with Studio's touch layout plugin
 * (scripts/StudioDroidTouch.luau) drawing the controls inside it:
 *
 * - the app writes the view's size into /tmp/studio-droid-mode ("mobile W H");
 * - fill.py grows the X screen until Studio's 3D view is exactly that size (Studio's panels and ribbon
 *   still exist around it) and reports the 3D view's rectangle in /tmp/studio-droid-crop;
 * - the app sets that X screen size (a custom resolution) and has the renderer draw only the rectangle
 *   (LorieView.setCrop); touches map through the same rectangle. While a Studio dialog is open the crop
 *   is lifted so the dialog can be reached.
 */
final class MobileOverlay {
    private static final String TAG = "StudioDroid";
    private static final String PILL = "studiodroid-pill";
    private static final String CROP = "studio-droid-crop";

    /** Mobile mode (only Studio's 3D view, with the touch layout) instead of the whole Studio window. */
    static volatile boolean enabled;

    private static final Handler handler = new Handler(Looper.getMainLooper());
    private static FileObserver cropWatch;
    private static View.OnLayoutChangeListener sizeWatch;
    private static String lastMode = "";

    static void install() {
        MainActivity.overlayHook = MobileOverlay::attach;
    }

    private static void attach(MainActivity activity, FrameLayout root) {
        View old = root.findViewWithTag(PILL);
        if (old != null)
            root.removeView(old);
        LorieView view = activity.getLorieView();
        if (sizeWatch != null)
            view.removeOnLayoutChangeListener(sizeWatch);
        if (cropWatch != null)
            cropWatch.stopWatching();
        sizeWatch = null;
        cropWatch = null;

        if (enabled) {
            // The view's size decides the 3D view's size; rotation changes it.
            sizeWatch = (v, l, t, r, b, ol, ot, or, ob) -> handler.post(() -> {
                applyMode(activity);
                applyCrop(activity);
            });
            view.addOnLayoutChangeListener(sizeWatch);
            File tmp = XServerService.tmpDir(activity);
            // A report from before (another Studio window, another size) would put the crop anywhere.
            //noinspection ResultOfMethodCallIgnored
            new File(tmp, CROP).delete();
            setResolution(activity, null);   // start from the view's own size, not an old mobile one
            cropWatch = new FileObserver(tmp.getPath(), FileObserver.CLOSE_WRITE | FileObserver.MOVED_TO) {
                @Override
                public void onEvent(int event, String path) {
                    if (CROP.equals(path))
                        handler.post(() -> applyCrop(activity));
                }
            };
            cropWatch.startWatching();
            handler.post(() -> applyCrop(activity));
        } else {
            view.setCrop(0, 0, 0, 0, new android.graphics.Rect());
            setResolution(activity, null);
        }
        applyMode(activity);
        addPill(activity, root);
    }

    /**
     * Desktop mode remembers portrait or landscape; mobile mode follows the phone. Termux:X11 applies its
     * orientation and resolution settings as soon as they change.
     */
    private static void applyMode(MainActivity activity) {
        // The extra-keys bar sits below the picture instead of over it, so the picture is what can be seen.
        // Only changed values are written: a write re-lays the view out, which calls this again.
        SharedPreferences prefs = android.preference.PreferenceManager.getDefaultSharedPreferences(activity);
        String orientation = enabled ? "auto" : desktopOrientation(activity);
        if (!orientation.equals(prefs.getString("forceOrientation", "")) || !prefs.getBoolean("adjustHeightForEK", false))
            prefs.edit().putString("forceOrientation", orientation).putBoolean("adjustHeightForEK", true).apply();
        // The size the 3D view must have: the view minus the bars over it (the extra-keys bar).
        android.graphics.Rect area = activity.getLorieView().getAvailableRect();
        String mode = enabled ? "mobile " + area.width() + " " + area.height() : "desktop";
        if (mode.equals(lastMode))
            return;
        lastMode = mode;
        try {
            Files.write(new File(XServerService.tmpDir(activity), "studio-droid-mode").toPath(), mode.getBytes());
        } catch (IOException e) {
            Log.e(TAG, "cannot record the display mode", e);
        }
    }

    /** fill.py's report: "screen W H" (the X screen size it needs) and "crop X Y W H" or "crop off". */
    private static void applyCrop(MainActivity activity) {
        if (!enabled)
            return;
        String text;
        try {
            text = new String(Files.readAllBytes(new File(XServerService.tmpDir(activity), CROP).toPath()));
        } catch (IOException e) {
            return;
        }
        int[] crop = null;
        String screen = null;
        for (String line : text.split("\n")) {
            String[] f = line.trim().split("\\s+");
            try {
                if (f[0].equals("screen") && f.length == 3)
                    screen = Integer.parseInt(f[1]) + "x" + Integer.parseInt(f[2]);
                else if (f[0].equals("crop") && f.length == 5)
                    crop = new int[] {Integer.parseInt(f[1]), Integer.parseInt(f[2]), Integer.parseInt(f[3]), Integer.parseInt(f[4])};
            } catch (NumberFormatException ignored) {
            }
        }
        if (screen != null)
            setResolution(activity, screen);
        LorieView view = activity.getLorieView();
        if (crop != null)
            view.setCrop(crop[0], crop[1], crop[2], crop[3], view.getAvailableRect());
        else
            view.setCrop(0, 0, 0, 0, new android.graphics.Rect());
    }

    /** A custom X screen size (mobile mode), or the view's own size (null). */
    private static void setResolution(Context ctx, String size) {
        SharedPreferences prefs = android.preference.PreferenceManager.getDefaultSharedPreferences(ctx);
        String mode = size != null ? "custom" : "native";
        if (mode.equals(prefs.getString("displayResolutionMode", "native"))
                && (size == null || size.equals(prefs.getString("displayResolutionCustom", ""))))
            return;
        SharedPreferences.Editor e = prefs.edit().putString("displayResolutionMode", mode);
        if (size != null)
            e.putString("displayResolutionCustom", size).putBoolean("adjustResolution", false);
        e.apply();
    }

    /** Desktop mode's orientation, landscape unless the user rotated it (remembered). */
    private static String desktopOrientation(Context ctx) {
        return ctx.getSharedPreferences("runtime", Context.MODE_PRIVATE).getString("desktopOrientation", "landscape");
    }

    /**
     * Desktop mode: rotate (a tall dialog's buttons can be out of reach in landscape) and Mobile.
     * Mobile mode: Desktop only; the touch layout leaves the top right corner free for it.
     */
    private static void addPill(MainActivity activity, FrameLayout root) {
        LinearLayout pill = new LinearLayout(activity);
        pill.setTag(PILL);
        pill.setAlpha(0.8f);
        if (enabled) {
            pill.addView(button(activity, "Desktop", v -> {
                enabled = false;
                attach(activity, root);
            }));
        } else {
            Button rotate = button(activity, desktopOrientation(activity).equals("portrait") ? "Landscape" : "Portrait", null);
            rotate.setOnClickListener(v -> {
                String next = desktopOrientation(activity).equals("portrait") ? "landscape" : "portrait";
                activity.getSharedPreferences("runtime", Context.MODE_PRIVATE).edit()
                        .putString("desktopOrientation", next).apply();
                rotate.setText(next.equals("portrait") ? "Landscape" : "Portrait");
                applyMode(activity);    // Termux:X11 rotates the display; fill.py fits the existing window
            });
            pill.addView(rotate);
            pill.addView(button(activity, "Mobile", v -> {
                enabled = true;
                attach(activity, root);
            }));
        }
        root.addView(pill, new FrameLayout.LayoutParams(-2, -2, Gravity.TOP | Gravity.END));
        pill.setElevation(1000f);
        pill.bringToFront();
    }

    private static Button button(Context ctx, String label, View.OnClickListener onClick) {
        Button b = new Button(ctx);
        b.setAllCaps(false);
        b.setText(label);
        if (onClick != null)
            b.setOnClickListener(onClick);
        return b;
    }
}

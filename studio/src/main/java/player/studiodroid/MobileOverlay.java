package player.studiodroid;

import android.annotation.SuppressLint;
import android.content.Context;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.Rect;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.webkit.JavascriptInterface;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Button;
import android.widget.FrameLayout;

import com.termux.x11.MainActivity;

import java.io.IOException;

/**
 * Mobile mode: the touch editor (WebStudio on 127.0.0.1:8790) laid over the live X display instead of
 * pictures of it. The page leaves its view box transparent and reports where it is; Studio's window is
 * moved so its 3D view sits exactly under the box, and touches inside the box go to the X server as in
 * desktop mode, so what shows there is what Studio is drawing, frame for frame.
 */
final class MobileOverlay {
    private static final String TAG = "StudioDroid";
    private static final String URL = "http://127.0.0.1:8790/?native=1";
    private static final String OVERLAY = "studiodroid-overlay", PILL = "studiodroid-pill";

    /** Whether the display should show the touch editor on top (mobile mode) or the bare Studio window. */
    static volatile boolean enabled;

    static void install() {
        MainActivity.overlayHook = MobileOverlay::attach;
    }

    private static void attach(MainActivity activity, FrameLayout root) {
        View overlay = root.findViewWithTag(OVERLAY), pill = root.findViewWithTag(PILL);
        applyMode(activity);
        if (!enabled) {
            if (overlay != null)
                overlay.setVisibility(View.GONE);
            if (pill == null)
                addPill(activity, root);
            return;
        }
        if (pill != null)
            root.removeView(pill);
        if (overlay == null) {
            overlay = new Overlay(activity, activity.getInputView());
            overlay.setTag(OVERLAY);
            root.addView(overlay, new FrameLayout.LayoutParams(-1, -1));
        }
        // Above everything the display draws, Termux:X11's extra-keys bar included (the touch editor
        // has its own controls); Termux:X11 shows and hides that bar itself, so cover it, don't hide it.
        overlay.setVisibility(View.VISIBLE);
        overlay.setElevation(1000f);
        overlay.bringToFront();
    }

    /**
     * Desktop mode remembers portrait or landscape, with fill.py fitting Studio to the screen;
     * mobile mode follows the phone (the touch editor is laid out for portrait). Termux:X11 applies
     * its orientation setting as soon as it changes.
     */
    private static void applyMode(MainActivity activity) {
        android.preference.PreferenceManager.getDefaultSharedPreferences(activity).edit()
                .putString("forceOrientation", enabled ? "auto" : desktopOrientation(activity)).apply();
        try {
            java.nio.file.Files.write(new java.io.File(XServerService.tmpDir(activity), "studio-droid-mode").toPath(),
                    (enabled ? "mobile" : "desktop").getBytes());
        } catch (IOException e) {
            Log.e(TAG, "cannot record the display mode", e);
        }
    }

    /** Desktop mode's orientation, landscape unless the user rotated it (remembered). */
    private static String desktopOrientation(Context ctx) {
        return ctx.getSharedPreferences("runtime", Context.MODE_PRIVATE).getString("desktopOrientation", "landscape");
    }

    /**
     * In desktop mode, two small buttons: rotate (landscape and portrait; a tall dialog's buttons can
     * be out of reach in landscape) and back to the touch editor.
     */
    private static void addPill(MainActivity activity, FrameLayout root) {
        android.widget.LinearLayout pill = new android.widget.LinearLayout(activity);
        pill.setTag(PILL);
        pill.setAlpha(0.75f);

        Button rotate = new Button(activity);
        rotate.setAllCaps(false);
        rotate.setText(desktopOrientation(activity).equals("portrait") ? "Landscape" : "Portrait");
        rotate.setOnClickListener(v -> {
            String next = desktopOrientation(activity).equals("portrait") ? "landscape" : "portrait";
            activity.getSharedPreferences("runtime", Context.MODE_PRIVATE).edit()
                    .putString("desktopOrientation", next).apply();
            rotate.setText(next.equals("portrait") ? "Landscape" : "Portrait");
            applyMode(activity);    // Termux:X11 rotates the display
            // RandR reports the new mode; fill.py fits the existing Studio window.

        });

        Button mobile = new Button(activity);
        mobile.setAllCaps(false);
        mobile.setText("Mobile");
        mobile.setOnClickListener(v -> {
            enabled = true;
            activity.startService(new Intent(activity, RuntimeService.class).setAction(RuntimeService.ACTION_WEBSTUDIO));
            attach(activity, root);
        });

        pill.addView(rotate);
        pill.addView(mobile);
        root.addView(pill, new FrameLayout.LayoutParams(-2, -2, Gravity.TOP | Gravity.END));
    }

    @SuppressLint("ViewConstructor")
    private static final class Overlay extends WebView {
        private final Handler handler = new Handler(Looper.getMainLooper());
        private final View input;
        private final Rect hole = new Rect();     // the page's view box, in this view's pixels
        private boolean toInput;                   // the current gesture started inside the box
        private String aligned = "";
        private final Runnable align = this::alignStudio;

        @SuppressLint({"SetJavaScriptEnabled", "AddJavascriptInterface"})
        Overlay(MainActivity activity, View input) {
            super(activity);
            this.input = input;
            setBackgroundColor(Color.TRANSPARENT);
            WebSettings s = getSettings();
            s.setJavaScriptEnabled(true);
            s.setDomStorageEnabled(true);
            setWebViewClient(new WebViewClient() {
                @Override
                public void onReceivedError(WebView view, WebResourceRequest request, WebResourceError error) {
                    if (request.isForMainFrame())   // the server starts with the app: keep trying
                        handler.postDelayed(() -> view.loadUrl(URL), 1500);
                }

                @Override
                public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                    if ("127.0.0.1".equals(request.getUrl().getHost()))
                        return false;
                    getContext().startActivity(new Intent(Intent.ACTION_VIEW, request.getUrl()));
                    return true;
                }
            });
            // Only the app's own page is loaded here, so the bridge is never exposed to other sites.
            addJavascriptInterface(new Bridge(activity), "StudioDroid");
            loadUrl(URL);
        }

        @Override
        public boolean dispatchTouchEvent(MotionEvent e) {
            if (e.getActionMasked() == MotionEvent.ACTION_DOWN)
                toInput = !hole.isEmpty() && hole.contains((int) e.getX(), (int) e.getY());
            return toInput ? input.dispatchTouchEvent(e) : super.dispatchTouchEvent(e);
        }

        @Override
        public boolean dispatchGenericMotionEvent(MotionEvent e) {
            // Mouse and trackpad over the box (hover, wheel) belong to Studio too.
            if (!hole.isEmpty() && hole.contains((int) e.getX(), (int) e.getY()))
                return input.dispatchGenericMotionEvent(e);
            return super.dispatchGenericMotionEvent(e);
        }

        void setHole(Rect r) {
            hole.set(r);
            handler.removeCallbacks(align);
            handler.postDelayed(align, 150);       // coalesce a burst of layout changes
        }

        /** Move and size Studio's window so its 3D view lands under the box (done in the rootfs). */
        private void alignStudio() {
            if (hole.isEmpty())
                return;
            String key = hole.flattenToString() + "@" + getWidth() + "x" + getHeight();
            if (key.equals(aligned))
                return;
            aligned = key;
            Context ctx = getContext().getApplicationContext();
            try {
                Runtime.script(ctx, false, "studio.sh", "align",
                        String.valueOf(hole.left), String.valueOf(hole.top),
                        String.valueOf(hole.width()), String.valueOf(hole.height()),
                        String.valueOf(getWidth()), String.valueOf(getHeight()))
                        .redirectOutput(Runtime.logFile(ctx, "align")).start();
            } catch (IOException e) {
                Log.e(TAG, "cannot align Studio's view", e);
            }
        }

        final class Bridge {
            private final MainActivity activity;

            Bridge(MainActivity activity) {
                this.activity = activity;
            }

            /** The page uses the live display instead of pictures. */
            @JavascriptInterface
            public boolean nativeView() {
                return true;
            }

            /** Where the page's view box is, in CSS pixels; an empty box when the view is not shown. */
            @JavascriptInterface
            public void viewBox(double x, double y, double w, double h) {
                float d = getResources().getDisplayMetrics().density;
                Rect r = w <= 0 || h <= 0 ? new Rect()
                        : new Rect((int) Math.round(x * d), (int) Math.round(y * d),
                                   (int) Math.round((x + w) * d), (int) Math.round((y + h) * d));
                handler.post(() -> setHole(r));
            }

            @JavascriptInterface
            public void openDesktop() {
                handler.post(() -> {
                    enabled = false;
                    attach(activity, (FrameLayout) Overlay.this.getParent());
                });
            }
        }
    }
}

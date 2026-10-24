package player.studiodroid;

import android.animation.ObjectAnimator;
import android.animation.ValueAnimator;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.res.ColorStateList;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Rect;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.os.FileObserver;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.animation.LinearInterpolator;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.PopupMenu;
import android.widget.TextView;

import com.termux.x11.LorieView;
import com.termux.x11.MainActivity;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.file.Files;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Desktop and mobile mode on the display.
 *
 * Desktop mode shows Studio's whole window, fitted to the screen by fill.py. Mobile mode shows only
 * Studio's 3D view, scaled to fill the display, with Studio's touch layout plugin
 * (scripts/StudioDroidTouch.luau) drawing the controls inside it:
 *
 * - the app writes the view's size into /tmp/studio-droid-mode ("mobile W H");
 * - fill.py fits the X screen within a pixel budget (Studio's panels and ribbon still exist around it)
 *   and reports the actual 3D view's rectangle in /tmp/studio-droid-crop;
 * - the app sets that X screen size (a custom resolution) and has the renderer draw only the rectangle
 *   (LorieView.setCrop); touches map through the same rectangle. While a Studio dialog is open the crop
 *   is lifted so the dialog can be reached.
 *
 * Studio's own UI is never shown in mobile mode: until the 3D view is cropped (Studio starting, a place
 * opening) a cover stands in front, and the app's place picker (PlacesActivity) replaces Studio's start
 * page (fill.py reports "page home" with the crop) and opens when the touch layout's place name is
 * tapped (fill.py writes "places" to /tmp/studio-droid-request).
 */
final class MobileOverlay {
    private static final String TAG = "StudioDroid";
    private static final String PILL = "studiodroid-pill";
    private static final String CROP = "studio-droid-crop", REQUEST = "studio-droid-request", COVER = "studiodroid-cover",
            COVER_STATUS = "studiodroid-cover-status", SIGNIN = "studio-droid-signin";

    /** The place being opened, for the cover ("Opening MIC [DEV]…"). */
    static volatile String opening;
    private static long openingSince;
    /** Studio is on its start page (no place open): nothing to go back to from the place picker. */
    static volatile boolean atHome;
    private static final long OPENING_TIMEOUT = 360_000;   // a big cloud place takes minutes on a phone
    private static long homeSince;

    /** Mobile mode (only Studio's 3D view, with the touch layout) instead of the whole Studio window. */
    static volatile boolean enabled;

    /** Showing Studio's own sign-in page until the account is authenticated. */
    static volatile boolean signingIn;

    /** The touch plugin has reported its layout on screen (fill.py's "ui 1"). */
    static volatile boolean uiReady;
    /** The play client reported that the game and local character are loaded. */
    static volatile boolean playReady;
    private static boolean playStarting;
    private static int[] lastViewportCrop;
    private static long layoutSettlingUntil;

    /** A new place must not reuse the previous place's crop/readiness. */
    static void beginPlace() {
        lastViewportCrop = null;
        layoutSettlingUntil = 0;
        uiReady = playReady = playStarting = false;
    }

    /** The place's icon and creator, for the loading cover's art (from the place picker). */
    static volatile String openingIcon, openingCreator;
    /** The place's name for the top bar; it stays after the place has opened. */
    static volatile String placeName;

    /** The native top bar (play controls, Client/Server) and bottom bar (the four transform tools). */
    private static final int TOP_DP = 52, TOOLS_DP = 56, TABS_DP = 56;
    private static final String[] TOOLS = {"select", "move", "scale", "rotate"};
    private static final String[] TOOL_GLYPHS = {"\u2196", "\u2725", "\u2922", "\u21bb"};
    private static final String[] TOOL_LABELS = {"Select", "Move", "Scale", "Rotate"};
    /** The plugin's tabs: View is the 3D view itself, the others open panels over it. */
    private static final String[] TABS = {"view", "explorer", "properties", "output"};
    private static final String[] TAB_GLYPHS = {"\u25c8", "\u2261", "\u24d8", "\u25a4"};
    private static final String[] TAB_LABELS = {"View", "Explorer", "Properties", "Output"};
    private static String chromeTab = "view";
    private static final View[] chromeTabCells = new View[TABS.length];
    private static View chromeToolsRow;
    private static final int NAV = 0xff121215, TEXT = 0xfff7f7f8, TEXT2 = 0xffd5d7dd, DIM = 0xff8a8c95,
            ACCENT = 0xff335fff, RAISE = 0xff202227, LINE = 0x1fd0d9fb, PLAY_GREEN = 0xff39c582,
            PLAY_AMBER = 0xffffb02e, STOP_RED = 0xffdf281f;
    private static final String COMMAND_FILE = "studio-droid-command";
    private static View chromeTop, chromeBottom;
    private static TextView chromeTitle, chromeClientTab, chromeServerTab;
    private static ImageView chromePlay;
    private static final Map<String, Bitmap> studioIcons = new HashMap<>();
    private static View chromeUndo, chromeRedo, chromeStop, chromeSegment;
    private static TextView chromeToggle;
    private static final View[] chromeTools = new View[TOOLS.length];
    private static String chromeTool;
    /** The four transform tools' bar is shown; hidden, the camera gets the whole space to pan and zoom. */
    private static boolean toolsShown = true;
    /** The last chrome refresh was inside a play test, so the editor can be restored whole. */
    private static boolean chromeTesting;
    private static boolean chromeClient = true, chromePaused, touchDirect;

    private static final Handler handler = new Handler(Looper.getMainLooper());
    private static final ExecutorService cameraInput = Executors.newSingleThreadExecutor();
    private static final Object cameraInputLock = new Object();
    private static double pendingCameraZoom;
    private static boolean sendingCameraZoom;
    private static FileObserver cropWatch;
    private static View.OnLayoutChangeListener sizeWatch;
    private static Runnable pendingLayout;
    private static Runnable studioWatch;
    private static String lastMode = "";
    private static android.os.PowerManager.WakeLock loading;
    private static ObjectAnimator coverLine;
    private static Runnable signInCheck;
    private static boolean signInPolling;

    /**
     * Keep the display on (and wake it if it already dimmed) while Studio starts or a place loads: that
     * takes minutes on a phone, longer than the usual screen timeout, and a sleeping screen makes it
     * look stuck. Each call extends the timeout; {@link #awakeDone()} releases it as soon as the 3D
     * view is up. The time limit means a lock is never held indefinitely if that moment never comes.
     */
    static void keepAwake(Context ctx, long millis) {
        if (loading == null) {
            android.os.PowerManager pm = (android.os.PowerManager)
                    ctx.getApplicationContext().getSystemService(Context.POWER_SERVICE);
            loading = pm.newWakeLock(android.os.PowerManager.SCREEN_BRIGHT_WAKE_LOCK
                    | android.os.PowerManager.ACQUIRE_CAUSES_WAKEUP, "StudioDroid:loading");
            loading.setReferenceCounted(false);
        }
        loading.acquire(millis);
    }

    static void awakeDone() {
        if (loading != null && loading.isHeld())
            loading.release();
    }

    /**
     * Desktop mode has no crop/cover to report a dead Studio. If its process is killed (usually by
     * Android's low-memory killer), return to Home instead of leaving a black display behind.
     */
    private static void startStudioWatch(MainActivity activity) {
        stopStudioWatch();
        if (signingIn)
            return;
        studioWatch = () -> {
            if (activity.isFinishing() || activity.isDestroyed() || signingIn)
                return;
            if (!RuntimeService.studioRunning() && !RuntimeService.placePending()) {
                Intent next = new Intent(activity, enabled ? PlacesActivity.class : HomeActivity.class);
                next.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP);
                activity.startActivity(next);
                return;
            }
            handler.postDelayed(studioWatch, 2000);
        };
        handler.postDelayed(studioWatch, 8000);
    }

    private static void stopStudioWatch() {
        if (studioWatch != null)
            handler.removeCallbacks(studioWatch);
        studioWatch = null;
    }

    static void install() {
        MainActivity.cameraPinchMode = () -> enabled && !signingIn && !playReady && !playStarting
                && uiReady && "view".equals(chromeTab) && chromeTool == null;
        MainActivity.cameraZoomHook = MobileOverlay::sendCameraZoom;
        MainActivity.overlayHook = MobileOverlay::attach;
    }

    private static void attach(MainActivity activity, FrameLayout root) {
        View old = root.findViewWithTag(PILL);
        if (old != null)
            root.removeView(old);
        View oldCover = root.findViewWithTag(COVER);
        if (oldCover != null) {
            root.removeView(oldCover);
            if (coverLine != null) {
                coverLine.cancel();
                coverLine = null;
            }
        }
        removeChrome();
        LorieView view = activity.getLorieView();
        view.setCursorHidden(enabled && !signingIn);
        if (sizeWatch != null)
            view.removeOnLayoutChangeListener(sizeWatch);
        if (cropWatch != null)
            cropWatch.stopWatching();
        sizeWatch = null;
        cropWatch = null;
        if (pendingLayout != null)
            handler.removeCallbacks(pendingLayout);

        if (enabled) {
            // Put the cover in the decor before changing X11's resolution. The preference change can
            // trigger a relayout immediately, so the first intermediate Studio frame must already be masked.
            if (!signingIn)
                addCover(activity, root);
            // The view's size decides the 3D view's size; rotation changes it.
            pendingLayout = () -> {
                if (!enabled || activity.isDestroyed())
                    return;
                applyMode(activity);
                applyCrop(activity);
            };
            sizeWatch = (v, l, t, r, b, ol, ot, or, ob) -> {
                handler.removeCallbacks(pendingLayout);
                handler.postDelayed(pendingLayout, 250);
            };
            view.addOnLayoutChangeListener(sizeWatch);
            File tmp = XServerService.tmpDir(activity);
            // A report from before (another Studio window, another size) would put the crop anywhere.
            //noinspection ResultOfMethodCallIgnored
            new File(tmp, CROP).delete();
            // Keep the existing framebuffer until fill.py supplies a bounded replacement. Resetting
            // to native here allocates an unnecessary full-size buffer during the mode transition.
            //noinspection ResultOfMethodCallIgnored
            new File(tmp, REQUEST).delete();
            cropWatch = new FileObserver(tmp.getPath(), FileObserver.CLOSE_WRITE | FileObserver.MOVED_TO) {
                @Override
                public void onEvent(int event, String path) {
                    if (CROP.equals(path))
                        handler.post(() -> applyCrop(activity));
                    else if (REQUEST.equals(path))
                        handler.post(() -> handleRequest(activity, tmp));
                }
            };
            cropWatch.startWatching();
            handler.post(() -> applyCrop(activity));
        } else {
            view.setCursorHidden(false);
            view.setCrop(0, 0, 0, 0, new android.graphics.Rect());
            setResolution(activity, null);
            if (touchDirect) {
                touchDirect = false;
                activity.setTouchMode("2");
            }
        }
        applyMode(activity);
        if (enabled && !signingIn)
            updateChrome(activity);
        else
            setLorieMargins(activity, 0, 0);
        if (!enabled || signingIn)
            addPill(activity, root);
        if (signingIn)
            startSignInWatch(activity);
        else
            stopSignInWatch();
        if (!enabled || opening != null)
            startStudioWatch(activity);
        else
            stopStudioWatch();
    }

    /** Routes touch-plugin file actions to Android's native picker. */
    private static void handleRequest(MainActivity activity, File tmp) {
        File request = new File(tmp, REQUEST);
        String action = "";
        try {
            action = new String(Files.readAllBytes(request.toPath())).trim();
        } catch (IOException e) {
            Log.e(TAG, "cannot read Studio request", e);
        }
        //noinspection ResultOfMethodCallIgnored
        request.delete();
        if ("desktop".equals(action)) {
            enabled = false;
            uiReady = false;
            playReady = false;
            FrameLayout content = activity.findViewById(android.R.id.content);
            attach(activity, (FrameLayout) content.getChildAt(0));
        } else if ("places".equals(action)) {
            activity.startActivity(new Intent(activity, PlacesActivity.class));
        } else if ("openfile".equals(action) || "import".equals(action) || "importmodel".equals(action)) {
            activity.startActivity(new Intent(activity, FilePickerActivity.class)
                    .putExtra(FilePickerActivity.EXTRA_ACTION, action));
        }
    }

    /** Mobile mode's stand-in while Studio has no ready 3D view: a Studio-branded loading screen. */
    private static void addCover(MainActivity activity, FrameLayout root) {
        float density = activity.getResources().getDisplayMetrics().density;
        FrameLayout cover = new FrameLayout(activity);
        cover.setTag(COVER);
        cover.setBackgroundColor(0xff121215);
        cover.setClickable(true);    // nothing reaches Studio through it

        // The place's own icon, enlarged and softened behind a dark scrim, like Roblox's loading screen.
        ImageView art = new ImageView(activity);
        art.setScaleType(ImageView.ScaleType.CENTER_CROP);
        cover.addView(art, new FrameLayout.LayoutParams(-1, -1));
        View scrim = new View(activity);
        scrim.setBackgroundColor(0xb8121215);
        cover.addView(scrim, new FrameLayout.LayoutParams(-1, -1));

        int pad = (int) (22 * density);
        int cardWidth = Math.min((int) (activity.getResources().getDisplayMetrics().widthPixels * 0.88f),
                (int) (420 * density));
        LinearLayout card = new LinearLayout(activity);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setGravity(Gravity.CENTER_HORIZONTAL);
        card.setPadding(pad, pad, pad, pad);
        card.setBackground(round(0xe6191a1f, (int) (14 * density), 0x1fd0d9fb, (int) density));
        cover.addView(card, new FrameLayout.LayoutParams(cardWidth, -2, Gravity.CENTER));

        int iconSize = (int) (96 * density);
        ImageView icon = new ImageView(activity);
        icon.setBackground(round(RAISE, (int) (10 * density), 0, 0));
        icon.setClipToOutline(true);
        icon.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        icon.setImageResource(R.drawable.studio_logo);
        card.addView(icon, new LinearLayout.LayoutParams(iconSize, iconSize));

        String name = opening != null ? opening : placeName != null ? placeName : "Roblox Studio";
        TextView title = coverText(activity, name, 20, TEXT, true);
        title.setSingleLine(true);
        title.setEllipsize(android.text.TextUtils.TruncateAt.END);
        title.setPadding(0, (int) (14 * density), 0, 0);
        card.addView(title);

        String creator = openingCreator;
        if (creator != null && !creator.isEmpty()) {
            TextView by = coverText(activity, creator, 14, TEXT2, false);
            by.setSingleLine(true);
            by.setEllipsize(android.text.TextUtils.TruncateAt.END);
            by.setPadding(0, (int) (4 * density), 0, 0);
            card.addView(by);
        }

        TextView label = coverText(activity, loadingText(), 13, DIM, false);
        label.setTag(COVER_STATUS);
        label.setPadding(0, (int) (16 * density), 0, 0);
        card.addView(label);

        // Studio's updater uses a thin blue line; a darker track makes the moving segment readable.
        int lineHeight = Math.max(2, (int) (3 * density + 0.5f));
        FrameLayout track = new FrameLayout(activity);
        GradientDrawable trackBg = new GradientDrawable();
        trackBg.setColor(0x2e335fff);
        trackBg.setCornerRadius(lineHeight);
        track.setBackground(trackBg);
        View segment = new View(activity);
        GradientDrawable segmentBg = new GradientDrawable();
        segmentBg.setColor(0xff335fff);
        segmentBg.setCornerRadius(lineHeight);
        segment.setBackground(segmentBg);
        int segmentWidth = (int) (72 * density + 0.5f);
        track.addView(segment, new FrameLayout.LayoutParams(segmentWidth, -1));
        int trackWidth = cardWidth - 2 * pad;
        LinearLayout.LayoutParams lineParams = new LinearLayout.LayoutParams(trackWidth, lineHeight);
        lineParams.topMargin = (int) (14 * density + 0.5f);
        card.addView(track, lineParams);
        if (coverLine != null)
            coverLine.cancel();
        coverLine = ObjectAnimator.ofFloat(segment, "translationX", -segmentWidth, trackWidth);
        coverLine.setDuration(1300);
        coverLine.setRepeatCount(ValueAnimator.INFINITE);
        coverLine.setInterpolator(new LinearInterpolator());
        coverLine.start();

        Button escape = new Button(activity);
        escape.setText("Desktop");
        escape.setAllCaps(false);
        escape.setTextSize(13);
        escape.setTextColor(0xff8a8c95);
        escape.setBackground(null);
        escape.setAlpha(0.75f);
        escape.setOnClickListener(v -> {
            enabled = false;
            uiReady = false;
            playReady = false;
            attach(activity, root);
        });
        FrameLayout.LayoutParams escapeParams = new FrameLayout.LayoutParams(-2, -2, Gravity.CENTER_HORIZONTAL | Gravity.BOTTOM);
        escapeParams.bottomMargin = (int) (48 * density);
        cover.addView(escape, escapeParams);

        root.addView(cover, new FrameLayout.LayoutParams(-1, -1));
        cover.setElevation(999f);
        cover.bringToFront();
        loadCoverArt(activity, art, icon, openingIcon);
    }

    private static TextView coverText(Context ctx, String text, float size, int color, boolean bold) {
        TextView t = new TextView(ctx);
        t.setText(text);
        t.setTextSize(size);
        t.setTextColor(color);
        t.setGravity(Gravity.CENTER);
        t.setTypeface(Typeface.create("sans-serif", bold ? Typeface.BOLD : Typeface.NORMAL));
        return t;
    }

    private static GradientDrawable round(int fill, int radius, int stroke, int strokeWidth) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(fill);
        d.setCornerRadius(radius);
        if (stroke != 0 && strokeWidth > 0)
            d.setStroke(strokeWidth, stroke);
        return d;
    }

    /**
     * The place's icon for the cover: the big version of the picker's 150 px icon, decoded twice, a tiny
     * copy for the background (upscaled, which blurs it) and a small one for the card.
     */
    private static void loadCoverArt(MainActivity activity, ImageView art, ImageView icon, String url) {
        if (url == null || !url.startsWith("https://"))
            return;
        String big = url.replace("/150/150/", "/512/512/");
        new Thread(() -> {
            try {
                File cached = new File(activity.getCacheDir(), "cover-" + Integer.toHexString(big.hashCode()));
                if (!cached.exists())
                    download(big, cached);
                Bitmap blur = decodeArt(cached, 96), card = decodeArt(cached, 256);
                handler.post(() -> {
                    if (activity.isDestroyed())
                        return;
                    if (blur != null)
                        art.setImageBitmap(blur);
                    if (card != null) {
                        icon.setScaleType(ImageView.ScaleType.CENTER_CROP);
                        icon.setImageBitmap(card);
                    }
                });
            } catch (IOException | RuntimeException e) {
                Log.w(TAG, "no cover art for " + big, e);
            }
        }, "cover art").start();
    }

    private static void download(String url, File target) throws IOException {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(10000);
        c.setReadTimeout(15000);
        File part = new File(target.getPath() + ".part");
        try (InputStream in = c.getInputStream(); OutputStream out = Files.newOutputStream(part.toPath())) {
            byte[] buf = new byte[8192];
            for (int n; (n = in.read(buf)) > 0; )
                out.write(buf, 0, n);
        } finally {
            c.disconnect();
        }
        if (!part.renameTo(target))
            part.delete();
    }

    private static Bitmap decodeArt(File file, int max) {
        BitmapFactory.Options bounds = new BitmapFactory.Options();
        bounds.inJustDecodeBounds = true;
        BitmapFactory.decodeFile(file.getPath(), bounds);
        BitmapFactory.Options opts = new BitmapFactory.Options();
        opts.inSampleSize = 1;
        while (Math.max(bounds.outWidth, bounds.outHeight) / opts.inSampleSize > max)
            opts.inSampleSize <<= 1;
        opts.inPreferredConfig = Bitmap.Config.RGB_565;
        return BitmapFactory.decodeFile(file.getPath(), opts);
    }

    private static void showCover(MainActivity activity, boolean show) {
        View cover = activity.getWindow().getDecorView().findViewWithTag(COVER);
        if (cover == null)
            return;
        TextView label = cover.findViewWithTag(COVER_STATUS);
        if (label != null)
            label.setText(loadingText());
        cover.setVisibility(show ? View.VISIBLE : View.GONE);
        if (coverLine != null) {
            if (show)
                coverLine.resume();
            else
                coverLine.pause();
        }
        if (show) {
            cover.setElevation(999f);
            cover.bringToFront();
        }
        if (!show) {
            opening = null;
            openingSince = 0;
            if (!signingIn)
                awakeDone();
        }
    }

    private static String loadingText() {
        if (opening != null)
            return "Opening " + opening + "…";
        // The place stays named while Studio reloads it (its dialogs and plugins), so the cover says so.
        if (!atHome && placeName != null && playReady == false && uiReady == false)
            return "Opening " + placeName + "…";
        return atHome ? "Loading your places…" : "Starting Studio…";
    }

    /** Show Studio's own sign-in page (QR/code) in the mobile display, then return to the picker. */
    static void beginSignIn(Context ctx) {
        signingIn = true;
        enabled = true;
        uiReady = false;
        playReady = false;
        opening = null;
        openingSince = 0;
        keepAwake(ctx, 10 * 60_000);
        try {
            Files.write(new File(XServerService.tmpDir(ctx), SIGNIN).toPath(), new byte[0]);
        } catch (IOException e) {
            Log.e(TAG, "cannot mark sign-in", e);
        }
        // Start Studio in mobile mode before it launches, so its heavy plugin profile is applied too.
        android.graphics.Point size = Runtime.realSize(ctx);
        lastMode = "";
        recordMode(ctx, "mobile " + Runtime.mobilePixels(ctx, size.x) + " " + Runtime.mobilePixels(ctx, size.y));
        ctx.startForegroundService(new Intent(ctx, RuntimeService.class).setAction(RuntimeService.ACTION_STUDIO));
    }

    private static void leaveSignIn(MainActivity activity) {
        signingIn = false;
        uiReady = false;
        playReady = false;
        opening = null;
        openingSince = 0;
        stopSignInWatch();
        //noinspection ResultOfMethodCallIgnored
        new File(XServerService.tmpDir(activity), SIGNIN).delete();
        activity.startForegroundService(new Intent(activity, RuntimeService.class).setAction(RuntimeService.ACTION_CLOSE));
        activity.startActivity(new Intent(activity, PlacesActivity.class));
        activity.finish();
    }

    private static void startSignInWatch(MainActivity activity) {
        stopSignInWatch();
        signInCheck = () -> checkSignIn(activity);
        handler.postDelayed(signInCheck, 1500);
    }

    private static void stopSignInWatch() {
        if (signInCheck != null)
            handler.removeCallbacks(signInCheck);
        signInCheck = null;
        signInPolling = false;
    }

    private static void checkSignIn(MainActivity activity) {
        if (signInCheck == null || !signingIn || activity.isFinishing() || activity.isDestroyed())
            return;
        if (signInPolling) {
            handler.postDelayed(signInCheck, 1000);
            return;
        }
        signInPolling = true;
        new Thread(() -> {
            boolean signed = credentialsPresent(activity);
            handler.post(() -> {
                signInPolling = false;
                if (signInCheck == null || !signingIn || activity.isFinishing() || activity.isDestroyed())
                    return;
                if (signed && activity.hasWindowFocus()) {
                    // Let Studio finish persisting the credential before its temporary window closes.
                    handler.postDelayed(() -> {
                        if (signInCheck == null || !signingIn || activity.isFinishing())
                            return;
                        if (activity.hasWindowFocus())
                            leaveSignIn(activity);
                        else
                            handler.postDelayed(signInCheck, 2000);
                    }, 1500);
                } else {
                    handler.postDelayed(signInCheck, 2000);
                }
            });
        }, "sign-in check").start();
    }

    static boolean credentialsPresent(Context ctx) {
        try {
            File reg = new File(Runtime.rootfs(ctx), "root/prefix/user.reg");
            String text = new String(Files.readAllBytes(reg.toPath()));
            return text.contains("RobloxStudioAuth.ROBLOSECURITY") && text.contains("\"Password\"=hex:");
        } catch (IOException | RuntimeException e) {
            return false;
        }
    }

    /** Desktop mode chosen before the display exists (the place picker starts Studio directly). */
    static void useDesktopMode(Context ctx) {
        enabled = false;
        uiReady = false;
        playReady = false;
        opening = null;
        openingSince = 0;
        // The viewer may not have been attached yet, so write the mode Studio will start with now.
        lastMode = "";
        recordMode(ctx, "desktop");
    }

    /** Write the mode Studio reads at startup; only on change, so a write does not re-lay out the view. */
    private static void recordMode(Context ctx, String mode) {
        if (mode.equals(lastMode))
            return;
        try {
            File tmp = XServerService.tmpDir(ctx);
            File part = new File(tmp, "studio-droid-mode.part");
            Files.write(part.toPath(), mode.getBytes());
            if (!part.renameTo(new File(tmp, "studio-droid-mode")))
                throw new IOException("cannot replace display mode");
            lastMode = mode;
        } catch (IOException e) {
            Log.e(TAG, "cannot record the display mode", e);
        }
    }

    /**
     * Desktop mode remembers portrait or landscape; mobile mode follows the phone. Termux:X11 applies its
     * orientation and resolution settings as soon as they change.
     */
    private static void applyMode(MainActivity activity) {
        // The extra-keys bar sits below the picture instead of over it, so the picture is what can be seen.
        // Only changed values are written: a write re-lays the view out, which calls this again.
        SharedPreferences prefs = android.preference.PreferenceManager.getDefaultSharedPreferences(activity);
        String orientation = signingIn ? "landscape" : enabled ? "auto" : desktopOrientation(activity);
        if (!orientation.equals(prefs.getString("forceOrientation", "")) || !prefs.getBoolean("adjustHeightForEK", false))
            prefs.edit().putString("forceOrientation", orientation).putBoolean("adjustHeightForEK", true).apply();
        // The size the 3D view must have: the view minus the bars over it (the extra-keys bar).
        android.graphics.Rect area = activity.getLorieView().getAvailableRect();
        if (enabled && (area.width() < 1 || area.height() < 1))
            return;
        // Low-memory phones use a smaller internal X11 framebuffer and the renderer stretches it to
        // the same full-size Android view. Touch coordinates still use the destination rectangle.
        String mode = enabled ? "mobile " + Runtime.mobilePixels(activity, area.width()) + " "
                + Runtime.mobilePixels(activity, area.height()) + " " + area.width() + " " + area.height() : "desktop";
        recordMode(activity, mode);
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
        boolean dialog = false, home = false, stopped = false;
        for (String line : text.split("\n")) {
            String[] f = line.trim().split("\\s+");
            try {
                if (f[0].equals("screen") && f.length == 3)
                    screen = Integer.parseInt(f[1]) + "x" + Integer.parseInt(f[2]);
                else if (f[0].equals("page") && f.length == 2)
                    home = f[1].equals("home");
                else if (f[0].equals("crop") && f.length == 3 && f[2].equals("dialog"))
                    dialog = true;
                else if (f[0].equals("ui") && f.length == 2)
                    uiReady = f[1].equals("1");
                else if (f[0].equals("play") && f.length == 2)
                    playReady = f[1].equals("1");
                else if (f[0].equals("testing") && f.length == 2)
                    playStarting = f[1].equals("1");
                else if (f.length == 2 && f[0].equals("studio") && f[1].equals("stopped"))
                    stopped = true;
                else if (f[0].equals("crop") && f.length == 5)
                    crop = new int[] {Integer.parseInt(f[1]), Integer.parseInt(f[2]), Integer.parseInt(f[3]), Integer.parseInt(f[4])};
            } catch (NumberFormatException ignored) {
            }
        }
        if (screen != null)
            setResolution(activity, screen);
        // When Play starts, Studio opens the game in a desktop tab. Crop to the play surface and
        // switch back to mobile so the game fills the phone instead of sitting in the desktop frame.
        if (playReady && crop != null && !enabled) {
            enabled = true;
            FrameLayout content = activity.findViewById(android.R.id.content);
            if (content != null && content.getChildCount() > 0)
                attach(activity, (FrameLayout) content.getChildAt(0));
        }
        LorieView view = activity.getLorieView();
        // The 3D view fills the space between the bars at its own proportions: its edges are trimmed to the
        // space's shape instead of being stretched or letterboxed.
        if (crop != null)
            lastViewportCrop = crop.clone();
        else if (!home && !dialog && !stopped && uiReady && opening == null)
            // A resize (Tools, a tab, selecting an instance) briefly reports "crop off" while Studio
            // catches up. Keep the last view cropped: re-showing the loading cover for a frame is far
            // worse than showing the previous frame's crop until the new one arrives.
            crop = lastViewportCrop;
        if (crop != null) {
            Rect area = view.getAvailableRect();
            int[] src = fillCrop(crop, area.width(), area.height());
            view.setCrop(src[0], src[1], src[2], src[3], area);
        } else {
            view.setCrop(0, 0, 0, 0, new Rect());
        }
        if (enabled && !signingIn) {
            // Both editor camera controls and play need independent finger IDs.
            boolean direct = uiReady || playReady;
            if (direct != touchDirect) {
                touchDirect = direct;
                activity.setTouchMode(direct ? "3" : "2");
            }
            if (opening != null)
                placeName = opening;
            // The bars follow the editor/play state (play swaps undo/redo for Client/Server and Stop).
            updateChrome(activity);
        }
        // Studio's own UI only for a dialog someone has to answer; otherwise the cover until a place's view
        // is up. Studio's start page is never shown: while a place is opening it is covered too, otherwise
        // (a place was closed, opening failed) the place picker takes its place.
        if (opening != null && openingSince == 0)
            openingSince = System.currentTimeMillis();
        boolean loading = opening != null && System.currentTimeMillis() - openingSince < OPENING_TIMEOUT;
        // The mobile surface is ready only after fill.py has produced the viewport crop, Studio is
        // on a place rather than its start page, and the touch plugin has drawn its controls. Keeping this
        // gate independent of the opening name prevents desktop Studio frames flashing during startup.
        boolean viewportReady = (crop != null && !home && uiReady) || playReady;
        atHome = home;
        if (stopped && !PlacesActivity.active) {
            signingIn = false;
            stopSignInWatch();
            //noinspection ResultOfMethodCallIgnored
            new File(XServerService.tmpDir(activity), SIGNIN).delete();
            opening = null;
            openingSince = 0;
            activity.startActivity(new Intent(activity, PlacesActivity.class));
            return;
        }
        if (signingIn) {
            // Studio's own sign-in page is the content: show the display, not the mobile loading cover.
            showCover(activity, false);
            Log.i(TAG, "sign-in: crop " + (crop != null) + " home " + home + " ui " + uiReady);
            return;
        }
        showCover(activity, ((!viewportReady || (playStarting && !playReady)) && !dialog));
        Log.i(TAG, "mobile: crop " + (crop != null) + " dialog " + dialog + " home " + home + " opening " + opening
                + " ui " + uiReady);
        if (!home)
            homeSince = 0;
        else if (homeSince == 0)
            homeSince = System.currentTimeMillis();
        if (home && !dialog && !loading && activity.hasWindowFocus() && !PlacesActivity.active) {
            // Only once Studio has stayed on its start page (it passes through it while a place opens).
            handler.postDelayed(() -> {
                if (atHome && homeSince != 0 && System.currentTimeMillis() - homeSince >= 5000 && activity.hasWindowFocus()
                        && (opening == null || System.currentTimeMillis() - openingSince >= OPENING_TIMEOUT)
                        && !PlacesActivity.active) {
                    opening = null;
                    openingSince = 0;
                    activity.startActivity(new Intent(activity, PlacesActivity.class));
                }
            }, 5200);
        }
    }

    /**
     * The part of the 3D view (x, y, w, h) with the area's proportions, centred: the view is trimmed at its
     * edges to the space between the bars, so drawing it into that space is not stretched.
     */
    private static int[] fillCrop(int[] crop, int areaW, int areaH) {
        int x = crop[0], y = crop[1], w = crop[2], h = crop[3];
        if (w < 1 || h < 1 || areaW < 1 || areaH < 1)
            return crop;
        float aspect = areaW / (float) areaH;
        if (w / (float) h > aspect) {
            int nw = Math.round(h * aspect);
            x += (w - nw) / 2;
            w = nw;
        } else {
            int nh = Math.round(w / aspect);
            y += (h - nh) / 2;
            h = nh;
        }
        return new int[] {x, y, w, h};
    }

    /** A command for the touch plugin or for fill.py (play/pause, stop, Client/Server), read from the tmp folder. */
    private static void sendCommand(MainActivity activity, String command) {
        try {
            File tmp = XServerService.tmpDir(activity);
            File part = new File(tmp, COMMAND_FILE + ".part");
            Files.write(part.toPath(), (command + "\n").getBytes());
            if (!part.renameTo(new File(tmp, COMMAND_FILE)))
                throw new IOException("cannot replace the command");
        } catch (IOException e) {
            Log.e(TAG, "cannot send " + command, e);
        }
    }

    /** A separate, coalesced input channel: a pinch must not overwrite Play/tool commands. */
    private static void sendCameraZoom(MainActivity activity, float delta) {
        if (!Float.isFinite(delta) || !MainActivity.cameraPinchMode.getAsBoolean()) return;
        synchronized (cameraInputLock) {
            pendingCameraZoom += delta;
            if (sendingCameraZoom) return;
            sendingCameraZoom = true;
        }
        cameraInput.execute(() -> {
            while (true) {
                double amount;
                synchronized (cameraInputLock) {
                    amount = pendingCameraZoom;
                    pendingCameraZoom = 0;
                    if (amount == 0) {
                        sendingCameraZoom = false;
                        return;
                    }
                }
                HttpURLConnection conn = null;
                try {
                    byte[] body = Double.toString(amount).getBytes(java.nio.charset.StandardCharsets.UTF_8);
                    conn = (HttpURLConnection) new URL("http://127.0.0.1:8791/camera/zoom").openConnection();
                    conn.setConnectTimeout(300);
                    conn.setReadTimeout(300);
                    conn.setRequestMethod("POST");
                    conn.setDoOutput(true);
                    conn.setFixedLengthStreamingMode(body.length);
                    try (OutputStream out = conn.getOutputStream()) { out.write(body); }
                    if (conn.getResponseCode() != 204) throw new IOException("zoom rejected");
                } catch (IOException e) {
                    Log.w(TAG, "camera zoom unavailable", e);
                } finally {
                    if (conn != null) conn.disconnect();
                }
            }
        });
    }

    private static int dp(Context ctx, float v) {
        return Math.round(v * ctx.getResources().getDisplayMetrics().density);
    }

    /** The window's content frame, which holds the picture and the bars around it. */
    private static FrameLayout chromeRoot(MainActivity activity) {
        FrameLayout content = activity.findViewById(android.R.id.content);
        return content.getChildCount() > 0 ? (FrameLayout) content.getChildAt(0) : null;
    }

    /** Puts the native bars around the picture (fitted into the space between them). */
    private static void updateChrome(MainActivity activity) {
        FrameLayout frame = chromeRoot(activity);
        if (frame == null)
            return;
        if (chromeTop == null || chromeTop.getParent() != frame) {
            removeChrome();
            chromeTop = buildTop(activity);
            chromeBottom = buildBottom(activity);
            frame.addView(chromeTop, new FrameLayout.LayoutParams(-1, dp(activity, TOP_DP), Gravity.TOP));
            frame.addView(chromeBottom, new FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM));
        }
        refreshChrome(activity);
        // The picture ends above the bottom stack: the tabs always, the tools above them on the View tab.
        boolean edit = !playReady && !playStarting;
        chromeBottom.setVisibility(edit ? View.VISIBLE : View.GONE);
        int bottom = !edit ? 0 : dp(activity, TABS_DP)
                + (toolsShown && "view".equals(chromeTab) ? dp(activity, TOOLS_DP) : 0);
        setLorieMargins(activity, dp(activity, TOP_DP), bottom);
    }

    private static void removeChrome() {
        for (View v : new View[] {chromeTop, chromeBottom}) {
            if (v != null && v.getParent() instanceof ViewGroup)
                ((ViewGroup) v.getParent()).removeView(v);
        }
        chromeTop = chromeBottom = null;
    }

    /** The picture starts below the top bar and ends above the bottom stack: its frame's padding. */
    private static void setLorieMargins(MainActivity activity, int top, int bottom) {
        View lorie = activity.getLorieView();
        if (!(lorie.getParent() instanceof FrameLayout))
            return;
        FrameLayout frame = (FrameLayout) lorie.getParent();
        if (frame.getPaddingTop() != top || frame.getPaddingBottom() != bottom) {
            if (lastViewportCrop != null && opening == null)
                layoutSettlingUntil = android.os.SystemClock.uptimeMillis() + 10_000;
            frame.setPadding(0, top, 0, bottom);
        }
    }

    private static View buildTop(MainActivity activity) {
        LinearLayout bar = new LinearLayout(activity);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setBackgroundColor(NAV);
        bar.setPadding(dp(activity, 10), 0, dp(activity, 6), 0);

        TextView file = coverText(activity, "File", 13, TEXT2, true);
        file.setLayoutParams(new LinearLayout.LayoutParams(dp(activity, 40), dp(activity, 40)));
        file.setBackground(new RippleDrawable(ColorStateList.valueOf(0x33ffffff), null, null));
        file.setOnClickListener(v -> sendCommand(activity, "file"));
        bar.addView(file);

        LinearLayout place = new LinearLayout(activity);
        place.setOrientation(LinearLayout.HORIZONTAL);
        place.setGravity(Gravity.CENTER_VERTICAL);
        place.setOnClickListener(v -> activity.startActivity(new Intent(activity, PlacesActivity.class)));
        View led = new View(activity);
        led.setBackground(round(PLAY_GREEN, dp(activity, 4), 0, 0));
        place.addView(led, new LinearLayout.LayoutParams(dp(activity, 8), dp(activity, 8)));
        chromeTitle = coverText(activity, "Roblox Studio", 15, TEXT, true);
        chromeTitle.setSingleLine(true);
        chromeTitle.setEllipsize(android.text.TextUtils.TruncateAt.END);
        chromeTitle.setGravity(Gravity.CENTER_VERTICAL);
        chromeTitle.setPadding(dp(activity, 8), 0, 0, 0);
        place.addView(chromeTitle, new LinearLayout.LayoutParams(-2, -2));
        bar.addView(place, new LinearLayout.LayoutParams(0, -1, 1));

        chromeUndo = studioButton(activity, "undo", "Undo", v -> sendCommand(activity, "undo"));
        chromeRedo = studioButton(activity, "redo", "Redo", v -> sendCommand(activity, "redo"));
        chromePlay = studioButton(activity, "play", "Play", v -> onPlay(activity));
        chromeStop = studioButton(activity, "stop", "Stop", v -> {
            chromePaused = false;
            sendCommand(activity, "stop");
            refreshChrome(activity);
        });
        bar.addView(chromeUndo);
        bar.addView(chromeRedo);
        bar.addView(chromePlay);
        bar.addView(chromeStop);

        LinearLayout segment = new LinearLayout(activity);
        segment.setOrientation(LinearLayout.HORIZONTAL);
        segment.setPadding(dp(activity, 2), dp(activity, 2), dp(activity, 2), dp(activity, 2));
        segment.setBackground(round(RAISE, dp(activity, 8), 0, 0));
        chromeClientTab = segmentTab(activity, "Client", true);
        chromeServerTab = segmentTab(activity, "Server", false);
        segment.addView(chromeClientTab);
        segment.addView(chromeServerTab);
        chromeSegment = segment;
        LinearLayout.LayoutParams sp = new LinearLayout.LayoutParams(-2, dp(activity, 32));
        sp.setMargins(dp(activity, 4), 0, dp(activity, 2), 0);
        bar.addView(segment, sp);

        chromeToggle = coverText(activity, "Tools", 12, TEXT2, true);
        chromeToggle.setLayoutParams(new LinearLayout.LayoutParams(-2, dp(activity, 32)));
        chromeToggle.setPadding(dp(activity, 10), 0, dp(activity, 10), 0);
        chromeToggle.setClickable(true);
        chromeToggle.setOnClickListener(v -> {
            toolsShown = !toolsShown;
            // With the tools away the viewport is a camera: a held tool would keep eating its taps.
            if (!toolsShown && chromeTool != null) {
                chromeTool = null;
                sendCommand(activity, "tool:none");
            }
            updateChrome(activity);
        });
        bar.addView(chromeToggle);

        bar.addView(chromeButton(activity, "\u25be", v -> showMore(activity, v)));
        return bar;
    }

    private static TextView segmentTab(MainActivity activity, String text, boolean client) {
        TextView t = coverText(activity, text, 12, TEXT2, true);
        t.setPadding(dp(activity, 10), 0, dp(activity, 10), 0);
        t.setLayoutParams(new LinearLayout.LayoutParams(-2, -1));
        t.setClickable(true);
        t.setOnClickListener(v -> {
            chromeClient = client;
            sendCommand(activity, client ? "client" : "server");
            refreshChrome(activity);
        });
        return t;
    }

    /** Borderless glyph button with a ripple. */
    private static View chromeButton(MainActivity activity, String glyph, View.OnClickListener onClick) {
        TextView b = coverText(activity, glyph, 20, TEXT2, false);
        b.setLayoutParams(new LinearLayout.LayoutParams(dp(activity, 36), dp(activity, 40)));
        b.setBackground(new RippleDrawable(ColorStateList.valueOf(0x33ffffff), null, null));
        b.setClickable(true);
        b.setOnClickListener(onClick);
        return b;
    }

    private static void onPlay(MainActivity activity) {
        if (playReady) {
            // F5 in Studio toggles pause and resume.
            sendCommand(activity, "pause");
            chromePaused = !chromePaused;
        } else if (!playStarting) {
            playStarting = true;
            // Size the simulated phone for Play's area (no bottom bars), not the smaller
            // edit area from the plugin's last one-second mode poll.
            FrameLayout frame = chromeRoot(activity);
            if (frame != null && frame.getWidth() > 0 && frame.getHeight() > dp(activity, TOP_DP))
                sendCommand(activity, "play:" + Runtime.mobilePixels(activity, frame.getWidth())
                        + ":" + Runtime.mobilePixels(activity, frame.getHeight() - dp(activity, TOP_DP)));
            else
                sendCommand(activity, "play");
        }
        updateChrome(activity);
    }

    private static void showMore(MainActivity activity, View anchor) {
        PopupMenu menu = new PopupMenu(activity, anchor);
        menu.getMenu().add(0, 1, 0, "Places");
        menu.getMenu().add(0, 2, 1, "Desktop");
        menu.setOnMenuItemClickListener(item -> {
            if (item.getItemId() == 1) {
                activity.startActivity(new Intent(activity, PlacesActivity.class));
            } else {
                enabled = false;
                uiReady = false;
                playReady = false;
                FrameLayout content = activity.findViewById(android.R.id.content);
                attach(activity, (FrameLayout) content.getChildAt(0));
            }
            return true;
        });
        menu.show();
    }

    /** The bottom stack: the four tools (View tab only) above the plugin's four tabs, in the same style. */
    private static View buildBottom(MainActivity activity) {
        LinearLayout stack = new LinearLayout(activity);
        stack.setOrientation(LinearLayout.VERTICAL);
        stack.setBackgroundColor(NAV);

        LinearLayout tools = new LinearLayout(activity);
        tools.setOrientation(LinearLayout.HORIZONTAL);
        for (int i = 0; i < TOOLS.length; i++) {
            final String tool = TOOLS[i];
            View cell = barCell(activity, tool, TOOL_LABELS[i], v -> {
                // Tools are a mode: tapping the active one again returns to camera navigation.
                chromeTool = tool.equals(chromeTool) ? null : tool;
                sendCommand(activity, "tool:" + (chromeTool == null ? "none" : chromeTool));
                refreshChrome(activity);
            });
            chromeTools[i] = cell;
            tools.addView(cell, new LinearLayout.LayoutParams(0, -1, 1));
        }
        chromeToolsRow = tools;
        stack.addView(tools, new LinearLayout.LayoutParams(-1, dp(activity, TOOLS_DP)));

        LinearLayout tabs = new LinearLayout(activity);
        tabs.setOrientation(LinearLayout.HORIZONTAL);
        for (int i = 0; i < TABS.length; i++) {
            final String tab = TABS[i];
            View cell = barCell(activity, tab, TAB_LABELS[i], v -> {
                chromeTab = tab;
                sendCommand(activity, "tab:" + tab);
                updateChrome(activity);
            });
            chromeTabCells[i] = cell;
            tabs.addView(cell, new LinearLayout.LayoutParams(0, -1, 1));
        }
        stack.addView(tabs, new LinearLayout.LayoutParams(-1, dp(activity, TABS_DP)));
        return stack;
    }

    /** Reproduce the original plugin tabs: a rounded icon pill, with a separate bold label below.
     * The tool row adopts that treatment, not the old full-cell blue tool highlight. */
    private static View barCell(MainActivity activity, String icon, String label, View.OnClickListener onClick) {
        LinearLayout cell = new LinearLayout(activity);
        cell.setOrientation(LinearLayout.VERTICAL);
        cell.setGravity(Gravity.CENTER);
        cell.setClickable(true);
        cell.setContentDescription(label);
        FrameLayout pill = new FrameLayout(activity);
        ImageView image = new ImageView(activity);
        image.setImageBitmap(studioIcon(activity, icon));
        image.setScaleType(ImageView.ScaleType.FIT_CENTER);
        pill.addView(image, new FrameLayout.LayoutParams(dp(activity, 21), dp(activity, 21), Gravity.CENTER));
        cell.addView(pill, new LinearLayout.LayoutParams(dp(activity, 52), dp(activity, 30)));
        TextView text = coverText(activity, label, 12.5f, DIM, true);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, dp(activity, 18));
        lp.topMargin = dp(activity, 3);
        cell.addView(text, lp);
        cell.setOnClickListener(onClick);
        return cell;
    }

    /** Use the icons from the installed Studio content, just as rbxasset:// does in the plugin. */
    private static Bitmap studioIcon(Context ctx, String name) {
        if (studioIcons.containsKey(name))
            return studioIcons.get(name);
        String path;
        switch (name) {
            case "select": case "move": case "scale":
                path = "DraggerTools/Dark/Standard/" + Character.toUpperCase(name.charAt(0)) + name.substring(1); break;
            case "rotate": path = "InsertableObjects/Dark/Standard/Rotate"; break;
            case "view": path = "InsertableObjects/Dark/Standard/Part"; break;
            case "undo": case "redo":
                path = "Clipboard/Dark/Standard/" + Character.toUpperCase(name.charAt(0)) + name.substring(1); break;
            case "play": path = "Ribbon/Dark/Standard/RibbonPlaySmall"; break;
            case "pause": path = "Ribbon/Dark/Standard/RibbonPauseSmall"; break;
            case "stop": path = "Ribbon/Dark/Standard/RibbonStopActiveSmall"; break;
            default:
                path = "WidgetIcons/Dark/Standard/" + Character.toUpperCase(name.charAt(0)) + name.substring(1);
        }
        File versions = new File(Runtime.rootfs(ctx),
                "root/prefix/drive_c/users/user/AppData/Local/Roblox/Versions");
        File[] dirs = versions.listFiles(f -> f.isDirectory() && f.getName().startsWith("version-"));
        Bitmap icon = null;
        if (dirs != null) {
            java.util.Arrays.sort(dirs, (a, b) -> Long.compare(b.lastModified(), a.lastModified()));
            for (File dir : dirs) {
                File file = new File(dir, "content/studio_svg_textures/Shared/" + path + "@2x.png");
                icon = BitmapFactory.decodeFile(file.getPath());
                if (icon != null) break;
            }
        }
        if (icon == null) Log.w(TAG, "Studio icon unavailable: " + name);
        studioIcons.put(name, icon);
        return icon;
    }

    private static ImageView studioButton(MainActivity activity, String icon, String label,
                                          View.OnClickListener onClick) {
        ImageView button = new ImageView(activity);
        button.setImageBitmap(studioIcon(activity, icon));
        button.setScaleType(ImageView.ScaleType.FIT_CENTER);
        button.setPadding(dp(activity, 8), dp(activity, 10), dp(activity, 8), dp(activity, 10));
        button.setLayoutParams(new LinearLayout.LayoutParams(dp(activity, 36), dp(activity, 40)));
        button.setContentDescription(label);
        button.setBackground(new RippleDrawable(ColorStateList.valueOf(0x33ffffff), null, null));
        button.setOnClickListener(onClick);
        return button;
    }

    /** Shows what the bars can do now: play controls in a test, undo/redo and the tools in the editor. */
    private static void refreshChrome(MainActivity activity) {
        if (chromeTitle == null)
            return;
        chromeTitle.setText(placeName != null ? placeName : "Roblox Studio");
        boolean test = playReady || playStarting;
        // A test hides the editor's tools; coming back must restore the editor as it was, not leave the
        // tools hidden until the Tools button is tapped again.
        if (chromeTesting && !test)
            toolsShown = true;
        chromeTesting = test;
        chromeSegment.setVisibility(test ? View.VISIBLE : View.GONE);
        chromeStop.setVisibility(test ? View.VISIBLE : View.GONE);
        chromeUndo.setVisibility(test ? View.GONE : View.VISIBLE);
        chromeRedo.setVisibility(test ? View.GONE : View.VISIBLE);
        chromePlay.setImageBitmap(studioIcon(activity, test && !chromePaused ? "pause" : "play"));
        chromePlay.setContentDescription(test && !chromePaused ? "Pause" : test ? "Resume" : "Play");
        if (!test)
            chromePaused = false;
        tab(chromeClientTab, chromeClient);
        tab(chromeServerTab, !chromeClient);
        chromeToggle.setTextColor(toolsShown ? TEXT : TEXT2);
        chromeToggle.setBackground(toolsShown ? round(RAISE, dp(activity, 8), 0, 0) : null);
        boolean view = !test && "view".equals(chromeTab);
        chromeToolsRow.setVisibility(view && toolsShown ? View.VISIBLE : View.GONE);
        for (int i = 0; i < TOOLS.length; i++)
            cellStyle((LinearLayout) chromeTools[i], view && TOOLS[i].equals(chromeTool), activity);
        for (int i = 0; i < TABS.length; i++)
            cellStyle((LinearLayout) chromeTabCells[i], !test && TABS[i].equals(chromeTab), activity);
    }

    private static void cellStyle(LinearLayout cell, boolean on, MainActivity activity) {
        FrameLayout pill = (FrameLayout) cell.getChildAt(0);
        ((ImageView) pill.getChildAt(0)).setColorFilter(on ? TEXT : DIM);
        ((TextView) cell.getChildAt(1)).setTextColor(on ? TEXT : DIM);
        pill.setBackground(on ? round(RAISE, dp(activity, 15), 0, 0) : null);
    }

    private static void tab(TextView t, boolean on) {
        t.setTextColor(on ? TEXT : TEXT2);
        t.setBackground(on ? round(ACCENT, dp(t.getContext(), 6), 0, 0) : null);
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
        if (signingIn) {
            pill.addView(button(activity, "Cancel", v -> leaveSignIn(activity)));
        } else if (enabled) {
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

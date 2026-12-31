package player.studiodroid.input;

import player.studiodroid.overlay.MobileOverlay;
import player.studiodroid.overlay.PluginMenus;
import player.studiodroid.overlay.TouchVisuals;

import android.graphics.Rect;
import android.graphics.RectF;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.Choreographer;
import android.view.MotionEvent;
import com.termux.x11.LorieView;
import com.termux.x11.MainActivity;
import com.termux.x11.input.InputStub;
import com.termux.x11.input.StudioControls;
import com.termux.x11.input.TouchContactState;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import java.io.OutputStream;
import java.lang.ref.WeakReference;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Routes the existing controls without adding any views. Adapted from WebStudio's input channels. */
public final class StudioInput implements MainActivity.TouchControlsHook, StudioControls.Sink {
    private final StudioControls controls = new StudioControls(this);
    private final NativeTouchClient nativeTouch = new NativeTouchClient();
    private static final int PLAY_NONE = 0, PLAY_NATIVE = 1, PLAY_LEGACY = 2;
    private int playRoute, nativeHeld;
    private final float[] nativePoints = new float[64];
    private String nativeToken = "";
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final ExecutorService states = Executors.newSingleThreadExecutor();
    private final ExecutorService camera = Executors.newSingleThreadExecutor();
    private final ArrayDeque<String> stateQueue = new ArrayDeque<>();
    private boolean cameraQueued;
    private WeakReference<MainActivity> owner = new WeakReference<>(null);
    /** The last edit-mode release (time, place) and the offset of the current press (see the raw sink). */
    private long rawUpAt;
    private int rawUpX, rawUpY, rawNudge;
    private final TouchContactState raw = new TouchContactState((a, id, x, y) -> {
        MainActivity activity = owner.get();
        if (activity == null || activity.isDestroyed()) return;
        LorieView view = activity.getLorieView();
        if (StudioInput.this.play) { view.sendTouchEvent(a, id, x, y); return; }
        // Edit: the one raw contact (a panel tap, a tool drag) is the left mouse button. As an X touch,
        // the X server's pointer emulation and Wine's own touch handling each made a click, so every
        // tap reached Studio twice (a toggle undid itself, any tap counted as a double-click).
        // A second press right after a release on the same spot reached Studio as a double-click, whose
        // press Roblox's input never reports (only its release): the touch plugin's double tap lost its second
        // tap. Moved a few pixels it is an ordinary press (the plugin tells double taps apart itself).
        long now = android.os.SystemClock.uptimeMillis();
        if (a == TouchContactState.BEGIN)
            rawNudge = now - rawUpAt < 600 && Math.hypot(x - rawUpX, y - rawUpY) < 8 ? 8 : 0;
        int px = x + rawNudge;
        view.sendMouseEvent(px, y, InputStub.BUTTON_UNDEFINED, false, false);
        if (a == TouchContactState.BEGIN) view.sendMouseEvent(px, y, InputStub.BUTTON_LEFT, true, false);
        else if (a == TouchContactState.END) {
            view.sendMouseEvent(px, y, InputStub.BUTTON_LEFT, false, false);
            rawUpAt = now;
            rawUpX = x;
            rawUpY = y;
            // A text field tapped (the Assistant's chat box, a Luau TextBox in a panel): Android's keyboard.
            TextFieldKeyboard.checkAfterTap(activity, 150);
        }
    });
    private boolean enabled, play, sendingStates;
    private volatile boolean sendingCamera;
    /** Whether the latest touch began inside docked Output (lets Output lift above the IME for Filter...). */
    private static volatile boolean lastTapOutput;
    private static volatile boolean lastTapLeftPane;
    private static final java.util.concurrent.atomic.AtomicInteger post204 = new java.util.concurrent.atomic.AtomicInteger();
    private static final java.util.concurrent.atomic.AtomicInteger post409 = new java.util.concurrent.atomic.AtomicInteger();
    private static final java.util.concurrent.atomic.AtomicInteger postErr = new java.util.concurrent.atomic.AtomicInteger();
    /** Only routing flags, never the session identifier, native token or input contents. */
    public String playDiagnostics() {
        return " inputEnabled=" + enabled + " inputPlay=" + play + " nativeReady=" + !nativeToken.isEmpty()
                + " route=" + (playRoute == PLAY_NATIVE ? "native" : playRoute == PLAY_LEGACY ? "legacy" : "idle")
                + " held=" + nativeHeld + " stick=" + stickActive + " keys=" + keys.size()
                + " posts=" + post204.get() + "/" + post409.get() + "/" + postErr.get()
                + " inputCrop=" + java.util.Arrays.toString(crop);
    }

    public static boolean lastTapWasOutput() { return lastTapOutput; }
    /** Null until the view has been told which touch→mouse mode it should use. */
    private Boolean touchEmulation;
    /** Play routing: stick goes to keys; jump and camera share the one real touch contact. */
    private StudioControls.Rect stickRect, jumpRect;
    private boolean dynamicStick, stickActive;
    private int unit = 1, lookId = -1, moveId = -1, jumpId = -1;
    private float moveStartX, moveStartY, stickX, stickY, moveX, moveY;
    /** Keeps the jump contact on the button's centre; an edge tap would fall into the stick's area. */
    private float jumpOffX, jumpOffY, jumpTouchX, jumpTouchY;
    /** Movement keys held through the X server, so they do not depend on the MCP key channel. */
    private final java.util.Set<Integer> keys = new java.util.HashSet<>();
    private String profile = "", session = "", lastState, clientProfile;
    private float width = 1, height = 1;
    private int[] crop;
    /** The thumbstick and jump button the app draws in Play (the game's own are hidden). */
    private TouchVisuals visuals;
    private LorieView visualsView;   // the X view the drawn controls are laid over
    private double lookX, lookY, zoom;
    private final Runnable heartbeat = new Runnable() {
        @Override public void run() {
            MainActivity activity = owner.get();
            if (!controls.active() || activity == null || !activity.hasWindowFocus()) {
                cancel();
                return;
            }
            if (lastState != null) queueState(lastState);
            handler.postDelayed(this, 200);
        }
    };

    private boolean client = true;

    /** The Server view with Select, Move, Scale or Rotate on (its layout's "tool"): a finger starting on a grip (a
     *  handle or the selection) is dragged by the plugin ("hdrag"), not as Studio's mouse. Studio reads the mouse there
     *  through the device simulator's scale while the view itself is drawn unscaled, so its own dragger took the handle
     *  away from the finger (and a press on a handle deselected). */
    private volatile boolean serverDrag;
    private static final java.util.Set<String> SERVER_DRAG_TOOLS =
            new java.util.HashSet<>(java.util.Arrays.asList("select", "move", "scale", "rotate"));
    /** Moves go out at most every HDRAG_MS; the last one held back follows when the finger stops. */
    private static final long HDRAG_MS = 33;
    private StudioControls.Rect[] gripRects = new StudioControls.Rect[0];
    private int hdragId = -1;
    private float hdragX0, hdragY0, hdragX, hdragY;
    private long hdragSentAt;
    private boolean hdragPending;
    private final Runnable hdragTrail = this::sendHeldDrag;

    /** {@code client}: a play test's Client view is on screen (the Server view has no jump button). */
    /** A script is open in Studio's editor (on screen instead of the 3D view): touches edit text. */
    private boolean script;
    /** A tap in the script editor brings up the keyboard; a plugin panel asks for it only for its text fields. */
    public boolean keyboardOnTap = true;
    /** A plugin's panel floating over the 3D view (X screen rectangle, its title bar the top BAR pixels), or null.
     *  Touches that start on it are the panel's (taps click, drags scroll, a drag on its title bar moves it, as a
     *  mouse drag); the others are the 3D view's as usual (with the whole screen taken as panel, a drag beside it
     *  scrolled the camera and a pinch resized text). */
    private volatile int[] pluginArea;
    private volatile int pluginBar;
    private boolean pluginGesture, pluginDrag;
    private float pluginDragX, pluginDragY;
    /** The 3D view drawn again while a panel is dragged over it: with no compositor, where the panel had been
     *  stayed black, a trail behind it. One request at a time, at most every 60 ms. */
    private final java.util.concurrent.atomic.AtomicBoolean redrawing = new java.util.concurrent.atomic.AtomicBoolean();
    private long redrawAt;

    private void redrawStudio(boolean last) {
        long now = android.os.SystemClock.uptimeMillis();
        if (!last && now - redrawAt < 60) return;
        if (!redrawing.compareAndSet(false, true)) {
            if (last) handler.postDelayed(() -> redrawStudio(true), 120);
            return;
        }
        redrawAt = now;
        new Thread(() -> {
            try { postRedraw(); } finally { redrawing.set(false); }
            // Once more when the window has settled where it was dropped.
            if (last) handler.postDelayed(() -> new Thread(StudioInput::postRedraw, "redraw").start(), 250);
        }, "redraw").start();
    }

    /** fill.py's /redraw: the touch plugin draws the 3D view again (it nudges the camera). */
    private static void postRedraw() {
        java.net.HttpURLConnection c = null;
        try {
            c = (java.net.HttpURLConnection) new java.net.URL("http://127.0.0.1:8791/redraw").openConnection();
            c.setRequestMethod("POST");
            c.setConnectTimeout(500);
            c.setReadTimeout(1000);
            c.setDoOutput(true);
            c.getOutputStream().close();
            c.getResponseCode();
        } catch (java.io.IOException ignored) {
        } finally {
            if (c != null) c.disconnect();
        }
    }

    public void setPluginPanel(int[] area, int bar) {
        pluginArea = area;
        pluginBar = bar;
        if (visuals != null) visuals.setRestHidden(area != null);
    }

    private boolean onPlugin(float[] p) {
        int[] a = pluginArea;
        return a != null && p[0] >= a[0] && p[0] < a[0] + a[2] && p[1] >= a[1] && p[1] < a[1] + a[3];
    }

    /** The last layout was the whole screen as one panel (a panel tab), not the controls. */
    private boolean panelLayout;
    /** Whether the current layout is specifically a panel tab (not the script editor surface). */
    private boolean panelTabMode;

    private boolean editorSurface() {
        return keyboardOnTap && !panelTabMode && !pluginGesture && !paneGesture;
    }

    public void configure(MainActivity activity, String text, int[] nextCrop, boolean allowed, boolean play, boolean client,
                   boolean tool, boolean boxSelect, boolean panelTab, boolean scriptOpen) {
        if (script != scriptOpen) { cancel(); script = scriptOpen; scriptGesture = NONE; }
        owner = new WeakReference<>(activity);
        try {
            JSONObject data = new JSONObject(text);
            boolean serverLayout = data.optBoolean("server");
            // The Server view publishes its own layout ("server": true) over HTTP (works offline too, with real
            // Server menus and 3D handle grips). Keep clientProfile only as a fallback when no Server layout is up,
            // and never apply a stale Server profile while switching back to Client.
            if (!play) {
                clientProfile = null;
            } else if (client) {
                if (serverLayout) {
                    if (clientProfile != null) {
                        text = clientProfile;
                        data = new JSONObject(text);
                        serverLayout = false;
                    } else if (!panelTab) {
                        cancel(); nativeTouch.configure(false, ""); nativeToken = ""; panelTabMode = false;
                        enabled = false; showVisuals(activity, false); emulatePointer(activity, true); return;
                    }
                } else if (data.optBoolean("ready")) {
                    clientProfile = text;
                }
            } else if (!serverLayout && !data.optBoolean("ready") && clientProfile != null) {
                text = clientProfile;
                data = new JSONObject(text);
            }
            // Other plugins' 3D handles ("grips") move with the camera: applied apart, so a new set never lays the
            // controls out again (that lets go of every finger, the camera's too).
            JSONArray gripList = (JSONArray) data.remove("grips");
            // Small plugin controls' invisible touch zones (Moon Animator's timeline handles): applied apart too, as
            // they move with every pan and zoom of the timeline.
            JSONArray snapList = (JSONArray) data.remove("snaps");
            String key = gripList == null && snapList == null ? text : data.toString();
            boolean ready = allowed && nextCrop != null && data.optBoolean("ready")
                    && data.optString("mode").equals(play ? "play" : "edit");
            // Edit with only panels on screen (Explorer, Properties...): the layout is "not ready" because
            // there is no 3D view, but taps must still be ours. Left to the X view's own touch handling,
            // each tap became a touch that both the X server's pointer emulation and Wine turned into a
            // click, so every tap was a double-click. Here the whole screen is panel: one mouse contact.
            boolean panels = allowed && nextCrop != null && !play && data.optString("mode").equals("edit")
                    && (panelTab || scriptOpen || (!ready && !data.optString("session").isEmpty()));
            // A play test with Explorer, Properties or Output on screen (either side): as in editing, all panel.
            if (allowed && nextCrop != null && play && panelTab) panels = true;
            if (!ready && !panels) {
                cancel(); nativeTouch.configure(false, ""); nativeToken = ""; panelTabMode = false;
                enabled = false; showVisuals(activity, false); emulatePointer(activity, true); return;
            }
            panelTabMode = panelTab;
            // The game's controls are only for the Client view without a transform tool. The Server view is Studio's
            // editor camera (no character, Studio's tools work): it takes touches exactly as editing does, and so
            // does the Client view while Move, Scale or Rotate is picked (their handles need the mouse).
            boolean game = play && client && !tool && !panels;
            if (!profile.equals(key) || client != this.client || game != this.play || panels != panelLayout) {
                JSONArray screen = data.optJSONArray("screen");
                float nextW = screen != null && screen.length() >= 2 ? (float) screen.getDouble(0) : Math.max(1, nextCrop[2]);
                float nextH = screen != null && screen.length() >= 2 ? (float) screen.getDouble(1) : Math.max(1, nextCrop[3]);
                if (screen == null && !panels) throw new JSONException("missing screen");
                String nextSession = data.optString("session", "");
                // Hit regions (including a handle's tooltip) can change during an edit drag too.
                // Keep its finger until UP unless its coordinate space or input route really changes.
                if (game != this.play || client != this.client || panels != panelLayout
                        || !session.equals(nextSession)
                        || width != nextW || height != nextH)
                    cancel();
                panelLayout = panels;
                this.client = client;
                session = nextSession;
                width = nextW; height = nextH;
                JSONArray list = data.optJSONArray("blocks");
                StudioControls.Rect[] blocks = new StudioControls.Rect[list == null ? 0 : list.length()];
                for (int i = 0; i < blocks.length; i++) blocks[i] = rect(list.getJSONArray(i));
                if (panels) blocks = new StudioControls.Rect[] {new StudioControls.Rect(0, 0, width, height)};
                // Without a Server layout, the Server view reuses the client's layout (its game buttons are not
                // visible on Server), and the Client view with a tool hides game buttons too (except open touch menus).
                else if (play && !game && !serverLayout && !data.optBoolean("menu")) blocks = new StudioControls.Rect[0];
                JSONArray stickArr = data.optJSONArray("stick");
                StudioControls.Rect stick = stickArr != null ? rect(stickArr) : new StudioControls.Rect(0, 0, 0, 0);
                if (stickArr == null && !panels) throw new JSONException("missing stick");
                stickRect = stick;
                if (!game && !panels && !serverLayout && stick.w > 0 && stick.h > 0) {
                    // The Luau pad is only the small resting icon, not the dynamic stick's touch region.
                    // Accept a comfortable lower-left area while keeping the ring and sensitivity unchanged.
                    float top = Math.min(stick.y, height * 0.65f);
                    float left = stick.x > 40 ? stick.x : 0;
                    stick = new StudioControls.Rect(left, top, Math.max(stick.w, width * 0.4f - left), height - top);
                }
                jumpRect = data.has("jump") ? rect(data.getJSONArray("jump")) : null;
                // The editor's camera stick behaves like Play's dynamic stick, only the camera moves.
                boolean dynamic = !game || stick.w > width * 0.4f;
                dynamicStick = dynamic;
                unit = Math.min(width, height) > 500 ? 2 : 1;
                // WebStudio's method: the stick and jump become keys and the camera its own channel,
                // so the single finger Wine passes on stays free for the game's GUI buttons.
                // Without the game's thumbstick the stick rectangle is a region (Roblox's dynamic stick).
                // Server view: the stick flies the camera and there is nothing to jump.
                StudioControls.Rect jump = data.has("jump") ? rect(data.getJSONArray("jump")) : null;
                controls.layout(stick, game || !play ? jump : null, blocks,
                        (float) data.optDouble("scale", 1), dynamic);
                controls.protectStickBlocks(!game);
                if (!play && !panels) controls.editorScreen(width, height);
                else controls.screen(width, height);
                JSONArray rest = data.optJSONArray("rest");
                controls.rest(rest != null && rest.length() == 4 ? new float[] {(float) rest.getDouble(0),
                        (float) rest.getDouble(1), (float) rest.getDouble(2), (float) rest.getDouble(3)} : null);
                controls.nativeStick(false);
                profile = key;
            }
            StudioControls.Rect[] grips = new StudioControls.Rect[game || panels || gripList == null ? 0 : gripList.length()];
            for (int i = 0; i < grips.length; i++) grips[i] = rect(gripList.getJSONArray(i));
            controls.grips(grips);
            gripRects = grips;
            serverDrag = play && !client && serverLayout && SERVER_DRAG_TOOLS.contains(data.optString("tool"));
            if (!serverDrag && play && client && data.has("tool"))
                serverDrag = SERVER_DRAG_TOOLS.contains(data.optString("tool"));
            StudioControls.Snap[] snaps = new StudioControls.Snap[game || panels || snapList == null ? 0 : snapList.length()];
            for (int i = 0; i < snaps.length; i++) {
                JSONArray a = snapList.getJSONArray(i);
                snaps[i] = new StudioControls.Snap(
                        new StudioControls.Rect((float) a.getDouble(0), (float) a.getDouble(1), (float) a.getDouble(2), (float) a.getDouble(3)),
                        new StudioControls.Rect((float) a.getDouble(4), (float) a.getDouble(5), (float) a.getDouble(6), (float) a.getDouble(7)));
            }
            controls.snaps(snaps);
            if (crop != null && !java.util.Arrays.equals(crop, nextCrop)) cancel();
            crop = nextCrop.clone();
            this.play = game;
            // Box Select takes whole-viewport one-finger drags (two fingers turn and zoom the camera).
            // Move, Scale and Rotate keep one-finger camera drags off their 3D handles (grips) in both the editor
            // and the Server view (when Server reports its own grips); legacy play fallback keeps full tool mode.
            controls.toolMode((boxSelect || (play && tool && !serverLayout)) && !panels);
            // A play test (the Server view's tools): Studio draws far fewer frames, so the tools' presses wait
            // longer for it to see the pointer over a handle.
            controls.slowStudio(play);
            enabled = true;
            JSONObject touch = data.optJSONObject("nativeTouch");
            String nextToken = game && touch != null && touch.optBoolean("ready")
                    && touch.optInt("protocol") == 1 && touch.optInt("port") == NativeTouchClient.PORT
                    ? touch.optString("token") : "";
            if (!nativeToken.equals(nextToken)) cancel();
            nativeToken = nextToken;
            nativeTouch.configure(!nativeToken.isEmpty(), nativeToken);
            // The game's own PlayerModule draws its thumbstick/jump button; firing its InputActions
            // keeps those textures and animations, so the app adds no second control layer (even when a
            // transform tool is active on Play Client, avoiding a double thumbstick). The editor's and
            // Server view's fly stick has no game behind it, so the app draws it.
            showVisuals(activity, !game && !panels && !(play && client));
            // A game must receive exactly one stream per finger. Pointer emulation adds a second,
            // mouse-derived contact for the same touch, which Studio never releases.
            emulatePointer(activity, !game);
        } catch (JSONException | IllegalArgumentException error) {
            cancel(); enabled = false; showVisuals(activity, false);
            nativeTouch.configure(false, ""); nativeToken = "";
            emulatePointer(activity, true);
        }
    }

    private void emulatePointer(MainActivity activity, boolean enabled) {
        if (touchEmulation != null && touchEmulation == enabled) return;
        touchEmulation = enabled;
        if (!activity.isDestroyed()) activity.getLorieView().setTouchEmulation(enabled);
    }

    /**
     * Shows the drawn controls over the game's picture (same parent and bounds as the X view). The view is
     * created once and only hidden after that, so a layout refresh (switching tabs, re-cropping) keeps the
     * stick's state instead of starting over from its first-touch look and background fade.
     */
    private void showVisuals(MainActivity activity, boolean show) {
        LorieView view = activity.getLorieView();
        if (!(view.getParent() instanceof android.view.ViewGroup)) return;
        android.view.ViewGroup parent = (android.view.ViewGroup) view.getParent();
        visualsView = view;
        if (show && (visuals == null || visuals.getContext() != activity)) {
            if (visuals != null && visuals.getParent() instanceof android.view.ViewGroup)
                ((android.view.ViewGroup) visuals.getParent()).removeView(visuals);
            Rect viewport = new Rect();
            RectF source = new RectF();
            float[] lastMap = new float[15];
            lastMap[0] = Float.NaN;
            visuals = new TouchVisuals(activity, controls, (x, y, out) -> {
                // Game coordinates -> X screen (crop) -> this view (the renderer's source/viewport).
                // Called ~40 times a frame while the stick animates: zero allocations on the steady path.
                float sx = crop[0] + x * crop[2] / width, sy = crop[1] + y * crop[3] / height;
                visualsView.getInputViewport(viewport);
                visualsView.getInputSourceRect(source);
                out[0] = viewport.left + (sx - source.left) * viewport.width() / Math.max(1f, source.width());
                out[1] = viewport.top + (sy - source.top) * viewport.height() / Math.max(1f, source.height());
                float u = controls.unit();
                if (lastMap[0] != width || lastMap[1] != height || lastMap[2] != u
                        || lastMap[3] != crop[0] || lastMap[4] != crop[1] || lastMap[5] != crop[2] || lastMap[6] != crop[3]
                        || lastMap[7] != source.left || lastMap[8] != source.top || lastMap[9] != source.right || lastMap[10] != source.bottom
                        || lastMap[11] != viewport.left || lastMap[12] != viewport.top || lastMap[13] != viewport.right || lastMap[14] != viewport.bottom) {
                    lastMap[0] = width; lastMap[1] = height; lastMap[2] = u;
                    lastMap[3] = crop[0]; lastMap[4] = crop[1]; lastMap[5] = crop[2]; lastMap[6] = crop[3];
                    lastMap[7] = source.left; lastMap[8] = source.top; lastMap[9] = source.right; lastMap[10] = source.bottom;
                    lastMap[11] = viewport.left; lastMap[12] = viewport.top; lastMap[13] = viewport.right; lastMap[14] = viewport.bottom;
                    Log.i("StudioDroid", "stick map " + width + "x" + height + " unit " + u + " crop "
                            + java.util.Arrays.toString(crop) + " source " + source + " viewport " + viewport);
                }
            });
        }
        if (visuals == null) return;
        visuals.setClipProvider(() -> visualsView != null ? visualsView.getInputViewport() : null);
        if (show && visuals.getParent() != parent) {
            if (visuals.getParent() instanceof android.view.ViewGroup)
                ((android.view.ViewGroup) visuals.getParent()).removeView(visuals);
            parent.addView(visuals, parent.indexOfChild(view) + 1, view.getLayoutParams());
        }
        visuals.setVisibility(show ? android.view.View.VISIBLE : android.view.View.GONE);
        if (show) visuals.invalidate();
    }

    private static StudioControls.Rect rect(JSONArray a) throws JSONException {
        return new StudioControls.Rect((float) a.getDouble(0), (float) a.getDouble(1),
                (float) a.getDouble(2), (float) a.getDouble(3));
    }

    /** A mouse's right button held over the 3D view (editing): where it was pressed and last seen, view units. */
    private boolean rightDown, rightMoved;
    private float rightStartX, rightStartY, rightX, rightY;

    /** The camera turns as under a finger; pressed and let go on the spot, the right-click menu opens. */
    @Override public boolean onRightDrag(MainActivity activity, MotionEvent event) {
        int action = event.getActionMasked();
        boolean down = (event.getButtonState() & MotionEvent.BUTTON_SECONDARY) != 0
                && action != MotionEvent.ACTION_UP && action != MotionEvent.ACTION_CANCEL;
        if (!down && !rightDown) return false;
        boolean usable = enabled && !play && !script && !carry && crop != null
                && !player.studiodroid.overlay.DialogTaps.active();
        if (!usable) {
            boolean had = rightDown;
            rightDown = false;
            return had;
        }
        float ex = event.getX(), ey = event.getY();
        float[] p = point(activity.getLorieView(), ex, ey);
        if (!rightDown) {
            // (Whatever the action: the hover's end already says the button is down, just before the press.)
            float sx = crop[0] + p[0] * crop[2] / width, sy = crop[1] + p[1] * crop[3] / height;
            if (p[0] < 0 || p[0] > width || p[1] < 0 || p[1] > height || onPlugin(new float[] {sx, sy})
                    || inPane(player.studiodroid.overlay.MobileOverlay.outputInputAt(ex, ey), ex, ey)
                    || inPane(player.studiodroid.overlay.MobileOverlay.paneInput(), ex, ey)
                    || inPane(player.studiodroid.overlay.MobileOverlay.leftPaneInput(), ex, ey)) return false;
            owner = new WeakReference<>(activity);
            PluginMenus.clearRightClick();
            lastRawX = Math.round(event.getRawX());
            lastRawY = Math.round(event.getRawY());
            rightDown = true;
            rightMoved = false;
            rightStartX = rightX = p[0];
            rightStartY = rightY = p[1];
            return true;
        }
        float unit = Math.max(0.01f, controls.unit());
        if (!rightMoved && Math.hypot(p[0] - rightStartX, p[1] - rightStartY) > 4 * unit) rightMoved = true;
        if (rightMoved) {
            look((p[0] - rightX) / unit, (p[1] - rightY) / unit);
            rightX = p[0];
            rightY = p[1];
        }
        if (!down) {
            rightDown = false;
            if (!rightMoved && action != MotionEvent.ACTION_CANCEL) holdRelease(rightStartX, rightStartY);
        }
        return true;
    }

    private static boolean inPane(int[] pane, float x, float y) {
        return pane != null && x >= pane[4] && x < pane[6] && y >= pane[5] && y < pane[7];
    }

    private float[] point(LorieView view, float x, float y) {
        Rect viewport = view.getInputViewport();
        RectF source = view.getInputSourceRect();
        float sx = source.left + (x - viewport.left) * source.width() / Math.max(1, viewport.width());
        float sy = source.top + (y - viewport.top) * source.height() / Math.max(1, viewport.height());
        return new float[] {(sx - crop[0]) * width / crop[2], (sy - crop[1]) * height / crop[3]};
    }

    @Override public boolean onTouch(MainActivity activity, MotionEvent event) {
        // Studio's own dialog drawn over the place: its taps, and nothing else (as behind a modal dialog).
        boolean dialog = player.studiodroid.overlay.DialogTaps.active();
        if (dialog && !player.studiodroid.overlay.MobileOverlay.colorFront())
            return player.studiodroid.overlay.DialogTaps.onTouch(activity, event);
        if (carry) { carryTouch(activity, event); return true; }
        owner = new WeakReference<>(activity);
        LorieView view = activity.getLorieView();
        int action = event.getActionMasked();
        if (event.getPointerCount() == 1 && (action == MotionEvent.ACTION_DOWN || action == MotionEvent.ACTION_UP)) {
            if (action == MotionEvent.ACTION_DOWN) PluginMenus.clearRightClick();
            lastRawX = Math.round(event.getRawX());
            lastRawY = Math.round(event.getRawY());
        }
        // Check docked Output and landscape side pane BEFORE `!enabled || crop == null`: in Offline Play mode
        // Studio MCP isn't connected (`ready == false`, so `enabled == false`), yet taps and scrolls on the
        // Output region still must map into Output's floating window instead of falling through to the 3D view.
        if (action == MotionEvent.ACTION_DOWN) {
            dismissOutputMenu();
            int[] out = player.studiodroid.overlay.MobileOverlay.outputInputAt(event.getX(), event.getY());
            boolean onOut = out != null && event.getX() >= out[4] && event.getX() < out[6]
                    && event.getY() >= out[5] && event.getY() < out[7];
            int[] pane = !onOut ? player.studiodroid.overlay.MobileOverlay.paneInput() : null;
            boolean onPane = pane != null && event.getX() >= pane[4] && event.getX() < pane[6]
                    && event.getY() >= pane[5] && event.getY() < pane[7];
            int[] leftPane = !onOut && !onPane ? player.studiodroid.overlay.MobileOverlay.leftPaneInput() : null;
            boolean onLeftPane = leftPane != null && event.getX() >= leftPane[4] && event.getX() < leftPane[6]
                    && event.getY() >= leftPane[5] && event.getY() < leftPane[7];
            if (onOut || onPane || onLeftPane || paneMap != null) handler.removeCallbacks(fling);
            lastTapOutput = onOut;
            lastTapLeftPane = onLeftPane;
            if (onOut || onPane || onLeftPane) {
                if (controls.active() || stickActive || pluginDrag) cancel();
            }
            paneMap = onOut ? out : onPane ? pane : onLeftPane ? leftPane : null;
            paneGesture = onOut || onPane || onLeftPane;
            paneLuau = onOut ? player.studiodroid.overlay.MobileOverlay.outputLuau()
                    : onLeftPane || (onPane && player.studiodroid.overlay.MobileOverlay.paneLuauAt(toX(event.getX(), event.getY())[1]));
            bandDragGen++;
            if (bandStepping) {   // the last band drag still on its way: let go where it got to
                handler.removeCallbacks(bandStepper);
                if (bandAt != null) view.sendMouseEvent(bandAt[0], bandAt[1], InputStub.BUTTON_LEFT, false, false);
                bandStepping = bandReleasing = false;
            }
            bandEditor = onOut && paneLuau;
            if (onOut || onLeftPane || (onPane && !paneLuau)) explorerActive = false;
        }
        if (paneGesture) {
            scriptTouch(activity, event, view, action);
            if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) paneGesture = false;
            return true;
        }
        if (dialog) {
            if (action == MotionEvent.ACTION_DOWN && (controls.active() || stickActive || pluginDrag)) cancel();
            return player.studiodroid.overlay.DialogTaps.onTouch(activity, event);
        }
        if (action == MotionEvent.ACTION_DOWN) explorerActive = false;
        if (!enabled || crop == null) return false;
        if (action == MotionEvent.ACTION_CANCEL) { cancel(); return true; }
        if (play) {
            playTouch(event, view, action);
            return true;
        }
        if (action == MotionEvent.ACTION_DOWN) {
            float[] p = toX(event.getX(), event.getY());
            pluginGesture = !script && onPlugin(p);
            int[] a = pluginArea;
            pluginDrag = pluginGesture && a != null && p[1] < a[1] + pluginBar;
            // Qtitan's own close button at the title bar's right end: closed the app's way instead (closed through
            // Qtitan, Manage Plugins hung Studio's main thread: MobileOverlay.closePluginPanel).
            if (pluginDrag && p[0] > a[0] + a[2] - 2 * pluginBar) {
                pluginDrag = pluginGesture = false;
                player.studiodroid.overlay.MobileOverlay.closePluginFromTitleBar(activity);
                return true;
            }
            if (pluginGesture && (controls.active() || stickActive)) cancel();
            if (pluginDrag) {   // pressed on its title bar: Qtitan drags the window with the mouse
                pluginDragX = p[0];
                pluginDragY = p[1];
                view.sendMouseEvent(p[0], p[1], InputStub.BUTTON_UNDEFINED, false, false);
                view.sendMouseEvent(p[0], p[1], InputStub.BUTTON_LEFT, true, false);
                return true;
            }
        }
        if (pluginDrag) {
            float[] p = toX(event.getX(0), event.getY(0));
            pluginDragX = p[0];
            pluginDragY = p[1];
            if (action == MotionEvent.ACTION_MOVE) {
                view.sendMouseEvent(p[0], p[1], InputStub.BUTTON_UNDEFINED, false, false);
                redrawStudio(false);
            } else if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                view.sendMouseEvent(p[0], p[1], InputStub.BUTTON_LEFT, false, false);
                pluginDrag = pluginGesture = false;
                redrawStudio(true);
            }
            return true;
        }
        if (script || pluginGesture) {
            scriptTouch(activity, event, view, action);
            if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) pluginGesture = false;
            return true;
        }
        int present = 0;
        for (int i = 0; i < event.getPointerCount(); i++) present |= 1 << event.getPointerId(i);
        controls.retain(present);
        if (action == MotionEvent.ACTION_MOVE) {
            for (int i = 0; i < event.getPointerCount(); i++) {
                float[] p = point(view, event.getX(i), event.getY(i));
                controls.move(event.getPointerId(i), p[0], p[1]);
            }
        } else {
            int i = event.getActionIndex();
            float[] p = point(view, event.getX(i), event.getY(i));
            int id = event.getPointerId(i);
            if (action == MotionEvent.ACTION_DOWN || action == MotionEvent.ACTION_POINTER_DOWN) {
                if (action != MotionEvent.ACTION_POINTER_DOWN
                        || (p[0] >= 0 && p[0] <= width && p[1] >= 0 && p[1] <= height))
                    controls.begin(id, p[0], p[1]);
            } else if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_POINTER_UP)
                controls.end(id, p[0], p[1], false);
        }
        // A normal lift still owes the camera its final frame of motion.
        if (action == MotionEvent.ACTION_UP) finishGesture();
        if (visuals != null) visuals.invalidateIfChanged();
        return true;
    }

    // ---- Studio's script editor ---------------------------------------------------------------------
    // A tap places the caret (a click) and brings up the keyboard; one finger dragging scrolls; a press held
    // still selects (the button stays down while the finger moves); two fingers pinching change the text size
    // the way Studio does on the desktop, Ctrl + mouse wheel. Studio's own editor and its autocomplete do the rest.
    private static final int NONE = 0, TAP = 1, SCROLL = 2, SELECT = 3, PINCH = 4, RIGHT_HOLD = 5;
    private int scriptGesture = NONE;
    private float scriptDownX, scriptDownY, scriptLast, scriptSpan;
    /**
     * Scrolling follows the finger a line at a time: a wheel notch (one line: studio.sh sets Windows' lines per
     * notch to 1 in mobile mode) per LINE_X of Studio's pixels of travel, whatever the zoom; a fling keeps going
     * and slows down. (Wine passes the wheel on only in whole notches.)
     */
    private static final float LINE_X = 18f;
    private android.view.VelocityTracker scrollVelocity;
    private float scrollAcc, flingVelocity, flingX, flingY;
    private ScriptPan pan;
    private PanSender panSender;
    private long flingLast;
    private final Runnable fling = new Runnable() {
        @Override public void run() {
            MainActivity activity = owner.get();
            float minV = activity != null ? 40 * activity.getResources().getDisplayMetrics().density : 0f;
            if (activity == null || Math.abs(flingVelocity) < minV) {
                finishPan();
                if (!paneGesture) paneMap = null;   // (a pane fling over: the crop's mapping again)
                return;
            }
            long now = android.os.SystemClock.uptimeMillis();
            float dt = Math.min(50, now - flingLast) / 1000f;
            flingLast = now;
            scrollBy(activity, activity.getLorieView(), flingX, flingY, flingVelocity * dt);
            float decay = (float) Math.pow(0.05, dt);   // about 95% of the speed gone each second
            flingVelocity *= decay;
            handler.postDelayed(this, 16);
        }
    };

    /**
     * A Luau panel's ScrollingFrame (the Toolbox, the Asset Manager, Explorer, the Assistant, Comments) moves 100 of
     * its pixels per wheel notch, not a line of 18: by notches it ran 5.5 times as far as the finger, in jumps (POCO
     * F1, 2026-11-21). It takes parts of a notch too (120 to the notch, measured: 12 is 10 px, 60 is 50 px), which
     * X cannot send: studiomenu.dll posts them ("wheel X Y DELTA"), so it moves as far as the finger, pixel for pixel.
     */
    private static final float LUAU_WHEEL_PER_PX = 120f / 100f;
    private static final java.util.concurrent.ExecutorService WHEEL = java.util.concurrent.Executors.newSingleThreadExecutor();
    private final java.util.concurrent.atomic.AtomicInteger wheelPending = new java.util.concurrent.atomic.AtomicInteger();
    private final java.util.concurrent.atomic.AtomicBoolean wheelQueued = new java.util.concurrent.atomic.AtomicBoolean();
    private volatile int wheelX, wheelY;
    private float wheelAcc;

    /** DYX of Studio's pixels (down: content down) for the Luau panel under X, Y, sent as parts of a notch. One
     *  request at a time: what comes meanwhile is added to the next. */
    private void luauWheel(int x, int y, float dyX) {
        wheelAcc += dyX * LUAU_WHEEL_PER_PX;
        int d = (int) wheelAcc;
        if (d == 0) return;
        wheelAcc -= d;
        wheelX = x;
        wheelY = y;
        wheelPending.addAndGet(d);
        if (wheelQueued.compareAndSet(false, true)) WHEEL.execute(() -> {
            wheelQueued.set(false);
            int n = wheelPending.getAndSet(0);
            if (n != 0) PluginMenus.ask("wheel " + wheelX + " " + wheelY + " " + Math.max(-30000, Math.min(30000, n)) + " 0");
        });
    }

    /** One outstanding request per gesture. Merge motion while Studio is busy drawing. */
    private static final class PanSender {
        final String command;
        final boolean vertical;
        private int pending;
        private boolean busy, settle;

        PanSender(float x, float y, boolean vertical) {
            this.vertical = vertical;
            command = "scriptpan " + Math.round(x) + " " + Math.round(y) + (vertical ? " 0 " : " ");
        }

        synchronized void add(int delta) {
            pending += delta;
            dispatch();
        }

        synchronized void finish() {
            settle = vertical;
            dispatch();
        }

        private void dispatch() {
            if (busy || (pending == 0 && !settle)) return;
            busy = true;
            int send = pending;
            pending = 0;
            if (send == 0) settle = false;
            WHEEL.execute(() -> {
                PluginMenus.ask(command + send);
                synchronized (this) {
                    busy = false;
                    dispatch();
                }
            });
        }
    }

    private void finishPan() {
        if (panSender != null) panSender.finish();
        panSender = null;
    }

    private void scrollBy(MainActivity activity, LorieView view, float x, float y, float distance) {
        float[] a = toX(x, y);
        if (pan.editor) {
            if (panSender == null) panSender = new PanSender(a[0], a[1], !pan.horizontal);
            float scale = pan.horizontal ? Math.abs(toX(x + 100, y)[0] - a[0]) / 100f
                    : Math.abs(toX(x, y + 100)[1] - a[1]) / 100f;
            panSender.add(pan.pixels(distance * scale));
            return;
        }
        float dy = distance;
        float[] b = toX(x, y + 100);
        float xPerPx = Math.abs(b[1] - a[1]) / 100f;
        float step = xPerPx > 0 ? LINE_X / xPerPx : 40 * activity.getResources().getDisplayMetrics().density;
        view.sendMouseEvent(a[0], a[1], InputStub.BUTTON_UNDEFINED, false, false);
        if (xPerPx > 0 && (paneMap != null ? paneLuau : MobileOverlay.luauPanelTab())) {
            luauWheel(Math.round(a[0]), Math.round(a[1]), dy * xPerPx);
            return;
        }
        scrollAcc += dy;
        while (scrollAcc > step) { view.sendMouseWheelEvent(0, -120); scrollAcc -= step; }
        while (scrollAcc < -step) { view.sendMouseWheelEvent(0, 120); scrollAcc += step; }
    }
    // Commit one net change to the editor under the pinch, regardless of mouse focus.
    private int zoomSteps, zoomGeneration;
    private float pinchX, pinchY;
    private android.widget.TextView zoomLabel;
    private final Runnable hideZoomLabel = () -> { if (zoomLabel != null) zoomLabel.setVisibility(android.view.View.GONE); };
    private final Runnable scriptHold = () -> {
        if (scriptGesture != TAP) return;
        MainActivity activity = owner.get();
        if (activity == null) return;
        float[] p = toX(scriptDownX, scriptDownY);
        LorieView v = activity.getLorieView();
        // Explorer (tab or landscape side pane): hold & lift opens the right-click context menu, while hold & drag
        // presses BUTTON_LEFT on first movement so drag-and-drop reparenting continues to work seamlessly.
        boolean editorSurface = editorSurface();
        boolean onExplorer = this.paneMap != null ? (!lastTapOutput && !lastTapLeftPane && MobileOverlay.paneExplorerAt(p[1]))
                : (!editorSurface && !pluginGesture && MobileOverlay.explorerAt(p[1]));
        if (onExplorer) {
            scriptGesture = RIGHT_HOLD;
            v.performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS);
            return;
        }
        scriptGesture = SELECT;
        if (isOutputSurface() || editorSurface)
            v.performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS);
        v.sendMouseEvent(p[0], p[1], InputStub.BUTTON_UNDEFINED, false, false);
        v.sendMouseEvent(p[0], p[1], InputStub.BUTTON_LEFT, true, false);
    };

    /** True once Explorer's floating window has been activated by a touch (reset when another region is touched). */
    private boolean explorerActive;
    /** Exact Android screen coordinates of the latest single-finger down/up for anchoring context menus. */
    private int lastRawX, lastRawY;

    /** Sends a right-click at X screen coordinates (X, Y): hovers first so Roblox's Luau Explorer / 3D viewport
     *  registers the item under the cursor, optionally left-clicks to activate an unfocused floating Explorer window,
     *  then presses and releases BUTTON_RIGHT so Studio opens its context menu (which PluginMenus surfaces natively). */
    private void rightClick(LorieView view, float x, float y, boolean activateFirst) {
        rightClick(view, x, y, activateFirst, false);
    }

    /** EXPLORER: the menu is Explorer's, which gets the app's "Select multiple" row (ExplorerMultiSelect). */
    private void rightClick(LorieView view, float x, float y, boolean activateFirst, boolean explorer) {
        PluginMenus.recordRightClick(lastRawX, lastRawY, explorer);
        view.sendMouseEvent(x, y, InputStub.BUTTON_UNDEFINED, false, false);
        if (activateFirst) {
            view.sendMouseEvent(x, y, InputStub.BUTTON_LEFT, true, false);
            view.sendMouseEvent(x, y, InputStub.BUTTON_LEFT, false, false);
        }
        handler.postDelayed(() -> {
            view.sendMouseEvent(x, y, InputStub.BUTTON_RIGHT, true, false);
            handler.postDelayed(() -> view.sendMouseEvent(x, y, InputStub.BUTTON_RIGHT, false, false), 60);
        }, activateFirst ? 120 : 60);
    }

    /** View coordinates to X screen coordinates (through the crop). */
    private String lastMapNote;

    /** A gesture on the side pane (MobileOverlay.paneInput: {srcX, srcY, srcW, srcH, left, top, right, bottom}): its
     *  touches mapped into the pane's window, not through the crop, until it and its fling are over. */
    private int[] paneMap;
    private boolean paneGesture, paneLuau;
    /** The finger is on the Animation Editor or Accessory Fitting Tool in the band under the place: a drag across is
     *  the mouse's (the timeline's scrubber and keyframes, the fitting sliders), a drag up or down scrolls. */
    private boolean bandEditor;
    /** A band drag: pressed BAND_PRESS_MS after the pointer is over the spot, held BAND_HOLD_MS, then moved toward
     *  the finger at most BAND_STEP_PX X pixels every BAND_STEP_MS. */
    private static final long BAND_PRESS_MS = 100, BAND_HOLD_MS = 150, BAND_STEP_MS = 30;
    private static final float BAND_STEP_PX = 6;
    /** Explorer's drag (a hold, then dragged): BAND_STEP_PX for its first EXPLORER_START_PX, while Explorer decides it
     *  is a drag, then EXPLORER_STEP_PX, so a long drag down the tree keeps up with the finger. */
    private static final float EXPLORER_START_PX = 24, EXPLORER_STEP_PX = 18;
    private boolean bandExplorer;
    private float bandTravel;
    private float[] bandAt, bandTarget;
    private boolean bandStepping, bandReleasing;
    private int bandDragGen;
    private LorieView bandView;
    private final Runnable bandStepper = this::bandStep;

    private void bandStep() {
        MainActivity activity = owner != null ? owner.get() : null;
        LorieView view = bandView != null ? bandView : activity != null ? activity.getLorieView() : null;
        float[] at = bandAt, to = bandTarget;
        if (view == null || at == null || to == null) {
            bandStepping = false;
            return;
        }
        float dx = to[0] - at[0], dy = to[1] - at[1], d = (float) Math.hypot(dx, dy);
        if (d > 0.5f) {
            float step = bandExplorer && bandTravel >= EXPLORER_START_PX ? EXPLORER_STEP_PX : BAND_STEP_PX;
            float k = Math.min(1f, step / d);
            bandTravel += d * k;
            bandAt = new float[] {at[0] + dx * k, at[1] + dy * k};
            view.sendMouseEvent(bandAt[0], bandAt[1], InputStub.BUTTON_UNDEFINED, false, false);
            handler.postDelayed(bandStepper, BAND_STEP_MS);
        } else if (bandReleasing) {
            view.sendMouseEvent(at[0], at[1], InputStub.BUTTON_LEFT, false, false);
            bandStepping = bandReleasing = false;
            bandView = null;
        } else {
            handler.postDelayed(bandStepper, BAND_STEP_MS);   // (waiting for the finger)
        }
    }

    private float[] toX(float x, float y) {
        int[] m = paneMap;
        if (m != null && m[6] > m[4] && m[7] > m[5])
            return new float[] {m[0] + (x - m[4]) * m[2] / (float) (m[6] - m[4]), m[1] + (y - m[5]) * m[3] / (float) (m[7] - m[5])};
        MainActivity activity = owner.get();
        if (activity == null) return new float[] {x, y};
        float[] g = point(activity.getLorieView(), x, y);
        return new float[] {crop[0] + g[0] * crop[2] / width, crop[1] + g[1] * crop[3] / height};
    }

    private void scriptTouch(MainActivity activity, MotionEvent event, LorieView view, int action) {
        float slop = 10 * activity.getResources().getDisplayMetrics().density;
        switch (action) {
            case MotionEvent.ACTION_DOWN:
                if (bandStepping) {   // the last stepped drag still on its way: let go where it got to
                    handler.removeCallbacks(bandStepper);
                    bandDragGen++;
                    if (bandAt != null) view.sendMouseEvent(bandAt[0], bandAt[1], InputStub.BUTTON_LEFT, false, false);
                    bandStepping = bandReleasing = false;
                }
                handler.removeCallbacks(fling);   // a finger down stops a fling
                finishPan();
                flingVelocity = 0;
                wheelAcc = 0;
                scriptGesture = TAP;
                scriptDownX = event.getX();
                scriptDownY = event.getY();
                scrollAcc = 0;
                if (scrollVelocity == null) scrollVelocity = android.view.VelocityTracker.obtain();
                scrollVelocity.clear();
                scrollVelocity.addMovement(event);
                // Pre-hover on finger-down for Luau/Qt panels (Explorer, Terrain Editor, Output) so Studio processes
                // hover before the finger lifts and clicks never drop on slow frames.
                if (!editorSurface()) {
                    float[] dp = toX(scriptDownX, scriptDownY);
                    view.sendMouseEvent(dp[0], dp[1], InputStub.BUTTON_UNDEFINED, false, false);
                }
                handler.postDelayed(scriptHold, 450);
                break;
            case MotionEvent.ACTION_POINTER_DOWN:
                handler.removeCallbacks(scriptHold);
                if (scriptGesture == SELECT) releaseSelect(view, event.getX(0), event.getY(0));
                // A plugin's panel, a panel tab (Explorer, Properties, Output) or the side pane has no text size here:
                // Ctrl+wheel is the script editor's. The gesture is dropped there.
                if (pluginGesture || paneGesture || !keyboardOnTap) {
                    scriptGesture = NONE;
                } else if (!editorSurface()) {
                    scriptGesture = NONE;
                } else if (scriptGesture != PINCH) {
                    finishPan();
                    zoomGeneration++;
                    scriptGesture = PINCH;
                    scriptSpan = span(event);
                    zoomSteps = 0;
                    pinchX = (event.getX(0) + event.getX(1)) / 2f;
                    pinchY = (event.getY(0) + event.getY(1)) / 2f;
                    showZoomLabel(activity, zoomText(0), 0);
                }
                break;
            case MotionEvent.ACTION_MOVE:
                if (scrollVelocity != null) scrollVelocity.addMovement(event);
                if (scriptGesture == PINCH && event.getPointerCount() >= 2) {
                    int steps = ScriptPan.zoomSteps(scriptSpan, span(event), zoomSteps);
                    if (steps != zoomSteps) {
                        zoomSteps = steps;
                        showZoomLabel(activity, zoomText(steps), 0);
                    }
                } else if (scriptGesture == TAP && Math.hypot(event.getX() - scriptDownX, event.getY() - scriptDownY) > slop) {
                    handler.removeCallbacks(scriptHold);
                    scriptGesture = SCROLL;
                    pan = new ScriptPan(editorSurface(), event.getX() - scriptDownX, event.getY() - scriptDownY);
                    scriptLast = pan.along(scriptDownX, scriptDownY);
                    if (paneGesture && bandEditor
                            && Math.abs(event.getX() - scriptDownX) > Math.abs(event.getY() - scriptDownY)) {
                        // Pressed where the finger came down, then dragged with it as a hand moves a mouse: over the
                        // spot first, pressed a moment later, held, then a few pixels at a time toward the finger
                        // (bandStep). Pressed and moved at once, or in one jump, the Animation Editor's keyframes
                        // (small buttons) never started their drag; its big ruler did.
                        scriptGesture = SELECT;
                        final float[] start = toX(scriptDownX, scriptDownY);
                        bandExplorer = false;
                        handler.removeCallbacks(bandStepper);
                        bandAt = start;
                        bandTarget = toX(event.getX(), event.getY());
                        bandReleasing = false;
                        bandStepping = true;
                        final int gen = ++bandDragGen;
                        view.sendMouseEvent(start[0] - 4, start[1], InputStub.BUTTON_UNDEFINED, false, false);
                        handler.postDelayed(() -> {
                            if (gen == bandDragGen) view.sendMouseEvent(start[0], start[1], InputStub.BUTTON_UNDEFINED, false, false);
                        }, BAND_PRESS_MS / 2);
                        handler.postDelayed(() -> {
                            if (gen == bandDragGen) view.sendMouseEvent(start[0], start[1], InputStub.BUTTON_LEFT, true, false);
                        }, BAND_PRESS_MS);
                        handler.postDelayed(bandStepper, BAND_PRESS_MS + BAND_HOLD_MS);
                    }
                } else if (scriptGesture == RIGHT_HOLD && Math.hypot(event.getX() - scriptDownX, event.getY() - scriptDownY) > slop) {
                    // Dragged after holding in Explorer: left-button drag-and-drop (reparenting, the whole selection
                    // when several are selected). Stepped like a band drag (bandStep): pressed and moved to the finger
                    // in one jump, Explorer never started its drag (emulator, 2026-11-30: nothing outlined, nothing
                    // moved), and on the POCO the selection was lost to a box select instead.
                    scriptGesture = SELECT;
                    final float[] start = toX(scriptDownX, scriptDownY);
                    handler.removeCallbacks(bandStepper);
                    bandAt = start;
                    bandTarget = toX(event.getX(), event.getY());
                    bandReleasing = false;
                    bandStepping = true;
                    bandExplorer = true;
                    bandTravel = 0;
                    bandView = view;
                    final int gen = ++bandDragGen;
                    view.sendMouseEvent(start[0], start[1], InputStub.BUTTON_UNDEFINED, false, false);
                    handler.postDelayed(() -> {
                        if (gen == bandDragGen) view.sendMouseEvent(start[0], start[1], InputStub.BUTTON_LEFT, true, false);
                    }, BAND_PRESS_MS);
                    handler.postDelayed(bandStepper, BAND_PRESS_MS + BAND_HOLD_MS);
                } else if (scriptGesture == SELECT && bandStepping) {
                    bandTarget = toX(event.getX(), event.getY());   // (bandStep gets there)
                } else if (scriptGesture == SELECT) {
                    float[] p = toX(event.getX(), event.getY());
                    view.sendMouseEvent(p[0], p[1], InputStub.BUTTON_UNDEFINED, false, false);
                    // An asset held and dragged in the Toolbox (or Asset Manager) tab: on into the place, the button
                    // still down, so Studio's own drag and drop puts it where the finger lets go.
                    if (!pluginGesture && !paneGesture && Math.hypot(event.getX() - scriptDownX, event.getY() - scriptDownY) > 48 * activity.getResources().getDisplayMetrics().density
                            && MobileOverlay.carryDragOut(activity)) {
                        carry = true;
                        scriptGesture = NONE;
                    }
                }
                if (scriptGesture == SCROLL) {
                    // Anchor wheel events to where the scroll started so dragging past a stacked panel's
                    // divider or edge (e.g. Explorer/Properties, Output) keeps scrolling the original panel.
                    float position = pan.along(event.getX(), event.getY());
                    scrollBy(activity, view, scriptDownX, scriptDownY, position - scriptLast);
                    scriptLast = position;
                }
                break;
            case MotionEvent.ACTION_POINTER_UP:
                if (scriptGesture == PINCH && event.getActionIndex() < 2) {
                    zoomSteps = ScriptPan.zoomSteps(scriptSpan, span(event), zoomSteps);
                    commitZoom(activity);
                    scriptGesture = NONE;
                }
                break;
            case MotionEvent.ACTION_UP:
                handler.removeCallbacks(scriptHold);
                if (scriptGesture == TAP) {
                    float[] p = toX(event.getX(), event.getY());
                    boolean editorSurface = editorSurface();
                    boolean onExplorer = this.paneMap != null ? (!lastTapOutput && !lastTapLeftPane && MobileOverlay.paneExplorerAt(p[1]))
                            : (!editorSurface && !pluginGesture && MobileOverlay.explorerAt(p[1]));
                    if (onExplorer) explorerActive = true;
                    view.sendMouseEvent(p[0], p[1], InputStub.BUTTON_UNDEFINED, false, false);
                    if (editorSurface) {
                        view.sendMouseEvent(p[0], p[1], InputStub.BUTTON_LEFT, true, false);
                        view.sendMouseEvent(p[0], p[1], InputStub.BUTTON_LEFT, false, false);
                        if (keyboardOnTap) {
                            showKeyboard(activity, view);
                            // A tap on the script editor's autocomplete list only highlights the suggestion in Studio;
                            // Enter inserts it. Only in the script editor (editorSurface): in panels (Properties
                            // dropdowns, BrickColor palette, Insert Object), a stray Enter after picking an option
                            // re-opens an inline editor on the row.
                            final int ax = Math.round(p[0]), ay = Math.round(p[1]);
                            new Thread(() -> {
                                org.json.JSONObject at = PluginMenus.ask("popupat " + ax + " " + ay);
                                if (at != null && at.optBoolean("popup"))
                                    handler.postDelayed(() -> {
                                        view.sendKeyEvent(28, android.view.KeyEvent.KEYCODE_ENTER, true);
                                        view.sendKeyEvent(28, android.view.KeyEvent.KEYCODE_ENTER, false);
                                    }, 120);
                            }, "autocomplete tap").start();
                        }
                    } else {
                        // Luau panels (Toolbox, Asset Manager, Comments, Explorer, Terrain Editor) drop short
                        // hover+down+up bursts when Studio runs at 8-10 FPS; pace press and release across a frame.
                        final float cx = p[0], cy = p[1];
                        // The Terrain Editor turns a tool back on only after a press in the 3D view: a middle click
                        // there first (MobileOverlay.terrainPrimePoint), then the tap.
                        final int[] prime = paneGesture && !lastTapLeftPane ? MobileOverlay.terrainPrimePoint(lastTapOutput) : null;
                        long at = 10;
                        if (prime != null) {
                            view.sendMouseEvent(prime[0], prime[1], InputStub.BUTTON_UNDEFINED, false, false);
                            handler.postDelayed(() -> view.sendMouseEvent(prime[0], prime[1], InputStub.BUTTON_MIDDLE, true, false), 30);
                            handler.postDelayed(() -> view.sendMouseEvent(prime[0], prime[1], InputStub.BUTTON_MIDDLE, false, false), 90);
                            handler.postDelayed(() -> view.sendMouseEvent(cx, cy, InputStub.BUTTON_UNDEFINED, false, false), 130);
                            at = 170;
                        }
                        // Selecting several in Explorer (ExplorerMultiSelect): the tap is a Ctrl-click, which adds the
                        // row to Studio's selection or takes it out.
                        final boolean ctrl = onExplorer && ExplorerMultiSelect.active();
                        if (ctrl) handler.postDelayed(() -> view.sendKeyEvent(29, android.view.KeyEvent.KEYCODE_CTRL_LEFT, true), at - 5);
                        handler.postDelayed(() -> view.sendMouseEvent(cx, cy, InputStub.BUTTON_LEFT, true, false), at);
                        handler.postDelayed(() -> view.sendMouseEvent(cx, cy, InputStub.BUTTON_LEFT, false, false), at + 85);
                        if (ctrl) handler.postDelayed(() -> view.sendKeyEvent(29, android.view.KeyEvent.KEYCODE_CTRL_LEFT, false), at + 130);
                        // A panel's tab (Properties, Explorer, Assistant...): the keyboard only when the tap put the
                        // focus on a text field, as Studio reports it (TextFieldKeyboard).
                        MobileOverlay.rememberField(activity, cy, paneGesture, lastTapLeftPane);
                        TextFieldKeyboard.checkAfterTap(activity, 220);
                    }
                } else if (scriptGesture == RIGHT_HOLD) {
                    float[] p = toX(scriptDownX, scriptDownY);
                    // (The activating left-click replaces a selection of several with the held row: none then,
                    // so Group as Model etc. act on all of them. Studio's right-click doesn't change it.)
                    boolean activate = !explorerActive && !ExplorerMultiSelect.active()
                            && !player.studiodroid.overlay.MobileOverlay.multiSelected();
                    explorerActive = true;
                    MobileOverlay.rememberField(activity, p[1], paneGesture, false);
                    rightClick(view, p[0], p[1], activate, true);
                } else if (scriptGesture == SELECT) {
                    releaseSelect(view, event.getX(), event.getY());
                    if (editorSurface() && !isOutputSurface())
                        showMenuAtCaret(activity, view, event.getX(), event.getY());
                    else if (isOutputSurface())
                        showTextActionMode(activity, view, scriptDownX, scriptDownY, event.getX(), event.getY());
                } else if (scriptGesture == PINCH) {
                    commitZoom(activity);
                } else if (scriptGesture == SCROLL && scrollVelocity != null) {
                    scrollVelocity.addMovement(event);
                    scrollVelocity.computeCurrentVelocity(1000);
                    float velocity = pan.along(scrollVelocity.getXVelocity(), scrollVelocity.getYVelocity());
                    float minFling = 300 * activity.getResources().getDisplayMetrics().density;
                    if (Math.abs(velocity) > minFling) {
                        flingVelocity = velocity;
                        flingX = scriptDownX;
                        flingY = scriptDownY;
                        flingLast = android.os.SystemClock.uptimeMillis();
                        handler.postDelayed(fling, 16);
                    } else finishPan();
                }
                scriptGesture = NONE;
                break;
            case MotionEvent.ACTION_CANCEL:
                handler.removeCallbacks(scriptHold);
                if (scriptGesture == SELECT) releaseSelect(view, event.getX(), event.getY());
                if (scriptGesture == PINCH) { zoomSteps = 0; handler.post(hideZoomLabel); }
                scriptGesture = NONE;
                break;
        }
    }

    /** A drag carried out of the Toolbox's tab (carryDragOut): the mouse button is still down from the hold. */
    private boolean carry;

    /** The carried drag's finger: the pointer follows it over whatever the screen shows now (the place, or Explorer
     *  when it passes over that button: MobileOverlay.carryHover), and lets go where it lifts. */
    private void carryTouch(MainActivity activity, MotionEvent event) {
        owner = new WeakReference<>(activity);
        LorieView view = activity.getLorieView();
        int action = event.getActionMasked();
        if (crop == null) {
            if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) carry = false;
            return;
        }
        float[] p = toX(event.getX(0), event.getY(0));
        if (action == MotionEvent.ACTION_MOVE) {
            MobileOverlay.carryHover(activity, event.getRawX(), event.getRawY());
            view.sendMouseEvent(p[0], p[1], InputStub.BUTTON_UNDEFINED, false, false);
        } else if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
            view.sendMouseEvent(p[0], p[1], InputStub.BUTTON_UNDEFINED, false, false);
            view.sendMouseEvent(p[0], p[1], InputStub.BUTTON_LEFT, false, false);
            carry = false;
            MobileOverlay.carryDone(activity);
        }
    }

    private void releaseSelect(LorieView view, float x, float y) {
        float[] p = toX(x, y);
        if (bandStepping) {   // a band drag: let go once its steps have reached the finger's last place
            bandTarget = p;
            bandReleasing = true;
            bandView = view;
            return;
        }
        view.sendMouseEvent(p[0], p[1], InputStub.BUTTON_LEFT, false, false);
    }

    private android.view.ActionMode outputActionMode;

    /** True when the current touch is inside Output (docked band or full-screen Output tab, never Animation/Accessory). */
    private boolean isOutputSurface() {
        if (paneGesture) return lastTapOutput && !bandEditor;
        return !pluginGesture && !editorSurface() && MobileOverlay.outputTabActive();
    }

    /** Dismisses the floating Android Copy/Paste ActionMode for Output, returning true if one was open. */
    public boolean dismissOutputMenu() {
        caretMenu++;
        android.view.ActionMode mode = outputActionMode;
        if (mode == null) return false;
        outputActionMode = null;
        mode.finish();
        return true;
    }

    private void outputCommand(LorieView view, String slot, int scanCode, int keyCode) {
        WHEEL.execute(() -> {
            JSONObject reply = PluginMenus.ask("textslot " + slot);
            if (reply != null && !reply.optBoolean("ok")) handler.post(() -> {
                if (view.isAttachedToWindow() && (isOutputSurface() || editorSurface())) sendCtrlKey(view, scanCode, keyCode);
            });
        });
    }

    private static void sendCtrlKey(LorieView view, int scanCode, int keyCode) {
        view.sendKeyEvent(29, android.view.KeyEvent.KEYCODE_CTRL_LEFT, true);
        view.sendKeyEvent(scanCode, keyCode, true);
        view.sendKeyEvent(scanCode, keyCode, false);
        view.sendKeyEvent(29, android.view.KeyEvent.KEYCODE_CTRL_LEFT, false);
    }

    /** The script editor's Cut / Copy / Paste menu, at Studio's text cursor: a hold on empty space or past a line's
     *  end puts the cursor somewhere else than under the finger. At the finger when Studio is slow to say where. */
    private void showMenuAtCaret(MainActivity activity, LorieView view, float x, float y) {
        final int generation = ++caretMenu;
        final float[] p = toX(x, y), o = toX(0, 0), far = toX(1000, 1000);
        final float sx = (far[0] - o[0]) / 1000, sy = (far[1] - o[1]) / 1000;   // (X pixels to a view pixel)
        if (sx <= 0 || sy <= 0) return;
        final Runnable atFinger = () -> {
            if (generation != caretMenu || !view.isAttachedToWindow() || !editorSurface()) return;
            caretMenu++;
            showTextActionMode(activity, view, x, y, x, y);
        };
        handler.postDelayed(atFinger, 700);
        WHEEL.execute(() -> {
            // Studio may not have taken the release yet: asked until two answers agree.
            String last = "";
            for (int i = 0; i < 5 && generation == caretMenu; i++) {
                android.os.SystemClock.sleep(60);
                JSONObject reply = PluginMenus.ask("caret " + Math.round(p[0]) + " " + Math.round(p[1]));
                final JSONArray r = reply != null ? reply.optJSONArray("rect") : null;
                if (r == null) return;   // (atFinger)
                if (!r.toString().equals(last)) { last = r.toString(); continue; }
                handler.post(() -> {
                    if (generation != caretMenu || !view.isAttachedToWindow() || !editorSurface()) return;
                    caretMenu++;
                    handler.removeCallbacks(atFinger);
                    float left = (r.optInt(0) - o[0]) / sx, top = (r.optInt(1) - o[1]) / sy;
                    showTextActionMode(activity, view, left, top, left + r.optInt(2) / sx, top + r.optInt(3) / sy);
                });
                return;
            }
        });
    }

    /** Counts up when the menu asked for is shown, or no longer wanted (another touch). */
    private volatile int caretMenu;

    /** Opens Android's native floating Copy / Paste / Select All ActionMode anchored to a selection in Output or the
     *  script editor (which also has Cut). A hold lifted where it began has put the caret there: Paste goes there. */
    private void showTextActionMode(MainActivity activity, LorieView view, float x1, float y1, float x2, float y2) {
        dismissOutputMenu();
        final boolean editor = !isOutputSurface();
        int maxW = Math.max(1, view.getWidth()), maxH = Math.max(1, view.getHeight());
        final int left = Math.max(0, Math.min(maxW - 1, Math.round(Math.min(x1, x2))));
        final int top = Math.max(0, Math.min(maxH - 1, Math.round(Math.min(y1, y2))));
        final int right = Math.max(left + 1, Math.min(maxW, Math.round(Math.max(x1, x2))));
        final int bottom = Math.max(top + 1, Math.min(maxH, Math.round(Math.max(y1, y2))));
        outputActionMode = view.startActionMode(new android.view.ActionMode.Callback2() {
            @Override public boolean onCreateActionMode(android.view.ActionMode mode, android.view.Menu menu) {
                if (editor) menu.add(android.view.Menu.NONE, android.R.id.cut, 0, android.R.string.cut);
                menu.add(android.view.Menu.NONE, android.R.id.copy, 0, android.R.string.copy);
                android.content.ClipboardManager cm = (android.content.ClipboardManager)
                        activity.getSystemService(android.content.Context.CLIPBOARD_SERVICE);
                if (cm != null && cm.hasPrimaryClip())
                    menu.add(android.view.Menu.NONE, android.R.id.paste, 1, android.R.string.paste);
                menu.add(android.view.Menu.NONE, android.R.id.selectAll, 2, android.R.string.selectAll);
                return true;
            }

            @Override public boolean onPrepareActionMode(android.view.ActionMode mode, android.view.Menu menu) {
                return false;
            }

            @Override public boolean onActionItemClicked(android.view.ActionMode mode, android.view.MenuItem item) {
                int id = item.getItemId();
                if (id == android.R.id.cut) {
                    outputCommand(view, "cut", 45, android.view.KeyEvent.KEYCODE_X);
                    mode.finish();
                    return true;
                }
                if (id == android.R.id.copy) {
                    outputCommand(view, "copy", 46, android.view.KeyEvent.KEYCODE_C);
                    mode.finish();
                    return true;
                }
                if (id == android.R.id.paste) {
                    outputCommand(view, "paste", 47, android.view.KeyEvent.KEYCODE_V);
                    mode.finish();
                    return true;
                }
                if (id == android.R.id.selectAll) {
                    outputCommand(view, "selectAll", 30, android.view.KeyEvent.KEYCODE_A);
                    return true;
                }
                return false;
            }

            @Override public void onDestroyActionMode(android.view.ActionMode mode) {
                if (outputActionMode == mode) outputActionMode = null;
            }

            @Override public void onGetContentRect(android.view.ActionMode mode, android.view.View v, android.graphics.Rect outRect) {
                outRect.set(left, top, right, bottom);
            }
        }, android.view.ActionMode.TYPE_FLOATING);
    }

    private static float span(MotionEvent e) {
        return (float) Math.hypot(e.getX(0) - e.getX(1), e.getY(0) - e.getY(1));
    }

    private static String zoomText(int steps) {
        return steps == 0 ? "Text size" : steps > 0 ? "Text size  +" + steps : "Text size  \u2212" + -steps;
    }

    private void commitZoom(MainActivity activity) {
        int steps = zoomSteps;
        zoomSteps = 0;
        if (steps == 0) { hideZoomLabel.run(); return; }
        float[] at = toX(pinchX, pinchY);
        String command = "scriptzoom " + Math.round(at[0]) + " " + Math.round(at[1]) + " " + steps;
        int generation = zoomGeneration;
        showZoomLabel(activity, "Resizing text…", 3500);
        WHEEL.execute(() -> {
            JSONObject result = PluginMenus.ask(command);
            handler.post(() -> {
                if (generation != zoomGeneration || owner.get() != activity || activity.isDestroyed()) return;
                if (result != null && result.optBoolean("ok")) hideZoomLabel.run();
                else showZoomLabel(activity, "Couldn’t resize text", 1200);
            });
        });
    }

    /** A small label at the top of the editor; HIDE_AFTER 0 keeps it up. */
    private void showZoomLabel(MainActivity activity, String text, long hideAfter) {
        LorieView view = activity.getLorieView();
        if (!(view.getParent() instanceof android.view.ViewGroup)) return;
        android.view.ViewGroup parent = (android.view.ViewGroup) view.getParent();
        float density = activity.getResources().getDisplayMetrics().density;
        if (zoomLabel == null) {
            zoomLabel = new android.widget.TextView(activity);
            zoomLabel.setTextColor(0xffffffff);
            zoomLabel.setTextSize(14);
            zoomLabel.setTypeface(android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL));
            zoomLabel.setPadding((int) (16 * density), (int) (8 * density), (int) (16 * density), (int) (8 * density));
            android.graphics.drawable.GradientDrawable pill = new android.graphics.drawable.GradientDrawable();
            pill.setColor(0xe0202227);
            pill.setCornerRadius(100 * density);
            zoomLabel.setBackground(pill);
            zoomLabel.setElevation(8 * density);
        }
        if (zoomLabel.getParent() != parent) {
            if (zoomLabel.getParent() instanceof android.view.ViewGroup)
                ((android.view.ViewGroup) zoomLabel.getParent()).removeView(zoomLabel);
            android.widget.FrameLayout.LayoutParams lp = new android.widget.FrameLayout.LayoutParams(-2, -2,
                    android.view.Gravity.TOP | android.view.Gravity.CENTER_HORIZONTAL);
            lp.topMargin = view.getInputViewport().top + (int) (16 * density);
            parent.addView(zoomLabel, lp);
        }
        zoomLabel.setText(text);
        zoomLabel.setVisibility(android.view.View.VISIBLE);
        zoomLabel.bringToFront();
        handler.removeCallbacks(hideZoomLabel);
        if (hideAfter > 0) handler.postDelayed(hideZoomLabel, hideAfter);
    }

    private static void showKeyboard(MainActivity activity, LorieView view) {
        view.requestFocus();
        android.view.inputmethod.InputMethodManager imm =
                (android.view.inputmethod.InputMethodManager) activity.getSystemService(android.content.Context.INPUT_METHOD_SERVICE);
        if (imm != null) imm.showSoftInput(view, 0);
    }

    /** In a supported build, send actual per-finger snapshots directly to Roblox's native input.
     * Unsupported builds retain the old X/Wine single-pointer path. A gesture never changes
     * transports midway through its lifetime, including on reconnect. */
    private void playTouch(MotionEvent event, LorieView view, int action) {
        if (action == MotionEvent.ACTION_DOWN) {
            raw.cancel();
            nativeHeld = 0;
            playRoute = nativeTouch.beginGesture(width, height) ? PLAY_NATIVE : PLAY_LEGACY;
        }
        if (playRoute == PLAY_NATIVE) {
            int present = 0;
            for (int i = 0; i < event.getPointerCount(); i++) {
                int id = event.getPointerId(i);
                if (id < 0 || id >= 32) continue;
                present |= 1 << id;
                float[] p = point(view, event.getX(i), event.getY(i));
                nativePoints[id * 2] = Math.max(0, Math.min(width, p[0]));
                nativePoints[id * 2 + 1] = Math.max(0, Math.min(height, p[1]));
            }
            nativeHeld &= present;
            int id = event.getPointerId(event.getActionIndex());
            if ((action == MotionEvent.ACTION_DOWN || action == MotionEvent.ACTION_POINTER_DOWN)
                    && id >= 0 && id < 32) nativeHeld |= 1 << id;
            if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_POINTER_UP) {
                // Keep the lift's final coordinate, even when Android sent no preceding MOVE.
                nativeTouch.submit(nativeHeld, width, height, nativePoints);
                if (id >= 0 && id < 32) nativeHeld &= ~(1 << id);
            }
            nativeTouch.submit(nativeHeld, width, height, nativePoints);
            // Do not cancel/clear the queue here: a quick tap's DOWN and UP may both still be
            // queued, and both must reach the game. Cancellation is reserved for aborted gestures.
            if (action == MotionEvent.ACTION_UP) playRoute = PLAY_NONE;
            return;
        }
        if (playRoute != PLAY_LEGACY) return;  // Cancel/rotation: wait for a fresh DOWN.
        legacyPlayTouch(event, view, action);
        if (action == MotionEvent.ACTION_UP) playRoute = PLAY_NONE;
    }

    /** Compatibility path only: Studio's mouse-driven device simulator accepts one contact. */
    private void legacyPlayTouch(MotionEvent event, LorieView view, int action) {
        if (action == MotionEvent.ACTION_DOWN) raw.cancel();
        else {
            int present = 0;
            for (int i = 0; i < event.getPointerCount(); i++)
                present |= 1 << event.getPointerId(i);
            raw.retain(present);
        }
        if (action == MotionEvent.ACTION_MOVE) {
            for (int i = 0; i < event.getPointerCount(); i++) {
                float[] p = point(view, event.getX(i), event.getY(i));
                raw(TouchContactState.UPDATE, event.getPointerId(i), p[0], p[1]);
            }
        } else if (action == MotionEvent.ACTION_DOWN || action == MotionEvent.ACTION_POINTER_DOWN
                || action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_POINTER_UP) {
            int i = event.getActionIndex();
            float[] p = point(view, event.getX(i), event.getY(i));
            raw(action == MotionEvent.ACTION_DOWN || action == MotionEvent.ACTION_POINTER_DOWN
                    ? TouchContactState.BEGIN : TouchContactState.END, event.getPointerId(i), p[0], p[1]);
            if (action == MotionEvent.ACTION_UP) raw.cancel();
        }
    }

    /**
     * The game's own coordinate space, which is not the renderer's: the picture is drawn shifted
     * up by about 15.7% of its height, so routing on the renderer coordinates put the jump
     * button in the stick area. Touch forwarding still uses {@link #point} (the renderer maps
     * those exactly), this only decides which control a finger belongs to.
     */
    private float[] routePoint(LorieView view, float x, float y) {
        float gx = x * width / Math.max(1, view.getWidth());
        float gy = y * height / Math.max(1, view.getHeight()) - height * 0.157f;
        return new float[] {gx, gy};
    }

    /** The jump button is small and the app's mapping can be a few percent off; forgive that edge. */
    private boolean inJump(float x, float y) {
        float pad = Math.max(24, Math.max(jumpRect.w, jumpRect.h) * 0.6f);
        return x >= jumpRect.x - pad && x <= jumpRect.x + jumpRect.w + pad
                && y >= jumpRect.y - pad && y <= jumpRect.y + jumpRect.h + pad;
    }

    private void beginPlay(int id, float[] route, float[] touch) {
        float x = route[0], y = route[1];
        // Jump is a real touch on Roblox's own button, so it keeps its pressed state. Keys
        // carry movement, so the contact is free for it; only one contact can exist, so a
        // jump landing while the camera is held is dropped rather than stealing the camera.
        Log.i("StudioDroid", "route id=" + id + " at " + Math.round(x) + "," + Math.round(y)
                + " touch " + Math.round(touch[0]) + "," + Math.round(touch[1]));
        if (jumpRect != null && inJump(x, y)) {
            Log.i("StudioDroid", "route -> jump");
            if (lookId < 0 && jumpId < 0) {
                jumpId = id;
                jumpTouchX = touch[0];
                jumpTouchY = touch[1];
                jumpOffX = jumpRect.x + jumpRect.w / 2f - x;
                jumpOffY = jumpRect.y + jumpRect.h / 2f - y;
                raw(TouchContactState.BEGIN, id, (int) (touch[0] + jumpOffX), (int) (touch[1] + jumpOffY));
            }
            return;
        }
        if (lookId < 0 && jumpId < 0 && !stickRect.contains(x, y)) {
            Log.i("StudioDroid", "route -> look");
            lookId = id;
            raw(TouchContactState.BEGIN, id, (int) touch[0], (int) touch[1]);
            return;
        }
        if (moveId < 0 && stickRect.contains(x, y)) {
            Log.i("StudioDroid", "route -> move");
            moveId = id;
            moveX = moveY = 0;
            moveStartX = x;
            moveStartY = y;
            stickX = x;
            stickY = y;
            stickActive = true;
            holdKeys(java.util.Collections.emptySet());
        }
    }

    /** Holds exactly {@code want} down, releasing the rest: W/A/S/D around the stick. */
    private void holdKeys(java.util.Set<Integer> want) {
        MainActivity activity = owner.get();
        if (activity == null || activity.isDestroyed()) return;
        LorieView view = activity.getLorieView();
        for (java.util.Iterator<Integer> it = keys.iterator(); it.hasNext(); ) {
            int key = it.next();
            if (!want.contains(key)) { view.sendKeyEvent(0, key, false); it.remove(); }
        }
        for (int key : want) if (keys.add(key)) view.sendKeyEvent(0, key, true);
    }

    private void moveKeys(float x, float y) {
        java.util.Set<Integer> want = new java.util.HashSet<>();
        if (y < -0.3f) want.add(android.view.KeyEvent.KEYCODE_W);
        if (y > 0.3f) want.add(android.view.KeyEvent.KEYCODE_S);
        if (x < -0.3f) want.add(android.view.KeyEvent.KEYCODE_A);
        if (x > 0.3f) want.add(android.view.KeyEvent.KEYCODE_D);
        holdKeys(want);
    }

    private void movePlay(int id, float x, float y) {
        if (id != moveId) return;
        float cx = dynamicStick ? moveStartX : stickRect.x + stickRect.w / 2;
        float cy = dynamicStick ? moveStartY : stickRect.y + stickRect.h / 2;
        float dx = x - cx, dy = y - cy;
        float length = (float) Math.hypot(dx, dy), magnitude;
        if (dynamicStick) {
            magnitude = length < 2 * unit ? 0 : Math.min(1, length / (20 * unit));
        } else {
            float v = length / Math.max(1, stickRect.w / 2);
            magnitude = v < 0.05f ? 0 : Math.min(1, (v - 0.05f) / 0.95f);
        }
        if (magnitude == 0) moveX = moveY = 0;
        else {
            moveX = dx / length * magnitude;
            moveY = dy / length * magnitude;
        }
        stickX = x;
        stickY = y;
        moveKeys(moveX, moveY);
    }

    private void endPlay(int id, float x, float y) {
        if (id == lookId) {
            lookId = -1;
            raw(TouchContactState.END, id, (int) x, (int) y);
        } else if (id == jumpId) {
            jumpId = -1;
            raw(TouchContactState.END, id, (int) (jumpTouchX + jumpOffX), (int) (jumpTouchY + jumpOffY));
        } else if (id == moveId) {
            moveId = -1;
            moveX = moveY = 0;
            stickActive = false;
            holdKeys(java.util.Collections.emptySet());
        }
    }

    /** Ends contacts for fingers Android no longer reports, without disturbing the rest. */
    private void retainPlay(int present) {
        if (lookId >= 0 && (present & (1 << lookId)) == 0) {
            int id = lookId;
            lookId = -1;
            raw(TouchContactState.END, id, (int) stickX, (int) stickY);
        }
        if (jumpId >= 0 && (present & (1 << jumpId)) == 0) {
            int id = jumpId;
            jumpId = -1;
            raw(TouchContactState.END, id, (int) (jumpTouchX + jumpOffX), (int) (jumpTouchY + jumpOffY));
        }
        if (moveId >= 0 && (present & (1 << moveId)) == 0) {
            moveId = -1;
            moveX = moveY = 0;
            stickActive = false;
        }
    }

    private void releasePlay() {
        raw.cancel();
        lookId = moveId = jumpId = -1;
        moveX = moveY = 0;
        stickActive = false;
        holdKeys(java.util.Collections.emptySet());
    }

    @Override public void cancel() {
        lookX = lookY = zoom = 0;
        rightDown = false;
        finishGesture();
    }

    private void finishGesture() {
        handler.removeCallbacks(fling);
        finishPan();
        if (scriptGesture == PINCH) {
            scriptGesture = NONE;
            handler.post(hideZoomLabel);
        }
        if (pluginDrag) {
            MainActivity activity = owner.get();
            if (activity != null && !activity.isDestroyed()) {
                LorieView view = activity.getLorieView();
                if (view != null) view.sendMouseEvent(pluginDragX, pluginDragY, InputStub.BUTTON_LEFT, false, false);
            }
            pluginDrag = false;
        }
        pluginGesture = false;
        paneGesture = false;
        controls.cancel();
        raw.cancel();
        nativeTouch.cancel();
        playRoute = PLAY_NONE;
        nativeHeld = 0;
        lookId = moveId = jumpId = -1;
        moveX = moveY = 0;
        stickActive = false;
        holdKeys(java.util.Collections.emptySet());
        if (hdragId >= 0) {
            MainActivity activity = owner.get();
            if (activity != null) sendDrag(activity, hdragX, hdragY, "end");
            endDrag();
        }
        handler.removeCallbacks(heartbeat);
        dismissOutputMenu();
        if (visuals != null) visuals.invalidateIfChanged();
    }

    /** Release views and Activity-scoped objects when MainActivity is destroyed. */
    public void detach() {
        cancel();
        handler.removeCallbacks(fling);
        handler.removeCallbacks(scriptHold);
        handler.removeCallbacks(hideZoomLabel);
        if (scrollVelocity != null) {
            scrollVelocity.recycle();
            scrollVelocity = null;
        }
        visuals = null;
        visualsView = null;
        zoomLabel = null;
        owner.clear();
    }

    @Override public void state(float x, float y, boolean jump, boolean active,
                               float stickX, float stickY, boolean stickActive) {
        try {
            lastState = new JSONObject().put("session", session).put("move", new JSONArray().put(x).put(y))
                    .put("jump", jump).put("stick", new JSONArray().put(stickX).put(stickY).put(stickActive))
                    .toString();
            queueState(lastState);
            handler.removeCallbacks(heartbeat);
        dismissOutputMenu();
            if (active) handler.postDelayed(heartbeat, 200);
        } catch (JSONException error) { Log.w("StudioDroid", "invalid control state", error); }
    }

    @Override public void look(float x, float y) {
        lookX += x; lookY += y;
        queueCamera();
    }

    @Override public void zoom(float amount) {
        zoom += amount;
        queueCamera();
    }

    @Override public void raw(int action, int id, float x, float y) {
        if (pluginDrag(action, id, x, y)) return;
        int px = Math.round(crop[0] + x * crop[2] / width), py = Math.round(crop[1] + y * crop[3] / height);
        if (action == TouchContactState.BEGIN) raw.begin(id, px, py);
        else if (action == TouchContactState.UPDATE) raw.move(id, px, py);
        else if (action == TouchContactState.END) raw.end(id, px, py);
    }

    /** A Server-view drag (serverDrag): its contact as "hdrag X0 Y0 X Y begin|move|end" for the plugin. */
    private synchronized boolean pluginDrag(int action, int id, float x, float y) {
        MainActivity activity = owner.get();
        if (action == TouchContactState.BEGIN) {
            if (hdragId >= 0 && id != hdragId) return false;   // a second finger: the camera's, as before
            endDrag();   // (the same contact beginning again: its end was lost)
            if (!serverDrag || activity == null) return false;
            boolean on = false;
            for (StudioControls.Rect g : gripRects) if (g.contains(x, y)) { on = true; break; }
            if (!on) return false;
            hdragId = id; hdragX0 = x; hdragY0 = y; hdragX = x; hdragY = y;
            sendDrag(activity, x, y, "begin");
            return true;
        }
        if (id != hdragId) return false;
        hdragX = x; hdragY = y;
        if (activity == null) { endDrag(); return true; }
        if (action == TouchContactState.END) {
            sendDrag(activity, x, y, "end");
            endDrag();
        } else if (android.os.SystemClock.uptimeMillis() - hdragSentAt >= HDRAG_MS) {
            sendDrag(activity, x, y, "move");
        } else if (!hdragPending) {
            hdragPending = true;
            handler.postDelayed(hdragTrail, HDRAG_MS);
        }
        return true;
    }

    private void endDrag() {
        hdragId = -1;
        hdragPending = false;
        handler.removeCallbacks(hdragTrail);
    }

    private synchronized void sendHeldDrag() {
        if (!hdragPending || hdragId < 0) return;
        MainActivity activity = owner.get();
        if (activity != null) sendDrag(activity, hdragX, hdragY, "move");
    }

    private void sendDrag(MainActivity activity, float x, float y, String phase) {
        hdragSentAt = android.os.SystemClock.uptimeMillis();
        hdragPending = false;
        handler.removeCallbacks(hdragTrail);
        MobileOverlay.sendCommand(activity, String.format(java.util.Locale.ROOT, "hdrag %.1f %.1f %.1f %.1f %s",
                Math.max(0, hdragX0), Math.max(0, hdragY0), x, y, phase));
    }

    @Override public void hover(float x, float y) {
        MainActivity activity = owner.get();
        if (play || activity == null || activity.isDestroyed() || crop == null) return;
        int px = Math.round(crop[0] + x * crop[2] / width), py = Math.round(crop[1] + y * crop[3] / height);
        activity.getLorieView().sendMouseEvent(px, py, InputStub.BUTTON_UNDEFINED, false, false);
    }

    @Override public void doubleTap(float x, float y) {
        // Edit only (Studio's right-click Insert Object); in a game a double tap is the game's.
        MainActivity activity = owner.get();
        if (!play && activity != null) activity.runOnUiThread(() -> MobileOverlay.openMenu(activity, "insertobject", null));
    }

    @Override public void tap(float x, float y) {
        // Edit: the plugin unselects when the tap lands on what is already selected (Studio keeps it selected).
        MainActivity activity = owner.get();
        if (!play && activity != null) MobileOverlay.sendCommand(activity, String.format(java.util.Locale.ROOT,
                "tapat %.1f %.1f", x, y));
    }

    @Override public void hold(float x, float y) {
        // Edit: haptic cue once held for HOLD_MS; lifting without moving opens the 3D viewport's right-click menu
        // (holdRelease), while dragging continues to orbit the camera.
        MainActivity activity = owner.get();
        if (play || activity == null || activity.isDestroyed()) return;
        activity.getLorieView().performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS);
    }

    @Override public void holdRelease(float x, float y) {
        MainActivity activity = owner.get();
        if (play || activity == null || activity.isDestroyed() || crop == null) return;
        float px = crop[0] + x * crop[2] / width, py = crop[1] + y * crop[3] / height;
        rightClick(activity.getLorieView(), px, py, false);
    }

    private void queueState(String body) {
        synchronized (stateQueue) {
            // Only the newest state matters (each is the whole stick): a FIFO of every finger move
            // kept the release waiting behind dozens of stale posts while the camera glided on.
            stateQueue.clear();
            stateQueue.add(body);
            if (sendingStates) return;
            sendingStates = true;
        }
        states.execute(() -> {
            while (true) {
                String next;
                synchronized (stateQueue) {
                    next = stateQueue.poll();
                    if (next == null) { sendingStates = false; return; }
                }
                // A lost post (above all the release) is sent again unless a newer state replaced it.
                for (int attempt = 0; !post(next) && attempt < 3; attempt++) {
                    synchronized (stateQueue) { if (!stateQueue.isEmpty()) break; }
                }
            }
        });
    }

    // Touch callbacks and Choreographer run on the UI thread. Accumulate every
    // delta, but submit at most one camera request per display frame. Never
    // queue stale frames behind a slow bridge. Buttons and stick use queueState.
    private void queueCamera() {
        if (cameraQueued) return;
        cameraQueued = true;
        Choreographer.getInstance().postFrameCallback(this::sendCameraFrame);
    }

    private void sendCameraFrame(long frameTimeNanos) {
        cameraQueued = false;
        if (lookX == 0 && lookY == 0 && zoom == 0) return;
        if (sendingCamera) {
            queueCamera();
            return;
        }
        double x = lookX, y = lookY, z = zoom;
        String targetSession = session;
        lookX = lookY = zoom = 0;
        sendingCamera = true;
        camera.execute(() -> {
            try {
                post(new JSONObject().put("session", targetSession).put("look", new JSONArray().put(x).put(y))
                        .put("zoom", z).put("at", System.currentTimeMillis()).toString());
            } catch (JSONException error) {
                Log.w("StudioDroid", "invalid camera input", error);
            } finally {
                sendingCamera = false;
            }
        });
    }

    /** False when the input did not arrive (worth sending again). */
    private static boolean post(String text) {
        HttpURLConnection connection = null;
        try {
            byte[] body = text.getBytes(StandardCharsets.UTF_8);
            connection = (HttpURLConnection) new URL("http://127.0.0.1:8791/controls/input").openConnection();
            connection.setConnectTimeout(300); connection.setReadTimeout(300);
            connection.setRequestMethod("POST"); connection.setDoOutput(true);
            connection.setFixedLengthStreamingMode(body.length);
            try (OutputStream out = connection.getOutputStream()) { out.write(body); }
            int response = connection.getResponseCode();
            if (response == 204) post204.incrementAndGet();
            else if (response == 409) post409.incrementAndGet();
            else postErr.incrementAndGet();
            if (response != 204 && response != 409) Log.w("StudioDroid", "control input rejected: " + response);
            return response < 500;
        } catch (java.io.IOException error) {
            postErr.incrementAndGet();
            Log.w("StudioDroid", "control input unavailable", error);
            return false;
        } finally { if (connection != null) connection.disconnect(); }
    }
}

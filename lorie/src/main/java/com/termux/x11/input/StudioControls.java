package com.termux.x11.input;

/**
 * Per-finger control ownership. Wine gives Studio a single finger, so movement (keys), look and
 * zoom (MCP) and jump (key) each use their own channel and only ONE finger at a time, on a GUI
 * button, is passed through as a real contact.
 */
public final class StudioControls {
    public interface Sink {
        /** {@code stickX/Y}: the stick finger's viewport position while held (for the native
         *  PlayerModule ThumbstickAction), not the normalized vector. */
        void state(float x, float y, boolean jump, boolean active,
                   float stickX, float stickY, boolean stickActive);
        void look(float x, float y);
        void zoom(float amount);
        void raw(int action, int id, float x, float y);
        /** Two quick taps on the same spot of the camera area (a touch screen's right-click). */
        void doubleTap(float x, float y);
        /** A single tap on the camera area, just before its click (the editor unselects a tapped selection). */
        default void tap(float x, float y) {}
        /** A camera-area finger held still for {@link #HOLD_MS} (haptic cue; lifting without moving invokes
         *  {@link #holdRelease}, dragging orbits the camera instead). Its lift is then no tap and no click. */
        default void hold(float x, float y) {}
        /** A held camera-area finger lifted without moving: opens the 3D viewport's right-click context menu. */
        default void holdRelease(float x, float y) {}
        /** The pointer to where a tool's or grip's finger landed, no button (a handle lights up under it first). */
        default void hover(float x, float y) {}
    }

    public static final class Rect {
        public final float x, y, w, h;
        public Rect(float x, float y, float w, float h) { this.x = x; this.y = y; this.w = w; this.h = h; }
        public boolean contains(float px, float py) {
            return w > 0 && h > 0 && px >= x && py >= y && px <= x + w && py <= y + h;
        }
    }

    /** A small control of a plugin (Moon Animator's timeline handles and zoom slider) and its larger invisible touch
     *  zone, in game coordinates: a finger landing in the zone presses the control's nearest point instead, and its
     *  drag keeps that offset, so the control follows the finger as if it had landed on it. */
    public static final class Snap {
        public final Rect control, zone;
        public Snap(Rect control, Rect zone) { this.control = control; this.zone = zone; }
    }

    private static final int NONE = 0, MOVE = 1, LOOK = 2, JUMP = 3, RAW = 4, IGNORE = 5, PENDING = 6;
    private static final class Finger {
        int role;
        float startX, startY, x, y;
        boolean moved, held;
        /** Landed in the editor's camera stick area: a tap there is a click on what is under it, and the finger
         *  only becomes the stick once it moves (see {@link #begin}). */
        boolean stickWait;
        /** A snapped finger's raw contact is this far from the finger (to the control it landed near). */
        float offX, offY;
        /** Anchor for pinch detection and last meaningful motion (prevents a stationary 2nd finger from pinching). */
        float pinchStartX, pinchStartY, lastMoveX, lastMoveY;
        boolean looking;
        long downAt, beganAt, lastMoveAt;
    }
    /** A transform tool is active: one finger works the tool (raw), two fingers move the camera. */
    private boolean toolMode;
    /** How long a lone finger waits for a second one before it goes to the tool. */
    private static final long PENDING_MS = 90;
    /** In a play test Studio runs the client and the server at ~15 frames/s (emulator, 2026-11-12): 60 ms of
     *  hover was less than a frame, so the press came before Studio saw the pointer over the handle, missed it
     *  and unselected the part. There both waits are about three frames (slowStudio). */
    private static final long SLOW_PENDING_MS = 240, SLOW_HOVER_MS = 200;
    private long pendingMs = PENDING_MS, hoverMs = HOVER_MS;
    /** At least this long between the pointer arriving and the press: some handles (ArcHandles) only take a press
     *  on a handle the pointer is already over, which Studio learns on its next frame. */
    private static final long HOVER_MS = 60;
    /** After a tool press, how long its moves wait: Studio must see the press before the drag (a
     *  press and a jump in the same instant grabbed a handle late, or missed it). */
    private static final long PRESS_SETTLE_MS = 40;
    /** How long a lone camera finger stays still to be a hold rather than a tap. */
    private static final long HOLD_MS = 450;
    /** Travel (dp) required from BOTH LOOK fingers before a 2-finger gesture locks into pinch-to-zoom. */
    private static final float PINCH_MOVE_DP = 10f;
    /** Minimum smaller/larger travel ratio between the two LOOK fingers to count as a pinch (blocks slow thumb drift). */
    private static final float PINCH_BALANCE = 0.25f;
    /** Idle pause (ms) after which a resting finger's pinch anchor resets so slow drift never triggers pinch. */
    private static final long PINCH_IDLE_MS = 250;
    private final android.os.Handler timer = new android.os.Handler(android.os.Looper.getMainLooper());
    private final Finger[] fingers = new Finger[32];
    private final Sink sink;
    private Rect stick, jump;
    private Rect[] blocks = new Rect[0];
    private float scale = 1, moveX, moveY, span;
    private boolean pinching;
    /** PlayerModule's size factor: 2 when the game screen's shorter side is over 500 units, else 1. */
    private float unit = 1;
    private float screenWidth, screenHeight;
    /** Counts stick touches, so the drawn stick can tell a new touch from a continued one. */
    private int stickTouches;
    private int moveId = -1, rawId = -1;
    private boolean lastJump, lastActive, rawStick, dynamicStick;
    private boolean protectStickBlocks;

    /** Editor buttons remain clickable even when the dynamic stick's touch region overlaps them. */
    public void protectStickBlocks(boolean protect) { protectStickBlocks = protect; }
    private float lastMoveX, lastMoveY, lastStickX, lastStickY;
    private boolean lastStickActive;
    private long lastTapAt;
    private float lastTapX, lastTapY;

    public StudioControls(Sink sink) { this.sink = sink; }

    /** {@code dynamic}: the stick rectangle is a region, and the stick centres where the finger lands.
     *  Refresh hit regions for new fingers without dropping held ones. The owner cancels when the input
     *  space or session changes; a tooltip moving during a tool drag is not a new gesture. */
    public void layout(Rect stick, Rect jump, Rect[] blocks, float scale, boolean dynamic) {
        this.stick = stick;
        this.jump = jump;
        this.blocks = blocks;
        this.scale = Math.max(0.01f, scale);
        this.dynamicStick = dynamic;
    }

    /** Where the game's dynamic stick rests ({cx, cy, w, h}, from its ThumbstickStart), or null. */
    private float[] rest;
    public void rest(float[] r) { rest = r; }

    /** The game screen in game units (PlayerModule sizes its sticks from it). */
    public void screen(float width, float height) {
        unit = Math.min(width, height) > 500 ? 2 : 1;
        screenWidth = width;
        screenHeight = height;
    }

    /** The editor draws the stick on Android. Use the same fractional units as its
     * Luau pad for both the ring and travel distance when the view is enlarged. */
    public void editorScreen(float width, float height) {
        screen(width, height);
        unit = Math.min(2f, scale);
    }

    /** Other plugins' 3D handles on screen: a finger starting on one works it as with a transform tool. */
    private Rect[] grips = new Rect[0];
    /** Updated as the camera moves (unlike {@link #layout}, nothing held is let go). */
    public void grips(Rect[] grips) { this.grips = grips != null ? grips : new Rect[0]; }
    private Snap[] snaps = new Snap[0];
    public void snaps(Snap[] snaps) { this.snaps = snaps != null ? snaps : new Snap[0]; }

    /** The control whose zone holds (x, y), the nearest one where zones overlap (then the smaller), or null. */
    private Snap snapAt(float x, float y) {
        Snap best = null;
        double bestDistance = Double.MAX_VALUE, bestArea = Double.MAX_VALUE;
        for (Snap s : snaps) {
            if (!s.zone.contains(x, y)) continue;
            Rect c = s.control;
            double dx = Math.max(0, Math.max(c.x - x, x - (c.x + c.w))), dy = Math.max(0, Math.max(c.y - y, y - (c.y + c.h)));
            double distance = Math.hypot(dx, dy), area = (double) c.w * c.h;
            if (distance < bestDistance || (distance == bestDistance && area < bestArea)) {
                best = s;
                bestDistance = distance;
                bestArea = area;
            }
        }
        return best;
    }

    /** Where in C a finger at V presses: V kept inside the control, a pixel in from its edges. */
    private static float inside(float v, float start, float size) {
        return size <= 2 ? start + size / 2 : Math.max(start + 1, Math.min(start + size - 1, v));
    }

    /** The raw contact is a tool's or a grip's (a second finger then never turns the camera under the drag). */
    private boolean toolRaw;

    private boolean onGrip(float x, float y) {
        for (Rect grip : grips) if (grip.contains(x, y)) return true;
        return false;
    }

    /** Pass stick touches through as the real contact instead of keys (unused: it costs the one finger). */
    /** Studio is slow to see the pointer (a play test): a tool's press waits longer after the pointer arrives. */
    public void slowStudio(boolean slow) {
        pendingMs = slow ? SLOW_PENDING_MS : PENDING_MS;
        hoverMs = slow ? SLOW_HOVER_MS : HOVER_MS;
    }

    public void toolMode(boolean on) {
        if (on != toolMode) cancel();
        toolMode = on;
    }

    public void nativeStick(boolean raw) {
        if (raw != rawStick) cancel();
        rawStick = raw;
    }

    private boolean valid(int id) { return id >= 0 && id < fingers.length; }

    public void begin(int id, float x, float y) {
        if (!valid(id)) return;
        if (fingers[id] != null) end(id, fingers[id].x, fingers[id].y, true);
        Finger finger = new Finger();
        finger.x = finger.startX = finger.pinchStartX = finger.lastMoveX = x;
        finger.y = finger.startY = finger.pinchStartY = finger.lastMoveY = y;
        finger.lastMoveAt = android.os.SystemClock.uptimeMillis();
        boolean blocked = false;
        if (protectStickBlocks) for (Rect block : blocks) if (block.contains(x, y)) { blocked = true; break; }
        Snap snap = rawId < 0 ? snapAt(x, y) : null;
        if (snap != null) {
            // Near a small plugin control (before the stick and the blocks: its zone lies over both): that control,
            // pressed at its nearest point.
            finger.role = RAW;
            finger.offX = inside(x, snap.control.x, snap.control.w) - x;
            finger.offY = inside(y, snap.control.y, snap.control.h) - y;
        } else if (protectStickBlocks && !rawStick && stick != null && stick.contains(x, y) && !blocked && moveId < 0
                && !onGrip(x, y)) {
            // The editor's camera stick covers the lower-left of the view, over parts and plugin buttons. A finger
            // landing there waits as a camera-area finger: lifted without moving it is a tap (that click, on what
            // is under it); moved, it becomes the stick, centred where it landed (move()). No hold (shift-click)
            // there: a thumb resting before it drags is not a selection. A 3D handle there (a grip: Studio's or a plugin's,
            // Moon Animator's rotate balls) is the handle's, as anywhere in the view, not the stick's.
            finger.role = LOOK;
            finger.stickWait = true;
            finger.downAt = android.os.SystemClock.uptimeMillis();
        } else if (!(protectStickBlocks && !rawStick)   // (the editor's stick: only through the branch above)
                && stick != null && stick.contains(x, y) && !blocked && moveId < 0 && !(rawStick && rawId >= 0)) {
            if (rawStick) finger.role = RAW;
            else { finger.role = MOVE; moveId = id; stickTouches++; }
        } else if (jump != null && jump.contains(x, y)) {
            finger.role = JUMP;
        } else {
            finger.role = LOOK;
            for (Rect block : blocks) if (block.contains(x, y)) {
                finger.role = rawId < 0 ? RAW : IGNORE;
                break;
            }
            // (A second finger off the grips still joins a grip's finger: both are then the camera.)
            if (finger.role == LOOK && !finger.stickWait
                    && (toolMode || onGrip(x, y) || pendingFinger() >= 0 || (rawId >= 0 && toolRaw))) {
                int pending = pendingFinger();
                if (pending >= 0) {
                    // Second finger in time: both are the camera; the tool never saw the first.
                    fingers[pending].role = LOOK;
                    fingers[pending].moved = true;
                    finger.moved = true;
                } else if (rawId >= 0 || lookFingers() > 0) {
                    finger.role = rawId >= 0 ? IGNORE : LOOK;   // a tool drag in progress keeps its finger
                    finger.moved = true;
                } else {
                    finger.role = PENDING;
                    finger.downAt = android.os.SystemClock.uptimeMillis();
                    sink.hover(x, y);
                    // A finger held still on a handle presses it on time, not at its first move.
                    final Finger held = finger;
                    timer.postDelayed(() -> {
                        if (valid(id) && fingers[id] == held && held.role == PENDING) toTool(id, held);
                    }, pendingMs);
                }
            }
        }
        fingers[id] = finger;
        if (finger.role == LOOK && !finger.stickWait && !finger.moved && lookFingers() == 1 && rawId < 0) {
            final Finger still = finger;
            timer.postDelayed(() -> {
                if (valid(id) && fingers[id] == still && still.role == LOOK && !still.moved
                        && lookFingers() == 1 && rawId < 0) {
                    still.held = true;
                    sink.hold(still.x, still.y);
                }
            }, HOLD_MS);
        }
        if (finger.role == RAW) {
            rawId = id;
            sink.raw(TouchContactState.BEGIN, id, x + finger.offX, y + finger.offY);
        } else if (finger.role == MOVE) {
            moveStick(x, y);
        }
        float nextSpan = spread();
        if (nextSpan > 0 && span == 0) resetPinchAnchors(false);
        else if (nextSpan == 0) pinching = false;
        span = nextSpan;
        if (span > 0) for (Finger f : fingers) if (f != null && f.role == LOOK && !f.stickWait) f.moved = true;
        state();
    }

    public void move(int id, float x, float y) {
        if (!valid(id) || fingers[id] == null) return;
        Finger f = fingers[id];
        float dx = x - f.x, dy = y - f.y;
        long now = android.os.SystemClock.uptimeMillis();
        long held = now - f.downAt;
        if (f.role == PENDING && held >= hoverMs
                && (Math.hypot(x - f.startX, y - f.startY) / scale > 6 || held > pendingMs))
            toTool(id, f);
        if (Math.hypot(x - f.lastMoveX, y - f.lastMoveY) / scale >= 2f) {
            if (!pinching && now - f.lastMoveAt > PINCH_IDLE_MS) {
                f.pinchStartX = f.lastMoveX;
                f.pinchStartY = f.lastMoveY;
            }
            f.lastMoveX = x;
            f.lastMoveY = y;
            f.lastMoveAt = now;
        }
        f.x = x; f.y = y;
        if (f.stickWait && !f.moved && Math.hypot(x - f.startX, y - f.startY) / scale > 4) {
            // A meaningful drag from the stick area: the stick, from where the finger landed (never a camera look).
            f.stickWait = false;
            if (moveId < 0 && rawId < 0) {
                f.role = MOVE;
                moveId = id;
                stickTouches++;
            } else {
                f.role = IGNORE;
            }
        }
        if (Math.hypot(x - f.startX, y - f.startY) / scale > 4) f.moved = true;
        if (f.role == MOVE) {
            moveStick(x, y);
            state();
        } else if (f.role == RAW) {
            if (now - f.beganAt >= PRESS_SETTLE_MS)
                sink.raw(TouchContactState.UPDATE, id, x + f.offX, y + f.offY);
        } else if (f.role == LOOK && !f.stickWait) {   // (a stick-area finger still waiting turns nothing)
            Finger other = otherLook(id);
            float next = other != null ? Math.max(1, (float) Math.hypot(other.x - f.x, other.y - f.y)) : 0;
            if (next > 0) {
                if (pinching && now - other.lastMoveAt > PINCH_IDLE_MS && (dx != 0 || dy != 0)) {
                    resetPinchAnchors(true);
                    span = next;
                    return;
                }
                if (!pinching) {
                    float travelF = (float) Math.hypot(f.x - f.pinchStartX, f.y - f.pinchStartY) / scale;
                    float travelO = (float) Math.hypot(other.x - other.pinchStartX, other.y - other.pinchStartY) / scale;
                    boolean fActive = travelF > PINCH_MOVE_DP && now - f.lastMoveAt <= PINCH_IDLE_MS;
                    boolean otherActive = travelO > PINCH_MOVE_DP && now - other.lastMoveAt <= PINCH_IDLE_MS;
                    boolean balanced = Math.min(travelF, travelO) >= Math.max(travelF, travelO) * PINCH_BALANCE;
                    if (fActive && otherActive && balanced) {
                        pinching = true;
                    } else {
                        span = next;
                        boolean otherIdle = now - other.lastMoveAt > PINCH_IDLE_MS;
                        boolean otherStationary = travelO <= PINCH_MOVE_DP * 0.5f || travelF > PINCH_MOVE_DP * 2f
                                || otherIdle;
                        if ((f.looking || (travelF > PINCH_MOVE_DP && otherStationary)) && (dx != 0 || dy != 0)) {
                            f.looking = true;
                            sink.look(dx / scale, dy / scale);
                        }
                        if (otherIdle) {
                            f.pinchStartX = f.x; f.pinchStartY = f.y;
                            other.pinchStartX = other.x; other.pinchStartY = other.y;
                        }
                        return;
                    }
                }
                if (span > 0) sink.zoom((float) Math.max(-0.25, Math.min(0.25, Math.log(next / span))));
                span = next;
                // With a tool on, two fingers also turn the camera (half of each finger's move: the midpoint).
                if (toolMode && (dx != 0 || dy != 0)) sink.look(dx / scale / 2, dy / scale / 2);
            } else if (f.moved && (dx != 0 || dy != 0)) {
                f.looking = true;
                sink.look(dx / scale, dy / scale);
            }
        }
    }

    private void resetPinchAnchors(boolean clearLooking) {
        pinching = false;
        long now = android.os.SystemClock.uptimeMillis();
        for (Finger f : fingers) {
            if (f != null && f.role == LOOK && !f.stickWait) {
                f.pinchStartX = f.lastMoveX = f.x;
                f.pinchStartY = f.lastMoveY = f.y;
                f.lastMoveAt = now;
                if (clearLooking) f.looking = false;
            }
        }
    }

    private Finger otherLook(int id) {
        for (int i = 0; i < fingers.length; i++)
            if (i != id && fingers[i] != null && fingers[i].role == LOOK && !fingers[i].stickWait)
                return fingers[i];
        return null;
    }

    /** The distance between the two camera fingers of a pinch, or 0. A finger waiting in the stick area is not one:
     *  with a finger turning the camera, a thumb put on the stick zoomed instead of moving. */
    private float spread() {
        Finger first = null;
        for (Finger f : fingers) if (f != null && f.role == LOOK && !f.stickWait) {
            if (first == null) first = f;
            else return Math.max(1, (float) Math.hypot(first.x - f.x, first.y - f.y));
        }
        return 0;
    }

    // PlayerModule's sticks, 1:1. DynamicThumbstick: centred where the finger lands, a 2-unit dead
    // zone, full speed at 20 units (both doubled on big screens). TouchThumbstick: recentred on the
    // finger too, the offset over half the stick's size, a 0.05 dead zone rescaled to 0..1.
    private void moveStick(float x, float y) {
        Finger f = moveId >= 0 ? fingers[moveId] : null;
        float cx = f != null ? f.startX : stick.x + stick.w / 2, cy = f != null ? f.startY : stick.y + stick.h / 2;
        float dx = x - cx, dy = y - cy, length = (float) Math.hypot(dx, dy), magnitude;
        if (dynamicStick) {
            magnitude = length < 2 * unit ? 0 : Math.min(1, length / (20 * unit));
        } else {
            float v = length / Math.max(1, stick.w / 2);
            magnitude = v < 0.05f ? 0 : Math.min(1, (v - 0.05f) / 0.95f);
        }
        if (magnitude == 0) moveX = moveY = 0;
        else { moveX = dx / length * magnitude; moveY = dy / length * magnitude; }
    }

    public void end(int id, float x, float y, boolean cancelled) {
        if (!valid(id) || fingers[id] == null) return;
        Finger f = fingers[id];
        if (f.role == PENDING) {
            if (cancelled) { fingers[id] = null; return; }
            long wait = hoverMs - (android.os.SystemClock.uptimeMillis() - f.downAt);
            if (wait > 0) {
                // A quick tap: its click once the pointer has been over it long enough (a handle under it).
                fingers[id] = null;
                timer.postDelayed(() -> {
                    if (rawId >= 0) return;
                    sink.raw(TouchContactState.BEGIN, id, f.startX, f.startY);
                    sink.raw(TouchContactState.END, id, f.startX, f.startY);
                }, wait);
                span = spread();
                if (span == 0) pinching = false;
                state();
                return;
            }
            toTool(id, f);   // a quick tap: the tool's click
        }
        if (f.role == MOVE) { moveId = -1; moveX = moveY = 0; }
        if (f.role == RAW) {
            if (f.x != x || f.y != y || android.os.SystemClock.uptimeMillis() - f.beganAt < PRESS_SETTLE_MS)
                sink.raw(TouchContactState.UPDATE, id, x + f.offX, y + f.offY);   // where the finger really lifted
            sink.raw(TouchContactState.END, id, x + f.offX, y + f.offY);
            rawId = -1;
            toolRaw = false;
        } else if (f.role == LOOK && !f.moved && f.held && !cancelled && rawId < 0 && !active2(id)) {
            sink.holdRelease(x, y);
        } else if (f.role == LOOK && !f.moved && !f.held && !cancelled && rawId < 0 && !active2(id)
                && !(f.stickWait && android.os.SystemClock.uptimeMillis() - f.downAt > HOLD_MS)) {
            long now = android.os.SystemClock.uptimeMillis();
            if (now - lastTapAt < 350 && Math.hypot(x - lastTapX, y - lastTapY) / scale < 30) {
                lastTapAt = 0;
                sink.doubleTap(x, y);
            } else {
                // A stationary camera-area finger is still a click/select, not a drag.
                lastTapAt = now;
                lastTapX = x;
                lastTapY = y;
                sink.tap(x, y);
                // The pointer first, the click a moment later (as a tool's quick tap): a plugin that reads the mouse's
                // Hit on its click (Studio's Comments pinning a comment) saw where the pointer was before, so a tap
                // anywhere new did nothing and only a second tap on the same spot worked.
                sink.hover(x, y);
                timer.postDelayed(() -> {
                    if (rawId >= 0) return;
                    sink.raw(TouchContactState.BEGIN, id, x, y);
                    sink.raw(TouchContactState.END, id, x, y);
                }, hoverMs);
            }
        }
        fingers[id] = null;
        span = spread();
        if (span == 0) pinching = false;
        state();
    }

    /** Missing IDs, focus loss and cancellation release only what this router owns. */
    public void retain(int mask) {
        for (int i = 0; i < fingers.length; i++)
            if (fingers[i] != null && (mask & (1 << i)) == 0) end(i, fingers[i].x, fingers[i].y, true);
    }

    public void cancel() { retain(0); }

    private int pendingFinger() {
        for (int i = 0; i < fingers.length; i++) if (fingers[i] != null && fingers[i].role == PENDING) return i;
        return -1;
    }

    private int lookFingers() {
        int n = 0;
        for (Finger f : fingers) if (f != null && f.role == LOOK && !f.stickWait) n++;
        return n;
    }

    /** The waiting finger was not the start of a camera gesture: it goes to the tool, from where it landed. */
    private void toTool(int id, Finger f) {
        if (rawId >= 0) { f.role = IGNORE; return; }
        f.role = RAW;
        rawId = id;
        toolRaw = true;
        f.beganAt = android.os.SystemClock.uptimeMillis();
        sink.raw(TouchContactState.BEGIN, id, f.startX, f.startY);   // its moves follow after PRESS_SETTLE_MS
        timer.postDelayed(() -> {   // catch up with a finger that moved during the wait, then stopped
            if (fingers[id] == f && f.role == RAW && (f.x != f.startX || f.y != f.startY))
                sink.raw(TouchContactState.UPDATE, id, f.x, f.y);
        }, PRESS_SETTLE_MS);
    }

    /** Another finger is down besides {@code id} (a pinch's lift is not a tap). */
    private boolean active2(int id) {
        for (int i = 0; i < fingers.length; i++) if (i != id && fingers[i] != null) return true;
        return false;
    }

    // What the app's drawn stick and jump button show (TouchVisuals), in game coordinates.
    public Rect stickRect() { return stick; }
    public Rect jumpRect() { return jump; }
    public boolean dynamicStick() { return dynamicStick; }
    public float scale() { return scale; }
    public float unit() { return unit; }
    public float screenWidth() { return screenWidth; }
    public float screenHeight() { return screenHeight; }
    public int stickTouches() { return stickTouches; }
    /**
     * {centreX, centreY, knobX, knobY, ringDiameter, knobDiameter} while the stick finger is down, else
     * null. Dynamic: a 74-unit ring with a 36-unit knob that follows the finger freely; classic: the
     * stick's own size, its knob (half of it) held within half the size.
     */
    public float[] stickTouch() {
        Finger f = moveId >= 0 ? fingers[moveId] : null;
        if (f == null || stick == null) return null;
        float cx = f.startX, cy = f.startY, dx = f.x - cx, dy = f.y - cy;
        if (dynamicStick) return new float[] {cx, cy, f.x, f.y, 74 * unit, 36 * unit};
        float max = stick.w / 2, length = (float) Math.hypot(dx, dy);
        if (length > max) { dx *= max / length; dy *= max / length; }
        return new float[] {cx, cy, cx + dx, cy + dy, stick.w, stick.w / 2};
    }

    /** The dynamic stick's resting ring: DynamicThumbstick's start image, at 3.3 / 2.8 ring sizes in. */
    public float[] stickRest() {
        if (stick == null) return null;
        if (!dynamicStick) return new float[] {stick.x + stick.w / 2, stick.y + stick.h / 2, stick.w, stick.w / 2};
        if (rest != null && rest[2] > 0) return new float[] {rest[0], rest[1], rest[2], rest[2] * 36 / 74};
        // Roblox's default: 66 units in from the screen's left edge and 56 up from its bottom, wherever the
        // stick region is (the editor's pad is smaller than the game's). Without a screen size, the region's.
        float bottom = screenHeight > 0 ? screenHeight : stick.y + stick.h;
        float left = stick.x > 40 ? stick.x : 0;
        return new float[] {left + 66 * unit, bottom - 56 * unit, 74 * unit, 36 * unit};
    }

    public boolean jumpDown() {
        for (Finger f : fingers) if (f != null && f.role == JUMP) return true;
        return false;
    }

    public boolean active() {
        for (Finger f : fingers) if (f != null) return true;
        return false;
    }

    private void state() {
        boolean jumpDown = false, active = active();
        for (Finger f : fingers) if (f != null && f.role == JUMP) jumpDown = true;
        Finger stick = moveId >= 0 ? fingers[moveId] : null;
        float stickX = stick != null ? stick.x : 0, stickY = stick != null ? stick.y : 0;
        boolean stickActive = stick != null;
        if (moveX != lastMoveX || moveY != lastMoveY || jumpDown != lastJump || active != lastActive
                || stickActive != lastStickActive
                || (stickActive && (stickX != lastStickX || stickY != lastStickY))) {
            lastMoveX = moveX; lastMoveY = moveY; lastJump = jumpDown; lastActive = active;
            lastStickX = stickX; lastStickY = stickY; lastStickActive = stickActive;
            sink.state(moveX, moveY, jumpDown, active, stickX, stickY, stickActive);
        }
    }
}

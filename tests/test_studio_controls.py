"""Exercise the real finger router, including layouts refreshed during a held drag."""
import os
from pathlib import Path
import shutil
import subprocess
import tempfile
import unittest


ROOT = Path(__file__).resolve().parents[1]
SOURCE = ROOT / 'lorie/src/main/java/com/termux/x11/input'
LOOPER = '''package android.os;
public class Looper {
    private static final Looper MAIN = new Looper();
    public static Looper getMainLooper() { return MAIN; }
}
'''
CLOCK = '''package android.os;
public class SystemClock {
    public static long now = 10000;
    public static long uptimeMillis() { return now; }
}
'''
HANDLER = '''package android.os;
import java.util.PriorityQueue;
public class Handler {
    private static long sequence;
    private static class Task implements Comparable<Task> {
        long at, order;
        Runnable runnable;
        Task(long at, Runnable runnable) { this.at = at; this.runnable = runnable; order = sequence++; }
        public int compareTo(Task other) {
            int time = Long.compare(at, other.at);
            return time != 0 ? time : Long.compare(order, other.order);
        }
    }
    private static final PriorityQueue<Task> tasks = new PriorityQueue<>();
    public Handler(Looper looper) {}
    public boolean postDelayed(Runnable runnable, long delay) {
        tasks.add(new Task(SystemClock.now + delay, runnable));
        return true;
    }
    public static void advance(long milliseconds) {
        long until = SystemClock.now + milliseconds;
        while (!tasks.isEmpty() && tasks.peek().at <= until) {
            Task next = tasks.remove();
            SystemClock.now = next.at;
            next.runnable.run();
        }
        SystemClock.now = until;
    }
}
'''
HARNESS = r'''
import android.os.Handler;
import com.termux.x11.input.StudioControls;
import com.termux.x11.input.TouchContactState;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

public class StudioControlsTest implements StudioControls.Sink {
    final List<String> events = new ArrayList<>();
    final StudioControls controls = new StudioControls(this);
    int looks, zooms, hovers, taps;
    public void state(float x, float y, boolean jump, boolean active,
                      float stickX, float stickY, boolean stickActive) {}
    public void look(float x, float y) { looks++; }
    public void zoom(float amount) { zooms++; }
    public void doubleTap(float x, float y) {}
    public void tap(float x, float y) { taps++; }
    public void hover(float x, float y) { hovers++; }
    public void raw(int action, int id, float x, float y) {
        events.add(action + ":" + id + ":" + Math.round(x) + ":" + Math.round(y));
    }
    void layout(boolean refreshed) {
        controls.layout(new StudioControls.Rect(0, 800, 150, 200), null,
                refreshed ? new StudioControls.Rect[] {new StudioControls.Rect(700, 20, 40, 40)}
                          : new StudioControls.Rect[0], 1, true);
        controls.screen(1000, 1000);
    }
    void startTool() {
        layout(false);
        controls.toolMode(true);
        controls.begin(7, 500, 500);
        Handler.advance(130);
        controls.move(7, 520, 500);
        expect("18:7:500:500", "19:7:520:500");
    }
    void expect(String... expected) {
        if (!events.equals(Arrays.asList(expected)))
            throw new AssertionError("expected " + Arrays.toString(expected) + ", got " + events);
    }
    void held() {
        if (!controls.active()) throw new AssertionError("finger released before Android's UP");
    }
    public static void main(String[] args) {
        StudioControlsTest test = new StudioControlsTest();
        StudioControls c = test.controls;
        switch (args[0]) {
            case "editor_scale":
                for (float fraction : new float[] {0.1f, 0.22f, 0.5f, 1f}) {
                    c.layout(new StudioControls.Rect(0, 0, 100, 100), null,
                            new StudioControls.Rect[0], 2 * fraction, true);
                    c.editorScreen(1080 * fraction, 1610 * fraction);
                    if (Math.abs(c.stickRest()[2] / fraction - 148) > 0.01f)
                        throw new AssertionError("editor ring changed with resolution");
                }
                c.screen(242, 353);
                if (c.unit() != 1) throw new AssertionError("game inherited editor scale");
                break;
            case "layout_drag":
                test.startTool();
                test.layout(true);
                test.held();
                c.move(7, 560, 500);
                c.end(7, 580, 500, false);
                test.expect("18:7:500:500", "19:7:520:500", "19:7:560:500",
                            "19:7:580:500", "20:7:580:500");
                break;
            case "layout_pending":
                test.layout(false);
                c.toolMode(true);
                c.begin(7, 500, 500);
                Handler.advance(30);
                test.layout(true);
                Handler.advance(100);
                test.held();
                test.expect("18:7:500:500");
                c.end(7, 500, 500, false);
                test.expect("18:7:500:500", "20:7:500:500");
                break;
            case "layout_camera":
                test.layout(false);
                c.begin(7, 500, 500);
                c.move(7, 530, 500);
                test.layout(true);
                c.move(7, 550, 500);
                test.held();
                if (test.looks != 2) throw new AssertionError("camera finger lost on layout refresh");
                test.expect();
                break;
            case "layout_stick":
                test.layout(false);
                c.begin(7, 60, 900);
                c.move(7, 80, 900);
                test.layout(true);
                test.held();
                if (c.stickTouch() == null) throw new AssertionError("stick lost on layout refresh");
                test.expect();
                break;
            case "same_transport":
                test.startTool();
                c.nativeStick(false);
                test.held();
                test.expect("18:7:500:500", "19:7:520:500");
                break;
            case "changed_transport":
                test.startTool();
                c.nativeStick(true);
                test.expect("18:7:500:500", "19:7:520:500", "20:7:520:500");
                if (c.active()) throw new AssertionError("transport change must cancel old contact");
                break;
            case "changed_tool":
                test.startTool();
                c.toolMode(false);
                test.expect("18:7:500:500", "19:7:520:500", "20:7:520:500");
                if (c.active()) throw new AssertionError("tool mode change must cancel old contact");
                break;
            case "cancel":
                test.startTool();
                test.layout(true);
                c.cancel();
                c.cancel();
                c.move(7, 580, 500);
                Handler.advance(1000);
                test.expect("18:7:500:500", "19:7:520:500", "20:7:520:500");
                break;
            case "new_hit_regions":
                test.layout(false);
                c.toolMode(true);
                test.layout(true);
                c.begin(7, 710, 30);
                test.expect("18:7:710:30"); // new button presses immediately, no tool hover delay
                c.end(7, 710, 30, false);
                break;
            case "grip_vs_camera":
                test.layout(false);
                c.toolMode(false);
                c.grips(new StudioControls.Rect[] {new StudioControls.Rect(400, 400, 80, 80)});
                // Dragging off a handle rotates the camera (no box selection) while the stick still moves.
                c.begin(1, 200, 200);
                c.begin(2, 60, 900);
                c.move(1, 260, 220);
                c.move(2, 90, 900);
                if (test.looks == 0 || c.stickTouch() == null)
                    throw new AssertionError("off-handle drag must rotate and move camera");
                test.expect();
                c.end(1, 260, 220, false);
                c.end(2, 90, 900, false);
                // Dragging on a handle drags it as raw mouse input, never turning the camera.
                int looksBefore = test.looks;
                c.begin(3, 430, 430);
                Handler.advance(130);
                c.move(3, 500, 430);
                c.end(3, 520, 430, false);
                if (test.hovers != 1 || test.looks != looksBefore || test.taps != 0)
                    throw new AssertionError("on-handle drag misrouted");
                test.expect("18:3:430:430", "19:3:500:430", "19:3:520:430", "20:3:520:430");
                // Quick tap on a handle does not trigger tap() (would unselect); tap off a handle does.
                c.begin(4, 430, 430);
                Handler.advance(20);
                c.end(4, 430, 430, false);
                Handler.advance(100);
                if (test.taps != 0) throw new AssertionError("handle tap must not emit tap()");
                c.begin(5, 200, 200);
                c.end(5, 200, 200, false);
                if (test.taps != 1) throw new AssertionError("off-handle tap must emit tap()");
                break;
            case "box_select":
                test.layout(false);
                c.toolMode(true);
                // One finger drags a selection box anywhere on the viewport.
                c.begin(1, 200, 200);
                Handler.advance(130);
                c.move(1, 350, 350);
                c.end(1, 350, 350, false);
                if (test.looks != 0) throw new AssertionError("box select drag must not turn camera");
                test.expect("18:1:200:200", "19:1:350:350", "20:1:350:350");
                // Two fingers still turn and zoom the camera in Box Select mode without starting a box.
                test.events.clear();
                c.begin(2, 200, 200);
                Handler.advance(20);
                c.begin(3, 300, 200);
                c.move(2, 220, 210);
                c.move(3, 360, 210);
                c.end(2, 220, 210, false);
                c.end(3, 360, 210, false);
                if (test.looks == 0 || test.zooms == 0)
                    throw new AssertionError("two fingers in box select must turn and zoom camera");
                test.expect();
                break;
            case "stationary_second_while_rotating":
                test.layout(false);
                c.toolMode(false);
                c.begin(1, 600, 400);
                c.move(1, 630, 400);
                if (test.looks != 1) throw new AssertionError("initial look failed");
                // Second finger lands stationary outside the stick box, with small jitter.
                c.begin(2, 200, 400);
                for (int step = 1; step <= 10; step++) {
                    Handler.advance(16);
                    c.move(1, 630 + step * 15, 400);
                    c.move(2, 200 + (step % 2 == 0 ? 3 : -2), 400 + (step % 3 == 0 ? 2 : 0));
                }
                if (test.looks != 11 || test.zooms != 0)
                    throw new AssertionError("stationary 2nd finger hijacked rotation: looks="
                            + test.looks + " zooms=" + test.zooms);
                break;
            case "stationary_second_first_then_rotate":
                test.layout(false);
                c.toolMode(false);
                c.begin(2, 200, 400);
                Handler.advance(20);
                c.begin(1, 600, 400);
                for (int step = 1; step <= 10; step++) {
                    Handler.advance(16);
                    c.move(1, 600 + step * 5, 400);
                    c.move(2, 200, 400);
                }
                if (test.looks == 0 || test.zooms != 0)
                    throw new AssertionError("rotation blocked by stationary 1st finger: looks="
                            + test.looks + " zooms=" + test.zooms);
                break;
            case "slow_drift_second_no_pinch":
                test.layout(false);
                c.toolMode(false);
                c.begin(1, 600, 400);
                c.move(1, 620, 400);
                c.begin(2, 200, 400);
                for (int step = 1; step <= 16; step++) {
                    Handler.advance(45);
                    c.move(1, 620 + step * 15, 400);
                    if (step % 4 == 0) c.move(2, 200 + (step / 4) * 3, 400);
                }
                if (test.zooms != 0 || test.looks < 15)
                    throw new AssertionError("slow thumb drift hijacked rotation: looks="
                            + test.looks + " zooms=" + test.zooms);
                break;
            case "real_pinch_both_moving":
                test.layout(false);
                c.toolMode(false);
                c.begin(1, 400, 400);
                c.begin(2, 600, 400);
                for (int step = 1; step <= 8; step++) {
                    Handler.advance(16);
                    c.move(1, 400 - step * 3, 400);
                    c.move(2, 600 + step * 3, 400);
                }
                if (test.zooms == 0 || test.looks != 0)
                    throw new AssertionError("real pinch misrouted: looks="
                            + test.looks + " zooms=" + test.zooms);
                break;
            case "stationary_pinch_unlatch":
                test.layout(false);
                c.toolMode(false);
                c.begin(1, 600, 400);
                c.move(1, 620, 400);
                c.begin(2, 200, 400);
                // Rotate for >300ms while finger 2 stays still.
                for (int step = 1; step <= 10; step++) {
                    Handler.advance(35);
                    c.move(1, 620 + step * 10, 400);
                }
                if (test.looks <= 1 || test.zooms != 0)
                    throw new AssertionError("expected pure look before pinch: looks="
                            + test.looks + " zooms=" + test.zooms);
                // Now both fingers genuinely move apart to pinch.
                for (int step = 1; step <= 6; step++) {
                    Handler.advance(16);
                    c.move(1, 720 + step * 5, 400);
                    c.move(2, 200 - step * 5, 400);
                }
                if (test.zooms == 0)
                    throw new AssertionError("expected transition into pinch zoom");
                // Now finger 2 stops moving completely (>250ms) while finger 1 keeps rotating.
                int looksAfterPinch = test.looks;
                int zoomsAfterPinch = test.zooms;
                Handler.advance(280);
                for (int step = 1; step <= 6; step++) {
                    Handler.advance(16);
                    c.move(1, 750 + step * 8, 400);
                }
                if (test.looks <= looksAfterPinch || test.zooms != zoomsAfterPinch)
                    throw new AssertionError("expected pinch to unlatch when 2nd finger stops: looks="
                            + test.looks + " (was " + looksAfterPinch + "), zooms="
                            + test.zooms + " (was " + zoomsAfterPinch + ")");
                break;
            case "stick_wait_with_raw_never_pinches":
                test.layout(true);
                c.toolMode(false);
                c.protectStickBlocks(true);
                c.begin(1, 710, 30);   // on block -> RAW
                c.begin(2, 60, 900);   // in stick area -> stickWait
                c.move(2, 80, 900);    // >4dp while rawId >= 0 -> must become IGNORE, not LOOK
                c.end(1, 710, 30, false);
                c.begin(3, 500, 400);
                c.move(3, 540, 400);
                if (test.looks == 0 || test.zooms != 0)
                    throw new AssertionError("stickWait finger leaked into pinch: looks="
                            + test.looks + " zooms=" + test.zooms);
                break;
            default: throw new AssertionError(args[0]);
        }
    }
}
'''


class StudioControlsTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        home = os.environ.get('JAVA_HOME')
        javac = str(Path(home) / 'bin/javac') if home else shutil.which('javac')
        cls.java = str(Path(home) / 'bin/java') if home else shutil.which('java')
        if not javac or not cls.java:
            raise unittest.SkipTest('JDK required to exercise the actual Java finger router')
        cls.directory = tempfile.TemporaryDirectory()
        cls.addClassCleanup(cls.directory.cleanup)
        directory = Path(cls.directory.name)
        android = directory / 'android/os'
        android.mkdir(parents=True)
        for name, text in [('Looper', LOOPER), ('SystemClock', CLOCK), ('Handler', HANDLER)]:
            (android / f'{name}.java').write_text(text)
        harness = directory / 'StudioControlsTest.java'
        harness.write_text(HARNESS)
        subprocess.run([javac, '-d', cls.directory.name, str(SOURCE / 'TouchContactState.java'),
                        str(SOURCE / 'StudioControls.java'), str(harness),
                        *map(str, android.glob('*.java'))],
                       check=True, capture_output=True, timeout=30)

    def run_case(self, name):
        result = subprocess.run([self.java, '-cp', self.directory.name, 'StudioControlsTest', name],
                                capture_output=True, text=True, timeout=10)
        self.assertEqual(result.returncode, 0, result.stderr + result.stdout)

    def test_editor_ring_keeps_display_size(self):
        self.run_case('editor_scale')

    def test_layout_refresh_keeps_tool_drag_until_finger_lifts(self):
        self.run_case('layout_drag')

    def test_layout_refresh_keeps_pending_tool_press(self):
        self.run_case('layout_pending')

    def test_layout_refresh_keeps_camera_finger(self):
        self.run_case('layout_camera')

    def test_layout_refresh_keeps_stick_finger(self):
        self.run_case('layout_stick')

    def test_unchanged_stick_transport_does_not_release_tool(self):
        self.run_case('same_transport')

    def test_changed_stick_transport_still_releases_tool(self):
        self.run_case('changed_transport')

    def test_changed_tool_mode_still_releases_tool(self):
        self.run_case('changed_tool')

    def test_explicit_cancel_releases_once_and_ignores_late_moves(self):
        self.run_case('cancel')

    def test_new_touches_use_refreshed_hit_regions(self):
        self.run_case('new_hit_regions')

    def test_transform_tool_grips_allow_camera_drag_off_handles(self):
        self.run_case('grip_vs_camera')

    def test_box_select_tool_mode_drags_box_and_two_fingers_move_camera(self):
        self.run_case('box_select')

    def test_stationary_second_finger_does_not_hijack_camera_rotation(self):
        self.run_case('stationary_second_while_rotating')

    def test_stationary_first_finger_still_allows_second_finger_to_rotate(self):
        self.run_case('stationary_second_first_then_rotate')

    def test_slow_thumb_drift_does_not_hijack_camera_rotation(self):
        self.run_case('slow_drift_second_no_pinch')

    def test_real_two_finger_pinch_zooms_without_stray_rotation(self):
        self.run_case('real_pinch_both_moving')

    def test_stationary_rotates_then_pinches_then_unlatches_when_second_stops(self):
        self.run_case('stationary_pinch_unlatch')

    def test_stick_wait_drag_while_raw_active_never_leaks_into_pinch(self):
        self.run_case('stick_wait_with_raw_never_pinches')

    def test_out_of_viewport_pointer_down_ignored_by_camera_controls(self):
        studio_input = (ROOT / 'studio/src/main/java/player/studiodroid/input/StudioInput.java').read_text()
        self.assertIn(
            'if (action != MotionEvent.ACTION_POINTER_DOWN\n'
            '                        || (p[0] >= 0 && p[0] <= width && p[1] >= 0 && p[1] <= height))\n'
            '                    controls.begin(id, p[0], p[1]);',
            studio_input,
        )


if __name__ == '__main__':
    unittest.main()

"""Compile and exercise the actual Android-independent contact tracker with a recording sink."""
import os
from pathlib import Path
import shutil
import subprocess
import tempfile
import unittest


ROOT = Path(__file__).resolve().parents[1]
SOURCE = ROOT / 'lorie/src/main/java/com/termux/x11/input/TouchContactState.java'
HARNESS = r'''
import com.termux.x11.input.TouchContactState;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

public class TouchContactTest {
    static void expect(List<String> got, String... expected) {
        if (!got.equals(Arrays.asList(expected)))
            throw new AssertionError("expected " + Arrays.toString(expected) + ", got " + got);
    }

    public static void main(String[] args) {
        List<String> events = new ArrayList<>();
        TouchContactState t = new TouchContactState((a, id, x, y) ->
                events.add(a + ":" + id + ":" + x + ":" + y));
        switch (args[0]) {
            case "tap":
                t.begin(0, 20, 30);
                t.end(0, 21, 31);
                t.cancel();
                expect(events, "18:0:20:30", "20:0:21:31");
                break;
            case "late_move":
                t.move(0, 1, 2);
                t.begin(0, 20, 30);
                t.end(0, 21, 31);
                t.move(0, 22, 32);
                t.end(0, 22, 32);
                expect(events, "18:0:20:30", "20:0:21:31");
                break;
            case "two_fingers":
                t.begin(0, 10, 20);
                t.begin(7, 30, 40);
                t.move(0, 11, 21);
                t.move(7, 31, 41);
                t.end(0, 12, 22);
                t.retain(1 << 7);
                t.move(7, 32, 42);
                t.end(7, 33, 43);
                expect(events, "18:0:10:20", "18:7:30:40", "19:0:11:21",
                       "19:7:31:41", "20:0:12:22", "19:7:32:42", "20:7:33:43");
                break;
            case "cancel":
                t.begin(0, 10, 20);
                t.begin(31, 30, 40);
                t.move(0, 11, 21);
                t.cancel();
                t.cancel();
                expect(events, "18:0:10:20", "18:31:30:40", "19:0:11:21",
                       "20:0:11:21", "20:31:30:40");
                break;
            case "missing":
                t.begin(0, 10, 20);
                t.begin(31, 30, 40);
                t.retain(1 << 31);
                t.end(31, 31, 41);
                expect(events, "18:0:10:20", "18:31:30:40", "20:0:10:20", "20:31:31:41");
                break;
            case "reuse":
                t.begin(0, 10, 20);
                t.begin(0, 30, 40);
                t.end(0, 31, 41);
                expect(events, "18:0:10:20", "20:0:10:20", "18:0:30:40", "20:0:31:41");
                break;
            default: throw new AssertionError(args[0]);
        }
    }
}
'''


class TouchContactTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        home = os.environ.get('JAVA_HOME')
        javac = str(Path(home) / 'bin/javac') if home else shutil.which('javac')
        cls.java = str(Path(home) / 'bin/java') if home else shutil.which('java')
        if not javac or not cls.java:
            raise unittest.SkipTest('JDK required to exercise the actual Java contact tracker')
        cls.directory = tempfile.TemporaryDirectory()
        cls.addClassCleanup(cls.directory.cleanup)
        harness = Path(cls.directory.name) / 'TouchContactTest.java'
        harness.write_text(HARNESS)
        subprocess.run([javac, '-d', cls.directory.name, str(SOURCE), str(harness)],
                       check=True, capture_output=True, timeout=30)

    def run_case(self, name):
        subprocess.run([self.java, '-cp', self.directory.name, 'TouchContactTest', name],
                       check=True, capture_output=True, timeout=10)

    def test_jump_tap_has_exactly_one_release(self):
        self.run_case('tap')

    def test_late_move_cannot_resurrect_a_released_finger(self):
        self.run_case('late_move')

    def test_movement_and_look_fingers_are_independent(self):
        self.run_case('two_fingers')

    def test_cancel_releases_all_contacts_at_their_last_positions(self):
        self.run_case('cancel')

    def test_missing_contact_does_not_release_other_finger(self):
        self.run_case('missing')

    def test_reused_id_releases_old_contact_first(self):
        self.run_case('reuse')


if __name__ == '__main__':
    unittest.main()

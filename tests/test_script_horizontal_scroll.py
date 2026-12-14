import pathlib
import subprocess
import tempfile
import unittest

ROOT = pathlib.Path(__file__).resolve().parent.parent
EDITOR = ROOT / "studio/src/main/java/player/studiodroid/overlay/ScriptEditor.java"
INPUT = ROOT / "studio/src/main/java/player/studiodroid/input/StudioInput.java"


class ScriptHorizontalScrollTests(unittest.TestCase):
    def test_native_script_editor_enables_horizontal_scroll_after_input_type(self):
        text = EDITOR.read_text(encoding="utf-8")
        input_type_pos = text.index("setInputType(")
        horiz_pos = text.index("setHorizontallyScrolling(true);")
        self.assertGreater(
            horiz_pos,
            input_type_pos,
            "setHorizontallyScrolling(true) must come after setInputType(...MULTI_LINE)",
        )
        self.assertIn("setHorizontalScrollBarEnabled(true);", text)

    def test_drag_and_release_use_the_same_axis(self):
        with tempfile.TemporaryDirectory() as directory:
            harness = pathlib.Path(directory) / "PanTest.java"
            harness.write_text("""
                package player.studiodroid.input;
                class PanTest {
                    public static void main(String[] args) {
                        ScriptPan horizontal = new ScriptPan(true, -35, 12);
                        assert horizontal.along(-10, 30) == -10;
                        assert horizontal.along(500, -2500) == 500;
                        ScriptPan vertical = new ScriptPan(true, 4, 35);
                        assert vertical.along(-100, 1) == 1;
                        assert vertical.along(2300, -700) == -700;
                        assert vertical.editor && !vertical.horizontal;
                        assert vertical.pixels(-1.25f) == -1;
                        assert vertical.pixels(-1.5f) == -2;
                        assert !new ScriptPan(false, 40, 0).editor;
                        assert !new ScriptPan(false, 40, 0).horizontal;
                        assert ScriptPan.zoomSteps(200, 206, 0) == 0;
                        assert ScriptPan.zoomSteps(200, 218, 0) == 1;
                        assert ScriptPan.zoomSteps(200, 208, 1) == 1;
                        assert ScriptPan.zoomSteps(200, 200, 1) == 0;
                        assert ScriptPan.zoomSteps(200, 260, 0) == 3;
                        assert ScriptPan.zoomSteps(260, 200, 0) == -3;
                        assert ScriptPan.zoomSteps(200, 900, 0) == 8;
                        assert ScriptPan.zoomSteps(900, 200, 0) == -8;
                        assert !new ScriptPan(true, 30, 30).horizontal;
                        int total = 0;
                        for (int i = 0; i < 100; i++) total += horizontal.pixels(-0.25f);
                        assert total == -25;
                        for (int i = 0; i < 100; i++) total += horizontal.pixels(0.25f);
                        assert total == 0;
                    }
                }
            """, encoding="utf-8")
            subprocess.run(["javac", "-d", directory, INPUT.with_name("ScriptPan.java"), harness], check=True)
            subprocess.run(["java", "-ea", "-cp", directory, "player.studiodroid.input.PanTest"], check=True)

    def test_both_editor_axes_bypass_the_wheel(self):
        text = INPUT.read_text(encoding="utf-8")
        scroll = text.split("private void scrollBy(", 1)[1].split("float dy = distance;", 1)[0]
        self.assertIn("panSender.add(", scroll)
        self.assertNotIn("sendMouseWheelEvent", scroll)
        self.assertNotIn("KEYCODE_ALT_LEFT", scroll)
        self.assertIn("pan.along(scrollVelocity.getXVelocity(), scrollVelocity.getYVelocity())", text)
        self.assertIn('"scriptpan "', text)
        helper = (ROOT / "tools/studiowin/studiomenu.c").read_text()
        command = helper.split('!strncmp(cmd, "scriptpan "', 1)[1].split('!strncmp(cmd, "scrollby "', 1)[0]
        self.assertIn("qt_hscrollbar(area)", command)
        self.assertIn("qt_vscrollbar(area)", command)
        self.assertIn("if (pan.editor)", scroll)

    def test_pinch_commits_on_first_lift_without_synthetic_keys(self):
        text = INPUT.read_text(encoding="utf-8")
        touch = text.split("private void scriptTouch(", 1)[1].split("case MotionEvent.ACTION_UP:", 1)[0]
        self.assertIn("case MotionEvent.ACTION_POINTER_UP:", touch)
        self.assertIn("commitZoom(activity);", touch)
        self.assertIn('"scriptzoom "', text)
        self.assertNotIn("ctrlWheel(", text)


if __name__ == "__main__":
    unittest.main()

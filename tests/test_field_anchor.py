"""Keyboard pan geometry from the phone's Explorer and Properties panes."""
from pathlib import Path
import shutil
import subprocess
import tempfile
import unittest

SOURCE = (Path(__file__).resolve().parents[1] /
          'studio/src/main/java/player/studiodroid/overlay/FieldAnchor.java')


class FieldAnchorTests(unittest.TestCase):
    @unittest.skipUnless(shutil.which('javac') and shutil.which('java'), 'JDK required')
    def test_field_follows_panel_across_rotation(self):
        harness = """
package player.studiodroid.overlay;

class FieldTest {
    public static void main(String[] args) {
        int[] explorer = {1141,28,335,299};
        FieldAnchor rename = new FieldAnchor("explorer", explorer, 166).focused(explorer);
        // The tree is one widget. Its midpoint is not the row that invoked Rename.
        assert rename.center(explorer) == 166;
        assert rename.center(new int[]{965,50,472,421}) == 188;
        int[] props = {965,225,329,144};
        FieldAnchor value = new FieldAnchor("properties", props, 322)
                .focused(new int[]{1130,310,155,20});
        assert value.center(props) == 320;
        assert value.center(new int[]{965,477,472,313}) == 572;
        assert FieldAnchor.lift(654, 397, 683, 66) == 323;
        assert FieldAnchor.lift(654, 1240, 1006, 66) == 0;
        assert FieldAnchor.lift(1060, 397, 683, 66) == 683;
        assert FieldAnchor.lift(654, 1080, 0, 66) == 0;
    }
}
"""
        with tempfile.TemporaryDirectory() as tmp:
            java = Path(tmp) / 'FieldTest.java'
            java.write_text(harness)
            subprocess.run(['javac', '-d', tmp, str(SOURCE), str(java)], check=True)
            subprocess.run(['java', '-ea', '-cp', tmp, 'player.studiodroid.overlay.FieldTest'], check=True)

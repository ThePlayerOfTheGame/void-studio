import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
FILL = (ROOT / 'studio/src/main/assets/scripts/fill.py').read_text()


class ScriptClosePlaceTests(unittest.TestCase):
    """Closing the last script left the place's document in the script's floating window (2026-11-25)."""

    def test_place_back_docks_loose_documents(self):
        body = FILL[FILL.index('def place_back('):FILL.index('def no_open_scripts(')]
        self.assertIn("'docpanels'", body)
        self.assertIn("'docfloat '", body)
        self.assertIn("'dockscript'", body)

    def test_runs_in_mobile_mode_once_no_script_is_open(self):
        step = FILL[FILL.index('def script_window_step('):FILL.index('def script_window(w)')]
        self.assertIn('target=place_back', step)
        self.assertIn('no_open_scripts()', step)


if __name__ == '__main__':
    unittest.main()

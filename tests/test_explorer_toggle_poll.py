"""Explorer's multi-select toggle polls periodically instead of holding a 5 s HTTP long poll.

A pending Studio HttpService request under Wine keeps HttpClient busy-polling; the toggle state
changes rarely, so a half-second poll is plenty and costs far less CPU.
"""
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
EXPLORER = ROOT / 'studio/src/main/assets/scripts/explorer_search.luau'


class ExplorerTogglePollTests(unittest.TestCase):
    def test_explorer_toggle_uses_short_poll_not_long_poll(self):
        explorer = EXPLORER.read_text()
        self.assertNotIn('wait=5&have=', explorer)
        self.assertIn('task.wait(0.5)', explorer)
        self.assertIn('local body = get(base)', explorer)


if __name__ == '__main__':
    unittest.main()

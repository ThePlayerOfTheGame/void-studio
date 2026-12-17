"""Explorer's multi-select toggle polls periodically instead of holding a 5 s HTTP long poll.

A pending Studio HttpService request under Wine keeps HttpClient busy-polling; the toggle state
changes rarely, so a half-second poll is plenty and costs far less CPU.
"""
import shutil
import subprocess
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
EXPLORER = ROOT / 'studio/src/main/assets/scripts/explorer_search.luau'


class ExplorerTogglePollTests(unittest.TestCase):
    @unittest.skipUnless(shutil.which('lua'), 'Lua interpreter required')
    def test_unchanged_responses_do_not_repaint(self):
        source = EXPLORER.read_text()
        poll = source[source.index('local before = generation'):source.rindex('    end\nend)')]
        script = """
local active, generation, pending, writes = false, 0, false, 0
local function render() writes = writes + 1 end
local response = "off"
local function get() return response end
local function poll()
""" + poll + """
end
for i = 1, 20 do poll() end
assert(writes == 0)
response = "on"
poll()
poll()
assert(active and writes == 1)
response = "off"
poll()
assert(not active and writes == 2)
"""
        subprocess.run(['lua', '-'], input=script, text=True, check=True)

    def test_explorer_toggle_uses_short_poll_not_long_poll(self):
        explorer = EXPLORER.read_text()
        self.assertNotIn('wait=5&have=', explorer)
        self.assertIn('task.wait(0.5)', explorer)
        self.assertIn('local body = get(base)', explorer)


if __name__ == '__main__':
    unittest.main()

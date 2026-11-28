import ast
import unittest
from pathlib import Path

FILL = Path(__file__).resolve().parents[1] / 'studio/src/main/assets/scripts/fill.py'


class TabCommandsWatchTests(unittest.TestCase):
    def test_the_watched_file_name_is_never_reassigned(self):
        # Emulator, 2026-11-27: the script tab branch set "name" (the watched file's) to the script's name; after one
        # script tab the thread waited on a file called "Script" and no dialog tap (Cancel) was ever taken again.
        tree = ast.parse(FILL.read_text())
        func = next(n for n in tree.body if isinstance(n, ast.FunctionDef) and n.name == 'tab_commands')
        calls = [n for n in ast.walk(func) if isinstance(n, ast.Call) and isinstance(n.func, ast.Attribute)
                 and n.func.attr in ('wait_for', 'count') and getattr(n.func.value, 'id', '') == 'WATCH']
        self.assertTrue(calls)
        watched = {c.args[0].id for c in calls}
        self.assertEqual(len(watched), 1)
        var = watched.pop()
        stores = [n for n in ast.walk(func) if isinstance(n, ast.Name) and n.id == var and isinstance(n.ctx, ast.Store)]
        self.assertEqual(len(stores), 1, 'only its first assignment')


if __name__ == '__main__':
    unittest.main()

"""A play test on a phone on its side keeps the landscape layout: the rails and the right pane while the side's tools
and tabs are up (Server view, or Client unfolded), Output in the pane beside the Client's game, never the upright
band (2026-12-12)."""
import ast
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
OVERLAY = (ROOT / 'studio/src/main/java/player/studiodroid/overlay/MobileOverlay.java').read_text()
FILL = (ROOT / 'studio/src/main/assets/scripts/fill.py').read_text()


def fill_function(name, **globs):
    """One of fill.py's functions on its own, with GLOBS as the module's names it uses."""
    tree = ast.parse(FILL)
    node = next(n for n in tree.body if isinstance(n, ast.FunctionDef) and n.name == name)
    ns = dict(globs)
    exec(compile(ast.Module(body=[node], type_ignores=[]), 'fill.py', 'exec'), ns)
    return ns[name]


class FakeMenus:
    def __init__(self, captions):
        self.captions = captions

    def ask(self, cmd, timeout=None):
        assert cmd == 'docpanels'
        return {'panels': [{'caption': c} for c in self.captions]}


def body(signature, size=900):
    return OVERLAY[OVERLAY.index(signature):][:size]


class PlayLandscapeRailsTests(unittest.TestCase):
    def test_rails_follow_play_tabs(self):
        rails = body('private static boolean railsShown(Context ctx)', 300)
        self.assertIn('railMode(ctx)', rails)
        self.assertIn('((!playReady && !playStarting) || playTabs())', rails)

    def test_client_game_keeps_the_pane_as_the_rail_left_it(self):
        game = body('private static boolean gamePane(Context ctx)', 300)
        self.assertIn('railMode(ctx) && playReady && !playTabs()', game)
        self.assertNotIn('openPanels.contains("output")', game)   # (Output came back whenever it was open)
        self.assertIn('return railsShown(ctx) || gamePane(ctx);', body('private static boolean railPaneShown(Context ctx)', 200))
        self.assertIn('if (railPaneShown(ctx) && railRight != null && openPanels.contains(railRight)) {', OVERLAY)
        self.assertNotIn('out.add("output");   // (beside', OVERLAY)

    def test_output_never_in_band_on_its_side(self):
        dock = body('private static boolean outputInDock(Context ctx)', 200)
        self.assertIn('!railMode(ctx)', dock)
        self.assertNotIn('!railsShown(ctx)', dock)

    def test_pane_allowed_on_phones_in_play(self):
        self.assertIn('&& (!playReady || (wideTablet(activity) && playTabs()) || railMode(activity)) && wideBars(activity)', OVERLAY)

    def test_pane_geometry_follows_rail_pane(self):
        self.assertIn('return railPaneShown(activity) ? 0 : dp(activity, STRIP_DP);', body('private static int paneHeadH', 300))
        self.assertIn('boolean railPane = railPaneShown(activity);', OVERLAY)
        self.assertIn('if (railPaneShown(activity) && Math.abs(kx / ky - 1f) <= PANE_FILL_SLACK) {', OVERLAY)
        self.assertIn('boolean rails = themeActivity != null && railPaneShown(themeActivity);', body('private static void syncCombinedFlag()', 300))

    def test_no_strip_room_over_the_game_under_the_rails(self):
        self.assertIn('ribbonShown() && playTabs() && !railsShown(activity);', OVERLAY)
        self.assertIn('clientTest && ribbonShown() && playTabs() && !railsShown(activity) ? dp(activity, STRIP_DP) : 0', OVERLAY)

    def test_rails_in_a_test_leave_out_editor_only_items(self):
        rails = body('private static void updateRails', 4000)
        self.assertIn('boolean testing = playReady || playStarting;', rails)
        self.assertIn('for (String panel : testing ? new String[0] : LEFT_RAIL) {', rails)
        self.assertIn('boolean settings = settingsOpen() && !testing', rails)
        docs = body('private static void addRailDocuments', 2500)
        self.assertIn('if (tabs == null || testing) tabs = new org.json.JSONArray();', docs)
        self.assertIn('if (railSide(panel) != 0 || (testing && disabledInPlay(panel))) continue;', OVERLAY)



class PlayViewSwitchTests(unittest.TestCase):
    """The Client/Server button: each side's own document made active (Studio disables Toggle Client View while the
    Server viewport is on), Studio's Test menu switch only when the test has no such pair."""

    def panel(self, captions, side):
        return fill_function('play_view_panel', MENUS=FakeMenus(captions))(side)

    def test_each_side_its_document(self):
        docs = ['Login Page', 'Client', 'Server']
        self.assertEqual(self.panel(docs, 'server'), 'Server#0')
        self.assertEqual(self.panel(docs, 'client'), 'Client#0')

    def test_scripts_with_the_same_names_are_skipped(self):
        docs = ['Server', 'Login Page', 'Client', 'Server', 'Client']
        self.assertEqual(self.panel(docs, 'server'), 'Server#1')
        self.assertEqual(self.panel(docs, 'client'), 'Client#0')
        docs = ['Client', 'Login Page', 'Client', 'Server']   # (a script "Client" open from before the test)
        self.assertEqual(self.panel(docs, 'client'), 'Client#1')
        self.assertEqual(self.panel(docs, 'server'), 'Server#0')

    def test_no_pair_no_panel(self):
        self.assertIsNone(self.panel(['Login Page', 'Baseplate'], 'server'))
        self.assertIsNone(self.panel([], 'client'))

    def test_switch_falls_back_to_the_test_menu(self):
        handler = FILL[FILL.index("    elif cmd in ('client', 'server'):"):][:1600]
        self.assertIn("threading.Thread(target=switch_play_view, args=(cmd,), name='client/server', daemon=True).start()", handler)
        switch = FILL[FILL.index('def switch_play_view(side):'):][:1400]
        self.assertIn("if panel and (MENUS.ask('showplace ' + panel, timeout=15) or {}).get('ok'):", switch)
        self.assertIn("click_studio_menu(('Toggle Client View', 'Toggle Server View'), 'Test')", switch)


if __name__ == '__main__':
    unittest.main()

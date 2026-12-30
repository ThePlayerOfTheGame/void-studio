"""Nothing half-made is shown as a place opens: grey and black boxes over the 3D view (emulator, 2026-12-26)."""
import pathlib
import sys
import types
import unittest
from unittest.mock import patch

ROOT = pathlib.Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT / 'studio/src/main/assets/scripts'))
import fill  # noqa: E402

JAVA = ROOT / 'studio/src/main/java/player/studiodroid/overlay'


def window(id, w, h, x, y, name, depth=1):
    return types.SimpleNamespace(id=id, w=w, h=h, x=x, y=y, name=name, depth=depth, viewable=True, popup=False, cls='steam_proton',
                                 geometry=lambda: (x, y, w, h))


class PluginModal(unittest.TestCase):
    """Studio's "Initializing plugins..." window: up as long as the plugins take, and only shown when it is stuck."""

    def run_step(self, clock, loading):
        main = window(1, 1288, 747, -4, -34, 'Place - Roblox Studio')
        modal = window(2, 431, 168, 423, 646, 'Roblox Studio')
        reports, asked = [], []
        menus = types.SimpleNamespace(ask=lambda cmd, *a, **k: asked.append(cmd) or {'buttons': []})
        dialogs = types.SimpleNamespace(read=lambda *a: None, reading=lambda: False, tabs={}, invoke=lambda *a: None)
        with patch.object(fill.time, 'monotonic', lambda: clock[0]), patch.object(fill, 'MENUS', menus), \
                patch.object(fill, 'DIALOG', dialogs), patch.object(fill, 'dialog_settled', lambda *a: True), \
                patch.object(fill, 'PLUGIN_LOAD', [clock[0] if loading else clock[0] - 60]), \
                patch.object(fill, 'report_page', lambda *r: reports.append(r)):
            fill.MobileFit().step([main, modal], (648, 874), (1872, 1014), main, 'place', True)
        return reports[-1][1], [c for c in asked if c.startswith('dialog ')]

    def setUp(self):
        for name in ('PLUGIN_INIT_TRIES', 'PLUGIN_INIT_SEEN'):
            value = [None, 0, 0.0] if name == 'PLUGIN_INIT_TRIES' else [None, 0.0]
            p = patch.object(fill, name, value)
            p.start()
            self.addCleanup(p.stop)

    def test_stays_hidden_and_uncancelled_while_plugins_load(self):
        clock = [1000.0]
        for _ in range(12):
            crop, asked = self.run_step(clock, True)
            self.assertEqual((crop, asked), ('crop off', []))
            clock[0] += 1.0

    def test_a_stuck_one_is_cancelled_then_shown(self):
        clock = [1000.0]
        self.run_step(clock, True)
        clock[0] += 3
        crop, asked = self.run_step(clock, False)
        self.assertEqual(crop, 'crop off')
        self.assertTrue(asked)
        clock[0] += 7
        crop, _ = self.run_step(clock, False)
        self.assertTrue(crop.endswith('dialog'), crop)

    def test_not_hidden_for_ever(self):
        self.assertTrue(self.waiting(1000.0))
        self.assertFalse(self.waiting(1000.0 + fill.PLUGIN_INIT_MAX))

    def waiting(self, now):
        with patch.object(fill, 'PLUGIN_LOAD', [now]):
            return fill.plugin_init_waiting(2, now)


class LatePanels(unittest.TestCase):
    """Explorer is made after the first park: asked again at once, not 10 s later in front of the user."""

    def park(self, answer, retries=0):
        size = (364, 635)
        with patch.dict(fill.TOOL_WINDOW, size=size, x=1284, slot=704, row=777, revision=None, mode=None, busy=True,
                        park_at=110.0), patch.object(fill, 'PARK_RETRIES', [retries]) as count, patch.object(fill, 'PANELS_PLACED', [False, 0.0]), \
                patch.object(fill, 'TOOL_PANELS', ('Explorer', 'Properties')), patch.object(fill, 'LOW_MEM_2', False), \
                patch.object(fill, 'combined_panels', set), patch.object(fill.time, 'monotonic', lambda: 100.0), \
                patch.object(fill, 'MENUS', types.SimpleNamespace(ask=lambda cmd, **k: answer(cmd))):
            fill.park_tool_windows(size)
            self.assertFalse(fill.TOOL_WINDOW['busy'])
            return fill.TOOL_WINDOW['park_at'], count[0]

    def test_a_missing_panel_is_parked_soon(self):
        at, tries = self.park(lambda cmd: {'ok': 'Explorer' not in cmd})
        self.assertLessEqual(at, 101.0)
        self.assertEqual(tries, 1)

    def test_all_there_keeps_the_usual_pace(self):
        self.assertEqual(self.park(lambda cmd: {'ok': True}, 5), (110.0, 0))

    def test_gives_up_on_one_that_never_comes(self):
        self.assertEqual(self.park(lambda cmd: {'ok': False}, fill.PARK_RETRIES_MAX), (110.0, fill.PARK_RETRIES_MAX))


class PanelsPending(unittest.TestCase):
    def test_the_cover_is_kept_until_the_panels_are_placed(self):
        clock = [100.0]
        with patch.object(fill.time, 'monotonic', lambda: clock[0]), patch.object(fill, 'PANELS_PLACED', [True, 5.0]), \
                patch.dict(fill.TOOL_WINDOW, size=(364, 635)):
            self.assertFalse(fill.panels_pending('home'))   # a new place is on its way
            self.assertTrue(fill.panels_pending('place'))
            fill.PANELS_PLACED[0] = True
            self.assertFalse(fill.panels_pending('place'))
            fill.panels_pending('home')
            self.assertTrue(fill.panels_pending('place'))
            clock[0] += fill.PANELS_WAIT
            self.assertFalse(fill.panels_pending('place'))   # one that never comes does not hold it for ever


class Cover(unittest.TestCase):
    def test_waits_for_a_still_view_of_the_right_shape(self):
        java = (JAVA / 'MobileOverlay.java').read_text()
        gate = java[java.index('if (viewportReady && opening != null && !playReady) {'):]
        gate = gate[:gate.index('if (left > 0) {')]
        for part in ('Arrays.equals(crop, openingCrop)', 'OPENING_STILL_MAX', 'hasAreaShape(activity, crop)', 'OPENING_SHAPE_MAX'):
            self.assertIn(part, gate)

    def test_the_sticks_dark_area_is_not_shown_as_it_is_made(self):
        java = (JAVA / 'TouchVisuals.java').read_text()
        made = java[java.index('public TouchVisuals('):java.index('private void sprite(')]
        self.assertNotIn('fadeFrame(', made)

    def test_unclassified_dock_does_not_drop_opening_cover(self):
        main = window(1, 1288, 747, -4, -34, 'Place - Roblox Studio')
        dock = window(2, 420, 600, 100, 100, 'RobloxStudio')
        reports = []
        dialogs = types.SimpleNamespace(read=lambda *a: None, reading=lambda: True, tabs={}, invoke=lambda *a: None)
        with patch.object(fill.time, 'monotonic', lambda: 1000.0), patch.object(fill, 'DIALOG', dialogs), \
                patch.object(fill, 'dialog_settled', lambda *a: True), patch.object(fill, 'SIDE', 360), \
                patch.object(fill, 'PANELS_PLACED', [False, 999.0]), \
                patch.object(fill, 'report_page', lambda *r: reports.append(r)):
            fit = fill.MobileFit()
            self.assertFalse(fit.quick)
            fit.step([main, dock], (648, 874), (1872, 1014), main, 'place', True)
        self.assertEqual(reports, [])

    def test_dialogread_keeps_opening_cover_up(self):
        java = (JAVA / 'MobileOverlay.java').read_text()
        self.assertIn('line.equals("dialogread 1")', java)
        self.assertIn('if (dialog && dialogReading && opening != null)', java)


if __name__ == '__main__':
    unittest.main()

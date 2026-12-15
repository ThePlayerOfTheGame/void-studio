import importlib.util
from pathlib import Path
import re
import unittest
from unittest import mock

ROOT = Path(__file__).resolve().parents[1]
SPEC = importlib.util.spec_from_file_location('fill_strip_test', ROOT / 'studio/src/main/assets/scripts/fill.py')
fill = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(fill)


class StripLayoutTests(unittest.TestCase):
    def test_rotation_during_park_cancels_old_sizes(self):
        def rotate(*args, **kwargs):
            fill.TOOL_WINDOW['size'] = (316, 510)

        with mock.patch.dict(fill.TOOL_WINDOW, size=(338, 240), busy=True, x=900, slot=352, row=553), \
                mock.patch.object(fill, 'combined_panels', return_value=set()), \
                mock.patch.object(fill.MENUS, 'ask', side_effect=rotate) as ask:
            fill.park_tool_windows((338, 240))
            self.assertEqual(ask.call_count, 1)
            self.assertFalse(fill.TOOL_WINDOW['busy'])

    def test_pair_claims_output_during_park(self):
        claimed = set()
        def claim(*args, **kwargs):
            claimed.add('Output')

        with mock.patch.dict(fill.TOOL_WINDOW, size=(316, 510), x=724, slot=352, row=518), \
                mock.patch.object(fill, 'TOOL_PANELS', ('Explorer', 'Output')), \
                mock.patch.object(fill, 'LOW_MEM_2', False), \
                mock.patch.object(fill, 'combined_panels', side_effect=lambda: claimed.copy()), \
                mock.patch.object(fill.MENUS, 'ask', side_effect=claim) as ask:
            fill.park_tool_windows((316, 510))
            self.assertEqual(ask.call_count, 1)

    def test_app_looks_for_each_panel_in_the_slot_the_script_parks_it_in(self):
        overlay = (ROOT / 'studio/src/main/java/player/studiodroid/overlay/MobileOverlay.java').read_text()
        script = (ROOT / 'studio/src/main/assets/scripts/fill.py').read_text()
        place = overlay[overlay.index('private static int panelPlace('):
                        overlay.index('private static String sharedSlotPeer(')]
        peers = overlay[overlay.index('private static String sharedSlotPeer('):]
        peers = peers[:peers.index('\n    }\n')]
        # SD_TABLET is the device, not the way it is held: held upright, a tablet showed another panel's window.
        for source in (place, peers):
            self.assertIn('Runtime.isTablet(themeActivity)', source)
            self.assertNotIn('wideTablet', source)
        rules = dict(re.findall(r'if \("(\w+)"\.equals\(tab\)\) return ([^;]+);', place))
        table = re.search(r'^PANEL_SLOTS = (\{.*?^\})', script, re.S | re.M).group(1)
        names = {'explorer': 'Explorer', 'properties': 'Properties', 'output': 'Output', 'assistant': 'Assistant',
                 'comments': 'Comments', 'toolbox': 'Toolbox', 'assets': 'Asset Manager',
                 'animation': 'Animation Editor', 'terrain': 'Terrain Editor',
                 'accessory': 'Accessory Fitting Tool', 'plugins': 'Plugin Management'}
        for tablet in (False, True):
            slots = eval(table, {'TABLET': tablet})
            for tab, name in names.items():
                rule = rules.get(tab, '2')   # (Output is what is left)
                by_device = re.fullmatch(r'tablet \? (\d+) : (\d+)', rule)
                slot = int(by_device.group(1 if tablet else 2) if by_device else rule)
                self.assertEqual(slot, slots[name], (name, 'tablet' if tablet else 'phone'))

    def test_a_tablets_two_band_tabs_in_one_slot_do_not_show_each_other(self):
        self.assertEqual(*(eval(re.search(r'^PANEL_SLOTS = (\{.*?^\})', (ROOT / 'studio/src/main/assets/scripts/fill.py')
                                          .read_text(), re.S | re.M).group(1), {'TABLET': True})[name]
                           for name in ('Terrain Editor', 'Accessory Fitting Tool')))
        overlay = (ROOT / 'studio/src/main/java/player/studiodroid/overlay/MobileOverlay.java').read_text()
        dock = overlay[overlay.index('private static void syncOutputDock('):]
        dock = dock[:dock.index('\n    }\n')]
        # Raising did not reorder them under Wine: the other is claimed from the parker and moved off the screen.
        behind = dock[dock.index('if (behind != null && openPanels.contains(behind)) {'):]
        behind = behind[:behind.index('if ("output".equals(panel))')]
        self.assertIn('if (dockMade.add(panelName(behind))) syncCombinedFlag();', behind)
        self.assertIn('PluginMenus.ask("tool hide " + panelName(behind));', behind)
        # Shown again, "park" alone would leave it out there.
        self.assertRegex(dock, r'if \("tool park "\.equals\(cmd\) && got != null && \(got.optInt\(0\) >= 4100'
                               r'\s+\|\| \(tabletBand && Math.abs\(got.optInt\(0\) - x\) > 16\)\)\)'
                               r'\s+got = dockRect\(key, "tool size "')

    def test_all_tool_panels_have_slots_within_four_columns(self):
        self.assertEqual(set(fill.PANEL_SLOTS.keys()), set(fill.TOOL_PANELS))
        self.assertTrue(all(0 <= slot < fill.SCRIPT_SLOT for slot in fill.PANEL_SLOTS.values()))
        cols = -(-(fill.SCRIPT_SLOT + 1) // fill.STRIP_ROWS)
        self.assertEqual(cols, 4)

    def test_landscape_and_portrait_strip_leave_room_for_studio_window(self):
        with mock.patch.object(fill, 'strip_slots', return_value={}):
            # Portrait phone (1080x2400) and landscape phone (2400x1080)
            portrait = fill.strip_layout(['mobile', '1080', '1900', '1080', '2400', '0', '0', '120', '2000', '120'], 2400)
            landscape = fill.strip_layout(['mobile', '2400', '800', '2400', '1080', '0', '0', '120', '900', '120'], 1280)
        self.assertIsNotNone(portrait)
        self.assertIsNotNone(landscape)
        self.assertLessEqual(portrait[0], fill.STRIP_MAX)
        self.assertLessEqual(landscape[0], fill.STRIP_MAX)
        # On a 4096-wide X screen, Studio's main window must keep at least 1200 px in landscape.
        self.assertGreaterEqual(4096 - landscape[0], 1200)

    def test_tablet_script_size_spans_two_columns_at_native_dp_scale(self):
        m = ['mobile', '893', '518', '1786', '1036', '0', '34', '112', '1228', '112']
        old_tw = dict(fill.TOOL_WINDOW)
        try:
            fill.TOOL_WINDOW.update({'x': 963, 'slot': 472, 'row': 653, 'k': 1.98, 'size': (462, 645)})
            with mock.patch.object(fill, 'TABLET', True), \
                    mock.patch.object(fill, 'SIDE', 1888), \
                    mock.patch.object(fill, 'combined_panels', return_value={'Explorer', 'Properties'}):
                sx, sy, ww, wh = fill.script_size((893, 614), 1786, (2848, 1310), m)
            self.assertEqual(sx, 963 + 472)
            self.assertEqual(sy, 360)
            self.assertGreaterEqual(ww, 880)
            self.assertLessEqual(ww, 920)
            self.assertGreaterEqual(wh, 640)
            # When Terrain/Comments occupies col 2 ("!col2"), script stays within col 1.
            with mock.patch.object(fill, 'TABLET', True), \
                    mock.patch.object(fill, 'SIDE', 1888), \
                    mock.patch.object(fill, 'combined_panels', return_value={'Explorer', 'Properties', '!col2'}):
                sx2, sy2, ww2, wh2 = fill.script_size((893, 614), 1786, (2848, 1310), m)
            self.assertEqual(sx2, 963 + 472)
            self.assertEqual(sy2, 360)
            self.assertLessEqual(ww2, 472 - 8)
        finally:
            fill.TOOL_WINDOW.clear()
            fill.TOOL_WINDOW.update(old_tw)

    def test_phone_portrait_script_size_avoids_min_width_clamp_and_black_bar(self):
        # POCO F1 portrait with Output docked: screen height 951 -> row height 473.
        # Staying in row 1 shrunk the script window to ~250x434, which Qt clamped to 302x424
        # (editor 298x386), distorting the 1080:1670 aspect ratio and leaving a 271 px black bar.
        m = ['mobile', '648', '713', '1080', '1188', '154', '34', '154', '1670', '154']
        old_tw = dict(fill.TOOL_WINDOW)
        old_chrome = list(fill.SCRIPT_CHROME)
        try:
            fill.SCRIPT_CHROME[:] = [4, 48]
            fill.TOOL_WINDOW.update({'x': 964, 'slot': 648, 'row': 473, 'k': 2.272, 'size': (287, 465)})
            with mock.patch.object(fill, 'TABLET', False), \
                    mock.patch.object(fill, 'SIDE', 2592):
                sx, sy, ww, wh = fill.script_size((648, 1002), 1080, (3552, 951), m)
            editor_w = ww - fill.SCRIPT_CHROME[0]
            editor_h = wh - fill.SCRIPT_CHROME[1]
            self.assertEqual(sy, 4)
            self.assertGreaterEqual(editor_w, fill.SCRIPT_MIN_W)
            self.assertLessEqual(sy + wh, 951 - 40)
            self.assertLessEqual(sx + ww, 3552 - 8)
            # Aspect ratio matches the phone's 1080x1670 room so no black bar appears below it.
            rendered_h = round(editor_h * 1080 / editor_w)
            self.assertAlmostEqual(rendered_h, 1670, delta=6)

            # Portrait-only strip layout reserves enough column width for SCRIPT_MIN_W too.
            with mock.patch.object(fill, 'TABLET', False), \
                    mock.patch.object(fill, 'strip_slots', return_value={}):
                layout = fill.strip_layout(m, 951)
            self.assertIsNotNone(layout)
            self.assertGreaterEqual(layout[1], fill.SCRIPT_MIN_W + 4 + 8)
        finally:
            fill.TOOL_WINDOW.clear()
            fill.TOOL_WINDOW.update(old_tw)
            fill.SCRIPT_CHROME[:] = old_chrome


    def test_an_upright_tablets_tool_takes_two_columns_and_moves_what_it_covers_away(self):
        overlay = (ROOT / 'studio/src/main/java/player/studiodroid/overlay/MobileOverlay.java').read_text()
        sync = overlay[overlay.index('private static void syncToolWindow('):]
        sync = sync[:sync.index('\n    private static ', 10)]
        # One column of the strip (~460 pixels) was drawn twice as large as the same tool held sideways.
        self.assertIn('boolean tabletUpright = want != null && !wideBars(activity) && Runtime.isTablet(activity)', sync)
        self.assertIn('Math.min(place / rows, STRIP_COLUMNS - 2)', sync)
        self.assertIn('final int centerMaxW = tabletUpright ? size[3] * 2 - 8', sync)
        # Raised, the wide window stayed under what lies in its columns: hidden, and claimed from the parker.
        self.assertIn('uprightCovered.addAll(covered);', sync)
        self.assertIn('for (String name : covered) PluginMenus.ask("tool hide " + name);', sync)
        self.assertIn('names.addAll(uprightCovered);', overlay)
        self.assertIn('if (!tabletUpright && !uprightCovered.isEmpty()) {', sync)
        # fill.py's columns: what STRIP_COLUMNS counts.
        self.assertIn('STRIP_COLUMNS = %d;' % (-(-(fill.SCRIPT_SLOT + 1) // 2)), overlay)


if __name__ == '__main__':
    unittest.main()

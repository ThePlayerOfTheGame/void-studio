"""The Animation Editor and Accessory Fitting Tool live in the band under the 3D view, with Output (2026-11-27)."""
import importlib.util
import pathlib
import sys
import unittest
from unittest import mock

ROOT = pathlib.Path(__file__).resolve().parents[1]
SCRIPTS = ROOT / 'studio/src/main/assets/scripts'
OVERLAY = ROOT / 'studio/src/main/java/player/studiodroid/overlay/MobileOverlay.java'


def load_fill():
    sys.path.insert(0, str(SCRIPTS))
    spec = importlib.util.spec_from_file_location('fill_dock_test', SCRIPTS / 'fill.py')
    mod = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(mod)
    return mod


class FloaterTests(unittest.TestCase):
    def test_app_panel_tabs_are_not_floaters(self):
        # Floated into the strip by the app, the Animation Editor was reported as a plugin's panel ("pluginui") and
        # shown over the 3D view, its tab dropped back to the place.
        fill = load_fill()
        for found, want in ((['Animation Editor'], ''), (['Accessory Fitting Tool'], ''),
                            (['Animation Editor', 'Plugin Management'], ''),
                            (['Plugin Management', 'Collaborators'], 'Collaborators')):
            with mock.patch.object(fill.MENUS, 'ask', return_value={'panels': found}):
                fill.PLUGIN_UI = ''
                fill.check_floaters()
            self.assertEqual(fill.FLOATER[0], want)


class DockSourceTests(unittest.TestCase):
    src = OVERLAY.read_text()

    def test_editors_dock_under_the_place(self):
        self.assertIn('if (openPanels.contains("animation")) list.add("animation");', self.src)
        self.assertIn('if (openPanels.contains("accessory") && accessoryInDock(ctx)) list.add("accessory");', self.src)
        # Their tab goes to the place: never a full panel tab of their own.
        self.assertIn('if (dockPanelNow(activity, tab)) {   // (in the band under the place', self.src)

    def test_band_tabs_only_with_two_or_more(self):
        self.assertIn('if (dockPanels(activity).size() > 1 && outArea.height()', self.src)

    def test_closed_with_studios_action_not_qtitan(self):
        start = self.src.index('private static void closeDockOnly(')
        body = self.src[start:self.src.index('\n    }\n', start)]
        self.assertIn('"qaction " + action', body)
        self.assertNotIn('tool close', body)

    def test_icons_exist_in_studio_paths(self):
        self.assertIn('"WidgetIcons/Dark/Large/AnimationEditor"', self.src)
        self.assertIn('"WidgetIcons/Dark/Large/AccessoryFittingTool"', self.src)


if __name__ == '__main__':
    unittest.main()


def load_tracklist():
    sys.path.insert(0, str(SCRIPTS))
    spec = importlib.util.spec_from_file_location('tracklist_test', SCRIPTS / 'tracklist.py')
    mod = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(mod)
    return mod


class TrackListTests(unittest.TestCase):
    """The editor's name and "..." menu were under its play buttons: its track list is widened (2026-11-27)."""
    BG, BAR, LINE, TL, BLUE = (25, 26, 31), (32, 34, 39), (53, 55, 65), (25, 26, 31), (0, 120, 255)

    def row(self, border=60, playhead=120):
        r = [self.BG] * 40 + [self.BAR] * 20 + [self.LINE] * 2 + [self.TL] * 100
        r[border:border + 2] = [self.LINE, self.LINE]
        r[playhead:playhead + 2] = [self.BLUE, self.BLUE]
        return r

    def test_finds_the_border_left_of_the_playhead(self):
        tl = load_tracklist()
        self.assertEqual(tl.find_border([self.row()] * 4, 1000), 1060)

    def test_scrollbar_thumb_in_one_row_still_found(self):
        tl = load_tracklist()
        thumb = [self.BG] * 40 + [self.LINE] * 22 + [self.TL] * 100
        self.assertEqual(tl.find_border([thumb] + [self.row()] * 3, 0), 60)

    def test_shaded_timeline_rows_still_found(self):
        # Alternating shaded timeline tracks share the border's (53,55,65) colour on its right.
        tl = load_tracklist()
        shaded = [self.BG] * 40 + [self.BAR] * 20 + [self.LINE] * 102
        self.assertEqual(tl.find_border([shaded, shaded, self.row(), self.row()], 0), 60)

    def test_nothing_in_a_plain_panel(self):
        tl = load_tracklist()
        self.assertIsNone(tl.find_border([[self.BG] * 160] * 4, 0))

    def test_column_must_be_one_line(self):
        tl = load_tracklist()
        self.assertTrue(tl.column_is_line([self.LINE] * 50, [self.LINE] * 50))
        # A hover tooltip over '+' can cover the top of the border without invalidating it.
        tip = (38, 40, 46)
        self.assertTrue(tl.column_is_line([tip] * 10 + [self.LINE] * 40, [tip] * 10 + [self.LINE] * 40))
        self.assertFalse(tl.column_is_line([self.LINE] * 10 + [self.BG] * 40, [self.LINE] * 50))
        # Hover tooltip crossing two of the six sampled rows still finds the border.
        covered = [tip] * 160
        self.assertEqual(tl.find_border([covered, covered] + [self.row()] * 4, 1000), 1060)
        # Scrollbar arrows touching left of border + shaded rows touching right + tooltip: still finds border.
        arrow = [self.BG] * 40 + [self.LINE] * 22 + [self.TL] * 100
        shaded = [self.BG] * 40 + [self.BAR] * 20 + [self.LINE] * 102
        self.assertIn(1060, tl.find_borders([shaded, covered, covered, shaded, arrow, arrow, shaded, shaded], 1000))

    def test_fill_takes_the_rect(self):
        src = (SCRIPTS / 'fill.py').read_text()
        self.assertIn("if self.path == '/editor/tracklist':", src)
        self.assertIn('WIDENER.set(rect or None)', src)

    def test_app_posts_and_clears(self):
        src = OVERLAY.read_text()
        self.assertIn('if ("animation".equals(panel)) postTrackList(rect);', src)
        self.assertIn('if ("animation".equals(tab)) postTrackList(null);', src)
        self.assertIn('DOCK_ANIMATION_WIDTH = 2.15f', src)

    def test_border_reported_for_compact_animation_regions(self):
        fill_src = (SCRIPTS / 'fill.py').read_text()
        self.assertIn("aeborder %d", fill_src)
        overlay_src = OVERLAY.read_text()
        self.assertIn('animationRegions(', overlay_src)
        self.assertIn('outputInputAt(', overlay_src)
        self.assertIn('outputInputForSource(', overlay_src)
        tl = load_tracklist()
        w = tl.TrackListWidener()
        self.assertEqual(w.border(), 0)
        self.assertTrue(tl.topbar_dimmed([(25, 26, 31), (95, 95, 100)]))
        self.assertFalse(tl.topbar_dimmed([(25, 26, 31), (200, 200, 205)]))


class TooltipTests(unittest.TestCase):
    """The '+' button's hover tooltip crosses the TrackListBorder and must be found by find_tooltip."""
    BG, BORDER, TEXT = (25, 26, 31), (53, 55, 65), (150, 150, 155)
    W, BC = 240, 60        # scan grid width and the border's column in it (gx0 = border - 60)
    BORDER_X = 1000
    GX0, GY0 = BORDER_X - 60, 46

    def base_row(self):
        return [self.BG] * 60 + [self.BORDER, self.BORDER] + [self.BG] * (self.W - 62)

    def edge(self, lo=37, hi=211):
        row = [self.BG] * self.W
        row[lo:hi + 1] = [self.BORDER] * (hi - lo + 1)
        return row

    def interior_row(self, lo=37, hi=211, with_text=False, bg=None, border=None, text=None):
        bg = bg or self.BG
        border = border or self.BORDER
        text = text or self.TEXT
        row = [bg] * self.W
        row[lo] = border
        row[hi] = border
        if with_text:
            row[lo + 10:min(hi - 4, lo + 120)] = [text] * max(0, min(hi - 4, lo + 120) - (lo + 10))
        return row

    def grid(self, tip_top=16, tip_h=30, lo=37, hi=211, bg=None, border=None, text=None):
        bg = bg or self.BG
        border = border or self.BORDER
        base = [bg] * 60 + [border, border] + [bg] * (self.W - 62)
        edge = [bg] * self.W
        edge[lo:hi + 1] = [border] * (hi - lo + 1)
        rows = [base] * tip_top
        rows.append(edge)
        pad = self.interior_row(lo, hi, False, bg, border, text)
        txt = self.interior_row(lo, hi, True, bg, border, text)
        rows += [pad] * 6 + [txt] * max(1, tip_h - 14) + [pad] * 6
        rows.append(edge)
        rows += [base] * 40
        return rows

    def test_finds_the_tooltip_crossing_the_border(self):
        tl = load_tracklist()
        box = tl.find_tooltip(self.grid(), self.GX0, self.GY0, self.BORDER_X)
        self.assertEqual(box, (self.BORDER_X - 23, self.GY0 + 16, 175, 30))

    def test_finds_light_theme_tooltip(self):
        tl = load_tracklist()
        box = tl.find_tooltip(
            self.grid(bg=(245, 245, 245), border=(190, 192, 198), text=(40, 40, 40)),
            self.GX0, self.GY0, self.BORDER_X,
        )
        self.assertEqual(box, (self.BORDER_X - 23, self.GY0 + 16, 175, 30))

    def test_none_without_a_tooltip(self):
        tl = load_tracklist()
        self.assertIsNone(tl.find_tooltip([self.base_row()] * 90, self.GX0, self.GY0, self.BORDER_X))

    def test_track_separator_is_not_a_tooltip(self):
        # A shaded timeline row hugs the right of the border only; it must not count as a tooltip.
        tl = load_tracklist()
        sep = [self.BG] * 60 + [self.BORDER] * (self.W - 60)
        self.assertIsNone(tl.find_tooltip([sep] * 90, self.GX0, self.GY0, self.BORDER_X))

    def test_another_tracklist_button_still_found(self):
        # A tooltip anchored further left (e.g. the "..." button at border - 47) still crosses the border.
        tl = load_tracklist()
        box = tl.find_tooltip(self.grid(lo=13, hi=211), self.GX0, self.GY0, self.BORDER_X)
        self.assertEqual(box, (self.BORDER_X - 47, self.GY0 + 16, 199, 30))

    def test_widener_tip_state(self):
        tl = load_tracklist()
        w = tl.TrackListWidener()
        self.assertIsNone(w.tip())
        with w.lock:
            w.tip_rel = (422, 42, 175, 28)
        self.assertEqual(w.tip(), (422, 42, 175, 28))

    def test_fill_emits_aetip(self):
        fill_src = (SCRIPTS / 'fill.py').read_text()
        self.assertIn("aetip %d %d %d %d", fill_src)
        self.assertIn('WIDENER.tip()', fill_src)
        overlay_src = OVERLAY.read_text()
        self.assertIn('line.startsWith("aetip ")', overlay_src)



class TimelineGeometryTests(unittest.TestCase):
    def test_poco_compact_timeline_includes_scrollbar(self):
        import shutil
        import subprocess
        import tempfile

        if not shutil.which('java'):
            self.skipTest('JDK required for timeline geometry')
        source = OVERLAY.read_text()
        start = source.index('    static int[] animationRegions(')
        method = source[start:source.index('\n    }', start) + 6]
        t_start = source.index('    static int animCompactTargetH(')
        target_method = source[t_start:source.index('\n    }', t_start) + 6]
        ratio = next(l for l in source.splitlines() if 'static final float ANIM_COMPACT_RATIO' in l)
        method = ratio + '\n' + method
        # Exercise the actual layout with Android's rectangle reduced to its four edges.
        harness = """
class Timeline {
    static class Rect {
        int left = 0, top = 1400;
        int width() { return 1080; }
        int height() { return 560; }
    }
    public static void main(String[] args) {
        int[] src = {2374, 26, 656, 181};
        Rect dst = new Rect();
        int[] regions = animationRegions(src, dst, 445, 91);
        for (int i = 0; i < regions.length; i += 8) {
            if (regions[i] != src[0] + 445) continue;
            if (regions[i+1] + regions[i+3] != src[1] + src[3])
                throw new AssertionError("Scrollbar cropped from source");
            if (regions[i+5] + regions[i+7] != dst.top + dst.height())
                throw new AssertionError("Scrollbar outside dock");
            return;
        }
        throw new AssertionError("Missing timeline");
    }
""" + method + "\n}"
        with tempfile.TemporaryDirectory() as tmp:
            java = pathlib.Path(tmp) / 'Timeline.java'
            java.write_text(harness)
            subprocess.run(['java', str(java)], check=True)


class CompactBandRatioTests(unittest.TestCase):
    def test_short_upright_band_keeps_compact_rows(self):
        # POCO 2026-12-14: a 1080 x 435 band (2.5:1) fell back to the whole desktop editor at ~1.6x.
        import shutil
        import subprocess
        import tempfile

        if not shutil.which('java'):
            self.skipTest('JDK required for timeline geometry')
        source = OVERLAY.read_text()
        start = source.index('    static int[] animationRegions(')
        method = source[start:source.index('\n    }', start) + 6]
        t_start = source.index('    static int animCompactTargetH(')
        target_method = source[t_start:source.index('\n    }', t_start) + 6]
        ratio = next(l for l in source.splitlines() if 'static final float ANIM_COMPACT_RATIO' in l)
        harness = """
class Band {
    static class Rect {
        int left = 0, top = 1515, w, h;
        Rect(int w, int h) { this.w = w; this.h = h; }
        int width() { return w; }
        int height() { return h; }
    }
    static void checkUniform(int[] src, Rect dst, int borderX, int maxR1) {
        int[] r = animationRegions(src, dst, borderX, maxR1);
        if (r == null) throw new AssertionError("expected compact regions for " + dst.w + "x" + dst.h);
        int n = r.length / 8;
        if (n > 12) throw new AssertionError("exceeded MAX_REGIONS (12): " + n);
        float row2Scale = -1f, row1Scale = -1f;
        boolean sawTimelineBottom = false, sawFaceRoom = false;
        for (int i = 0; i < r.length; i += 8) {
            int sx = r[i], sy = r[i + 1], sw = r[i + 2], sh = r[i + 3];
            int dx = r[i + 4], dy = r[i + 5], dw = r[i + 6], dh = r[i + 7];
            if (sw <= 0 || sh <= 0 || dw <= 0 || dh <= 0)
                throw new AssertionError("empty region at " + i);
            if (sx == src[0] + borderX && sy + sh == src[1] + src[3] && dy + dh == dst.top + dst.height())
                sawTimelineBottom = true;
            if (sx == src[0] && sy == src[1] + 25 && sw >= 160)
                sawFaceRoom = true;
            // Skip pure background spacer strips (width <= 16).
            if (sw <= 16) continue;
            float scaleX = dw / (float) sw;
            float scaleY = dh / (float) sh;
            float aspect = Math.max(scaleX / scaleY, scaleY / scaleX);
            if (aspect > 1.05f)
                throw new AssertionError("stretched region (" + dst.w + "x" + dst.h + " sh=" + src[3]
                        + "): sx=" + sx + " sw=" + sw + " sh=" + sh + " dw=" + dw + " dh=" + dh
                        + " scaleX=" + scaleX + " scaleY=" + scaleY);
            if (dy == dst.top) row1Scale = scaleY;
            else if (sx == src[0] + borderX) row2Scale = scaleX;
        }
        if (!sawTimelineBottom)
            throw new AssertionError("bottom timeline scrubber missing for " + dst.w + "x" + dst.h + " sh=" + src[3]);
        if (!sawFaceRoom)
            throw new AssertionError("track list too narrow for Face Editor");
        if (row1Scale <= 0 || row2Scale <= 0 || Math.abs(row1Scale - row2Scale) / row2Scale > 0.05f)
            throw new AssertionError("row scale mismatch: row1=" + row1Scale + " row2=" + row2Scale);
    }
    public static void main(String[] args) {
        int[] tall = {2374, 26, 656, 270};
        if (animationRegions(tall, new Rect(1080, 435), 445, 91) == null)
            throw new AssertionError("short upright band lost the compact rows");
        if (animationRegions(tall, new Rect(2028, 400), 445, 91) != null)
            throw new AssertionError("sideways band should keep the desktop editor");
        // Verify exact 1:1 scaling and row parity across steady-state and mid-drag heights.
        checkUniform(new int[] {2372, 39, 694, 151}, new Rect(1080, 435), 445, 91);
        checkUniform(new int[] {2372, 39, 694, 120}, new Rect(1080, 358), 445, 91);
        checkUniform(new int[] {2372, 39, 694, 202}, new Rect(1080, 560), 445, 91);
        checkUniform(new int[] {2372, 39, 658, 177}, new Rect(1080, 435), 445, 91);
        checkUniform(tall, new Rect(1080, 435), 445, 91);
        // Target client height matches 1:1 Row 2 height instead of forcing 185 px.
        int h435 = animCompactTargetH(694, 445, 1080, 435, 91);
        if (h435 < 145 || h435 > 158)
            throw new AssertionError("unexpected 435 target height: " + h435);
        int h358 = animCompactTargetH(694, 445, 1080, 358, 91);
        if (h358 < 116 || h358 > 126)
            throw new AssertionError("unexpected 358 target height: " + h358);
    }
""" + ratio + "\n" + target_method + "\n" + method + "\n}"
        with tempfile.TemporaryDirectory() as tmp:
            java = pathlib.Path(tmp) / 'Band.java'
            java.write_text(harness)
            subprocess.run(['java', str(java)], check=True)


class TooltipRegionTests(unittest.TestCase):
    def test_tooltip_drawn_in_front_at_1_to_1(self):
        import shutil
        import subprocess
        import tempfile

        if not shutil.which('java'):
            self.skipTest('JDK required for tooltip region geometry')
        source = OVERLAY.read_text()
        start = source.index('    static int[] animationRegions(')
        method = source[start:source.index('\n    }', start) + 6]
        tip_start = source.index('    static int[] animationRegions(int[] src, Rect dst, int borderX, int maxRow1H, int[] tip)', start)
        tip_method = source[tip_start:source.index('\n    }', tip_start) + 6]
        ratio = next(l for l in source.splitlines() if 'static final float ANIM_COMPACT_RATIO' in l)
        harness = """
class Tip {
    static class Rect {
        int left = 0, top = 1400, w, h;
        Rect() { this.w = 1080; this.h = 560; }
        Rect(int w, int h) { this.w = w; this.h = h; }
        int width() { return w; }
        int height() { return h; }
    }
    static void checkTail(int[] base, int[] r, int sx, int sy, int borderX, int tipX, int tipW) {
        int tlw = borderX, tipRight = tipX + tipW;
        // The front tooltip region is the last one (drawn on top of the base regions).
        int p = r.length - 8;
        int tsx = r[p], tsy = r[p+1], tsw = r[p+2], tsh = r[p+3];
        int tdx = r[p+4], tdy = r[p+5], tdw = r[p+6], tdh = r[p+7];
        if (tsx != sx + tipX || tsy != sy + 42 || tsw != tipW || tsh != 28)
            throw new AssertionError("uncut tooltip source wrong: " + tsx + "," + tsy + "," + tsw + "," + tsh);
        // 1:1 aspect ratio (uniform scale, never stretched).
        float scx = tdw / (float) tsw, scy = tdh / (float) tsh;
        if (Math.max(scx / scy, scy / scx) > 1.05f)
            throw new AssertionError("tooltip stretched: " + scx + " vs " + scy);
        // The right edge lands exactly where R2_TL draws tipRight and top lands exactly where R2_TL draws sy+42,
        // so the front region covers the timeline's own tooltip pixels pixel-for-pixel (no ghost tail or Y drift).
        for (int i = 0; i + 7 < base.length; i += 8) {
            if (base[i] == sx + tlw && base[i+1] <= sy + 42 && sy + 42 < base[i+1] + base[i+3]) {
                int dx = base[i+4], dy = base[i+5], dw = base[i+6], dh = base[i+7];
                int tlW = base[i+2], rsrcY = base[i+1], rsrcH = base[i+3];
                int wantRight = dx + Math.round((tipRight - tlw) * dw / (float) tlW);
                int wantTop = dy + Math.round((sy + 42 - rsrcY) * dh / (float) rsrcH);
                if (tdx + tdw != wantRight)
                    throw new AssertionError("tooltip right edge misaligned: " + (tdx + tdw) + " vs " + wantRight);
                if (tdy != wantTop)
                    throw new AssertionError("tooltip top misaligned: " + tdy + " vs " + wantTop);
                if (tdx >= dx)
                    throw new AssertionError("tooltip must extend left of the timeline: " + tdx + " vs " + dx);
                return;
            }
        }
        throw new AssertionError("R2_TL region not found");
    }
    public static void main(String[] args) {
        int[] src = {2374, 26, 656, 181};
        Rect dst = new Rect();
        int[] base = animationRegions(src, dst, 445, 91);
        if (base == null || base.length / 8 > 12) throw new AssertionError("base regions");
        // The tooltip crossing the border (border - 23 .. border + 151, y 42..70) adds one front region.
        int[] tip = {422, 42, 175, 28};
        int[] r = animationRegions(src, dst, 445, 91, tip);
        if (r == null) throw new AssertionError("tooltip region missing");
        if (r.length / 8 != base.length / 8 + 1)
            throw new AssertionError("expected one extra region: " + (r.length / 8));
        if (r.length / 8 > 12) throw new AssertionError("exceeded MAX_REGIONS (12): " + (r.length / 8));
        checkTail(base, r, 2374, 26, 445, 422, 175);
        // Also verify when sy > tipY (e.g. window parked in lower strip row at y=650).
        int[] lowSrc = {2374, 650, 694, 151};
        Rect dst435 = new Rect(1080, 435);
        int[] baseLow = animationRegions(lowSrc, dst435, 445, 91);
        int[] rLow = animationRegions(lowSrc, dst435, 445, 91, tip);
        if (rLow == null || rLow.length / 8 != baseLow.length / 8 + 1)
            throw new AssertionError("sy > tipY tooltip missing");
        checkTail(baseLow, rLow, 2374, 650, 445, 422, 175);
        // No tooltip -> unchanged; a tooltip fully off the gap -> unchanged.
        if (animationRegions(src, dst, 445, 91, null).length != base.length)
            throw new AssertionError("null tip should keep base regions");
        if (animationRegions(src, dst, 445, 91, new int[] {450, 42, 100, 28}).length != base.length)
            throw new AssertionError("timeline-only tooltip should not add a region");
        if (animationRegions(src, dst, 445, 91, new int[] {200, 42, 100, 28}).length != base.length)
            throw new AssertionError("left-only tooltip should not add a region");
        // Taller editor (splitV path) still gets the tooltip, still within MAX_REGIONS.
        int[] tall = {2372, 39, 694, 270};
        int[] baseTall = animationRegions(tall, new Rect(1080, 435), 445, 91);
        if (baseTall == null) throw new AssertionError("splitV base regions missing");
        int[] rTall = animationRegions(tall, new Rect(1080, 435), 445, 91, new int[] {422, 42, 175, 28});
        if (rTall == null || rTall.length / 8 != baseTall.length / 8 + 1)
            throw new AssertionError("splitV tooltip missing");
        if (rTall.length / 8 > 12) throw new AssertionError("splitV exceeded MAX_REGIONS: " + (rTall.length / 8));
    }
""" + ratio + "\n" + method + "\n" + tip_method + "\n}"
        with tempfile.TemporaryDirectory() as tmp:
            java = pathlib.Path(tmp) / 'Tip.java'
            java.write_text(harness)
            subprocess.run(['java', str(java)], check=True)

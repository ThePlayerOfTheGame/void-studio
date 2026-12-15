"""The Animation Editor's track list widened once when the app's bottom band shows it.

The editor's top-left row (the animation's name and its "..." menu: Save, Load, Import, Export) gets whatever width
the track list has left after the play buttons and the time boxes, and at the editor's starting track-list width that
is nothing: the play buttons sit over it. The editor keeps that width in its own state, changed only by dragging the
border between the track list and the timeline, so this drags that border (XTest) to a width where the row fits,
once each time the editor's tracks appear (it starts at its starting width again after being reopened), and leaves
the border alone after that (a width the user drags it to stays).

The app (MobileOverlay) posts the editor's picture rectangle to fill.py's /editor/tracklist while the band holds it.
"""

import threading
import time

import xlib

TARGET = 445          # the border's distance from the editor's left edge wanted (TRACK_LIST_START_WIDTH: row fits)
TIMELINE_ROOM = 190   # room kept for the timeline on the right (TIMELINE_MIN_WIDTH)
ATTEMPTS = 3          # drags tried per appearance (the first click on an unfocused editor can be its focus click)


def _same(a, b, tol=6):
    return abs(a[0] - b[0]) + abs(a[1] - b[1]) + abs(a[2] - b[2]) <= tol


def find_borders(rows, x0):
    """Candidate 2-px border left x positions in ROWS (lists of (r, g, b) starting at screen x X0):
    a 2 px line in one colour, distinct on its left or right in most rows and on each side in at
    least one row (shaded timeline rows share the border colour on its right, and scrollbar arrows
    or thumb share it on its left); ordered leftmost first."""
    any_hits = {}
    left_hits = {}
    right_hits = {}
    for row in rows:
        for i in range(1, len(row) - 2):
            p = row[i]
            if _same(p, row[i + 1], 2):
                dl = not _same(row[i - 1], p)
                dr = not _same(row[i + 2], p)
                if dl or dr:
                    any_hits[i] = any_hits.get(i, 0) + 1
                    if dl:
                        left_hits[i] = left_hits.get(i, 0) + 1
                    if dr:
                        right_hits[i] = right_hits.get(i, 0) + 1
    need = max(2, len(rows) - (2 if len(rows) >= 6 else 1))
    return [x0 + i for i in sorted(i for i, n in any_hits.items()
                                   if n >= need and left_hits.get(i, 0) >= 1 and right_hits.get(i, 0) >= 1)]


def find_border(rows, x0):
    """The leftmost candidate 2-px border left x in ROWS, or None."""
    hits = find_borders(rows, x0)
    return hits[0] if hits else None


def column_is_line(col_a, col_b):
    """Both columns of the candidate mostly one colour (70%): a border, not a button's edge.
    Uses the dominant matching pair rather than col_a[0] so a hover tooltip over '+' (which
    crosses the upper TrackListBorder) does not drop the border and un-slice the editor."""
    if not col_a or not col_b:
        return False
    counts = {}
    for a, b in zip(col_a, col_b):
        if _same(a, b, 2):
            key = (a[0] >> 2, a[1] >> 2, a[2] >> 2)
            counts[key] = counts.get(key, 0) + 1
    if not counts:
        return False
    best_key = max(counts, key=counts.get)
    ref = next(a for a, b in zip(col_a, col_b) if _same(a, b, 2) and (a[0] >> 2, a[1] >> 2, a[2] >> 2) == best_key)
    same = sum(1 for a, b in zip(col_a, col_b) if _same(a, ref, 2) and _same(b, ref, 2))
    return same >= 0.7 * len(col_a)


def topbar_dimmed(row):
    """True when an in-panel FocusedPrompt (Save As, PromoteToCurves, ChangeFPS, ...) has placed its dark
    CaptureFocus backdrop over the editor: the bright MediaControls icons in the top bar dim below ~125."""
    if not row:
        return False
    return max(max(p[0], p[1], p[2]) for p in row) < 125


# The '+' button's hover tooltip ("Add a new animation track"): an opaque 1-px bordered box that interrupts
# TrackListBorder below the 25 px header (e.g. x = border - 22 .. border + 158, y = 41 .. 71), crossing the
# 21 px duplicate left scrollbar gap that the compact layout slices out.
TIP_LEFT = 60                                # scan from border - 60 (box left edge is ~border - 22)
TIP_RIGHT = 210                              # to border + 210 (box right edge is ~border + 158)
TIP_TOP = 26                                 # scan below the 25 px header hairline so it never false-triggers
TIP_SCAN_H = 90                              # to y + 116 (box y = 41..71 sits inside)
TIP_MIN_W = 50                               # shortest accepted tooltip width
TIP_MAX_W = 320                              # longest accepted tooltip width


def _dominant_color(pixels):
    """Most frequent colour in PIXELS (quantised to 4-step bins to tolerate 1-2 px dithering), or None."""
    counts = {}
    for p in pixels:
        key = (p[0] >> 2, p[1] >> 2, p[2] >> 2)
        counts[key] = counts.get(key, 0) + 1
    if not counts:
        return None
    best = max(counts, key=counts.get)
    return next(p for p in pixels if (p[0] >> 2, p[1] >> 2, p[2] >> 2) == best)


def _is_vertical_frame(col, bg):
    """True when COL is a 1-px vertical tooltip frame: mostly one colour distinct from interior BG."""
    if not col:
        return False
    non_bg = [p for p in col if not _same(p, bg, 10)]
    if len(non_bg) < max(6, int(0.75 * len(col))):
        return False
    ref = _dominant_color(non_bg)
    same = sum(1 for p in non_bg if _same(p, ref, 14))
    return same >= max(6, int(0.75 * len(col)))


def find_tooltip(grid, gx0, gy0, border_x):
    """The '+' hover tooltip box in GRID (rows of (r, g, b) at screen origin (GX0, GY0)), or None.

    When a tooltip crosses TrackListBorder at BORDER_X, its opaque interior interrupts the solid vertical
    border line for 14..56 rows, and its 1-px left and right vertical borders stand out from the interior
    background on both sides of BORDER_X. Works in both dark and light themes and never false-triggers on
    an unbroken border, header hairline, or shaded timeline rows. Returns (x, y, w, h) in GRID's screen
    coordinates, or None."""
    if not grid or not grid[0]:
        return None
    w = len(grid[0])
    h = len(grid)
    bc = border_x - gx0
    if not (2 <= bc < w - 2) or h < 20:
        return None
    col = [row[bc] for row in grid]
    border_ref = _dominant_color(col)
    if border_ref is None:
        return None
    # Require the TrackListBorder itself to dominate the column so a dimmed/missing border returns None.
    if sum(1 for p in col if _same(p, border_ref, 10)) < int(0.45 * h):
        return None
    # Find the contiguous vertical gap where the tooltip interrupts TrackListBorder.
    gap_top = gap_bot = None
    in_gap = False
    for ri, p in enumerate(col):
        if not _same(p, border_ref, 10):
            if not in_gap:
                gap_top = ri
                in_gap = True
            gap_bot = ri
        elif in_gap:
            if 14 <= gap_bot - gap_top + 1 <= 56:
                break
            gap_top = gap_bot = None
            in_gap = False
    if gap_top is None or not (14 <= gap_bot - gap_top + 1 <= 56):
        return None
    top = max(0, gap_top - 1)
    bot = min(h - 1, gap_bot + 1)
    inter_rows = grid[gap_top:gap_bot + 1]
    # Sample interior background from the top/bottom padding rows right inside the tooltip at bc.
    pad_samples = [grid[gap_top][bc], grid[gap_bot][bc]]
    if gap_top + 1 <= gap_bot:
        pad_samples.append(grid[gap_top + 1][bc])
    bg = _dominant_color(pad_samples)
    if bg is None or _same(bg, border_ref, 10):
        return None
    x_left = None
    for c in range(bc - 1, -1, -1):
        if _is_vertical_frame([row[c] for row in inter_rows], bg):
            x_left = c
            break
    x_right = None
    for c in range(bc + 1, w):
        if _is_vertical_frame([row[c] for row in inter_rows], bg):
            x_right = c
            break
    if x_left is None or x_right is None:
        return None
    tip_w = x_right - x_left + 1
    tip_h = bot - top + 1
    if not (TIP_MIN_W <= tip_w <= TIP_MAX_W and 16 <= tip_h <= 60):
        return None
    return (gx0 + x_left, gy0 + top, tip_w, tip_h)


class TrackListWidener:
    def __init__(self):
        self.lock = threading.Lock()
        self.rect = None
        self.border_rel = 0
        self.tip_rel = None
        self.on_change = None
        self.wake = threading.Event()
        self.thread = None

    def border(self):
        """Relative x of the Animation Editor's TrackListBorder from its left edge, or 0 when not visible."""
        with self.lock:
            return self.border_rel

    def tip(self):
        """The '+' hover tooltip box (x, y, w, h) relative to the editor's top-left, or None when not up."""
        with self.lock:
            return self.tip_rel

    def _set_border(self, val):
        changed = False
        cb = None
        with self.lock:
            if self.border_rel != val:
                self.border_rel = val
                changed = True
                cb = self.on_change
        if changed and cb is not None:
            try:
                cb()
            except Exception:
                pass

    def _set_tip(self, val):
        changed = False
        cb = None
        with self.lock:
            if self.tip_rel != val:
                self.tip_rel = val
                changed = True
                cb = self.on_change
        if changed and cb is not None:
            try:
                cb()
            except Exception:
                pass

    def set(self, rect):
        """RECT (x, y, w, h): the editor's picture on the X screen, or None when the band no longer holds it."""
        with self.lock:
            self.rect = tuple(rect) if rect else None
            need_clear = self.rect is None
            if self.rect and not (self.thread and self.thread.is_alive()):
                self.thread = threading.Thread(target=self._run, name='tracklist', daemon=True)
                self.thread.start()
        if need_clear:
            self._set_border(0)
            self._set_tip(None)
        self.wake.set()

    def _run(self):
        d = None
        try:
            d = xlib.Display()
            done = False        # widened (or found wide) since the tracks appeared
            tries = 0
            missing = 0
            while True:
                with self.lock:
                    rect = self.rect
                if rect is None:
                    return
                x, y, w, h = rect
                border = self._border(d, x, y, w, h)
                if border is not None:
                    rel = border - x
                    # An in-panel modal prompt (Save As, PromoteToCurves, ChangeFPS) dims the whole editor:
                    # clear border_rel immediately so the app un-slices the prompt instead of cutting it in half.
                    mc_lo = max(x, border - 300)
                    mc_hi = max(mc_lo + 10, border - 130)
                    top = d.pixels(mc_lo, y + 12, mc_hi - mc_lo, 1)
                    if top and topbar_dimmed(top[0]):
                        border = None
                tip = self._tip(d, x, y, w, h, border) if border is not None else None
                if border is None:
                    missing += 1
                    self._set_border(0)
                    self._set_tip(None)
                    if missing >= 20:           # gone ~5 s (closed, hidden): its width starts over
                        done, tries = False, 0
                else:
                    missing = 0
                    self._set_border(border - x)
                    self._set_tip(tip)
                    target = min(TARGET, w - TIMELINE_ROOM)
                    if not done:
                        if border - x >= target - 15 or tries >= ATTEMPTS:
                            done = True
                        else:
                            tries += 1
                            self._drag(d, border + 1, y + int(h * 0.75), x + target)
                            continue
                self.wake.wait(0.25)
                self.wake.clear()
        except Exception as e:  # noqa: BLE001 (a helper: never take fill.py down)
            print('tracklist:', e, flush=True)
        finally:
            if d is not None:
                d.close()

    @staticmethod
    def _tip(d, x, y, w, h, border):
        """The '+' hover tooltip box (x, y, w, h) relative to the editor's top-left, or None when not up."""
        if border is None or h < 80:
            return None
        left = max(x, border - TIP_LEFT)
        right = min(x + w, border + TIP_RIGHT)
        top = y + TIP_TOP
        bottom = min(y + h, y + TIP_TOP + TIP_SCAN_H)
        if right - left < TIP_MIN_W or bottom - top < 40:
            return None
        grid = d.pixels(left, top, right - left, bottom - top)
        if not grid:
            return None
        box = find_tooltip(grid, left, top, border)
        if box is None:
            return None
        return (box[0] - x, box[1] - y, box[2], box[3])

    @staticmethod
    def _border(d, x, y, w, h):
        lo, hi = x + 150, x + w - 150
        if hi - lo < 20 or h < 80:
            return None
        ys = [y + 12] + [y + int(h * f) for f in (0.35, 0.45, 0.55, 0.65, 0.75, 0.85)] + [y + h - 8]
        rows = []
        for ry in ys:
            r = d.pixels(lo, ry, hi - lo, 1)
            if not r:
                return None
            rows.append(r[0])
        top, bottom = y + 6, y + h - 6
        for bx in find_borders(rows, lo):
            cols = d.pixels(bx, top, 2, bottom - top)
            if cols and column_is_line([c[0] for c in cols], [c[1] for c in cols]):
                return bx
        return None

    @staticmethod
    def _drag(d, x0, y, x1):
        """The way the editor's drag areas take a mouse: rest on the border first, press, then small steps."""
        XT, X = xlib.XT, xlib.X
        if XT is None:
            return

        def move(px):
            XT.XTestFakeMotionEvent(d.d, -1, int(px), int(y), 0)
            X.XFlush(d.d)

        for px, wait in ((x0 - 6, 0.1), (x0 - 2, 0.1), (x0, 0.3)):
            move(px)
            time.sleep(wait)
        XT.XTestFakeButtonEvent(d.d, 1, 1, 0)
        X.XFlush(d.d)
        time.sleep(0.15)
        step = 2 if x1 >= x0 else -2
        for px in range(x0 + step, x1 + step, step):
            move(px)
            time.sleep(0.02)
        move(x1)
        time.sleep(0.15)
        XT.XTestFakeButtonEvent(d.d, 1, 0, 0)
        X.XFlush(d.d)
        time.sleep(0.6)


WIDENER = TrackListWidener()

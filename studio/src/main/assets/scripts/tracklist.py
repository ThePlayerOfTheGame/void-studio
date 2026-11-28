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


def find_border(rows, x0):
    """The border's left x in ROWS (lists of (r, g, b) starting at screen x X0): a 2 px line in one colour,
    distinct on its left in most rows and on both sides in at least one row (shaded timeline rows share the border
    colour on its right, and a scrollbar thumb can touch its left in one row); the leftmost such."""
    left_hits = {}
    strict_hits = {}
    for row in rows:
        for i in range(1, len(row) - 2):
            p = row[i]
            if _same(p, row[i + 1], 2) and not _same(row[i - 1], p):
                left_hits[i] = left_hits.get(i, 0) + 1
                if not _same(row[i + 2], p):
                    strict_hits[i] = strict_hits.get(i, 0) + 1
    need = max(2, len(rows) - 1)
    hits = sorted(i for i, n in left_hits.items() if n >= need and strict_hits.get(i, 0) >= 1)
    return x0 + hits[0] if hits else None


def column_is_line(col_a, col_b):
    """Both columns of the candidate one colour from top to bottom (90%): a border, not a button's edge."""
    if not col_a or not col_b:
        return False
    first = col_a[0]
    same = sum(1 for a, b in zip(col_a, col_b) if _same(a, first, 2) and _same(b, first, 2))
    return same >= 0.9 * len(col_a)


def topbar_dimmed(row):
    """True when an in-panel FocusedPrompt (Save As, PromoteToCurves, ChangeFPS, ...) has placed its dark
    CaptureFocus backdrop over the editor: the bright MediaControls icons in the top bar dim below ~125."""
    if not row:
        return False
    return max(max(p[0], p[1], p[2]) for p in row) < 125


class TrackListWidener:
    def __init__(self):
        self.lock = threading.Lock()
        self.rect = None
        self.border_rel = 0
        self.on_change = None
        self.wake = threading.Event()
        self.thread = None

    def border(self):
        """Relative x of the Animation Editor's TrackListBorder from its left edge, or 0 when not visible."""
        with self.lock:
            return self.border_rel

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
                if border is None:
                    missing += 1
                    self._set_border(0)
                    if missing >= 20:           # gone ~5 s (closed, hidden): its width starts over
                        done, tries = False, 0
                else:
                    missing = 0
                    self._set_border(border - x)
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
    def _border(d, x, y, w, h):
        lo, hi = x + 150, x + w - 150
        if hi - lo < 20 or h < 80:
            return None
        rows = []
        for f in (0.35, 0.45, 0.55, 0.65, 0.75, 0.85):
            r = d.pixels(lo, y + int(h * f), hi - lo, 1)
            if not r:
                return None
            rows.append(r[0])
        bx = find_border(rows, lo)
        if bx is None:
            return None
        top, bottom = y + int(h * 0.4), y + int(h * 0.9)
        cols = d.pixels(bx, top, 2, bottom - top)
        if not cols or not column_is_line([c[0] for c in cols], [c[1] for c in cols]):
            return None
        return bx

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

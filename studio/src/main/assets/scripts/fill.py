"""Desktop mode: keep Roblox Studio's main window filling the whole X screen.

The X screen follows the phone's display (it changes size when the phone rotates), and there is no
window manager to maximize anything, so this checks every second and resizes Studio's main window when
it no longer matches (the persistent studiowin visibility watcher handles Windows resizing).
Exits when Studio has gone.

Mobile mode (/tmp/studio-droid-mode is "mobile W H", the phone view's size in pixels) shows only Studio's
3D view: the window still fills the X screen, and this fits the 3D view towards W x H
within a fixed framebuffer budget (Studio's panels around it keep their sizes) and where it is, and reports both in
/tmp/studio-droid-crop for the app ("screen SW SH", "crop X Y W H"). While a Studio dialog is open the
crop is lifted ("crop off") so the dialog can be reached.
"""
import os
import re
import math
import threading
from http.server import BaseHTTPRequestHandler, HTTPServer
import sys
import time

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import xlib  # noqa: E402

MODE = '/tmp/studio-droid-mode'
REQUEST = '/tmp/studio-droid-request'   # for the app: "places" (the touch layout asks for the place picker)
COMMAND = '/tmp/studio-droid-command'    # native mobile chrome: play/pause/stop/client/server, plugin actions
LOGS = os.path.expanduser(os.environ.get('WINEPREFIX', '/root/prefix')) + '/drive_c/users/' + os.environ.get('USER', 'user') \
    + '/AppData/Local/Roblox/logs'
CROP = '/tmp/studio-droid-crop'
# The X screen size. The persistent Windows helper reads it: Wine's monitor list in that long-running
# process does not follow the app's portrait/landscape resolution changes.
SCREEN = '/tmp/studio-droid-screen'
# One X connection for everything this loop looks at (xlib.py): no xwininfo/xdotool processes, which
# Android 12+ counts towards the app's child processes (its phantom process killer took the X server).
XD = None
LAST_SCREEN = None
TESTING = False


def display():
    global XD
    if XD is None:
        XD = xlib.Display()
    return XD


def screen():
    global LAST_SCREEN
    size = display().size()
    if size != LAST_SCREEN:
        LAST_SCREEN = size
        try:
            with open(SCREEN + '.part', 'w') as f:
                f.write('%d %d\n' % size)
            os.replace(SCREEN + '.part', SCREEN)
        except OSError:
            pass
    return size


def main_window(tree):
    """Studio's main window: the largest viewable top-level window named "... Roblox Studio"."""
    best = None
    for w in tree:
        if w.depth == 1 and w.viewable and w.name and 'Roblox Studio' in w.name and (not best or w.w * w.h > best.w * best.h):
            best = w
    return best


def mode():
    try:
        with open(MODE) as stream:
            return stream.read().strip()
    except OSError:
        return 'desktop'


LOWERED = set()   # surfaces put under the 3D view in mobile mode, raised again in desktop mode
PLAY = False       # the play client reported that the game and local character are loaded


def surfaces(tree):
    """Wine's Direct3D surfaces (the 3D view, some panels): X windows without a name or class of their
    own, under a 1x1 holder, placed on the screen rather than inside Studio's window."""
    return [w for w in tree if w.name is None and not w.cls and w.depth > 1]


def uncover(tree, view):
    """Puts any Direct3D surface stacked over the 3D view's top edge underneath it. Studio's document
    tab bar is such a strip, overlapping the view's top; in mobile mode only the 3D view shows, so all
    of it should."""
    vx, vy, vw, vh = view.geometry()
    for w in surfaces(tree):          # topmost first: everything after the view is below it
        if w.id == view.id:
            break
        if w.viewable and w.y <= vy < w.y + w.h and w.x < vx + vw and w.x + w.w > vx and w.w >= vw // 2 and w.h < vh // 4:
            display().lower(w.id)
            LOWERED.add(w.id)


def recover():
    """Desktop mode: the surfaces lowered for mobile mode back on top."""
    for win in LOWERED:
        display().raise_(win)
    LOWERED.clear()


def view_window(tree):
    """Studio's 3D view: the largest viewable Direct3D surface."""
    best = None
    for w in surfaces(tree):
        if w.viewable and w.w * w.h >= 10000 and (not best or w.w * w.h > best.w * best.h):
            best = w
    return best


def dialog_open(tree, main):
    """A Studio window other than the main one that someone has to see (dialogs, not tooltips)."""
    return any(w.depth == 1 and w.id != main.id and w.viewable and w.cls.startswith('steam_') and w.name is not None
               and w.w >= 200 and w.h >= 90 for w in tree)


def plugin_init_dialog(tree, main):
    """Studio's 400x130 "Initializing plugins..." modal, which can hang on cloud plugins."""
    return next((w for w in tree if w.depth == 1 and w.id != main.id and w.viewable
                 and w.name == 'Roblox Studio' and 300 <= w.w <= 600 and 80 <= w.h <= 200), None)


def fills(g, size):
    """Studio's window covers the screen: it starts at the left edge, is as wide, and reaches the bottom
    (its X window can start a little lower: Studio's menu bar is outside it)."""
    return bool(g) and abs(g[0]) <= 2 and abs(g[2] - size[0]) <= 12 and size[1] - 60 <= g[1] + g[3] <= size[1] + 12


def request(what):
    with open(REQUEST + '.part', 'w') as f:
        f.write(what + '\n')
    os.replace(REQUEST + '.part', REQUEST)


def read_command():
    try:
        with open(COMMAND) as stream:
            return stream.read().strip()
    except OSError:
        return ''


def clear_command():
    try:
        os.remove(COMMAND)
    except OSError:
        pass


def plugin_command(cmd):
    """Commands the touch plugin handles (the rest are Studio-level, handled here)."""
    return cmd in ('hideui', 'showui', 'undo', 'redo', 'play', 'file') or cmd.startswith(('tool:', 'tab:', 'play:'))


class StudioLog:
    """Requests the touch plugin prints ("[StudioDroid] places"): Studio writes its output to its log."""
    def __init__(self):
        self.path, self.pos = None, 0

    def poll(self):
        try:
            newest = max((os.path.join(LOGS, n) for n in os.listdir(LOGS) if n.endswith('_last.log') and '_Studio_' in n),
                         key=os.path.getmtime)
        except (OSError, ValueError):
            return []
        try:
            length = os.path.getsize(newest)
            fresh = newest != self.path or length < self.pos
            if fresh:
                self.path, self.pos = newest, 0
            with open(newest, 'rb') as f:
                f.seek(self.pos)
                data = f.read(65536)
        except OSError:
            return []
        self.pos += len(data)
        events = re.findall(rb'\[StudioDroid\] (\w+)', data)
        if fresh:
            # Recover layout/play readiness on helper restart, but never replay old file/place actions.
            keep = [e for e in events if e in (b'ui', b'ui0')][-1:]
            keep.extend(e for e in events if e in (b'playstarting', b'play', b'playend'))
            events = keep
        return events


def home_page(main):
    """Studio shows its start page (no place open): its main window is titled just "Roblox Studio"."""
    return (main.name or '').strip() == 'Roblox Studio'


def report(text):
    """Write the crop file only when it changes (the app reloads on every write)."""
    try:
        with open(CROP) as stream:
            if stream.read() == text:
                return
    except OSError:
        pass
    with open(CROP + '.part', 'w') as f:
        f.write(text)
    os.replace(CROP + '.part', CROP)


def report_page(screen, crop, page, ui):
    """The app's crop report. "ui" is the touch layout being on screen: until then, while a place is
    opening, the app keeps its loading cover instead of showing Studio's desktop UI. "play" lets the
    cover stay up until the play client has actually loaded the game."""
    report('screen %d %d\n%s\npage %s\nui %d\nplay %d\ntesting %d\n' % (screen[0], screen[1], crop, page,
                                                              1 if ui else 0, 1 if PLAY else 0,
                                                              1 if TESTING else 0))


class MobileFit:
    """Bounded, paced viewport fitting. Never grow buffers indefinitely to chase a stale surface."""
    def __init__(self):
        self.key = None
        self.attempts = 0
        self.pending = None
        self.changed = 0

    def reset(self):
        self.key = None

    def step(self, tree, target, size, main, page='place', ui=False):
        now = time.monotonic()
        key = (main.id, target, page, PLAY)
        if key != self.key:
            self.key, self.attempts, self.pending = key, 0, None
            self.changed = now
        if page == 'home':
            report_page(size, 'crop off', page, False)
            return
        # The simulator fits the phone inside this surface. Resizing the entire desktop
        # from its letterboxed device image feeds those bars back into chrome_h and can
        # grow several generations of GPU buffers during the heaviest part of startup.
        # The app supplies Play's correct phone aspect explicitly in the play command.
        if PLAY or TESTING:
            view = view_window(tree)
            if view:
                report_page(size, 'crop %d %d %d %d' % view.geometry(), page, ui)
                return
        if dialog_open(tree, main):
            # Cloud plugins can leave this modal open forever. The touch plugin is already mounted
            # (ui), so dismiss it and let the auto-hide loop remove the loading ScreenGui. Loading
            # dialogs are not for the user: the app keeps its cover instead of showing Studio's desktop.
            dlg = plugin_init_dialog(tree, main)
            if dlg and ui:
                display().click(dlg.x + dlg.w - 60, dlg.y + dlg.h - 38)
            report_page(size, 'crop off' if dlg else 'crop off dialog', page, ui)
            return
        view = view_window(tree)
        if not view:
            report_page(size, 'crop off', page, ui)
            return
        # Let Wine, Qt and DXVK finish the previous resize before measuring again. Reissuing a
        # different size every poll can allocate several generations of swapchains simultaneously.
        if self.pending:
            if size != self.pending and now - self.changed < 8:
                return
            if now - self.changed < 3:
                return
            self.pending = None
        if now - self.changed < 2:
            report_page(size, 'crop off', page, ui)
            return
        vx, vy, vw, vh = view.geometry()
        sw, sh = size
        W, H = target
        # Estimate desktop chrome from the current layout. Shrink the requested viewport until the
        # entire X screen fits the pixel budget, including the panels outside the visible crop.
        chrome_w, chrome_h = max(0, sw - vw), max(0, sh - vh)
        budget = 2_000_000 if os.environ.get('SD_LOW_MEMORY') == '1' else 6_000_000
        # A play-test client or a stale surface can be larger than the current X screen. Grow the
        # screen to contain it instead of giving up with the loading cover over a hidden Studio.
        mx, my, mw, mh = main.geometry()
        far_w, far_h = max(mx + mw, vx + vw), max(my + mh, vy + vh)
        if far_w > sw + 12 or far_h > sh + 12:
            gw = (max(sw, far_w + 12) + 7) // 8 * 8
            gh = max(sh, far_h + 12)
            if gw <= 4096 and gh <= 4096 and gw * gh <= budget and (gw, gh) != size:
                self.pending, self.changed = (gw, gh), now
                print('mobile grow %s -> %s' % (size, (gw, gh)), flush=True)
                report_page((gw, gh), 'crop off', page, ui)
                return
        scale = min(1.0, math.sqrt(budget / max(1, (W + chrome_w) * (H + chrome_h))))
        want = None
        for _ in range(60):
            ww = max(960, int(W * scale) + chrome_w + 12)
            ww = (ww + 7) // 8 * 8
            # Studio's minimum width can make the viewport wider than requested. Match its
            # height to that actual width so fitting it on the phone does not create black bars.
            viewport_w = max(1, ww - chrome_w)
            wh = max(540, round(viewport_w * H / max(1, W)) + chrome_h)
            if ww <= 4096 and wh <= 4096 and ww * wh <= budget:
                want = (ww, wh)
                break
            scale *= 0.95
        fits = abs(vw - W) <= 24 and abs(vh - H) <= 24
        if not fits and want and want != size and self.attempts < 3:
            self.attempts += 1
            self.pending, self.changed = want, now
            print('mobile resize %s -> %s (%d/3)' % (size, want, self.attempts), flush=True)
            report_page(want, 'crop off', page, ui)
            return
        # Use the entire actual view, even if Studio's dock minimums prevented an exact fit. The
        # renderer already scales it and maps touch coordinates; cropping to target could cut off UI.
        if vx >= 0 and vy >= 0 and vx + vw <= sw and vy + vh <= sh:
            uncover(tree, view)
            report_page(size, 'crop %d %d %d %d' % (vx, vy, vw, vh), page, ui)
        else:
            report_page(size, 'crop off', page, ui)


CAMERA_ZOOM = 0.0


class ModeHandler(BaseHTTPRequestHandler):
    """Loopback display state, plugin commands and accumulated editor-camera input."""
    def do_GET(self):
        if self.path == '/plugincmd':
            cmd = read_command()
            if cmd and plugin_command(cmd):
                clear_command()
            else:
                cmd = ''
            global CAMERA_ZOOM
            zoom, CAMERA_ZOOM = CAMERA_ZOOM, 0.0
            body = (cmd + '\nzoom %.9f\n' % zoom).encode()
        elif self.path == '/mode':
            body = (mode() + '\n').encode()
        else:
            self.send_error(404)
            return
        self.send_response(200)
        self.send_header('Content-Type', 'text/plain')
        self.send_header('Cache-Control', 'no-store')
        self.send_header('Content-Length', str(len(body)))
        self.end_headers()
        try:
            self.wfile.write(body)
        except (BrokenPipeError, ConnectionResetError):
            pass

    def do_POST(self):
        global CAMERA_ZOOM
        if self.path != '/camera/zoom':
            self.send_error(404)
            return
        try:
            length = int(self.headers.get('Content-Length', '0'))
            if not 0 < length <= 64:
                raise ValueError('invalid length')
            delta = float(self.rfile.read(length))
            if not math.isfinite(delta) or abs(delta) > 4:
                raise ValueError('invalid zoom')
        except (ValueError, OSError):
            self.send_error(400)
            return
        # HTTPServer dispatches one request at a time. Retain every increment until
        # the plugin polls, independently of the single pending toolbar command.
        CAMERA_ZOOM = max(-4.0, min(4.0, CAMERA_ZOOM + delta))
        self.send_response(204)
        self.send_header('Content-Length', '0')
        self.end_headers()

    def log_message(self, *_):
        pass

    def setup(self):
        super().setup()
        self.connection.settimeout(2)


def start_mode_server():
    server = HTTPServer(('127.0.0.1', 8791), ModeHandler)
    threading.Thread(target=server.serve_forever, daemon=True).start()
    return server


def studio_running():
    """From /proc rather than ps (no process each second)."""
    for pid in os.listdir('/proc'):
        if pid.isdigit():
            try:
                with open('/proc/%s/cmdline' % pid, 'rb') as f:
                    if b'RobloxStudioBeta' in f.read():
                        return True
            except OSError:
                pass
    return False


def handle_command(tree):
    """Studio-level controls from the app's top bar. F5 plays or pauses, Shift+F5 stops (Studio's own
    shortcuts); Client and Server are the play test's tabs, above the 3D view."""
    cmd = read_command()
    if not cmd or plugin_command(cmd):
        return   # the touch plugin takes its own commands (it reads them over HTTP)
    if cmd in ('pause', 'resume'):
        display().press(0xffc2)           # F5: play/pause
    elif cmd == 'stop':
        display().press(0xffc2, shift=True)
    elif cmd in ('client', 'server'):
        view = view_window(tree)
        if view:
            display().click(view.x + (78 if cmd == 'client' else 163), max(0, view.y - 16))
    clear_command()


def main():
    global PLAY, TESTING
    seen = time.monotonic()
    log, log_path, ui = StudioLog(), None, False
    fit = MobileFit()
    start_mode_server()
    while True:
        time.sleep(1)
        if studio_running():
            seen = time.monotonic()
        elif time.monotonic() - seen > 30:
            # Let the Android cover recover to the place picker if Wine/Studio was killed by the
            # device's low-memory killer instead of leaving a permanent loading screen.
            report('studio stopped\n')
            return 0
        m = mode().split()
        if not m or m[0] not in ('desktop', 'mobile'):
            continue
        tree = display().tree()
        size, win = screen(), main_window(tree)
        if not size or not win:
            continue
        events = log.poll()
        if log.path != log_path:
            log_path, ui = log.path, False
            PLAY, TESTING = False, False
        for what in events:
            if what in (b'places', b'openfile', b'import', b'importmodel', b'desktop'):
                PLAY = False
                request(what.decode())
            elif what == b'play':
                PLAY, TESTING = True, True
            elif what == b'playstarting':
                PLAY, TESTING = False, True
            elif what == b'playend':
                PLAY, TESTING = False, False
            elif what in (b'ui', b'ui0'):
                PLAY, TESTING = False, False
                ui = what == b'ui'
        handle_command(tree)
        try:
            target = tuple(map(int, m[1:3]))
        except ValueError:
            continue
        if m[0] == 'mobile' and len(target) == 2 and min(target) > 0:
            page = 'home' if home_page(win) else 'place'
            fit.step(tree, target, size, win, page, ui)
        else:
            fit.reset()
            if LOWERED:
                recover()


if __name__ == '__main__':
    sys.exit(main())

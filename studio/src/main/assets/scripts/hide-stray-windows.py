#!/usr/bin/env python3
"""Withdraw stale Studio X windows using authoritative Win32 visibility.

Wine sometimes leaves hidden windows mapped, including tool squares and closed dialogs.
A persistent studiowin helper reports Wine X ids and IsWindowVisible twice per second.
Only mapped Studio windows confirmed hidden for 1.5 seconds are withdrawn, and slivers (2 px
thin or less) whatever Win32 says. Otherwise missing or stale helper output leaves windows untouched. Enumerate root children without a WM.
A withdrawn window Win32 shows again is mapped again: Wine reuses it, still mapped as far as it knows.
Run --watch [WINE COMMAND...] to monitor, or -n [WINE COMMAND...] to inspect once.
"""
import ctypes
import fcntl
import os
import sys
import time
import subprocess
import threading

os.environ.setdefault('DISPLAY', ':0')
X = ctypes.CDLL('libX11.so.6')
X.XOpenDisplay.restype = ctypes.c_void_p
X.XCloseDisplay.argtypes = [ctypes.c_void_p]
X.XInternAtom.argtypes = [ctypes.c_void_p, ctypes.c_char_p, ctypes.c_int]
X.XInternAtom.restype = ctypes.c_ulong
X.XDefaultRootWindow.argtypes = [ctypes.c_void_p]
X.XDefaultRootWindow.restype = ctypes.c_ulong
X.XWithdrawWindow.argtypes = [ctypes.c_void_p, ctypes.c_ulong, ctypes.c_int]
X.XMapWindow.argtypes = [ctypes.c_void_p, ctypes.c_ulong]
X.XFree.argtypes = [ctypes.c_void_p]
X.XDefaultScreen.argtypes = [ctypes.c_void_p]
X.XSync.argtypes = [ctypes.c_void_p, ctypes.c_int]
X.XDisplayWidth.argtypes = X.XDisplayHeight.argtypes = [ctypes.c_void_p, ctypes.c_int]
X.XQueryTree.argtypes = [ctypes.c_void_p, ctypes.c_ulong, ctypes.POINTER(ctypes.c_ulong),
    ctypes.POINTER(ctypes.c_ulong), ctypes.POINTER(ctypes.POINTER(ctypes.c_ulong)), ctypes.POINTER(ctypes.c_uint)]

class Attributes(ctypes.Structure):
    _fields_ = [(n, t) for n, t in (
        ('x', ctypes.c_int), ('y', ctypes.c_int), ('width', ctypes.c_int), ('height', ctypes.c_int),
        ('border_width', ctypes.c_int), ('depth', ctypes.c_int), ('visual', ctypes.c_void_p),
        ('root', ctypes.c_ulong), ('klass', ctypes.c_int), ('bit_gravity', ctypes.c_int),
        ('win_gravity', ctypes.c_int), ('backing_store', ctypes.c_int),
        ('backing_planes', ctypes.c_ulong), ('backing_pixel', ctypes.c_ulong),
        ('save_under', ctypes.c_int), ('colormap', ctypes.c_ulong), ('map_installed', ctypes.c_int),
        ('map_state', ctypes.c_int), ('all_event_masks', ctypes.c_long),
        ('your_event_mask', ctypes.c_long), ('do_not_propagate_mask', ctypes.c_long),
        ('override_redirect', ctypes.c_int), ('screen', ctypes.c_void_p))]
X.XGetWindowAttributes.argtypes = [ctypes.c_void_p, ctypes.c_ulong, ctypes.POINTER(Attributes)]

def root_children(display):
    # Android embeds X without a window manager, so _NET_CLIENT_LIST is absent.
    root, parent, count = ctypes.c_ulong(), ctypes.c_ulong(), ctypes.c_uint()
    children = ctypes.POINTER(ctypes.c_ulong)()
    if not X.XQueryTree(display, X.XDefaultRootWindow(display), ctypes.byref(root),
                        ctypes.byref(parent), ctypes.byref(children), ctypes.byref(count)):
        return []
    result = list(children[:count.value]) if children else []
    if children:
        X.XFree(children)
    return result

# Windows vanish between calls; Xlib's default error handler would exit.
ERROR_HANDLER = ctypes.CFUNCTYPE(ctypes.c_int, ctypes.c_void_p, ctypes.c_void_p)(lambda d, e: 0)
X.XSetErrorHandler(ERROR_HANDLER)
CLASSES = ('steam_proton', 'steam_app_robloxstudio')
X.XGetWindowProperty.argtypes = [
    ctypes.c_void_p, ctypes.c_ulong, ctypes.c_ulong, ctypes.c_long, ctypes.c_long,
    ctypes.c_int, ctypes.c_ulong, ctypes.POINTER(ctypes.c_ulong), ctypes.POINTER(ctypes.c_int),
    ctypes.POINTER(ctypes.c_ulong), ctypes.POINTER(ctypes.c_ulong), ctypes.POINTER(ctypes.c_void_p)]


_atoms = {}


def atom(display, name):
    """XInternAtom once per name: it is a round trip, and scans run twice a second."""
    if name not in _atoms:
        _atoms[name] = X.XInternAtom(display, name, 0)
    return _atoms[name]


def prop(display, window, name):
    """Return a 32-bit format property as a list of integers (empty if unset)."""
    kind, fmt = ctypes.c_ulong(), ctypes.c_int()
    count, left, data = ctypes.c_ulong(), ctypes.c_ulong(), ctypes.c_void_p()
    X.XGetWindowProperty(display, window, atom(display, name), 0, 4096, 0, 0,
                         ctypes.byref(kind), ctypes.byref(fmt), ctypes.byref(count),
                         ctypes.byref(left), ctypes.byref(data))
    if not data.value:
        return []
    values = list(ctypes.cast(data, ctypes.POINTER(ctypes.c_ulong))[:count.value]) if fmt.value == 32 else []
    X.XFree(data)
    return values


def text_prop(display, window, name):
    kind, fmt = ctypes.c_ulong(), ctypes.c_int()
    count, left, data = ctypes.c_ulong(), ctypes.c_ulong(), ctypes.c_void_p()
    X.XGetWindowProperty(display, window, atom(display, name), 0, 256, 0, 0,
                         ctypes.byref(kind), ctypes.byref(fmt), ctypes.byref(count),
                         ctypes.byref(left), ctypes.byref(data))
    if not data.value:
        return ''
    value = ctypes.string_at(data, count.value).decode(errors='replace') if fmt.value == 8 else ''
    X.XFree(data)
    return value


# Each immutable snapshot is replaced by the reader thread in one assignment. MAIN_SNAPSHOT is Studio's own window as
# the helper found it (by its title, hidden or shown), kept only with the snapshot it came in: not the largest window
# on the X screen (a settings dialog laid out for a tablet tab is larger, and was taken for Studio's own).
visibility_snapshot = (0.0, {})
main_snapshot = (0.0, None)
# env.sh picks the helper built for this CPU (an ARM64 one runs without FEX).
STUDIOWIN = os.environ.get('STUDIOWIN', '/opt/studio-droid/scripts/studiowin.exe')

def read_visibility(process):
    global visibility_snapshot, main_snapshot
    main = None
    for line in process.stdout:
        if line.startswith('main '):
            try:
                main = int(line.split()[1], 16) or None
            except (ValueError, IndexError):
                main = None
            continue
        if not line.startswith('windows'):
            continue
        try:
            values = dict((int(item.split(':')[0], 16), bool(int(item.split(':')[1])))
                          for item in line.split()[1:])
        except (ValueError, IndexError):
            continue
        at = time.monotonic()
        visibility_snapshot = (at, values)
        main_snapshot = (at, main)

WS_CAPTION = 0x00C00000
WS_MINIMIZE = 0x20000000
AWAY = '/tmp/studio-droid-away'
AWAY_WAIT = 2.0

# Per-window caches keyed by X window id, pruned to root_children on each scan.
# WM_CLASS and whether a Wine top-level window carries WS_CAPTION do not change after creation;
# caching them avoids 2 synchronous X11 round trips per window on every 0.5 s scan.
_studio_cache = {}
_caption_cache = {}


def captioned(display, window, style=None):
    """A window with a title bar (a dialog), not a panel's or a popup's. STYLE: its _WINE_HWND_STYLE, when it was
    read already (scan): not asked of the X server again."""
    if style is None:
        cached = _caption_cache.get(window)
        if cached is not None:
            return cached
        style = prop(display, window, b'_WINE_HWND_STYLE')
        result = bool(style) and style[0] & WS_CAPTION == WS_CAPTION
        if style:
            _caption_cache[window] = result
        return result
    return bool(style) and style[0] & WS_CAPTION == WS_CAPTION


def scan(display, styles=None):
    """Return (Studio windows, strays among them); both are lists of X window ids. STYLES, a dict, gets each Studio
    window's _WINE_HWND_STYLE when freshly read (for captioned: no extra round trip)."""
    kids = root_children(display)
    live = set(kids)
    for gone in [w for w in _studio_cache if w not in live]:
        del _studio_cache[gone]
    for gone in [w for w in _caption_cache if w not in live]:
        del _caption_cache[gone]
    studio, strays, areas = [], [], {}
    lost = []
    observed, visible = visibility_snapshot
    main_observed, main = main_snapshot
    fresh = time.monotonic() - observed < 2
    attrs = Attributes()
    screen = (X.XDisplayWidth(display, 0), X.XDisplayHeight(display, 0)) if display else (1 << 30, 1 << 30)
    for window in kids:
        is_studio = _studio_cache.get(window)
        if is_studio is False:
            continue
        if is_studio is None:
            style = prop(display, window, b'_WINE_HWND_STYLE')
            if not style:
                continue  # Not a Wine window (or not styled yet).
            cls = text_prop(display, window, b'WM_CLASS').split('\0')[0]
            if cls not in CLASSES:
                if cls:
                    _studio_cache[window] = False
                continue  # Not a Studio window.
            _studio_cache[window] = True
            _caption_cache[window] = style[0] & WS_CAPTION == WS_CAPTION
            if styles is not None:
                styles[window] = style
        studio.append(window)
        mapped = X.XGetWindowAttributes(display, window, ctypes.byref(attrs)) and attrs.map_state == 2
        areas[window] = attrs.width * attrs.height
        # Require a fresh Windows snapshot, including this exact Wine X id. Missing/stale data
        # never hides anything. The X style property alone can remain visible after WM hide.
        hidden = fresh and visible.get(window) is False
        # A Studio window no more than 2 px thin shows nothing but a line across the picture (one
        # 350x1 window drew a white line mid-screen while Win32 still called it visible).
        sliver = attrs.width <= 2 or attrs.height <= 2
        if mapped and (hidden or sliver):
            strays.append(window)  # Windows hides it (or it is a sliver), X still shows it.
        elif (not mapped and fresh and visible.get(window) is True and not sliver
              and attrs.x < screen[0] and attrs.y < screen[1]
              and attrs.x + attrs.width > 0 and attrs.y + attrs.height > 0):
            lost.append(window)  # Windows shows it on the screen, X does not (see lost_windows).
    # Wine reports the main window as hidden while it is still resizing/painting during startup.
    # Withdrawing it leaves the whole Studio session unmapped, so always keep Studio's own window: the helper names it
    # by its title. Without that (an older helper, or no title yet) the largest window, as before.
    if strays and areas:
        keep = main if main_observed == observed and main in areas else max(areas, key=areas.get)
        strays = [window for window in strays if window != keep]
    lost_windows[:] = lost
    return studio, strays


# Studio windows Win32 calls visible, on the X screen, that X has unmapped (filled by scan). A tablet's Explorer +
# Properties pane window was floated, parked (tool park: SW_HIDE) and shown again by tool combine
# (SWP_SHOWWINDOW, WS_VISIBLE set), yet stayed unmapped: the side pane was black until the window was mapped by hand
# (Pixel Tablet emulator, 2026-12-08). Off-screen windows (parked panels) are left alone: Wine keeps those unmapped
# on purpose.
lost_windows = []


def watch(display, wine=None, stop_event=None, resize=None):
    runtime = os.environ.get('XDG_RUNTIME_DIR', '/tmp')
    lock = open(os.path.join(runtime, 'roblox-studio-stray-watch.lock'), 'a')
    try:
        fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
    except BlockingIOError:
        lock.close()
        return 0  # Another watcher already covers every Studio window.
    if wine is None:
        wine = sys.argv[sys.argv.index('--watch') + 1:] if '--watch' in sys.argv else []
    wine = list(wine) or ['/opt/soda/bin/wine']
    _atoms.clear()
    # A helper that cannot start would otherwise leave only a silent missing window snapshot.
    log = open(os.path.join(runtime, 'studiowin-watch.log'), 'w')
    process = None

    def ensure_helper():
        nonlocal process
        if process is None:
            process = subprocess.Popen(wine + [STUDIOWIN, 'visibility-watch',
                                               r'Z:\tmp\studio-droid-screen'],
                                       stdout=subprocess.PIPE, stderr=log, text=True)
            threading.Thread(target=read_visibility, args=(process,), daemon=True).start()

    def pause(seconds):
        if stop_event is not None:
            stop_event.wait(seconds)
        else:
            time.sleep(seconds)

    since = {}  # A window being shown is briefly "hidden" too: wait before acting.
    lost_since = {}  # Lost windows (scan) by when they were first seen lost.
    # Windows withdrawn here. Studio keeps some dialogs and shows the same window again (Studio Settings): Wine took
    # the window for still mapped, Win32 called it shown, and it never came back on the X screen (the File menu's
    # Studio Settings did nothing a second time, emulator, 2026-11-14). Mapped again once Win32 shows it.
    withdrawn = set()
    # Dialogs (a caption: _WINE_HWND_STYLE's WS_CAPTION) Win32 has shown: one hidden again was closed, and is withdrawn
    # at once, not after 1.5 s (the app showed the closed Studio Settings, unpainted, for that long). Panels hide and
    # show again as they are docked and floated: they wait as before.
    shown = set()
    idle_until = time.monotonic() + 180  # Studio takes a while to open its first window.
    try:
        while (stop_event is None or not stop_event.is_set()) and time.monotonic() < idle_until \
                and (process is None or process.poll() is None):
            styles = {}
            studio, strays = scan(display, styles)
            now = time.monotonic()
            if studio:
                idle_until = now + 60
            # Studio's sign-in page lives in the main window while Win32 reports it hidden; withdrawing it
            # would leave the mobile sign-in display black. Leave every window alone during sign-in, and
            # avoid spawning studiowin.exe until sign-in finishes (~100 MB saved on low-RAM phones).
            if os.path.exists('/tmp/studio-droid-signin'):
                since = {}
                # Unless fill.py asks for Studio's window to be filled again (a sign-in page that came up small):
                # studiowin does that, and after a cold start nothing else has started it.
                if resize is not None and resize.is_set():
                    ensure_helper()
                pause(0.5)
                continue
            ensure_helper()
            if process.poll() is not None:
                break
            observed, visible = visibility_snapshot
            fresh = now - observed < 2
            since = {window: since.get(window, now - 1.5 if window in shown else now) for window in strays}
            dirty = False
            for window, first in since.items():
                if now - first >= 1.5:
                    X.XWithdrawWindow(display, window, X.XDefaultScreen(display))
                    dirty = True
                    shown.discard(window)
                    if fresh and visible.get(window) is False:   # (not a sliver, withdrawn whatever Win32 says)
                        withdrawn.add(window)
            if fresh:
                shown = (shown | {w for w in studio if visible.get(w) is True
                                  and (w in shown or captioned(display, w, styles.get(w)))}) & set(studio)
            withdrawn &= set(studio)
            if fresh:
                for window in [w for w in withdrawn if visible.get(w) is True]:
                    X.XMapWindow(display, window)
                    dirty = True
                    withdrawn.discard(window)
            # Lost windows (scan): mapped again once Win32 has called them visible for 1.5 s (Wine maps a window it shows
            # itself well within that), unless minimized (Wine unmaps an iconic window, and IsWindowVisible stays true).
            lost_since = {window: lost_since.get(window, now) for window in lost_windows if window not in withdrawn}
            for window, first in list(lost_since.items()):
                if now - first < 1.5:
                    continue
                del lost_since[window]
                style = prop(display, window, b'_WINE_HWND_STYLE')
                if style and not style[0] & WS_MINIMIZE:
                    X.XMapWindow(display, window)
                    dirty = True
                    log.write('mapped lost window %#x\n' % window)
                    log.flush()
            if dirty:
                X.XSync(display, 0)
            pause(AWAY_WAIT if not since and os.path.exists(AWAY) else 0.5)
    finally:
        if process is not None:
            if process.poll() is None:
                process.terminate()
                try:
                    process.wait(timeout=3)
                except subprocess.TimeoutExpired:
                    process.kill()
                    process.wait()
            log.write('helper exited with %s\n' % process.poll())
        log.close()
        lock.close()
    return 0


def main():
    dry = '-n' in sys.argv[1:]
    display = ctypes.c_void_p(X.XOpenDisplay(None))
    if not display.value:
        print('Cannot open the X display (set DISPLAY and XAUTHORITY).', file=sys.stderr)
        return 1
    try:
        if '--watch' in sys.argv[1:]:
            return watch(display)
        wine = [arg for arg in sys.argv[1:] if arg != '-n'] or ['/opt/soda/bin/wine']
        result = subprocess.run(wine + [STUDIOWIN, 'visibility'],
                                stdout=subprocess.PIPE, text=True, timeout=10, check=True)
        # Reuse the stream reader for one complete authoritative snapshot.
        import io
        class Snapshot:
            stdout = io.StringIO(result.stdout)
        read_visibility(Snapshot())
        strays = scan(display)[1]
        for window in strays:
            print(('Stray ' if dry else 'Withdrew ') + hex(window) + ' style=' + str(prop(display, window, b'_WINE_HWND_STYLE')), flush=True)
            if not dry:
                X.XWithdrawWindow(display, window, X.XDefaultScreen(display))
        X.XSync(display, 0)
        if not strays:
            print('No stray windows.')
        return 0
    finally:
        X.XCloseDisplay(display)


if __name__ == '__main__':
    sys.exit(main())

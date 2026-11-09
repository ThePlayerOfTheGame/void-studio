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
import json
import shlex
import signal
import subprocess
import threading
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import sys
import time

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import xlib  # noqa: E402
from controlbridge import Controls  # noqa: E402
from studiomenu import StudioMenus  # noqa: E402
import pluginicons  # noqa: E402

MODE = '/tmp/studio-droid-mode'
THEME = '/tmp/studio-droid-theme'
CLOSING = '/tmp/studio-droid-closing'  # studio.sh close: when Studio was last asked to close
REQUEST = '/tmp/studio-droid-request'   # for the app: "places" (the touch layout asks for the place picker)
COMMAND = '/tmp/studio-droid-command'    # native mobile chrome: play/pause/stop/client/server, plugin actions
SCRIPT_DOC = '/tmp/studio-droid-script.json'        # the open script, from the touch plugin, for the app's editor
SCRIPT_EDIT = '/tmp/studio-droid-script-edit.json'  # the app editor's latest edit, for the touch plugin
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
SIDE = 0              # mobile mode: the X screen's strip right of Studio's window for Explorer and Properties
TESTING = False
# While the app shows Studio's sign-in page (it creates this file), the page's card for the app's portrait
# layout: "signin X Y W H" in X pixels, else ''.
SIGNIN = '/tmp/studio-droid-signin'
STUDIO_START = '/tmp/studio-droid-studio-start'   # touched by studio.sh as it starts Studio
SIGNIN_CARD = ''
MENUS = StudioMenus()
MENUS_CHECK = [0.0, None]   # next check time, the running check
SCRIPT = False      # a script is open in Studio's editor (the touch plugin's "script"/"noscript")
# A "noscript" counts once it has lasted NOSCRIPT_SETTLE seconds: as a script's window is floated or a panel's tab
# changes, Studio's active script is gone for a moment ("script", "noscript", "script"), and with the two lines
# read in different looks the app showed the script, the 3D view, then the script again.
NOSCRIPT_SETTLE = 0.8
NOSCRIPT_AT = [None]
TABS = ''           # Studio's open script tabs, JSON from the touch plugin ("tabs [...]"), for the app's tab strip
PLUGIN_UI = ''      # title of the plugin panel opened from the app's Plugins ribbon ("pluginui TITLE"/"pluginui0")
SIGNED_IN = False   # Studio's log says the sign-in went through: the app covers the page as it changes
SIGNIN_READY_AT = 0.0  # login plugin started; allow its first frames to render before revealing it
SIGNED_OUT = False  # Studio's own login failed (e.g. Roblox revoked the account's token): its sign-in page is up


def display():
    global XD
    if XD is None:
        XD = xlib.Display()
    return XD


def screen():
    """The X screen's size. studiowin fills /tmp/studio-droid-screen's rectangle with Studio's main window: the
    screen less the panel strip on its right in mobile mode (SIDE)."""
    global LAST_SCREEN
    size = display().size()
    if (size, SIDE) != LAST_SCREEN:
        LAST_SCREEN = (size, SIDE)
        try:
            with open(SCREEN + '.part', 'w') as f:
                f.write('%d %d\n' % (max(200, size[0] - SIDE), size[1]))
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


def theme():
    """The app's theme (StudioTheme.record): "dark auto", "light light"... the effective one first."""
    try:
        with open(THEME) as stream:
            return stream.read().strip() or 'dark auto'
    except OSError:
        return 'dark auto'


LOWERED = set()   # surfaces put under the 3D view in mobile mode, raised again in desktop mode
PLAY = False       # the play client reported that the game and local character are loaded


def surfaces(tree):
    """Wine's Direct3D surfaces (the 3D view, some panels): X windows without a name or class of their
    own, under a 1x1 holder, placed on the screen rather than inside Studio's window."""
    return [w for w in tree if w.name is None and not w.cls and w.depth > 1 and not tool_surface(w)]


def tool_surface(w):
    """The Explorer plugin's panel (tool_window_step): a Direct3D surface too, as large as the 3D view or larger.
    Wine keeps it at the top left of the screen (not where its window is), under the window's title bar: the
    panel's size there. The 3D view is always lower down, below Studio's ribbon."""
    size = TOOL_WINDOW['size']
    return bool(size) and w.y < 60 and abs(w.w - (size[0] - TOOL_CHROME[0])) <= 4 \
        and abs(w.h - (size[1] - TOOL_CHROME[1])) <= 4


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


CLIENT_SURFACE = [None]   # the play test's client view, seen while it was the only surface


def play_view(tree, client_screen=None, client=True):
    """A play test's game view. The Client and Server views are both Direct3D surfaces, and after
    switching sides the other side's stays mapped (even over this one): the client's is the surface that
    was alone before the first switch; else the one shaped like the client's screen (its emulated phone);
    else the largest. The server's is the other one."""
    found = [w for w in surfaces(tree) if w.viewable and w.w * w.h >= 10000]
    if not found:
        return None
    if len(found) == 1:
        if client:
            CLIENT_SURFACE[0] = found[0].id
        return found[0]
    known = [w for w in found if w.id == CLIENT_SURFACE[0]]
    if known:
        if client:
            return known[0]
        others = [w for w in found if w.id != CLIENT_SURFACE[0]]
        return max(others, key=lambda w: w.w * w.h)
    largest = max(found, key=lambda w: w.w * w.h)
    if not client or not client_screen or min(client_screen) <= 0:
        return largest
    want = client_screen[0] / client_screen[1]
    sized = [w for w in found if w.w * w.h >= largest.w * largest.h * 0.2]
    return min(sized, key=lambda w: (round(abs(w.w / w.h - want), 2), -w.w * w.h))


def picture_rect(view, main):
    """The 3D view's picture on the X screen. Its X window's reported position leaves out Studio's window
    origin: with the frame and title bar above and left of the screen, the picture is drawn that far up and
    left of it (here 4 px left, 30 px up). Cropping the reported rectangle showed Studio's bezel and command
    bar under the picture."""
    x, y, w, h = view.geometry()
    return x + main.x, y + main.y, w, h


def is_dialog(w, main):
    """A Studio window other than the main one that someone has to see: dialogs, not Qt's popups (menus, which
    the app shows itself and studiomenu.dll keeps off screen; the script editor's autocomplete, shown where it
    is; tooltips)."""
    return (w.depth == 1 and w.id != main.id and w.viewable and w.cls.startswith('steam_') and w.name is not None
            and w.w >= 200 and w.h >= 90 and not w.popup and w.x > -10000 and not floating_panel(w, main)
            and not script_window(w) and not strip_window(w, main))


def strip_window(w, main):
    """Explorer's, Properties' or the script's window (not a dialog): any of Studio's beside its main window (the
    panel strip, or off the screen), or one of their size anywhere: Qtitan shows a new one somewhere else for a
    moment before it is moved into the strip, and that was taken for a dialog (an empty one)."""
    if w.name != 'RobloxStudio' or not SIDE:
        return False
    if w.x >= main.x + main.w - 8:
        return True
    sizes = [s for s in (TOOL_WINDOW['size'], SCRIPT_WINDOW.get('size')) if s]
    return any(abs(w.w - s[0]) <= 16 and abs(w.h - s[1]) <= 64 for s in sizes)


def floating_panel(w, main):
    """The plugin panel the app shows, floated over the 3D view (studiomenu.dll "tool show"): its own window, but
    not a dialog. Any of Studio's windows of that name while one is up."""
    return bool(PLUGIN_UI or FLOATER[0]) and w.name in ('RobloxStudio', PLUGIN_UI, FLOATER[0])


def dialog_open(tree, main):
    return any(is_dialog(w, main) for w in tree)


def dialog_window(tree, main):
    """The dialog someone has to answer (Auto Recovery, save prompts...): the largest one open."""
    found = [w for w in tree if is_dialog(w, main)]
    return max(found, key=lambda w: w.w * w.h, default=None)


def dialog_crop(dlg, size, margin=12):
    """The dialog plus a margin, kept on the screen: the app fits it on the phone so it can be tapped."""
    x0, y0 = max(0, dlg.x - margin), max(0, dlg.y - margin)
    x1, y1 = min(size[0], dlg.x + dlg.w + margin), min(size[1], dlg.y + dlg.h + margin)
    return 'crop %d %d %d %d dialog' % (x0, y0, x1 - x0, y1 - y0)


class DialogMirror:
    """A Studio dialog read for the app's native sheet: its title, texts, buttons and checkboxes, from
    studiodialog.exe (UI Automation). Read once per dialog (a few tries while Qt fills it in); None
    when it can't be read, and the app shows Studio's dialog itself, zoomed, as before."""
    def __init__(self):
        self.key, self.info, self.tries, self.next = None, None, 0, 0.0

    def helper(self, *args, timeout=10):
        wine, exe = os.environ.get('WINE'), os.environ.get('STUDIODIALOG')
        if not wine or not exe or not os.path.isfile(exe):
            return None
        try:
            return subprocess.run(shlex.split(wine) + [exe] + [str(a) for a in args], capture_output=True,
                                  timeout=timeout, text=True, errors='replace')
        except (OSError, subprocess.TimeoutExpired):
            return None

    def read(self, dlg, main_name=None):
        """The dialog's contents if read, else None; a read runs in the background (UI Automation takes seconds
        under Wine): the loop keeps reporting meanwhile, so the app learns at once when the dialog closes
        (a place opening behind a "Save changes?" prompt got its loading cover back seconds late)."""
        key = (dlg.id, dlg.name, dlg.w, dlg.h)
        if key != self.key:
            self.key, self.info, self.tries, self.next = key, None, 0, 0.0
        now = time.monotonic()
        busy = getattr(self, 'thread', None) is not None and self.thread.is_alive()
        if self.info is None and self.tries < 4 and now >= self.next and not busy:
            self.tries += 1
            self.next = now + 1.5

            def work(key=key, name=dlg.name, w=dlg.w, h=dlg.h, window=dlg.id):
                # Qt's own accessibility first (studiomenu.dll): UI Automation under Wine is slow and
                # finds nothing in some of Studio's dialogs.
                info = MENUS.ask('dialog %d %d' % (w, h))
                if info and info.get('buttons'):
                    info['via'] = 'qt'
                else:
                    info = (save_prompt(dlg, main_name) or recovery_prompt(dlg, main_name)) if info is not None else None
                if not info:
                    done = self.helper('read', name, w, h)
                    try:
                        info = json.loads(done.stdout.strip().splitlines()[-1]) if done and done.returncode == 0 else None
                    except (ValueError, IndexError):
                        info = None
                if info and info.get('buttons') and self.key == key:
                    info['window'] = window
                    self.info = info
            self.thread = threading.Thread(target=work, name='dialog read', daemon=True)
            self.thread.start()
        return self.info

    def reading(self):
        """Still trying to read the dialog: the app shows a plain background, not Studio's dialog, meanwhile."""
        busy = getattr(self, 'thread', None) is not None and self.thread.is_alive()
        return self.info is None and (busy or self.tries < 4)

    def answer(self, cmd):
        """"dialog press N" / "dialog toggle N" from the app's sheet, on the dialog last read."""
        parts = cmd.split()
        info = self.info
        if not info or len(parts) != 3 or parts[1] not in ('press', 'toggle') or not parts[2].isdigit():
            return
        n = int(parts[2])
        # Read through Qt (no UI Automation patterns): a click where Studio drew it, as for a missing Invoke.
        done = None if info.get('via') == 'qt' else \
            self.helper(parts[1], info['title'], info['rect'][2], info['rect'][3], n)
        if not done or done.returncode != 0:
            items = info.get('buttons' if parts[1] == 'press' else 'checks', [])
            if n < len(items):
                x, y, w, h = items[n]['rect']
                display().click(x + w // 2, y + h // 2)
        if parts[1] == 'toggle':
            self.key = None   # read again: the checkbox changed
        else:
            self.info = None
            self.next = time.monotonic() + 1.0


DIALOG = DialogMirror()


def button_row(x, y, w, h):
    """The buttons along the bottom of a dialog Studio draws as one surface, as [x, y, w, h] in X pixels,
    left to right: runs of non-background pixels on the lower rows, apart by a background gap."""
    xd = xlib.Display()
    try:
        top = y + h // 2
        rows = xd.pixels(x, top, w, h - h // 2)
    finally:
        xd.close()
    if not rows:
        return []
    counts = {}
    for row in rows:
        for px in row:
            counts[px] = counts.get(px, 0) + 1
    bg = max(counts, key=counts.get)   # the content's own colour, around the buttons
    margin = max(4, w // 40)

    def runs(row):
        out, start = [], None
        for i in range(margin, w - margin):
            on = sum(abs(a - b) for a, b in zip(row[i], bg)) > 24
            if on and start is None:
                start = i
            elif not on and start is not None:
                out.append((start, i - start))
                start = None
        return [r for r in out if r[1] >= 24]   # buttons, not text specks or a frame line

    found = [runs(row) for row in rows]
    best_y = max(range(len(rows)), key=lambda k: len(found[k]))   # the first row with the most runs
    best = found[best_y]
    if not best:
        return []
    # The buttons' height: the rows around best_y where the first button's left edge is still filled
    # (its label breaks the runs on the rows it crosses).
    edge = best[0][0] + 3

    def filled(k):
        return sum(abs(a - b) for a, b in zip(rows[k][edge], bg)) > 24
    first = last = best_y
    while first > 0 and filled(first - 1):
        first -= 1
    while last < len(rows) - 1 and filled(last + 1):
        last += 1
    return [[x + bx, top + first, bw, last - first + 1] for bx, bw in best]


def save_prompt(dlg, main_name):
    """Studio's "Save changes?" prompt when the app asked Studio to close: it is drawn as one surface
    (no text or buttons for UI Automation or Qt's accessibility), so its known contents with the
    buttons where they are drawn. None for anything else (shown zoomed, as before)."""
    try:
        with open(CLOSING) as f:
            asked = float(f.read().strip())
    except (OSError, ValueError):
        return None
    if dlg.name != 'RobloxStudio' or not 0 <= time.time() - asked <= 120:
        return None
    buttons = button_row(dlg.x, dlg.y, dlg.w, dlg.h)
    if len(buttons) != 3:
        return None
    place = re.split(r'[\\/]', (main_name or '').replace(' - Roblox Studio', '').strip())[-1]
    return {'title': 'Save changes?', 'rect': [dlg.x, dlg.y, dlg.w, dlg.h], 'via': 'qt',
            'text': ['Save changes to %s?' % place if place else 'Save your changes before closing?'],
            'buttons': [{'name': n, 'rect': r, 'enabled': True} for n, r in zip(("Save", "Don't Save", "Cancel"), buttons)],
            'checks': []}


AUTOSAVES = os.path.join(os.path.dirname(LOGS), 'RobloxStudio', 'AutoSaves')


def recovery_files(place=None):
    """Studio's auto-recovery copies (AutoSaves/<place>_AutoRecovery_<n>.rbxl), of PLACE or of any place."""
    try:
        names = os.listdir(AUTOSAVES)
    except OSError:
        return []
    return [n for n in names if re.fullmatch(r'(.+)_AutoRecovery_\d+\.rbxl', n)
            and (place is None or n.rsplit('_AutoRecovery_', 1)[0] == place)]


def recovery_prompt(dlg, main_name):
    """Studio's "Auto Recovery File Found" prompt, shown when a place with an auto-recovery copy opens. Like
    the save prompt it is drawn as one surface with nothing for Qt or UI Automation to read, so its known
    contents with the buttons where they are drawn (Review, Ignore). None for anything else."""
    if dlg.name != 'RobloxStudio':
        return None
    place = re.split(r'[\\/]', (main_name or '').replace(' - Roblox Studio', '').strip())[-1]
    place = re.sub(r'\.rbxlx?$', '', place) if place and place != 'Roblox Studio' else None
    if not recovery_files(place):   # (the main window can still be titled "Roblox Studio" while it opens)
        return None
    buttons = button_row(dlg.x, dlg.y, dlg.w, dlg.h)
    if len(buttons) != 2:
        return None
    return {'title': 'Recovered work found', 'rect': [dlg.x, dlg.y, dlg.w, dlg.h], 'via': 'qt',
            'text': ['Studio kept a recovery copy of %s that may have newer work than the saved file.'
                     % (place or 'this place'),
                     'Review opens the copy. Ignore opens the saved file.'],
            'buttons': [{'name': n, 'rect': r, 'enabled': True} for n, r in zip(('Review', 'Ignore'), buttons)],
            'checks': []}


def orphan_webview(procs=None):
    """WebView2 helpers (--type=gpu-process, renderer...) whose browser process is gone. Studio's WebView2
    browser exits after the start page or sign-in but its GPU process stayed, holding 618 MB of a 6 GB
    POCO F1 that a large place needed. PROCS: [(pid, cmdline)], read from /proc when None."""
    if procs is None:
        procs = []
        for entry in os.listdir('/proc'):
            if entry.isdigit():
                try:
                    with open('/proc/%s/cmdline' % entry, 'rb') as f:
                        procs.append((int(entry), f.read().replace(b'\0', b' ').decode(errors='replace')))
                except OSError:
                    continue
    webview = [(pid, cmd) for pid, cmd in procs if 'msedgewebview2.exe' in cmd]
    if any('--type=' not in cmd for _, cmd in webview):
        return []
    return [pid for pid, _ in webview]


WEBVIEW_CHECK = [0.0]


def reap_webview():
    if time.monotonic() < WEBVIEW_CHECK[0]:
        return
    WEBVIEW_CHECK[0] = time.monotonic() + 10
    for pid in orphan_webview():
        try:
            os.kill(pid, signal.SIGKILL)
            print('[studio-droid] ended WebView2 helper %d (its browser had exited)' % pid, flush=True)
        except OSError:
            pass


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


def take_command():
    """The command, taken (renamed away, then read): a newer one the app writes meanwhile is a new file, where
    reading then removing the file had removed it unread (a quick tap on another tab was lost)."""
    taken = COMMAND + '.taken'
    try:
        os.replace(COMMAND, taken)
    except OSError:
        return ''
    try:
        with open(taken) as stream:
            return stream.read().strip()
    except OSError:
        return ''
    finally:
        try:
            os.remove(taken)
        except OSError:
            pass


def write_command(cmd):
    """A command as the app writes them, for the touch plugin to take (fill.py's own fallbacks)."""
    try:
        with open(COMMAND + '.part', 'w') as f:
            f.write(cmd)
        os.replace(COMMAND + '.part', COMMAND)
    except OSError:
        pass


def clear_command():
    try:
        os.remove(COMMAND)
    except OSError:
        pass


def plugin_command(cmd):
    """Commands the touch plugin handles (the rest are Studio-level, handled here)."""
    return cmd in ('hideui', 'showui', 'undo', 'redo', 'play', 'file', 'parts', 'insertobject', 'closescript',
                   'pluginui', 'pluginpress', 'closepluginui') \
        or cmd.startswith(('tool:', 'tab:', 'play:', 'tapat ', 'scripttab ', 'openscript ', 'closetab '))


def studio_log(path):
    """Whether the log was started by the current Studio (studio.sh stamps each start)."""
    try:
        return os.path.getctime(path) >= os.path.getmtime(STUDIO_START) - 2
    except OSError:
        return False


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
        # File > Experience/Avatar Settings and Manage Audience carry the place's universe id.
        # File > NAME through Studio's menu ("menu NAME", "export NAME") carries the item's name.
        events = re.findall(rb'\[StudioDroid\] ((?:experiencesettings|avatarsettings|audience) \d+|(?:pluginui|menu|export|tabs) [^\r\n]+|\w+)', data)
        # The first log lines of a sign-in that went through (the QR code or code redeemed, or the browser's
        # auth code arriving). Studio's page turns white from here until the app leaves it.
        if re.search(rb'Redeeming QR code|restartAutomaticLoginWithNewCookie|login \[end\]\[success\]', data):
            events.append(b'signedin')
        # Only this Studio's log: until it creates one, the newest is the previous session's.
        if re.search(rb'login \[end\]\[failure\]', data) and studio_log(newest):
            events.append(b'signedout')
        if re.search(rb'Running plugin sabuiltin_LoginPage\.rbxm', data):
            try:
                if os.path.getmtime(newest) >= os.path.getmtime(SIGNIN):
                    events.append(b'signinready')
            except OSError:
                pass
        if fresh:
            # Recover layout/play readiness on helper restart, but never replay old file/place actions.
            keep = [e for e in events if e in (b'ui', b'ui0')][-1:]
            keep.extend([e for e in events if e in (b'script', b'noscript')][-1:])
            keep.extend([e for e in events if e.startswith(b'tabs ')][-1:])
            keep.extend([e for e in events if e == b'pluginui0' or e.startswith(b'pluginui ')][-1:])
            keep.extend(e for e in events if e in (b'playstarting', b'play', b'playend'))
            keep.extend(e for e in events if e in (b'signinready', b'signedin', b'signedout'))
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


def signin_card(tree, win):
    """Studio's sign-in page is one fixed-size card (880 x 494 at 96 DPI) centred in Studio's main window
    below its 26-pixel top strip (measured at 2264x943 and 1920x1080). The app shows its pieces stacked."""
    global SIGNED_IN, SIGNIN_READY_AT
    if not os.path.exists(SIGNIN):
        SIGNED_IN = False
        SIGNIN_READY_AT = 0.0
        # Not a sign-in the app asked for: Studio fell back to its sign-in page (a place opened with it waits
        # forever), so the app switches to its sign-in screen.
        return 'signin out\n' if SIGNED_OUT else ''
    if SIGNED_IN:
        return 'signin done\n'
    if SIGNED_OUT and not SIGNIN_READY_AT:
        SIGNIN_READY_AT = time.monotonic() + 2.0   # the page was already up before the app's marker
    if not SIGNIN_READY_AT or time.monotonic() < SIGNIN_READY_AT:
        return 'signin loading\n'
    scale = int(os.environ.get('SD_DPI', '96') or 96) / 96
    cw, ch, strip = round(880 * scale), round(494 * scale), round(26 * scale)
    x, y, w, h = win.geometry()
    return 'signin %d %d %d %d\n' % (x + (w - cw) // 2, y + strip + (h - strip - ch) // 2, cw, ch)


def report_page(screen, crop, page, ui, dialog=None, reading=False):
    """The app's crop report. "ui" is the touch layout being on screen: until then, while a place is
    opening, the app keeps its loading cover instead of showing Studio's desktop UI. "play" lets the
    cover stay up until the play client has actually loaded the game."""
    report('screen %d %d\n%s\npage %s\nui %d\nplay %d\ntesting %d\n' % (screen[0], screen[1], crop, page,
                                                              1 if ui else 0, 1 if PLAY else 0,
                                                              1 if TESTING else 0)
           + SIGNIN_CARD
           + ('script 1\n' if SCRIPT and not PLAY and not TESTING else '')
           + ('tabs %s\n' % TABS if TABS and TABS != '[]' and not PLAY and not TESTING else '')
           + ('pluginui %s\n' % (PLUGIN_UI or FLOATER[0]) if (PLUGIN_UI or FLOATER[0]) and not PLAY and not TESTING else '')
           + ('toolsize %d %d %d %d\n' % (TOOL_WINDOW['size'] + (TOOL_WINDOW['x'], TOOL_WINDOW['slot']))
              if TOOL_WINDOW['size'] and TOOL_WINDOW['x'] > 6 and not PLAY and not TESTING else '')
           + ('dialog ' + json.dumps(dialog, separators=(',', ':'), ensure_ascii=True) + '\n' if dialog else '')
           + ('dialogread 1\n' if reading and not dialog else '')
           + ('menujob 1\n' if not dialog and time.monotonic() < MENU_WAIT[0] else '')
           + ''.join('popup %d %d %d %d\n' % tuple(p) for p in POPUPS[0][:4] if len(p) == 4))


class MobileFit:
    """Bounded, paced viewport fitting. Never grow buffers indefinitely to chase a stale surface."""
    def __init__(self):
        self.key = None
        self.attempts = 0
        self.pending = None
        self.changed = 0
        # Fitted (a crop reported) for the last key: a new target on the same Studio window (the tools row shown
        # or hidden, the phone turned) is then refitted at once, without the start's pauses (seconds of a
        # blank view each time the tools were toggled).
        self.fitted = False
        self.quick = False
        # The 3D view's rectangle when the last size was asked for: a quick refit measures again only once Studio has
        # laid its view out for the new size (measured before, the old view asked for the same change twice).
        self.view_asked = None
        self.view_seen = (None, 0)
        self.size_asked = None

    def busy(self):
        """A refit is under way: the main loop looks more often (the new screen size and Studio's new layout are
        noticed in a tenth of a second, not up to a second later each)."""
        return self.pending is not None or time.monotonic() - self.changed < 6

    def reset(self):
        self.key = None

    def step(self, tree, target, size, main, page='place', ui=False):
        now = time.monotonic()
        key = (main.id, target, page, PLAY, SIDE)
        if key != self.key:
            self.quick = bool(self.fitted and self.key and self.key[0] == main.id and self.key[2:] == key[2:])
            self.key, self.attempts, self.pending, self.fitted = key, 0, None, False
            self.changed = now - (2 if self.quick else 0)
        if page == 'home':
            report_page(size, 'crop off', page, False)
            return
        # The simulator fits the phone inside this surface. Resizing the entire desktop
        # from its letterboxed device image feeds those bars back into chrome_h and can
        # grow several generations of GPU buffers during the heaviest part of startup.
        # The app supplies Play's correct phone aspect explicitly in the play command.
        if PLAY or TESTING:
            client = CONTROLS.view == 'Client' and CONTROLS.layout.get('screen')
            view = play_view(tree, client or None, CONTROLS.view == 'Client')
            if view:
                report_page(size, 'crop %d %d %d %d' % picture_rect(view, main), page, ui)
                return
        if dialog_open(tree, main):
            # Cloud plugins can leave this modal open forever. The touch plugin is already mounted
            # (ui), so dismiss it and let the auto-hide loop remove the loading ScreenGui. Loading
            # dialogs are not for the user: the app keeps its cover instead of showing Studio's desktop.
            dlg = plugin_init_dialog(tree, main)
            if dlg and ui:
                display().click(dlg.x + dlg.w - 60, dlg.y + dlg.h - 38)
            if dlg:
                report_page(size, 'crop off', page, ui)
            else:
                # Zoom the phone onto the dialog (Auto Recovery and the like) so its buttons are big
                # enough to tap, instead of showing all of Studio's window with the dialog tiny in it.
                other = dialog_window(tree, main)
                # Qt can place a dialog partly off the X screen (near where the pointer was): its buttons
                # were cut off. Fully on screen, centred, before the app zooms onto it.
                if other and (other.x < 0 or other.y < 0 or other.x + other.w > size[0] or other.y + other.h > size[1]) \
                        and other.w <= size[0] and other.h <= size[1]:
                    display().move(other.id, (size[0] - other.w) // 2, (size[1] - other.h) // 2)
                # Read through UI Automation, it becomes the app's own sheet (Studio's stays behind it).
                info = DIALOG.read(other, main.name) if other else None
                report_page(size, dialog_crop(other, size) if other else 'crop off dialog', page, ui, info,
                            bool(other) and DIALOG.reading())
            return
        view = view_window(tree)
        if not view:
            report_page(size, 'crop off', page, ui)
            return
        if SCRIPT and not PLAY and not TESTING:
            # A script tab is in front: the 3D view is hidden, so the largest surface left is some panel's
            # (the Toolbox's took over the screen: 960x1161 became 1912x540). The app shows the editor;
            # the screen keeps the size it had for the 3D view.
            report_page(size, 'crop %d %d %d %d' % picture_rect(view, main), page, ui)
            return
        # Let Wine, Qt and DXVK finish the previous resize before measuring again. Reissuing a
        # different size every poll can allocate several generations of swapchains simultaneously.
        if self.pending:
            if size != self.pending and now - self.changed < 8:
                return
            if self.quick and size == self.pending:
                # Until Studio's view has its new size and keeps it for a quarter second (2.5 s at most): its window
                # follows the screen a moment later, and on the way the view measures as something else (nearly
                # the whole window, 958 x 1886), which taken for its size asked for one more resize, then another.
                # Its new size is known: the screen grew or shrank by so much, and Studio's chrome around the view
                # stays the same.
                rect = picture_rect(view, main)
                if rect != self.view_seen[0]:
                    self.view_seen = (rect, now)
                expected = self.view_asked[3] + self.pending[1] - self.size_asked[1]
                laid_out = abs(rect[2] - self.view_asked[2]) <= 24 and abs(rect[3] - expected) <= 24
                if not (laid_out and now - self.view_seen[1] >= 0.15) and now - self.changed < 2.5:
                    return
            elif now - self.changed < 3:
                return
            self.pending = None
        if now - self.changed < 2:
            report_page(size, 'crop off', page, ui)
            return
        vx, vy, vw, vh = picture_rect(view, main)
        # Studio's window is the screen less the panel strip (SIDE): fitted as if that were the screen, which is
        # then asked for with the strip added again.
        sw, sh = size[0] - SIDE, size[1]
        W, H = target
        # Estimate desktop chrome from the current layout. Shrink the requested viewport until the
        # entire X screen fits the pixel budget, including the panels outside the visible crop.
        chrome_w, chrome_h = max(0, sw - vw), max(0, sh - vh)
        # A landscape screen for an upright phone. In edit mode the view is the simulated phone, letterboxed
        # inside a much wider viewport, so the "chrome" measured around it was mostly letterbox and the
        # screen never shrank back (a Toolbox mistaken for the view had made it 1912x540; scripts opened
        # on it were a thin strip). Back to an upright screen with ordinary panel room.
        landscape = H > W and sw > sh * 1.2
        if landscape:
            chrome_w, chrome_h = min(chrome_w, 320), min(chrome_h, 460)
        budget = 2_000_000 if os.environ.get('SD_LOW_MEMORY', '0') != '0' else 6_000_000
        # A play-test client or a stale surface can be larger than the current X screen. Grow the
        # screen to contain it instead of giving up with the loading cover over a hidden Studio.
        mx, my, mw, mh = main.geometry()
        far_w, far_h = max(mx + mw, vx + vw), max(my + mh, vy + vh)
        if far_w > sw + 12 or far_h > sh + 12:
            gw = (max(sw, far_w + 12) + 7) // 8 * 8 + SIDE
            gh = max(sh, far_h + 12)
            if gw <= 4096 and gh <= 4096 and (gw - SIDE) * gh <= budget and (gw, gh) != size:
                self.pending, self.changed, self.view_asked, self.size_asked = (gw, gh), now, (vx, vy, vw, vh), size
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
            if ww + SIDE <= 4096 and wh <= 4096 and ww * wh <= budget:
                want = (ww + SIDE, wh)
                break
            scale *= 0.95
        fits = abs(vw - W) <= 24 and abs(vh - H) <= 24 and not landscape
        # Edit mode simulates the phone (touch input): Studio letterboxes the device inside its
        # viewport and this view is the device itself. Its aspect is the target's (the plugin
        # resizes the device with the app's area); the letterbox is not chrome, so growing the
        # screen to remove it only chases the bars (the screen grew 107 px per step).
        if not fits and not landscape and vw > 0 and vh > 0 and W > 0 and H > 0 and abs(vw / vh - W / H) <= 0.015 * W / H:
            fits = True
        if not fits and want and want != size and self.attempts < 3:
            self.attempts += 1
            self.pending, self.changed, self.view_asked, self.size_asked = want, now, (vx, vy, vw, vh), size
            print('mobile resize %s -> %s (%d/3)' % (size, want, self.attempts), flush=True)
            report_page(want, 'crop off', page, ui)
            return
        # Use the entire actual view, even if Studio's dock minimums prevented an exact fit. The
        # renderer already scales it and maps touch coordinates; cropping to target could cut off UI.
        if vx >= 0 and vy >= 0 and vx + vw <= sw and vy + vh <= sh:
            uncover(tree, view)
            report_page(size, 'crop %d %d %d %d' % (vx, vy, vw, vh), page, ui)
            self.fitted = True
        else:
            report_page(size, 'crop off', page, ui)


CAMERA_ZOOM = 0.0
CAMERA_ZOOM_LOCK = threading.Lock()  # requests are served in parallel (the editor poll waits)
CONTROLS = Controls()


class ModeHandler(BaseHTTPRequestHandler):
    """Loopback display state, plugin commands and accumulated editor-camera input."""
    protocol_version = 'HTTP/1.1'   # responses set Content-Length, so keep-alive is safe
    def do_GET(self):
        if self.path == '/plugincmd':
            cmd = read_command()
            # (A script tab is fill.py's own: handle_command, show_script.)
            if cmd and plugin_command(cmd) and not cmd.startswith('scripttab '):
                clear_command()
                if cmd.startswith('tab:'):
                    PANEL_TAB[0] = cmd in ('tab:explorer', 'tab:properties', 'tab:output')
                if cmd in ('tab:explorer', 'tab:properties', 'tab:output') and TOOL_WINDOW['size']:
                    # Studio's own panel is the tab (the app shows its window): the touch plugin stays on its 3D
                    # view under it instead of drawing its own copy.
                    cmd = 'tab:view'
            else:
                cmd = ''
            global CAMERA_ZOOM
            with CAMERA_ZOOM_LOCK:
                zoom, CAMERA_ZOOM = CAMERA_ZOOM, 0.0
            body = (cmd + '\nzoom %.9f\n' % zoom).encode()
        elif self.path == '/scriptedit':
            # The app editor's latest edit, once (long poll: answered when there is one, else after a second).
            body = b''
            end = time.monotonic() + 1.0
            while True:
                try:
                    with open(SCRIPT_EDIT, 'rb') as f:
                        body = f.read()
                    os.remove(SCRIPT_EDIT)
                    break
                except OSError:
                    pass
                if time.monotonic() >= end:
                    break
                time.sleep(0.03)
        elif self.path == '/mode':
            # The second line is the app's light/dark theme, which the touch layout follows live.
            body = (mode() + '\ntheme ' + theme() + '\n').encode()
        elif self.path in ('/theme/auto', '/theme/light', '/theme/dark'):
            # The touch layout's File > Theme: the app stores the choice and writes the new theme.
            request('theme ' + self.path.rsplit('/', 1)[1])
            body = b'ok\n'

        elif self.path == '/settings/api':
            # The settings() sections' properties (tools/settings-api): ReflectionService hides them.
            try:
                with open(os.path.join(os.path.dirname(os.path.abspath(__file__)), 'settings_api.json'), 'rb') as f:
                    body = f.read()
            except OSError:
                body = b'{}\n'
        elif self.path in ('/keyboard/show', '/keyboard/hide'):
            # A text box in the touch layout gained or lost focus: the app shows or hides Android's
            # keyboard (Studio can't, it only sees the X display).
            request('keyboard ' + self.path.rsplit('/', 1)[1])
            body = b'ok\n'
        elif self.path.split('?')[0] == '/controls/editor':
            # ?wait=S: answer as soon as there is input, else after S seconds (long poll). The plugin
            # used to ask 30 times a second even when nothing moved, each request a round trip through
            # Wine's sockets and PRoot.
            wait = 0.0
            if '?wait=' in self.path:
                try:
                    wait = max(0.0, min(1.0, float(self.path.split('?wait=', 1)[1])))
                except ValueError:
                    wait = 0.0
            body = json.dumps(CONTROLS.editor(wait)).encode()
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
        if self.path == '/scriptdoc':
            # The open script ({} when none) for the app's editor.
            try:
                length = int(self.headers.get('Content-Length', '0'))
                if not 0 < length <= 16 << 20:
                    raise ValueError('invalid length')
                body = self.rfile.read(length)
                json.loads(body)
                with open(SCRIPT_DOC + '.part', 'wb') as f:
                    f.write(body)
                os.replace(SCRIPT_DOC + '.part', SCRIPT_DOC)
            except (OSError, ValueError):
                self.send_error(400)
                return
            self.send_response(204)
            self.send_header('Content-Length', '0')
            self.end_headers()
            return
        if self.path == '/redraw':
            CONTROLS.redraw()
            self.send_response(204)
            self.send_header('Content-Length', '0')
            self.end_headers()
            return
        if self.path in ('/controls/layout', '/controls/input'):
            try:
                length = int(self.headers.get('Content-Length', '0'))
                if not 0 < length <= 65536:
                    raise ValueError('invalid length')
                body = json.loads(self.rfile.read(length))
                if not isinstance(body, dict):
                    raise ValueError('invalid input')
                if self.path == '/controls/layout':
                    CONTROLS.publish(body)
                elif not CONTROLS.submit(body):
                    self.send_error(409, 'input session is not ready')
                    return
            except (OSError, ValueError, TypeError, KeyError):
                self.send_error(400)
                return
            self.send_response(204)
            self.send_header('Content-Length', '0')
            self.end_headers()
            return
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
        # Retain every increment until the plugin polls, independently of the single pending
        # toolbar command.
        with CAMERA_ZOOM_LOCK:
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
    server = ThreadingHTTPServer(('127.0.0.1', 8791), ModeHandler)
    server.daemon_threads = True
    threading.Thread(target=server.serve_forever, daemon=True).start()
    return server


_studio_pid = None


def studio_running():
    """From /proc rather than ps; remember the pid so the 1 s loop does not rescan 700 processes."""
    global _studio_pid
    if _studio_pid:
        try:
            with open('/proc/%d/cmdline' % _studio_pid, 'rb') as f:
                if b'RobloxStudioBeta' in f.read():
                    return True
        except OSError:
            pass
        _studio_pid = None
    for pid in os.listdir('/proc'):
        if pid.isdigit():
            try:
                with open('/proc/%s/cmdline' % pid, 'rb') as f:
                    if b'RobloxStudioBeta' in f.read():
                        _studio_pid = int(pid)
                        return True
            except OSError:
                pass
    return False


# File menu items the touch plugin hands to Studio's own default shortcuts ("[StudioDroid] save" in its
# log, or the same word as an app command): keysym and modifiers for press(). Ctrl+S is Studio's
# contextual Save (to Roblox for a cloud place, to the file for a local one), Ctrl+Shift+S Save As,
# Alt+P Publish to Roblox and Alt+Shift+P Publish to Roblox As. Their dialogs are mirrored by DIALOG.
STUDIO_KEYS = {
    'save': (0x73, {'ctrl': True}),                    # s
    'saveas': (0x73, {'ctrl': True, 'shift': True}),
    'publish': (0x70, {'alt': True}),                  # p
    'publishas': (0x70, {'alt': True, 'shift': True}),
}


def studio_key(name):
    """Press the Studio shortcut for a File menu item; not in a play test (Studio saves only the edit
    session). True when it was one of these names."""
    key = STUDIO_KEYS.get(name)
    if not key:
        return False
    if not (TESTING or PLAY):
        display().press(key[0], **key[1])
    return True


# File menu items with no shortcut: the touch layout asks for Studio's own ("[StudioDroid] menu NAME") and
# studiomenu.dll clicks File > NAME; whatever Studio opens shows like its other dialogs (DIALOG, the dialog
# crop). Export as .obj / glTF and Download a Copy ("export ITEM|EXT") and the imports (the app's
# "fileimport ITEM|PATH", after Android's picker) also answer Studio's file dialog: the path is typed into
# it as a Windows path in the prefix (Z:\ is the runtime's /). An export is then handed to the app, which
# saves it on the phone ("export /tmp/..." -> Android's save picker); several files (OBJ's .mtl and
# textures) go as one zip.
EXPORT_DIR = '/tmp/studio-droid-export'
STUDIO_MENU = {'Save to Roblox with Notes', 'Open Configs', 'Beta Features', 'Customize Shortcuts',
               'Open Auto Saves', 'About Roblox Studio'}
STUDIO_EXPORTS = {'Export as .obj': 'obj', 'Export as glTF': 'glb', 'Download a Copy': 'rbxl'}
FILE_JOB = [None]   # the running menu job: one at a time


def windows_path(path):
    return 'Z:' + path.replace('/', '\\')


MENU_JOB_FLAG = '/tmp/studio-droid-menujob'   # the app does not show this menu as one Studio opened
# Until when the app covers the way from a File item to its dialog ("menujob 1": a sheet that says it is opening):
# Studio's own menu, put out of sight, and its dialog before the app has read it were seen first.
MENU_WAIT = [0.0]
# A panel's tab (Explorer, Properties, Output) is what the app shows; and the popups up beside it, which it shows
# too (Explorer's Insert Object list opens to the left of its "+", out of the panel's window).
PANEL_TAB = [False]
POPUPS = [[]]
# Taps in a popup that put the focus in a text field (the Insert Object list's "Search object"), as the DLL counts
# them: each brings up Android's keyboard, which goes again with the popup. [count seen, keyboard shown]
POPUP_TEXT = [None, False]


def click_studio_menu(name, menu='File'):
    """Click MENU > NAME in Studio's menu bar (studiomenu.dll); False when it is not there or disabled.
    NAME can be a tuple of names, the first one present is clicked."""
    open(MENU_JOB_FLAG, 'w').close()
    MENU_WAIT[0] = time.monotonic() + 6
    clicked = False
    try:
        clicked = click_studio_menu_item(name, menu)
        return clicked
    finally:
        try:
            os.remove(MENU_JOB_FLAG)
        except OSError:
            pass
        if not clicked:
            MENU_WAIT[0] = 0.0
        # Where Studio's menu was (taken off screen as it opened), the 3D view drawn again: it stayed black.
        CONTROLS.redraw()
        threading.Timer(0.4, CONTROLS.redraw).start()


def click_studio_menu_item(name, menu):
    names = name if isinstance(name, tuple) else (name,)
    # Pressed through its action, the menu never opened (opened, it showed for a moment and left a black block
    # where it had been). The menu's own click is the way when the action is not found.
    pressed = MENUS.ask('menupress %s|%s' % (menu, '|'.join(names)), 15) or {}
    if pressed.get('ok'):
        return True
    # Generous timeouts: in a play test Studio's UI thread can take seconds to answer studiomenu.dll.
    if not (MENUS.ask('clickmenubar ' + menu, 15) or {}).get('ok'):
        return False
    for _ in range(20):
        time.sleep(0.15)
        for m in MENUS.menus(15):
            for item in m.get('items', []):
                if item.get('name') in names and not item.get('separator') and item.get('enabled', True):
                    x, y, w, h = item['rect']
                    MENUS.ask('click %d %d %d' % (m['hwnd'], x + w // 2, y + h // 2), 15)
                    return True
    xd = xlib.Display()
    try:
        xd.press(0xff1b)   # Escape: the menu is open without the item
    finally:
        xd.close()
    return False


def answer_file_dialog(xd, path, before, timeout=30):
    """Type PATH into the file dialog Studio opened (a dialog that was not open before) and press Enter."""
    end = time.monotonic() + timeout
    while time.monotonic() < end:
        time.sleep(0.5)
        tree = xd.tree()
        main = main_window(tree)
        new = [w for w in tree if main and is_dialog(w, main) and w.id not in before]
        if new:
            dlg = new[0]
            time.sleep(1.2)   # Wine fills the dialog in
            # The dialog may not have the keyboard (the app's picture is over Studio): a click on its title
            # bar gives it the focus, Alt+N goes to "File name:", Ctrl+A selects the name Studio suggests.
            xd.click_paced(dlg.x + dlg.w // 2, dlg.y + 10)
            time.sleep(0.4)
            xd.press(0x6e, alt=True)
            time.sleep(0.2)
            xd.press(0x61, ctrl=True)
            xd.type_text(windows_path(path))
            time.sleep(0.2)
            xd.press(0xff0d)   # Return
            return True
    return False


def dialogs_now(xd):
    tree = xd.tree()
    main = main_window(tree)
    return {w.id for w in tree if main and is_dialog(w, main)}


def menu_job(item, path=None, export_ext=None):
    """File > ITEM; with PATH, answer its file dialog; with EXPORT_EXT, PATH is a file to export and save."""
    import shutil
    import zipfile
    xd = xlib.Display()
    try:
        if export_ext:
            shutil.rmtree(EXPORT_DIR, ignore_errors=True)
            for old in os.listdir('/tmp'):
                if old.startswith('model-') and old.endswith('.zip'):
                    os.remove(os.path.join('/tmp', old))
            os.makedirs(EXPORT_DIR, exist_ok=True)
            path = '%s/%s.%s' % (EXPORT_DIR, 'place' if export_ext == 'rbxl' else 'model', export_ext)
        before = dialogs_now(xd)
        if not click_studio_menu(item):
            print('file menu: %s not found or disabled' % item, flush=True)
            request('toast %s is not available now' % item)
            return
        print('file menu: clicked %s' % item, flush=True)
        if path is None:
            return
        # An export can show its options first (the glTF exporter's panel): wait while they are answered.
        if not answer_file_dialog(xd, path, before, timeout=180 if export_ext else 30):
            print('file menu: no file dialog for %s' % item, flush=True)
            return   # Studio showed something else first (nothing selected...): it is on screen to answer
        print('file menu: answered the file dialog with %s' % path, flush=True)
        if not export_ext:
            return
        # Wait for Studio to finish writing: files present and their sizes steady for two seconds.
        end, last, steady = time.monotonic() + 300, None, 0
        while time.monotonic() < end:
            time.sleep(1)
            try:
                files = sorted(os.listdir(EXPORT_DIR))
                sizes = [(f, os.path.getsize(os.path.join(EXPORT_DIR, f))) for f in files]
            except OSError:
                continue
            if sizes and sizes == last:
                steady += 1
                if steady >= 2:
                    break
            else:
                steady = 0
            last = sizes
        else:
            return
        if len(files) == 1:
            out = os.path.join(EXPORT_DIR, files[0])
        else:
            out = '/tmp/model-%s.zip' % export_ext
            with zipfile.ZipFile(out, 'w', zipfile.ZIP_DEFLATED) as z:
                for f in files:
                    z.write(os.path.join(EXPORT_DIR, f), f)
        print('file menu: exported %s' % out, flush=True)
        request('export ' + out)
    finally:
        xd.close()


def start_menu_job(*args, **kwargs):
    if FILE_JOB[0] is not None and FILE_JOB[0].is_alive():
        return
    if TESTING or PLAY:
        return   # the File menu acts on the edit session
    FILE_JOB[0] = threading.Thread(target=menu_job, args=args, kwargs=kwargs, name='file menu', daemon=True)
    FILE_JOB[0].start()


SCRIPT_WINDOW = {'rect': None, 'want': False, 'busy': False, 'place_at': 0.0, 'dock': False}   # the floating script window (studiomenu.dll)
SCRIPT_CHROME = [4, 42]   # its title and tab bars around the editor (Studio 0.7xx on a POCO F1), measured again


def script_area(target, phone_w, k=1.0):
    """The editor's size in X pixels: the app's area for the picture less its tab strip (34 dp), smaller by K
    (the app shows it that much larger)."""
    W, H = target
    try:
        density = float(os.environ.get('SD_DENSITY') or 440)
    except ValueError:
        density = 440.0
    strip = round(34 * density / 160 * W / max(1, phone_w))
    return round(W / k), round((H - strip) / k)


def arrange_script_window(target, phone_w, screen, active):
    """A script in front: in the script window, in its place in the panel strip, its editor the app's area under
    the tab strip (smaller by panel_scale, the app shows it larger). Each script gets a window of its own there,
    made once, the windows stacked: switching scripts raises one (studiomenu.dll showplace), nothing docked back
    or made again (slow, and the app showed Studio's own editor, smaller, while it happened)."""
    started = time.monotonic()

    def reactivate():
        # Floated, the script is no longer Studio's active one ("noscript": the app went back to the 3D view,
        # then to the script when something made it active again): made so again, unless another tab was
        # tapped meanwhile.
        if active and SCRIPT_WINDOW.get('view_at', 0) < started and SCRIPT_WINDOW.get('target') in (None, active):
            raise_x((MENUS.ask('showplace ' + active, timeout=6) or {}).get('xid'))

    try:
        info = MENUS.ask('scriptwindow', timeout=6) or {}
        if 'rect' not in info:
            return   # an older studiomenu.dll: scripts stay in the main window
        W, H = script_area(target, phone_w, panel_scale())
        W, H = min(W, screen[0] - 16), min(H, screen[1] - 16)
        # Its place in the panel strip, right of Studio's window (the 3D view is never under it).
        sx = TOOL_WINDOW['x'] + len(TOOL_PANELS) * TOOL_WINDOW['slot'] if SIDE and TOOL_WINDOW['x'] > 6 else 6
        if info.get('rect') is not None and active:
            shown = (MENUS.ask('scripteditor', timeout=6) or {}).get('caption')
            # Only a script still in Studio's window is moved: which of the script windows is in front is the
            # tabs' (show_script). Switching here too, after Studio's report naming the script before, brought
            # that one back over the one just tapped.
            if shown is not None and shown != active \
                    and (MENUS.ask('docfloat ' + active, timeout=6) or {}).get('floating') is False:
                # In Studio's window (opened since): a window of its own in the same place, over the others.
                ww, wh = SCRIPT_WINDOW.get('size') or (W + SCRIPT_CHROME[0], H + SCRIPT_CHROME[1])
                MENUS.ask('floatscript %d 4 %d %d %s' % (sx, ww, wh, active), timeout=6)
                time.sleep(0.5)
                reactivate()
        if info.get('rect') is None:
            # The window gets its final size as it is made: Qtitan's resize frame (4 px strips around it) stays
            # where the window was first put, so a window resized afterwards had a black strip across the
            # editor. Its title and tab bars come on top of the editor (SCRIPT_CHROME); measured, and the
            # window made again if they differ.
            for attempt in range(2):
                cw, ch = SCRIPT_CHROME
                ww, wh = min(screen[0] - 16, W + cw), min(screen[1] - 16, H + ch)
                # (y 4: Wine does not follow a move of a window without a frame to negative coordinates.)
                # By name: Qtitan's focus can still be the place's while Studio already shows the script.
                SCRIPT_WINDOW['size'] = (ww, wh)
                if not (MENUS.ask(('floatscript %d 4 %d %d %s' % (sx, ww, wh, active or '')).strip(), timeout=6)
                        or {}).get('ok'):
                    return
                time.sleep(0.8)
                editor = (MENUS.ask('scripteditor', timeout=6) or {}).get('rect')
                if not editor or (abs(editor[2] - (ww - cw)) <= 3 and abs(editor[3] - (wh - ch)) <= 3) or attempt:
                    break
                SCRIPT_CHROME[:] = [max(0, ww - editor[2]), max(0, wh - editor[3])]
                MENUS.ask('dockscript', timeout=6)
                time.sleep(0.8)
            reactivate()
            info = MENUS.ask('scriptwindow', timeout=6) or {}
        elif not info.get('visible'):
            MENUS.ask('showscript', timeout=6)
        SCRIPT_WINDOW['rect'] = info.get('rect')
    finally:
        SCRIPT_WINDOW['busy'] = False


def dock_script_window():
    try:
        MENUS.ask('dockscript', timeout=6)
        SCRIPT_WINDOW['rect'] = None
    finally:
        SCRIPT_WINDOW['busy'] = False


def script_window_step(m, size):
    if time.monotonic() - SCRIPT_WINDOW['place_at'] < 3:
        return
    mobile = bool(m and m[0] == 'mobile' and SIDE)
    if SCRIPT_WINDOW['rect'] and not mobile and not SCRIPT_WINDOW['busy']:
        # Out of mobile mode: the script back in Studio's window. (In mobile mode it stays in its place in the
        # panel strip with no script in front: nothing of the 3D view is under it, and going back to it is
        # immediate.)
        SCRIPT_WINDOW['dock'], SCRIPT_WINDOW['busy'] = False, True
        threading.Thread(target=dock_script_window, name='script window', daemon=True).start()
        return
    if not (SCRIPT_WINDOW['want'] and not SCRIPT_WINDOW['busy'] and SCRIPT and not PLAY and not TESTING
            and m and m[0] == 'mobile' and len(m) >= 5):
        return
    try:
        target, phone_w = content_target(m), int(m[3])
    except ValueError:
        return
    try:
        active = next((t.get('name') for t in json.loads(TABS or '[]') if isinstance(t, dict) and t.get('active')), None)
    except ValueError:
        active = None
    if SCRIPT_WINDOW.get('target') and time.monotonic() - SCRIPT_WINDOW.get('target_at', 0) < 3:
        active = SCRIPT_WINDOW['target']   # a script tab just tapped: Studio's report may still name the one before
    SCRIPT_WINDOW['want'], SCRIPT_WINDOW['busy'] = False, True
    threading.Thread(target=arrange_script_window, args=(target, phone_w, size, active),
                     name='script window', daemon=True).start()


def script_window(w):
    """The floating script window (not a dialog): Studio names it RobloxStudio."""
    r = SCRIPT_WINDOW['rect']
    if bool(r) and w.name == 'RobloxStudio' and abs(w.x - r[0]) <= 16 and abs(w.y - r[1]) <= 16 \
            and abs(w.w - r[2]) <= 16 and abs(w.h - r[3]) <= 16:
        return True
    return tool_window(w)


TOOL_PANELS = ('Explorer', 'Properties', 'Output')   # the app's EXPLORER, PROPERTIES and OUTPUT: Studio's own
TOOL_WINDOW = {'size': None, 'x': 6, 'slot': 0, 'busy': False, 'park_at': 0.0,
               'native': os.environ.get('SD_NATIVE_PANELS', '1') != '0'}
TOOL_CHROME = (2, 24)   # a tool window's title bar and edges around its panel


def content_target(m):
    """The area Explorer, Properties and the script window fill, in X pixels: the 3D view's (mode W H) and the
    tools' row under it (the mode's sixth field, in phone pixels), which the app hides over them."""
    W, H = int(m[1]), int(m[2])
    try:
        band = int(m[5]) * W / max(1, int(m[3])) if len(m) >= 6 else 0
    except ValueError:
        band = 0
    return W, H + round(band)


def panel_scale():
    """How much larger the app shows Studio's panels and the script window than Studio draws them."""
    try:
        return min(3.0, max(1.0, float(os.environ.get('SD_PANEL_SCALE') or 1.8)))
    except ValueError:
        return 1.8


def tool_window(w):
    """Explorer's or Properties' own window (not a dialog): in its place in the panel strip, at the panels' size."""
    size = TOOL_WINDOW['size']
    if not size or w.name != 'RobloxStudio':
        return False
    if w.x >= 4100:   # off the screen (studiomenu.dll AWAY_X): never something to answer
        return True
    return w.x >= TOOL_WINDOW['x'] - 16 and abs(w.y - 4) <= 16 and abs(w.w - size[0]) <= 16 \
        and abs(w.h - size[1]) <= 16


def park_tool_windows(x, slot, size):
    """Explorer and Properties each in a window of its own, in its own place in the panel strip (Studio docks them
    beside the 3D view as it starts). They stay there: the app's tabs only choose which one it shows."""
    try:
        for i, name in enumerate(TOOL_PANELS):
            MENUS.ask('tool park %d 4 %d %d %s' % (x + i * slot, size[0], size[1], name), timeout=6)
    finally:
        TOOL_WINDOW['busy'] = False


FLOATER = ['', 0.0, False]   # a panel a built-in plugin floated (Manage Plugins), its check's time, one running


def check_floaters():
    """A panel shown in a window of its own that no plugin reported (Plugins > Manage Plugins opens one from a
    built-in plugin, which the touch plugin does not see): the app shows it as it shows a plugin's panel, over
    the 3D view. Left alone it was taken for an empty dialog."""
    try:
        found = (MENUS.ask('floaters', timeout=6) or {}).get('panels')
        if found is not None:
            FLOATER[0] = found[0] if found and not PLUGIN_UI else ''
    finally:
        FLOATER[2] = False


def tool_window_step(m, size):
    """The panel strip (SIDE), the tool windows' size and place there ("toolsize", for the app) and, every 10 s,
    both parked. The strip is a part of the X screen of its own, right of Studio's window: a panel shown there
    covers none of the 3D view, so the view never waits for Studio to draw what a panel had covered (black)."""
    global SIDE
    if not TOOL_WINDOW['native'] or not (m and m[0] == 'mobile' and len(m) >= 5):
        TOOL_WINDOW['size'] = None
        SIDE = 0
        return
    try:
        target, phone_w = content_target(m), int(m[3])
    except ValueError:
        return
    # The app's whole area (with script tabs open their strip covers the panel's bottom edge): a size that never
    # changes while editing, so the panels are never made again. In Studio's pixels it is smaller by
    # SD_PANEL_SCALE (1.8): the app shows it as large as its area, so the panels' text and rows come out that much
    # bigger (Studio's desktop sizes were small on a phone).
    k = panel_scale()
    W, H = round(target[0] / k), round(target[1] / k)
    slot = (W + TOOL_CHROME[0] + 8 + 7) // 8 * 8
    SIDE = (len(TOOL_PANELS) + 1) * slot   # each panel, then the scripts: a tab moves nothing (moved in: black)
    TOOL_WINDOW['x'], TOOL_WINDOW['slot'] = max(6, size[0] - SIDE + 4), slot
    want = (W + TOOL_CHROME[0], min(size[1] - 16, H + TOOL_CHROME[1]))
    old = TOOL_WINDOW['size']
    if old and abs(want[0] - old[0]) <= 4 and abs(want[1] - old[1]) <= 4:
        # The same area to a pixel or two (the tools' band rounds differently shown and hidden): made again for
        # that, each panel's window was remade on every tools toggle, and a window it left for a moment was taken
        # for a dialog that held the refit up for seconds.
        want = old
    if want != TOOL_WINDOW['size']:
        TOOL_WINDOW['park_at'] = 0.0   # (the phone turned): made again at once
    TOOL_WINDOW['size'] = want
    if not FLOATER[2] and not PLAY and not TESTING and time.monotonic() - FLOATER[1] > 1.5:
        FLOATER[1], FLOATER[2] = time.monotonic(), True
        threading.Thread(target=check_floaters, name='floaters', daemon=True).start()
    # Not before the screen has grown by the strip: placed over Studio's window instead, the panels left a stray
    # window that was taken for a dialog, and with a dialog up the screen never grew.
    room = size[0] - SIDE >= 480
    if room and not TOOL_WINDOW['busy'] and not PLAY and not TESTING and time.monotonic() >= TOOL_WINDOW['park_at']:
        TOOL_WINDOW['park_at'], TOOL_WINDOW['busy'] = time.monotonic() + 10, True
        threading.Thread(target=park_tool_windows, args=(TOOL_WINDOW['x'], slot, TOOL_WINDOW['size']),
                         name='tool windows', daemon=True).start()


def show_place(caption, x, y):
    """The app's place tab: the floated script back in the main window and the place's document made active
    (studiomenu.dll), so nothing floats over the 3D view; else a click on Studio's own place tab above the
    editor of the main window."""
    if SCRIPT_WINDOW['rect'] and caption:
        # The script window stays in its place in the panel strip (the app shows the 3D view at once).
        if (MENUS.ask('showplace ' + caption, timeout=6) or {}).get('ok'):
            return
    if x >= 0 and y >= 20:
        click_place_tab(x, y)


def show_script(name, tab_id=None):
    """A script tab: that script made the active document (studiomenu.dll): its window raised at once, or, one
    still in Studio's window, floated into the script place by the "script" that follows (arrange_script_window)."""
    raise_x((MENUS.ask('showplace ' + name, timeout=6) or {}).get('xid'))
    # (The script tapped, not the tabs' report: that came through Studio's log a moment later, still naming the
    # script before, which arrange_script_window then brought back.)
    SCRIPT_WINDOW['target'], SCRIPT_WINDOW['target_at'] = name, time.monotonic()
    SCRIPT_WINDOW['want'] = True
    # A script whose floating window had closed (another script was closed from it) stayed out of sight for
    # Qtitan's activate; Studio's own OpenScript (the touch plugin) finds it. (Checked later, not waited for:
    # the next tab waits behind this one.)
    def fallback():
        if tab_id and not SCRIPT and SCRIPT_WINDOW.get('target') == name:
            write_command('openscript ' + tab_id)
    threading.Timer(2.0, fallback).start()


def raise_x(xid):
    """A script's window on top of the others in the script place (studiomenu.dll gives its X window)."""
    if not xid:
        return
    xd = xlib.Display()
    try:
        xd.raise_(int(xid))
    finally:
        xd.close()


PLACE_CAPTION = ['']   # the place's document caption, from Studio's window title (the main loop keeps it)


def tab_commands():
    """The app's document tabs, taken at once (the main loop reads commands once a second): a script's tab makes
    it the active document and raises its window (show_script); the place's tab, the place's (show_place; X, Y:
    the editor's top left, for the fallback)."""
    checks = 0
    while True:
        time.sleep(0.05)
        if not read_command().startswith(('scripttab ', 'viewtab ')):
            # Taps over: the script last tapped is the one Studio reports in front (1.5 s on, its report having
            # caught up), else it is made so again, twice at most (tapped quickly, an earlier one now and then
            # ended up in front).
            target, at = SCRIPT_WINDOW.get('target'), SCRIPT_WINDOW.get('target_at', 0)
            if checks < 2 and target and time.monotonic() - at > 1.5 * (checks + 1):
                checks += 1
                try:
                    active = next((t.get('name') for t in json.loads(TABS or '[]')
                                   if isinstance(t, dict) and t.get('active')), None)
                except ValueError:
                    active = None
                if active is not None and active != target:
                    raise_x((MENUS.ask('showplace ' + target, timeout=6) or {}).get('xid'))
                else:
                    checks = 2
            continue
        checks = 0
        cmd = take_command()
        if cmd.startswith('scripttab '):
            tab_id = cmd[10:].strip()
            try:
                name = next((t.get('name') for t in json.loads(TABS or '[]')
                             if isinstance(t, dict) and t.get('id') == tab_id), None)
            except ValueError:
                name = None
            if not name:
                write_command('openscript ' + tab_id)   # not one of the tabs yet: the touch plugin's OpenScript
                continue
            show_script(name, tab_id)   # here, in order: tabs tapped quickly, a later raise could land first
        elif cmd.startswith('viewtab '):
            try:
                x, y = (int(v) for v in cmd.split()[1:3])
            except ValueError:
                x = y = -1
            SCRIPT_WINDOW['target'], SCRIPT_WINDOW['view_at'] = None, time.monotonic()
            show_place(PLACE_CAPTION[0], x, y)
        elif cmd:
            write_command(cmd)   # another command the app wrote just then: left for whoever takes it


def click_place_tab(x, y):
    xd = xlib.Display()
    try:
        xd.click_paced(x + 40, y - 12)
    finally:
        xd.close()


def handle_command(tree):
    """Studio-level controls from the app's top bar. F5 plays or pauses, Shift+F5 stops (Studio's own
    shortcuts); Client and Server are the play test's tabs, above the 3D view."""
    cmd = read_command()
    if cmd and TESTING and (cmd in ('showui', 'hideui') or cmd.startswith(('tab:', 'tool:'))):
        # In a play test the bars act on the side on screen; its plugin is reached over MCP.
        try:
            CONTROLS.panel(cmd)
        except ValueError:
            pass
        clear_command()
        return
    if not cmd or plugin_command(cmd) or cmd.startswith('viewtab '):   # (tab_commands takes the tabs)
        return   # the touch plugin takes its own commands (it reads them over HTTP)
    if cmd.startswith('dialog '):
        DIALOG.answer(cmd)
        clear_command()
        return
    if cmd.startswith('fileimport ') and '|' in cmd:
        # File > Import / Import Roblox Model, with the file the app copied in from Android's picker.
        item, path = cmd[11:].split('|', 1)
        if item in ('Import', 'Import Roblox Model') and path.startswith('/root/imports/') and '..' not in path:
            start_menu_job(item, path)
        clear_command()
        return
    if cmd in ('pause', 'resume'):
        CONTROLS.set_paused(cmd == 'pause')
        display().press(0xffc2)           # F5: play/pause
    elif cmd == 'stop':
        CONTROLS.set_paused(True)        # Revoke/release native touches before changing DataModels.
        display().press(0xffc2, shift=True)
    elif cmd in STUDIO_KEYS:
        studio_key(cmd)
    elif cmd in ('client', 'server'):
        CONTROLS.set_view(cmd)
        # Studio's own switch, Test > Toggle Client View (the ribbon's "Current: Client/Server"); the app's
        # button alternates with it. (Clicking the Client/Server document tabs by position stopped working
        # when Studio drew the device bar above the view without an X window of its own to find them by.)
        # Studio names it after the side on screen: Toggle Client View, or Toggle Server View on the server.
        threading.Thread(target=click_studio_menu, args=(('Toggle Client View', 'Toggle Server View'), 'Test'),
                         name='client/server',
                         daemon=True).start()
    clear_command()


def main():
    global PLAY, TESTING, SIGNIN_CARD, SIGNED_IN, SIGNIN_READY_AT, SIGNED_OUT, SCRIPT, PLUGIN_UI, TABS
    seen = time.monotonic()
    log, log_path, ui = StudioLog(), None, False
    fit = MobileFit()
    threading.Thread(target=tab_commands, name='tab commands', daemon=True).start()
    start_mode_server()
    # The Plugins bar's icons, from the plugins' own files (Studio's menu has none for them).
    threading.Thread(target=pluginicons.watch, args=(os.path.dirname(LOGS),), name='plugin icons',
                     daemon=True).start()
    mode_at = None
    while True:
        # A second between looks, cut short when the app writes a new mode (the tools row toggled: the screen
        # is refitted now, not up to a second later). A tenth while a popup is up (a tap in its search field
        # brings up the keyboard at once).
        for _ in range(2 if fit.busy() or time.monotonic() < MENU_WAIT[0] or POPUPS[0] else 20):
            time.sleep(0.05)
            if time.monotonic() < MENU_WAIT[0] - 5:   # a File item just tapped: the app covers it at once
                break
            try:
                at = os.stat(MODE).st_mtime_ns
            except OSError:
                at = None
            if at != mode_at:
                changed, mode_at = mode_at is not None, at
                if changed:
                    break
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
        if win and win.name:
            PLACE_CAPTION[0] = re.split(r'[\\/]', win.name.split(' - ')[0])[-1].strip()
        if not size or not win:
            continue
        events = log.poll()
        if log.path != log_path:
            log_path, ui = log.path, False
            PLAY, TESTING, SIGNED_OUT, PLUGIN_UI = False, False, False, ''
            NOSCRIPT_AT[0] = None
        if NOSCRIPT_AT[0] is not None and time.monotonic() - NOSCRIPT_AT[0] >= NOSCRIPT_SETTLE \
                and b'script' not in events and not SCRIPT_WINDOW['busy']:   # (not while it is being floated)
            SCRIPT, NOSCRIPT_AT[0] = False, None
            SCRIPT_WINDOW['want'], SCRIPT_WINDOW['dock'] = False, True
        for what in events:
            if what in (b'places', b'closeplace', b'openfile', b'import', b'importmodel', b'desktop') \
                    or what.startswith((b'experiencesettings ', b'avatarsettings ', b'audience ')):
                PLAY = False
                request(what.decode())
            elif what == b'script':
                SCRIPT, NOSCRIPT_AT[0] = True, None
                SCRIPT_WINDOW['want'], SCRIPT_WINDOW['dock'] = True, False
            elif what == b'noscript':
                if SCRIPT and NOSCRIPT_AT[0] is None:
                    NOSCRIPT_AT[0] = time.monotonic()
                elif not SCRIPT:
                    SCRIPT_WINDOW['want'], SCRIPT_WINDOW['dock'] = False, True
            elif what.startswith(b'tabs '):
                TABS = what[5:].decode(errors='replace').strip()
                SCRIPT_WINDOW['want'] = SCRIPT_WINDOW['want'] or SCRIPT
            elif what == b'pluginui0' or what.startswith(b'pluginui '):
                PLUGIN_UI = what[9:].decode(errors='replace').strip()
            elif what == b'signedin':
                SIGNED_IN, SIGNED_OUT = True, False
            elif what == b'signedout':
                SIGNED_OUT = True
            elif what == b'signinready':
                SIGNIN_READY_AT = time.monotonic() + 2.0
            elif what in (b'newplace', b'recentplaces'):
                request(what.decode())
            elif what.startswith(b'menu ') and what[5:].decode(errors='replace') in STUDIO_MENU:
                start_menu_job(what[5:].decode())
            elif what.startswith(b'export ') and what[7:].decode(errors='replace') in STUDIO_EXPORTS:
                item = what[7:].decode()
                start_menu_job(item, export_ext=STUDIO_EXPORTS[item])
            elif what in (b'keyboardshow', b'keyboardhide'):
                request('keyboard ' + what.decode()[8:])   # a play client's text box (StudioDroidTouch)
            elif what == b'play':
                PLAY, TESTING = True, True
            elif what == b'playstarting':
                PLAY, TESTING = False, True
                CLIENT_SURFACE[0] = None
            elif what == b'playend':
                PLAY, TESTING = False, False
                CLIENT_SURFACE[0] = None
            elif what in (b'ui', b'ui0'):
                PLAY, TESTING = False, False
                ui = what == b'ui'
            else:
                studio_key(what.decode(errors='replace'))   # File > Save / Publish (STUDIO_KEYS)
        SIGNIN_CARD = signin_card(tree, win)
        # The app reads Studio's menus straight from studiomenu.dll (127.0.0.1:8793); load it into this Studio.
        if m[0] == 'mobile' and time.monotonic() >= MENUS_CHECK[0] \
                and not (MENUS_CHECK[1] is not None and MENUS_CHECK[1].is_alive()):
            MENUS_CHECK[0] = time.monotonic() + 5
            # Loading takes a Wine process (seconds): never in this loop. One check at a time: in a play test
            # Studio answers late, and checks started every 5 s queued up in the DLL ahead of real requests
            # (Client/Server took a minute).
            MENUS_CHECK[1] = threading.Thread(target=MENUS.ask, args=('menubar',), daemon=True)
            MENUS_CHECK[1].start()
        CONTROLS.mode_changed(TESTING or PLAY)
        reap_webview()
        script_window_step(m, size)
        tool_window_step(m, size)
        if PANEL_TAB[0] and TOOL_WINDOW['size'] and not PLAY and not TESTING:
            answer = MENUS.ask('popups', 2) or {}
            POPUPS[0] = answer.get('popups') or []
            taps = answer.get('texttaps')
            if taps is not None and POPUP_TEXT[0] is not None and taps > POPUP_TEXT[0] and POPUPS[0]:
                request('keyboard show')
                POPUP_TEXT[1] = True
            if taps is not None:
                POPUP_TEXT[0] = taps
        else:
            POPUPS[0] = []
        if POPUP_TEXT[1] and not POPUPS[0]:
            request('keyboard hide')
            POPUP_TEXT[1] = False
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

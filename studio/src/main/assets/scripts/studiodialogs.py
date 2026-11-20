"""Studio's dialogs for the app's native sheet: read (Qt accessibility, UI Automation, or the two prompts
Studio draws as one surface, known by their buttons) and answered."""
import os
import re
import json
import shlex
import subprocess
import threading
import time

import xlib
from studiolog import LOGS

CLOSING = '/tmp/studio-droid-closing'  # studio.sh close: when Studio was last asked to close


def dialog_crop(dlg, size, margin=0):
    """The dialog's window, kept on the screen: the app draws it enlarged over the dimmed place. (With the 12 px
    margin it had, a strip of whatever lay around the dialog was drawn enlarged with it.)"""
    x0, y0 = max(0, dlg.x - margin), max(0, dlg.y - margin)
    x1, y1 = min(size[0], dlg.x + dlg.w + margin), min(size[1], dlg.y + dlg.h + margin)
    return 'crop %d %d %d %d dialog' % (x0, y0, x1 - x0, y1 - y0)


BASE_FONT_PX = 12   # Studio's dialog text (Builder Sans, 9 pt at 96 dpi)
# A dialog at least this large (before it is scaled) is a window to work in (Studio Settings), not a message: it is
# laid out in the shape of the app's area, filling it, rather than only given a larger font.
LARGE_DIALOG = 450 * 300


def scale_command(info, w, h, screen, room=None):
    """"dialogscale HWND PX MAXW MAXH [W H]" for a dialog read through Qt, or None. A large one (LARGE_DIALOG)
    is made ROOM's size (W, H, PX: the app's area's shape on the X screen and the font that reads there); a small
    one gets its font made larger by as much as it is narrower than nine tenths of the screen (at most 2.5 times),
    the dialog kept on it."""
    if not info or not info.get('hwnd') or not screen or w <= 0:
        return None
    if info.get('tab') == 'assistant':
        return None   # Luau draws it at a size of its own: Qt's resize and fonts do nothing to it (fill.py TEXT_BIG)
    sw, sh = screen
    if room and (w * h >= LARGE_DIALOG or info.get('settings')):   # (a tab fills the tab, whatever its size)
        rw, rh, px = room
        return 'dialogscale %d %d %d %d %d %d' % (info['hwnd'], px, rw, rh, rw, rh)
    k = min(2.5, 0.9 * sw / w)
    if k < 1.15:
        return None
    return 'dialogscale %d %d %d %d' % (info['hwnd'], round(BASE_FONT_PX * k), int(sw * 0.96), int(sh * 0.9))


class DialogMirror:
    """A Studio dialog read for the app's native sheet: its title, texts, buttons and checkboxes, from
    studiodialog.exe (UI Automation). Read once per dialog (a few tries while Qt fills it in); None
    when it can't be read, and the app shows Studio's dialog itself, zoomed, as before."""
    def __init__(self, menus=None, display=None, screen=None, room=None):
        self.menus, self.display = menus, display   # studiomenu.dll's client; the X connection (a callable)
        self.screen = screen                        # the X screen's size (a callable), for dialogscale
        self.room = room                            # (W, H, PX) a large dialog is made (a callable), or None
        self.scaled = None
        self.settings = None   # the X window of a dialog found to be Studio Settings ("settings"), while it is read
        self.tabs = {}         # X window -> File menu item: other windows the File menu opened, each shown as a tab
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

            try:
                # Here, not in the thread: X isn't shared.
                screen = self.screen() if self.screen else None
                room = self.room() if self.room else None
            except Exception:
                screen = room = None

            def work(key=key, name=dlg.name, w=dlg.w, h=dlg.h, window=dlg.id, screen=screen, room=room):
                # Qt's own accessibility first (studiomenu.dll): UI Automation under Wine is slow and
                # finds nothing in some of Studio's dialogs.
                def ask():
                    read = self.menus.ask('dialog %d %d %d' % (w, h, window))
                    if read and read.get('hwnd') and window in self.tabs:
                        # (room_w: the width every tab is laid out for, so a small window is not zoomed past it)
                        read.update(settings=True, tab=self.tabs[window], room_w=room[0] if room else 0)
                    return read
                info = ask()
                if window in self.tabs:
                    # The place stays usable behind its tab. A window that cannot let go of Studio (Wine's own file
                    # dialog, Open Auto Saves, is not Qt's) would leave a tab nothing else can be used beside: it
                    # stays a dialog, as Studio opened it.
                    # (A read that found nothing, as the window is being resized, says nothing about that.)
                    free = self.menus.ask('modeless %d' % info['hwnd']) if info and info.get('hwnd') else None
                    if free is not None and not free.get('ok'):
                        self.tabs.pop(window, None)
                        info = ask()
                if info and info.get('settings'):
                    self.settings = window
                # Shown as Studio drew it, made larger first through Qt so it reads on a phone: the dialog
                # laid out again at a bigger font, about as wide as the screen (a large one, the app's area's
                # shape). Read again for the new rects.
                scale = scale_command(info, w, h, screen, room)
                if scale and self.key == key:
                    done = self.menus.ask(scale)
                    if done and done.get('ok'):
                        self.scaled = key
                        info = ask() or info
                if info and (info.get('buttons') or info.get('settings')):
                    # (A settings tab drawn by Luau, Assistant Settings, has no Qt buttons: it is kept as read.)
                    info['via'] = 'qt'
                else:
                    info = (save_prompt(dlg, main_name) or recovery_prompt(dlg, main_name)) if info is not None else None
                if not info:
                    done = self.helper('read', name, w, h)
                    try:
                        info = json.loads(done.stdout.strip().splitlines()[-1]) if done and done.returncode == 0 else None
                    except (ValueError, IndexError):
                        info = None
                if info and (info.get('buttons') or info.get('settings')) and self.key == key:
                    info['window'] = window
                    self.info = info
            self.thread = threading.Thread(target=work, name='dialog read', daemon=True)
            self.thread.start()
        return self.info

    def forget_gone(self, tree):
        """The dialog read is gone from the X screen (closed): read afresh when its window is shown again. Studio shows
        Studio Settings' window again, the same key, and the reads made as it closed (of a hidden window) were
        kept."""
        if self.key and not any(w.id == self.key[0] and w.viewable for w in tree):
            self.key, self.info, self.tries, self.next = None, None, 0, 0.0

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
            items = placed(info, self.display()).get('buttons' if parts[1] == 'press' else 'checks', [])
            if n < len(items):
                x, y, w, h = items[n]['rect']
                self.display().click(x + w // 2, y + h // 2)
        if parts[1] == 'toggle':
            self.key = None   # read again: the checkbox changed
        else:
            # Read again, from the first try: Studio keeps some dialogs (Studio Settings) hidden after they close and
            # shows the same window again, the same key, and its tries were used up: it was not read the second time.
            self.info, self.tries = None, 0
            self.next = time.monotonic() + 1.0


def placed(info, display, window=None):
    """INFO (studiomenu.dll's read, in Win32's coordinates) where the dialog is on the X screen now. fill.py moves a
    dialog Qt put partly off the screen with X alone, and Wine kept its old Win32 place: the app cropped Studio
    Settings from where it had been (the right half of the screen) and Close was clicked beside the button. WINDOW is
    the dialog's X window (looked up by INFO's when not given)."""
    rect = info.get('rect') if info else None
    if not rect or len(rect) != 4:
        return info or {}
    if window is None:
        xid = info.get('window')
        # (That one window asked about, not a walk of the whole tree for it.)
        window = display.window(xid) if display and xid else None
    if window is None or (window.x == rect[0] and window.y == rect[1]):
        return info
    dx, dy = window.x - rect[0], window.y - rect[1]
    out = dict(info)
    for key in ('rect', 'client'):
        if isinstance(info.get(key), list) and len(info[key]) == 4:
            out[key] = [info[key][0] + dx, info[key][1] + dy] + info[key][2:]
    for key in ('buttons', 'checks'):
        out[key] = [dict(item, rect=[item['rect'][0] + dx, item['rect'][1] + dy] + item['rect'][2:])
                    if isinstance(item.get('rect'), list) and len(item['rect']) == 4 else item
                    for item in info.get(key, [])]
    return out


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


RECOVERY_TITLE = 'Recovered work found'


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
    return {'title': RECOVERY_TITLE, 'rect': [dlg.x, dlg.y, dlg.w, dlg.h], 'via': 'qt',
            'text': ['Studio kept a recovery copy of %s that may have newer work than the saved file.'
                     % (place or 'this place'),
                     'Review opens the copy. Ignore opens the saved file.'],
            'buttons': [{'name': n, 'rect': r, 'enabled': True} for n, r in zip(('Review', 'Ignore'), buttons)],
            'checks': []}

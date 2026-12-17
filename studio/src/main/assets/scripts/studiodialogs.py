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
PROFILES_PATH = os.path.join(os.path.dirname(os.path.abspath(__file__)), 'dialog_profiles.json')
_PROFILES_CACHE = {'mtime': None, 'path': None, 'profiles': []}


def load_profiles(path=None):
    """Load per-menu dialog presentation profiles from dialog_profiles.json (cached by mtime)."""
    p = path or PROFILES_PATH
    try:
        mt = os.path.getmtime(p)
    except OSError:
        return []
    if _PROFILES_CACHE['path'] == p and _PROFILES_CACHE['mtime'] == mt:
        return _PROFILES_CACHE['profiles']
    try:
        with open(p, encoding='utf-8') as f:
            data = json.load(f)
        profiles = data.get('profiles', []) if isinstance(data, dict) else (data if isinstance(data, list) else [])
        profiles = [item for item in profiles if isinstance(item, dict)]
    except (OSError, ValueError):
        profiles = []
    _PROFILES_CACHE.update(path=p, mtime=mt, profiles=profiles)
    return profiles


def match_profile(title, qclass=None, profiles=None):
    """Return the first profile matching TITLE and/or QCLASS, or None."""
    title_l = (title or '').strip().lower()
    qclass_s = (qclass or '').strip()
    for prof in (profiles if profiles is not None else load_profiles()):
        qclasses = prof.get('qclass') or []
        if isinstance(qclasses, str):
            qclasses = [qclasses]
        if qclasses and qclass_s not in qclasses:
            continue
        patterns = prof.get('match') or []
        if isinstance(patterns, str):
            patterns = [patterns]
        if patterns:
            matched = False
            for pat in patterns:
                if not pat:
                    continue
                if pat.startswith('re:'):
                    try:
                        if re.search(pat[3:], title or '', re.IGNORECASE):
                            matched = True
                            break
                    except re.error:
                        continue
                elif pat.lower() in title_l:
                    matched = True
                    break
            if not matched:
                continue
        elif not qclasses:
            continue
        return prof
    return None


def apply_crop_insets(rect, crop_spec):
    """Trim [x, y, w, h] by CROP_SPEC ([left, top, right, bottom]; <1 = fraction of w/h, >=1 = X11 px)."""
    if not rect or len(rect) != 4 or not crop_spec or len(crop_spec) != 4:
        return rect
    x, y, w, h = rect
    if w <= 0 or h <= 0:
        return rect
    l, t, r, b = crop_spec
    dl = round(w * l) if 0 < l < 1 else int(max(0, l))
    dr = round(w * r) if 0 < r < 1 else int(max(0, r))
    dt = round(h * t) if 0 < t < 1 else int(max(0, t))
    db = round(h * b) if 0 < b < 1 else int(max(0, b))
    nw, nh = w - dl - dr, h - dt - db
    if nw < 64 or nh < 64:
        return rect
    return [x + dl, y + dt, nw, nh]


CARD_PAD = 18   # a teaching tip's card around its text and buttons (20 in Studio 0.749, less its border)


def card_insets(window, objects):
    """[left, top, right, bottom] trimming WINDOW ([x, y, w, h], a teaching tip's) to its painted card, found from
    its widgets (OBJECTS: studiomenu.dll's "widgets"), or None. Around the card are Studio's shadow and pointer, which
    with no compositor showed as a black rim and pieces of whatever lay behind."""
    if not window or len(window) != 4:
        return None
    x, y, w, h = window
    found = [o[1:5] for o in objects or () if len(o) == 5 and o[3] > 1 and o[4] > 1]   # (a layout has no size)
    if not found:
        return None
    return [max(0, min(f[0] for f in found) - CARD_PAD - x),
            max(0, min(f[1] for f in found) - CARD_PAD - y),
            max(0, x + w - max(f[0] + f[2] for f in found) - CARD_PAD),
            max(0, y + h - max(f[1] + f[3] for f in found) - CARD_PAD)]


def dialog_crop(dlg, size, margin=0, crop_insets=None):
    """The dialog's window, kept on the screen: the app draws it enlarged over the dimmed place. (With the 12 px
    margin it had, a strip of whatever lay around the dialog was drawn enlarged with it.)"""
    x0, y0 = max(0, dlg.x - margin), max(0, dlg.y - margin)
    x1, y1 = min(size[0], dlg.x + dlg.w + margin), min(size[1], dlg.y + dlg.h + margin)
    rect = apply_crop_insets([x0, y0, x1 - x0, y1 - y0], crop_insets)
    return 'crop %d %d %d %d dialog' % tuple(rect)


BASE_FONT_PX = 12   # Studio's dialog text (Builder Sans, 9 pt at 96 dpi)
# A dialog at least this large (before it is scaled) is a window to work in (Studio Settings), not a message: it is
# laid out in the shape of the app's area, filling it, rather than only given a larger font.
LARGE_DIALOG = 450 * 300
# Messages, whatever their size: a large one (Script Sync's "Sync a folder for the best experience", with its picture)
# made the area's shape was a phone-tall card of empty space with small text (2026-11-27). Given the larger font,
# as other messages are.
MESSAGE_CLASSES = ('RbxQt::PopupMessageBox', 'QMessageBox')


def profile_room(room, screen, profile):
    """Effective (W, H, PX) for a fill_room/tab dialog under PROFILE, matching the room's aspect ratio."""
    if not room or not screen:
        return room
    sw, sh = screen
    rw, rh, px = room
    if profile and (profile.get('min_width') or profile.get('target_width')):
        # Keep the preview and form together at the smallest safe desktop width.
        aspect = rh / max(1, rw)
        min_w = int(profile.get('min_width') or profile.get('target_width'))
        x_per_dp = float(profile.get('x_per_dp') or 0)
        if x_per_dp > 0:
            try:
                density = float(os.environ.get('SD_DENSITY') or 440)
            except ValueError:
                density = 440.0
            target_w = max(min_w, round(rw / max(1.0, density / 160.0) * x_per_dp))
        else:
            target_w = min_w
        max_w = int(sw * 0.96)
        max_h = max(200, min(int(sh * 0.96), sh - 52))
        rw = min(max_w, target_w)
        # Studio keeps the footer at y=440 even when Qt accepts a shorter window.
        rh = min(max_h, max(int(profile.get('min_height', 200)), round(rw * aspect)))
    elif profile and profile.get('room_scale'):
        # A Luau panel that lays its text out for a wider window (Qt's font does nothing to it): the room's shape,
        # larger by ROOM_SCALE in Studio's pixels, so the app shows it that much smaller. Upload's "You can add
        # additional media..." line ran off both sides of its column at the room's own size and still did at 1.2
        # (POCO, 2026-11-29). The height stops at the X screen's, so a tall room leaves a strip under the window.
        k = float(profile['room_scale'])
        rw, rh = min(int(sw * 0.96), round(rw * k)), min(int(sh * 0.92), round(rh * k))
    if profile and profile.get('font_px'):
        px = int(profile['font_px'])
    elif profile and profile.get('scale'):
        px = max(BASE_FONT_PX, round(px * float(profile['scale'])))
    return rw, rh, px


def scale_command(info, w, h, screen, room=None, profile=None):
    """"dialogscale HWND PX MAXW MAXH [W H]" for a dialog read through Qt, or None. A large one (LARGE_DIALOG)
    is made ROOM's size (W, H, PX: the app's area's shape on the X screen and the font that reads there); a small
    one gets its font made larger by as much as it is narrower than nine tenths of the screen (at most 2.5 times),
    the dialog kept on it. PROFILE (from dialog_profiles.json) can override mode/fill_room/scale/font_px/width/height/room_scale/min_width."""
    if not info or not info.get('hwnd') or not screen or w <= 0:
        return None
    if info.get('qclass') == 'CalloutImpl':
        # A teaching tip ("Curve Editor ... Got it!"): Studio paints its card and pointer itself, at the size it made
        # them. A larger font only laid the text out again, past a card that stayed the old size and over whatever
        # was behind it (Pixel Tablet emulator, 2026-12-14). The app zooms the whole card as it is.
        return None
    if info.get('profile') == 'color_picker':
        # Keep Qt's size hint. Enlarging just the gradient shrinks all other controls on screen.
        return 'dialogscale %d 15 %d %d' % (info['hwnd'], screen[0], screen[1])
    if info.get('tab') == 'assistant':
        return None   # Luau draws it at a size of its own: Qt's resize and fonts do nothing to it (fill.py TEXT_BIG)
    sw, sh = screen
    message = info.get('qclass') in MESSAGE_CLASSES and not info.get('settings')
    prof_mode = profile.get('mode') if profile else None
    fill_room = bool(profile.get('fill_room') or prof_mode == 'tab') if profile else False
    if profile and profile.get('width') and profile.get('height'):
        pw = min(int(sw * 0.96), int(profile['width']))
        ph = min(int(sh * 0.92), int(profile['height']))
        px = int(profile.get('font_px') or round(BASE_FONT_PX * float(profile.get('scale', 1.25))))
        return 'dialogscale %d %d %d %d %d %d' % (info['hwnd'], px, pw, ph, pw, ph)
    if room and not message and (fill_room or (prof_mode != 'dialog' and (w * h >= LARGE_DIALOG or info.get('settings')))):
        rw, rh, px = profile_room(room, screen, profile)
        return 'dialogscale %d %d %d %d %d %d' % (info['hwnd'], px, rw, rh, rw, rh)
    if not info.get('settings') and not info.get('buttons') and not info.get('text') \
            and w <= 420 and h <= 180 and not profile:
        # Small Luau confirmation prompt (e.g. Discard): Qt's stylesheet/adjustSize does not scale Luau text,
        # and MobileOverlay already zooms prompt cards directly to match the Save dialog.
        return None
    if profile and profile.get('font_px'):
        return 'dialogscale %d %d %d %d' % (info['hwnd'], int(profile['font_px']), int(sw * 0.96), int(sh * 0.9))
    k = min(2.5, 0.9 * sw / w)
    if profile and profile.get('scale'):
        k = min(2.5, float(profile['scale']))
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
        self.scaled_fonts = {}   # (X id, HWND) -> applied font, independent of the changing geometry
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
                def ask(prof=None):
                    read = self.menus.ask('dialog %d %d %d' % (w, h, window))
                    if read and read.get('hwnd'):
                        eff_room = profile_room(room, screen, prof) if (room and prof) else room
                        room_w = eff_room[0] if eff_room else 0
                        if window in self.tabs:
                            # (room_w: the width every tab is laid out for, so a small window is not zoomed past it)
                            read.update(settings=True, tab=self.tabs[window], room_w=room_w)
                        elif prof and prof.get('mode') == 'tab' and read.get('qclass') not in MESSAGE_CLASSES:
                            tab_name = prof.get('tab_title') or read.get('title') or name or prof.get('id', 'Dialog')
                            self.tabs[window] = tab_name
                            read.update(settings=True, tab=tab_name, room_w=room_w)
                        if read.get('qclass') == 'CalloutImpl':
                            parts = self.menus.ask('widgets %d' % read['hwnd']) or {}
                            insets = card_insets(read.get('rect'), parts.get('objects'))
                            if insets:
                                read['crop_insets'] = insets
                                read['client'] = apply_crop_insets(read.get('client'), insets)
                        if prof:
                            if prof.get('id'):
                                read['profile'] = prof['id']
                            if prof.get('crop') and any(prof['crop']):
                                read['crop_insets'] = prof['crop']
                                if isinstance(read.get('client'), list) and len(read['client']) == 4:
                                    read['client'] = apply_crop_insets(read['client'], prof['crop'])
                    return read
                info = ask()
                profile = match_profile((info.get('title') if info else None) or name,
                                        info.get('qclass') if info else None)
                if profile and info and info.get('hwnd'):
                    info = ask(profile) or info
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
                scale = scale_command(info, w, h, screen, room, profile)
                identity = (window, (info or {}).get('hwnd'))
                if scale and self.key == key:
                    done = self.menus.ask(scale)
                    words = scale.split()
                    if done and done.get('seen') and window in self.tabs and len(words) == 7:
                        client = info.get('client') if isinstance(info, dict) else None
                        already_sized = (profile and (profile.get('min_width') or profile.get('target_width'))
                                         and isinstance(client, list) and len(client) == 4
                                         and abs(client[2] - int(words[5])) <= 4
                                         and abs(client[3] - int(words[6])) <= 4)
                        if not already_sized:
                            # Fitted once already: Studio gives some of its text its own style sheet back each time it shows
                            # the window again (Beta Features' second opening read at 10 px). Fitted again, the same way.
                            done = self.menus.ask('tabfit %s %s %s %s' % (words[1], words[2], words[5], words[6]))
                    if done and done.get('ok'):
                        # Qt adjusts the size after applying this font. The next read has a new key,
                        # and dialogscale replies seen=true without changing the original font.
                        self.scaled_fonts[identity] = int(words[2])
                        info = ask(profile) or info
                prompt_fallback = False
                if info and (info.get('buttons') or info.get('settings')):
                    # (A settings tab drawn by Luau, Assistant Settings, has no Qt buttons: it is kept as read.)
                    info['via'] = 'qt'
                else:
                    prompt_fallback = True
                    info = (save_prompt(dlg, main_name) or recovery_prompt(dlg, main_name)) if info is not None else None
                if not info:
                    prompt_fallback = False
                    done = self.helper('read', name, w, h)
                    try:
                        info = json.loads(done.stdout.strip().splitlines()[-1]) if done and done.returncode == 0 else None
                    except (ValueError, IndexError):
                        info = None
                if info and (info.get('buttons') or info.get('settings')) and self.key == key:
                    info['window'] = window
                    scaled_px = self.scaled_fonts.get(identity)
                    if scaled_px and not prompt_fallback:
                        # The Qt font the dialog was laid out at: the app sizes its card so this text matches its tabs.
                        info['font_px'] = scaled_px
                    self.info = info
            self.thread = threading.Thread(target=work, name='dialog read', daemon=True)
            self.thread.start()
        return self.info

    def forget_gone(self, tree):
        """The dialog read is gone from the X screen (closed): read afresh when its window is shown again. Studio shows
        Studio Settings' window again, the same key, and the reads made as it closed (of a hidden window) were
        kept."""
        if self.scaled_fonts:
            live = {w.id for w in tree}
            for identity in list(self.scaled_fonts):
                if identity[0] not in live:
                    self.scaled_fonts.pop(identity, None)
        if self.key and not any(w.id == self.key[0] and w.viewable for w in tree):
            self.key, self.info, self.tries, self.next = None, None, 0, 0.0

    def reading(self):
        """Still trying to read the dialog: the app shows a plain background, not Studio's dialog, meanwhile."""
        busy = getattr(self, 'thread', None) is not None and self.thread.is_alive()
        return self.info is None and (busy or self.tries < 4)

    def invoke(self, info, item):
        """A recognized control consumes the tap even if it disappeared or the reply was lost."""
        if not info.get('hwnd') or not item.get('control') or not self.menus:
            return False
        if item.get('enabled', True):
            self.menus.ask('invoke %d %d' % (info['hwnd'], item['control']))
        return True

    def answer(self, cmd):
        """"dialog press N" / "dialog toggle N" from the app's sheet, on the dialog last read."""
        parts = cmd.split()
        info = self.info
        if not info or len(parts) != 3 or parts[1] not in ('press', 'toggle') or not parts[2].isdigit():
            return
        n = int(parts[2])
        key = 'buttons' if parts[1] == 'press' else 'checks'
        items = info.get(key, [])
        if n >= len(items):
            return
        if not self.invoke(info, items[n]):
            done = None if info.get('via') == 'qt' else self.helper(
                parts[1], info['title'], info['rect'][2], info['rect'][3], n)
            if not done or done.returncode != 0:
                x, y, w, h = placed(info, self.display())[key][n]['rect']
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

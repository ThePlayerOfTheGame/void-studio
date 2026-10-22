"""Desktop mode: keep Roblox Studio's main window filling the whole X screen.

The X screen follows the phone's display (it changes size when the phone rotates), and there is no
window manager to maximize anything, so this checks every second and resizes Studio's main window when
it no longer matches (through studiowin.exe, on the Windows side). Exits when Studio has gone.

Mobile mode (/tmp/studio-droid-mode is "mobile W H", the phone view's size in pixels) shows only Studio's
3D view: the window still fills the X screen, and this works out the X screen size at which the 3D view
is exactly W x H (Studio's panels around it keep their sizes) and where it is, and reports both in
/tmp/studio-droid-crop for the app ("screen SW SH", "crop X Y W H"). While a Studio dialog is open the
crop is lifted ("crop off") so the dialog can be reached.
"""
import os
import re
import subprocess
import sys
import time

MODE = '/tmp/studio-droid-mode'
CROP = '/tmp/studio-droid-crop'
WINE = sys.argv[1:] or ['/opt/soda/bin/wine']   # the app's Wine command (box64 on ARM)


def run(*cmd):
    try:
        return subprocess.run(cmd, capture_output=True, text=True, timeout=10).stdout
    except subprocess.TimeoutExpired:
        return ''


def screen():
    m = re.search(r'dimensions:\s+(\d+)x(\d+)', run('xdpyinfo'))
    return (int(m[1]), int(m[2])) if m else None


def geometry(win):
    out = run('xwininfo', '-id', win)
    try:
        return tuple(int(re.search(k + r':\s+(-?\d+)', out)[1])
                     for k in ('Absolute upper-left X', 'Absolute upper-left Y', 'Width', 'Height'))
    except TypeError:
        return None


def main_window():
    ids = run('xdotool', 'search', '--onlyvisible', '--name', 'Roblox Studio').split()
    best, area = None, 0
    for i in ids:
        g = geometry(i)
        if g and g[2] * g[3] > area:
            best, area = i, g[2] * g[3]
    return best


def mode():
    try:
        return open(MODE).read().strip()
    except OSError:
        return 'desktop'


LOWERED = set()   # surfaces put under the 3D view in mobile mode, raised again in desktop mode


def uncover(view):
    """Puts any Direct3D surface stacked over the 3D view's top edge underneath it. Studio's document
    tab bar is such a strip, overlapping the view's top; in mobile mode only the 3D view shows, so all
    of it should."""
    vx, vy, vw, vh = view
    tree = run('xwininfo', '-root', '-tree')
    for win, w, h, x, y in re.findall(r'^\s+(0x[0-9a-f]+) \(has no name\): \(\)\s+(\d+)x(\d+)\+-?\d+\+-?\d+\s+\+(-?\d+)\+(-?\d+)',
                                      tree, re.M):
        w, h, x, y = int(w), int(h), int(x), int(y)
        if (x, y, w, h) == view:
            break   # xwininfo lists the topmost first: everything after this is below the view
        if y <= vy < y + h and x < vx + vw and x + w > vx and w >= vw // 2 and h < vh // 4:
            run('xdotool', 'windowlower', win)
            LOWERED.add(win)


def recover():
    """Desktop mode: the surfaces lowered for mobile mode back on top."""
    for win in LOWERED:
        run('xdotool', 'windowraise', win)
    LOWERED.clear()


def view_window():
    """Studio's 3D view. Wine draws Direct3D surfaces (the 3D view, some panels) into X windows of their
    own under a 1x1 holder, placed on the screen, not inside Studio's window: the largest viewable window
    without a window class."""
    found = re.findall(r'^\s+(0x[0-9a-f]+) \(has no name\): \(\)\s+(\d+)x(\d+)\+', run('xwininfo', '-root', '-tree'), re.M)
    for area, win in sorted(((int(w) * int(h), i) for i, w, h in found), reverse=True):
        if area < 10000:
            break
        if 'IsViewable' in run('xwininfo', '-id', win):
            return win
    return None


def dialog_open(main):
    """A Studio window other than the main one that someone has to see (dialogs, not tooltips)."""
    for win, w, h in re.findall(r'^\s+(0x[0-9a-f]+) "[^"]*": \("steam_proton" "steam_proton"\)\s+(\d+)x(\d+)\+',
                                run('xwininfo', '-root', '-children'), re.M):
        if int(win, 16) != int(main) and int(w) >= 200 and int(h) >= 90 and 'IsViewable' in run('xwininfo', '-id', win):
            return True
    return False


def fills(g, size):
    """Studio's window covers the screen: it starts at the left edge, is as wide, and reaches the bottom
    (its X window can start a little lower: Studio's menu bar is outside it)."""
    return bool(g) and abs(g[0]) <= 2 and abs(g[2] - size[0]) <= 12 and size[1] - 60 <= g[1] + g[3] <= size[1] + 12


def report(text):
    """Write the crop file only when it changes (the app reloads on every write)."""
    try:
        if open(CROP).read() == text:
            return
    except OSError:
        pass
    with open(CROP + '.part', 'w') as f:
        f.write(text)
    os.replace(CROP + '.part', CROP)


def mobile(target, size, main):
    """One step towards the 3D view being exactly target (W, H) and the crop reported. A new screen size
    is only worked out once Studio's window fills the current one (Studio shares extra room between the
    3D view and its docks, so it can take a few steps)."""
    W, H = target
    mg = geometry(main)
    view = view_window()
    g = view and geometry(view)
    # Off the screen: Studio's window has a minimum size (960 pixels across), or a surface is left over
    # from a bigger screen. Ask for room for them first.
    far = (max(mg[0] + mg[2], g[0] + g[2] if g else 0), max(mg[1] + mg[3], g[1] + g[3] if g else 0)) if mg else (0, 0)
    if far[0] > size[0] + 12 or far[1] > size[1] + 12:
        grow = (max(size[0], far[0], W + 8), max(size[1], far[1], H))
        report('screen %d %d\ncrop off\n' % (grow[0] + -grow[0] % 8, grow[1]))
        return
    if not fills(mg, size) or not g:
        return
    vx, vy, vw, vh = g
    uncover(g)
    # The X server rounds a requested width down to a multiple of 8, and Studio sizes its 3D view in
    # steps (about 17 pixels across, a few down), so a 3D view up to 24 pixels larger than the phone's
    # view is accepted; the crop is exactly W x H and the extra edge is not shown. Requests aim at the
    # middle of that margin so a step either way still fits.
    fits = W <= vw <= W + 24 and H <= vh <= H + 24
    want_w = size[0] + W + 12 - vw
    want_w += -want_w % 8
    want_h = size[1] + H + 12 - vh
    want_w, want_h = max(want_w, W + 8), max(want_h, H)   # the screen is never smaller than the view
    screen = (size[0], size[1]) if fits else (want_w, want_h)
    if dialog_open(main):
        report('screen %d %d\ncrop off\n' % screen)
    elif fits:
        report('screen %d %d\ncrop %d %d %d %d\n' % (screen + (vx, vy, W, H)))
    else:
        report('screen %d %d\ncrop off\n' % screen)


def studio_running():
    return 'RobloxStudioBeta' in run('ps', '-eo', 'args')


def main():
    seen = time.monotonic()
    tried, last = 0.0, None
    while True:
        time.sleep(1)
        if studio_running():
            seen = time.monotonic()
        elif time.monotonic() - seen > 30:
            return 0
        m = mode().split()
        if not m or m[0] not in ('desktop', 'mobile'):
            continue
        size, win = screen(), main_window()
        if not size or not win:
            continue
        if m[0] == 'mobile' and len(m) == 3 and int(m[1]) > 0:
            mobile((int(m[1]), int(m[2])), size, win)
        elif LOWERED:
            recover()
        g = geometry(win)
        # Ask once for every new window or screen size, and again whenever the X side disagrees.
        if ((win, size) != last or (g and not fills(g, size))) and time.monotonic() - tried > 3:
            last = (win, size)
            # Maximize from the Windows side: an X-side resize leaves Studio drawing at its old size.
            tried = time.monotonic()
            run(*WINE, '/opt/studio-droid/scripts/studiowin.exe', 'fill')


sys.exit(main())

"""Move and size Roblox Studio's window so its 3D view covers a box on the X screen.

Mobile mode lays the touch editor over the live display with a transparent view box; this puts
Studio's 3D view (DXVK draws it into a child X window of Studio's main window) exactly under it.
usage: align.py X Y W H VIEW_W VIEW_H   (box and overlay size in Android pixels)
"""
import re
import subprocess
import sys
import time


def run(*cmd):
    return subprocess.run(cmd, capture_output=True, text=True, timeout=10).stdout


def screen():
    w, h = re.search(r'dimensions:\s+(\d+)x(\d+)', run('xdpyinfo')).groups()
    return int(w), int(h)


def geometry(win):
    """Absolute x, y, width, height of an X window."""
    out = run('xwininfo', '-id', win)
    get = lambda key: int(re.search(key + r':\s+(-?\d+)', out)[1])
    return get('Absolute upper-left X'), get('Absolute upper-left Y'), get('Width'), get('Height')


def studio_window():
    for pattern in (r' - Roblox Studio$', r'^Roblox Studio$'):
        ids = run('xdotool', 'search', '--onlyvisible', '--name', pattern).split()
        if ids:
            # The biggest one is the main window (dialogs and tool windows are smaller).
            return max(ids, key=lambda i: geometry(i)[2] * geometry(i)[3])
    return None


def view_window(top):
    """Studio's 3D view: the largest mapped child window inside the main window."""
    tree = run('xwininfo', '-tree', '-id', top)
    best, area = None, 0
    for m in re.finditer(r'^\s+(0x[0-9a-f]+) .*?(\d+)x(\d+)\+-?\d+\+-?\d+', tree, re.M):
        if m[1] == top:
            continue
        a = int(m[2]) * int(m[3])
        if a > area and 'IsViewable' in run('xwininfo', '-id', m[1]):
            best, area = m[1], a
    return best


def main():
    x, y, w, h, vw, vh = (int(a) for a in sys.argv[1:7])
    sw, sh = screen()
    sx, sy = sw / vw, sh / vh
    tx, ty, tw, th = round(x * sx), round(y * sy), round(w * sx), round(h * sy)
    top = studio_window()
    if not top:
        print('no Studio window yet')
        return 1
    for attempt in range(3):            # resizing re-lays Studio out; measure again until it holds
        view = view_window(top)
        if not view:
            print('no 3D view window in Studio yet')
            return 1
        X, Y, W, H = geometry(top)
        vx, vy, vww, vwh = geometry(view)
        if (vx, vy, vww, vwh) == (tx, ty, tw, th):
            break
        run('xdotool', 'windowsize', top, str(W + tw - vww), str(H + th - vwh))
        time.sleep(0.4)
        X, Y, W, H = geometry(top)
        vx, vy, vww, vwh = geometry(view_window(top) or view)
        run('xdotool', 'windowmove', top, str(X + tx - vx), str(Y + ty - vy))
        time.sleep(0.3)
    print('box', (tx, ty, tw, th), 'view', geometry(view_window(top) or view))
    return 0


sys.exit(main())

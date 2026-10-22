"""Desktop mode: keep Roblox Studio's main window filling the whole X screen.

The X screen follows the phone's display (it changes size when the phone rotates), and there is no
window manager to maximize anything, so this checks every second and resizes Studio's main window when
it no longer matches (through studiowin.exe, on the Windows side). It only acts while the app says desktop mode is on (/tmp/studio-droid-mode);
in mobile mode align.py places the window instead. Exits when Studio has gone.
"""
import re
import subprocess
import sys
import time

MODE = '/tmp/studio-droid-mode'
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
        if mode() != 'desktop':
            continue
        size, win = screen(), main_window()
        if not size or not win:
            continue
        g = geometry(win)
        # Ask once for every new window or screen size, and again whenever the X side disagrees.
        if ((win, size) != last or (g and g != (0, 0, size[0], size[1]))) and time.monotonic() - tried > 3:
            last = (win, size)
            # Maximize from the Windows side: an X-side resize leaves Studio drawing at its old size.
            tried = time.monotonic()
            run(*WINE, '/opt/studio-droid/scripts/studiowin.exe', 'fill')


sys.exit(main())

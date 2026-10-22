"""Desktop mode: keep Roblox Studio's main window filling the whole X screen.

The X screen follows the phone's display (it changes size when the phone rotates), and there is no
window manager to maximize anything, so this checks every second and resizes Studio's main window when
it no longer matches. It only acts while the app says desktop mode is on (/tmp/studio-droid-mode);
in mobile mode align.py places the window instead. Exits when Studio has gone.
"""
import re
import subprocess
import sys
import time

MODE = '/tmp/studio-droid-mode'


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
        if g and g != (0, 0, size[0], size[1]):
            run('xdotool', 'windowmove', win, '0', '0')
            run('xdotool', 'windowsize', win, str(size[0]), str(size[1]))


sys.exit(main())

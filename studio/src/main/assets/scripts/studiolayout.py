"""Studio's saved panel layout, one for each of the app's modes.

Mobile mode floats Explorer, Properties, Output and the script windows and parks them off screen. Studio saves
that as its layout (user.reg, LayoutSettings\\Docking), and a desktop session after it opened with every panel
floating, most of them out of sight. So each mode has a layout of its own: the other one's waits beside user.reg.

    studiolayout.py mobile|desktop      before Studio starts, with no Wine server running
"""
import os
import re
import sys
import time

PREFIX = os.environ.get('WINEPREFIX', '/root/prefix')
MARK = '.studio-droid-layout'            # the mode whose layout user.reg holds; the others: MARK-<mode>
BLOCK = re.compile(r'^\[Software\\\\Roblox\\\\RobloxStudio\\\\LayoutSettings\\\\Docking(?:\\\\[^\]\n]*)?\][^\n]*\n'
                   r'(?:(?!\[).*\n?)*', re.M)
PANELS = ('ExplorerPlugin.rbxm_ExplorerPlugin', 'propertiesWidgetPanel', 'outputWidgetPanel')
OFF_SCREEN = -8000


def read(path):
    try:
        with open(path, encoding='utf-8', errors='surrogateescape', newline='') as stream:
            return stream.read()
    except OSError:
        return None


def write(path, text):
    part = path + '.part'
    with open(part, 'w', encoding='utf-8', errors='surrogateescape', newline='') as stream:
        stream.write(text)
    os.replace(part, path)


def made_by_mobile(blocks):
    """Whether mobile mode arranged this layout: a window parked off screen, or Explorer, Properties and Output
    all in windows of their own. (One panel a user floated on the desktop stays theirs.)"""
    for layout in re.findall(r'^"[^"\n]+"="(.*)"\r?$', blocks, re.M):
        layout = layout.replace('\\"', '"').replace('\\n', '\n')
        if any(int(x) < OFF_SCREEN for x in re.findall(r'WindowRectLeft="(-?\d+)"', layout)):
            return True
        windows = re.search(r'<Windows\b.*?</Windows>', layout, re.S)
        children, inside = {}, set()
        for panel, body in re.findall(r'<Panel ID="([^"]+)"[^>]*[^/]>\s*<Panels Count="\d+">(.*?)</Panels>',
                                      layout, re.S):
            children[panel] = re.findall(r'<Panel ID="([^"]+)"', body)
        todo = re.findall(r'<TopLayout ID="([^"]+)"', windows[0]) if windows else []
        while todo:
            panel = todo.pop()
            if panel not in inside:
                inside.add(panel)
                todo += children.get(panel, [])
        if all(any(p.endswith(name) for p in inside) for name in PANELS):
            return True
    return False


def switch(mode, prefix=PREFIX):
    """user.reg given MODE's layout. Says what was done, or None when nothing had to be."""
    reg, mark = os.path.join(prefix, 'user.reg'), os.path.join(prefix, MARK)
    text = read(reg)
    if text is None:
        return None
    blocks = ''.join(BLOCK.findall(text))
    parked = made_by_mobile(blocks)
    was = (read(mark) or '').strip()
    if was not in ('mobile', 'desktop'):          # the first start with this script
        was = 'mobile' if parked else 'desktop'
    if was == mode and not (mode == 'desktop' and parked):
        if read(mark) != mode:
            write(mark, mode)
        return None
    # (A desktop session the app also showed in mobile mode saved mobile's: never kept as the desktop's.)
    if blocks and (was == 'mobile' or not parked):
        write(mark + '-' + was, blocks)
    saved = read(mark + '-' + mode)
    if saved and mode == 'desktop' and made_by_mobile(saved):
        saved = None
    if saved is None and mode == 'mobile':        # mobile mode places the panels itself, from any layout
        write(mark, mode)
        return None
    text = BLOCK.sub('', text)
    if saved:
        text = text.rstrip('\n') + '\n\n' + saved.strip('\n') + '\n'
    write(reg, text)
    write(mark, mode)
    return 'saved' if saved else 'default'


def main():
    if sys.argv[1:] not in (['mobile'], ['desktop']):
        sys.exit(__doc__)
    from places import wineserver_running
    for _ in range(50):       # the last Studio's server can outlive it by a few seconds, and owns user.reg
        if not wineserver_running():
            break
        time.sleep(0.1)
    else:
        print('[studio-droid] panel layout: Wine is still running, left as it is')
        return
    done = switch(sys.argv[1])
    if done:
        print('[studio-droid] panel layout: the %s one for %s mode' % (done, sys.argv[1]))


if __name__ == '__main__':
    main()

"""The one-line files between the app and the scripts: requests for the app, commands from the app."""
import os
import threading

REQUEST = '/tmp/studio-droid-request'   # for the app: "places" (the touch layout asks for the place picker)
COMMAND = '/tmp/studio-droid-command'    # native mobile chrome: play/pause/stop/client/server, plugin actions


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
    # A poll and a newly opened WebSocket can both reach this rename. Never
    # let a second claim replace the file the first reader is still opening.
    taken = '%s.taken.%d.%d' % (COMMAND, os.getpid(), threading.get_ident())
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
                   'openselscript', 'pluginui', 'pluginpress', 'closepluginui', 'carried', 'pastescript', 'cmdbar') \
        or cmd.startswith(('tool:', 'tab:', 'act:', 'fileitem:', 'play:', 'tapat ', 'addselect ', 'hdrag ', 'scripttab ', 'openscript ', 'closetab ',
                           'closepluginui '))

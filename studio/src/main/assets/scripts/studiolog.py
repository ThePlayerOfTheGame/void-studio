"""Studio's own log, read as it grows: the touch plugin's "[StudioDroid] ..." requests and the sign-in events."""
import os
import re
import time

LOGS = os.path.expanduser(os.environ.get('WINEPREFIX', '/root/prefix')) + '/drive_c/users/' + os.environ.get('USER', 'user') \
    + '/AppData/Local/Roblox/logs'
# While the app shows Studio's sign-in page (it creates this file), the page's card for the app's portrait
# layout: "signin X Y W H" in X pixels, else ''.
SIGNIN = '/tmp/studio-droid-signin'
STUDIO_START = '/tmp/studio-droid-studio-start'   # touched by studio.sh as it starts Studio
EXIT_LOOP_MARKER = b'About to normally exit the main event loop.'


def studio_log(path):
    """Whether the log was started by the current Studio (studio.sh stamps each start)."""
    try:
        return os.path.getctime(path) >= os.path.getmtime(STUDIO_START) - 2
    except OSError:
        return False


# One of the touch plugin's requests (after "[StudioDroid] " in the log, or posted to fill.py's /plugin/signal).
SIGNAL = rb'((?:experiencesettings|avatarsettings|audience) \d+|(?:pluginui|menu|export|tabs|qaction) [^\r\n]+|\w+)'


def plugin_signal(text):
    """A request the plugin posted (/plugin/signal) as the log reader returns it, or None when it is not one."""
    m = re.fullmatch(SIGNAL, text.strip())
    return m.group(1) if m else None


class StudioLog:
    """Requests the touch plugin prints ("[StudioDroid] places"): Studio writes its output to its log."""
    def __init__(self):
        self.path, self.pos = None, 0
        self.listed, self.listed_at = None, 0.0

    def newest(self):
        """The newest Studio log. Listing the folder means a stat per log (it holds hundreds after a while, each
        a syscall through PRoot), so that is done only when the folder changed (a new log) or every 10 s."""
        try:
            stamp = os.stat(LOGS).st_mtime_ns
        except OSError:
            return None
        now = time.monotonic()
        if self.path and stamp == self.listed and now - self.listed_at < 10:
            return self.path
        self.listed, self.listed_at = stamp, now
        try:
            return max((os.path.join(LOGS, n) for n in os.listdir(LOGS) if n.endswith('_last.log') and '_Studio_' in n),
                       key=os.path.getmtime)
        except (OSError, ValueError):
            return None

    def poll(self):
        newest = self.newest()
        if newest is None:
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
        # Whole lines only: a marker cut in two by the read is not lost. (A line longer than the read goes as it is.)
        end = data.rfind(b'\n') + 1
        if end:
            data = data[:end]
        elif len(data) < 65536:
            data = b''
        self.pos += len(data)
        # File > Experience/Avatar Settings and Manage Audience carry the place's universe id.
        # File > NAME through Studio's menu ("menu NAME", "export NAME") carries the item's name.
        events = re.findall(rb'\[StudioDroid\] ' + SIGNAL, data)
        # The first log lines of a sign-in that went through (the QR code or code redeemed, or the browser's
        # auth code arriving). Studio's page turns white from here until the app leaves it.
        # Only this Studio's log: until it creates one, the newest is the previous session's.
        if re.search(rb'Redeeming QR code|restartAutomaticLoginWithNewCookie|login \[end\]\[success\]', data) \
                and studio_log(newest):
            events.append(b'signedin')
        if re.search(rb'login \[end\]\[failure\]', data) and studio_log(newest):
            events.append(b'signedout')
        # Studio loading plugins: each one runs on its main thread, so the 3D view freezes for it (26 of an
        # account's installed plugins took 4.4 s, Moon Animator 1.4 s at once, as a place appeared on the POCO).
        if re.search(rb'plugins requested to load for gst|Running plugin |loadPlugin ', data):
            events.append(b'pluginload')
        # A place opening in this Studio. After a publish with Team Create on, Studio closes the place and opens it
        # again as a Team Create session; it sits on its start page for 20 s or more on a phone meanwhile.
        if re.search(rb'team create connect \(matchmaker start\)|State: OpenPlaceInitialization', data):
            events.append(b'placeopen')
        # The experience the place belongs to (a Publish As names its new one): for Studio's Manage Audience, which
        # the app shows in its own WebView (fill.py check_manage_audience).
        # Studio's Manage Audience panel being made (its PublishPlaceAs widget): fill.py asks studiomenu.dll for it.
        if b'rbxm_PublishStatus' in data:
            events.append(b'audiencepanel')
        universes = [u for m in re.finditer(rb'dstUniverse=(\d+)|universeid: (\d+)', data)
                     for u in m.groups() if u and int(u)]
        if universes:
            events.append(b'universe ' + universes[-1])
        # This Studio's sign-in page is up, whether or not a sign-in was asked for yet: the place picker starts
        # Studio early, and waiting for "Sign in" before noting it left "Loading sign-in…" up for good.
        if re.search(rb'Running plugin sabuiltin_LoginPage\.rbxm', data) and studio_log(newest):
            events.append(b'signinpage')
        # Studio closed its last window and exited Qt's main event loop. Under Wine/FEX it panics in RSL
        # ~0.1 s later and hangs 35-55 s printing "past shutdown deadline" with no window.
        if EXIT_LOOP_MARKER in data and studio_log(newest):
            events.append(b'exiting')
        if fresh:
            # Recover layout/play readiness on helper restart, but never replay old file/place actions.
            keep = [e for e in events if e in (b'ui', b'ui0')][-1:]
            keep.extend([e for e in events if e in (b'script', b'noscript')][-1:])
            keep.extend([e for e in events if e.startswith(b'tabs ')][-1:])
            keep.extend([e for e in events if e == b'pluginui0' or e.startswith(b'pluginui ')][-1:])
            keep.extend(e for e in events if e in (b'playstarting', b'play', b'playend'))
            keep.extend(e for e in events if e in (b'signinpage', b'signedin', b'signedout'))
            keep.extend([e for e in events if e.startswith(b'universe ')][-1:])
            keep.extend([e for e in events if e == b'exiting'][-1:])
            events = keep
        return events

    def exiting(self):
        """Whether the current Studio's log has passed the main-event-loop exit line, without advancing
        self.pos (called when no Studio window is visible so startup/reopen events are not dropped)."""
        path = self.path or self.newest()
        if not path or not studio_log(path):
            return False
        pos = self.pos if path == self.path else 0
        try:
            with open(path, 'rb') as f:
                f.seek(pos)
                data = f.read(262144)
        except OSError:
            return False
        return EXIT_LOOP_MARKER in data

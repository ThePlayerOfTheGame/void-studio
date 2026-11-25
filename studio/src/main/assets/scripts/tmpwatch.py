"""Changes to the files in /tmp the app and the scripts talk through, from Linux inotify (through ctypes).

fill.py used to look at them on timers: its main loop stat()ed the mode file and its tab-command thread opened the
command file every 50 ms, 40 system calls a second, each one stopped and translated by PRoot. Here one thread waits
in read() on an inotify descriptor watching /tmp, and counts each name's changes (a write closed, a rename into or
out of place, a removal); the loops compare counts, which costs nothing, and are woken through callbacks.

Where inotify is not there (no libc symbol, the call fails, or the probe write is never seen: some file systems and
sandboxes deliver nothing), active stays False and callers keep their timed looks.
"""
import ctypes
import ctypes.util
import errno
import os
import select
import struct
import threading
import time

IN_MODIFY = 0x002
IN_CLOSE_WRITE = 0x008
IN_MOVED_FROM = 0x040
IN_MOVED_TO = 0x080
IN_CREATE = 0x100
IN_DELETE = 0x200
IN_Q_OVERFLOW = 0x4000
IN_NONBLOCK = 0o4000
IN_CLOEXEC = 0o2000000
MASK = IN_CLOSE_WRITE | IN_MOVED_FROM | IN_MOVED_TO | IN_DELETE | IN_CREATE
EVENT = struct.Struct('iIII')   # wd, mask, cookie, len (then len bytes of name)
PROBE = '.studio-droid-watch-probe'


class TmpWatch:
    """Per-name change counts for one directory. start() returns whether inotify works here."""

    def __init__(self, directory='/tmp'):
        self.directory = directory
        self.active = False
        self.fd = -1
        self.counts = {}
        self.lock = threading.Lock()
        self.seen = threading.Condition(self.lock)
        self.callbacks = []   # (names, fn): fn() called on the watch thread after one of NAMES changed
        self.tracked = {PROBE}

    def _want(self, name):
        if name.endswith('.part') or name.endswith('.tmp'):
            return False
        return name.startswith('studio-droid-') or name.startswith('.studio-droid-') or name in self.tracked

    def count(self, name):
        """How many times NAME changed (a number to compare; 0 before the first change)."""
        return self.counts.get(name, 0)

    def on_change(self, names, fn):
        frozen = frozenset(names)
        self.tracked.update(frozen)
        self.callbacks.append((frozen, fn))

    def wait_for(self, name, have, timeout):
        """Waits (up to TIMEOUT s) until NAME's count is no longer HAVE; returns its count."""
        self.tracked.add(name)
        end = time.monotonic() + timeout
        with self.seen:
            while self.counts.get(name, 0) == have:
                left = end - time.monotonic()
                if left <= 0:
                    break
                self.seen.wait(left)
            return self.counts.get(name, 0)

    def start(self):
        try:
            libc = ctypes.CDLL(ctypes.util.find_library('c') or 'libc.so.6', use_errno=True)
            init = libc.inotify_init1
            add = libc.inotify_add_watch
        except (OSError, AttributeError):
            return False
        add.argtypes = [ctypes.c_int, ctypes.c_char_p, ctypes.c_uint32]
        fd = init(IN_NONBLOCK | IN_CLOEXEC)
        if fd < 0:
            return False
        if add(fd, os.fsencode(self.directory), MASK) < 0:
            os.close(fd)
            return False
        self.fd = fd
        # Seen through this descriptor at all? (Some sandboxes accept the watch and deliver nothing.)
        probe = os.path.join(self.directory, PROBE)
        try:
            with open(probe, 'w') as f:
                f.write('1\n')
            os.remove(probe)
        except OSError:
            pass
        end = time.monotonic() + 1.0
        while time.monotonic() < end and not self.counts.get(PROBE):
            self._read(max(0.0, end - time.monotonic()))
        if not self.counts.get(PROBE):
            os.close(fd)
            self.fd = -1
            return False
        self.active = True
        threading.Thread(target=self._run, name='tmp watch', daemon=True).start()
        return True

    def _read(self, timeout):
        try:
            ready, _, _ = select.select([self.fd], [], [], timeout)
        except (OSError, ValueError):
            return False
        if not ready:
            return True
        try:
            data = os.read(self.fd, 64 * 1024)
        except BlockingIOError:
            return True
        except OSError as e:
            return e.errno == errno.EINTR
        changed = set()
        overflow = False
        at = 0
        while at + EVENT.size <= len(data):
            _, mask, _, size = EVENT.unpack_from(data, at)
            name = data[at + EVENT.size:at + EVENT.size + size].split(b'\0', 1)[0]
            at += EVENT.size + size
            if mask & IN_Q_OVERFLOW:
                overflow = True
            elif name:
                decoded = os.fsdecode(name)
                if self._want(decoded):
                    changed.add(decoded)
        if not changed and not overflow:
            return True
        with self.seen:
            if overflow:   # events were lost: everything may have changed
                changed.update(self.counts)
            for name in changed:
                self.counts[name] = self.counts.get(name, 0) + 1
            self.seen.notify_all()
        for names, fn in self.callbacks:
            if overflow or names & changed:
                try:
                    fn()
                except Exception:   # a callback's problem must not end the watch
                    pass
        return True

    def _run(self):
        while self._read(5.0):
            pass
        self.active = False   # the descriptor broke: callers go back to their timed looks
        with self.seen:
            self.seen.notify_all()

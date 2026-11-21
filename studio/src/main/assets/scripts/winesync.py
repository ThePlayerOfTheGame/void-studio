#!/usr/bin/env python3
"""Print which of Wine's fast synchronization primitives this phone's kernel can run: "ntsync", "fsync" or "none".

env.sh runs it once per kernel (cached) and sets WINENTSYNC=1 or WINEFSYNC=1 from it; the default, and the answer
on older kernels such as the POCO F1's 4.9, is Wine's server-side sync, which works everywhere.

- ntsync: /dev/ntsync opens (Linux 6.14+, and the device must be reachable from the app).
- fsync: the futex_waitv system call is there (Linux 5.16+), and a futex in a file mapped shared through /dev/shm
  (where Wine keeps fsync's shared memory) wakes a waiter in another process. Android has no /dev/shm: the app binds
  a plain directory there (files/shm, Runtime.java); shared memory that doesn't cross PRoot's processes (as
  PulseAudio's did) would hang Wine instead.
"""
import ctypes
import ctypes.util
import errno
import mmap
import os
import struct
import sys
import time

FUTEX_WAITV = 449          # the same number on aarch64 and x86_64 (the generic table)
FUTEX = {'aarch64': 98, 'x86_64': 202}
FUTEX_WAKE = 1
FUTEX2_SIZE_U32 = 0x02
CLOCK_MONOTONIC = 1


def libc():
    lib = ctypes.CDLL(ctypes.util.find_library('c') or 'libc.so.6', use_errno=True)
    lib.syscall.restype = ctypes.c_long
    return lib


class Timespec(ctypes.Structure):
    _fields_ = [('tv_sec', ctypes.c_long), ('tv_nsec', ctypes.c_long)]


def has_futex_waitv(lib):
    """futex_waitv(NULL, 0, ...) fails with EINVAL where the call exists, ENOSYS where it does not."""
    ctypes.set_errno(0)
    r = lib.syscall(ctypes.c_long(FUTEX_WAITV), None, ctypes.c_uint(0), ctypes.c_uint(0), None, ctypes.c_int(0))
    return r == -1 and ctypes.get_errno() == errno.EINVAL


def shared_futex_works(lib, directory='/dev/shm'):
    """A futex_waitv in this process on a word of a file mapped shared from DIRECTORY, woken from a child."""
    futex = FUTEX.get(os.uname().machine)
    if futex is None or not os.path.isdir(directory):
        return False
    path = os.path.join(directory, 'studio-droid-fsync-probe-%d' % os.getpid())
    try:
        fd = os.open(path, os.O_RDWR | os.O_CREAT | os.O_EXCL, 0o600)
    except OSError:
        return False
    try:
        os.unlink(path)
        os.ftruncate(fd, mmap.PAGESIZE)
        mem = mmap.mmap(fd, mmap.PAGESIZE, mmap.MAP_SHARED, mmap.PROT_READ | mmap.PROT_WRITE)
    except OSError:
        os.close(fd)
        return False
    word = ctypes.c_uint32.from_buffer(mem)
    addr = ctypes.addressof(word)
    pid = os.fork()
    if pid == 0:
        try:
            time.sleep(0.05)
            word.value = 1
            lib.syscall(ctypes.c_long(futex), ctypes.c_void_p(addr), ctypes.c_int(FUTEX_WAKE), ctypes.c_int(1),
                        None, None, ctypes.c_int(0))
        finally:
            os._exit(0)
    ok = False
    try:
        waiter = struct.pack('<QQII', 0, addr, FUTEX2_SIZE_U32, 0)   # val, uaddr, flags (shared, u32), reserved
        buf = ctypes.create_string_buffer(waiter, len(waiter))
        now = time.clock_gettime(CLOCK_MONOTONIC)
        until = Timespec(int(now) + 2, int((now % 1) * 1e9))
        ctypes.set_errno(0)
        r = lib.syscall(ctypes.c_long(FUTEX_WAITV), buf, ctypes.c_uint(1), ctypes.c_uint(0), ctypes.byref(until),
                        ctypes.c_int(CLOCK_MONOTONIC))
        err = ctypes.get_errno()
        # Woken (0, the waiter's index), or the word had changed before the wait began (EAGAIN): either way the
        # other process's write reached this mapping. A timeout is the failure.
        ok = word.value == 1 and (r == 0 or (r == -1 and err == errno.EAGAIN))
    finally:
        os.waitpid(pid, 0)
        del word
        mem.close()
        os.close(fd)
    return ok


def main():
    try:
        fd = os.open('/dev/ntsync', os.O_RDWR | os.O_CLOEXEC)
        os.close(fd)
        return 'ntsync'
    except OSError:
        pass
    try:
        lib = libc()
        if has_futex_waitv(lib) and shared_futex_works(lib):
            return 'fsync'
    except (OSError, AttributeError, ValueError):
        pass
    return 'none'


if __name__ == '__main__':
    sys.stdout.write(main() + '\n')

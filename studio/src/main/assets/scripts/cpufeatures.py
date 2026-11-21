#!/usr/bin/env python3
"""Print a FEX_HOSTFEATURES value for this phone's CPU (empty when nothing needs forcing).

FEX under Wine learns the CPU's features from registry values Wine fills by reading the CPU's ID
registers. Kernels before 4.11 (no HWCAP_CPUID) don't let programs read them, so Wine leaves them
empty and FEX assumes a bare ARMv8.0 CPU: no LSE atomics (every x86 lock becomes a slow
exclusive-load loop), no LRCPC (x86 memory ordering costs full barriers), no CRC/AES/SHA.

Crypto is taken from the kernel's own feature list. Atomics and LRCPC come from it too, or, where
an old kernel doesn't list them, from running LDADD / LDAPR on every core in a throwaway child process: a CPU
without it dies with SIGILL there, never in Studio. Big.LITTLE phones can mix cores, so a feature
is only used when every core has it.

The newer extensions the bundled libarm64ecfex.dll can use (FlagM, FlagM2, LRCPC2, FRINTTS, AFP, RPRES, DotProd,
FCMA, 128-bit PMULL) come from the kernel's list; DotProd and LRCPC2 also from a per-core probe (UDOT, LDAPUR),
since a 4.9 kernel lists neither on cores that have them (the POCO F1's Kryo 385 has DotProd). The rest are on
ARMv8.3+ cores only, which run kernels that list them.
"""
import ctypes
import mmap
import os
import struct
import sys

LDAPR_X1_X0 = 0xF8BFC001  # ldapr x1, [x0]
LDADD_W1_W2_X0 = 0xB8210002  # ldadd w1, w2, [x0] (LSE)
UDOT_V0_V1_V2 = 0x6E829420  # udot v0.4s, v1.16b, v2.16b (DotProd)
LDAPUR_W1_X0 = 0x99400001  # ldapur w1, [x0] (LRCPC2)
# FEX_HOSTFEATURES name for each feature the kernel's list names ("Features" in /proc/cpuinfo), in FEX's order.
KERNEL_FLAGS = (
    ('flagm', 'enableflagm'),
    ('flagm2', 'enableflagm2'),
    ('frint', 'enablefrintts'),
    ('afp', 'enableafp'),
    ('rpres', 'enablerpres'),
    ('fcma', 'enablefcma'),
    ('pmull', 'enablepmull128'),
)
RET = 0xD65F03C0


def cpu_flags():
    """Feature names every core reports (the intersection of the per-processor lists)."""
    common = None
    try:
        with open('/proc/cpuinfo') as f:
            for line in f:
                if line.startswith('Features'):
                    flags = set(line.split(':', 1)[1].split())
                    common = flags if common is None else common & flags
    except OSError:
        pass
    return common or set()


def clear_cache_fn():
    """libgcc's __clear_cache(begin, end), or None. AArch64's instruction cache doesn't see stores: code written
    to memory must be cleaned out of the data cache and the instruction cache invalidated before it runs, or the
    core can execute what was there before (zeros: SIGILL), which read as "this CPU lacks the feature"."""
    for name in ('libgcc_s.so.1', None):
        try:
            fn = ctypes.CDLL(name)['__clear_cache']
        except (OSError, AttributeError):
            continue
        fn.argtypes, fn.restype = [ctypes.c_void_p, ctypes.c_void_p], None
        return fn
    return None


def executable(code):
    """CODE in executable memory, coherent with the instruction cache: (buffer, address). Anonymous memory flushed
    with __clear_cache; without it, a file mapped executable, which the kernel makes coherent as it does for
    every library it maps."""
    flush = clear_cache_fn()
    if flush is not None:
        buf = mmap.mmap(-1, mmap.PAGESIZE, prot=mmap.PROT_READ | mmap.PROT_WRITE | mmap.PROT_EXEC)
        buf.write(code)
        addr = ctypes.addressof(ctypes.c_char.from_buffer(buf))
        flush(addr, addr + len(code))
        return buf, addr
    import tempfile
    with tempfile.TemporaryFile() as f:
        f.write(code.ljust(mmap.PAGESIZE, b'\0'))
        f.flush()
        # Private and writable only so ctypes can take its address: never written, it stays the file's page.
        buf = mmap.mmap(f.fileno(), mmap.PAGESIZE, flags=mmap.MAP_PRIVATE,
                        prot=mmap.PROT_READ | mmap.PROT_WRITE | mmap.PROT_EXEC)
    return buf, ctypes.addressof(ctypes.c_char.from_buffer(buf))


def runs_on_all_cores(word):
    """True when the instruction runs (no SIGILL) on every core this process may use."""
    code = struct.pack('<II', word, RET)
    try:
        cpus = sorted(os.sched_getaffinity(0))
    except (AttributeError, OSError):
        cpus = [None]
    try:
        for cpu in cpus:
            pid = os.fork()
            if pid == 0:
                try:
                    if cpu is not None:
                        os.sched_setaffinity(0, {cpu})
                    buf, addr = executable(code)
                    fn = ctypes.CFUNCTYPE(None, ctypes.c_void_p)(addr)
                    data = ctypes.create_string_buffer(64)
                    fn(ctypes.addressof(data))
                    os._exit(0)
                except BaseException:
                    os._exit(2)
            _, status = os.waitpid(pid, 0)
            if not (os.WIFEXITED(status) and os.WEXITSTATUS(status) == 0):
                return False
    except BaseException:
        # PRoot/Android can refuse fork, affinity or executable anonymous memory. A failed probe
        # must not take the whole feature list down with it: the caller still has /proc/cpuinfo.
        return False
    return True


def main():
    if os.uname().machine != 'aarch64':
        return ''
    flags = cpu_flags()
    enable = []
    if 'atomics' in flags or runs_on_all_cores(LDADD_W1_W2_X0):
        enable.append('enableatomics')
    if 'lrcpc' in flags or runs_on_all_cores(LDAPR_X1_X0):
        enable.append('enablelrcpc')
    if {'aes', 'pmull', 'sha1', 'sha2', 'crc32'} <= flags:
        enable.append('enablecrypto')
    if 'ilrcpc' in flags or ('enablelrcpc' in enable and runs_on_all_cores(LDAPUR_W1_X0)):
        enable.append('enablelrcpc2')
    if 'asimddp' in flags or runs_on_all_cores(UDOT_V0_V1_V2):
        enable.append('enabledotprod')
    enable += [name for flag, name in KERNEL_FLAGS if flag in flags]
    return ','.join(enable)


if __name__ == '__main__':
    sys.stdout.write(main() + '\n')

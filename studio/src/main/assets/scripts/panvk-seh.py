#!/usr/bin/env python3
"""Bounded Wine `err+seh` diagnostics for the PanVK Studio launch.

The wrapper streams Wine stderr to the original stderr byte-for-byte, forwards
Wine's stdout unchanged, and saves only a small allowlisted snapshot to
/root/.studio-droid-panvk-seh (or VOID_PANVK_SEH_PATH in tests).  No raw
stderr, addresses, paths, register dumps, or symbols are written to any new
file by this helper.
"""

import errno
import os
import re
import select
import subprocess
import sys
import tempfile
import time

DEFAULT_OUT_PATH = "/root/.studio-droid-panvk-seh"
MAX_SNAPSHOT_BYTES = 512
MAX_EXCEPTION_CODES = 4
MAX_MODULES = 4
MAX_LINE_BYTES = 4096
FINAL_DRAIN_SECONDS = 0.05

# Stable, bounded module IDs.  Only these exact canonical tokens are ever
# written, regardless of what Wine or Studio prints on stderr.
MODULE_ALIASES = {
    "robloxstudiobeta.exe": "robloxstudiobeta",
    "robloxstudiobeta": "robloxstudiobeta",
    "libvulkan_panfrost.so": "libvulkan_panfrost",
    "libvulkan_panfrost": "libvulkan_panfrost",
    "libvulkan.so.1": "libvulkan",
    "libvulkan.so": "libvulkan",
    "libarm64ecfex.so": "libarm64ecfex",
    "libarm64ecfex.dll": "libarm64ecfex",
    "libwow64fex.so": "libwow64fex",
    "libwow64fex.dll": "libwow64fex",
    "ntdll.dll": "ntdll",
    "ntdll.so": "ntdll",
    "kernelbase.dll": "kernelbase",
    "kernel32.dll": "kernel32",
    "winex11.drv.so": "winex11",
    "winex11.drv": "winex11",
    "win32u.so": "win32u",
    "win32u.dll": "win32u",
    "winevulkan.dll": "winevulkan",
    "winevulkan.so": "winevulkan",
    "ucrtbase.dll": "ucrtbase",
    "msvcrt.dll": "msvcrt",
    "dxgi.dll": "dxgi",
    "d3d11.dll": "d3d11",
    "wined3d.dll": "wined3d",
}

_MODULE_RE = re.compile(
    r"(?<![A-Za-z0-9_])("
    + "|".join(re.escape(alias) for alias in sorted(MODULE_ALIASES, key=len, reverse=True))
    + r")(?![A-Za-z0-9_])",
    re.IGNORECASE,
)

# Wine 11 ERR_(seh) line:
#   err:seh:NtRaiseException Unhandled exception code c0000005 flags 0 addr 0x...
_UNHANDLED_CODE_RE = re.compile(
    r"\bUnhandled exception code\s+([0-9a-fA-F]{1,8})\b", re.IGNORECASE
)
# Defensive support for variants with a 0x prefix or "Unhandled exception 0x...".
_UNHANDLED_HEX_RE = re.compile(
    r"\bUnhandled exception(?:\s+code)?\s+0x([0-9a-fA-F]{1,8})\b", re.IGNORECASE
)
# Wine backtrace lines, if a caller/build routes them to stderr:
#   warn:seh:backtrace: --- Exception c0000005 at ...
_EXCEPTION_AT_RE = re.compile(
    r"---\s*Exception\s+([0-9a-fA-F]{1,8})\b", re.IGNORECASE
)
# Classic Wine unhandled-page-fault message (access violation).
_UNHANDLED_PAGE_FAULT_RE = re.compile(
    r"\bUnhandled (?:page fault|exception:\s*page fault)\b", re.IGNORECASE
)
_BACKTRACE_HINT_RE = re.compile(
    r"(?:backtrace:|---\s*Exception\b|\bUnhandled\s|"
    r"^\s*=>|^\s*\d+\s+0x[0-9a-fA-F]+\s+in\s+)",
    re.IGNORECASE,
)


def _make_snapshot(codes, modules):
    lines = [
        "schema=1",
        "exception_seen=%d" % (1 if codes else 0),
        "exception_count=%d" % len(codes),
    ]
    for index, code in enumerate(codes, 1):
        lines.append("exception_code_%d=%08x" % (index, code))
    lines.append("module_count=%d" % len(modules))
    for index, module in enumerate(modules, 1):
        lines.append("module_id_%d=%s" % (index, module))
    data = ("\n".join(lines) + "\n").encode("ascii")
    if len(data) > MAX_SNAPSHOT_BYTES:
        # Counts are bounded so this should be unreachable; keep the file
        # strictly bounded even if the constants above are changed later.
        data = data[:MAX_SNAPSHOT_BYTES]
        if not data.endswith(b"\n"):
            data = data.rsplit(b"\n", 1)[0] + b"\n"
    return data


class SnapshotWriter:
    """Atomically replace a 0600 file containing only safe snapshot fields."""

    def __init__(self, path):
        self.path = path
        self.last_data = None

    def write(self, data, force=False):
        if not force and data == self.last_data:
            return
        directory = os.path.dirname(self.path) or "."
        tmp = None
        try:
            fd, tmp = tempfile.mkstemp(prefix=".studio-droid-panvk-seh.", dir=directory)
            try:
                os.fchmod(fd, 0o600)
                view = memoryview(data)
                while view:
                    written = os.write(fd, view)
                    if written <= 0:
                        break
                    view = view[written:]
            finally:
                os.close(fd)
            os.replace(tmp, self.path)
            tmp = None
            self.last_data = data
        except OSError:
            # Diagnostics must never prevent Wine/Studio from starting or
            # changing its exit code.
            pass
        finally:
            if tmp:
                try:
                    os.unlink(tmp)
                except OSError:
                    pass


class SehParser:
    def __init__(self, writer):
        self.writer = writer
        self.codes = []
        self.modules = []
        self.pending = bytearray()
        self.overflow = False
        self.write_snapshot(force=True)

    def write_snapshot(self, force=False):
        self.writer.write(_make_snapshot(self.codes, self.modules), force=force)

    def reset(self):
        self.codes = []
        self.modules = []
        self.pending.clear()
        self.overflow = False
        self.write_snapshot(force=True)

    def _add_code(self, code):
        code &= 0xFFFFFFFF
        if code in self.codes or len(self.codes) >= MAX_EXCEPTION_CODES:
            return False
        self.codes.append(code)
        return True

    def _add_module(self, module):
        if module in self.modules or len(self.modules) >= MAX_MODULES:
            return False
        self.modules.append(module)
        return True

    def parse_line(self, raw_line):
        line = raw_line.decode("ascii", "ignore").rstrip("\r")
        if not line:
            return

        changed = False
        code = None
        match = _UNHANDLED_CODE_RE.search(line)
        if match:
            code = int(match.group(1), 16)
        else:
            match = _UNHANDLED_HEX_RE.search(line)
            if match:
                code = int(match.group(1), 16)
            else:
                match = _EXCEPTION_AT_RE.search(line)
                if match:
                    code = int(match.group(1), 16)
                elif _UNHANDLED_PAGE_FAULT_RE.search(line):
                    code = 0xC0000005

        if code is not None:
            changed |= self._add_code(code)

        if code is not None or _BACKTRACE_HINT_RE.search(line):
            for match in _MODULE_RE.finditer(line):
                canonical = MODULE_ALIASES.get(match.group(1).lower())
                if canonical:
                    changed |= self._add_module(canonical)

        if changed:
            self.write_snapshot()

    def feed(self, data):
        index = 0
        length = len(data)
        while index < length:
            newline = data.find(b"\n", index)
            if newline < 0:
                if not self.overflow:
                    room = MAX_LINE_BYTES - len(self.pending)
                    if room > 0:
                        self.pending.extend(data[index:index + room])
                    if length - index > room:
                        self.overflow = True
                return
            part = data[index:newline]
            if not self.overflow:
                room = MAX_LINE_BYTES - len(self.pending)
                if room > 0:
                    self.pending.extend(part[:room])
                if len(part) > room:
                    self.overflow = True
            line = bytes(self.pending)
            self.pending.clear()
            self.overflow = False
            self.parse_line(line)
            index = newline + 1

    def finish(self):
        if self.pending:
            line = bytes(self.pending)
            self.pending.clear()
            self.overflow = False
            self.parse_line(line)
        self.write_snapshot()


def _wine_environment():
    env = os.environ.copy()
    present = env.pop("VOID_PANVK_SEH_PRELOAD_PRESENT", None)
    preload = env.pop("VOID_PANVK_SEH_LD_PRELOAD", None)
    env.pop("VOID_PANVK_SEH_PATH", None)
    if present is None:
        # Tolerate direct invocation: preserve any existing LD_PRELOAD for Wine.
        if "LD_PRELOAD" in env:
            present = "1"
            preload = env.get("LD_PRELOAD", "")
        else:
            present = "0"
            preload = ""
    env.pop("LD_PRELOAD", None)
    if present == "1":
        env["LD_PRELOAD"] = preload or ""
    env["WINEDEBUG"] = "-all,err+seh"
    return env


class StreamForwarder:
    def __init__(self, target_fd):
        self.target_fd = target_fd
        self.broken = False

    def write(self, data):
        if self.broken:
            return
        view = memoryview(data)
        try:
            while view:
                try:
                    written = os.write(self.target_fd, view)
                except InterruptedError:
                    continue
                if written <= 0:
                    break
                view = view[written:]
        except OSError:
            # The original stdout/stderr may be closed or a pipe may have gone
            # away.  Keep running and parsing so Wine's exit code is still
            # preserved.
            self.broken = True


def run(command):
    out_path = os.environ.get("VOID_PANVK_SEH_PATH") or DEFAULT_OUT_PATH
    writer = SnapshotWriter(out_path)
    parser = SehParser(writer)
    stdout_forwarder = StreamForwarder(1)
    stderr_forwarder = StreamForwarder(2)
    env = _wine_environment()

    try:
        proc = subprocess.Popen(
            command,
            stdin=None,
            stdout=subprocess.PIPE,
            stderr=subprocess.PIPE,
            close_fds=True,
            env=env,
        )
    except FileNotFoundError:
        return 127
    except PermissionError:
        return 126
    except OSError as exc:
        if exc.errno == errno.ENOENT:
            return 127
        return 126

    streams = {}
    for stream, forwarder, parse in (
        (proc.stdout, stdout_forwarder, False),
        (proc.stderr, stderr_forwarder, True),
    ):
        fd = stream.fileno()
        try:
            os.set_blocking(fd, False)
        except (AttributeError, OSError):
            pass
        streams[fd] = {"stream": stream, "forwarder": forwarder,
                       "parse": parse, "eof": False}

    def drain(fd, entry):
        # A continuously writing child must not starve the other pipe or
        # prevent the parent exit and drain deadline from being checked.
        for _ in range(8):
            if entry["eof"]:
                break
            try:
                chunk = os.read(fd, 65536)
            except BlockingIOError:
                break
            except InterruptedError:
                continue
            except OSError:
                entry["eof"] = True
                break
            if not chunk:
                entry["eof"] = True
                break
            entry["forwarder"].write(chunk)
            if entry["parse"]:
                parser.feed(chunk)

    def drain_all():
        for fd, entry in streams.items():
            drain(fd, entry)

    try:
        while True:
            drain_all()
            rc = proc.poll()
            if rc is not None:
                break
            open_fds = [fd for fd, entry in streams.items()
                        if not entry["eof"]]
            if open_fds:
                try:
                    select.select(open_fds, [], [], 0.05)
                except (InterruptedError, OSError, ValueError):
                    pass
            else:
                try:
                    proc.wait(timeout=0.05)
                except subprocess.TimeoutExpired:
                    pass

        # Wine helpers (explorer, winedevice, CrashHandler, ...) can inherit
        # the stdout/stderr pipe write ends and keep them open after the main
        # Wine process exits.  Drain only what is already available for a very
        # short bounded interval, then close the read ends so the wrapper and
        # its caller cannot block on an inherited helper pipe.
        deadline = time.monotonic() + FINAL_DRAIN_SECONDS
        while True:
            drain_all()
            open_fds = [fd for fd, entry in streams.items()
                        if not entry["eof"]]
            if not open_fds:
                break
            remaining = deadline - time.monotonic()
            if remaining <= 0:
                break
            try:
                ready, _, _ = select.select(open_fds, [], [], remaining)
            except (InterruptedError, OSError, ValueError):
                break
            if not ready:
                break
        parser.finish()
    finally:
        for entry in streams.values():
            try:
                entry["stream"].close()
            except OSError:
                pass

    rc = proc.wait()
    if rc < 0:
        return 128 + (-rc)
    return rc


def main(argv):
    if len(argv) < 4 or argv[1] != "run" or argv[2] != "--":
        # Usage: panvk-seh.py run -- COMMAND [ARGS...]
        return 2
    return run(argv[3:])


if __name__ == "__main__":
    sys.exit(main(sys.argv))

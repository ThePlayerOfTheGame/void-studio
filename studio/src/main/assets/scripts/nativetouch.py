"""Load our signature-guarded DLL and authorize the Android app's private touch connection.

Contacts bypass Python/MCP entirely: Android and the DLL use one authenticated TCP stream.
This manager only handles process identity, play-session authorization and health reporting.
The DLL locates Studio's native entries by signature; if a future build no longer matches,
it reports unsupported and the existing X/Wine single-touch input keeps working.
"""
import json
import os
from pathlib import Path
import secrets
import shlex
import shutil
import socket
import struct
import subprocess
import threading
import time

PROTOCOL = 1
PORT = 8792
DROP_ENV = ('WINESERVERSOCKET', 'WINELOADERNOEXEC', 'WINEPRELOADRESERVE', 'LD_PRELOAD', 'WINE_LD_PRELOAD')


def process_start(pid):
    """The process's start time (clock ticks since boot): with the pid, identifies it across pid reuse."""
    try:
        return (Path('/proc') / str(pid) / 'stat').read_bytes().rsplit(b')', 1)[1].split()[19]
    except (OSError, IndexError):
        return None


def find_target(prefix):
    """Bind to the running executable, not the newer version an updater may have staged."""
    prefix = Path(prefix)
    matches = []
    for entry in Path('/proc').iterdir():
        if not entry.name.isdigit():
            continue
        try:
            if entry.stat().st_uid != os.getuid():
                continue
            args = (entry / 'cmdline').read_bytes().split(b'\0')
            if not args[0].endswith(b'RobloxStudioBeta.exe'):
                continue
            env = dict(os.fsdecode(v).split('=', 1) for v in (entry / 'environ').read_bytes().split(b'\0') if b'=' in v)
            if env.get('WINEPREFIX', '').rstrip('/') != str(prefix).rstrip('/'):
                continue
            # Wine can chdir("/") after mapping the PE. The mapped header identifies the
            # actual version even then; /proc contains Android's host paths, not PRoot paths.
            mapped = set()
            try:
                for line in (entry / 'maps').read_text().splitlines():
                    fields = line.split(None, 5)
                    path = fields[5].removesuffix(' (deleted)') if len(fields) == 6 else ''
                    if path.endswith('/RobloxStudioBeta.exe') and '/drive_c/' in path:
                        candidate = prefix / 'drive_c' / path.rsplit('/drive_c/', 1)[1]
                        if candidate.is_file():
                            mapped.add(candidate.resolve())
            except OSError:
                pass
            if len(mapped) == 1:
                matches.append((int(entry.name), env, mapped.pop()))
                continue
            arg = os.fsdecode(args[0])
            if arg.lower().startswith('c:\\'):
                exe = prefix / 'drive_c' / arg[3:].replace('\\', '/')
            elif arg.startswith('/'):
                exe = Path(arg)
            else:
                exe = (entry / 'cwd').resolve() / 'RobloxStudioBeta.exe'
            if exe.is_file():
                matches.append((int(entry.name), env, exe.resolve()))
        except (OSError, ValueError):
            continue
    if len(matches) != 1:
        raise OSError('expected one running Studio in this prefix, found %d' % len(matches))
    return matches[0]


class NativeTouchBridge:
    def __init__(self, state_dir='/tmp', prefix=None, on_change=None):
        self.directory = Path(state_dir)
        self.prefix = Path(prefix or os.environ.get('WINEPREFIX', '/root/prefix'))
        self.config = self.directory / 'studio-droid-native-touch.config'
        self.status = self.directory / 'studio-droid-native-touch.status'
        self.on_change = on_change or (lambda: None)
        self.cv = threading.Condition()
        self.session = ''
        self.enabled = self.ready = False
        self.token = secrets.token_hex(32)
        self.error = ''
        self.thread = None
        self.loaded_pid = None
        self.loaded_start = None
        self.unsupported_pid = None
        self.attempted_pid = None
        self.retry_at = 0.0
        self._auth_status_stamp = None

    def _write_config(self):  # cv held
        self.directory.mkdir(parents=True, exist_ok=True)
        part = self.config.with_suffix('.part')
        fd = os.open(part, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
        with os.fdopen(fd, 'w') as out:
            out.write('SDT1 %s %d\n' % (self.token, self.enabled))
        os.replace(part, self.config)

    def configure(self, session, enabled):
        with self.cv:
            if session == self.session and bool(enabled) == self.enabled:
                return
            self.session, self.enabled = session, bool(enabled)
            self.ready = False
            self.token = secrets.token_hex(32)
            try:
                self._write_config()  # Disable/revoke old contacts before a view/mode switch.
                self.error = ''
            except OSError as error:
                self.enabled = False
                self.error = str(error)
            if self.enabled and self.thread is None:
                self.thread = threading.Thread(target=self._run, name='native touch loader', daemon=True)
                self.thread.start()
            self.cv.notify_all()
        self.on_change()

    def profile(self):
        with self.cv:
            result = {'protocol': PROTOCOL, 'ready': self.enabled and self.ready}
            if result['ready']:
                result.update(port=PORT, token=self.token)
            elif self.error:
                result['error'] = self.error
            return result

    def _publish(self, token, ready, error=''):
        with self.cv:
            if token != self.token or not self.enabled:
                return
            changed = self.ready != ready or self.error != error
            self.ready, self.error = ready, error
        if changed:
            print('[studio-droid] native touch: ' + ('ready' if ready else error or 'starting'), flush=True)
            self.on_change()

    def _status_stamp(self):
        try:
            st = self.status.stat()
            return (st.st_ino, st.st_mtime_ns)
        except OSError:
            return None

    def _rotate_for_provider_change(self, token, stamp):
        with self.cv:
            if token != self.token or not self.enabled:
                return False
            self.ready = False
            self.token = secrets.token_hex(32)
            self._auth_status_stamp = stamp
            try:
                self._write_config()
                self.error = ''
            except OSError as error:
                self.enabled = False
                self.error = str(error)
                return False
            self.cv.notify_all()
        print('[studio-droid] native touch: provider changed; rotating nonce', flush=True)
        self.on_change()
        return True

    def _authorize(self, token):
        with socket.create_connection(('127.0.0.1', PORT), timeout=0.5) as transport:
            transport.settimeout(0.5)
            transport.sendall(b'SDT1' + token.encode('ascii'))
            reply = b''
            while len(reply) < 8:
                chunk = transport.recv(8 - len(reply))
                if not chunk:
                    raise OSError('native touch closed the handshake')
                reply += chunk
            if reply != b'SDT1' + struct.pack('<I', 0):
                raise OSError('native touch handshake rejected')

    def _status(self, timeout=20):
        # The DLL scans Studio's code (over 100 MB) for its entry points before it reports anything:
        # translated by FEX on a POCO F1 that took longer than the 1.5 s once allowed here.
        deadline = time.monotonic() + timeout
        while time.monotonic() < deadline:
            try:
                status = json.loads(self.status.read_text())
            except (OSError, ValueError):
                status = None
            if status and status.get('state'):
                return status
            time.sleep(0.05)
        return None

    def _load(self, pid, env, exe):
        scripts = Path(__file__).resolve().parent
        dll = scripts / 'studiomultitouch.dll'
        loader = scripts / 'studiomultitouch-load.exe'
        if not dll.is_file() or not loader.is_file():
            raise OSError('native touch DLL/loader is not installed')
        destination = self.prefix / 'drive_c/studio-droid/studiomultitouch.dll'
        destination.parent.mkdir(parents=True, exist_ok=True)
        # A status file left by the previous Studio process must not make this load look
        # successful (or unsupported) before the new DLL has written its own state.
        self.status.unlink(missing_ok=True)
        part = destination.with_suffix('.part')
        shutil.copyfile(dll, part)
        os.replace(part, destination)  # Never rewrite a mapped DLL in place.
        windows_exe = 'C:\\' + str(exe.relative_to((self.prefix / 'drive_c').resolve())).replace('/', '\\')
        wine = os.environ.get('STUDIO_DROID_WINE') or (
            'box64 /opt/soda/bin/wine' if os.environ.get('SD_ENGINE') == 'box64' else '/opt/soda/bin/wine')
        env = {key: value for key, value in env.items() if key not in DROP_ENV}
        result = subprocess.run(shlex.split(wine) + [str(loader), '--studio', windows_exe,
                                '--dll', r'C:\studio-droid\studiomultitouch.dll'],
                                cwd=exe.parent, env=env, capture_output=True, text=True,
                                errors='replace', timeout=20)
        if result.returncode:
            raise OSError('native touch loader failed: ' + (result.stdout + result.stderr)[-400:].strip())
        self.loaded_pid, self.loaded_start = pid, process_start(pid)
        status = self._status()
        if not status:
            raise OSError('native touch did not report a state after loading')
        layout = str(status.get('layout', ''))
        if layout.startswith('guessed'):
            # The DLL didn't recognise how this Studio's send routine reads the touch provider: it uses the
            # first validated build's offsets, and handshakes during Play are refused if those moved.
            print('[studio-droid] native touch: provider offsets not found in this Studio, guessing (%s);'
                  ' multi-touch may not work until the DLL learns the new layout' % layout[8:], flush=True)
        elif layout:
            print('[studio-droid] native touch: provider offsets %s' % layout[6:], flush=True)
        if status.get('state') == 'unsupported':
            self.unsupported_pid = pid
            raise ValueError(status.get('error') or 'this Studio build is not supported; using single-touch input')
        if status.get('state') == 'error':
            raise OSError(status.get('error') or 'native touch listener failed')

    def _run(self):
        while True:
            with self.cv:
                while not self.enabled:
                    self.cv.wait()
                token = self.token
            try:
                if os.environ.get('SD_NATIVE_TOUCH') == '0':
                    raise ValueError('disabled by SD_NATIVE_TOUCH; using single-touch input')
                pid = self.loaded_pid
                # The Studio the DLL is in is still running: skip the /proc scan (every process's
                # cmdline and environ, and Studio's multi-MB maps) that finding it again costs.
                if pid is None or self.loaded_start is None or process_start(pid) != self.loaded_start:
                    pid, env, exe = find_target(self.prefix)
                # The DLL is resident across play tests. Do not keep adding LoadLibrary references.
                if self.loaded_pid != pid:
                    if self.attempted_pid == pid and time.monotonic() < self.retry_at:
                        with self.cv:
                            self.cv.wait(0.5)
                        continue
                    self.attempted_pid, self.retry_at = pid, time.monotonic() + 10
                    self._load(pid, env, exe)
                if self.unsupported_pid == pid:
                    raise ValueError(self.error or 'this Studio build is not supported; using single-touch input')
                with self.cv:
                    if token != self.token or not self.enabled:
                        continue
                    already_ready = self.ready
                if not already_ready:
                    # A single health handshake before advertising readiness; do NOT connect over
                    # an Android client's live stream (it owns the single connection).
                    stamp = self._status_stamp()
                    self._authorize(token)
                    self._auth_status_stamp = stamp
                else:
                    st = self.status.stat()
                    status = json.loads(self.status.read_text())
                    if status.get('state') != 'listening' or status.get('protocol') != PROTOCOL:
                        raise OSError('native touch is not listening')
                    if time.time() - st.st_mtime > 5:
                        raise OSError('native touch status is stale')
                    stamp = (st.st_ino, st.st_mtime_ns)
                    # Switching Server -> Client changes Studio's input provider after the token is issued;
                    # the DLL blocks that nonce until a fresh one is written to the config file.
                    if ('new nonce required' in str(status.get('error', ''))
                            and stamp != self._auth_status_stamp
                            and self._rotate_for_provider_change(token, stamp)):
                        continue
                self._publish(token, True)
            except ValueError as error:
                self._publish(token, False, str(error))
            except (OSError, subprocess.TimeoutExpired) as error:
                if 'handshake rejected' in str(error):
                    try:
                        st = self.status.stat()
                        status = json.loads(self.status.read_text())
                        stamp = (st.st_ino, st.st_mtime_ns)
                        if ('new nonce required' in str(status.get('error', ''))
                                and stamp != self._auth_status_stamp
                                and self._rotate_for_provider_change(token, stamp)):
                            continue
                    except (OSError, ValueError):
                        pass
                self._publish(token, False, str(error))
            with self.cv:
                self.cv.wait(1 if self.ready else 2)

"""Small Android client for Studio's own MCP proxy, adapted from WebStudio/studio_mcp.py.

Only the input connections are started: no web UI, screenshots, LSP or extra Studio.
Run from the app's runtime, not adb's run-as SELinux domain (which cannot map Wine code).
"""
import json
import os
from pathlib import Path
import select
import shlex
import subprocess
import threading
import time


class StudioError(Exception):
    pass


def find_studio(prefix):
    for entry in Path('/proc').iterdir():
        if not entry.name.isdigit():
            continue
        try:
            if entry.stat().st_uid != os.getuid():
                continue
            argv = (entry / 'cmdline').read_bytes().split(b'\0')
            if not argv[0].endswith(b'RobloxStudioBeta.exe'):
                continue
            env = dict(os.fsdecode(v).split('=', 1) for v in (entry / 'environ').read_bytes().split(b'\0') if b'=' in v)
            if env.get('WINEPREFIX', '').rstrip('/') != str(prefix).rstrip('/'):
                continue
            # studio.sh launches a relative executable after chdir. The desktop
            # WebStudio client assumed argv[0] was a full Windows path.
            candidates = list(Path(prefix).glob('drive_c/users/*/AppData/Local/Roblox/Versions/version-*/StudioMCP.exe'))
            if not candidates:
                raise StudioError('StudioMCP.exe is missing from the installed Studio')
            return int(entry.name), env, max(candidates, key=lambda p: p.stat().st_mtime)
        except (OSError, ValueError):
            continue
    raise StudioError('Studio is not running')


class StudioMCP:
    def __init__(self, timeout=8):
        self.timeout = timeout
        self.lock = threading.RLock()
        self.proc = None
        self.studio_pid = None
        self.studio_id = None
        self.buffer = b''
        self.next_id = 0

    def close(self):
        with self.lock:
            if self.proc:
                try:
                    self.proc.stdin.close()
                    self.proc.wait(timeout=2)
                except (OSError, subprocess.TimeoutExpired):
                    try:
                        self.proc.terminate()
                        self.proc.wait(timeout=2)
                    except (OSError, subprocess.TimeoutExpired):
                        try:
                            self.proc.kill()
                            self.proc.wait(timeout=1)
                        except (OSError, subprocess.TimeoutExpired):
                            pass
                self.proc = None
                self.studio_id = None
                self.buffer = b''

    def alive(self):
        return bool(self.proc and self.proc.poll() is None and self.studio_pid
                    and Path('/proc/%d' % self.studio_pid).exists())

    def _send(self, message):
        self.proc.stdin.write((json.dumps(message) + '\n').encode())
        self.proc.stdin.flush()

    def _request(self, method, params=None):
        self.next_id += 1
        message = {'jsonrpc': '2.0', 'id': self.next_id, 'method': method}
        if params is not None:
            message['params'] = params
        self._send(message)
        deadline = time.monotonic() + self.timeout
        while True:
            while b'\n' not in self.buffer:
                remaining = deadline - time.monotonic()
                if remaining <= 0 or not select.select([self.proc.stdout], [], [], remaining)[0]:
                    raise StudioError('Studio MCP did not answer in time')
                chunk = os.read(self.proc.stdout.fileno(), 65536)
                if not chunk:
                    raise StudioError('Studio MCP closed the connection')
                self.buffer += chunk
            line, _, self.buffer = self.buffer.partition(b'\n')
            try:
                reply = json.loads(line)
            except ValueError:
                continue
            if reply.get('id') != self.next_id:
                continue
            if 'error' in reply:
                raise StudioError(reply['error'].get('message', 'MCP error'))
            return reply.get('result', {})

    def _start(self):
        pid, env, exe = find_studio(os.environ.get('WINEPREFIX', '/root/prefix'))
        for key in ('WINESERVERSOCKET', 'WINELOADERNOEXEC', 'WINEPRELOADRESERVE', 'LD_PRELOAD', 'WINE_LD_PRELOAD'):
            env.pop(key, None)
        default = 'box64 /opt/soda/bin/wine' if os.environ.get('SD_ENGINE') == 'box64' else '/opt/soda/bin/wine'
        command = shlex.split(os.environ.get('STUDIO_DROID_WINE', default)) + [str(exe)]
        self.proc = subprocess.Popen(command, cwd=exe.parent, env=env, stdin=subprocess.PIPE,
                                     stdout=subprocess.PIPE, stderr=subprocess.DEVNULL, bufsize=0)
        self.studio_pid = pid
        self.buffer = b''
        self._request('initialize', {'protocolVersion': '2025-06-18', 'capabilities': {},
                                    'clientInfo': {'name': 'studio-droid-input', 'version': '1'}})
        self._send({'jsonrpc': '2.0', 'method': 'notifications/initialized'})
        self._request('tools/list')
        self.studio_id = None

    @staticmethod
    def _text(result):
        text = ''.join(c.get('text', '') for c in result.get('content', []) if c.get('type') == 'text')
        if result.get('isError'):
            raise StudioError(text or 'Studio tool failed')
        return text

    def _select(self):
        deadline = time.monotonic() + 10
        while True:
            result = self._request('tools/call', {'name': 'list_roblox_studios', 'arguments': {}})
            try:
                studios = json.loads(self._text(result))
                if isinstance(studios, dict):
                    studios = studios.get('studios', [])
            except ValueError:
                studios = []
            if studios:
                self.studio_id = studios[0]['id']
                return
            if time.monotonic() >= deadline:
                raise StudioError('Studio MCP integration is not connected (Assistant plugin must be loaded)')
            time.sleep(0.3)

    def call(self, name, arguments=None):
        with self.lock:
            try:
                if not self.alive():
                    self.close()
                    self._start()
                if self.studio_id is None:
                    self._select()
                return self._text(self._request('tools/call', {
                    'name': name, 'arguments': dict(arguments or {}, studio_id=self.studio_id)}))
            except (BrokenPipeError, OSError) as error:
                self.close()
                raise StudioError('Lost Studio MCP: ' + str(error)) from error

    def luau(self, code, datamodel='Client'):
        return self.call('execute_luau', {'datamodel_type': datamodel, 'code': code})

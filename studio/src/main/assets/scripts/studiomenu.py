"""Studio's Qt menus for the app's native menus: the Plugins bar and the menus plugins show (PluginMenu).

studiomenu.dll (tools/studiowin/studiomenu.c), loaded into Studio with the native touch loader, reads the
open popup menus and the menu bar through Qt's accessibility interface and answers on 127.0.0.1:8793.
Studio's menus stay behind the app; the app shows the same items and its taps become clicks on the item
where Studio drew it, so a plugin's PluginMenu:ShowAsync returns the action as if it had been clicked.
"""
import json
import os
from pathlib import Path
import shlex
import shutil
import socket
import subprocess
import time

from nativetouch import DROP_ENV, find_target

PORT = 8793


class StudioMenus:
    def __init__(self, prefix=None):
        self.prefix = Path(prefix or os.environ.get('WINEPREFIX', '/root/prefix'))
        self.loaded_pid = None
        self.retry_at = 0.0

    def _load(self):
        pid, env, exe = find_target(self.prefix)
        if pid == self.loaded_pid:
            return True
        if time.monotonic() < self.retry_at:
            return False
        self.retry_at = time.monotonic() + 15
        scripts = Path(__file__).resolve().parent
        dll, loader = scripts / 'studiomenu.dll', scripts / 'studiomultitouch-load.exe'
        if not dll.is_file() or not loader.is_file():
            return False
        destination = self.prefix / 'drive_c/studio-droid/studiomenu.dll'
        destination.parent.mkdir(parents=True, exist_ok=True)
        part = destination.with_suffix('.part')
        shutil.copyfile(dll, part)
        os.replace(part, destination)   # never rewrite a mapped DLL in place
        windows_exe = 'C:\\' + str(exe.relative_to((self.prefix / 'drive_c').resolve())).replace('/', '\\')
        wine = os.environ.get('STUDIO_DROID_WINE') or (
            'box64 /opt/soda/bin/wine' if os.environ.get('SD_ENGINE') == 'box64' else '/opt/soda/bin/wine')
        env = {key: value for key, value in env.items() if key not in DROP_ENV}
        try:
            result = subprocess.run(shlex.split(wine) + [str(loader), '--studio', windows_exe,
                                    '--dll', r'C:\studio-droid\studiomenu.dll'], cwd=exe.parent, env=env,
                                    capture_output=True, text=True, errors='replace', timeout=20)
        except (OSError, subprocess.TimeoutExpired) as error:
            print('[studio-droid] menus: loader failed: %s' % error, flush=True)
            return False
        if result.returncode:
            print('[studio-droid] menus: loader failed: ' + (result.stdout + result.stderr)[-300:].strip(), flush=True)
            return False
        self.loaded_pid = pid
        return True

    def _ask(self, what, timeout=3):
        try:
            with socket.create_connection(('127.0.0.1', PORT), timeout=timeout) as s:
                s.sendall(what.encode() + b'\n')
                data = b''
                while True:
                    chunk = s.recv(65536)
                    if not chunk:
                        break
                    data += chunk
            return json.loads(data.decode('utf-8', 'replace') or '{}')
        except (OSError, ValueError):
            return None

    def ask(self, what, timeout=3):
        """"read" -> {"menus": [...]}, "menubar" -> {"items": [...]}; None while Studio or the DLL is not up.
        TIMEOUT: seconds for the answer (Studio's UI thread answers late during a play test on a slow phone)."""
        answer = self._ask(what, timeout)
        if answer is None:
            # A modal action may already have run before the socket timed out. Never replay it.
            if what.startswith(('qaction ', 'menupress ', 'invoke ', 'filesubmit ', 'filecancel ', 'closewin ',
                                'pluginpress ', 'pluginaction ', 'scriptzoom ', 'scriptpan ')):
                return None
            try:
                if not self._load():
                    return None
            except OSError:
                return None
            time.sleep(0.3)
            answer = self._ask(what, timeout)
        return answer

    def menus(self, timeout=3):
        answer = self.ask('read', timeout)
        return answer.get('menus', []) if answer else []

    def menubar(self):
        answer = self.ask('menubar')
        return answer.get('items', []) if answer else []

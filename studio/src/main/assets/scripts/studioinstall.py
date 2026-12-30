#!/usr/bin/env python3
"""Install or update Roblox Studio from Roblox's own deployment, without RobloxStudioInstaller.exe.

Under the ARM64EC Wine (FEX), Roblox's installer sees an ARM64 machine (IsWow64Process2), finds no
ARM64 Studio and stops with "Roblox no longer supports Windows 32-bit devices", although the x86-64
Studio itself runs fine there. So this does what Linux launchers (Vinegar's rbxbin) do instead: ask
Roblox for the current Studio version, fetch its package manifest, download every package from
setup.rbxcdn.com, check its MD5 and unpack it where the installer would. The package-to-folder map is
read from the installer binary (where Roblox keeps it); PACKAGE_DIRS is the fallback.

  studioinstall.py ROBLOX_DIR            install the current version (if it isn't already)
  studioinstall.py --update ROBLOX_DIR   the same, but give up quietly when Roblox can't be reached

ROBLOX_DIR is the prefix's AppData/Local/Roblox. Versions land in Versions/version-<hash>, built in a
hidden folder and renamed when complete, so a half-finished download is never mistaken for Studio.
"""
import concurrent.futures
import hashlib
import json
import os
import re
import shutil
import sys
import threading
import time
import urllib.request
import zipfile

VERSION_URL = 'https://clientsettingscdn.roblox.com/v2/client-version/WindowsStudio64'
SETUP = 'https://setup.rbxcdn.com/'
INSTALLER_URL = SETUP + 'RobloxStudioInstaller.exe'
APP_SETTINGS = ('<?xml version="1.0" encoding="UTF-8"?>\r\n<Settings>\r\n'
                '        <ContentFolder>content</ContentFolder>\r\n'
                '        <BaseUrl>http://www.roblox.com</BaseUrl>\r\n</Settings>\r\n')
# Copied from RobloxStudioInstaller.exe (2026-10-25); the installer's own copy is preferred.
PACKAGE_DIRS = {
    'ApplicationConfig.zip': 'ApplicationConfig/', 'redist.zip': '', 'RobloxStudio.zip': '',
    'Libraries.zip': '', 'LibrariesQt5.zip': '', 'WebView2.zip': '',
    'WebView2RuntimeInstaller.zip': 'WebView2RuntimeInstaller/',
    'content-avatar.zip': 'content/avatar/', 'content-configs.zip': 'content/configs/',
    'content-fonts.zip': 'content/fonts/', 'content-sky.zip': 'content/sky/',
    'content-sounds.zip': 'content/sounds/', 'content-textures2.zip': 'content/textures/',
    'content-studio_svg_textures.zip': 'content/studio_svg_textures/',
    'content-models.zip': 'content/models/', 'content-qt_translations.zip': 'content/qt_translations/',
    'content-api-docs.zip': 'content/api_docs/',
    'content-textures3.zip': 'PlatformContent/pc/textures/',
    'content-terrain.zip': 'PlatformContent/pc/terrain/',
    'content-platform-fonts.zip': 'PlatformContent/pc/fonts/',
    'content-platform-dictionaries.zip': 'PlatformContent/pc/shared_compression_dictionaries/',
    'extracontent-scripts.zip': 'ExtraContent/scripts/',
    'extracontent-luapackages.zip': 'ExtraContent/LuaPackages/',
    'extracontent-translations.zip': 'ExtraContent/translations/',
    'extracontent-models.zip': 'ExtraContent/models/',
    'extracontent-textures.zip': 'ExtraContent/textures/',
    'studiocontent-models.zip': 'StudioContent/models/',
    'studiocontent-textures.zip': 'StudioContent/textures/',
    'shaders.zip': 'shaders/', 'BuiltInPlugins.zip': 'BuiltInPlugins/',
    'BuiltInStandalonePlugins.zip': 'BuiltInStandalonePlugins/', 'Plugins.zip': 'Plugins/',
    'StudioFonts.zip': 'StudioFonts/', 'ssl.zip': 'ssl/',
}


def say(message):
    print('[studio-droid] ' + message, flush=True)


def fetch(url, timeout=60):
    request = urllib.request.Request(url, headers={'User-Agent': 'Void Studio'})
    with urllib.request.urlopen(request, timeout=timeout) as response:
        return response.read()


def current_version(timeout=60):
    return json.loads(fetch(VERSION_URL, timeout))['clientVersionUpload']


def parse_manifest(text):
    lines = text.replace('\r\n', '\n').split('\n')
    if lines[0] != 'v0':
        raise ValueError('unknown package manifest version ' + lines[0])
    packages = []
    for i in range(1, len(lines) - 3, 4):
        if lines[i]:
            packages.append({'name': lines[i], 'md5': lines[i + 1].lower(),
                             'zip_size': int(lines[i + 2]), 'size': int(lines[i + 3])})
    return packages


def package_dirs(installer):
    """The JSON package map embedded in Roblox's installer, or the built-in copy."""
    try:
        data = open(installer, 'rb').read()
    except OSError:
        return dict(PACKAGE_DIRS)
    for match in re.finditer(rb'\x00(\{"[^\x00]{20,20000}?"\})\x00', data):
        try:
            found = json.loads(match.group(1))
        except ValueError:
            continue
        if isinstance(found, dict) and any(k.endswith('.zip') for k in found):
            return {k: v.replace('\\', '/') for k, v in found.items()}
    return dict(PACKAGE_DIRS)


def download(url, path, md5, attempts=3, arrived=lambda count: None):
    """ARRIVED gets the bytes as they come in, and takes them back (a negative count) when a try fails."""
    for attempt in range(1, attempts + 1):
        got = 0
        try:
            digest = hashlib.md5()
            request = urllib.request.Request(url, headers={'User-Agent': 'Void Studio'})
            with urllib.request.urlopen(request, timeout=60) as response, open(path, 'wb') as out:
                while True:
                    chunk = response.read(1 << 20)
                    if not chunk:
                        break
                    out.write(chunk)
                    digest.update(chunk)
                    got += len(chunk)
                    arrived(len(chunk))
            if digest.hexdigest() == md5:
                return
            raise ValueError('checksum mismatch')
        except (OSError, ValueError) as error:
            arrived(-got)
            if attempt == attempts:
                raise RuntimeError('%s: %s' % (os.path.basename(path), error))
            time.sleep(2 * attempt)


def unpack(archive, target):
    """Extract a package; its entries may use Windows separators. Nothing may land outside target."""
    root = os.path.realpath(target)
    with zipfile.ZipFile(archive) as z:
        for info in z.infolist():
            name = info.filename.replace('\\', '/').lstrip('/')
            if not name or name.endswith('/'):
                continue
            dest = os.path.realpath(os.path.join(root, name))
            if dest != root and not dest.startswith(root + os.sep):
                raise RuntimeError('unsafe path in %s: %s' % (archive, info.filename))
            os.makedirs(os.path.dirname(dest), exist_ok=True)
            with z.open(info) as src, open(dest, 'wb') as out:
                shutil.copyfileobj(src, out, 1 << 20)


PROGRESS_STEP = 4 << 20
PENDING = '.studio-droid-pending'   # in a version folder: downloaded, not yet checked (studioupdate.py); never started


def install(roblox, version, installer, pending=False):
    """Download and unpack VERSION. PENDING: marked as not to be started yet, and the other versions are kept
    (studioupdate.py checks it first, and makes it the one Studio starts or throws it away)."""
    versions = os.path.join(roblox, 'Versions')
    final = os.path.join(versions, version)
    if os.path.isfile(os.path.join(final, 'RobloxStudioBeta.exe')) and not (pending and os.path.exists(os.path.join(final, PENDING))):
        return False
    say('installing Roblox Studio %s from Roblox\'s servers' % version)
    packages = parse_manifest(fetch(SETUP + version + '-rbxPkgManifest.txt').decode())
    dirs = package_dirs(installer)
    work = os.path.join(versions, '.partial-' + version)   # not version-*: never taken for Studio
    downloads = os.path.join(roblox, 'Downloads', version)
    shutil.rmtree(work, ignore_errors=True)
    os.makedirs(work)
    os.makedirs(downloads, exist_ok=True)
    total = sum(p['zip_size'] for p in packages)
    # Unpacked Studio (about 1.1 GB) plus the four archives being downloaded at once. A full phone
    # gets told so before the download instead of failing in the middle of an unpack.
    need = sum(p['size'] for p in packages) + 4 * max((p['zip_size'] for p in packages), default=0)
    free = shutil.disk_usage(work).free
    if free < need:
        raise RuntimeError('not enough storage for Roblox Studio: it needs about %d MB and the phone '
                           'has %d MB free. Free up space, then run setup again' % (need >> 20, free >> 20))
    done, told, lock = [0], [0], threading.Lock()

    def arrived(count):
        # Every few MB, not once per package: the bar stood still for minutes on the largest ones.
        with lock:
            done[0] += count
            if done[0] - told[0] >= PROGRESS_STEP or count > 0 and done[0] == total:
                told[0] = done[0]
                say('  %d / %d MB' % (done[0] >> 20, total >> 20))

    def one(package):
        name = package['name']
        if name not in dirs:
            say('skipping unknown package ' + name)
            return
        path = os.path.join(downloads, name)
        download(SETUP + version + '-' + name, path, package['md5'], arrived=arrived)
        unpack(path, os.path.join(work, dirs[name]))
        os.remove(path)

    with concurrent.futures.ThreadPoolExecutor(max_workers=4) as pool:
        for future in [pool.submit(one, p) for p in packages]:
            future.result()
    with open(os.path.join(work, 'AppSettings.xml'), 'w', newline='') as f:
        f.write(APP_SETTINGS)
    if not os.path.isfile(os.path.join(work, 'RobloxStudioBeta.exe')):
        raise RuntimeError('RobloxStudioBeta.exe missing after unpacking')
    if pending:
        open(os.path.join(work, PENDING), 'w').close()
    shutil.rmtree(final, ignore_errors=True)
    os.rename(work, final)
    shutil.rmtree(downloads, ignore_errors=True)
    if pending:
        say('Roblox Studio %s downloaded' % version)
        return True
    # Older versions are 1-2 GB each on a phone: keep only the new one.
    for name in os.listdir(versions):
        if name != version and (name.startswith('version-') or name.startswith('.partial-')):
            shutil.rmtree(os.path.join(versions, name), ignore_errors=True)
    say('Roblox Studio %s installed' % version)
    return True


def main(argv):
    update = '--update' in argv
    args = [a for a in argv if not a.startswith('--')]
    if len(args) != 1:
        print(__doc__, file=sys.stderr)
        return 2
    roblox = args[0]
    installer = '/opt/downloads/RobloxStudioInstaller.exe'
    try:
        version = current_version(timeout=10 if update else 60)
    except (OSError, ValueError, KeyError) as error:
        if update:
            say('could not check for a Studio update (%s); starting the installed version' % error)
            return 0
        raise
    if not os.path.isfile(installer):
        try:
            os.makedirs(os.path.dirname(installer), exist_ok=True)
            data = fetch(INSTALLER_URL)
            with open(installer + '.part', 'wb') as f:
                f.write(data)
            os.replace(installer + '.part', installer)
        except OSError:
            pass   # the built-in package map is used
    try:
        install(roblox, version, installer)
    except (OSError, ValueError, RuntimeError) as error:
        if not update:
            raise
        say('Studio update failed (%s); starting the installed version' % error)
    return 0


if __name__ == '__main__':
    sys.exit(main(sys.argv[1:]))

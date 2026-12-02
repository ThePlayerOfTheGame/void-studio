#!/usr/bin/env python3
"""Roblox Studio updates, on the user's say-so, and only to builds Void Studio can wire multi-touch into.

Studio used to update itself in the background on every launch (studioinstall.py --update) and the next start
ran the new build, whatever it was. Studio 0.748 changed the routines studiomultitouch.dll drives, and Play fell
back to single touch with nothing said. Now the home screen asks:

  studioupdate.py check ROBLOX_DIR APP_VERSION    one line of JSON: what is installed, what Roblox has, whether
                                                  an update is offered or a build failed
  studioupdate.py update ROBLOX_DIR APP_VERSION   download Roblox's current build beside the installed one
                                                  (marked pending: never started), then "build" it: find the
                                                  touch routines in it as the DLL would (studiomultitouch-check.exe).
                                                  Found: it becomes the one Studio starts (the old one is removed
                                                  on the next start, never under a running Studio). Not found:
                                                  it is deleted and the failure is remembered for this app version.

Progress lines start with "[studio-droid]"; the last line of both commands is "RESULT " and the JSON.
"""
import json
import os
import shlex
import shutil
import subprocess
import sys

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import pluginpatch  # noqa: E402
import studioinstall  # noqa: E402

FAILED = '.studio-droid-failed.json'    # in Versions/: the last build that failed, and for which app version
NAME = '.studio-droid-version'          # in a version folder: Roblox's version number ("0.748.0.7481526")
CHECKER = os.path.join(os.path.dirname(os.path.abspath(__file__)), 'studiomultitouch-check.exe')


def say(message):
    print('[studio-droid] ' + message, flush=True)


def result(data):
    print('RESULT ' + json.dumps(data), flush=True)


def installed(versions):
    """The version Studio starts (as env.sh's studio_dir: the newest complete one that isn't pending)."""
    found = []
    for name in os.listdir(versions) if os.path.isdir(versions) else []:
        path = os.path.join(versions, name)
        if name.startswith('version-') and os.path.isfile(os.path.join(path, 'RobloxStudioBeta.exe')) \
                and not os.path.exists(os.path.join(path, studioinstall.PENDING)):
            found.append((os.path.getmtime(path), name))
    return max(found)[1] if found else None


def file_version(exe):
    """The exe's FileVersion resource ("0.748.0.7481526"), or ''."""
    key = 'FileVersion'.encode('utf-16-le') + b'\0\0'
    try:
        with open(exe, 'rb') as f:
            f.seek(max(0, os.path.getsize(exe) - (32 << 20)))   # the resources are near the end
            data = f.read()
    except OSError:
        return ''
    at = data.rfind(key)
    if at < 0:
        return ''
    at += len(key)
    while at < len(data) and data[at] == 0:   # padding to a 32-bit boundary
        at += 1
    at -= at % 2
    end = data.find(b'\0\0', at)
    while end > 0 and (end - at) % 2:
        end = data.find(b'\0\0', end + 1)
    try:
        return data[at:end].decode('utf-16-le').replace(', ', '.').strip()
    except UnicodeDecodeError:
        return ''


def version_name(versions, name):
    path = os.path.join(versions, name)
    try:
        with open(os.path.join(path, NAME)) as f:
            return f.read().strip()
    except OSError:
        return file_version(os.path.join(path, 'RobloxStudioBeta.exe'))


def latest():
    data = json.loads(studioinstall.fetch(studioinstall.VERSION_URL, 15))
    return data['clientVersionUpload'], data.get('version', '')


def failed_record(versions):
    try:
        with open(os.path.join(versions, FAILED)) as f:
            return json.load(f)
    except (OSError, ValueError):
        return None


def windows_path(path):
    return 'Z:' + os.path.abspath(path).replace('/', '\\')


def touch_check(exe):
    """Run studiomultitouch-check.exe on EXE under Wine: (ok, details dict)."""
    wine = shlex.split(os.environ.get('WINE') or '/opt/soda/bin/wine')
    env = dict(os.environ, WINEDEBUG='-all')
    try:
        out = subprocess.run(wine + [windows_path(CHECKER), windows_path(exe)], capture_output=True, text=True,
                             errors='replace', timeout=600, env=env).stdout
    except (OSError, subprocess.TimeoutExpired) as error:
        return False, {'touch': 'unchecked', 'error': str(error)}
    for line in reversed(out.splitlines()):
        line = line.strip()
        if line.startswith('{'):
            try:
                details = json.loads(line)
            except ValueError:
                continue
            return details.get('touch') == 'ok', details
    return False, {'touch': 'unchecked', 'error': 'the checker gave no answer'}


def check(roblox, app_version):
    versions = os.path.join(roblox, 'Versions')
    have = installed(versions)
    data = {'installed': have, 'installedName': version_name(versions, have) if have else ''}
    try:
        data['latest'], data['latestName'] = latest()
    except (OSError, ValueError, KeyError) as error:
        data.update(state='offline', error=str(error))
        return data
    failed = failed_record(versions)
    if data['latest'] == have:
        data['state'] = 'current'
    elif failed and failed.get('version') == data['latest'] and failed.get('app') == app_version:
        # This build was tried with this app and couldn't be wired: an app update has to come first.
        data.update(state='failed', reason=failed.get('reason', ''))
    else:
        data['state'] = 'available'
    return data


def update(roblox, app_version):
    versions = os.path.join(roblox, 'Versions')
    have = installed(versions)
    try:
        version, name = latest()
    except (OSError, ValueError, KeyError) as error:
        return {'state': 'error', 'error': 'Roblox could not be reached (%s)' % error}
    if version == have:
        return {'state': 'current', 'installed': have, 'installedName': version_name(versions, have)}
    installer = '/opt/downloads/RobloxStudioInstaller.exe'
    try:
        studioinstall.install(roblox, version, installer, pending=True)
    except (OSError, ValueError, RuntimeError) as error:
        shutil.rmtree(os.path.join(versions, '.partial-' + version), ignore_errors=True)
        return {'state': 'error', 'error': str(error)}
    path = os.path.join(versions, version)
    with open(os.path.join(path, NAME), 'w') as f:
        f.write(name)
    say('building: wiring multi-touch into Roblox Studio %s' % (name or version))
    ok, details = touch_check(os.path.join(path, 'RobloxStudioBeta.exe'))
    if not ok:
        reason = details.get('error') or 'multi-touch could not be wired'
        say('build failed: %s' % reason)
        shutil.rmtree(path, ignore_errors=True)
        # Only a verified incompatibility ('unsupported') is persisted as failed for this app version.
        # Transient checker failures (Wine timeout, OOM, unreadable file) return a retryable error instead.
        if details.get('touch') != 'unsupported':
            return {'state': 'error', 'latest': version, 'latestName': name, 'installed': have,
                    'installedName': version_name(versions, have) if have else '', 'error': reason}
        with open(os.path.join(versions, FAILED + '.part'), 'w') as f:
            json.dump({'version': version, 'name': name, 'app': app_version, 'reason': reason}, f)
        os.replace(os.path.join(versions, FAILED + '.part'), os.path.join(versions, FAILED))
        return {'state': 'failed', 'latest': version, 'latestName': name, 'installed': have,
                'installedName': version_name(versions, have) if have else '', 'reason': reason}
    say('build ok: multi-touch wires into %s (%s)' % (name or version, details.get('layout', '')))
    # Void's modified Explorer plugin has no Roblox signature: rewrite the built-in loader's check now,
    # before this build is the one Studio starts. Never fatal: if the loader's shape is not recognised the
    # build still runs, with the stock Explorer plugin (pluginpatch.py says so in its line).
    try:
        for line in pluginpatch.install(path):
            say(line)
    except (OSError, ValueError, pluginpatch.Unreadable) as error:
        say('warning: the built-in plugin signature check was not patched (%s)' % error)
    # The one Studio starts from now on (newest, no longer pending). The old one is removed by studio.sh before
    # the next start (prune_versions), not now: a running Studio may still be using it.
    os.remove(os.path.join(path, studioinstall.PENDING))
    os.utime(path)
    try:
        os.remove(os.path.join(versions, FAILED))
    except OSError:
        pass
    return {'state': 'updated', 'installed': version, 'installedName': name, 'previous': have}


def main(argv):
    if len(argv) != 3 or argv[0] not in ('check', 'update'):
        print(__doc__, file=sys.stderr)
        return 2
    command, roblox, app_version = argv
    result((check if command == 'check' else update)(roblox, app_version))
    return 0


if __name__ == '__main__':
    sys.exit(main(sys.argv[1:]))

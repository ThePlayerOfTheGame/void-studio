"""Enable Studio's local MCP integration without replacing other Assistant preferences, and keep
the editor's 3D quality at a level a phone can draw smoothly."""
import json
import os
from pathlib import Path
import re
import sys

# Studio draws its edit view at EditQualityLevel 21 (the highest). On an Adreno 630 that held Studio
# to ~28 frames/s; level 10 looks almost the same and ran at ~52 (level 5 and below lose the
# baseplate's shading for little extra: ~56). Higher values are lowered to this, lower ones kept.
# SD_EDIT_QUALITY overrides it (0 leaves Studio's setting alone).
EDIT_QUALITY = 10
# Studio 0.744 writes its settings to GlobalBasicSettings_13_Studio.xml. Older builds used
# GlobalSettings_13.xml; keep both so an update does not silently turn the cap into a no-op.
EDIT_QUALITY_FILES = (
    'GlobalBasicSettings_13_Studio.xml',
    'GlobalSettings_13.xml',
    'GlobalBasicSettings_13.xml',
)


# A play test draws at the game's graphics quality (UserGameSettings.SavedQualityLevel, 1-10, 0 Automatic: the
# phone's GPU and RAM picked by Studio, often high) and RenderSettings.QualityLevel (1-21). Capped on phones under
# 6 GB (SD_LOW_MEMORY=2), where a play test runs a second DataModel beside the editor's; elsewhere left alone.
# SD_PLAY_QUALITY sets the cap (1-10; 0 leaves both alone).
PLAY_QUALITY_LOW_MEMORY = 3

TEXT_SIZE_SAVED = '.studio-droid-text-size'
TEXT_SIZE_TOKEN = '<token name="PreferredTextSize">%s</token>'


def record_text_size(root, change):
    """Keep the original and temporary PreferredTextSize tokens outside Studio's plugin cache."""
    saved = Path(root) / TEXT_SIZE_SAVED
    if change == 'restored':
        # Studio writes the XML asynchronously, about a second after the UI changes.
        # Keep the backup through that window, even if the plugin stops retrying.
        if saved.exists():
            before = saved.read_text().split(' ')[0]
            if TEXT_SIZE_TOKEN % before not in (Path(root) / 'GlobalSettings_13.xml').read_text():
                return False
            saved.unlink(missing_ok=True)
        return True
    if not re.fullmatch(r'[1-4] [2-4]', change):
        raise ValueError('invalid text size')
    # A prompt can replace Assistant Settings while its previous size is
    # still on disk. Keep every temporary token for this one override cycle.
    if saved.exists():
        previous = saved.read_text()
        if re.fullmatch(r'[1-4](?: [2-4]){1,3}', previous) and previous[0] == change[0]:
            change = previous if change[-1] in previous.split()[1:] else previous + ' ' + change[-1]
    part = saved.with_suffix('.part')
    part.write_text(change)
    os.replace(part, saved)
    return True


def recover_text_size(root):
    """Studio may have persisted a dialog's text size before Android stopped the app."""
    saved = Path(root) / TEXT_SIZE_SAVED
    path = Path(root) / 'GlobalSettings_13.xml'
    if not saved.exists():
        return
    try:
        change = saved.read_text()
        valid = re.fullmatch(r'[1-4](?: [2-4]){1,3}', change)
        if valid and path.exists():
            before, *targets = change.split()
            text = path.read_text(encoding='utf-8')
            # Leave independently changed preferences alone.
            for target in targets:
                if target != before and TEXT_SIZE_TOKEN % target in text:
                    part = path.with_suffix('.xml.part')
                    part.write_text(text.replace(TEXT_SIZE_TOKEN % target, TEXT_SIZE_TOKEN % before, 1), encoding='utf-8')
                    os.replace(part, path)
                    break
        saved.unlink(missing_ok=True)
    except OSError as error:
        print('[studio-droid] cannot recover text size: %s' % error, file=sys.stderr)


def cap_edit_quality(root, level=EDIT_QUALITY):
    """Lowers EditQualityLevel (a RenderSettings property: settings().Rendering) to LEVEL in Studio's settings
    files. 0 is Automatic, which Studio draws at the highest level (21): it counts as above any cap."""
    return cap_token(root, 'EditQualityLevel', level, 'RenderSettings', 'editor quality')


def play_quality(env=None):
    """The play test's quality cap (SavedQualityLevel's 1-10 scale) for this phone: 0 for none."""
    env = os.environ if env is None else env
    try:
        level = int(env.get('SD_PLAY_QUALITY', ''))
    except ValueError:
        level = PLAY_QUALITY_LOW_MEMORY if env.get('SD_LOW_MEMORY') == '2' else 0
    return max(0, min(10, level))


def cap_play_quality(root, level):
    """Lowers the play test's graphics quality: UserGameSettings.SavedQualityLevel to LEVEL (1-10) and
    RenderSettings.QualityLevel to 2 * LEVEL (its 1-21 scale). Automatic (0) counts as above any cap."""
    if level <= 0:
        return []
    patched = cap_token(root, 'SavedQualityLevel', level, 'UserGameSettings', 'play quality')
    patched += cap_token(root, 'QualityLevel', min(21, 2 * level), 'RenderSettings', 'play render quality')
    return patched


def cap_token(root, token_name, level, item_class, label):
    """Lowers the settings token TOKEN_NAME to LEVEL in Studio's settings files, inserting it into ITEM_CLASS's
    properties where Studio left it out (at its default, Automatic: above any cap). 0 is no cap."""
    if level <= 0:
        return []
    patched = []
    pattern = re.compile(r'(<token name="%s">)(\d+)(</token>)' % re.escape(token_name))
    for name in EDIT_QUALITY_FILES:
        path = Path(root) / name
        try:
            text = path.read_text(encoding='utf-8')
        except OSError:
            continue
        match = pattern.search(text)
        if match:
            current = int(match.group(2))
            if 0 < current <= level:
                continue
            updated = pattern.sub(lambda m: m.group(1) + str(level) + m.group(3), text, count=1)
            old = 'Automatic' if current == 0 else match.group(2)
        else:
            # Studio omits a token while it sits at its default (Automatic). Insert it into its item (RenderSettings
            # for EditQualityLevel), before that item's </Properties> (the reader takes any order). A file without
            # that item (UserGameSettings only) is not where Studio would look for it.
            item = re.search(r'<Item class="%s"[^>]*>' % re.escape(item_class), text)
            closing = item and re.compile(r'(?m)^([ \t]*)</Properties>').search(text, item.end())
            if not closing:
                continue
            token = '%s\t<token name="%s">%d</token>\n' % (closing.group(1), token_name, level)
            updated = text[:closing.start()] + token + text[closing.start():]
            old = 'default'
        part = path.with_suffix(path.suffix + '.part')
        try:
            part.write_text(updated, encoding='utf-8')
            os.replace(part, path)
        except OSError as error:
            part.unlink(missing_ok=True)
            print('[studio-droid] cannot cap %s in %s: %s' % (label, name, error), file=sys.stderr)
            continue
        patched.append(str(path))
        print('[studio-droid] %s %s -> %d (%s)' % (label, old, level, name))
    return patched


def enable_mcp(root):
    root = Path(root)
    settings = root / 'AssistantSettings'
    users = {'0'}
    if root.is_dir():
        users.update(p.name for p in root.iterdir() if p.is_dir() and p.name.isdigit())
    if settings.is_dir():
        users.update(p.stem for p in settings.glob('*.json') if p.stem.isdigit())
    changed = []
    for user in sorted(users):
        path = settings / (user + '.json')
        try:
            data = json.loads(path.read_text()) if path.exists() else {}
            if not isinstance(data, dict) or not isinstance(data.get('mcp-server', {}), dict):
                raise ValueError('unexpected settings structure')
        except (OSError, ValueError) as error:
            # Do not lose a user's settings just because this file is damaged/unreadable.
            print('[studio-droid] cannot enable MCP in %s: %s' % (path, error), file=sys.stderr)
            continue
        if data.get('mcp-server', {}).get('enabled') is True:
            continue
        data.setdefault('mcp-server', {})['enabled'] = True
        settings.mkdir(parents=True, exist_ok=True)
        part = path.with_suffix('.json.part')
        part.write_text(json.dumps(data, indent=2) + '\n')
        os.replace(part, path)
        changed.append(user)
        print('[studio-droid] Studio MCP enabled for user ' + user)
    return changed


# The transform tools' snap grid and ruler (Studio settings "DraggerShowHoverRuler" and "DraggerShowTargetSnap")
# are thin WireframeHandleAdornment lines laid on the surface under the drag. Studio draws them without
# anti-aliasing, so at a phone's resolution and grazing camera angles they break into stair-stepped white
# dashes across the place while a handle is held. The mobile view turns both off; the user's own values are
# kept beside the settings and put back for the desktop view.
DRAGGER_GRIDS = ('DraggerShowHoverRuler', 'DraggerShowTargetSnap')
DRAGGER_GRIDS_SAVED = '.studio-droid-dragger-grids.json'


def set_dragger_grids(root, mobile):
    """Turns the dragger grids off for the mobile view (remembering the user's values) or restores them."""
    return set_view_bools(root, mobile, {name: 'false' for name in DRAGGER_GRIDS}, DRAGGER_GRIDS_SAVED, 'dragger grids')


# Studio setting "Reload plugins on file changed" (Studio > Directories), off by default: a plugin the app's Plugins
# Folder sheet added (PluginsFolder.java) loaded only at Studio's next start. On in the mobile view, Studio loads (and
# unloads) it within seconds; the user's own value is kept and put back for the desktop view.
PLUGIN_RELOAD = 'ReloadLocalPluginsOnChange'
PLUGIN_RELOAD_SAVED = '.studio-droid-plugin-reload.json'


def set_plugin_reload(root, mobile):
    return set_view_bools(root, mobile, {PLUGIN_RELOAD: 'true'}, PLUGIN_RELOAD_SAVED, 'plugin reload')


def set_view_bools(root, mobile, wanted, saved_name, label):
    """Sets the bool settings WANTED ({name: 'true'|'false'}) for the mobile view, remembering the user's values
    (in SAVED_NAME beside the settings), or puts the user's values back for the desktop view."""
    root = Path(root)
    path = root / 'GlobalSettings_13.xml'
    saved = root / saved_name
    try:
        text = path.read_text(encoding='utf-8')
    except OSError:
        return {}
    try:
        kept = json.loads(saved.read_text()) if saved.exists() else {}
    except (OSError, ValueError):
        kept = {}
    if not isinstance(kept, dict):
        kept = {}
    changed = {}
    for name, mobile_value in wanted.items():
        pattern = re.compile(r'(<bool name="%s">)(true|false)(</bool>)' % name)
        match = pattern.search(text)
        if not match:
            continue
        current = match.group(2)
        if mobile:
            kept.setdefault(name, current)
            want = mobile_value
        else:
            want = kept.pop(name, current)
            if want not in ('true', 'false'):
                want = current
        if want != current:
            text = pattern.sub(lambda m: m.group(1) + want + m.group(3), text, count=1)
            changed[name] = want
    try:
        if changed:
            part = path.with_suffix(path.suffix + '.part')
            part.write_text(text, encoding='utf-8')
            os.replace(part, path)
        if kept:
            saved.write_text(json.dumps(kept))
        else:
            saved.unlink(missing_ok=True)
    except OSError as error:
        print('[studio-droid] cannot set %s: %s' % (label, error), file=sys.stderr)
        return {}
    if changed:
        print('[studio-droid] %s %s' % (label, ', '.join('%s=%s' % c for c in sorted(changed.items()))))
    return changed


# The script editor's font (Studio setting "Font", Script Editor: "Fira Mono,15,..."). The app shows the editor about
# three times larger than Studio draws it, so the desktop's 15 read too large on a phone (2026-11-27: "scale down the
# script text size"). The mobile view keeps a size of its own (smaller by default); each view's last size, a pinch's
# included (Studio saves it), is kept for it, so the desktop's is put back for the desktop view.
# 8 (2026-11-27, "match the ui text size around it"): the app shows the editor ~3x larger than Studio draws it; on
# a 1080-px phone the tab strip's digits are 21 px tall, the editor's 37 at 12, 25 at 8. 7 (and 7.5) came out blocky
# (Fira Mono is drawn without smoothing under ~10 px) and no closer: 8 is the smallest that reads cleanly.
SCRIPT_FONT_MOBILE = 8
SCRIPT_FONT_TABLET = 10
SCRIPT_FONT_SAVED = '.studio-droid-script-font.json'


def set_script_font(root, mobile, default_mobile=SCRIPT_FONT_MOBILE):
    """The script editor's font size for the view starting now (mobile or desktop); returns the size set, or None."""
    root = Path(root)
    path = root / 'GlobalSettings_13.xml'
    saved = root / SCRIPT_FONT_SAVED
    try:
        text = path.read_text(encoding='utf-8')
    except OSError:
        return None
    pattern = re.compile(r'(<QFont name="Font">)([^,<]*),(\d+(?:\.\d+)?)(,[^<]*</QFont>)')
    match = pattern.search(text)
    if not match:
        return None
    try:
        kept = json.loads(saved.read_text()) if saved.exists() else {}
    except (OSError, ValueError):
        kept = {}
    if not isinstance(kept, dict):
        kept = {}
    current = round(float(match.group(3)))
    last = kept.get('view')
    if last in ('mobile', 'desktop'):
        kept[last] = current   # what that view ended with (a pinch in the mobile one)
    elif mobile:
        kept.setdefault('desktop', current)   # (the first mobile start: the desktop's own size, for its return)
    if kept.get('mobile_default') != default_mobile:
        kept.pop('mobile', None)   # (a new default: the size kept was the old one's, or a pinch from it)
        kept['mobile_default'] = default_mobile
    view = 'mobile' if mobile else 'desktop'
    want = kept.get(view)
    if not isinstance(want, int) or not 6 <= want <= 40:
        want = default_mobile if mobile else current
    kept['view'] = view
    try:
        if str(want) != match.group(3):   # (as written: a fractional size is put right too)
            text = pattern.sub(lambda m: '%s%s,%d%s' % (m.group(1), m.group(2), want, m.group(4)), text, count=1)
            part = path.with_suffix(path.suffix + '.part')
            part.write_text(text, encoding='utf-8')
            os.replace(part, path)
            print('[studio-droid] script editor font %d -> %d (%s view)' % (current, want, view))
        saved.write_text(json.dumps(kept))
    except OSError as error:
        print('[studio-droid] cannot set the script font: %s' % error, file=sys.stderr)
        return None
    return want


# The View Cube (the orientation cube over the 3D view): Studio's plugin shows it until it was put away once, which it
# saves among the built-in plugins' settings. Off here until the user turns it on (the ribbon's View Cube button).
# 0.751 has a second name for it, and takes this file over into a store of its own (rbx-storage/p36) on its first
# start: both have to be here before that. Afterwards only Studio changes it.
VIEW_CUBE = ('ViewSelector_Active', 'ViewSelector_Active_WithControls')


def view_cube_off(root):
    """Saves the cube as put away for every account with nothing saved about it. Returns the accounts changed."""
    changed = []
    root = Path(root)
    users = sorted(p for p in root.iterdir() if p.is_dir() and p.name.isdigit()) if root.is_dir() else []
    for user in users:
        path = user / 'InstalledPlugins' / '0' / 'settings.json'
        try:
            text = path.read_text(encoding='utf-8') if path.exists() else '{}'
            if all('"%s"' % name in text for name in VIEW_CUBE):
                continue
            data = json.loads(text)
            if not isinstance(data, dict):
                raise ValueError('unexpected settings structure')
            # (Put in front, the rest left as Studio wrote it.)
            rest = text.lstrip()[1:]
            shown = 'true' if data.get(VIEW_CUBE[0]) is True else 'false'
            added = ', '.join('"%s":%s' % (name, shown) for name in VIEW_CUBE if name not in data)
            path.parent.mkdir(parents=True, exist_ok=True)
            part = path.with_suffix('.json.part')
            part.write_text('{ %s%s%s' % (added, ',' if data else '', rest), encoding='utf-8')
            os.replace(part, path)
        except (OSError, ValueError) as error:
            print('[studio-droid] cannot turn the View Cube off in %s: %s' % (path, error), file=sys.stderr)
            continue
        changed.append(user.name)
    return changed


if __name__ == '__main__':
    recover_text_size(sys.argv[1])
    enable_mcp(sys.argv[1])
    view_cube_off(sys.argv[1])
    try:
        mobile = open('/tmp/studio-droid-mode').read().startswith('mobile ')
    except OSError:
        mobile = False
    set_dragger_grids(sys.argv[1], mobile)
    set_plugin_reload(sys.argv[1], mobile)
    tablet = os.environ.get('SD_TABLET') == '1'
    set_script_font(sys.argv[1], mobile, SCRIPT_FONT_TABLET if tablet else SCRIPT_FONT_MOBILE)
    try:
        quality = int(os.environ.get('SD_EDIT_QUALITY', EDIT_QUALITY))
    except ValueError:
        quality = EDIT_QUALITY
    cap_edit_quality(sys.argv[1], quality)
    cap_play_quality(sys.argv[1], play_quality())

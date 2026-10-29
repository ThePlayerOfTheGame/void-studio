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


def cap_edit_quality(root, level=EDIT_QUALITY):
    if level <= 0:
        return []
    patched = []
    for name in EDIT_QUALITY_FILES:
        path = Path(root) / name
        try:
            text = path.read_text(encoding='utf-8')
        except OSError:
            continue
        if '<Item class="UserGameSettings"' not in text:
            continue
        pattern = re.compile(r'(<token name="EditQualityLevel">)(\d+)(</token>)')
        match = pattern.search(text)
        if match:
            if int(match.group(2)) <= level:
                continue
            updated = pattern.sub(lambda m: m.group(1) + str(level) + m.group(3), text, count=1)
            old = match.group(2)
        else:
            # Studio omits a token while it sits at its default. Insert it before the item's
            # </Properties>; the XML reader accepts properties in any order.
            closing = re.search(r'(?m)^([ \t]*)</Properties>', text)
            if not closing:
                continue
            token = '%s\t<token name="EditQualityLevel">%d</token>\n' % (closing.group(1), level)
            updated = text[:closing.start()] + token + text[closing.start():]
            old = 'default'
        part = path.with_suffix(path.suffix + '.part')
        part.write_text(updated, encoding='utf-8')
        os.replace(part, path)
        patched.append(str(path))
        print('[studio-droid] editor quality %s -> %d (%s)' % (old, level, name))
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


if __name__ == '__main__':
    enable_mcp(sys.argv[1])
    try:
        quality = int(os.environ.get('SD_EDIT_QUALITY', EDIT_QUALITY))
    except ValueError:
        quality = EDIT_QUALITY
    cap_edit_quality(sys.argv[1], quality)

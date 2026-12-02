"""Icons for the app's Plugins bar, read from the plugins themselves.

Studio draws its ribbon itself, so the plugins' toolbar buttons have no Qt icon that studiomenu.dll could
save (the Plugins menu's actions carry only the names). Each plugin names its icon in its own code,
toolbar:CreateButton(id, tooltip, icon[, text]), so its file is read here: the scripts' sources out of the
.rbxm/.rbxmx (or a .lua), every CreateToolbar/CreateButton call, and the icon argument as a literal, an
asset number, or a name the plugin sets to one ("icon = ..."; the one next to the button's name when there
are several). The images come from Roblox's public thumbnails API (no sign-in), once each, kept in
~/.cache/studio-droid-icons.

Written to /tmp/studio-droid-icons/plugins.json (the app's tmp directory), for the app to use when Studio
gives a button no icon: {"buttons": [{"toolbar": name|null, "names": [..], "index": i, "icon": KEY}]}, KEY.png
beside it. "names" are the button's possible captions (text, id, then tooltip, as Studio falls back), "index"
its place among its toolbar's buttons in the code.
"""
import ctypes
import gc
import json
import os
import re
import shutil
import struct
import time
import urllib.request

ICON_DIR = '/tmp/studio-droid-icons'
CACHE = os.path.expanduser('~/.cache/studio-droid-icons')
THUMBS = 'https://thumbnails.roblox.com/v1/assets?assetIds={}&returnPolicy=PlaceHolder&size=150x150&format=Png'


# --- Reading a plugin's scripts ---

def lz4_block(src):
    out = bytearray()
    i = 0
    while i < len(src):
        token = src[i]
        i += 1
        n = token >> 4
        if n == 15:
            while True:
                b = src[i]
                i += 1
                n += b
                if b != 255:
                    break
        out += src[i:i + n]
        i += n
        if i >= len(src):
            break
        offset = src[i] | src[i + 1] << 8
        i += 2
        m = token & 15
        if m == 15:
            while True:
                b = src[i]
                i += 1
                m += b
                if b != 255:
                    break
        m += 4
        if offset >= m:
            out += out[-offset:len(out) - offset + m]
        else:
            for _ in range(m):
                out.append(out[-offset])
    return bytes(out)


def rbxm_chunks(data):
    i = 32
    while i + 16 <= len(data):
        name = data[i:i + 4]
        packed, size = struct.unpack('<II', data[i + 4:i + 12])
        body = data[i + 16:i + 16 + (packed or size)]
        i += 16 + (packed or size)
        if packed:
            if body[:4] == b'\x28\xb5\x2f\xfd':
                from compression import zstd
                body = zstd.decompress(body)
            else:
                body = lz4_block(body)
        yield name, body
        if name == b'END\0':
            break


def sources(path):
    """The Source of every script in a plugin file."""
    with open(path, 'rb') as f:
        data = f.read()
    if data.startswith(b'<roblox!'):
        for name, body in rbxm_chunks(data):
            if name != b'PROP':
                continue
            (length,) = struct.unpack('<I', body[4:8])
            if body[8:8 + length] != b'Source' or body[8 + length] != 1:
                continue
            p = 9 + length
            while p + 4 <= len(body):
                (n,) = struct.unpack('<I', body[p:p + 4])
                p += 4
                yield body[p:p + n].decode('utf-8', 'replace')
                p += n
    elif data.lstrip().startswith(b'<roblox'):
        import html
        text = data.decode('utf-8', 'replace')
        for m in re.finditer(r'<ProtectedString name="Source">(.*?)</ProtectedString>', text, re.S):
            s = m.group(1)
            yield s[9:-3] if s.startswith('<![CDATA[') else html.unescape(s)
    else:
        yield data.decode('utf-8', 'replace')


# --- The calls and their arguments ---

STRING = r'"(?:[^"\\\n]|\\.)*"|\'(?:[^\'\\\n]|\\.)*\'|\[(?P<eq>=*)\[.*?\](?P=eq)\]|`(?:[^`\\]|\\.)*`'


def call_args(src, start):
    """The top-level arguments of the call whose '(' is at START."""
    args, depth, i, begin = [], 0, start, start + 1
    while i < len(src):
        c = src[i]
        if c in '"\'`' or src.startswith('[[', i) or src.startswith('[=', i):
            m = re.compile(STRING, re.S).match(src, i)
            if m:
                i = m.end()
                continue
        if src.startswith('--', i):
            j = src.find('\n', i)
            i = len(src) if j < 0 else j
            continue
        if c in '([{':
            depth += 1
        elif c in ')]}':
            depth -= 1
            if depth == 0:
                args.append(src[begin:i].strip())
                return [a for a in args if a]
        elif c == ',' and depth == 1:
            args.append(src[begin:i].strip())
            begin = i + 1
        i += 1
    return None


def unquote(s):
    s = s.strip()
    m = re.fullmatch(r'\[(=*)\[(.*)\]\1\]', s, re.S)
    if m:
        return m.group(2)
    if len(s) >= 2 and s[0] == s[-1] and s[0] in '"\'`':
        if s[0] == '`' and '{' in s:
            return None
        return re.sub(r'\\(.)', lambda m: {'n': '\n', 't': '\t'}.get(m.group(1), m.group(1)), s[1:-1])
    return None


def assigned(name, texts):
    """The strings a plugin sets NAME (a variable, or a field anywhere) to, in order, with their positions:
    NAME = "..", the matching one of "local a, NAME = .., ..", and a theme table's (NAME = {Light = ..}, the
    light theme's: the app's bar is light)."""
    found = []
    single = re.compile(r'(?<![\w.])(?:local\s+)?(?:[\w.]+\.)?' + re.escape(name)
                        + r'\s*=(?!=)\s*(' + STRING + r')(?!\s*\.\.)', re.S)
    several = re.compile(r'(?<![\w.])local\s+((?:\w+\s*,\s*)+\w+)\s*=(?!=)\s*')
    table = re.compile(r'(?<![\w.])(?:[\w.]+\.)?' + re.escape(name) + r'\s*=\s*\{([^{}]*)\}', re.S)
    for t, text in enumerate(texts):
        hits, lists = [], [(m.start(), m.end()) for m in several.finditer(text)]
        for m in single.finditer(text):
            if not any(start <= m.start() < end for start, end in lists):   # "local a, NAME = .." is below
                hits.append((m.start(), unquote(m.group(1))))
        for m in several.finditer(text):
            names = [n.strip() for n in m.group(1).split(',')]
            if name not in names:
                continue
            values, at = [], m.end()
            while len(values) <= names.index(name):
                v = re.compile(r'\s*(' + STRING + r')\s*(,)?', re.S).match(text, at)
                if not v:
                    break
                values.append(unquote(v.group(1)))
                at = v.end()
                if not v.group(len(v.groups())):
                    break
            if len(values) > names.index(name):
                hits.append((m.start(), values[names.index(name)]))
        for m in table.finditer(text):
            entries = re.findall(r'(\w+)\s*=\s*(' + STRING + ')', m.group(1), re.S)
            if entries:
                light = [e for e in entries if e[0].lower() == 'light']
                hits.append((m.start(), unquote((light or entries)[0][1])))
        found += [(v, t, at) for at, v in sorted(hits) if v is not None]
    return found


def value(expr, texts, near=None):
    """EXPR's string value, if the plugin's code tells it; NEAR (a button's name) picks among several."""
    plain = unquote(expr)
    if plain is not None:
        return plain
    expr = re.sub(r'--[^\n]*', '', expr).strip()
    if not expr:
        return None
    plain = unquote(expr)
    if plain is not None:
        return plain
    if ' or ' in expr:
        for part in expr.split(' or '):
            v = value(part, texts, near)
            if v:
                return v
        return None
    if '..' in expr:
        parts = [value(p, texts, near) for p in expr.split('..')]
        return ''.join(parts) if all(p is not None for p in parts) else None
    m = re.fullmatch(r'[\w.:]+\(\s*(\d{4,})\s*\)', expr)   # WebAsset(576795685)
    if m:
        return 'rbxassetid://' + m.group(1)
    if re.fullmatch(r'\d{4,}', expr):
        return 'rbxassetid://' + expr
    m = re.fullmatch(r'[A-Za-z_][\w]*(?:\s*[.:]\s*[A-Za-z_]\w*|\s*\[[^\]]*\])*', expr)
    if not m:
        return None
    names = re.findall(r'[A-Za-z_]\w*', re.sub(r'\[[^\]]*\]', '', expr))
    found = assigned(names[-1], texts) if names else []
    values = list(dict.fromkeys(v for v, _, _ in found))
    if len(values) == 1:
        return values[0]
    if len(values) > 1 and near:
        # The one written next to the button's name (a table of buttons: {name = .., icon = ..}).
        best, distance = None, 400
        for v, t, at in found:
            for n in re.finditer(re.escape(json.dumps(near)[1:-1]), texts[t]):
                if abs(n.start() - at) < distance:
                    best, distance = v, abs(n.start() - at)
        return best
    return None


def choices(expr, texts):
    """Every string EXPR's name is set to, with the strings written near each (a table of buttons: the
    button's name is usually beside its icon)."""
    names = re.findall(r'[A-Za-z_]\w*', re.sub(r'\[[^\]]*\]', '', expr))
    if not names or not re.fullmatch(r'[\w.:\[\]\s]+', expr):
        return []
    out = []
    for v, t, at in assigned(names[-1], texts):
        text = texts[t]
        start = max(0, at - 300)
        hints = [(unquote(m.group(0)), abs(start + m.start() - at))
                 for m in re.finditer(STRING, text[start:at + 300], re.S)]
        out.append({'icon': v, 'hints': [(h, d) for h, d in hints if h and h != v and len(h) < 60]})
    return out


def plugin_buttons(path):
    texts = list(sources(path))
    buttons, counts = [], {}
    for t, text in enumerate(texts):
        toolbar = None
        for m in re.finditer(r'[:.]\s*(CreateToolbar|CreateButton)\s*\(', text):
            args = call_args(text, m.end() - 1)
            if not args:
                continue
            if m.group(1) == 'CreateToolbar':
                toolbar = value(args[0], texts)
                continue
            if toolbar is None:
                toolbar = only_toolbar(texts)
            names = [value(a, texts) for a in (args[3:4] + args[:1] + args[1:2])]
            names = [n for n in names if n]
            icon = value(args[2], texts, names[0] if names else None) if len(args) > 2 else None
            index = counts.get(toolbar, 0)
            counts[toolbar] = index + 1
            if icon:
                buttons.append({'toolbar': toolbar, 'names': names, 'index': index, 'icon': icon})
            elif len(args) > 2:
                options = choices(args[2], texts)
                if options:
                    buttons.append({'toolbar': toolbar, 'names': names, 'index': index, 'choices': options})
    return buttons


def only_toolbar(texts):
    calls = [m for t in texts for m in re.finditer(r'[:.]\s*CreateToolbar\s*\(', t)]
    if len(calls) != 1:
        return None
    for t in texts:
        for m in re.finditer(r'[:.]\s*CreateToolbar\s*\(', t):
            args = call_args(t, m.end() - 1)
            return value(args[0], texts) if args else None
    return None


# --- Files ---

def plugin_files(roblox):
    """Each installed plugin's newest version, and the local plugins."""
    files = []
    if os.environ.get('SD_CLOUD_PLUGINS', '1') != '0':
        for user in os.listdir(roblox) if os.path.isdir(roblox) else ():
            installed = os.path.join(roblox, user, 'InstalledPlugins')
            if not os.path.isdir(installed):
                continue
            for plugin in os.listdir(installed):
                versions = [v for v in os.listdir(os.path.join(installed, plugin)) if v.isdigit()] \
                    if os.path.isdir(os.path.join(installed, plugin)) else []
                for v in sorted(versions, key=int, reverse=True):
                    f = os.path.join(installed, plugin, v, 'Plugin.rbxm')
                    if os.path.isfile(f):
                        files.append(f)
                        break
    local = os.path.join(roblox, 'Plugins')
    for name in sorted(os.listdir(local)) if os.path.isdir(local) else ():
        if not name.lower().endswith(('.rbxm', '.rbxmx', '.lua', '.luau')):
            continue
        files.append(os.path.join(local, name))
    return files


def content_dir(roblox):
    versions = os.path.join(roblox, 'Versions')
    for v in sorted(os.listdir(versions)) if os.path.isdir(versions) else ():
        d = os.path.join(versions, v, 'content')
        if os.path.isdir(d):
            return d
    return None


def asset_id(icon):
    m = re.search(r'(?:rbxassetid://|[?&]id=)(\d+)', icon)
    return m.group(1) if m else (icon if icon.isdigit() else None)


def fetch(ids):
    """Downloads the thumbnails of IDS into CACHE, several at once; returns the ones Roblox has not rendered
    yet (it renders one on the first request) or that could not be had now."""
    from concurrent.futures import ThreadPoolExecutor
    os.makedirs(CACHE, exist_ok=True)
    ids, urls, pending = list(ids), {}, []
    for at in range(0, len(ids), 50):
        batch = ids[at:at + 50]
        try:
            with urllib.request.urlopen(THUMBS.format(','.join(batch)), timeout=15) as r:
                data = json.load(r).get('data', [])
        except (OSError, ValueError):
            return pending + ids[at:]
        for item in data:
            target = str(item.get('targetId'))
            if item.get('state') == 'Completed' and item.get('imageUrl'):
                urls[target] = item['imageUrl']
            elif item.get('state') == 'Pending':
                pending.append(target)

    def get(target):
        try:
            with urllib.request.urlopen(urls[target], timeout=15) as r:
                png = r.read()
        except OSError:
            return target
        part = os.path.join(CACHE, 'a%s.png.part' % target)
        with open(part, 'wb') as f:
            f.write(png)
        os.replace(part, os.path.join(CACHE, 'a%s.png' % target))
        return None

    with ThreadPoolExecutor(8) as pool:
        pending += [t for t in pool.map(get, list(urls)) if t]
    return pending


def all_icons(plugins):
    """Every asset any plugin's buttons may use (each choice too): fetched at start, before the app asks."""
    icons = set()
    for entries in plugins:
        for e in entries:
            icons.update([e['icon']] if 'icon' in e else [c['icon'] for c in e['choices']])
    return sorted({asset_id(i) for i in icons} - {None, '0'})


def prefetch(plugins):
    missing = [i for i in all_icons(plugins) if not os.path.isfile(os.path.join(CACHE, 'a%s.png' % i))]
    return fetch(missing) if missing else []


def clean(name):
    """A caption as the app shows it (PluginMenus.clean): lines joined, rules ("-----") left out."""
    parts = [t.strip() for t in (name or '').split('\n')]
    return ' '.join(t for t in parts if t and not re.fullmatch(r'[-_=\u2014\u2013.]{3,}', t))


def squash(text):
    return re.sub(r'[^a-z0-9]', '', text.lower())


def pick(entry, name):
    """ENTRY's icon for the button NAME: its own, or the choice written nearest to a string that names the
    button ("Circle Select" in "PowerSelectors:CircleSelectButton", or a word of it, "Sun" of "Drag Sun")."""
    if 'icon' in entry:
        return entry['icon']
    best, nearest = None, None
    words, whole = {squash(w) for w in name.split()}, squash(name)
    for c in entry['choices']:
        for hint, distance in c['hints']:
            h = squash(hint)
            if not h:
                continue
            rank = (0 if h == whole else 1 if whole and whole in h else 2 if len(h) >= 3 and h in words else 9,
                    distance)
            if rank[0] < 9 and (nearest is None or rank < nearest):
                best, nearest = c['icon'], rank
    return best


def match(menu, plugins):
    """{toolbar: {button: icon}} for the Plugins menu's toolbars (the app's names), from PLUGINS: each
    plugin's buttons as plugin_buttons reads them."""
    out = {}
    for item in menu:
        if not item.get('submenu'):
            continue
        toolbar = clean(item.get('name'))
        buttons = [clean(b.get('name')) for b in item.get('items') or []]
        # The plugin that made this toolbar: the toolbar's name, and its buttons' names.
        best, score = None, 0
        for entries in plugins:
            s = 3 * any(clean(e['toolbar']) == toolbar for e in entries if e['toolbar']) \
                + sum(1 for e in entries for n in e['names'] if clean(n) in buttons)
            if s > score:
                best, score = entries, s
        if not best:
            continue
        own = [e for e in best if not e['toolbar'] or clean(e['toolbar']) == toolbar]
        icons = {}
        for i, name in enumerate(buttons):
            entry = next((e for e in own if name in [clean(n) for n in e['names']]), None) \
                or next((e for e in best if name in [clean(n) for n in e['names']]), None)
            if not entry:
                unnamed = [e for e in own if not any(clean(n) in buttons for n in e['names'])]
                entry = next((e for e in unnamed if 'choices' in e), None) \
                    or next((e for e in unnamed if e['index'] == i), None)
            icon = pick(entry, name) if entry else None
            if icon:
                icons[name] = icon
        if icons:
            out[toolbar] = icons
    return out


def icon_key(icon, content):
    """The icon's file in CACHE or Studio's content, and its name for the app; (None, None) if not here."""
    a = asset_id(icon)
    if a:
        f = os.path.join(CACHE, 'a%s.png' % a)
        return (f, 'a' + a) if os.path.isfile(f) else (None, None)
    if icon.startswith('rbxasset://') and content:
        f = os.path.join(content, icon[len('rbxasset://'):])
        light = f.replace('/Dark/', '/Light/')   # the light theme's (the app's bar is light)
        if light != f and os.path.isfile(light):
            f = light
        if os.path.isfile(f):
            return f, 'f' + re.sub(r'\W', '_', f[len(content) + 1:])[-60:]
    return None, None


def write(menu, plugins, content):
    """Fetches the icons MENU's buttons need and writes plugins.json; returns the ones Roblox has yet to
    render (it renders a thumbnail on the first request)."""
    found = match(menu, plugins)
    wanted = {asset_id(i) for icons in found.values() for i in icons.values()} - {None, '0'}
    missing = [i for i in sorted(wanted) if not os.path.isfile(os.path.join(CACHE, 'a%s.png' % i))]
    pending = fetch(missing) if missing else []
    os.makedirs(ICON_DIR, exist_ok=True)
    out = {}
    for toolbar, icons in found.items():
        for name, icon in icons.items():
            source, key = icon_key(icon, content)
            if not key:
                continue
            target = os.path.join(ICON_DIR, key + '.png')
            if not os.path.isfile(target):
                shutil.copyfile(source, target)
            out.setdefault(toolbar, {})[name] = key
    with open(os.path.join(ICON_DIR, 'plugins.json.part'), 'w') as f:
        json.dump({'toolbars': out}, f)
    os.replace(os.path.join(ICON_DIR, 'plugins.json.part'), os.path.join(ICON_DIR, 'plugins.json'))
    return pending


MENU = '/tmp/studio-droid-pluginsmenu.json'


def _trim_heap():
    """Return freed .rbxm decompression buffers to the OS so fill.py stays lean on low-RAM phones."""
    gc.collect()
    try:
        ctypes.CDLL('libc.so.6').malloc_trim(0)
    except (OSError, AttributeError):
        pass


def watch(roblox):
    """Keeps plugins.json current for the app. Every plugin's icons are fetched at start and when the plugins
    change, so they are here before the Plugins bar opens; the icons are matched to the menu whenever the app
    has read it (it writes MENU). Thumbnails Roblox was still rendering are asked for again a few times."""
    read, files, menu_seen, checked, retries, next_retry = {}, None, None, 0, 0, 0
    while True:
        now = time.monotonic()
        changed = False
        if now - checked > 20 or files is None:
            checked = now
            found = {}
            for f in plugin_files(roblox):
                try:
                    found[f] = os.path.getmtime(f)
                except OSError:
                    pass
            if found != files:
                files, changed = found, True
                for f, at in files.items():
                    if read.get(f, (None,))[0] != at:
                        try:
                            read[f] = (at, plugin_buttons(f))
                        except (OSError, ValueError, IndexError, struct.error, ImportError):
                            read[f] = (at, [])
                _trim_heap()
        plugins = [read[f][1] for f in files if read.get(f, (0, []))[1]]
        if changed or (retries and now >= next_retry):
            try:
                pending = prefetch(plugins)
            except OSError:
                pending = [1]
            retries = retries + 1 if pending and retries < 6 else 0
            next_retry = now + 15
            changed = True
        try:
            menu_at = os.path.getmtime(MENU)
        except OSError:
            menu_at = None
        if menu_at and (changed or menu_at != menu_seen):
            menu_seen = menu_at
            try:
                with open(MENU) as f:
                    menu = json.load(f).get('items', [])
                write(menu, plugins, content_dir(roblox))
            except (OSError, ValueError):
                pass
        time.sleep(1)


if __name__ == '__main__':
    import sys
    # pluginicons.py MENU.json PLUGIN...: the icons matched to that menu (testing).
    with open(sys.argv[1]) as f:
        menu = json.load(f)['items']
    for toolbar, icons in match(menu, [plugin_buttons(p) for p in sys.argv[2:]]).items():
        for name, icon in icons.items():
            print('%-28s %-26s %s' % (toolbar[:28], name[:26], icon))

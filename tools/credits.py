#!/usr/bin/env python3
"""Writes CREDITS.md from third_party/credits.json (the list the app's Credits screen also shows).

    tools/credits.py          rewrite CREDITS.md
    tools/credits.py --check  exit 1 if CREDITS.md is out of date or a listed license file is missing
"""
import json
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
SOURCE = ROOT / 'third_party/credits.json'
LICENSES = ROOT / 'third_party/licenses'
OUTPUT = ROOT / 'CREDITS.md'

HOW = {
    'compiled': 'compiled into the app',
    'bundled': 'shipped in the app as a prebuilt file',
    'device': 'downloaded on the phone by setup (not shipped by Void Studio)',
    'tooling': 'used to build or design Void Studio',
}

HEADER = """# Credits

Void Studio exists because of the projects below. This file is generated from
[`third_party/credits.json`](third_party/credits.json) by `tools/credits.py`; the app shows the same
list, with every license text, under **Credits & licenses** on its home screen.

For each project: what Void Studio uses it for, how it reaches users, its license, what that license
asks of anyone distributing it, and how this project does that. Full license texts are in
[`third_party/licenses/`](third_party/licenses/).

**Void Studio itself** is licensed under the [GNU GPL v3.0](LICENSE): it is a fork of Termux:X11,
which is GPL-3.0, so the app as a whole is too. Its complete source is this repository.

Void Studio is an independent project. It is not affiliated with or endorsed by Roblox Corporation,
Microsoft, the Void Linux project, Termux, Bottles or any project listed here. Roblox and Roblox
Studio are trademarks of Roblox Corporation; all other names are the property of their owners.
"""


def render(data):
    out = [HEADER]
    for group in data['groups']:
        out.append(f"\n## {group['title']}\n")
        for item in group['items']:
            name = f"[{item['name']}]({item['url']})" if item.get('url') else item['name']
            out.append(f"\n### {name}\n")
            out.append(f"\n{item['use']}\n")
            out.append(f"\n- **License:** {item['license']}")
            out.append(f"\n- **Reaches users:** {HOW[item['how']]}")
            if item['licenses']:
                links = ', '.join(f'[`{f}`](third_party/licenses/{f})' for f in item['licenses'])
                out.append(f"\n- **License text:** {links}")
            if item.get('requires', '-') != '-':
                out.append(f"\n- **Asks of distributors:** {item['requires']}")
            if item.get('complies', '-') != '-':
                out.append(f"\n- **How Void Studio does that:** {item['complies']}")
            out.append('\n')
    return ''.join(out)


def main():
    data = json.loads(SOURCE.read_text())
    missing = [f for g in data['groups'] for i in g['items'] for f in i['licenses'] if not (LICENSES / f).is_file()]
    if missing:
        print('missing license files:', ', '.join(missing), file=sys.stderr)
        return 1
    text = render(data)
    if '--check' in sys.argv:
        if not OUTPUT.exists() or OUTPUT.read_text() != text:
            print('CREDITS.md is out of date: run tools/credits.py', file=sys.stderr)
            return 1
        return 0
    OUTPUT.write_text(text)
    print(f'wrote {OUTPUT.relative_to(ROOT)}')
    return 0


if __name__ == '__main__':
    sys.exit(main())

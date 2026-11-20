"""Classic (2019-2021) Studio icons, taken from the user's own Studio install.

Current Studio builds still embed most of the old Qt ribbon/panel icons as PNGs, without
their names. classic_icons.json maps each old resource path (e.g.
RibbonBar/images/RibbonIcons/View/Explorer.png) to its SHA-256, so this finds them in
RobloxStudioBeta.exe by content and writes them out under their old names. Nothing of
Roblox's is shipped with the app (bring-your-own-install).

usage: classic_icons.py RobloxStudioBeta.exe OUTDIR
"""
import hashlib
import json
import mmap
import os
import struct
import sys

PNG = b'\x89PNG\r\n\x1a\n'


def pngs(data):
    i = 0
    while True:
        i = data.find(PNG, i)
        if i < 0:
            return
        j = i + 8
        while j + 12 <= len(data):
            length, kind = struct.unpack('>I4s', data[j:j + 8])
            if length > 1 << 24:
                break
            j += 12 + length
            if kind == b'IEND':
                yield data[i:j]
                break
        i += 8


def main(exe, out):
    table = json.load(open(os.path.join(os.path.dirname(os.path.abspath(__file__)), 'classic_icons.json')))['icons']
    wanted = {}
    for path, digest in table.items():
        wanted.setdefault(digest, []).append(path)
    found = 0
    # Mapped, not read: the ~250 MB exe in Python's memory, right before Studio starts, was a phone's peak. Only
    # each PNG found is copied out of the mapping.
    with open(exe, 'rb') as f, mmap.mmap(f.fileno(), 0, access=mmap.ACCESS_READ) as data:
        for png in pngs(data):
            if not wanted:
                break
            for path in wanted.pop(hashlib.sha256(png).hexdigest(), []):
                target = os.path.join(out, path)
                os.makedirs(os.path.dirname(target), exist_ok=True)
                with open(target + '.part', 'wb') as part:
                    part.write(png)
                os.replace(target + '.part', target)
                found += 1
    print('[studio-droid] classic icons: %d of %d' % (found, len(table)), flush=True)


if __name__ == '__main__':
    main(sys.argv[1], sys.argv[2])

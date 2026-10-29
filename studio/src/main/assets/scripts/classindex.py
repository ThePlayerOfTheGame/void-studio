"""Writes the installed Studio's Explorer icon indexes into the touch plugin (stdin -> stdout).

Classic Explorer icons are 16 px cells of content/textures/ClassImages.PNG; ReflectionMetadata.xml
gives each class its cell (ExplorerImageIndex). The plugin gets them as a Luau table in place of
the --[[SD_CLASSINDEX]] marker.

usage: classindex.py ReflectionMetadata.xml < plugin.luau > plugin.lua
"""
import re
import sys
import xml.etree.ElementTree as ET


def indexes(path):
    found = {}
    try:
        root = ET.parse(path).getroot()
    except (OSError, ET.ParseError):
        return found
    for item in root.iter('Item'):
        if item.get('class') != 'ReflectionMetadataClass':
            continue
        props = item.find('Properties')
        if props is None:
            continue
        name = index = None
        for p in props:
            if p.get('name') == 'Name':
                name = (p.text or '').strip()
            elif p.get('name') == 'ExplorerImageIndex':
                index = (p.text or '').strip()
        if name and index and re.fullmatch(r'[A-Za-z_][A-Za-z0-9_]*', name) and index.isdigit():
            found[name] = int(index)
    return found


def main():
    table = indexes(sys.argv[1])
    luau = '{ ' + ', '.join('%s = %d' % kv for kv in sorted(table.items())) + ' }' if table else 'nil'
    sys.stdout.write(sys.stdin.read().replace('--[[SD_CLASSINDEX]] nil', luau))


if __name__ == '__main__':
    main()

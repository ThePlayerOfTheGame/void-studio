#!/usr/bin/env python3
"""Write scripts/settings_api.json: the settings() sections' properties a plugin may read, from
Roblox's API dump for a Studio version. ReflectionService lists nothing for Studio, RenderSettings,
PhysicsSettings and DebugSettings, although a plugin can read and write their properties, so the touch
plugin's Studio Settings panel takes them from this list (fill.py serves it at /settings/api).

  gen.py API-DUMP.json OUT.json
The dump: https://setup.rbxcdn.com/<version>-API-Dump.json (version from clientsettingscdn).
"enums" holds the items ([name, value]) of the enums those properties use: the app's native Studio Settings
screen shows them by name, and GlobalSettings_*.xml stores them by value.
"""
import json
import sys

CLASSES = ('Studio', 'RenderSettings', 'PhysicsSettings', 'DebugSettings', 'NetworkSettings', 'LuaSettings')
PLUGIN = ('None', 'PluginSecurity')
PRIMITIVE = {'bool': 'boolean', 'int': 'number', 'int64': 'number', 'float': 'number', 'double': 'number',
             'string': 'string'}


def entry(m):
    vt, sec, tags = m['ValueType'], m['Security'], set(m.get('Tags') or [])
    read, write = (sec.get('Read'), sec.get('Write')) if isinstance(sec, dict) else (sec, sec)
    if read not in PLUGIN or tags & {'Deprecated', 'Hidden', 'NotScriptable'}:
        return None
    if vt['Category'] == 'Primitive':
        ty = PRIMITIVE.get(vt['Name'], vt['Name'])
    elif vt['Category'] == 'Enum':
        ty = 'EnumItem'
    else:
        ty = vt['Name']
    out = {'name': m['Name'], 'cat': m.get('Category') or 'General', 'ty': ty,
           'write': write in PLUGIN and 'ReadOnly' not in tags}
    if ty == 'EnumItem':
        out['enum'] = vt['Name']
    return out


def main(dump, out):
    classes = {c['Name']: c for c in json.load(open(dump))['Classes']}
    result = {}
    for name in CLASSES:
        c = classes.get(name)
        if c:
            props = [e for e in (entry(m) for m in c['Members'] if m['MemberType'] == 'Property') if e]
            result[name] = sorted(props, key=lambda e: e['name'])
    used = {e['enum'] for props in result.values() for e in props if 'enum' in e}
    result['enums'] = {e['Name']: [[i['Name'], i['Value']] for i in e['Items']
                                   if not set(i.get('Tags') or []) & {'Deprecated', 'Hidden'}]
                       for e in json.load(open(dump))['Enums'] if e['Name'] in used}
    with open(out, 'w') as f:
        json.dump(result, f, separators=(',', ':'), sort_keys=True)
        f.write('\n')
    return 0


if __name__ == '__main__':
    sys.exit(main(*sys.argv[1:3]))

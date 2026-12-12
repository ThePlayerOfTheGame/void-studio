"""Build Void's Explorer search row from the installed Studio model, keeping its UI modules."""
import hashlib
import os
from pathlib import Path
import struct
import sys

# Known pairs of asset and standalone entry scripts. Changes to Explorer's other
# modules do not require bundling or redistributing a different version of Explorer.
ENTRY_CHUNKS = {
    '2e78a28752f08be94da368542399fc630e399ef5869997bade4b40900202fdd2',
    '66be6859d7d8dc6e838c1871ba2898b49256a28a6059680f794d8e133cb59c36',
}
GUEST = b'''if not plugin then return end
local main = script:FindFirstAncestor("ExplorerPlugin")
if require(main.Packages.TestLoader).isCli() then return end
require(main.Src.Guest.startStudioGuest)(plugin)
'''
SCRIPT = Path(__file__).with_name('explorer_search.luau')
HEADER = struct.Struct('<4sIII')


def model(stock, standalone):
    if not stock.startswith(b'<roblox!\x89\xff\r\n\x1a\n'):
        return None
    offset = 32
    while offset + HEADER.size <= len(stock):
        tag, compressed, size, _ = HEADER.unpack_from(stock, offset)
        start = offset + HEADER.size
        end = start + (compressed or size)
        if end > len(stock):
            return None
        if tag == b'PROP' and hashlib.sha256(stock[start:end]).hexdigest() in ENTRY_CHUNKS:
            # Script class 4, string property Source, in asset / standalone order.
            data = struct.pack('<II6sB', 4, 6, b'Source', 1)
            for text in (GUEST, standalone):
                data += struct.pack('<I', len(text)) + text
            return stock[:offset] + HEADER.pack(tag, 0, len(data), 0) + data + stock[end:]
        offset = end
    return None


def write(path, data):
    tmp = path.with_suffix(path.suffix + '.part')
    tmp.write_bytes(data)
    os.replace(tmp, path)


def prepare(version):
    name = 'ExplorerPlugin.rbxm'
    slot = version / 'BuiltInStandalonePlugins' / 'Optimized_Embedded_Signature' / name
    pristine = slot.with_suffix('.rbxm.stock')
    stock = (pristine if pristine.is_file() else slot).read_bytes()
    dest = version.parent.parent / 'Void'
    source = dest / name
    baseline = dest / 'ExplorerPlugin.stock.rbxm'
    marker = dest / '.explorer-search'
    old = marker.read_text().splitlines() if marker.is_file() else []
    if source.exists() and (not old or hashlib.sha256(source.read_bytes()).hexdigest() != old[0]):
        return  # keep user-supplied models
    ui = SCRIPT.read_bytes()
    key = [hashlib.sha256(data).hexdigest() for data in (stock, ui)]
    if old[1:] == key and source.is_file() and baseline.is_file() and baseline.read_bytes() == stock:
        return
    built = model(stock, ui)
    if not built:
        return
    dest.mkdir(parents=True, exist_ok=True)
    write(source, built)
    write(baseline, stock)
    write(marker, '\n'.join([hashlib.sha256(built).hexdigest(), *key]).encode())


if __name__ == '__main__':
    try:
        prepare(Path(sys.argv[1]))
    except OSError as error:
        print('Explorer search row unavailable:', error, file=sys.stderr)

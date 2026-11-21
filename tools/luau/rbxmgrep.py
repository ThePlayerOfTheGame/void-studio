import sys, struct, lz4.block, zstandard, re
def chunks(data):
    pos = 32
    while pos < len(data):
        name = data[pos:pos+4]; comp, size = struct.unpack('<II', data[pos+4:pos+12]); pos += 16
        raw = data[pos:pos+(comp or size)]; pos += comp or size
        if comp:
            raw = zstandard.ZstdDecompressor().decompress(raw, max_output_size=size) if raw[:4] == b'\x28\xb5\x2f\xfd' else lz4.block.decompress(raw, uncompressed_size=size)
        yield name, raw
        if name == b'END\0': break
pats = [p.encode() for p in sys.argv[2:]]
for f in sys.argv[1].split(','):
    data = open(f, 'rb').read()
    blob = b''.join(r for _, r in chunks(data))
    for p in pats:
        n = blob.count(p)
        if n: print(f.split('/')[-1], p.decode(), n)

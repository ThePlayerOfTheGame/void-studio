"""Repacks Studio's ClassImages.PNG strip (16 px icons in one row) into a grid.

Roblox loads at most 1024 px per side, so the 2000+ px strip is shrunk and a 16 px cell then holds
2-3 icons. The touch plugin uses this grid instead (COLUMNS cells per row, index -> row/column).
Plain 8-bit RGBA PNGs only (what Studio ships); no imaging library needed.

usage: classgrid.py ClassImages.PNG out.png
       classgrid.py --wheel out.png      (the colour picker's hue/saturation wheel)
"""
import struct
import sys
import zlib

COLUMNS = 32
CELL = 16


def read_rgba(path):
    data = open(path, 'rb').read()
    if data[:8] != b'\x89PNG\r\n\x1a\n':
        raise ValueError('not a PNG')
    pos, idat, header = 8, b'', None
    while pos < len(data):
        length, kind = struct.unpack('>I4s', data[pos:pos + 8])
        body = data[pos + 8:pos + 8 + length]
        if kind == b'IHDR':
            header = struct.unpack('>IIBBBBB', body)
        elif kind == b'IDAT':
            idat += body
        pos += 12 + length
    width, height, depth, colour, _, _, interlace = header
    if depth != 8 or colour != 6 or interlace:
        raise ValueError('unsupported PNG layout')
    raw, stride, rows, prev = zlib.decompress(idat), width * 4, [], bytearray(width * 4)
    for y in range(height):
        kind, line = raw[y * (stride + 1)], bytearray(raw[y * (stride + 1) + 1:(y + 1) * (stride + 1)])
        for i in range(stride):
            a = line[i - 4] if i >= 4 else 0
            b = prev[i]
            c = prev[i - 4] if i >= 4 else 0
            if kind == 1: line[i] = (line[i] + a) & 255
            elif kind == 2: line[i] = (line[i] + b) & 255
            elif kind == 3: line[i] = (line[i] + (a + b) // 2) & 255
            elif kind == 4:
                p = a + b - c
                pa, pb, pc = abs(p - a), abs(p - b), abs(p - c)
                line[i] = (line[i] + (a if pa <= pb and pa <= pc else b if pb <= pc else c)) & 255
        rows.append(line)
        prev = line
    return width, height, rows


def write_rgba(path, width, height, rows):
    raw = b''.join(b'\x00' + bytes(r) for r in rows)
    def chunk(kind, body):
        return struct.pack('>I', len(body)) + kind + body + struct.pack('>I', zlib.crc32(kind + body))
    png = (b'\x89PNG\r\n\x1a\n' + chunk(b'IHDR', struct.pack('>IIBBBBB', width, height, 8, 6, 0, 0, 0))
           + chunk(b'IDAT', zlib.compress(raw, 9)) + chunk(b'IEND', b''))
    with open(path + '.part', 'wb') as f:
        f.write(png)
    import os
    os.replace(path + '.part', path)


def wheel(out, size=256):
    """The custom colour picker's wheel (our own drawing): hue around, saturation outwards, full value."""
    import colorsys
    import math
    rows, c = [], (size - 1) / 2
    for y in range(size):
        row = bytearray(size * 4)
        for x in range(size):
            dx, dy = x - c, c - y
            r = math.hypot(dx, dy) / c
            if r <= 1.0:
                hue = (math.atan2(dy, dx) / (2 * math.pi)) % 1.0
                red, green, blue = colorsys.hsv_to_rgb(hue, min(r, 1.0), 1.0)
                alpha = 255 if r < 0.985 else int(255 * max(0.0, (1.0 - r) / 0.015))   # a soft edge
                row[x * 4:x * 4 + 4] = bytes((round(red * 255), round(green * 255), round(blue * 255), alpha))
        rows.append(row)
    write_rgba(out, size, size, rows)


def main(src, out):
    width, height, rows = read_rgba(src)
    cells = width // CELL
    grid_rows = (cells + COLUMNS - 1) // COLUMNS
    out_w, out_h = COLUMNS * CELL, grid_rows * CELL
    grid = [bytearray(out_w * 4) for _ in range(out_h)]
    for index in range(cells):
        gx, gy = (index % COLUMNS) * CELL, (index // COLUMNS) * CELL
        for y in range(min(CELL, height)):
            grid[gy + y][gx * 4:(gx + CELL) * 4] = rows[y][index * CELL * 4:(index + 1) * CELL * 4]
    write_rgba(out, out_w, out_h, grid)
    print('[studio-droid] class icons: %d in %dx%d' % (cells, out_w, out_h), flush=True)


if __name__ == '__main__':
    if sys.argv[1:2] == ['--wheel']:
        wheel(sys.argv[2])
    else:
        main(sys.argv[1], sys.argv[2])

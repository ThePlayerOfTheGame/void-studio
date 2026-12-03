import math, os, re, sys
sys.path.insert(0, os.path.dirname(__file__))
from mark import standalone

here = os.path.dirname(os.path.abspath(__file__))
images = here + '/../../docs/images/'
old = open(images + 'wordmark.svg').read()
word = re.search(r'<path fill="url\(#ink\)" (d="[^"]*")', old).group(1)
tag = re.search(r'<path fill="#93AE98" (d="[^"]*")', old).group(1)

THEMES = {
    'dark': dict(
        bg0='#0b130e', bg1='#060a08',
        dither='#14261c', glow='#478061', glow2='#224432',
        ink0='#FFFFFF', ink1='#CFE5D5', ink_shadow='#0d2217',
        tag='#8EB297',
        ring='#478061',
        chip='#101e16', chipline='#3b6e52', chipshadow='#040806', chiptext='#CBE2D1',
        frame='#3b6e52', frame_hi='#6db38b',
        mark_l0='#DFF0DF', mark_l1='#A6C7A8',
        mark_d0='#63AA83', mark_d1='#386B4E',
        mark_dot='#E5F4E5', mark_shadow='#040806',
        scan='#000000', scan_a=0.14,
        stud='#478061', stud_a=0.22,
    ),
    'light': dict(
        bg0='#EEF5EF', bg1='#DCEAE0',
        dither='#CFE2D4', glow='#63AA83', glow2='#B9D6C2',
        ink0='#102117', ink1='#1D3A2A', ink_shadow='#B8D2BF',
        tag='#3E604C',
        ring='#478061',
        chip='#FFFFFF', chipline='#79A98D', chipshadow='#B8D0BF', chiptext='#1F4230',
        frame='#79A98D', frame_hi='#478061',
        mark_l0='#B9D7BC', mark_l1='#83AC88',
        mark_d0='#4F936E', mark_d1='#2F5D43',
        mark_dot='#3F7356', mark_shadow='#9CBCA5',
        scan='#1b3a29', scan_a=0.04,
        stud='#478061', stud_a=0.18,
    ),
}

CHIPS = ['REAL ROBLOX STUDIO', 'WINE + DXVK', 'FEX / BOX64', 'TURNIP VULKAN', 'NO ROOT']

BAYER4 = (
    (0,  8,  2, 10),
    (12, 4, 14,  6),
    (3, 11,  1,  9),
    (15, 7, 13,  5),
)


def _merge_rects(cells, px, ox=0, oy=0, color=None, opacity=None):
    """Merge horizontally adjacent pixel cells (gx, gy) into one compact SVG <path>."""
    if not cells:
        return []
    by_row = {}
    for gx, gy in cells:
        by_row.setdefault(gy, []).append(gx)
    segs = []
    for gy in sorted(by_row):
        xs = sorted(set(by_row[gy]))
        start = prev = xs[0]
        y = oy + gy * px
        for x in xs[1:] + [None]:
            if x is None or x != prev + 1:
                w = (prev - start + 1) * px
                segs.append(f'M{ox + start * px} {y}h{w}v{px}h-{w}z')
                if x is not None:
                    start = x
            prev = x
    op = '' if opacity is None else f' fill-opacity="{opacity:.2f}"'
    return [f'<path fill="{color}"{op} d="{"".join(segs)}"/>']


def pixel_mark(cx, cy, size, c, px=5):
    """Rasterize the 15°-rotated Void Studio mark onto a crisp pixel grid for genuine stair-step aliasing."""
    half = size / 2.0
    ang = math.radians(-15.0)
    ca, sa = math.cos(ang), math.sin(ang)
    # Ratios match tools/brand/mark.py (square [-1,1], rounded corner 0.06, ring 0.47/0.31, hole 0.5525, dot 0.17).
    r_hole = 0.5525 * half
    r_ring_out = 0.47 * half
    r_ring_in = 0.31 * half
    r_dot = 0.17 * half
    corner = 0.06 * half
    seam = 0.053 * half  # diagonal gap matching mark.py's ±0.053 offset

    n = int(math.ceil((size * 1.35) / px))
    if n % 2 == 0:
        n += 1
    mid = n // 2
    ox = int(round(cx - mid * px - px / 2))
    oy = int(round(cy - mid * px - px / 2))

    buckets = {k: [] for k in ('l0', 'l1', 'd0', 'd1', 'dot', 'sh')}
    occupied = set()

    for gy in range(n):
        for gx in range(n):
            dx = (gx - mid) * px
            dy = (gy - mid) * px
            # Rotate into mark's unrotated frame
            u = dx * ca - dy * sa
            v = dx * sa + dy * ca
            dist = math.hypot(u, v)

            color_key = None
            if dist <= r_dot:
                color_key = 'dot'
            elif r_ring_in <= dist <= r_ring_out:
                if u - v >= seam:
                    color_key = 'd0' if v < 0 else 'd1'
                elif v - u >= seam:
                    color_key = 'l0' if v < 0 else 'l1'
            elif dist >= r_hole:
                # Rounded square test
                ax, ay = abs(u), abs(v)
                inside_sq = ax <= half and ay <= half
                if inside_sq and ax > half - corner and ay > half - corner:
                    inside_sq = math.hypot(ax - (half - corner), ay - (half - corner)) <= corner
                if inside_sq:
                    # Slight dithered shade split vertically for crisp pixel-art depth
                    shade = (v / half + 1.0) * 0.5
                    thresh = (BAYER4[gy & 3][gx & 3] + 0.5) / 16.0
                    dark_band = shade > thresh
                    if u - v >= seam:
                        color_key = 'l1' if dark_band else 'l0'
                    elif v - u >= seam:
                        color_key = 'd1' if dark_band else 'd0'

            if color_key:
                buckets[color_key].append((gx, gy))
                occupied.add((gx, gy))

    # Hard-edged stepped pixel shadow (+2, +2 grid cells)
    for gx, gy in occupied:
        if (gx + 2, gy + 2) not in occupied:
            buckets['sh'].append((gx + 2, gy + 2))

    cmap = {
        'sh': c['mark_shadow'],
        'l0': c['mark_l0'], 'l1': c['mark_l1'],
        'd0': c['mark_d0'], 'd1': c['mark_d1'],
        'dot': c['mark_dot'],
    }
    out = []
    for k in ('sh', 'l0', 'l1', 'd0', 'd1', 'dot'):
        if buckets[k]:
            op = 0.45 if k == 'sh' else None
            out.extend(_merge_rects(buckets[k], px, ox, oy, cmap[k], op))
    return out


def pixel_circle(cx, cy, r, px):
    """Aliased midpoint pixel ring coordinates."""
    pts = set()
    steps = max(64, int(2 * math.pi * r / (px * 0.7)))
    for i in range(steps):
        a = 2 * math.pi * i / steps
        gx = int(round((cx + r * math.cos(a)) / px))
        gy = int(round((cy + r * math.sin(a)) / px))
        pts.add((gx, gy))
    return pts


def dither_backdrop(W, H, cx, cy, c, px=8):
    """Ordered Bayer 4x4 pixel dither gradient + radial glow behind the mark."""
    cols, rows = W // px, H // px
    glow_cells = []
    glow2_cells = []
    bg_cells = []
    for gy in range(rows):
        for gx in range(cols):
            x = gx * px + px * 0.5
            y = gy * px + px * 0.5
            t = (BAYER4[gy & 3][gx & 3] + 0.5) / 16.0
            # Diagonal backdrop dither
            diag = (x / W * 0.65 + y / H * 0.35)
            if diag < t * 0.85:
                bg_cells.append((gx, gy))
            # Radial pixel-dithered aura around the mark
            d = math.hypot(x - cx, y - cy)
            if d < 280:
                strength = (1.0 - d / 280.0) ** 1.6
                if strength * 0.85 > t:
                    glow_cells.append((gx, gy))
                elif strength * 1.25 > t:
                    glow2_cells.append((gx, gy))
    out = []
    out.extend(_merge_rects(bg_cells, px, 0, 0, c['dither'], 0.48))
    out.extend(_merge_rects(glow2_cells, px, 0, 0, c['glow2'], 0.42))
    out.extend(_merge_rects(glow_cells, px, 0, 0, c['glow'], 0.28))
    return out


def pixel_frame_path(W, H, cut=16, inset=0):
    """Stepped 8-bit chamfered rectangle path (no smooth rounded corners)."""
    x0, y0, x1, y1 = inset, inset, W - inset, H - inset
    s = cut // 2
    return (
        f'M{x0+cut},{y0} H{x1-cut} V{y0+s} H{x1-s} V{y0+cut} H{x1} '
        f'V{y1-cut} H{x1-s} V{y1-s} H{x1-cut} V{y1} '
        f'H{x0+cut} V{y1-s} H{x0+s} V{y1-cut} H{x0} '
        f'V{y0+cut} H{x0+s} V{y0+s} H{x0+cut} Z'
    )


def banner(t):
    c = THEMES[t]
    W, H, cx, cy = 1280, 400, 260, 200
    o = [
        f'<svg xmlns="http://www.w3.org/2000/svg" width="{W}" height="{H}" viewBox="0 0 {W} {H}" '
        f'role="img" aria-label="Void Studio: Roblox Studio on your Android phone">'
    ]
    o.append('<defs>')
    o.append(f'<clipPath id="card"><path d="{pixel_frame_path(W, H, cut=16, inset=0)}"/></clipPath>')
    o.append(
        f'<pattern id="scan" width="4" height="4" patternUnits="userSpaceOnUse">'
        f'<rect width="4" height="2" fill="{c["scan"]}" fill-opacity="{c["scan_a"]:.2f}"/></pattern>'
    )
    o.append(
        f'<linearGradient id="ink" x1="0" y1="125" x2="0" y2="215" gradientUnits="userSpaceOnUse">'
        f'<stop offset="0" stop-color="{c["ink0"]}"/><stop offset="1" stop-color="{c["ink1"]}"/></linearGradient>'
    )
    o.append('</defs>')

    o.append('<g clip-path="url(#card)">')
    # Solid base + Bayer-dithered pixel backdrop & glow
    o.append(f'<rect width="{W}" height="{H}" fill="{c["bg1"]}"/>')
    o.append('<g shape-rendering="crispEdges">')
    o.extend(dither_backdrop(W, H, cx, cy, c, px=8))

    # Crisp aliased pixel concentric rings around the mark
    for r, a in ((152, 0.34), (228, 0.20), (316, 0.12), (420, 0.06)):
        o.extend(_merge_rects(pixel_circle(cx, cy, r, 4), 4, 0, 0, c['ring'], a))

    # Subtle retro pixel studs / blocks in the upper-right and lower-left corners
    for bx, by, s in ((1168, 36, 12), (1192, 36, 12), (1216, 36, 12), (1192, 60, 12), (1216, 60, 12),
                      (1216, 84, 12), (48, 340, 12), (72, 340, 12), (48, 316, 12)):
        o.append(f'<rect x="{bx}" y="{by}" width="{s}" height="{s}" fill="{c["stud"]}" fill-opacity="{c["stud_a"]:.2f}"/>')

    # Pixelated, stair-stepped Void Studio mark
    o.extend(pixel_mark(cx, cy, 200, c, px=5))
    o.append('</g>')

    # Wordmark with crispEdges aliasing + hard pixel drop shadow
    o.append('<g transform="translate(-14 -20)" shape-rendering="crispEdges">')
    o.append(f'<path transform="translate(4 4)" fill="{c["ink_shadow"]}" fill-opacity="0.85" {word}/>')
    o.append(f'<path fill="url(#ink)" {word}/>')
    o.append(f'<path fill="{c["tag"]}" {tag}/>')
    o.append('</g>')

    # Pixel-stepped feature chips with hard drop shadows & monospace tech labels
    x = 456
    o.append('<g shape-rendering="crispEdges">')
    for label in CHIPS:
        w = int(20 + len(label) * 8.4)
        # Hard pixel drop shadow
        o.append(f'<rect x="{x + 3}" y="287" width="{w}" height="32" fill="{c["chipshadow"]}" fill-opacity="0.75"/>')
        # Main pixel chip body + 2px crisp border
        o.append(f'<rect x="{x}" y="284" width="{w}" height="32" fill="{c["chip"]}" stroke="{c["chipline"]}" stroke-width="2"/>')
        # Tiny corner highlight pixel inside chip
        o.append(f'<rect x="{x + 3}" y="287" width="4" height="4" fill="{c["frame_hi"]}" fill-opacity="0.75"/>')
        o.append(
            f'<text x="{x + w / 2:.1f}" y="304.5" text-anchor="middle" '
            f'font-family="JetBrains Mono, Fira Code, Cascadia Mono, Consolas, ui-monospace, monospace" '
            f'font-size="12.5" font-weight="700" letter-spacing="0.6" fill="{c["chiptext"]}">{label}</text>'
        )
        x += w + 12
    o.append('</g>')

    # Subtle retro scanlines across the whole banner
    o.append(f'<rect width="{W}" height="{H}" fill="url(#scan)"/>')
    o.append('</g>')

    # Crisp stepped pixel outer border
    o.append(f'<path d="{pixel_frame_path(W, H, cut=16, inset=2)}" fill="none" stroke="{c["frame"]}" stroke-width="3" shape-rendering="crispEdges"/>')
    o.append(f'<path d="{pixel_frame_path(W, H, cut=14, inset=6)}" fill="none" stroke="{c["frame_hi"]}" stroke-opacity="0.28" stroke-width="1.5" shape-rendering="crispEdges"/>')
    o.append('</svg>')
    return '\n'.join(o)


if __name__ == '__main__':
    for t in THEMES:
        out = banner(t)
        p = images + 'banner-%s.svg' % t
        open(p, 'w').write(out)
        print(f'wrote {p} ({len(out) // 1024} KB)')
    open(images + 'logo.svg', 'w').write(standalone(512, .12))

#!/usr/bin/env python3
"""Draws docs/images/banner.svg, the README's header: the Void Studio mark and its name.

The mark is the app icon's own geometry (studio/src/main/res/drawable/void_studio_foreground.xml).
The words are Bricolage Grotesque (OFL, see third_party/licenses) turned into outlines, so the
banner looks the same on GitHub without the font installed.

    tools/readme-banner.py FONT   FONT: a Bricolage Grotesque variable font (.ttf or .woff2)

Needs fontTools (and brotli for .woff2).
"""
import sys
from pathlib import Path

from fontTools.pens.svgPathPen import SVGPathPen
from fontTools.pens.transformPen import TransformPen
from fontTools.ttLib import TTFont
from fontTools.varLib.instancer import instantiateVariableFont

ROOT = Path(__file__).resolve().parents[1]
OUTPUT = ROOT / 'docs/images/banner.svg'

W, H = 1280, 400
BG_TOP, BG_BOTTOM = '#101a14', '#090e0b'
LIGHT, DARK = '#ABC2AB', '#478061'          # the mark's two greens
INK, MUTED = '#EEF4EF', '#93AE98'

# The mark, as drawn in void_studio_foreground.xml (108-unit canvas, rotated 15° about the centre).
MARK = [
    (LIGHT, 'M36.828,34 L74,34 L74,71.172 L62.053,59.225 A9.6,9.6 0 0,0 48.775,45.947 Z'),
    (DARK, 'M71.172,74 L34,74 L34,36.828 L45.947,48.775 A9.6,9.6 0 0,0 59.225,62.053 Z'),
    (LIGHT, 'M48.4,54 a5.6,5.6 0 1,0 11.2,0 a5.6,5.6 0 1,0 -11.2,0 Z'),
]


def words(font, text, size, x, baseline, tracking=0.0):
    """TEXT as one SVG path, SIZE px high (em), starting at X on BASELINE. Returns (path, width)."""
    scale = size / font['head'].unitsPerEm
    glyphs, cmap, hmtx = font.getGlyphSet(), font.getBestCmap(), font['hmtx']
    out, pen_x = [], x
    for ch in text:
        name = cmap[ord(ch)]
        pen = SVGPathPen(glyphs)
        glyphs[name].draw(TransformPen(pen, (scale, 0, 0, -scale, pen_x, baseline)))
        out.append(pen.getCommands())
        pen_x += hmtx[name][0] * scale + tracking * size
    return ' '.join(c for c in out if c), pen_x - x - tracking * size


def instance(path, weight):
    font = TTFont(path)
    return instantiateVariableFont(font, {'wght': weight}) if 'fvar' in font else font


def main():
    if len(sys.argv) != 2:
        print(__doc__, file=sys.stderr)
        return 2
    bold, regular = instance(sys.argv[1], 760), instance(sys.argv[1], 420)

    title, tag = 'Void Studio', 'Roblox Studio on your Android phone'
    title_size, tag_size = 118, 34
    _, title_w = words(bold, title, title_size, 0, 0, -0.02)
    _, tag_w = words(regular, tag, tag_size, 0, 0)
    mark_size, gap = 250, 44
    block = mark_size + gap + max(title_w, tag_w)
    left = (W - block) / 2
    mark_x, mark_y = left, (H - mark_size) / 2
    text_x = left + mark_size + gap
    title_path, _ = words(bold, title, title_size, text_x, 212, -0.02)
    tag_path, _ = words(regular, tag, tag_size, text_x + 4, 268)

    cx, cy = mark_x + mark_size / 2, H / 2
    k = mark_size / 60   # the mark spans 40 units of its 108 canvas; leave a little room for the tilt
    mark = ''.join(f'<path fill="{c}" d="{d}"/>' for c, d in MARK)
    rings = ''.join(
        f'<circle cx="{cx:.1f}" cy="{cy:.1f}" r="{r}" fill="none" stroke="{DARK}" stroke-width="{w}" '
        f'stroke-opacity="{o}"/>'
        for r, w, o in ((150, 2, .30), (230, 1.5, .18), (330, 1.2, .11), (450, 1, .06)))

    svg = f'''<svg xmlns="http://www.w3.org/2000/svg" width="{W}" height="{H}" viewBox="0 0 {W} {H}" role="img" aria-label="Void Studio: {tag}">
  <defs>
    <linearGradient id="bg" x1="0" y1="0" x2="0" y2="1">
      <stop offset="0" stop-color="{BG_TOP}"/><stop offset="1" stop-color="{BG_BOTTOM}"/>
    </linearGradient>
    <radialGradient id="glow" cx="{cx:.1f}" cy="{cy:.1f}" r="260" gradientUnits="userSpaceOnUse">
      <stop offset="0" stop-color="{DARK}" stop-opacity=".55"/>
      <stop offset=".55" stop-color="{DARK}" stop-opacity=".12"/>
      <stop offset="1" stop-color="{DARK}" stop-opacity="0"/>
    </radialGradient>
    <linearGradient id="ink" x1="0" y1="0" x2="0" y2="1">
      <stop offset="0" stop-color="#FFFFFF"/><stop offset="1" stop-color="{INK}"/>
    </linearGradient>
    <linearGradient id="gap" x1="{cx - 300:.1f}" y1="{cy - 520:.1f}" x2="{cx + 300:.1f}" y2="{cy + 520:.1f}" gradientUnits="userSpaceOnUse">
      <stop offset="0" stop-color="{BG_BOTTOM}" stop-opacity="0"/>
      <stop offset=".38" stop-color="{BG_BOTTOM}" stop-opacity=".9"/>
      <stop offset=".62" stop-color="{BG_BOTTOM}" stop-opacity=".9"/>
      <stop offset="1" stop-color="{BG_BOTTOM}" stop-opacity="0"/>
    </linearGradient>
    <clipPath id="card"><rect width="{W}" height="{H}" rx="28"/></clipPath>
  </defs>
  <g clip-path="url(#card)">
    <rect width="{W}" height="{H}" fill="url(#bg)"/>
    <rect width="{W}" height="{H}" fill="url(#glow)"/>
    {rings}
    <path d="M{cx - 600 * 0.5:.1f},{cy - 600 * 0.866:.1f} L{cx + 600 * 0.5:.1f},{cy + 600 * 0.866:.1f}" stroke="url(#gap)" stroke-width="{k * 3:.1f}" stroke-linecap="round"/>
    <g transform="translate({cx:.1f} {cy:.1f}) scale({k:.4f}) rotate(15) translate(-54 -54)">{mark}</g>
    <path fill="url(#ink)" d="{title_path}"/>
    <path fill="{MUTED}" d="{tag_path}"/>
  </g>
  <rect x=".75" y=".75" width="{W - 1.5}" height="{H - 1.5}" rx="27.25" fill="none" stroke="{LIGHT}" stroke-opacity=".14" stroke-width="1.5"/>
</svg>
'''
    OUTPUT.write_text(svg)
    print(f'wrote {OUTPUT.relative_to(ROOT)} ({len(svg) // 1024} KB)')
    return 0


if __name__ == '__main__':
    sys.exit(main())

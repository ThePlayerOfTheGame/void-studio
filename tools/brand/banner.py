import re, sys
sys.path.insert(0, __import__('os').path.dirname(__file__))
from mark import mark, standalone
here = __import__('os').path.dirname(__import__('os').path.abspath(__file__))
images = here + '/../../docs/images/'
old = open(images + 'wordmark.svg').read()
word = re.search(r'<path fill="url\(#ink\)" (d="[^"]*")', old).group(1)
tag = re.search(r'<path fill="#93AE98" (d="[^"]*")', old).group(1)

THEMES = {
    'dark': dict(bg0='#122019', bg1='#08100c', ink0='#FFFFFF', ink1='#E4EFE6', tag='#93AE98', ring='#478061',
                 chip='#16261d', chipline='#2a4436', chiptext='#B9CFBD', glow=.5),
    'light': dict(bg0='#F4F8F4', bg1='#E3EDE5', ink0='#13241A', ink1='#1E3A2A', tag='#4B6B57', ring='#478061',
                  chip='#FFFFFF', chipline='#C7D9CB', chiptext='#2F5240', glow=.28),
}
CHIPS = ['Real Roblox Studio', 'Wine + DXVK', 'FEX / box64', 'Turnip Vulkan', 'No root']

def banner(t):
    c = THEMES[t]
    W, H, cx, cy = 1280, 400, 280, 200
    o = ['<svg xmlns="http://www.w3.org/2000/svg" width="%d" height="%d" viewBox="0 0 %d %d" role="img" '
         'aria-label="Void Studio: Roblox Studio on your Android phone">' % (W, H, W, H)]
    o.append('<defs><linearGradient id="bg" x1="0" y1="0" x2="1" y2="1"><stop offset="0" stop-color="%s"/>'
             '<stop offset="1" stop-color="%s"/></linearGradient>' % (c['bg0'], c['bg1']))
    o.append('<radialGradient id="glow" cx="%d" cy="%d" r="300" gradientUnits="userSpaceOnUse">'
             '<stop offset="0" stop-color="#5FA27D" stop-opacity="%.2f"/><stop offset=".6" stop-color="#5FA27D" stop-opacity=".08"/>'
             '<stop offset="1" stop-color="#5FA27D" stop-opacity="0"/></radialGradient>' % (cx, cy, c['glow']))
    o.append('<linearGradient id="ink" x1="0" y1="130" x2="0" y2="215" gradientUnits="userSpaceOnUse"><stop offset="0" stop-color="%s"/>'
             '<stop offset="1" stop-color="%s"/></linearGradient>' % (c['ink0'], c['ink1']))
    o.append('<pattern id="dots" width="22" height="22" patternUnits="userSpaceOnUse"><circle cx="2" cy="2" r="1.1" fill="%s" fill-opacity=".10"/></pattern>' % c['ring'])
    o.append('<clipPath id="card"><rect width="%d" height="%d" rx="28"/></clipPath></defs>' % (W, H))
    o.append('<g clip-path="url(#card)"><rect width="%d" height="%d" fill="url(#bg)"/>' % (W, H))
    o.append('<rect width="%d" height="%d" fill="url(#dots)"/>' % (W, H))
    o.append('<rect width="%d" height="%d" fill="url(#glow)"/>' % (W, H))
    for r, a in ((165, .28), (245, .16), (345, .09), (465, .05)):
        o.append('<circle cx="%d" cy="%d" r="%d" fill="none" stroke="%s" stroke-width="1.5" stroke-opacity="%.2f"/>' % (cx, cy, r, c['ring'], a))
    o.append('<g transform="translate(%d %d)">%s</g>' % (cx, cy, mark(205, 'b', shadow=t == 'dark',
        **({} if t == 'dark' else dict(light=('#BFD6C0', '#8DB091'), dot='#BFD6C0')))))
    # The wordmark and tagline are the old banner's outlined text, moved a little left and up.
    o.append('<g transform="translate(-6 -18)"><path fill="url(#ink)" %s/><path fill="%s" %s/></g>' % (word, c['tag'], tag))
    x = 466
    for label in CHIPS:
        w = 16 + len(label) * 8.3
        o.append('<g transform="translate(%.1f 286)"><rect width="%.1f" height="34" rx="17" fill="%s" stroke="%s"/>'
                 '<text x="%.1f" y="22.5" text-anchor="middle" font-family="Segoe UI, Helvetica Neue, Helvetica, Arial, sans-serif" '
                 'font-size="15" font-weight="600" fill="%s">%s</text></g>' % (x, w, c['chip'], c['chipline'], w / 2, c['chiptext'], label))
        x += w + 10
    o.append('</g></svg>')
    return '\n'.join(o)

for t in THEMES:
    open(images + 'banner-%s.svg' % t, 'w').write(banner(t))
open(images + 'logo.svg', 'w').write(standalone(512, .12))

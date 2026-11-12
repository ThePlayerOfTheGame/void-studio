"""Void Studio mark: Studio's tilted square, split by Void's diagonal gap, Void's ring + dot at the centre.
Emits an SVG <g> centred on 0,0 for a given size (the square's side)."""
import math

def mark(side=100, uid='m', light=('#D3E3D2', '#9EBB9F'), dark=('#5FA27D', '#3B6E52'), dot='#D3E3D2',
         shadow=True):
    h = side / 2
    r = side * 0.03                      # corner radius
    ring_o, ring_i, dot_r = side * .235, side * .155, side * .085
    gap = side * .075                    # width of the diagonal gap
    g = gap / 2 / math.sqrt(2)
    # A rounded square, cut along the diagonal from top-left to bottom-right into two halves, each also losing
    # the ring's disc (the ring and dot are drawn on top).
    def rsq():
        return ('M%.3f,%.3f H%.3f A%.3f,%.3f 0 0 1 %.3f,%.3f V%.3f A%.3f,%.3f 0 0 1 %.3f,%.3f H%.3f '
                'A%.3f,%.3f 0 0 1 %.3f,%.3f V%.3f A%.3f,%.3f 0 0 1 %.3f,%.3f Z') % (
            -h + r, -h, h - r, r, r, h, -h + r, h - r, r, r, h - r, h, -h + r, r, r, -h, h - r, -h + r, r, r, -h + r, -h)
    hole = 'M%.3f,0 a%.3f,%.3f 0 1,0 %.3f,0 a%.3f,%.3f 0 1,0 %.3f,0 Z' % (-ring_o - gap * .55, ring_o + gap * .55,
                                                                     ring_o + gap * .55, 2 * (ring_o + gap * .55),
                                                                     ring_o + gap * .55, ring_o + gap * .55,
                                                                     -2 * (ring_o + gap * .55))
    big = h * 3
    upper = 'M%.3f,%.3f L%.3f,%.3f L%.3f,%.3f Z' % (-big + g, -big - g, big + g, big - g, big, -big)   # above y=x
    lower = 'M%.3f,%.3f L%.3f,%.3f L%.3f,%.3f Z' % (-big - g, -big + g, big - g, big + g, -big, big)
    ringp = ('M%.3f,0 a%.3f,%.3f 0 1,0 %.3f,0 a%.3f,%.3f 0 1,0 %.3f,0 Z '
             'M%.3f,0 a%.3f,%.3f 0 1,1 %.3f,0 a%.3f,%.3f 0 1,1 %.3f,0 Z') % (
        -ring_o, ring_o, ring_o, 2 * ring_o, ring_o, ring_o, -2 * ring_o,
        -ring_i, ring_i, ring_i, 2 * ring_i, ring_i, ring_i, -2 * ring_i)
    dotp = 'M%.3f,0 a%.3f,%.3f 0 1,0 %.3f,0 a%.3f,%.3f 0 1,0 %.3f,0 Z' % (-dot_r, dot_r, dot_r, 2 * dot_r, dot_r, dot_r, -2 * dot_r)
    s = []
    s.append('<defs>')
    s.append('<linearGradient id="%s-l" x1="0" y1="%.1f" x2="0" y2="%.1f" gradientUnits="userSpaceOnUse">'
             '<stop offset="0" stop-color="%s"/><stop offset="1" stop-color="%s"/></linearGradient>' % (uid, -h, h, *light))
    s.append('<linearGradient id="%s-d" x1="0" y1="%.1f" x2="0" y2="%.1f" gradientUnits="userSpaceOnUse">'
             '<stop offset="0" stop-color="%s"/><stop offset="1" stop-color="%s"/></linearGradient>' % (uid, -h, h, *dark))
    s.append('<clipPath id="%s-up"><path d="%s"/></clipPath><clipPath id="%s-lo"><path d="%s"/></clipPath>' % (uid, upper, uid, lower))
    s.append('<mask id="%s-hole" maskUnits="userSpaceOnUse" x="%.0f" y="%.0f" width="%.0f" height="%.0f">'
             '<rect x="%.0f" y="%.0f" width="%.0f" height="%.0f" fill="#fff"/><path d="%s" fill="#000"/></mask>' % (
        uid, -side, -side, 2 * side, 2 * side, -side, -side, 2 * side, 2 * side, hole))
    if shadow:
        s.append('<filter id="%s-sh" x="-40%%" y="-40%%" width="180%%" height="180%%">'
                 '<feGaussianBlur in="SourceAlpha" stdDeviation="%.2f"/><feOffset dy="%.2f"/>'
                 '<feComponentTransfer><feFuncA type="linear" slope=".3"/></feComponentTransfer>'
                 '<feMerge><feMergeNode/><feMergeNode in="SourceGraphic"/></feMerge></filter>' % (uid, side * .05, side * .04))
    s.append('</defs>')
    s.append('<g%s>' % (' filter="url(#%s-sh)"' % uid if shadow else ''))
    s.append('<g transform="rotate(15)">')
    s.append('<g mask="url(#%s-hole)">' % uid)
    s.append('<path d="%s" fill="url(#%s-l)" clip-path="url(#%s-up)"/>' % (rsq(), uid, uid))
    s.append('<path d="%s" fill="url(#%s-d)" clip-path="url(#%s-lo)"/>' % (rsq(), uid, uid))
    s.append('</g>')
    # The ring, cut by the same gap, each half in the other half's colour (Void's ring reads through the cut).
    s.append('<path d="%s" fill-rule="evenodd" fill="url(#%s-d)" clip-path="url(#%s-up)"/>' % (ringp, uid, uid))
    s.append('<path d="%s" fill-rule="evenodd" fill="url(#%s-l)" clip-path="url(#%s-lo)"/>' % (ringp, uid, uid))
    s.append('<path d="%s" fill="%s"/>' % (dotp, dot))
    s.append('</g></g>')
    return '\n'.join(s)

def standalone(size=512, pad=.2, bg=None):
    side = size * (1 - 2 * pad) / 1.37
    out = ['<svg xmlns="http://www.w3.org/2000/svg" width="%d" height="%d" viewBox="0 0 %d %d" role="img" aria-label="Void Studio">' % (size, size, size, size)]
    if bg:
        out.append('<rect width="%d" height="%d" rx="%.0f" fill="%s"/>' % (size, size, size * .22, bg))
    out.append('<g transform="translate(%.1f %.1f)">' % (size / 2, size / 2))
    out.append(mark(side, 'logo'))
    out.append('</g></svg>')
    return '\n'.join(out)

if __name__ == '__main__':
    import sys
    open(sys.argv[1], 'w').write(standalone(512, .12))

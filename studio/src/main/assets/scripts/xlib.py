"""The few X calls fill.py needs, over one connection (ctypes, libX11).

Running xwininfo / xdotool for every look at the screen started several processes a second; Android 12+
counts an app's child processes and its phantom process killer then killed the X server itself. One
connection, kept open, starts none.
"""
import ctypes
import os

os.environ.setdefault('DISPLAY', ':0')
X = ctypes.CDLL('libX11.so.6')
D, W, I, U = ctypes.c_void_p, ctypes.c_ulong, ctypes.c_int, ctypes.c_uint
X.XOpenDisplay.restype = D
X.XOpenDisplay.argtypes = [ctypes.c_char_p]
X.XCloseDisplay.argtypes = [D]
X.XDefaultRootWindow.argtypes = [D]
X.XDefaultRootWindow.restype = W
X.XFree.argtypes = [D]
X.XFlush.argtypes = [D]
X.XSync.argtypes = [D, I]
X.XQueryTree.argtypes = [D, W, ctypes.POINTER(W), ctypes.POINTER(W), ctypes.POINTER(ctypes.POINTER(W)), ctypes.POINTER(U)]
X.XGetGeometry.argtypes = [D, W, ctypes.POINTER(W), ctypes.POINTER(I), ctypes.POINTER(I), ctypes.POINTER(U),
                           ctypes.POINTER(U), ctypes.POINTER(U), ctypes.POINTER(U)]
X.XTranslateCoordinates.argtypes = [D, W, W, I, I, ctypes.POINTER(I), ctypes.POINTER(I), ctypes.POINTER(W)]
X.XFetchName.argtypes = [D, W, ctypes.POINTER(ctypes.c_char_p)]
X.XLowerWindow.argtypes = [D, W]
X.XRaiseWindow.argtypes = [D, W]
X.XMoveWindow.argtypes = [D, W, I, I]
X.XInternAtom.argtypes = [D, ctypes.c_char_p, I]
X.XInternAtom.restype = W
X.XGetWindowProperty.argtypes = [D, W, W, ctypes.c_long, ctypes.c_long, I, W, ctypes.POINTER(W), ctypes.POINTER(I),
                                 ctypes.POINTER(W), ctypes.POINTER(W), ctypes.POINTER(D)]


class Attributes(ctypes.Structure):
    _fields_ = [('x', I), ('y', I), ('width', I), ('height', I), ('border_width', I), ('depth', I), ('visual', D),
                ('root', W), ('klass', I), ('bit_gravity', I), ('win_gravity', I), ('backing_store', I),
                ('backing_planes', W), ('backing_pixel', W), ('save_under', I), ('colormap', W),
                ('map_installed', I), ('map_state', I), ('all_event_masks', ctypes.c_long),
                ('your_event_mask', ctypes.c_long), ('do_not_propagate_mask', ctypes.c_long),
                ('override_redirect', I), ('screen', D)]


X.XGetWindowAttributes.argtypes = [D, W, ctypes.POINTER(Attributes)]


class Image(ctypes.Structure):
    _fields_ = [('width', I), ('height', I), ('xoffset', I), ('format', I), ('data', ctypes.POINTER(ctypes.c_ubyte)),
                ('byte_order', I), ('bitmap_unit', I), ('bitmap_bit_order', I), ('bitmap_pad', I), ('depth', I),
                ('bytes_per_line', I), ('bits_per_pixel', I)]


X.XGetImage.argtypes = [D, W, I, I, U, U, W, I]
X.XGetImage.restype = ctypes.POINTER(Image)
# XTest is how fill.py dismisses Studio's modal plugin-initialization dialog. It lives in libXtst,
# not libX11; keep it optional so a rootfs without XTest still runs the display helper.
try:
    XT = ctypes.CDLL('libXtst.so.6')
    XT.XTestFakeMotionEvent.argtypes = [D, I, I, I, U]
    XT.XTestFakeButtonEvent.argtypes = [D, U, I, U]
    XT.XTestFakeKeyEvent.argtypes = [D, U, I, U]
    XT.XTestFakeMotionEvent.restype = I
    XT.XTestFakeButtonEvent.restype = I
    XT.XTestFakeKeyEvent.restype = I
except OSError:
    XT = None

X.XKeysymToKeycode.argtypes = [D, ctypes.c_ulong]
X.XKeysymToKeycode.restype = U
X.XkbKeycodeToKeysym.argtypes = [D, ctypes.c_ubyte, I, I]
X.XkbKeycodeToKeysym.restype = ctypes.c_ulong

# Windows vanish between calls; Xlib's default error handler would exit.
_ignore = ctypes.CFUNCTYPE(I, D, D)(lambda d, e: 0)
X.XSetErrorHandler(_ignore)


class Window:
    __slots__ = ('id', 'name', 'cls', 'x', 'y', 'w', 'h', 'viewable', 'depth', 'popup')

    def geometry(self):
        return self.x, self.y, self.w, self.h


class Display:
    def __init__(self):
        self.d = X.XOpenDisplay(None)
        if not self.d:
            raise OSError('cannot open the X display')
        self.root = X.XDefaultRootWindow(self.d)
        self.wm_class = X.XInternAtom(self.d, b'WM_CLASS', 0)

    def close(self):
        if self.d:
            X.XCloseDisplay(self.d)
            self.d = None

    def size(self):
        r, x, y, w, h, b, depth = W(), I(), I(), U(), U(), U(), U()
        X.XGetGeometry(self.d, self.root, r, x, y, w, h, b, depth)
        return w.value, h.value

    def _children(self, win):
        r, parent, count = W(), W(), U()
        kids = ctypes.POINTER(W)()
        if not X.XQueryTree(self.d, win, r, parent, kids, count):
            return []
        out = list(kids[:count.value]) if kids else []
        if kids:
            X.XFree(kids)
        return out    # bottom to top

    def _name(self, win):
        p = ctypes.c_char_p()
        if X.XFetchName(self.d, win, ctypes.byref(p)) and p.value is not None:
            name = p.value.decode(errors='replace')
            X.XFree(p)
            return name
        return None

    def _class(self, win):
        kind, fmt, n, left, data = W(), I(), W(), W(), D()
        X.XGetWindowProperty(self.d, win, self.wm_class, 0, 256, 0, 0, kind, fmt, n, left, data)
        if not data.value:
            return ''
        value = ctypes.string_at(data, n.value).split(b'\0')[0].decode(errors='replace')
        X.XFree(data)
        return value

    def window(self, win, depth=0):
        a = Attributes()
        if not X.XGetWindowAttributes(self.d, win, ctypes.byref(a)):
            return None
        ax, ay, child = I(), I(), W()
        X.XTranslateCoordinates(self.d, win, self.root, 0, 0, ax, ay, child)
        out = Window()
        out.id, out.name, out.cls = win, self._name(win), self._class(win)
        out.x, out.y, out.w, out.h = ax.value, ay.value, a.width, a.height
        out.viewable, out.depth = a.map_state == 2, depth
        # Override-redirect: Qt's popups (menus, autocomplete, tooltips), not dialogs a window manager places.
        out.popup = bool(a.override_redirect)
        return out

    def tree(self):
        """Every window below the root, topmost first (as xwininfo -tree lists them), with depth."""
        out = []

        def walk(win, depth):
            for kid in reversed(self._children(win)):
                w = self.window(kid, depth)
                if w:
                    out.append(w)
                    walk(kid, depth + 1)
        walk(self.root, 1)
        return out

    def top_level(self):
        """The root's children only (depth 1), topmost first: one query instead of tree()'s walk of every window."""
        return [w for w in (self.window(k, 1) for k in reversed(self._children(self.root))) if w]

    def viewable(self, win):
        """Whether window WIN exists and is viewable (mapped, its ancestors too): asked of it alone, where a look
        through tree() queried every window on the screen (five round trips each) for one known id."""
        w = self.window(win)
        return bool(w and w.viewable)

    def name(self, win):
        return self._name(win)

    def click(self, x, y):
        if XT is None:
            return
        XT.XTestFakeMotionEvent(self.d, -1, int(x), int(y), 0)
        XT.XTestFakeButtonEvent(self.d, 1, 1, 0)
        XT.XTestFakeButtonEvent(self.d, 1, 0, 0)
        X.XFlush(self.d)

    def click_paced(self, x, y):
        """A click Studio's Qt widgets under Wine take: a small move, then press and release apart.
        (An instant move+press+release on the Client/Server tabs was ignored.)"""
        if XT is None:
            return
        import time
        self.press_at(x, y)
        time.sleep(0.09)
        self.release_at(x, y)

    def click_quick(self, x, y):
        """click_paced without its approach move: one move, press, a short hold, release (Qt under Wine ignored an
        instant press and release; 40 ms is enough for a plain button or list row)."""
        if XT is None:
            return
        import time
        XT.XTestFakeMotionEvent(self.d, -1, int(x), int(y), 0)
        X.XFlush(self.d)
        time.sleep(0.03)
        XT.XTestFakeButtonEvent(self.d, 1, 1, 0)
        X.XFlush(self.d)
        time.sleep(0.04)
        XT.XTestFakeButtonEvent(self.d, 1, 0, 0)
        X.XFlush(self.d)

    def press_at(self, x, y):
        """The left button pressed at X, Y, after a small move there (the first half of click_paced)."""
        if XT is None:
            return
        import time
        for px in (int(x) - 4, int(x)):
            XT.XTestFakeMotionEvent(self.d, -1, px, int(y), 0)
            X.XFlush(self.d)
            time.sleep(0.06)
        XT.XTestFakeButtonEvent(self.d, 1, 1, 0)
        X.XFlush(self.d)

    def release_at(self, x, y):
        """The left button let go at X, Y (moved there first, while held)."""
        if XT is None:
            return
        XT.XTestFakeMotionEvent(self.d, -1, int(x), int(y), 0)
        XT.XTestFakeButtonEvent(self.d, 1, 0, 0)
        X.XFlush(self.d)

    def press(self, keysym, shift=False, ctrl=False, alt=False):
        """Press and release a keysym (XK_F5 = 0xffc2), optionally with Ctrl, Alt and/or Shift held
        (Control_L, Alt_L, Shift_L; released in reverse order)."""
        if XT is None:
            return
        code = X.XKeysymToKeycode(self.d, keysym)
        if not code:
            return
        mods = [X.XKeysymToKeycode(self.d, sym) for sym, held in ((0xffe3, ctrl), (0xffe9, alt), (0xffe1, shift)) if held]
        mods = [m for m in mods if m]
        for m in mods:
            XT.XTestFakeKeyEvent(self.d, m, 1, 0)
        XT.XTestFakeKeyEvent(self.d, code, 1, 0)
        XT.XTestFakeKeyEvent(self.d, code, 0, 0)
        for m in reversed(mods):
            XT.XTestFakeKeyEvent(self.d, m, 0, 0)
        X.XFlush(self.d)

    def type_text(self, text):
        """Type plain ASCII (a file path into a Windows file dialog): a printable character's keysym is its
        code; Shift is held where the key's unshifted symbol is another (':' on ';', capitals)."""
        if XT is None:
            return
        shift = X.XKeysymToKeycode(self.d, 0xffe1)
        for ch in text:
            code = X.XKeysymToKeycode(self.d, ord(ch))
            if not code:
                continue
            shifted = X.XkbKeycodeToKeysym(self.d, code, 0, 0) != ord(ch)
            if shifted and shift:
                XT.XTestFakeKeyEvent(self.d, shift, 1, 0)
            XT.XTestFakeKeyEvent(self.d, code, 1, 0)
            XT.XTestFakeKeyEvent(self.d, code, 0, 0)
            if shifted and shift:
                XT.XTestFakeKeyEvent(self.d, shift, 0, 0)
            X.XFlush(self.d)

    def pixels(self, x, y, w, h):
        """The screen's pixels in that rectangle as rows of (r, g, b), or None (32-bit TrueColor only)."""
        img = X.XGetImage(self.d, self.root, int(x), int(y), int(w), int(h), 0xffffffff, 2)   # ZPixmap
        if not img:
            return None
        try:
            i = img.contents
            if i.bits_per_pixel != 32:
                return None
            raw = ctypes.string_at(i.data, i.bytes_per_line * i.height)
            return [[(raw[o + 2], raw[o + 1], raw[o]) for o in range(row * i.bytes_per_line, row * i.bytes_per_line + 4 * i.width, 4)]
                    for row in range(i.height)]
        finally:
            X.XFree(img.contents.data)
            X.XFree(img)

    def move(self, win, x, y):
        X.XMoveWindow(self.d, win, x, y)
        X.XFlush(self.d)

    def lower(self, win):
        X.XLowerWindow(self.d, win)
        X.XFlush(self.d)

    def raise_(self, win):
        X.XRaiseWindow(self.d, win)
        X.XFlush(self.d)

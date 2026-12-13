"""The few X calls fill.py needs, over one connection (ctypes, libX11).

Running xwininfo / xdotool for every look at the screen started several processes a second; Android 12+
counts an app's child processes and its phantom process killer then killed the X server itself. One
connection, kept open, starts none.
"""
import ctypes
import os
import socket
import struct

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
X.XUnmapWindow.argtypes = [D, W]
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


class MapEvent(ctypes.Structure):   # XMapEvent
    _fields_ = [('type', I), ('serial', ctypes.c_ulong), ('send_event', I), ('display', D), ('event', W),
                ('window', W), ('override_redirect', I)]


class Event(ctypes.Union):   # XEvent, as long as its longest member
    _fields_ = [('type', I), ('map', MapEvent), ('pad', ctypes.c_long * 24)]


SUBSTRUCTURE_NOTIFY, MAP_NOTIFY = 1 << 19, 19
X.XSelectInput.argtypes = [D, W, ctypes.c_long]
X.XNextEvent.argtypes = [D, ctypes.POINTER(Event)]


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


# Xlib normally waits for each child's attributes, geometry, title and children in
# turn. XCB can queue a whole level on the same connection before waiting. Xlib
# retains event ownership. Use checked replies so a disappearing window is local
# to that request. Keep the Xlib walk for images without the optional bridge.
try:
    _bridge = ctypes.CDLL('libX11-xcb.so.1')
    _bridge.XGetXCBConnection.argtypes = [D]
    _bridge.XGetXCBConnection.restype = D
    _xcb = ctypes.CDLL('libxcb.so.1')
    _free = ctypes.CDLL(None).free
    _free.argtypes = [D]
    _free.restype = None

    class _Cookie(ctypes.Structure):
        _fields_ = [('sequence', U)]

    def _request(name, *args):
        send = getattr(_xcb, 'xcb_' + name)
        send.argtypes, send.restype = [D, *args], _Cookie
        receive = getattr(_xcb, 'xcb_' + name + '_reply')
        receive.argtypes, receive.restype = [D, _Cookie, D], D
        return send, receive

    _attrs, _attrs_reply = _request('get_window_attributes', U)
    _geom, _geom_reply = _request('get_geometry', U)
    _query, _query_reply = _request('query_tree', U)
    _prop, _prop_reply = _request('get_property', ctypes.c_ubyte, U, U, U, U, U)
except (OSError, AttributeError):
    _bridge = None


def _property(connection, cookie):
    reply = _prop_reply(connection, cookie, None)
    if not reply:
        return None
    try:
        # xcb_get_property_reply_t: format, then value_len bytes for STRING.
        fmt, length = struct.unpack_from('=xB14xI', ctypes.string_at(reply, 20))
        if fmt == 8:
            return ctypes.string_at(reply + 32, length).split(b'\0', 1)[0].decode(errors='replace')
    finally:
        _free(reply)


def _children_reply(connection, cookie):
    reply = _query_reply(connection, cookie, None)
    if not reply:
        return ()
    try:
        count = ctypes.c_uint16.from_address(reply + 16).value
        return (U * count).from_address(reply + 32)[::-1]
    finally:
        _free(reply)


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
        # WM_CLASS by window id: Wine sets it once, before the window is mapped; tree() drops the ids that are gone.
        self.classes = {}
        self.batch = _bridge.XGetXCBConnection(self.d) if _bridge else None

    def close(self):
        if self.d:
            X.XCloseDisplay(self.d)
            self.d = None

    def window_shown(self):
        """Blocks until a top-level window is shown (a popup, a menu or tooltip, aside): its id. For a connection of
        its own: it asks for the root's events, which nothing else reads."""
        X.XSelectInput(self.d, self.root, SUBSTRUCTURE_NOTIFY)
        event = Event()
        while True:
            X.XNextEvent(self.d, ctypes.byref(event))
            if event.type == MAP_NOTIFY and not event.map.override_redirect:
                return event.map.window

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
        cached = self.classes.get(win)
        if cached:
            return cached
        kind, fmt, n, left, data = W(), I(), W(), W(), D()
        X.XGetWindowProperty(self.d, win, self.wm_class, 0, 256, 0, 0, kind, fmt, n, left, data)
        if not data.value:
            return ''
        value = ctypes.string_at(data, n.value).split(b'\0')[0].decode(errors='replace')
        X.XFree(data)
        if value:   # (not an empty one: it may not be set yet)
            self.classes[win] = value
        return value

    def window(self, win, depth=0, origin=None):
        """WIN's attributes. DEPTH 1 or an explicit ORIGIN (parent's root coordinates): no XTranslateCoordinates
        round trip. In a walk (DEPTH > 0) an unmapped window gets no name and only a class known from before:
        nothing looks for one by them (they are all asked for viewable ones), and its two round trips were most
        of a walk's (Wine keeps many hidden windows). Child windows (DEPTH > 1) carry no ICCCM WM_CLASS."""
        a = Attributes()
        if not X.XGetWindowAttributes(self.d, win, ctypes.byref(a)):
            return None
        if origin is not None:
            x, y = origin[0] + a.x + a.border_width, origin[1] + a.y + a.border_width
        elif depth == 1:
            x, y = a.x + a.border_width, a.y + a.border_width
        else:
            ax, ay, child = I(), I(), W()
            X.XTranslateCoordinates(self.d, win, self.root, 0, 0, ax, ay, child)
            x, y = ax.value, ay.value
        out = Window()
        if depth > 0 and a.map_state != 2:
            out.id, out.name, out.cls = win, None, self.classes.get(win, '') if depth == 1 else ''
        else:
            out.id, out.name = win, self._name(win)
            out.cls = '' if depth > 1 else self._class(win)
        out.x, out.y, out.w, out.h = x, y, a.width, a.height
        out.viewable, out.depth = a.map_state == 2, depth
        # Override-redirect: Qt's popups (menus, autocomplete, tooltips), not dialogs a window manager places.
        out.popup = bool(a.override_redirect)
        return out

    def _batch_windows(self, recurse):
        c = self.batch
        # Keep the original topmost-first, depth-first order for dialog selection.
        children = {}
        level = [(self.root, 0, 0, reversed(self._children(self.root)))]
        depth = 0
        while level:
            depth += 1
            pending = []
            for parent, ox, oy, ids in level:
                children[parent] = []
                for win in ids:
                    pending.append((parent, ox, oy, win, _attrs(c, win), _geom(c, win)))
            visible = []
            for parent, ox, oy, win, ac, gc in pending:
                a = _attrs_reply(c, ac, None)
                g = _geom_reply(c, gc, None)
                try:
                    if not a or not g:
                        continue
                    # map_state and override_redirect in xcb_get_window_attributes_reply_t,
                    # then relative x/y, width, height and border in xcb_get_geometry_reply_t.
                    mapped, popup = ctypes.string_at(a + 26, 2)
                    x, y, width, height, border = struct.unpack('=hhHHH', ctypes.string_at(g + 12, 10))
                finally:
                    _free(a)
                    _free(g)
                w = Window()
                w.id, w.depth, w.viewable, w.popup = win, depth, mapped == 2, bool(popup)
                w.x, w.y, w.w, w.h = ox + x + border, oy + y + border, width, height
                w.cls, w.name = self.classes.get(win, '') if depth == 1 else '', None
                children[parent].append(w)
                if w.viewable:
                    visible.append(w)
            # Only mapped windows need names and children. Atom 39 is XA_WM_NAME.
            details = [(w, _prop(c, 0, w.id, 39, 0, 0, 65536),
                        _prop(c, 0, w.id, self.wm_class, 0, 0, 256) if depth == 1 and not w.cls else None,
                        _query(c, w.id) if recurse else None) for w in visible]
            level = []
            for w, name, cls, query in details:
                w.name = _property(c, name)
                if cls is not None:
                    w.cls = _property(c, cls) or ''
                    if w.cls:
                        self.classes[w.id] = w.cls
                if query is not None:
                    ids = _children_reply(c, query)
                    if ids:
                        level.append((w.id, w.x, w.y, ids))

        out = []
        def flatten(parent):
            for w in children.get(parent, ()):
                out.append(w)
                if w.viewable:
                    flatten(w.id)
        flatten(self.root)
        return out

    def tree(self):
        """Every window below the root, topmost first (as xwininfo -tree lists them), with depth."""
        out = []

        def walk(win, depth, ox, oy):
            for kid in reversed(self._children(win)):
                w = self.window(kid, depth, (ox, oy))
                if w:
                    out.append(w)
                    if w.viewable:   # (an unmapped window's children are not on the screen either)
                        walk(kid, depth + 1, w.x, w.y)
        if getattr(self, 'batch', None):
            out = self._batch_windows(True)
        else:
            walk(self.root, 1, 0, 0)
        seen = {w.id for w in out}
        for gone in [k for k in self.classes if k not in seen]:
            del self.classes[gone]
        return out

    def top_level(self):
        """The root's children only (depth 1), topmost first: one query instead of tree()'s walk of every window."""
        if getattr(self, 'batch', None):
            return self._batch_windows(False)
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

    def key(self, keysym, down):
        """One key pressed (DOWN) or let go, nothing else (a modifier held across other input)."""
        if XT is None:
            return
        code = X.XKeysymToKeycode(self.d, keysym)
        if code:
            XT.XTestFakeKeyEvent(self.d, code, 1 if down else 0, 0)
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

    def unmap(self, win):
        X.XUnmapWindow(self.d, win)
        X.XFlush(self.d)

    def raise_(self, win):
        X.XRaiseWindow(self.d, win)
        X.XFlush(self.d)


class CompositeRedirect:
    """Enables Xorg CompositeRedirectAutomatic on the root window's subwindows via raw X11 wire protocol (no
    libXcomposite dependency). Each top-level window gets an offscreen backing pixmap composited by Xorg itself,
    so dragging floating windows in Desktop mode leaves zero black trails and generates zero Expose storms."""

    def __init__(self):
        self._sock = None
        self._active = False

    def set(self, enable):
        if enable and self._active and self._sock is not None:
            # Verify the X11 socket is still alive in case Xlorie restarted.
            try:
                data = self._sock.recv(1, socket.MSG_PEEK | socket.MSG_DONTWAIT)
                if not data:
                    self.close()
            except BlockingIOError:
                return
            except OSError:
                self.close()
        if enable == self._active:
            return
        if not enable:
            self.close()
            return
        self._active = self._open()

    def close(self):
        s, self._sock, self._active = self._sock, None, False
        if s is not None:
            try:
                s.close()
            except OSError:
                pass

    @staticmethod
    def _recv_exact(sock, n):
        buf = bytearray()
        while len(buf) < n:
            chunk = sock.recv(n - len(buf))
            if not chunk:
                raise OSError('short read')
            buf.extend(chunk)
        return bytes(buf)

    def _open(self):
        disp = os.environ.get('DISPLAY', ':0').split(':')[1].split('.')[0] if ':' in os.environ.get('DISPLAY', ':0') else '0'
        candidates = [os.path.join('/tmp/.X11-unix', 'X' + disp)]
        tmp = os.environ.get('TMPDIR')
        if tmp:
            candidates.insert(0, os.path.join(tmp, '.X11-unix', 'X' + disp))
        sock = None
        for path in candidates:
            if not os.path.exists(path):
                continue
            try:
                s = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
                s.settimeout(2.0)
                s.connect(path)
                sock = s
                break
            except OSError:
                try:
                    s.close()
                except OSError:
                    pass
        if sock is None:
            return False
        try:
            # 1. X11 little-endian connection setup (Xlorie runs with -ac, no auth needed)
            sock.sendall(struct.pack('<BxHHHHxx', ord('l'), 11, 0, 0, 0))
            hdr = self._recv_exact(sock, 8)
            if hdr[0] != 1:
                raise OSError('X11 setup refused')
            extra = struct.unpack_from('<H', hdr, 6)[0]
            body = self._recv_exact(sock, extra * 4)
            vendor_len = struct.unpack_from('<H', body, 16)[0]
            num_formats = body[21]
            screens_off = 32 + ((vendor_len + 3) & ~3) + num_formats * 8
            root = struct.unpack_from('<I', body, screens_off)[0]
            # 2. QueryExtension("Composite")
            sock.sendall(struct.pack('<BBHHxx', 98, 0, 5, 9) + b'Composite\x00\x00\x00')
            rep = self._recv_exact(sock, 32)
            if rep[0] != 1 or not rep[8]:
                raise OSError('Composite extension unavailable')
            major = rep[9]
            # 3. CompositeQueryVersion(0, 4)
            sock.sendall(struct.pack('<BBHII', major, 0, 3, 0, 4))
            rep = self._recv_exact(sock, 32)
            if rep[0] != 1:
                raise OSError('CompositeQueryVersion failed')
            # 4. CompositeRedirectSubwindows(root, CompositeRedirectAutomatic = 0) + GetInputFocus sync
            sock.sendall(struct.pack('<BBHIBxxx', major, 2, 3, root, 0) + struct.pack('<BBH', 43, 0, 1))
            rep = self._recv_exact(sock, 32)
            if rep[0] != 1:
                raise OSError('CompositeRedirectSubwindows failed')
            sock.settimeout(None)
            self._sock = sock
            return True
        except OSError:
            try:
                sock.close()
            except OSError:
                pass
            return False

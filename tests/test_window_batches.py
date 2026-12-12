"""Check the batched display walk against Xlib on a private X server."""
import ctypes
import os
from pathlib import Path
import shutil
import subprocess
import sys
import unittest
from unittest.mock import patch

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / 'studio/src/main/assets/scripts'))
import xlib


@unittest.skipUnless(shutil.which('Xvfb') and xlib._bridge, 'requires Xvfb and libX11-xcb')
class WindowBatchTests(unittest.TestCase):
    def setUp(self):
        server = subprocess.Popen(['Xvfb', '-displayfd', '1', '-screen', '0', '800x600x24'],
                                  stdout=subprocess.PIPE)
        self.addCleanup(server.stdout.close)
        self.addCleanup(server.wait)
        self.addCleanup(server.terminate)
        with patch.dict(os.environ, DISPLAY=':' + server.stdout.readline().decode().strip()):
            self.display = xlib.Display()
        self.addCleanup(self.display.close)
        self.assertTrue(self.display.batch)
        self.x = ctypes.CDLL('libX11.so.6')
        self.x.XCreateSimpleWindow.argtypes = [xlib.D, xlib.W, xlib.I, xlib.I, xlib.U, xlib.U,
                                               xlib.U, xlib.W, xlib.W]
        self.x.XCreateSimpleWindow.restype = xlib.W
        self.x.XStoreName.argtypes = [xlib.D, xlib.W, ctypes.c_char_p]
        self.x.XMapWindow.argtypes = self.x.XDestroyWindow.argtypes = [xlib.D, xlib.W]
        self.x.XChangeWindowAttributes.argtypes = [xlib.D, xlib.W, xlib.W, xlib.D]
        self.x.XSetClassHint.argtypes = [xlib.D, xlib.W, xlib.D]

    def window(self, parent, name, mapped=True, popup=False):
        d = self.display.d
        win = self.x.XCreateSimpleWindow(d, parent, 10, 5, 120, 70, 2, 0, 0)
        self.x.XStoreName(d, win, name)
        self.x.XSetClassHint(d, win, (ctypes.c_char_p * 2)(b'Studio', b'Studio'))
        if popup:
            # XSetWindowAttributes through override_redirect, with space for trailing fields.
            class Attrs(ctypes.Structure):
                _fields_ = [('pixmaps', xlib.W * 4), ('gravity_and_backing', xlib.I * 3),
                            ('planes', xlib.W * 2), ('save_under', xlib.I), ('masks', xlib.W * 2),
                            ('override_redirect', xlib.I), ('tail', xlib.W * 2)]
            self.x.XChangeWindowAttributes(d, win, 1 << 9, ctypes.byref(Attrs(override_redirect=1)))
        if mapped:
            self.x.XMapWindow(d, win)
        xlib.X.XSync(d, 0)
        return win

    def test_matches_xlib_order_geometry_visibility_and_titles(self):
        d = self.display
        base = self.window(d.root, b'base')
        hidden = self.window(d.root, b'hidden', mapped=False)
        self.window(hidden, b'not reached')
        menu = self.window(d.root, b'menu', popup=True)
        child = self.window(menu, b'child')
        for method in (d.tree, d.top_level):
            d.classes.clear()
            actual = method()
            with patch.object(d, 'batch', None):
                d.classes.clear()
                expected = method()
            for field in xlib.Window.__slots__:
                self.assertEqual([getattr(w, field) for w in actual], [getattr(w, field) for w in expected], field)
        tree = d.tree()
        self.assertEqual([w.id for w in tree], [menu, child, hidden, base])
        self.assertTrue(tree[0].popup)
        self.assertEqual(tree[1].geometry(), (24, 14, 120, 70))
        self.assertEqual(tree[0].cls, 'Studio')
        self.x.XStoreName(d.d, base, b'new title')
        xlib.X.XSync(d.d, 0)
        self.assertEqual(d.tree()[-1].name, 'new title')

    def test_window_destroyed_between_listing_and_reading(self):
        d = self.display
        survivor = self.window(d.root, b'survivor')
        gone = self.window(d.root, b'gone')
        d.tree()
        self.x.XDestroyWindow(d.d, gone)
        xlib.X.XSync(d.d, 0)
        with patch.object(d, '_children', return_value=[survivor, gone]):
            self.assertEqual([w.id for w in d.tree()], [survivor])
        self.assertNotIn(gone, d.classes)
        self.assertEqual(d.tree()[0].name, 'survivor')

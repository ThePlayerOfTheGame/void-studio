"""Desktop mode shows Studio's own title bar and menus (2026-12-31): in place, not movable, without its three buttons."""
from pathlib import Path
import re
import shutil
import subprocess
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[1]
MENU = (ROOT / 'tools/studiowin/studiomenu.c').read_text()
FILL = (ROOT / 'studio/src/main/assets/scripts/fill.py').read_text()

STUBS = r'''
#include <stdio.h>
#include <string.h>
typedef struct { int left, top, right, bottom; } RECT;
typedef struct { int x, y, cx, cy; unsigned flags; } WINDOWPOS;
enum { SWP_NOSIZE = 1, SWP_NOMOVE = 2 };
static int bar_on, bar_w, bar_h;
static void bar_frame(RECT *f) { f->left = -4; f->top = -34; f->right = f->bottom = 4; }
%s
static void ask(int x, int y, int cx, int cy, unsigned flags)
{
    WINDOWPOS p = {x, y, cx, cy, flags};
    bar_place(&p);
    printf("%%d %%d %%d %%d\n", p.x, p.y, p.cx, p.cy);
}
int main(void)
{
    ask(50, 60, 700, 500, 0);                /* no screen size known yet: left alone */
    ask(-4, -34, 1240, 936, 0);              /* studiowin: a 1232x898 screen */
    ask(200, 300, 0, 0, SWP_NOSIZE);         /* dragged */
    ask(200, 300, 700, 500, 0);              /* moved and resized */
    ask(0, 0, 1240, 1000, SWP_NOMOVE);       /* Studio's panels need more height */
    ask(-4, -34, 808, 638, 0);               /* the app's window made smaller: an 800x600 screen */
    return 0;
}
'''


class TitleBar(unittest.TestCase):
    @unittest.skipUnless(shutil.which('gcc'), 'needs a C compiler')
    def test_the_window_stays_with_its_bar_on_the_screen(self):
        place = re.search(r'static void bar_place\(WINDOWPOS \*p\)\n\{.*?\n\}\n', MENU, re.S)[0]
        with tempfile.TemporaryDirectory() as tmp:
            (Path(tmp) / 'bar.c').write_text(STUBS % place)
            subprocess.run(['gcc', '-o', tmp + '/bar', tmp + '/bar.c'], check=True)
            out = subprocess.run([tmp + '/bar'], capture_output=True, text=True, check=True).stdout.splitlines()
        self.assertEqual(out, ['50 60 700 500', '-4 -4 1240 906', '-4 -4 0 0', '-4 -4 1240 906', '0 0 1240 1000',
                               '-4 -4 808 608'])

    def test_its_buttons_stay_hidden_and_presses_on_it_do_nothing(self):
        self.assertIn('is_caption_buttons(m->hwnd) && IsWindowVisible(m->hwnd))\n        ShowWindow(m->hwnd, SW_HIDE);', MENU)
        self.assertIn('if (bar_press(msg, wp)) return 0;', MENU)

    def test_only_desktop_mode_asks_for_it(self):
        check = FILL.split('def menus_check():', 1)[1].split('\ndef ', 1)[0]
        desktop, mobile = check.split('        return\n', 1)
        self.assertIn("MENUS.ask('titlebar %d %d' % LAST_SCREEN[0])", desktop)
        self.assertIn("MENUS.ask('titlebar 0')", mobile)

    def test_the_dll_has_it(self):
        self.assertIn(b'titlebar ', (ROOT / 'studio/src/main/assets/scripts/studiomenu.dll').read_bytes())


if __name__ == '__main__':
    unittest.main()

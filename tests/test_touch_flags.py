"""The Wine compatibility fix changes release flags only, not contact IDs or moves."""
from pathlib import Path
import shutil
import subprocess
import tempfile
import unittest


ROOT = Path(__file__).resolve().parents[1]


class TouchFlagTests(unittest.TestCase):
    def test_release_flags_match_windows_contract(self):
        cc = shutil.which('cc')
        if not cc:
            self.skipTest('C compiler required')
        with tempfile.TemporaryDirectory() as folder:
            source = Path(folder) / 'flags.c'
            exe = Path(folder) / 'flags'
            source.write_text(r'''
#include <assert.h>
#include "touch_flags.h"
int main(void) {
    assert(!studio_touch_consumed(-1, 1));
    assert(!studio_touch_consumed(0, 0));
    assert(studio_touch_consumed(0, 1));
    assert(studio_touch_mouse_mode("") == 1);
    assert(studio_touch_mouse_mode("flags=on\n") == 1);
    assert(studio_touch_mouse_mode("mouse=off\nflags=on\n") == 0);
    assert(studio_touch_mouse_mode("mouse=window") == 1);
    assert(studio_touch_mouse_mode("mouse=global") == 2);
    assert(studio_touch_mouse_mode("mouse=sync") == 3);
    /* A message may be peeked repeatedly before it is consumed. Only the removal
     * advances pairing state; otherwise the real press was discarded as a duplicate. */
    for (int i = 0; i < 3; i++) {
        if (studio_touch_consumed(0, 0))
            studio_mouse_duplicate(1, 0x300, 0x0201, 100);
    }
    assert(studio_mouse_duplicate(1, 0x300, 0x0201, 100) == 0);
    assert(studio_mouse_duplicate(1, 0x300, 0x0201, 101) == 1);
    assert(studio_mouse_duplicate(1, 0x300, 0x0202, 200) == 0);
    assert(studio_mouse_duplicate(1, 0x300, 0x0202, 201) == 1);
    assert(studio_touch_flags(0x247, 0x2006) == 0x2002);
    assert(studio_touch_flags(0x24a, 0x2006) == 0x2002);
    assert(studio_touch_flags(0x247, 0x0016) == 0x0002);
    assert(studio_touch_flags(0x247, 0x0002) == 0x0002);
    assert(studio_touch_flags(0x246, 0x2007) == 0x2007);
    assert(studio_touch_flags(0x245, 0x2006) == 0x2006);
    assert(studio_touch_flags(0x0101, 0x0014) == 0x0014);

    /* mode 0 passes Wine's stream untouched */
    assert(studio_mouse_duplicate(0, 0x100, 0x0201, 1000) == 0);
    assert(studio_mouse_duplicate(0, 0x100, 0x0201, 1001) == 0);
    assert(studio_mouse_duplicate(0, 0x100, 0x0202, 1002) == 0);
    assert(studio_mouse_duplicate(0, 0x100, 0x0202, 1003) == 0);

    /* per window: every window keeps one outstanding press of its own */
    assert(studio_mouse_duplicate(1, 0x101, 0x0201, 2000) == 0);
    assert(studio_mouse_duplicate(1, 0x101, 0x0201, 2002) == 1);
    assert(studio_mouse_duplicate(1, 0x102, 0x0201, 2003) == 0);
    assert(studio_mouse_duplicate(1, 0x101, 0x0202, 2050) == 0);
    assert(studio_mouse_duplicate(1, 0x101, 0x0202, 2052) == 1);
    assert(studio_mouse_duplicate(1, 0x102, 0x0202, 2055) == 0);
    /* a release on a window that never pressed is dropped, but its next press still arrives */
    assert(studio_mouse_duplicate(1, 0x103, 0x0202, 2100) == 1);
    assert(studio_mouse_duplicate(1, 0x103, 0x0201, 2200) == 0);
    assert(studio_mouse_duplicate(1, 0x103, 0x0202, 2210) == 0);
    /* a real double click is press, release, double click, release */
    assert(studio_mouse_duplicate(1, 0x104, 0x0201, 3000) == 0);
    assert(studio_mouse_duplicate(1, 0x104, 0x0202, 3040) == 0);
    assert(studio_mouse_duplicate(1, 0x104, 0x0203, 3100) == 0);
    assert(studio_mouse_duplicate(1, 0x104, 0x0202, 3140) == 0);
    /* a lost release must not lock a window forever */
    assert(studio_mouse_duplicate(1, 0x105, 0x0201, 4000) == 0);
    assert(studio_mouse_duplicate(1, 0x105, 0x0201, 5600) == 0);
    assert(studio_mouse_duplicate(1, 0x105, 0x0202, 5620) == 0);
    /* cancel mode clears the record */
    assert(studio_mouse_duplicate(1, 0x106, 0x0201, 6000) == 0);
    assert(studio_mouse_duplicate(1, 0x106, 0x001f, 6010) == 0);
    assert(studio_mouse_duplicate(1, 0x106, 0x0201, 6020) == 0);
    assert(studio_mouse_duplicate(1, 0x106, 0x0202, 6030) == 0);
    /* global mode pairs across windows */
    assert(studio_mouse_duplicate(2, 0x107, 0x0201, 7000) == 0);
    assert(studio_mouse_duplicate(2, 0x108, 0x0201, 7002) == 1);
    assert(studio_mouse_duplicate(2, 0x107, 0x0202, 7050) == 0);
    assert(studio_mouse_duplicate(2, 0x108, 0x0202, 7052) == 1);
    /* Sync mode (the default): Wine reports two presses for a touch and Roblox ends one contact,
     * so the gesture owes one extra release. Every press must be matched, or contact state leaks. */
    assert(studio_mouse_release_debt(0x201, 0x0201, 9000) == 0);
    assert(studio_mouse_release_debt(0x201, 0x0201, 9002) == 0);
    assert(studio_mouse_release_debt(0x201, 0x0202, 9050) == 1);
    /* A balanced gesture owes nothing. */
    assert(studio_mouse_release_debt(0x202, 0x0201, 9100) == 0);
    assert(studio_mouse_release_debt(0x202, 0x0202, 9150) == 0);
    /* A lost release must not make later gestures owe anything. */
    assert(studio_mouse_release_debt(0x203, 0x0201, 9200) == 0);
    assert(studio_mouse_release_debt(0x203, 0x0201, 10800) == 0);
    assert(studio_mouse_release_debt(0x203, 0x0202, 10820) == 0);
    /* keys and pointer messages are never filtered, and never consume a window slot */
    assert(studio_mouse_duplicate(1, 0x109, 0x0100, 8000) == 0);
    assert(studio_mouse_duplicate(1, 0x109, 0x0245, 8010) == 0);
    return 0;
}
''')
            subprocess.run([cc, '-Wall', '-Wextra', '-Werror', '-I', str(ROOT / 'tools/studiowin'),
                            str(source), '-o', str(exe)], check=True, capture_output=True, timeout=20)
            subprocess.run([str(exe)], check=True, capture_output=True, timeout=5)

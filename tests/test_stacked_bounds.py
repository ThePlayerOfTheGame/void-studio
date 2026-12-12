"""Exercise the native geometry checks with Qt's inclusive rectangle coordinates."""
import json
from pathlib import Path
import shutil
import subprocess
import tempfile
import unittest

MENU = (Path(__file__).resolve().parents[1] / 'tools/studiowin/studiomenu.c').read_text()


class MergedPaneTests(unittest.TestCase):
    @unittest.skipUnless(shutil.which('cc'), 'needs a host C compiler')
    def test_short_children_and_hidden_panels(self):
        helpers = MENU[MENU.index('static int panel_bounds('):MENU.index('/* Whether WIDGET is ANCESTOR')]
        harness = r"""
#include <assert.h>
#include <stdio.h>
#include <string.h>
#define qtn_widget_of 1
#define qtn_widget(p) (p)
#define qt_query(p) (p)
#define VCALL(obj, method, type) read_rect
#define emit printf
static void read_rect(void *widget, int *out) { memcpy(out, widget, 4*sizeof(int)); }
""" + helpers + r"""
int main(void) {
    int a[4], b[4];
    /* POCO F1: Properties was visible at 342 x 91, but the pair stayed black. */
    int upper[] = {813, 50, 1154, 348}, lower[] = {813, 353, 1154, 443};
    assert(!panel_rect(lower, b));
    assert(stacked_bounds(upper, lower, a, b));
    emit_stack(a, b);
    upper[3] = 93;
    lower[1] = 98;
    assert(stacked_bounds(upper, lower, a, b));
    lower[3] = 141;
    assert(!stacked_bounds(upper, lower, a, b));
    lower[3] = 443;
    upper[3] = 49;
    assert(!stacked_bounds(upper, lower, a, b));
    assert(!stacked_bounds(lower, NULL, a, b));
}
"""
        with tempfile.TemporaryDirectory() as tmp:
            exe = Path(tmp) / 'bounds'
            subprocess.run(['cc', '-x', 'c', '-', '-o', exe], input=harness, text=True, check=True)
            answer = json.loads(subprocess.check_output([exe]))
        self.assertEqual(answer['rect'], [813, 50, 342, 394])
        self.assertEqual(answer['bottom'], [813, 353, 342, 91])
        self.assertTrue(answer['ok'] and answer['combined'])

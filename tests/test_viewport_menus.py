"""The Part, Insert Object, Material and Color menus and the notices, drawn by the app (ViewportMenus, PlaceNotice)."""
import http.client
import json
import re
import sys
import threading
import unittest
from http.server import ThreadingHTTPServer
from pathlib import Path
from tempfile import TemporaryDirectory
from unittest import mock

ROOT = Path(__file__).resolve().parents[1]
SCRIPTS = ROOT / 'studio/src/main/assets/scripts'
OVERLAY = ROOT / 'studio/src/main/java/player/studiodroid/overlay'
sys.path.insert(0, str(SCRIPTS))

import controlbridge  # noqa: E402
import fill  # noqa: E402


class PostedLists(unittest.TestCase):
    def test_the_plugin_may_post_them_over_its_stream(self):
        for path in ('/menus', '/menustate', '/notice', '/filemenu'):
            self.assertTrue(fill.WS_CALLS.fullmatch(path), path)
            self.assertIn(path, fill.POSTED)
        self.assertFalse(fill.WS_CALLS.fullmatch('/menus/../scriptdoc'))

    def test_the_app_reads_the_files_the_helper_writes(self):
        menus = (OVERLAY / 'ViewportMenus.java').read_text()
        notice = (OVERLAY / 'PlaceNotice.java').read_text()
        self.assertIn('"%s"' % Path(fill.POSTED['/menus']).name, menus)
        self.assertIn('"%s"' % Path(fill.POSTED['/menustate']).name, menus)
        self.assertIn('"%s"' % Path(fill.POSTED['/notice']).name, notice)

    def test_a_post_is_written_whole_and_rubbish_is_refused(self):
        handler = next(c for c in vars(fill).values() if isinstance(c, type) and hasattr(c, 'do_POST'))
        with TemporaryDirectory() as t:
            target = Path(t) / 'menus.json'
            server = ThreadingHTTPServer(('127.0.0.1', 0), handler)
            threading.Thread(target=server.serve_forever, daemon=True).start()
            try:
                with mock.patch.dict(fill.POSTED, {'/menus': str(target)}):
                    for body, status in ((json.dumps({'parts': ['Block']}), 204), ('{half', 400)):
                        conn = http.client.HTTPConnection('127.0.0.1', server.server_port, timeout=5)
                        conn.request('POST', '/menus', body)
                        self.assertEqual(conn.getresponse().status, status)
                        conn.close()
                self.assertEqual(json.loads(target.read_text()), {'parts': ['Block']})
            finally:
                server.shutdown()
                server.server_close()


class Picks(unittest.TestCase):
    def test_a_play_test_takes_encoded_picks_only(self):
        for cmd in ('act:pick part Corner%20Wedge', 'act:pick material Brick%7CMy%20%22bricks%22', 'act:pick undo'):
            self.assertIn(cmd, controlbridge.panel_call(cmd))
        for cmd in ('act:pick part Corner Wedge', 'act:pick insert x")', 'act:pick material Brick|a', 'act:pick part a\nb'):
            with self.assertRaises(ValueError):
                controlbridge.panel_call(cmd)

    def test_every_pick_the_app_sends_is_one_the_plugin_takes(self):
        luau = (SCRIPTS / 'StudioDroidTouch.luau').read_text()
        body = luau[luau.index('function menuPick(what)'):luau.index('function ribbonAct(name)')]
        taken = set(re.findall(r'kind == "(\w+)"', body))
        java = (OVERLAY / 'ViewportMenus.java').read_text()
        sent = set(re.findall(r'pick\((?:menu\.)?h\.activity, "(\w+)"', java)) | {'state', 'undo'}
        self.assertEqual(sent, taken)

    def test_a_play_client_can_post_nothing_else_through_the_server(self):
        luau = (SCRIPTS / 'StudioDroidTouch.luau').read_text()
        relay = luau[luau.index('elseif kind == "post"'):luau.index('sendPlayWs("http 1 " .. payload)')]
        self.assertEqual(re.findall(r'"(/\w+)\\n"', relay), ['/menustate', '/notice'])
        for path in re.findall(r'"(/\w+)\\n"', relay):
            self.assertEqual(len(path) + 1, int(re.search(r'sub\(1, (\d+)\) == "%s' % path, relay).group(1)))

    def test_the_app_keeps_no_3d_previews_of_the_materials(self):
        luau = (SCRIPTS / 'StudioDroidTouch.luau').read_text()
        prep = luau[luau.index('task.delay(15, function()'):]
        self.assertLess(prep.index('if appMobile then return end'), prep.index('"materialprep"'))


if __name__ == '__main__':
    unittest.main()

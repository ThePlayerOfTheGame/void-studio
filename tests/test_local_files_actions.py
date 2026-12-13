"""Tests for local file selection actions (delete, duplicate, rename) in places.py and PlacesActivity."""
import errno
import os
import pathlib
import sys
import tempfile
import unittest
from unittest import mock

REPO = pathlib.Path(__file__).resolve().parent.parent
SCRIPTS = REPO / 'studio' / 'src' / 'main' / 'assets' / 'scripts'
PLACES_JAVA = REPO / 'studio' / 'src' / 'main' / 'java' / 'player' / 'studiodroid' / 'places' / 'PlacesActivity.java'

if str(SCRIPTS) not in sys.path:
    sys.path.insert(0, str(SCRIPTS))
import places


class LocalFileOpsTests(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.orig_prefix = places.PREFIX
        self.orig_user = places.USER
        self.orig_reg = places.REG
        self.orig_imports = places.IMPORTS_DIR
        self.orig_user_id = places.USER_ID

        places.PREFIX = os.path.join(self.tmp.name, 'prefix')
        places.USER = 'user'
        places.REG = os.path.join(places.PREFIX, 'user.reg')
        places.IMPORTS_DIR = os.path.join(self.tmp.name, 'imports')
        places.USER_ID = None
        self.places_dir = os.path.join(places.PREFIX, 'drive_c', 'users', 'user', 'Documents', 'Places')
        os.makedirs(self.places_dir, exist_ok=True)
        os.makedirs(places.IMPORTS_DIR, exist_ok=True)

    def tearDown(self):
        places.PREFIX = self.orig_prefix
        places.USER = self.orig_user
        places.REG = self.orig_reg
        places.IMPORTS_DIR = self.orig_imports
        places.USER_ID = self.orig_user_id
        self.tmp.cleanup()

    def _make_place(self, name, content=b'<roblox version="4"/>', imported=False):
        folder = places.IMPORTS_DIR if imported else self.places_dir
        unix = os.path.join(folder, name)
        with open(unix, 'wb') as f:
            f.write(content)
        win = unix if imported else 'C:/users/user/Documents/Places/' + name
        return unix, win

    def test_delete_single_and_multiple_and_rejects_non_place(self):
        u1, w1 = self._make_place('Alpha.rbxlx')
        u2, w2 = self._make_place('1700000000000-Beta.rbxl', imported=True)
        u3, _ = self._make_place('Keep.rbxl')
        txt = os.path.join(self.places_dir, 'notes.txt')
        with open(txt, 'w') as f:
            f.write('keep')

        res = places.delete_local_files([w1, w2])
        self.assertTrue(res['ok'])
        self.assertEqual(res['deleted'], 2)
        self.assertFalse(os.path.exists(u1))
        self.assertFalse(os.path.exists(u2))
        self.assertTrue(os.path.exists(u3))
        self.assertEqual([f['name'] for f in res['files']], ['Keep'])

        bad = places.delete_local_files(['C:/users/user/Documents/Places/notes.txt'])
        self.assertFalse(bad['ok'])
        self.assertEqual(bad['deleted'], 0)
        self.assertTrue(os.path.exists(txt))

    def test_duplicate_increments_suffix_and_cleans_import_prefix(self):
        _, w1 = self._make_place('Baseplate.rbxlx', b'<roblox>one</roblox>')
        _, w2 = self._make_place('1700000000000-HappyHome.rbxl', b'<roblox>two</roblox>', imported=True)

        res1 = places.duplicate_local_files([w1, w2])
        self.assertTrue(res1['ok'])
        self.assertEqual(res1['created'], ['Baseplate Copy', 'HappyHome Copy'])
        with open(os.path.join(self.places_dir, 'Baseplate Copy.rbxlx'), 'rb') as f:
            self.assertEqual(f.read(), b'<roblox>one</roblox>')
        with open(os.path.join(places.IMPORTS_DIR, 'HappyHome Copy.rbxl'), 'rb') as f:
            self.assertEqual(f.read(), b'<roblox>two</roblox>')

        res2 = places.duplicate_local_files([w1])
        self.assertTrue(res2['ok'])
        self.assertEqual(res2['created'], ['Baseplate Copy 2'])
        self.assertTrue(os.path.exists(os.path.join(self.places_dir, 'Baseplate Copy 2.rbxlx')))

    def test_rename_preserves_extension_and_validates_name(self):
        u1, w1 = self._make_place('Place1.rbxlx', b'<roblox>a</roblox>')
        self._make_place('Taken.rbxlx', b'<roblox>b</roblox>')

        # Rejects invalid names and collisions.
        self.assertFalse(places.rename_local_file(w1, '   ')['ok'])
        self.assertFalse(places.rename_local_file(w1, 'bad/name')['ok'])
        self.assertFalse(places.rename_local_file(w1, 'Taken')['ok'])
        self.assertTrue(os.path.exists(u1))

        # Strips redundant extension and keeps original extension.
        res = places.rename_local_file(w1, 'MyGame.rbxlx')
        self.assertTrue(res['ok'])
        self.assertEqual(res['name'], 'MyGame')
        self.assertFalse(os.path.exists(u1))
        renamed = os.path.join(self.places_dir, 'MyGame.rbxlx')
        self.assertTrue(os.path.exists(renamed))
        self.assertIn('MyGame', [f['name'] for f in res['files']])

    def test_duplicate_partial_write_disk_full_cleans_up_without_publishing(self):
        _, w1 = self._make_place('BigPlace.rbxl', b'<roblox>full-place-data</roblox>')
        seen_dst = []

        def partial_then_enospc(src, dst):
            seen_dst.append(dst)
            with open(dst, 'wb') as out:
                out.write(b'<roblox>partial')
            raise OSError(errno.ENOSPC, os.strerror(errno.ENOSPC))

        with mock.patch.object(places.shutil, 'copyfile', side_effect=partial_then_enospc):
            res = places.duplicate_local_files([w1])

        self.assertFalse(res['ok'])
        self.assertEqual(res['created'], [])
        self.assertEqual(len(res['errors']), 1)
        self.assertIn('BigPlace.rbxl', res['errors'][0])
        self.assertEqual(len(seen_dst), 1)
        self.assertFalse(seen_dst[0].lower().endswith(('.rbxl', '.rbxlx')))
        self.assertFalse(os.path.exists(seen_dst[0]))
        self.assertFalse(os.path.exists(os.path.join(self.places_dir, 'BigPlace Copy.rbxl')))
        self.assertEqual(os.listdir(self.places_dir), ['BigPlace.rbxl'])
        self.assertEqual([f['name'] for f in res['files']], ['BigPlace'])

    def test_duplicate_avoids_overwriting_existing_file_on_race(self):
        _, w1 = self._make_place('Baseplate.rbxlx', b'<roblox>orig</roblox>')
        raced = os.path.join(self.places_dir, 'Baseplate Copy.rbxlx')
        real_link = places.os.link
        created_racer = {'done': False}

        def racing_link(src, dst):
            if not created_racer['done'] and dst == raced:
                created_racer['done'] = True
                with open(raced, 'wb') as f:
                    f.write(b'<roblox>existing</roblox>')
            return real_link(src, dst)

        with mock.patch.object(places.os, 'link', side_effect=racing_link):
            res = places.duplicate_local_files([w1])

        self.assertTrue(res['ok'])
        self.assertEqual(res['created'], ['Baseplate Copy 2'])
        with open(raced, 'rb') as f:
            self.assertEqual(f.read(), b'<roblox>existing</roblox>')
        with open(os.path.join(self.places_dir, 'Baseplate Copy 2.rbxlx'), 'rb') as f:
            self.assertEqual(f.read(), b'<roblox>orig</roblox>')
        self.assertEqual(
            sorted(os.listdir(self.places_dir)),
            ['Baseplate Copy 2.rbxlx', 'Baseplate Copy.rbxlx', 'Baseplate.rbxlx'],
        )

    def test_recent_place_outside_managed_dirs_stays_visible_after_duplicate_and_rename(self):
        places.USER_ID = 42
        custom_dir = os.path.join(places.PREFIX, 'drive_c', 'users', 'user', 'Desktop', 'Projects')
        os.makedirs(custom_dir, exist_ok=True)
        orig_unix = os.path.join(custom_dir, 'Outside.rbxl')
        with open(orig_unix, 'wb') as f:
            f.write(b'<roblox>outside</roblox>')
        orig_win = 'C:\\users\\user\\Desktop\\Projects\\Outside.rbxl'
        with open(places.REG, 'w', encoding='utf-8') as f:
            f.write(
                '[Software\\\\Roblox\\\\RobloxStudio\\\\42rbxRecentFiles_v1] 1700000000\n'
                '"0name"="C:\\\\users\\\\user\\\\Desktop\\\\Projects\\\\Outside.rbxl"\n'
            )

        initial = places.local_files(places.registry())
        self.assertEqual([item['name'] for item in initial], ['Outside'])

        dup = places.duplicate_local_files([orig_win])
        self.assertTrue(dup['ok'])
        self.assertEqual(dup['created'], ['Outside Copy'])
        dup_unix = os.path.join(custom_dir, 'Outside Copy.rbxl')
        self.assertTrue(os.path.isfile(dup_unix))
        self.assertEqual(os.listdir(self.places_dir), [])
        self.assertEqual(os.listdir(places.IMPORTS_DIR), [])
        self.assertEqual(sorted(item['name'] for item in dup['files']), ['Outside', 'Outside Copy'])

        ren = places.rename_local_file(orig_win, 'RenamedOutside')
        self.assertTrue(ren['ok'])
        self.assertEqual(ren['name'], 'RenamedOutside')
        ren_unix = os.path.join(custom_dir, 'RenamedOutside.rbxl')
        self.assertTrue(os.path.isfile(ren_unix))
        self.assertFalse(os.path.exists(orig_unix))
        self.assertEqual(os.listdir(self.places_dir), [])
        self.assertEqual(os.listdir(places.IMPORTS_DIR), [])
        self.assertEqual(sorted(item['name'] for item in ren['files']), ['Outside Copy', 'RenamedOutside'])

        # Refresh: still listed with their original Desktop\Projects folder preserved.
        refreshed = {item['name']: item['file'] for item in places.local_files(places.registry())}
        self.assertEqual(refreshed, {
            'Outside Copy': 'C:\\users\\user\\Desktop\\Projects\\Outside Copy.rbxl',
            'RenamedOutside': 'C:\\users\\user\\Desktop\\Projects\\RenamedOutside.rbxl',
        })

        # Restart (fresh lookup, even without recent_files from USER_ID): still visible on disk.
        places.USER_ID = None
        restarted_offline = {item['name']: item['file'] for item in places.local_files(places.registry())}
        self.assertEqual(restarted_offline, refreshed)

        places.USER_ID = 42
        restarted_online = {item['name']: item['file'] for item in places.local_files(places.registry())}
        self.assertEqual(restarted_online, refreshed)

        # Deleting a tracked external file removes it cleanly too.
        deleted = places.delete_local_files([refreshed['Outside Copy']])
        self.assertTrue(deleted['ok'])
        self.assertEqual([item['name'] for item in deleted['files']], ['RenamedOutside'])
        self.assertEqual([item['name'] for item in places.local_files(places.registry())], ['RenamedOutside'])


class PlacesActivitySelectionWiringTests(unittest.TestCase):
    def test_selection_ui_and_actions_wired(self):
        src = PLACES_JAVA.read_text(encoding='utf-8')
        for token in (
            'setOnLongClickListener',
            'enterFileSelection',
            'toggleSelectAllFiles',
            'Select All',
            'Deselect All',
            'promptRenameSelected',
            'duplicateSelected',
            'confirmDeleteSelected',
            'runBatchFileOp("delete"',
            'runBatchFileOp("duplicate"',
            'runRenameFileOp',
            'exitFileSelection()',
        ):
            self.assertIn(token, src)

    def test_mixed_batch_feedback_covers_both_delete_and_duplicate(self):
        src = PLACES_JAVA.read_text(encoding='utf-8')
        self.assertIn('batchFileOpMessage', src)
        self.assertNotIn('out.optInt("deleted", 0) > 0', src)
        self.assertIn('"Deleted "', src)
        self.assertIn('"Duplicated "', src)
        self.assertIn('" failed"', src)


if __name__ == '__main__':
    unittest.main()

import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
OVERLAY = (ROOT / 'studio/src/main/java/player/studiodroid/overlay/MobileOverlay.java').read_text()


class FileMenuDirectExitTests(unittest.TestCase):
    """Tapping File > Exit / Close Place must not stall behind the Luau plugin's /plugincmd poll."""

    def test_show_file_menu_dispatches_direct_actions(self):
        start = OVERLAY.index('private static void showFileMenu(')
        end = OVERLAY.index('private static String directFileMenuRequest(', start)
        body = OVERLAY[start:end]
        self.assertIn('directFileMenuRequest(item)', body)
        self.assertIn('dispatchRequest(activity, directAction)', body)

    def test_direct_file_menu_request_covers_exit_and_close_place(self):
        start = OVERLAY.index('private static String directFileMenuRequest(')
        end = OVERLAY.index('private static boolean isCloudOnlyFileItem(', start)
        body = OVERLAY[start:end]
        for label in ('"Exit"', '"Close Place"', '"Desktop mode"', '"New"',
                      '"Open from File"', '"Open from Roblox"', '"Recent"',
                      '"Import"', '"Import Model or Script"', '"Open Auto Saves"'):
            self.assertIn(label, body)
        self.assertIn('return "closeplace";', body)

    def test_dispatch_request_handles_closeplace(self):
        start = OVERLAY.index('private static void dispatchRequest(')
        end = OVERLAY.index('private static void addCover(', start)
        body = OVERLAY[start:end]
        self.assertIn('"closeplace".equals(action)', body)
        self.assertIn('RuntimeService.ACTION_CLOSE_PLACE', body)


if __name__ == '__main__':
    unittest.main()

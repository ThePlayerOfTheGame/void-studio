"""A turned phone: a still of the 3D view covers it until Studio has drawn its new one, and a pane's loading mark stays
until the screen under it is drawn (POCO, 2026-12-14: black strips and whole black views while Studio caught up)."""
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
BASE = ROOT / 'studio/src/main/java/player/studiodroid/overlay'
OVERLAY = (BASE / 'MobileOverlay.java').read_text()
COVER = (BASE / 'TurnCover.java').read_text()


def method(source, signature):
    return source.split(signature, 1)[1].split('\n    }', 1)[0]


class TurnCoverTests(unittest.TestCase):
    def test_still_is_taken_from_the_new_orientation_of_the_change(self):
        # The activity's resources still report the old orientation in this callback: asked there, every turn read
        # as no turn and the still was never taken.
        self.assertIn('keepForTurn(config.orientation == android.content.res.Configuration.ORIENTATION_LANDSCAPE);',
                      OVERLAY)
        keep = method(OVERLAY, 'private static void keepForTurn(boolean toWide) {')
        self.assertIn('view.getWidth() > view.getHeight() == toWide) return;', keep)
        self.assertNotIn('wideBars(', keep)

    def test_still_stays_until_the_new_view_size_is_in(self):
        # A timeout on "no new size yet" took it off 53 ms before Studio's new size arrived, mid-black.
        self.assertIn('if (area == null || !reshaped || now - changed < SETTLED_MS) {', COVER)
        self.assertNotIn('UNCHANGED_MS', COVER)
        self.assertIn('if (now - started >= MOST_MS) {', COVER)   # (never left up for good)

    def test_copy_that_arrives_after_the_new_layout_still_covers(self):
        # PixelCopy answers later than the layout is put up on a slower device: no cover appeared at all.
        self.assertIn('if (lorie == null || (kept == null && !copying)) return;', COVER)
        callback = method(COVER, 'static void keep(LorieView lorie, Handler main) {')
        self.assertIn('kept = frame;\n                cover();', callback)
        self.assertIn('if (view == null || still != null || kept == null || room == null) return;', COVER)

    def test_the_whole_room_of_the_view_is_covered(self):
        # A tablet held upright is shown the old wide picture across the top of its room: covered only there, the
        # rest of the room stayed dark for seconds.
        self.assertIn('TurnCover.shows(viewArea, dst, crop);', OVERLAY)
        self.assertIn('still.setBounds(room);', COVER)
        self.assertNotIn('still.setBounds(area);', COVER)

    def test_only_a_drawn_view_uncovers(self):
        tick = COVER.split('private static final Runnable TICK', 1)[1].split('\n    };', 1)[0]
        self.assertIn('drawn(view, area, handler, ok -> {', tick)

    def test_still_goes_when_the_view_does_or_a_finger_wants_it(self):
        self.assertIn('TurnCover.hidden();', OVERLAY)
        self.assertIn('TurnCover.clear();   // (a finger on a just-turned screen wants the live view, not its still)',
                      OVERLAY)

    def test_loading_mark_waits_for_the_panel_to_be_drawn(self):
        loader = OVERLAY.split('private static final class PanelLoader {', 1)[1].split('\n    }\n\n    private', 1)[0]
        self.assertIn('TurnCover.drawn(under, covers, handler, ok -> {', loader)
        self.assertIn('waited > most', loader)   # (a place that really is black still loses its mark)
        self.assertIn('new PanelLoader(5000)', OVERLAY)


if __name__ == '__main__':
    unittest.main()

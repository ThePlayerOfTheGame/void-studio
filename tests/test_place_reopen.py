"""Team Create reload after Publish: the app keeps the place's cover instead of going to its place picker."""
import os
import sys
import tempfile
import unittest
from unittest import mock

sys.path.insert(0, os.path.join(os.path.dirname(__file__), '..', 'studio', 'src', 'main', 'assets', 'scripts'))
import studiolog  # noqa: E402

# Lines from the POCO's Studio log as the place came back as a Team Create session (2026-11-29).
RELOAD = (b'2026-11-29T22:03:21.017Z,234.0,018c,6,Info [FLog::WaypointTelemetry] ClosePlaceEnd (waypoint #2)\n'
          b'2026-11-29T22:03:22.532Z,235.5,0190,6,Info [FLog::StudioKeyEvents] team create connect (matchmaker start)\n')


class PlaceReopenTests(unittest.TestCase):
    def poll(self, data):
        with tempfile.TemporaryDirectory() as logs:
            path = os.path.join(logs, '0.748_Studio_1_last.log')
            with open(path, 'wb') as f:
                f.write(b'')
            log = studiolog.StudioLog()
            with mock.patch.object(studiolog, 'LOGS', logs):
                log.poll()   # the first read of a log keeps only state, never actions
                with open(path, 'ab') as f:
                    f.write(data)
                return log.poll()

    def test_team_create_reload_is_a_place_opening(self):
        self.assertIn(b'placeopen', self.poll(RELOAD))

    def test_open_place_state_is_a_place_opening(self):
        self.assertIn(b'placeopen', self.poll(b'[telemetryLog] State: OpenPlaceInitialization\n'))

    def test_publish_as_names_the_new_universe(self):
        line = (b'2026-11-29T22:19:24.014Z,160.0,002c,6 [FLog::Output] PublishToDifferentGame srcPlaceId=0, '
                b'dstPlaceId=137018606761112, srcUniverse=0, dstUniverse=10779887707\n'
                b'[telemetryLog] universeid_fromcontext: 0\n')
        self.assertIn(b'universe 10779887707', self.poll(line))

    def test_manage_audience_panel_is_reported(self):
        line = (b'2026-11-29T23:17:03.773Z,65.7,002c,6,Warning [FLog::StudioPluginRelay] PluginQWidgetRelay::onResizeEvent: '
                b'edit_builtin_PublishPlaceAs.rbxm_PublishStatus - Failed Empty\n')
        self.assertIn(b'audiencepanel', self.poll(line))

    def test_zero_universe_is_ignored(self):
        self.assertFalse([e for e in self.poll(b'[telemetryLog] universeid: 0\n') if e.startswith(b'universe')])

    def test_close_place_alone_is_not(self):
        self.assertNotIn(b'placeopen', self.poll(RELOAD.splitlines(True)[0]))


if __name__ == '__main__':
    unittest.main()

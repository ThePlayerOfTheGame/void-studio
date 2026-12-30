"""Tests for viewport screenshot/recording, File > Import into Script, AI agent cursor prompt context,
and the 1:1 mobile/keyboard Command Bar."""
import io
import json
import pathlib
import sys
import threading
import types
import unittest
from unittest.mock import patch

ROOT = pathlib.Path(__file__).resolve().parents[1]
SCRIPTS = ROOT / 'studio/src/main/assets/scripts'
JAVA = ROOT / 'studio/src/main/java/player/studiodroid'
LORIE = ROOT / 'lorie/src/main/java/com/termux/x11'

sys.path.insert(0, str(SCRIPTS))
import appcommands  # noqa: E402
import fill  # noqa: E402


class TestPluginCommands(unittest.TestCase):
    def test_new_commands_forwarded_to_plugin(self):
        self.assertTrue(appcommands.plugin_command('pastescript'))
        self.assertTrue(appcommands.plugin_command('cmdbar'))


class TestImportIntoScript(unittest.TestCase):
    def test_menu_and_handlers_wired(self):
        luau = (SCRIPTS / 'StudioDroidTouch.luau').read_text()
        self.assertIn('fileItem("Import into Script", "importscript")', luau)
        self.assertIn('elseif cmd == "pastescript" then', luau)
        self.assertIn('doc:EditTextAsync(text', luau)

        overlay = (JAVA / 'overlay/MobileOverlay.java').read_text()
        self.assertIn('case "Import into Script":', overlay)
        self.assertIn('"importscript".equals(action)', overlay)

        picker = (JAVA / 'places/FilePickerActivity.java').read_text()
        self.assertIn('"importscript".equals(action)', picker)
        self.assertIn('http://127.0.0.1:8791/pastescript', picker)


class TestCommandBar(unittest.TestCase):
    def test_command_bar_wiring_and_keyboard_support(self):
        cb = (JAVA / 'overlay/CommandBar.java').read_text()
        for snippet in (
            'Run a command',
            'KEYCODE_GRAVE',
            'KEYCODE_ENTER',
            'isShiftPressed()',
            'KEYCODE_DPAD_UP',
            'KEYCODE_DPAD_DOWN',
            'KEYCODE_TAB',
            'KEYCODE_ESCAPE',
            'http://127.0.0.1:8791/cmdbar',
        ):
            self.assertIn(snippet, cb)

        luau = (SCRIPTS / 'StudioDroidTouch.luau').read_text()
        self.assertIn('elseif cmd == "cmdbar" then', luau)
        self.assertIn('loadstring(code, "=CommandBar")', luau)
        self.assertIn('TryBeginRecording("Command Bar")', luau)

        main = (LORIE / 'MainActivity.java').read_text()
        self.assertIn('public static java.util.function.Predicate<KeyEvent> keyHook;', main)
        self.assertIn('focused instanceof EditText', main)

        overlay = (JAVA / 'overlay/MobileOverlay.java').read_text()
        self.assertIn('CommandBar.attach(activity, frame)', overlay)
        self.assertIn('CommandBar.heightPx(activity)', overlay)
        self.assertIn('CommandBar.showOrHide(activity)', overlay)


    def test_code_editor_and_import_button(self):
        cb = (JAVA / 'overlay/CommandBar.java').read_text()
        for snippet in ('setHorizontallyScrolling(true)', 'layout.getLineBaseline(i)', 'FLAG_SOFT_KEYBOARD',
                        '"importcommand"', 'public static void importText(', 'LuauColors.apply('):
            self.assertIn(snippet, cb)
        # Lines past the first are drawn over the view: a changing height would resize Studio's screen.
        self.assertIn('return dp(ctx, BAR_DP);', cb)
        self.assertIn('MAX_BYTES = 256 * 1024', cb)
        self.assertIn('length <= 256 * 1024', (SCRIPTS / 'fill.py').read_text())
        picker = (JAVA / 'places/FilePickerActivity.java').read_text()
        self.assertIn('"importcommand".equals(action)', picker)


class TestViewportCapture(unittest.TestCase):
    def test_capture_and_recording_wired(self):
        vc = (JAVA / 'overlay/ViewportCapture.java').read_text()
        for snippet in (
            'PixelCopy.request',
            'MediaCodec.createEncoderByType',
            'MediaMuxer',
            'Pictures/',
            'Movies/',
            'alignedSize',
        ):
            self.assertIn(snippet, vc)

        overlay = (JAVA / 'overlay/MobileOverlay.java').read_text()
        self.assertIn('ViewportCapture.screenshot(activity)', overlay)
        self.assertIn('ViewportCapture.toggleRecording(activity)', overlay)

    def test_time_and_stop_are_in_the_record_button(self):
        vc = (JAVA / 'overlay/ViewportCapture.java').read_text()
        self.assertNotIn('recPill', vc)
        overlay = (JAVA / 'overlay/MobileOverlay.java').read_text()
        self.assertIn('"Stop " + ViewportCapture.elapsed()', overlay)

    def test_recording_shows_its_border_and_keeps_the_picture_shape(self):
        vc = (JAVA / 'overlay/ViewportCapture.java').read_text()
        self.assertIn('around.follow(rect)', vc)
        self.assertIn('fitted(target.getWidth(), target.getHeight(), encW, encH)', vc)
        self.assertNotIn('new Rect(0, 0, encW, encH)', vc)
        self.assertIn('settled(view, rect)', vc)
        self.assertIn('settled(view, after)', vc)
        self.assertIn('TurnCover.up()', vc)
        overlay = (JAVA / 'overlay/MobileOverlay.java').read_text()
        # The bars rebuilt (a theme change) must not end a recording.
        body = overlay.split('private static void removeChrome() {')[1].split('\n    }\n')[0]
        self.assertIn('ViewportCapture.chromeRemoved()', body)
        self.assertNotIn('ViewportCapture.detach', body)

    def test_what_is_saved_is_what_is_seen(self):
        capture = (JAVA / 'overlay/ViewportCapture.java').read_text()
        rect = capture[capture.index('static Rect viewportRect('):capture.index('static void screenshot(')]
        self.assertIn('MobileOverlay.belowStrip(view, out.top)', rect)   # not the part under the document tabs

    def test_command_bar_text_is_as_large_as_outputs(self):
        overlay = (JAVA / 'overlay/MobileOverlay.java').read_text()
        bar = (JAVA / 'overlay/CommandBar.java').read_text()
        self.assertIn('CommandBar.matchOutput(px * scale, Math.round(px * 0.6f) * scale)', overlay)
        field = bar[bar.index('CodeField(Context ctx) {'):bar.index('void setColors(')]
        self.assertIn('COMPLEX_UNIT_PX', field)   # (sp would follow the phone's font size, which Output doesn't)
        self.assertNotIn('setTextSize(13)', field)

    def test_command_bar_lies_between_the_side_rails(self):
        self.assertIn('activity.getImeHeight(), railW(activity), visible)', (JAVA / 'overlay/MobileOverlay.java').read_text())
        self.assertIn('lp.leftMargin = lp.rightMargin = railPx;', (JAVA / 'overlay/CommandBar.java').read_text())

    def test_voice_button_stays_off_the_command_bar(self):
        overlay = (JAVA / 'overlay/MobileOverlay.java').read_text()
        sync = overlay[overlay.index('private static void syncVoiceButton('):]
        self.assertLess(sync.index('CommandBar.top('), sync.index('placeNativePanel(activity, frame, voiceView, room)'))
        self.assertIn('MobileOverlay.commandBarMoved(activity)', (JAVA / 'overlay/CommandBar.java').read_text())

    def test_roblox_assistant_leaves_the_command_bar_and_recording_alone(self):
        overlay = (JAVA / 'overlay/MobileOverlay.java').read_text()
        body = overlay.split('public void openRoblox()')[1].split('@Override')[0]
        self.assertNotIn('.detach(', body)


class TestAgentCursorPromptContext(unittest.TestCase):
    def test_avatars_prompt_context_and_mcp_instructions(self):
        avatars = (JAVA / 'settings/AiAvatars.java').read_text()
        self.assertIn('<studio-avatars>', avatars)
        self.assertIn('CoreGui overlay only', avatars)

        chat = (JAVA / 'settings/AiChat.java').read_text()
        self.assertIn('if (AiAvatars.on(app)) parts.put(aside(AiAvatars.promptContext()));', chat)

        mcp = (SCRIPTS / 'studio-mcp.py').read_text()
        self.assertIn('Avatars in Studio (agent cursors)', mcp)



class TestOutdatedStudio(unittest.TestCase):
    def check(self, answer, ui_size=(506, 166)):
        win = types.SimpleNamespace(id=7, name='Roblox Studio', w=ui_size[0], h=ui_size[1])
        asked = []
        menus = types.SimpleNamespace(ask=lambda what, timeout=3: asked.append(what) or answer)
        with patch.object(fill, 'OUTDATED', [False, 0.0]), patch.object(fill, 'MENUS', menus):
            fill.check_outdated(win, 10.0)
            fill.check_outdated(win, 10.1)
            return fill.OUTDATED[0], len(asked)

    def test_roblox_refusal_is_told_from_other_windows(self):
        refusal = {'text': ['The version of Roblox Studio is out of date. Please close all instances and reinstall']}
        self.assertEqual(self.check(refusal), (True, 1))
        self.assertEqual(self.check({'text': ['Save changes?']}), (False, 1))
        self.assertEqual(self.check(None), (False, 1))
        self.assertEqual(self.check(refusal, (1600, 900)), (False, 0))   # the real start page

    def test_app_says_so_and_offers_the_update(self):
        overlay = (JAVA / 'overlay/MobileOverlay.java').read_text()
        self.assertIn('line.equals("outdated 1")', overlay)
        self.assertIn('HomeActivity.updateWhenShown()', overlay)


if __name__ == '__main__':
    unittest.main()

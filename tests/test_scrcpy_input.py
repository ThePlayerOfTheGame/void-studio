"""A PC's mouse and keyboard through scrcpy (2026-12-31): right-click and hold, WASD held."""
from pathlib import Path
import re
import shutil
import subprocess
import tempfile
import unittest

X11 = Path(__file__).resolve().parents[1] / 'lorie/src/main/java/com/termux/x11'
SENDER = (X11 / 'input/InputEventSender.java').read_text()
HANDLER = (X11 / 'input/TouchInputHandler.java').read_text()


class HeldKeys(unittest.TestCase):
    @unittest.skipUnless(shutil.which('java'), 'needs a JDK')
    def test_letters_digits_and_space_are_held_and_other_characters_stay_text(self):
        method = re.search(r'    static boolean isHeldKey\(.*?\n    }\n', SENDER, re.S)[0]
        keys = 'static final int KEYCODE_0 = 7, KEYCODE_9 = 16, KEYCODE_A = 29, KEYCODE_Z = 54, KEYCODE_SPACE = 62;'
        cases = [(51, 'w', False, True), (51, 'W', True, True), (62, ' ', False, True), (8, '1', False, True),
                 (51, 'W', False, False),       # Caps Lock
                 (8, '!', True, False), (33, 'é', False, False), (55, ',', False, False)]
        calls = ''.join("System.out.println(isHeldKey(%d, (char) %d, %s));" % (k, ord(c), str(s).lower())
                        for k, c, s, _ in cases)
        with tempfile.TemporaryDirectory() as tmp:
            source = Path(tmp) / 'Keys.java'
            source.write_text('class Keys {\n%s\n%s\npublic static void main(String[] a) {%s}\n}' % (keys, method, calls))
            out = subprocess.run(['java', str(source)], capture_output=True, text=True, check=True).stdout
        self.assertEqual(out.split(), [str(want).lower() for *_, want in cases])

    def test_the_on_screen_keyboard_still_types_text(self):
        self.assertIn('FLAG_SOFT_KEYBOARD) == 0\n                        && isHeldKey(', SENDER)
        self.assertIn('event.getFlags() | KeyEvent.FLAG_SOFT_KEYBOARD', (X11 / 'LorieView.java').read_text())

    def test_a_pcs_keys_do_not_go_through_the_on_screen_keyboard(self):
        pre = (X11 / 'LorieView.java').read_text().split('boolean dispatchKeyEventPreIme', 1)[1].split('\n    }\n', 1)[0]
        self.assertLess(pre.index('event.getDeviceId() < 0 && event.isPrintingKey()'),
                        pre.index('if (hardwareKbdScancodesWorkaround)'))

    def test_held_keys_are_let_go_with_the_focus(self):
        focus = (X11 / 'MainActivity.java').read_text().split('public void onWindowFocusChanged', 1)[1][:400]
        self.assertIn('mInputHandler.releaseKeys();', focus)

    def test_a_cancelled_release_still_lets_go_of_the_key(self):
        cancelled = SENDER.split('KeyEvent.FLAG_CANCELED) == ', 1)[1].split('return true;', 1)[0]
        self.assertIn('if (!pressed && mPressedKeys.remove(keyCode))', cancelled)


class InjectedMouse(unittest.TestCase):
    def test_positions_count_while_the_pointer_is_captured(self):
        mouse = HANDLER.split('private class HardwareMouseListener', 1)[1].split('private class StylusListener', 1)[0]
        self.assertLess(mouse.index('if (isInjected(e))'), mouse.index('if (!hasPointerCapture(v))'))
        self.assertIn('mInjector.sendCursorMove(x - injectedX, y - injectedY, true);', mouse)

    def test_its_left_button_is_a_button_in_desktop_mode_only(self):
        # scrcpy sends the left button alone as a finger.
        self.assertIn('if (!(mInputStrategy instanceof InputStrategyInterface.NullInputStrategy) '
                      '&& mHMListener.isLeftButton(event))', HANDLER)
        self.assertIn('Math.abs(e.getX() - hoverX) < 1 && Math.abs(e.getY() - hoverY) < 1', HANDLER)
        self.assertIn(': buttonState(e);', HANDLER)

    def test_moving_it_does_not_let_go_of_shift(self):
        self.assertIn('event.getDeviceId() >= 0 && !isInjected(event)', HANDLER)

    def test_a_cancelled_gesture_lets_go_of_the_buttons(self):
        # Mobile mode: a cancelled right-drag left the right button held in Studio for good.
        cancel = HANDLER.split('public void cancelTouchInputs() {', 1)[1].split('\n    }\n', 1)[0]
        self.assertIn('mHMListener.releaseButtons();', cancel)
        self.assertIn('ACTION_CANCEL ? 0 : buttonState(e)', HANDLER)

    def test_hovering_and_keys_keep_studio_awake(self):
        activity = (X11 / 'MainActivity.java').read_text()
        for method in ('dispatchGenericMotionEvent(', 'dispatchKeyEvent('):
            self.assertIn('pcInput();', activity.split('public boolean ' + method, 1)[1].split('return super', 1)[0])

    def test_mobile_mode_turns_the_camera_with_a_right_drag(self):
        # Studio ignores one there: it goes the way a finger's drag does. Play keeps the real button.
        mouse = HANDLER.split('private class HardwareMouseListener', 1)[1]
        self.assertLess(mouse.index('touchControlsHook.onRightDrag(mActivity, e)'), mouse.index('hoverX = e.getX();'))
        controls = Path(__file__).resolve().parents[1] / 'studio/src/main/java/player/studiodroid/input/StudioInput.java'
        text = controls.read_text()
        drag = text.split('public boolean onRightDrag', 1)[1].split('\n    }\n', 1)[0]
        self.assertIn('enabled && !play && !script', drag)
        self.assertIn('look((p[0] - rightX) / unit', drag)
        self.assertIn('holdRelease(rightStartX, rightStartY)', drag)
        self.assertIn('rightDown = false;', text.split('public void cancel() {', 1)[1].split('}', 1)[0])


class CloseAtHome(unittest.TestCase):
    def test_studio_is_woken_to_close(self):
        # Off the screen it runs at a twentieth of its speed: it was still open a minute later.
        service = (Path(__file__).resolve().parents[1]
                   / 'studio/src/main/java/player/studiodroid/runtime/RuntimeService.java').read_text()
        close = service.split('ACTION_CLOSE.equals(action)) {', 1)[1].split('}', 1)[0]
        self.assertLess(close.index('holdStudioAwake('), close.index('closeStudio('))


if __name__ == '__main__':
    unittest.main()

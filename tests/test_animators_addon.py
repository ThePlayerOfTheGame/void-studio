"""Regression coverage for the Moon Animator 2 & Eclipse Animator mobile addon."""
from pathlib import Path
import re
import unittest

ROOT = Path(__file__).resolve().parents[1]
SCRIPTS = ROOT / 'studio/src/main/assets/scripts'
ANIMATORS = SCRIPTS / 'StudioDroidAnimators.luau'
TOUCH = SCRIPTS / 'StudioDroidTouch.luau'
FILL = SCRIPTS / 'fill.py'
STUDIO_SH = SCRIPTS / 'studio.sh'


class AnimatorsAddonTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.anim = ANIMATORS.read_text(encoding='utf-8')
        cls.touch = TOUCH.read_text(encoding='utf-8')
        cls.fill = FILL.read_text(encoding='utf-8')
        cls.studio_sh = STUDIO_SH.read_text(encoding='utf-8')

    def test_moon_reuses_existing_uiscale_instead_of_adding_duplicate(self):
        # Moon's w.UI already has a UIScale child; Roblox ignores a second sibling UIScale.
        self.assertIn('local existing = frame:FindFirstChildOfClass("UIScale")', self.anim)
        self.assertIn('s.scaleObj = existing', self.anim)
        self.assertIn('ownScale = false', self.anim)

    def test_moon_live_state_and_nofile_sizing(self):
        self.assertIn('_G.set_play', self.anim)
        self.assertIn('MoonAnimatorEffects', self.anim)
        self.assertIn('CursorInfo', self.anim)
        self.assertIn('AlwaysUseIncrement', self.anim)
        self.assertIn('function Moon.minSize()', self.anim)
        self.assertIn('function Moon.hasFile()', self.anim)
        self.assertIn('function Moon.owns3DTap()', self.anim)

    def test_eclipse_nested_transform_visibility_and_primary_home_fit(self):
        # Eclipse places its timeline under Tabs.EclipseTransformVisibility.Animator, not directly under Tabs,
        # and enforces a 548x182 EclipseMinimumSize UISizeConstraint that must be lowered & restored while docked.
        self.assertIn('tabs:FindFirstChild("EclipseTransformVisibility")', self.anim)
        self.assertIn('EclipseMinimumSize', self.anim)
        self.assertIn('function Eclipse.findPrimary()', self.anim)
        self.assertIn('placeEclipsePrimary(', self.anim)

    def test_eclipse_live_state_and_keybind_fallbacks(self):
        self.assertIn('_EclipseAnimator_Axis', self.anim)
        self.assertIn('EclipseAxisMode', self.anim)
        self.assertIn('Eclipse.key("T")', self.anim)
        self.assertIn('Eclipse.key("R")', self.anim)
        self.assertIn('GetCurrentFrame', self.anim)
        self.assertIn('SetCurrentFrame', self.anim)
        self.assertIn('Eclipse.watchTimeLabel', self.anim)

    def test_eclipse_ctrl_increment_only_while_drag_guides_exist(self):
        # Holding Ctrl on every MouseButton1 breaks normal bone clicks; watch _EclipseAnimator_DragGuides instead.
        self.assertIn('_EclipseAnimator_DragGuides', self.anim)
        self.assertIn('http://127.0.0.1:8791/key/ctrl/', self.anim)
        # The only press handler is the Moon list scroller, and it never touches Ctrl.
        for block in self.anim.split('UIS.InputBegan:Connect')[1:]:
            self.assertNotIn('setCtrl', block.split('\nend)')[0])

    def test_eclipse_ctrl_is_sent_in_order(self):
        # "up" overtaking "down" left Ctrl held for fill.py's 15 s watchdog, increments off or not.
        self.assertNotIn('task.spawn(function()\n\t\tpcall(Http.GetAsync', self.anim)
        self.assertIn('while ctrlSent ~= ctrlHeld do', self.anim)
        self.assertIn('m.ctrl:Fire(down)', self.anim)
        touch = (SCRIPTS / 'StudioDroidTouch.luau').read_text()
        self.assertIn('ctrl = ctrlEvent,', touch)
        self.assertIn('while sent ~= want do', touch)
        # Toggling increments lets go of (or takes) Ctrl at once.
        self.assertIn('if syncEclipseCtrl then syncEclipseCtrl() end', self.anim)
        self.assertIn('function syncEclipseCtrl()', self.anim)
        self.assertNotIn('local function syncEclipseCtrl()', self.anim)

    def test_moon_box_select_follows_the_finger_under_ui_scale(self):
        # Moon puts SelBox at screen px as an Offset; under the timeline's UIScale it landed right of/below the finger.
        self.assertIn('fixMoonSelBox(frame)', self.anim)
        self.assertIn('p.X.Offset / k', self.anim)
        self.assertIn('ui.Scale = 1 / k', self.anim)
        self.assertIn('unfixMoonSelBox()', self.anim)

    def test_moon_bottom_adjusters_get_invisible_touch_zones(self):
        # Moon's controls stay as drawn; each is published with a zone instead.
        self.assertNotIn('enlargeMoonBottom', self.anim)
        self.assertIn('function _G.__sdTouchTargets()', self.anim)
        self.assertIn('"ScrollBar", "Bar", "Start"', self.anim)
        self.assertIn('"Zoom", "Slider", "Button"', self.anim)
        self.assertIn('watchMoonTargets(frame)', self.anim)
        self.assertIn('_G.__sdTouchTargets = nil', self.anim)
        touch = (SCRIPTS / 'StudioDroidTouch.luau').read_text()
        self.assertIn('snaps = active and touchSnaps(vs) or {}', touch)
        self.assertIn('layout.snaps = active and touchSnaps(vs) or {}', touch)

    def test_moon_lists_scroll_with_a_finger(self):
        self.assertIn('MOON_SCROLL_SLOP', self.anim)
        self.assertIn('g.class.MoonScroll', self.anim)
        self.assertIn('SetCanvasPosition, { Canvas = view.Canvas, UI = view.Parent }', self.anim)
        self.assertIn('moonScrollBegan:Disconnect()', self.anim)

    def test_screen_insets_none_and_full_restore_on_forget(self):
        self.assertIn('bar.ScreenInsets = Enum.ScreenInsets.None', self.anim)
        self.assertIn('gui.ScreenInsets = Enum.ScreenInsets.None', self.anim)
        self.assertIn('s.gui.ScreenInsets = s.guiScreenInsets', self.anim)
        self.assertIn('restoreFonts(frame)', self.anim)
        self.assertIn('s.moonChrome', self.anim)
        self.assertIn('mc.moonMinSize', self.anim)
        self.assertIn('s.eclipseMinConstraint', self.anim)
        # Keep Eclipse's LeftDiv at its 246px minimum so BottomSlider ("drag left to shorten") never overlaps icons.
        self.assertNotIn('s.eclipseLeftDiv', self.anim)
        self.assertIn('_G.__sdAnimatorsCleanup', self.anim)

    def test_right_dock_has_five_square_icon_buttons_and_double_click_step5(self):
        # Exactly 5 square icon-only controls; font scaling buttons removed and locked to optimal 112%.
        self.assertIn('local TEXT_FACTOR = 1.12', self.anim)
        for name in ('"Play"', '"Forward"', '"Back"', '"Increment"', '"Mode"'):
            self.assertIn(name, self.anim)
        for removed in ('"Smaller"', '"ResetText"', '"Larger"', 'setTextFactor'):
            self.assertNotIn(removed, self.anim)
        for icon in (
            'Preview@2x.png',
            'RibbonPauseSmall@2x.png',
            'MoveToTheNext@2x.png',
            'MoveToThePrevious@2x.png',
            'Grid@2x.png',
            'Rotate@2x.png',
            'Move@2x.png',
        ):
            self.assertIn(icon, self.anim)
        self.assertIn('b.Size = UDim2.fromOffset(side, side)', self.anim)
        self.assertIn('local DOUBLE_TAP_WINDOW =', self.anim)
        self.assertIn('bindStep(fwdBtn, 1)', self.anim)
        self.assertIn('bindStep(backBtn, -1)', self.anim)
        self.assertIn('active.step(dir * 4)', self.anim)
        self.assertIn('function Moon.step(delta)', self.anim)
        self.assertIn('function Eclipse.step(delta)', self.anim)

    def test_timeline_resizable_shorter_and_native_plugin_theming(self):
        self.assertIn('local MIN_SHARE, MAX_SHARE =', self.anim)
        self.assertIn('resizeGrip.Name = "ResizeGrip"', self.anim)
        self.assertIn('mc.moonWin.MinSize[2]', self.anim)
        self.assertIn('function Moon.dockStyle()', self.anim)
        self.assertIn('g.Themer._Theme', self.anim)
        self.assertIn('function Eclipse.dockStyle()', self.anim)
        self.assertIn('GetAttribute("ThemeBg")', self.anim)
        self.assertIn('StudioDroidMenuScale', self.anim)
        self.assertIn('StudioDroidDropdownScale', self.anim)

    def test_touch_plugin_foreign_windows_recurses_into_folders_and_maps_insets(self):
        # Eclipse nests windows inside Frame > Folder(Tabs); old foreignWindows skipped Folders entirely.
        m = re.search(r'function foreignWindows\(blocks, vs\).*?\nend', self.touch, re.S)
        self.assertIsNotNone(m)
        body = m.group(0)
        self.assertIn('f:IsA("Folder")', body)
        self.assertIn('gui.AbsolutePosition.Y', body)
        self.assertIn('gui.AbsoluteSize.Y', body)

    def test_touch_plugin_cooperates_with_animators_without_breaking_focus(self):
        self.assertIn('_G.__sdMobile = {', self.touch)
        self.assertIn('_G.__sdAnimatorsApply', self.touch)
        self.assertIn('_G.__sdNotifyLayout', self.touch)
        self.assertIn('if _G.__sdAnimatorOwns3DTap then return end', self.touch)
        self.assertIn('_G.__sdUiTappedAt', self.touch)
        self.assertIn('g.Name ~= "StudioDroidAnimatorBar"', self.touch)
        self.assertIn('string.find(g.Name, "MoonAnimator", 1, true)', self.touch)
        self.assertIn('string.find(g.Name, "Eclipse", 1, true)', self.touch)

    def test_touch_plugin_stays_within_luau_top_level_local_limit(self):
        # StudioDroidTouch.luau is near Luau's 200-local top-level limit; ensure we did not push it over.
        top_locals = 0
        for line in self.touch.splitlines():
            if re.match(r'^local\s+(?:function\s+)?[A-Za-z_]', line):
                names = line[len('local'):].split('=')[0]
                if names.strip().startswith('function '):
                    top_locals += 1
                else:
                    top_locals += len([n for n in names.split(',') if n.strip()])
        self.assertLessEqual(top_locals, 198, f'Too many top-level locals in StudioDroidTouch.luau: {top_locals}')

    def test_fill_and_studio_sh_wire_animators_and_ctrl_bridge(self):
        self.assertIn("'/key/ctrl/down'", self.fill)
        self.assertIn('def hold_ctrl(', self.fill)
        self.assertIn('install_animators()', self.studio_sh)
        self.assertIn('StudioDroidAnimators.luau', self.studio_sh)


if __name__ == '__main__':
    unittest.main()

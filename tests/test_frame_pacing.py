"""Regression checks for SurfaceFlinger latch pacing and idle overlay invalidation.

Covers the three critical-path presentation fixes validated on POCO F1 (Adreno 630, 60 Hz):
1. renderer.cpp submits eglSwapBuffers before waiting on the root-read fence while keeping
   state->lock held until waitForFence completes.
2. InitOutput.c runs queued Present copies and damaged-rect root cache maintenance in a
   mid-frame pre-tick step (lorieVblankAdvance) and releases state->lock before signalling
   LorieRendererThread, with clean opt-out (LORIE_PRETICK_VBLANK=0) and timer cleanup.
3. TouchVisuals.invalidateIfChanged() avoids redrawing MainActivity#0 at 60 Hz during pure
   3D camera orbit when thumbstick and jump-button visuals are inactive.
"""
import re
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
LORIE_CPP = ROOT / 'lorie/src/main/cpp/lorie'
STUDIO_JAVA = ROOT / 'studio/src/main/java/player/studiodroid'


class LorieSwapAndPretickTests(unittest.TestCase):
    def test_renderer_swaps_before_fence_wait_while_holding_state_lock(self):
        src = (LORIE_CPP / 'renderer.cpp').read_text()
        m = re.search(r'void Renderer::redrawLocked\(bool\* waitingForBuffers\)\s*\{.*?\n\}', src, re.S)
        self.assertIsNotNone(m)
        body = m.group(0)
        swap_pos = body.find('eglSwapBuffers(egl_display, sfc)')
        wait_pos = body.find('waitForFence(egl_display, fence, 0)')
        unlock_pos = body.find('lorie_mutex_unlock(&state->lock, &state->lockingPid)')
        self.assertGreater(swap_pos, 0)
        self.assertGreater(wait_pos, swap_pos, 'eglSwapBuffers must run before waitForFence')
        self.assertGreater(unlock_pos, wait_pos, 'state->lock must remain held until waitForFence completes')
        self.assertIn('LORIE_POST_SWAP_CLEAR', body)

    def test_pretick_vblank_advances_and_flushes_root_safely(self):
        src = (LORIE_CPP / 'InitOutput.c').read_text()
        m_adv = re.search(r'static CARD32 lorieVblankAdvance\(.*?\n\}', src, re.S)
        self.assertIsNotNone(m_adv)
        adv = m_adv.group(0)
        self.assertIn('!pScreenPtr || !pvfb->state || !lorieConnectionAlive() || !pvfb->state->surfaceAvailable || choreoSlow', adv)
        self.assertIn('pvfb->current_msc++;', adv)
        self.assertIn('loriePerformVblanks();', adv)
        self.assertIn('pvfb->vblankDoneThisTick = TRUE;', adv)
        self.assertIn('lorieRootSyncMode(priv) == 2', adv)
        self.assertIn('lorieFlushRootDamage(priv);', adv)
        self.assertIn('pvfb->pendingRedraw = TRUE;', adv)
        self.assertIn('lorieRequestLockRelease();', adv)

    def test_redraw_releases_lock_before_waking_renderer_and_supports_opt_out(self):
        src = (LORIE_CPP / 'InitOutput.c').read_text()
        m_redraw = re.search(r'static Bool lorieRedraw\(.*?\n\}', src, re.S)
        self.assertIsNotNone(m_redraw)
        body = m_redraw.group(0)
        self.assertIn('if (pvfb->vblankTimer)\n        TimerCancel(pvfb->vblankTimer);', body)
        self.assertIn('if (!pvfb->vblankDoneThisTick)', body)
        self.assertIn('pvfb->vblankDoneThisTick = FALSE;', body)
        self.assertIn('if (pvfb->pendingRedraw)', body)
        self.assertIn('getenv("LORIE_PRETICK_VBLANK")', body)
        self.assertIn('if (pretickVblank && !choreoSlow && pvfb->vblank_interval >= 8000)', body)

        flush_pos = body.find('lorieFlushRootDamage(priv);')
        rel_pos = body.find('lorieRequestLockRelease();', flush_pos)
        sig_pos = body.find('pthread_cond_signal(rendererCond);')
        self.assertGreater(flush_pos, 0)
        self.assertGreater(rel_pos, flush_pos)
        self.assertGreater(sig_pos, rel_pos, 'state->lock must be released before signalling rendererCond')

    def test_vblank_timer_cleaned_up_on_close_and_resize(self):
        src = (LORIE_CPP / 'InitOutput.c').read_text()
        m_close = re.search(r'static Bool lorieCloseScreen\(.*?\n\}', src, re.S)
        self.assertIsNotNone(m_close)
        self.assertIn('TimerFree(pvfb->vblankTimer);', m_close.group(0))
        self.assertIn('pvfb->pendingRedraw = FALSE;', m_close.group(0))
        self.assertIn('pvfb->vblankDoneThisTick = FALSE;', m_close.group(0))

        m_resize = re.search(r'static Bool lorieRRScreenSetSize\(.*?\n\}', src, re.S)
        self.assertIsNotNone(m_resize)
        self.assertIn('TimerCancel(pvfb->vblankTimer);', m_resize.group(0))
        self.assertIn('pvfb->pendingRedraw = FALSE;', m_resize.group(0))
        self.assertIn('pvfb->vblankDoneThisTick = FALSE;', m_resize.group(0))


class TouchVisualsDirtyInvalidationTests(unittest.TestCase):
    def test_invalidate_if_changed_checks_all_visual_triggers(self):
        src = (STUDIO_JAVA / 'overlay/TouchVisuals.java').read_text()
        m = re.search(r'public void invalidateIfChanged\(\)\s*\{.*?\n    \}', src, re.S)
        self.assertIsNotNone(m)
        body = m.group(0)
        for token in (
            'controls.stickTouch() != null',
            'isTouchActive',
            'classicActive',
            'controls.stickTouches() != lastTouch',
            'controls.jumpDown() != lastJumpDown',
            'animating()',
            'invalidate();',
        ):
            self.assertIn(token, body)
        self.assertIn('lastJumpDown = jumpDown;', src)

    def test_studio_input_gates_touch_invalidations_but_keeps_visibility_invalidate(self):
        src = (STUDIO_JAVA / 'input/StudioInput.java').read_text()
        self.assertGreaterEqual(src.count('if (visuals != null) visuals.invalidateIfChanged();'), 2)
        self.assertIn('if (show) visuals.invalidate();', src)


if __name__ == '__main__':
    unittest.main()

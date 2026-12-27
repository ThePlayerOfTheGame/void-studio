/*
 * Void Studio Independent Mali kbase Backend — Mesa WSI hooks
 *
 * Bounded, numeric-only hooks called from the patched Mesa WSI code. All
 * diagnostics go through the launcher-owned init trace; every write is
 * milestone-capped so a rendering loop never performs per-frame file I/O.
 *
 * SPDX-License-Identifier: MIT
 */

#ifndef VOID_KBASE_HOOKS_H
#define VOID_KBASE_HOOKS_H

#include <stdbool.h>

enum void_kbase_present_stage {
   VOID_KBASE_PRESENT_STAGE_PRE_SUBMIT = 1,
   VOID_KBASE_PRESENT_STAGE_X11_SUBMIT = 2,
   VOID_KBASE_PRESENT_STAGE_QUEUE_PRESENT = 3,
};

void void_kbase_note_x11_present(bool ok, int result, unsigned stage);
void void_kbase_note_x11_swapchain_error(int result);

#endif /* VOID_KBASE_HOOKS_H */

/*
 * Regression test for the patched Mesa WSI SYNC_FD -1 present fix.
 *
 * A completed binary sync semaphore exports SYNC_FD as -1. WSI must skip the
 * kernel dma-buf import in that case, import valid descriptors, and propagate
 * import errors from valid descriptors.
 *
 * SPDX-License-Identifier: MIT
 */

#include <assert.h>
#include <stdio.h>
#include <vulkan/vulkan.h>

#include "wsi_common_drm.h"

static unsigned import_calls;
static int last_dma_buf_fd = -1;
static int last_sync_fd = -1;
static VkResult import_result = VK_SUCCESS;

static VkResult
fake_import(int dma_buf_fd, int sync_file_fd)
{
   import_calls++;
   last_dma_buf_fd = dma_buf_fd;
   last_sync_fd = sync_file_fd;
   return import_result;
}

int
main(void)
{
   /* -1 means the fence is already complete: never call the kernel import. */
   assert(wsi_dma_buf_import_sync_file_for_present(9, -1, fake_import) == VK_SUCCESS);
   assert(import_calls == 0);

   /* Other negative descriptors are rejected the same way. */
   assert(wsi_dma_buf_import_sync_file_for_present(9, -2, fake_import) == VK_SUCCESS);
   assert(import_calls == 0);

   /* Valid descriptors, including fd 0, reach the import callback. */
   import_result = VK_SUCCESS;
   assert(wsi_dma_buf_import_sync_file_for_present(9, 0, fake_import) == VK_SUCCESS);
   assert(import_calls == 1 && last_dma_buf_fd == 9 && last_sync_fd == 0);

   assert(wsi_dma_buf_import_sync_file_for_present(9, 17, fake_import) == VK_SUCCESS);
   assert(import_calls == 2 && last_dma_buf_fd == 9 && last_sync_fd == 17);

   /* A real import failure from a valid descriptor must propagate. */
   import_calls = 0;
   import_result = VK_ERROR_OUT_OF_HOST_MEMORY;
   assert(wsi_dma_buf_import_sync_file_for_present(9, 17, fake_import) ==
          VK_ERROR_OUT_OF_HOST_MEMORY);
   assert(import_calls == 1 && last_dma_buf_fd == 9 && last_sync_fd == 17);

   import_calls = 0;
   import_result = VK_ERROR_FEATURE_NOT_PRESENT;
   assert(wsi_dma_buf_import_sync_file_for_present(9, 3, fake_import) ==
          VK_ERROR_FEATURE_NOT_PRESENT);
   assert(import_calls == 1 && last_dma_buf_fd == 9 && last_sync_fd == 3);

   puts("ALL WSI SYNC IMPORT TESTS PASSED");
   return 0;
}

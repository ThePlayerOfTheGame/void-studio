/*
 * Void Studio Independent Mali kbase Backend — Memory, DMA-BUF & VM Manager
 *
 * Implements buffer allocation via KBASE_IOCTL_MEM_ALLOC, DMA-BUF heap / ION /
 * memfd allocation + KBASE_IOCTL_MEM_IMPORT (UMM) for exportable X11 DRI3
 * swapchain images, CPU mmap/cache sync, and AUTO_VA VM semantics matching
 * upstream Mesa panfrost_kmod.
 *
 * SPDX-License-Identifier: MIT
 */

#ifndef _GNU_SOURCE
#define _GNU_SOURCE
#endif

#include "void_kbase_internal.h"

#include <errno.h>
#include <fcntl.h>
#include <linux/dma-buf.h>
#include <pthread.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ioctl.h>
#include <sys/mman.h>
#include <sys/stat.h>
#include <time.h>
#include <unistd.h>

#ifdef __linux__
#include <sys/syscall.h>
#endif

static int
fallback_memfd_alloc(size_t size)
{
   int fd = -1;
#ifdef __NR_memfd_create
   fd = (int)syscall(__NR_memfd_create, "void-mali-wsi", 1U /* MFD_CLOEXEC */);
#endif
   if (fd < 0)
      return -1;
   if (ftruncate(fd, (off_t)size) != 0) {
      int saved = errno;
      close(fd);
      errno = saved;
      return -1;
   }
   return fd;
}

static int
alloc_dmabuf_with_source(const struct void_kbase_io_ops *io, size_t size,
                         bool cached, enum void_kbase_dmabuf_source *src_out,
                         int *last_err_out)
{
   if (src_out)
      *src_out = VOID_DMABUF_SRC_NONE;
   if (last_err_out)
      *last_err_out = 0;

   if (!io || size == 0) {
      errno = EINVAL;
      if (last_err_out)
         *last_err_out = EINVAL;
      return -1;
   }

   /* Align allocation size to 4K page boundary. */
   size_t aligned = (size + VOID_KBASE_PAGE_SIZE - 1ULL) &
                    ~(VOID_KBASE_PAGE_SIZE - 1ULL);

   /* 1) Modern Android (Android 12-16, including Samsung A175F / MediaTek):
    * /dev/dma_heap. Prefer cached system/mtk_mm heaps so Void Studio's Lorie
    * X11 CPU readback with dc civac runs at full memory bandwidth, falling back
    * to uncached heaps if cached heaps are restricted by vendor SELinux policy. */
   static const char *const cached_heaps[] = {
      "/dev/dma_heap/system",
      "/dev/dma_heap/mtk_mm",
      "/dev/dma_heap/qcom,system",
      "/dev/dma_heap/mtk_mm-uncached",
      "/dev/dma_heap/system-uncached",
   };
   static const char *const uncached_heaps[] = {
      "/dev/dma_heap/system-uncached",
      "/dev/dma_heap/mtk_mm-uncached",
      "/dev/dma_heap/system",
      "/dev/dma_heap/mtk_mm",
   };

   const char *const *heaps = cached ? cached_heaps : uncached_heaps;
   size_t nheaps = cached ? (sizeof(cached_heaps) / sizeof(cached_heaps[0]))
                          : (sizeof(uncached_heaps) / sizeof(uncached_heaps[0]));

   int last_err = 0;
   for (size_t i = 0; i < nheaps; i++) {
      int hfd = io->open_fn(heaps[i], O_RDONLY | O_CLOEXEC);
      if (hfd < 0) {
         if (errno == EACCES || errno == EPERM || last_err == 0)
            last_err = errno;
         continue;
      }

      struct void_dma_heap_allocation_data alloc = {
         .len = aligned,
         .fd = 0,
         .fd_flags = O_RDWR | O_CLOEXEC,
         .heap_flags = 0,
      };
      int rc = io->ioctl_fn(hfd, VOID_DMA_HEAP_IOCTL_ALLOC, &alloc);
      int alloc_err = errno;
      io->close_fn(hfd);
      if (rc == 0 && (int)alloc.fd >= 0) {
         if (src_out)
            *src_out = VOID_DMABUF_SRC_DMA_HEAP;
         return (int)alloc.fd;
      }
      last_err = alloc_err;
   }

   /* 2) Legacy Android ION fallback (/dev/ion): try modern fd-returning ION
    * first, then pre-4.12 / MediaTek 4.14 handle-based ION_IOC_ALLOC+SHARE. */
   int ion_fd = io->open_fn("/dev/ion", O_RDONLY | O_CLOEXEC);
   if (ion_fd >= 0) {
      struct void_ion_allocation_data ialloc = {
         .len = aligned,
         .heap_id_mask = (1U << 0) | (1U << 25),
         .flags = cached ? VOID_ION_FLAG_CACHED : 0U,
      };
      int rc = io->ioctl_fn(ion_fd, VOID_ION_IOC_ALLOC, &ialloc);
      if (rc == 0 && (int)ialloc.fd >= 0) {
         io->close_fn(ion_fd);
         if (src_out)
            *src_out = VOID_DMABUF_SRC_ION;
         return (int)ialloc.fd;
      }
      last_err = errno;

      struct void_ion_legacy_allocation_data lalloc = {
         .len = aligned,
         .align = VOID_KBASE_PAGE_SIZE,
         .heap_id_mask = (1U << 0) | (1U << 1) | (1U << 25),
         .flags = cached ? VOID_ION_FLAG_CACHED : 0U,
      };
      if (io->ioctl_fn(ion_fd, VOID_ION_IOC_ALLOC_LEGACY, &lalloc) == 0 &&
          lalloc.handle > 0) {
         struct void_ion_fd_data sdata = { .handle = lalloc.handle, .fd = -1 };
         int src = io->ioctl_fn(ion_fd, VOID_ION_IOC_SHARE_LEGACY, &sdata);
         int serr = errno;
         struct void_ion_handle_data fdata = { .handle = lalloc.handle };
         (void)io->ioctl_fn(ion_fd, VOID_ION_IOC_FREE_LEGACY, &fdata);
         io->close_fn(ion_fd);
         if (src == 0 && sdata.fd >= 0) {
            if (src_out)
               *src_out = VOID_DMABUF_SRC_ION;
            return sdata.fd;
         }
         last_err = serr;
      } else {
         last_err = errno;
         io->close_fn(ion_fd);
      }
   } else if (errno == EACCES || errno == EPERM || last_err == 0) {
      last_err = errno;
   }

   if (last_err_out)
      *last_err_out = last_err;

   /* 3) Anonymous memfd fallback (usable with BASE_MEM_IMPORT_TYPE_USER_BUFFER
    * on real mali_kbase when dma_heap/ion are SELinux-denied, or with mock UMM
    * in offline tests; Lorie DRI3 wraps raw mmappable fds directly). */
   int mfd = fallback_memfd_alloc(aligned);
   if (mfd >= 0 && src_out)
      *src_out = VOID_DMABUF_SRC_MEMFD_UMM;
   return mfd;
}

int
void_kbase_alloc_dmabuf(const struct void_kbase_io_ops *io, size_t size,
                        bool cached)
{
   return alloc_dmabuf_with_source(io, size, cached, NULL, NULL);
}

#ifndef VOID_KBASE_STANDALONE_TEST

static inline struct void_kbase_dev *
to_kbase_dev(struct pan_kmod_dev *dev)
{
   return container_of(dev, struct void_kbase_dev, base);
}

static inline struct void_kbase_bo *
to_kbase_bo(struct pan_kmod_bo *bo)
{
   return container_of(bo, struct void_kbase_bo, base);
}

static inline struct void_kbase_vm *
to_kbase_vm(struct pan_kmod_vm *vm)
{
   return container_of(vm, struct void_kbase_vm, base);
}

static uint32_t
alloc_bo_handle(struct void_kbase_dev *kdev)
{
   pthread_mutex_lock(&kdev->bo_table_lock);
   uint32_t h = ++kdev->next_bo_handle;
   if (h == 0)
      h = ++kdev->next_bo_handle;
   pthread_mutex_unlock(&kdev->bo_table_lock);
   return h;
}

/* The debug report names the buffer behind a fault: track live and freed ones. */
static void
track_bo(struct void_kbase_dev *kdev, struct void_kbase_bo *kbo, uint32_t flags)
{
   if (kbo->is_imported_umm || kbo->is_imported_user_buf)
      kbo->kind = VOID_BUFFER_SHARED;
   else if (flags & PAN_KMOD_BO_FLAG_EXECUTABLE)
      kbo->kind = VOID_BUFFER_SHADER;
   else if (flags & PAN_KMOD_BO_FLAG_ALLOC_ON_FAULT)
      kbo->kind = VOID_BUFFER_HEAP;
   else if (flags & PAN_KMOD_BO_FLAG_NO_MMAP)
      kbo->kind = VOID_BUFFER_GPU_ONLY;
   else
      kbo->kind = VOID_BUFFER_CPU_VISIBLE;

   pthread_mutex_lock(&kdev->bo_table_lock);
   kbo->prev = NULL;
   kbo->next = kdev->live_bos;
   if (kbo->next)
      kbo->next->prev = kbo;
   kdev->live_bos = kbo;
   pthread_mutex_unlock(&kdev->bo_table_lock);
}

static void
untrack_bo(struct void_kbase_dev *kdev, struct void_kbase_bo *kbo)
{
   pthread_mutex_lock(&kdev->bo_table_lock);
   if (kbo->prev)
      kbo->prev->next = kbo->next;
   else
      kdev->live_bos = kbo->next;
   if (kbo->next)
      kbo->next->prev = kbo->prev;
   kdev->freed[kdev->freed_count++ % VOID_KBASE_FREED_RANGES] =
      (struct void_kbase_freed_range){
         .va = kbo->gpu_va, .size = kbo->base.size, .kind = kbo->kind,
      };
   pthread_mutex_unlock(&kdev->bo_table_lock);
}

static int
init_bo_sync_primitives(struct void_kbase_bo *kbo)
{
   if (pthread_mutex_init(&kbo->wait_lock, NULL) != 0)
      return -1;
   pthread_condattr_t attr;
   pthread_condattr_init(&attr);
   pthread_condattr_setclock(&attr, CLOCK_MONOTONIC);
   int rc = pthread_cond_init(&kbo->wait_cond, &attr);
   pthread_condattr_destroy(&attr);
   if (rc != 0) {
      pthread_mutex_destroy(&kbo->wait_lock);
      return -1;
   }
   return 0;
}

static void
destroy_bo_sync_primitives(struct void_kbase_bo *kbo)
{
   pthread_cond_destroy(&kbo->wait_cond);
   pthread_mutex_destroy(&kbo->wait_lock);
}

static int
kbase_materialize_same_va_cookie(struct void_kbase_dev *kdev,
                                 struct void_kbase_bo *kbo,
                                 size_t map_size, int map_prot)
{
   void *ptr = kdev->io->mmap_fn(NULL, map_size, map_prot, MAP_SHARED,
                                 kdev->base.fd, (off_t)kbo->gpu_va);
   if (ptr == MAP_FAILED) {
      int err = errno;
      void_kbase_diag_note_same_va_mmap_fail((uint32_t)err);
      mesa_loge("void_kbase: SAME_VA cookie mmap failed (cookie=0x%llx, prot=0x%x, errno=%d)",
                (unsigned long long)kbo->gpu_va, map_prot, err);
      struct kbase_ioctl_mem_free mf = { .gpu_addr = kbo->gpu_va };
      (void)kdev->io->ioctl_fn(kdev->base.fd, KBASE_IOCTL_MEM_FREE, &mf);
      errno = err;
      return -1;
   }
   kbo->cpu_map = ptr;
   kbo->last_cpu_map = (map_prot != PROT_NONE) ? ptr : NULL;
   kbo->map_size = map_size;
   kbo->gpu_va = (uint64_t)(uintptr_t)ptr;
   kbo->same_va_mapped = true;
   kbo->needs_mmap_for_va = false;
   void_kbase_diag_inc_same_va_mmap();
   return 0;
}

static void
kbase_try_sticky_map(struct void_kbase_dev *kdev, struct void_kbase_bo *kbo)
{
   uint64_t addr_arr[1] = { kbo->gpu_va };
   struct kbase_ioctl_sticky_resource_map smap = {
      .count = 1,
      .address = (uintptr_t)addr_arr,
   };
   if (kdev->io->ioctl_fn(kdev->base.fd, KBASE_IOCTL_STICKY_RESOURCE_MAP,
                          &smap) == 0) {
      kbo->is_sticky = true;
      void_kbase_diag_inc_sticky(true, 0);
   } else {
      void_kbase_diag_inc_sticky(false, (uint32_t)errno);
   }
}

static struct pan_kmod_bo *
void_kbase_import_dmabuf_internal(struct void_kbase_dev *kdev, int dmabuf_fd,
                                  uint64_t size, uint32_t pan_flags,
                                  bool owned_exportable)
{
   struct void_kbase_bo *kbo =
      pan_kmod_dev_alloc(&kdev->base, sizeof(*kbo));
   if (!kbo)
      return NULL;

   kbo->dmabuf_fd = -1;
   if (init_bo_sync_primitives(kbo) != 0) {
      pan_kmod_dev_free(&kdev->base, kbo);
      return NULL;
   }

   int dup_fd = fcntl(dmabuf_fd, F_DUPFD_CLOEXEC, 0);
   if (dup_fd < 0) {
      destroy_bo_sync_primitives(kbo);
      pan_kmod_dev_free(&kdev->base, kbo);
      return NULL;
   }

   uint64_t kflags = BASE_MEM_PROT_CPU_RD | BASE_MEM_PROT_CPU_WR |
                     BASE_MEM_PROT_GPU_RD | BASE_MEM_PROT_GPU_WR |
                     BASE_MEM_CACHED_CPU | BASE_MEM_IMPORT_SYNC_ON_MAP_UNMAP;
   if (kdev->base.props.is_io_coherent)
      kflags |= BASE_MEM_COHERENT_SYSTEM;
   else
      kflags |= BASE_MEM_COHERENT_LOCAL;
   if (pan_flags & PAN_KMOD_BO_FLAG_GPU_UNCACHED)
      kflags |= BASE_MEM_UNCACHED_GPU;

   /* Per public ARM mali_kbase UAPI: for BASE_MEM_IMPORT_TYPE_UMM,
    * in.phandle is a user-space pointer to the int file descriptor. */
   int import_fd_val = dup_fd;
   union kbase_ioctl_mem_import imp;
   memset(&imp, 0, sizeof(imp));
   imp.in.flags = kflags;
   imp.in.phandle = (uintptr_t)&import_fd_val;
   imp.in.type = BASE_MEM_IMPORT_TYPE_UMM;

   int rc = kdev->io->ioctl_fn(kdev->base.fd, KBASE_IOCTL_MEM_IMPORT, &imp);
   if (rc != 0) {
      /* Retry without IMPORT_SYNC_ON_MAP_UNMAP for older kbase (< 11.18). */
      memset(&imp, 0, sizeof(imp));
      imp.in.flags = kflags & ~BASE_MEM_IMPORT_SYNC_ON_MAP_UNMAP;
      imp.in.phandle = (uintptr_t)&import_fd_val;
      imp.in.type = BASE_MEM_IMPORT_TYPE_UMM;
      rc = kdev->io->ioctl_fn(kdev->base.fd, KBASE_IOCTL_MEM_IMPORT, &imp);
   }
   if (rc != 0) {
      int err = errno;
      void_kbase_diag_inc_umm_import(false, (uint32_t)err);
      mesa_loge("void_kbase: KBASE_IOCTL_MEM_IMPORT(UMM) failed (errno=%d)",
                err);
      close(dup_fd);
      destroy_bo_sync_primitives(kbo);
      pan_kmod_dev_free(&kdev->base, kbo);
      errno = err;
      return NULL;
   }
   void_kbase_diag_inc_umm_import(true, 0);

   uint64_t actual_size = imp.out.va_pages * VOID_KBASE_PAGE_SIZE;
   if (actual_size == 0)
      actual_size = size;

   kbo->gpu_va = imp.out.gpu_va;
   kbo->kbase_flags = imp.out.flags;
   kbo->dmabuf_fd = dup_fd;
   kbo->is_imported_umm = true;
   /* Per mali_kbase_mem_linux.c:2049, kbase_mem_import() binds a cookie
    * whenever BASE_MEM_SAME_VA or BASE_MEM_NEED_MMAP is set in out.flags. */
   kbo->needs_mmap_for_va =
      (imp.out.flags & (BASE_MEM_SAME_VA | BASE_MEM_NEED_MMAP)) != 0;

   /* On 64-bit mali_kbase, kbase_mem_from_umm() unconditionally sets
    * BASE_MEM_NEED_MMAP and returns a cookie in imp.out.gpu_va. We MUST
    * materialize the cookie into a real GPU VA via PROT_NONE mmap on /dev/mali0
    * BEFORE calling STICKY_RESOURCE_MAP or submitting GPU work. (kbase rejects
    * CPU faults on the free_on_close UMM VMA; CPU access uses dmabuf_fd.) */
   if (kbo->needs_mmap_for_va) {
      if (kbase_materialize_same_va_cookie(kdev, kbo, (size_t)actual_size,
                                           PROT_NONE) != 0) {
         close(dup_fd);
         destroy_bo_sync_primitives(kbo);
         pan_kmod_dev_free(&kdev->base, kbo);
         return NULL;
      }
   }

   /* Best-effort sticky map so imported buffers stay GPU-mapped even on kernels
    * built with CONFIG_MALI_DMA_BUF_MAP_ON_DEMAND. */
   kbase_try_sticky_map(kdev, kbo);

   uint32_t handle = alloc_bo_handle(kdev);
   uint32_t out_flags = pan_flags;
   if (!owned_exportable)
      out_flags |= PAN_KMOD_BO_FLAG_IMPORTED;

   pan_kmod_bo_init(&kbo->base, &kdev->base, NULL, actual_size, out_flags,
                    handle);
   track_bo(kdev, kbo, out_flags);
   void_kbase_diag_set_stage(VOID_DIAG_STAGE_EXPORTABLE_BO);
   return &kbo->base;
}

static struct pan_kmod_bo *
void_kbase_import_user_buf_internal(struct void_kbase_dev *kdev, int memfd,
                                    uint64_t size, uint32_t pan_flags)
{
   struct void_kbase_bo *kbo =
      pan_kmod_dev_alloc(&kdev->base, sizeof(*kbo));
   if (!kbo)
      return NULL;

   kbo->dmabuf_fd = -1;
   if (init_bo_sync_primitives(kbo) != 0) {
      pan_kmod_dev_free(&kdev->base, kbo);
      return NULL;
   }

   int dup_fd = fcntl(memfd, F_DUPFD_CLOEXEC, 0);
   if (dup_fd < 0) {
      destroy_bo_sync_primitives(kbo);
      pan_kmod_dev_free(&kdev->base, kbo);
      return NULL;
   }

   void *ub_map = kdev->io->mmap_fn(NULL, (size_t)size,
                                    PROT_READ | PROT_WRITE, MAP_SHARED,
                                    dup_fd, 0);
   if (ub_map == MAP_FAILED) {
      close(dup_fd);
      destroy_bo_sync_primitives(kbo);
      pan_kmod_dev_free(&kdev->base, kbo);
      return NULL;
   }

   /* BASE_MEM_IMPORT_TYPE_USER_BUFFER requires BASE_MEM_CACHED_CPU and must
    * NOT set BASE_MEM_IMPORT_SYNC_ON_MAP_UNMAP. */
   uint64_t kflags = BASE_MEM_PROT_CPU_RD | BASE_MEM_PROT_CPU_WR |
                     BASE_MEM_PROT_GPU_RD | BASE_MEM_PROT_GPU_WR |
                     BASE_MEM_CACHED_CPU;
   if (kdev->base.props.is_io_coherent)
      kflags |= BASE_MEM_COHERENT_SYSTEM;
   else
      kflags |= BASE_MEM_COHERENT_LOCAL;
   if (pan_flags & PAN_KMOD_BO_FLAG_GPU_UNCACHED)
      kflags |= BASE_MEM_UNCACHED_GPU;

   struct base_mem_import_user_buffer ub = {
      .ptr = (uint64_t)(uintptr_t)ub_map,
      .length = size,
   };
   union kbase_ioctl_mem_import imp;
   memset(&imp, 0, sizeof(imp));
   imp.in.flags = kflags;
   imp.in.phandle = (uintptr_t)&ub;
   imp.in.type = BASE_MEM_IMPORT_TYPE_USER_BUFFER;

   if (kdev->io->ioctl_fn(kdev->base.fd, KBASE_IOCTL_MEM_IMPORT, &imp) != 0) {
      int err = errno;
      void_kbase_diag_inc_user_buf_import(false, (uint32_t)err);
      mesa_loge("void_kbase: KBASE_IOCTL_MEM_IMPORT(USER_BUFFER) failed (errno=%d)",
                err);
      (void)kdev->io->munmap_fn(ub_map, (size_t)size);
      close(dup_fd);
      destroy_bo_sync_primitives(kbo);
      pan_kmod_dev_free(&kdev->base, kbo);
      errno = err;
      return NULL;
   }
   void_kbase_diag_inc_user_buf_import(true, 0);

   uint64_t actual_size = imp.out.va_pages * VOID_KBASE_PAGE_SIZE;
   if (actual_size == 0)
      actual_size = size;

   kbo->gpu_va = imp.out.gpu_va;
   kbo->kbase_flags = imp.out.flags;
   kbo->user_buf_map = ub_map;
   kbo->user_buf_size = (size_t)size;
   kbo->last_cpu_map = ub_map;
   kbo->dmabuf_fd = dup_fd;
   kbo->is_imported_user_buf = true;
   kbo->needs_mmap_for_va =
      (imp.out.flags & (BASE_MEM_SAME_VA | BASE_MEM_NEED_MMAP)) != 0;

   if (kbo->needs_mmap_for_va) {
      if (kbase_materialize_same_va_cookie(kdev, kbo, (size_t)actual_size,
                                           PROT_NONE) != 0) {
         (void)kdev->io->munmap_fn(ub_map, (size_t)size);
         close(dup_fd);
         destroy_bo_sync_primitives(kbo);
         pan_kmod_dev_free(&kdev->base, kbo);
         return NULL;
      }
   }

   kbase_try_sticky_map(kdev, kbo);

   uint32_t handle = alloc_bo_handle(kdev);
   pan_kmod_bo_init(&kbo->base, &kdev->base, NULL, actual_size, pan_flags,
                    handle);
   track_bo(kdev, kbo, pan_flags);
   void_kbase_diag_note_dmabuf(VOID_DMABUF_SRC_USER_BUF_MEMFD, 0);
   void_kbase_diag_set_stage(VOID_DIAG_STAGE_EXPORTABLE_BO);
   return &kbo->base;
}

struct pan_kmod_bo *
void_kbase_bo_alloc(struct pan_kmod_dev *dev, struct pan_kmod_vm *exclusive_vm,
                    uint64_t size, uint32_t flags)
{
   struct void_kbase_dev *kdev = to_kbase_dev(dev);
   uint64_t aligned_size =
      (size + VOID_KBASE_PAGE_SIZE - 1ULL) & ~(VOID_KBASE_PAGE_SIZE - 1ULL);
   if (aligned_size == 0)
      aligned_size = VOID_KBASE_PAGE_SIZE;

   /* Exportable / WSI swapchain buffers (exclusive_vm == NULL): allocate a
    * cached DMA-BUF (or memfd via USER_BUFFER if dma_heap/ion are SELinux-denied)
    * so pan_kmod_bo_export() hands a real mmappable FD to Lorie X11 DRI3. */
   if (exclusive_vm == NULL && !(flags & PAN_KMOD_BO_FLAG_ALLOC_ON_FAULT)) {
      enum void_kbase_dmabuf_source src = VOID_DMABUF_SRC_NONE;
      int dmabuf_err = 0;
      int dmabuf_fd = alloc_dmabuf_with_source(kdev->io, aligned_size, true,
                                               &src, &dmabuf_err);
      void_kbase_diag_note_dmabuf(src, (uint32_t)dmabuf_err);
      if (dmabuf_fd >= 0) {
         struct pan_kmod_bo *imported = NULL;
         if (src == VOID_DMABUF_SRC_DMA_HEAP || src == VOID_DMABUF_SRC_ION) {
            imported = void_kbase_import_dmabuf_internal(
               kdev, dmabuf_fd, aligned_size, flags, true);
         } else {
            /* /dev/dma_heap and /dev/ion were unavailable or denied; a memfd is
             * not a kernel dma_buf, so import its MAP_SHARED backing directly
             * via BASE_MEM_IMPORT_TYPE_USER_BUFFER. */
            imported = void_kbase_import_user_buf_internal(
               kdev, dmabuf_fd, aligned_size, flags);
         }
         close(dmabuf_fd);
         if (imported)
            return imported;
      }
   }

   struct void_kbase_bo *kbo = pan_kmod_dev_alloc(dev, sizeof(*kbo));
   if (!kbo)
      return NULL;

   kbo->dmabuf_fd = -1;
   if (init_bo_sync_primitives(kbo) != 0) {
      pan_kmod_dev_free(dev, kbo);
      return NULL;
   }

   uint64_t va_pages = aligned_size >> VOID_KBASE_PAGE_SHIFT;
   uint64_t commit_pages = va_pages;
   uint64_t extent = 0;

   uint64_t kflags;
   if (flags & PAN_KMOD_BO_FLAG_EXECUTABLE) {
      /* ARM mali_kbase kbase_check_alloc_flags() forbids combining
       * BASE_MEM_PROT_GPU_EX with BASE_MEM_PROT_GPU_WR or BASE_MEM_GROW_ON_GPF
       * (returning NULL -> -ENOMEM in kbase_api_mem_alloc), and still requires
       * at least one writer (CPU_WR or GPU_WR). Executable shader code lives
       * in EXEC_VA_ZONE (not SAME_VA) and is uploaded by the CPU. */
      kflags = BASE_MEM_PROT_GPU_RD | BASE_MEM_PROT_GPU_EX |
               BASE_MEM_PROT_CPU_RD | BASE_MEM_PROT_CPU_WR;
   } else {
      kflags = BASE_MEM_PROT_GPU_RD | BASE_MEM_PROT_GPU_WR;
      if (!(flags & PAN_KMOD_BO_FLAG_NO_MMAP))
         kflags |= BASE_MEM_PROT_CPU_RD | BASE_MEM_PROT_CPU_WR;

      if (flags & PAN_KMOD_BO_FLAG_ALLOC_ON_FAULT) {
         /* Tiler / poly heap: grow on GPU page fault with small initial commit
          * to respect 6GB / SD_LOW_MEMORY=1 budget. */
         kflags |= BASE_MEM_GROW_ON_GPF;
         commit_pages = va_pages < 4ULL ? va_pages : 4ULL;
         extent = va_pages < 16ULL ? va_pages : 16ULL; /* <= 64 KiB growth steps */
      } else if (!(flags & PAN_KMOD_BO_FLAG_NO_MMAP)) {
         kflags |= BASE_MEM_SAME_VA;
      }
   }

   if ((flags & PAN_KMOD_BO_FLAG_WB_MMAP) || dev->props.is_io_coherent)
      kflags |= BASE_MEM_CACHED_CPU;
   if (dev->props.is_io_coherent)
      kflags |= BASE_MEM_COHERENT_SYSTEM;
   else
      kflags |= BASE_MEM_COHERENT_LOCAL;
   if ((flags & PAN_KMOD_BO_FLAG_GPU_UNCACHED) && !(kflags & BASE_MEM_CACHED_CPU))
      kflags |= BASE_MEM_UNCACHED_GPU;

   union kbase_ioctl_mem_alloc alloc;
   memset(&alloc, 0, sizeof(alloc));
   alloc.in.va_pages = va_pages;
   alloc.in.commit_pages = commit_pages;
   alloc.in.extent = extent;
   alloc.in.flags = kflags;

   uint64_t final_kflags = kflags;
   bool retried = false;
   int rc = kdev->io->ioctl_fn(dev->fd, KBASE_IOCTL_MEM_ALLOC, &alloc);
   if (rc != 0 && (kflags & BASE_MEM_SAME_VA)) {
      /* Fallback without SAME_VA if tracking map or kernel zone rejects it. */
      retried = true;
      final_kflags = kflags & ~BASE_MEM_SAME_VA;
      memset(&alloc, 0, sizeof(alloc));
      alloc.in.va_pages = va_pages;
      alloc.in.commit_pages = commit_pages;
      alloc.in.extent = extent;
      alloc.in.flags = final_kflags;
      rc = kdev->io->ioctl_fn(dev->fd, KBASE_IOCTL_MEM_ALLOC, &alloc);
   }
   if (rc != 0) {
      int err = errno;
      void_kbase_diag_note_bo_alloc_fail(va_pages, commit_pages, flags,
                                         final_kflags, (uint32_t)err, retried);
      mesa_loge("void_kbase: KBASE_IOCTL_MEM_ALLOC(va=%llu, commit=%llu, pan=0x%x, kflags=0x%llx, retry=%d) failed (errno=%d)",
                (unsigned long long)va_pages, (unsigned long long)commit_pages,
                flags, (unsigned long long)final_kflags, retried ? 1 : 0, err);
      destroy_bo_sync_primitives(kbo);
      pan_kmod_dev_free(dev, kbo);
      errno = err;
      return NULL;
   }
   void_kbase_diag_inc_bo_alloc(true, 0);
   if (flags & PAN_KMOD_BO_FLAG_EXECUTABLE)
      void_kbase_diag_inc_bo_alloc_exec();

   kbo->gpu_va = alloc.out.gpu_va;
   kbo->kbase_flags = alloc.out.flags;
   /* CRITICAL (AOSP android16-6.12 mali_kbase_mem_linux.c:446-465):
    * kbase_mem_alloc() binds a cookie from the 63-slot kctx->cookies bitmap
    * (KBASE_COOKIE_MASK = ~1UL) whenever BASE_MEM_SAME_VA is set in out.flags,
    * and does NOT set BASE_MEM_NEED_MMAP (only MEM_IMPORT/MEM_ALIAS set
    * BASE_MEM_NEED_MMAP). Materializing immediately on BASE_MEM_SAME_VA |
    * BASE_MEM_NEED_MMAP releases the cookie slot and populates the real GPU VA
    * before pan_kmod_vm_bind() or pan_kmod_bo_mmap() runs. */
   kbo->needs_mmap_for_va =
      (alloc.out.flags & (BASE_MEM_SAME_VA | BASE_MEM_NEED_MMAP)) != 0;

   /* Materialize the SAME_VA cookie into a real GPU/CPU VA before
    * pan_kmod_vm_map() reads it. Match mmap protection to the BO's actual CPU
    * access flags: on 64-bit KCTX_FORCE_SAME_VA kernels, NO_MMAP and
    * GROW_ON_GPF BOs also receive BASE_MEM_SAME_VA without CPU_RD|WR, so
    * kbasep_reg_mmap requires PROT_NONE. Keep this free_on_close=1 VMA pinned
    * in kbo->cpu_map until bo_free() so vkUnmapMemory() never destroys the
    * live SAME_VA GPU region. */
   if (kbo->needs_mmap_for_va) {
      int map_prot = PROT_NONE;
      if (kbo->kbase_flags & BASE_MEM_PROT_CPU_RD)
         map_prot |= PROT_READ;
      if (kbo->kbase_flags & BASE_MEM_PROT_CPU_WR)
         map_prot |= PROT_WRITE;

      if (kbase_materialize_same_va_cookie(kdev, kbo, (size_t)aligned_size,
                                           map_prot) != 0) {
         destroy_bo_sync_primitives(kbo);
         pan_kmod_dev_free(dev, kbo);
         return NULL;
      }
   }

   kbo->commit_pages = commit_pages;
   void_kbase_diag_note_bo_alloc_pages(commit_pages);

   uint32_t handle = alloc_bo_handle(kdev);
   pan_kmod_bo_init(&kbo->base, dev, exclusive_vm, aligned_size, flags, handle);
   track_bo(kdev, kbo, flags);
   void_kbase_diag_set_stage(VOID_DIAG_STAGE_BO_ALLOC);
   return &kbo->base;
}

void
void_kbase_bo_free(struct pan_kmod_bo *bo)
{
   struct void_kbase_dev *kdev = to_kbase_dev(bo->dev);
   struct void_kbase_bo *kbo = to_kbase_bo(bo);

   untrack_bo(kdev, kbo);
   pan_kmod_bo_cleanup(bo);

   if (kbo->is_sticky && kbo->gpu_va) {
      uint64_t addr_arr[1] = { kbo->gpu_va };
      struct kbase_ioctl_sticky_resource_unmap sunmap = {
         .count = 1,
         .address = (uintptr_t)addr_arr,
      };
      (void)kdev->io->ioctl_fn(bo->dev->fd, KBASE_IOCTL_STICKY_RESOURCE_UNMAP,
                               &sunmap);
      kbo->is_sticky = false;
   }

   if (kbo->cpu_map) {
      /* For SAME_VA allocations, kbase sets free_on_close=1 on this initial
       * VMA, so munmap() frees the GPU region (KBASE_IOCTL_MEM_FREE rejects
       * SAME_VA regions with -EINVAL). */
      (void)kdev->io->munmap_fn(kbo->cpu_map, kbo->map_size);
      kbo->cpu_map = NULL;
   }

   if (kbo->gpu_va && !kbo->same_va_mapped) {
      struct kbase_ioctl_mem_free mf = { .gpu_addr = kbo->gpu_va };
      (void)kdev->io->ioctl_fn(bo->dev->fd, KBASE_IOCTL_MEM_FREE, &mf);
   }
   kbo->gpu_va = 0;

   if (kbo->user_buf_map) {
      (void)kdev->io->munmap_fn(kbo->user_buf_map, kbo->user_buf_size);
      kbo->user_buf_map = NULL;
   }

   if (kbo->dmabuf_fd >= 0) {
      close(kbo->dmabuf_fd);
      kbo->dmabuf_fd = -1;
   }

   destroy_bo_sync_primitives(kbo);
   void_kbase_diag_inc_bo_free(kbo->commit_pages);
   pan_kmod_dev_free(bo->dev, kbo);
}

struct pan_kmod_bo *
void_kbase_bo_import(struct pan_kmod_dev *dev, int fd)
{
   struct void_kbase_dev *kdev = to_kbase_dev(dev);
   off_t end = lseek(fd, 0, SEEK_END);
   uint64_t size = (end > 0) ? (uint64_t)end : VOID_KBASE_PAGE_SIZE;
   if (end >= 0)
      (void)lseek(fd, 0, SEEK_SET);

   return void_kbase_import_dmabuf_internal(kdev, fd, size, 0, false);
}

int
void_kbase_bo_export(struct pan_kmod_bo *bo)
{
   struct void_kbase_bo *kbo = to_kbase_bo(bo);
   if (kbo->dmabuf_fd < 0) {
      void_kbase_diag_inc_bo_export(false);
      errno = ENOTSUP;
      return -1;
   }
   int out_fd = fcntl(kbo->dmabuf_fd, F_DUPFD_CLOEXEC, 0);
   if (out_fd >= 0) {
      bo->flags |= PAN_KMOD_BO_FLAG_EXPORTED;
      void_kbase_diag_inc_bo_export(true);
   } else {
      void_kbase_diag_inc_bo_export(false);
   }
   return out_fd;
}

void *
void_kbase_bo_mmap(struct pan_kmod_bo *bo, int prot, int flags, void *host_addr)
{
   struct void_kbase_dev *kdev = to_kbase_dev(bo->dev);
   struct void_kbase_bo *kbo = to_kbase_bo(bo);

   /* Never hand back a PROT_NONE SAME_VA placeholder for a non-CPU-accessible BO. */
   if (prot != PROT_NONE &&
       ((bo->flags & PAN_KMOD_BO_FLAG_NO_MMAP) ||
        !(kbo->kbase_flags & (BASE_MEM_PROT_CPU_RD | BASE_MEM_PROT_CPU_WR)))) {
      void_kbase_diag_note_bo_mmap_fail(EACCES);
      errno = EACCES;
      return MAP_FAILED;
   }

   /* Imported UMM / USER_BUFFER BOs map directly from their backing dma_buf or
    * memfd (kbase rejects CPU faults on the free_on_close UMM reservation VMA). */
   if ((kbo->is_imported_umm || kbo->is_imported_user_buf) &&
       kbo->dmabuf_fd >= 0) {
      void *ptr = kdev->io->mmap_fn(host_addr, bo->size, prot, flags,
                                    kbo->dmabuf_fd, 0);
      if (ptr != MAP_FAILED)
         kbo->last_cpu_map = ptr;
      else
         void_kbase_diag_note_bo_mmap_fail((uint32_t)errno);
      return ptr;
   }

   /* Always issue a fresh mmap(dev->fd, kbo->gpu_va) which takes kbase's
    * non-cookie path (free_on_close = 0), keeping kbo->cpu_map (free_on_close=1)
    * alive across repeated vkMapMemory / vkUnmapMemory cycles until bo_free(). */
   void *ptr = kdev->io->mmap_fn(host_addr, bo->size, prot, flags, bo->dev->fd,
                                 (off_t)kbo->gpu_va);
   if (ptr != MAP_FAILED)
      kbo->last_cpu_map = ptr;
   else
      void_kbase_diag_note_bo_mmap_fail((uint32_t)errno);
   return ptr;
}

static void
kbase_do_mem_sync(struct void_kbase_dev *kdev, uint64_t handle,
                  uint64_t user_addr, uint64_t size, uint8_t op)
{
   struct kbase_ioctl_mem_sync ms;
   memset(&ms, 0, sizeof(ms));
   ms.handle = handle;
   ms.user_addr = user_addr;
   ms.size = size;
   ms.type = op;
   if (kdev->io->ioctl_fn(kdev->base.fd, KBASE_IOCTL_MEM_SYNC, &ms) != 0)
      void_kbase_diag_note_mem_sync_fail((uint32_t)errno);
   else
      void_kbase_diag_note_mem_sync_ok(op);
}

/* ============================================================================
 * Failed job description for the debug report
 * ============================================================================ */

static struct void_kbase_bo *
find_bo_locked(struct void_kbase_dev *kdev, uint64_t va)
{
   for (struct void_kbase_bo *kbo = kdev->live_bos; kbo; kbo = kbo->next) {
      if (va >= kbo->gpu_va && va - kbo->gpu_va < kbo->base.size)
         return kbo;
   }
   return NULL;
}

/* CPU view of GPU memory, or NULL. Only the pinned mapping is safe here: the
 * application may unmap its own at any time. */
static const uint8_t *
read_ptr_locked(struct void_kbase_dev *kdev, uint64_t va, uint64_t size,
                bool written_by_gpu)
{
   struct void_kbase_bo *kbo = find_bo_locked(kdev, va);
   if (!kbo || !kbo->same_va_mapped || !kbo->cpu_map ||
       kbo->is_imported_umm || kbo->is_imported_user_buf ||
       !(kbo->kbase_flags & BASE_MEM_PROT_CPU_RD) ||
       kbo->base.size - (va - kbo->gpu_va) < size)
      return NULL;
   const uint8_t *ptr = (const uint8_t *)kbo->cpu_map + (va - kbo->gpu_va);
   /* Job headers fill their own cache line, so this drops no CPU writes. */
   if (written_by_gpu && (kbo->kbase_flags & BASE_MEM_CACHED_CPU))
      kbase_do_mem_sync(kdev, kbo->gpu_va, (uint64_t)(uintptr_t)ptr, size,
                        BASE_SYNCSET_OP_CSYNC);
   return ptr;
}

static uint32_t
word_at(const uint8_t *ptr, unsigned offset)
{
   uint32_t v;
   memcpy(&v, ptr + offset, sizeof(v));
   return v;
}

static uint64_t
address_at(const uint8_t *ptr, unsigned offset)
{
   uint64_t v;
   memcpy(&v, ptr + offset, sizeof(v));
   return v;
}

static void
describe_address_locked(struct void_kbase_dev *kdev, uint64_t va,
                        struct void_kbase_fault_info *info)
{
   va &= (UINT64_C(1) << 48) - 1;
   if (va < VOID_KBASE_PAGE_SIZE) {
      info->addr_where = VOID_FAULT_WHERE_NULL;
      return;
   }

   uint64_t start = 0, size = 0;
   struct void_kbase_bo *kbo = find_bo_locked(kdev, va);
   if (kbo) {
      info->addr_where = VOID_FAULT_WHERE_INSIDE;
      info->addr_buffer = kbo->kind;
      start = kbo->gpu_va;
      size = kbo->base.size;
   }
   uint32_t kept = MIN2(kdev->freed_count, VOID_KBASE_FREED_RANGES);
   for (uint32_t i = 1; !size && i <= kept; i++) {
      const struct void_kbase_freed_range *r =
         &kdev->freed[(kdev->freed_count - i) % VOID_KBASE_FREED_RANGES];
      if (va >= r->va && va - r->va < r->size) {
         info->addr_where = VOID_FAULT_WHERE_FREED;
         info->addr_buffer = r->kind;
         start = r->va;
         size = r->size;
      }
   }
   if (!size) {
      uint64_t nearest = 64 * 1024;
      for (kbo = kdev->live_bos; kbo; kbo = kbo->next) {
         uint64_t end = kbo->gpu_va + kbo->base.size;
         if (va >= end && va - end < nearest) {
            nearest = va - end;
            info->addr_where = VOID_FAULT_WHERE_PAST_END;
            info->addr_buffer = kbo->kind;
            start = kbo->gpu_va;
            size = kbo->base.size;
         }
      }
   }
   if (!size) {
      info->addr_where = VOID_FAULT_WHERE_UNKNOWN;
      return;
   }
   info->addr_page = (va - start) >> VOID_KBASE_PAGE_SHIFT;
   info->addr_buffer_pages = size >> VOID_KBASE_PAGE_SHIFT;
}

/* Offsets from Mesa's genxml. The job header is the same on v7 and v9. Job
 * type 11 (Malloc Vertex) exists on v9 only; v7 draws report no settings. */
#define JOB_TYPE_FRAGMENT      9U
#define JOB_TYPE_MALLOC_VERTEX 11U
#define JOB_CHAIN_LIMIT        4096U

static void
describe_draw_locked(struct void_kbase_dev *kdev, uint64_t job,
                     struct void_kbase_fault_info *info)
{
   if (info->job_type == JOB_TYPE_FRAGMENT) {
      const uint8_t *p = read_ptr_locked(kdev, job, 64, false);
      if (!p)
         return;
      /* Bounds in 16x16 tiles */
      uint32_t min = word_at(p, 32), max = word_at(p, 36);
      uint32_t min_x = min & 0xfff, max_x = max & 0xfff;
      uint32_t min_y = (min >> 16) & 0xfff, max_y = (max >> 16) & 0xfff;
      info->draw_width = max_x >= min_x ? (max_x - min_x + 1) * 16 : 0;
      info->draw_height = max_y >= min_y ? (max_y - min_y + 1) * 16 : 0;
   } else if (info->job_type == JOB_TYPE_MALLOC_VERTEX) {
      /* Indirect draws are filled in by the GPU. The job owns these lines. */
      const uint8_t *p = read_ptr_locked(kdev, job, 384, true);
      if (!p)
         return;
      uint32_t primitive = word_at(p, 32);
      info->draw_mode = primitive & 0xff;
      info->draw_index_type = (primitive >> 8) & 7;
      info->draw_vertices = word_at(p, 44);
      info->draw_instances = word_at(p, 48);
      info->draw_varying_bytes = word_at(p, 52) >> 16;
      uint32_t min = word_at(p, 104), max = word_at(p, 108);
      uint32_t min_x = min & 0xffff, max_x = max & 0xffff;
      uint32_t min_y = min >> 16, max_y = max >> 16;
      info->draw_width = max_x >= min_x ? (max_x - min_x + 1) : 0;
      info->draw_height = max_y >= min_y ? (max_y - min_y + 1) : 0;
      info->draw_flags0 = word_at(p, 128);
      info->draw_flags1 = word_at(p, 132);
      info->draw_blends = word_at(p, 176) & 0xf;
   }
}

static uint32_t
available_ram_mb(void)
{
   unsigned long long kb = 0;
   char line[128];
   FILE *f = fopen("/proc/meminfo", "re");
   if (!f)
      return 0;
   while (fgets(line, sizeof(line), f)) {
      if (sscanf(line, "MemAvailable: %llu kB", &kb) == 1)
         break;
   }
   fclose(f);
   return (uint32_t)(kb / 1024);
}

void
void_kbase_inspect_fault(void *user_ctx, uint64_t jc, uint32_t event_code,
                         uint64_t elapsed_ms)
{
   struct void_kbase_dev *kdev = (struct void_kbase_dev *)user_ctx;
   int saved = errno;

   /* One lost device can fail every job still queued. */
   if (kdev->faults_inspected >= 8)
      return;
   kdev->faults_inspected++;

   struct void_kbase_fault_info info = {
      .code = event_code,
      .elapsed_ms = (uint32_t)MIN2(elapsed_ms, UINT32_MAX),
      .free_ram_mb = available_ram_mb(),
   };

   pthread_mutex_lock(&kdev->bo_table_lock);
   uint64_t failed = 0, fault_ptr = 0;
   for (uint64_t job = jc; job && info.jobs_total < JOB_CHAIN_LIMIT;) {
      const uint8_t *p = read_ptr_locked(kdev, job, 64, true);
      if (!p)
         break;
      info.jobs_total++;
      uint32_t status = word_at(p, 0);
      bool error = status > BASE_JD_EVENT_DONE;
      if (status == BASE_JD_EVENT_DONE) {
         info.jobs_done++;
      } else if (!failed ||
                 (error && info.job_state == VOID_FAULT_JOB_UNFINISHED)) {
         failed = job;
         fault_ptr = address_at(p, 8);
         info.job_state = error ? VOID_FAULT_JOB_FAILED : VOID_FAULT_JOB_UNFINISHED;
         info.job_status = status;
         info.job_task = word_at(p, 4);
         info.job_type = (word_at(p, 16) >> 1) & 0x7f;
         info.job_position = info.jobs_total;
      }
      uint64_t next = address_at(p, 24);
      if (next == job)
         break;
      job = next;
   }
   if (failed) {
      describe_draw_locked(kdev, failed, &info);
      if (info.job_state == VOID_FAULT_JOB_FAILED)
         describe_address_locked(kdev, fault_ptr, &info);
   } else if (info.jobs_total) {
      info.job_state = VOID_FAULT_JOB_ALL_DONE;
   }

   /* The geometry heap is the first growable buffer a device creates. */
   struct void_kbase_bo *heap = NULL;
   for (struct void_kbase_bo *kbo = kdev->live_bos; kbo; kbo = kbo->next) {
      if (kbo->kind == VOID_BUFFER_HEAP)
         heap = kbo;
   }
   if (heap) {
      union kbase_ioctl_mem_query q = {
         .in = { .gpu_addr = heap->gpu_va, .query = KBASE_MEM_QUERY_COMMIT_SIZE },
      };
      if (kdev->io->ioctl_fn(kdev->base.fd, KBASE_IOCTL_MEM_QUERY, &q) == 0)
         info.heap_pages = q.out.value;
      info.heap_max_pages = heap->base.size >> VOID_KBASE_PAGE_SHIFT;
   }
   pthread_mutex_unlock(&kdev->bo_table_lock);

   void_kbase_diag_note_fault(&info);
   errno = saved;
}

int
void_kbase_flush_bo_map_syncs(struct pan_kmod_dev *dev)
{
   struct void_kbase_dev *kdev = to_kbase_dev(dev);

   util_dynarray_foreach(&dev->pending_bo_syncs.array,
                         struct pan_kmod_deferred_bo_sync, sync) {
      struct void_kbase_bo *kbo = to_kbase_bo(sync->bo);

      if (kbo->is_imported_umm && kbo->dmabuf_fd >= 0) {
         struct dma_buf_sync dsync = {
            .flags = DMA_BUF_SYNC_END | DMA_BUF_SYNC_RW,
         };
         (void)kdev->io->ioctl_fn(kbo->dmabuf_fd, DMA_BUF_IOCTL_SYNC, &dsync);
      } else if (kbo->is_imported_user_buf ||
                 (kbo->kbase_flags & BASE_MEM_CACHED_CPU)) {
         /* Per mali_kbase_mem.c:625-650 & 801 (kbasep_find_enclosing_cpu_mapping),
          * KBASE_IOCTL_MEM_SYNC requires user_addr to fall within a live
          * /dev/mali0 VMA (vma->vm_ops == &kbase_vm_ops) of this context.
          * Prefer kbo->cpu_map (the permanently pinned SAME_VA /dev/mali0 VMA,
          * valid for both native SAME_VA BOs and USER_BUFFER imports even after
          * vkUnmapMemory()), then kbo->last_cpu_map (non-SAME_VA EXEC_VA BOs). */
         uint64_t cpu_base = 0;
         if (kbo->same_va_mapped && kbo->cpu_map)
            cpu_base = (uint64_t)(uintptr_t)kbo->cpu_map;
         else if (kbo->last_cpu_map)
            cpu_base = (uint64_t)(uintptr_t)kbo->last_cpu_map;
         else
            cpu_base = kbo->gpu_va;

         /* kbase_sync_now() switches strictly on BASE_SYNCSET_OP_MSYNC (1) or
          * BASE_SYNCSET_OP_CSYNC (2); bitwise OR (3) is rejected with -EINVAL. */
         kbase_do_mem_sync(kdev, kbo->gpu_va, cpu_base + sync->start,
                           sync->size, BASE_SYNCSET_OP_MSYNC);
         if (sync->type != PAN_KMOD_BO_SYNC_CPU_CACHE_FLUSH) {
            kbase_do_mem_sync(kdev, kbo->gpu_va, cpu_base + sync->start,
                              sync->size, BASE_SYNCSET_OP_CSYNC);
         }
      }
      sync->bo->has_pending_deferred_syncs = false;
   }

   util_dynarray_clear(&dev->pending_bo_syncs.array);
   return 0;
}

bool
void_kbase_bo_wait(struct pan_kmod_bo *bo, int64_t timeout_ns,
                   bool for_read_only_access)
{
   (void)for_read_only_access;
   struct void_kbase_bo *kbo = to_kbase_bo(bo);

   struct timespec deadline;
   bool expired = false;
   bool infinite = (timeout_ns == INT64_MAX);
   if (!infinite && timeout_ns > 0) {
      clock_gettime(CLOCK_MONOTONIC, &deadline);
      int64_t total = (int64_t)deadline.tv_nsec + timeout_ns;
      deadline.tv_sec += total / 1000000000LL;
      deadline.tv_nsec = (long)(total % 1000000000LL);
   }

   pthread_mutex_lock(&kbo->wait_lock);
   while (kbo->in_flight > 0) {
      if (timeout_ns <= 0 || expired) {
         pthread_mutex_unlock(&kbo->wait_lock);
         return false;
      }
      int rc = infinite ? pthread_cond_wait(&kbo->wait_cond, &kbo->wait_lock)
                        : pthread_cond_timedwait(&kbo->wait_cond,
                                                 &kbo->wait_lock, &deadline);
      /* Recheck: the job may have finished while this thread was stopped. */
      if (rc == ETIMEDOUT)
         expired = true;
   }
   pthread_mutex_unlock(&kbo->wait_lock);
   return true;
}

struct pan_kmod_vm *
void_kbase_vm_create(struct pan_kmod_dev *dev, uint32_t flags,
                     uint64_t va_start, uint64_t va_range)
{
   (void)va_start;
   (void)va_range;
   struct void_kbase_dev *kdev = to_kbase_dev(dev);

   /* kbase assigns GPU VAs automatically at MEM_ALLOC / MEM_IMPORT time,
    * matching panfrost_kmod's single AUTO_VA VM per context. */
   if (!(flags & PAN_KMOD_VM_FLAG_AUTO_VA)) {
      mesa_loge("void_kbase: VM requires PAN_KMOD_VM_FLAG_AUTO_VA");
      return NULL;
   }

   if (kdev->vm) {
      mesa_loge("void_kbase: only one VM per kbase context is supported");
      return NULL;
   }

   struct void_kbase_vm *kvm = pan_kmod_dev_alloc(dev, sizeof(*kvm));
   if (!kvm)
      return NULL;

   pan_kmod_vm_init(&kvm->base, dev, 0, flags);
   kdev->vm = kvm;
   return &kvm->base;
}

void
void_kbase_vm_destroy(struct pan_kmod_vm *vm)
{
   struct void_kbase_dev *kdev = to_kbase_dev(vm->dev);
   struct void_kbase_vm *kvm = to_kbase_vm(vm);

   if (kdev->vm == kvm)
      kdev->vm = NULL;

   pan_kmod_vm_cleanup(vm);
   pan_kmod_dev_free(vm->dev, kvm);
}

int
void_kbase_vm_bind(struct pan_kmod_vm *vm, enum pan_kmod_vm_op_mode mode,
                   struct pan_kmod_vm_op *ops, uint32_t op_count)
{
   for (uint32_t i = 0; i < op_count; i++) {
      if (pan_kmod_vm_op_check(vm, mode, &ops[i]))
         return -1;

      if (ops[i].type == PAN_KMOD_VM_OP_TYPE_MAP) {
         struct void_kbase_bo *kbo = to_kbase_bo(ops[i].map.bo);
         ops[i].va.start = kbo->gpu_va + (uint64_t)ops[i].map.bo_offset;
      }
      /* Unmap is a no-op here because kbase frees the GPU VA on MEM_FREE. */
   }
   return 0;
}

#endif /* !VOID_KBASE_STANDALONE_TEST */

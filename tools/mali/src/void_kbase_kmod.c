/*
 * Void Studio Independent Mali kbase Backend — pan_kmod_ops & IOCTL Bridge
 *
 * Connects /dev/mali0 (ARM mali_kbase JM driver) into unmodified upstream Mesa
 * PanVK via struct pan_kmod_ops, plus routes JM panfrost_submit and syncobj
 * operations cleanly to void_kbase_jm and void_kbase_sync.
 *
 * SPDX-License-Identifier: MIT
 */

#ifndef _GNU_SOURCE
#define _GNU_SOURCE
#endif

#include "void_kbase_internal.h"

#include <errno.h>
#include <fcntl.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/mman.h>
#include <time.h>
#include <unistd.h>

#ifndef VOID_KBASE_STANDALONE_TEST

__attribute__((constructor)) static void
void_kbase_loaded(void)
{
   void_kbase_init_event("icd_loaded", 1);
}

/* Only the short-lived startup probe opens fd 3. Don't send paths or arbitrary
 * driver messages to the diagnostic export. Preserve the original errno. */
void
void_kbase_probe_event(const char *stage, unsigned value)
{
   int saved = errno;
   void_kbase_init_event(stage, value);
   if (getenv("SD_PANVK_PROBE"))
      dprintf(3, "%s %u\n", stage, value);
   errno = saved;
}

/* Forward declarations from void_kbase_mem.c */
struct pan_kmod_bo *void_kbase_bo_alloc(struct pan_kmod_dev *dev,
                                        struct pan_kmod_vm *exclusive_vm,
                                        uint64_t size, uint32_t flags);
void void_kbase_bo_free(struct pan_kmod_bo *bo);
struct pan_kmod_bo *void_kbase_bo_import(struct pan_kmod_dev *dev, int fd);
int void_kbase_bo_export(struct pan_kmod_bo *bo);
void *void_kbase_bo_mmap(struct pan_kmod_bo *bo, int prot, int flags,
                         void *host_addr);
int void_kbase_flush_bo_map_syncs(struct pan_kmod_dev *dev);
bool void_kbase_bo_wait(struct pan_kmod_bo *bo, int64_t timeout_ns,
                        bool for_read_only_access);
struct pan_kmod_vm *void_kbase_vm_create(struct pan_kmod_dev *dev,
                                         uint32_t flags, uint64_t va_start,
                                         uint64_t va_range);
void void_kbase_vm_destroy(struct pan_kmod_vm *vm);
int void_kbase_vm_bind(struct pan_kmod_vm *vm, enum pan_kmod_vm_op_mode mode,
                       struct pan_kmod_vm_op *ops, uint32_t op_count);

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

static void
kbase_bo_release_cb(void *bo_ptr, void *user_ctx)
{
   (void)user_ctx;
   struct void_kbase_bo *kbo = (struct void_kbase_bo *)bo_ptr;
   if (!kbo)
      return;

   pthread_mutex_lock(&kbo->wait_lock);
   if (kbo->in_flight > 0)
      kbo->in_flight--;
   if (kbo->in_flight == 0)
      pthread_cond_broadcast(&kbo->wait_cond);
   pthread_mutex_unlock(&kbo->wait_lock);

   pan_kmod_bo_put(&kbo->base);
}

int
void_kbase_open_device(void)
{
   const struct void_kbase_io_ops *io = void_kbase_get_io_ops();
   const char *path = getenv("VOID_MALI_DEVICE");
   if (!path || path[0] == '\0')
      path = "/dev/mali0";
   void_kbase_init_event("open_begin", 1);
   int fd = io->open_fn(path, O_RDWR | O_CLOEXEC);
   void_kbase_probe_event("open", fd < 0 ? (unsigned)errno : 0U);
   if (fd >= 0)
      void_kbase_diag_set_stage(VOID_DIAG_STAGE_OPENED);
   else
      void_kbase_diag_note_error(VOID_DIAG_ERR_OPEN, (uint32_t)errno);
   return fd;
}

bool
pan_kmod_dev_is_void_kbase(const struct pan_kmod_dev *dev)
{
   return dev && dev->ops == &void_kbase_kmod_ops;
}

static struct pan_kmod_dev *
void_kbase_dev_create(int fd, uint32_t flags,
                      const struct pan_kmod_allocator *allocator)
{
   const struct void_kbase_io_ops *io = void_kbase_get_io_ops();

   /* 1) Handshake with /dev/mali0 via KBASE_IOCTL_VERSION_CHECK (with
    * VERSION_CHECK_RESERVED cmd 52 fallback for unified kbase kernels).
    * Request JM 11.48 (Android 16 6.12 JM ABI): kbase_api_handshake clamps
    * minor down to min(BASE_UK_VERSION_MINOR, user_minor) on all JM kernels
    * (11.20/11.24 on Helio G80/G85/G95, 11.46/11.48 on Helio G99 Android 16),
    * avoiding an artificial downgrade below 11.38/11.45 on newer kernels.
    * Non-kbase fds (e.g. DRM render nodes) reject both ioctls cleanly. */
   void_kbase_init_event("version_begin", 1);
   struct kbase_ioctl_version_check ver = { .major = 11, .minor = 48 };
   if (io->ioctl_fn(fd, KBASE_IOCTL_VERSION_CHECK, &ver) != 0) {
      int saved_err = errno;
      void_kbase_probe_event("version_errno", (unsigned)saved_err);
      ver.major = 11;
      ver.minor = 48;
      if (io->ioctl_fn(fd, KBASE_IOCTL_VERSION_CHECK_RESERVED, &ver) != 0) {
         saved_err = errno;
         void_kbase_probe_event("reserved_errno", (unsigned)saved_err);
         void_kbase_diag_note_error(VOID_DIAG_ERR_VERSION, (uint32_t)saved_err);
         errno = saved_err;
         return NULL;
      }
   }
   void_kbase_probe_event("major", ver.major);
   void_kbase_probe_event("minor", ver.minor);

   /* Reject CSF-only version major != 11 (JM ABI is major 11). */
   if (ver.major != 11) {
      mesa_logw("void_kbase: unsupported kbase major version %u.%u (expected JM 11.x)",
                ver.major, ver.minor);
      void_kbase_diag_note_error(VOID_DIAG_ERR_VERSION, (uint32_t)ENODEV);
      errno = ENODEV;
      return NULL;
   }

   /* 2) Set context creation flags (mandatory before GET_GPUPROPS on older
    * MediaTek 4.14/4.19/5.10 r25p0-r32p1 kernels and before any memory ioctl). */
   void_kbase_init_event("flags_begin", 1);
   struct kbase_ioctl_set_flags sflags = {
      .create_flags = BASE_CONTEXT_CREATE_FLAG_NONE,
   };
   if (io->ioctl_fn(fd, KBASE_IOCTL_SET_FLAGS, &sflags) != 0) {
      int saved_err = errno;
      void_kbase_probe_event("flags_errno", (unsigned)saved_err);
      void_kbase_diag_note_error(VOID_DIAG_ERR_SET_FLAGS, (uint32_t)saved_err);
      mesa_loge("void_kbase: KBASE_IOCTL_SET_FLAGS failed (errno=%d)", saved_err);
      errno = saved_err;
      return NULL;
   }

   /* 3) Map the mandatory tracking handle before SAME_VA allocations. */
   void_kbase_init_event("tracking_begin", 1);
   void *tracking_map = io->mmap_fn(NULL, VOID_KBASE_PAGE_SIZE, PROT_NONE,
                                    MAP_SHARED, fd,
                                    (off_t)BASE_MEM_MAP_TRACKING_HANDLE);
   if (tracking_map == MAP_FAILED) {
      void_kbase_probe_event("tracking_errno", (unsigned)errno);
      mesa_logw("void_kbase: tracking handle mmap failed (errno=%d); continuing without SAME_VA",
                errno);
      tracking_map = NULL;
   }

   /* 4) Initialize the EXEC_VA zone so fragment and blend shaders share
    * the same upper 32-bit VA page as required by Bifrost/Valhall blend state.
    * Try descending sizes from 4 GiB down to 4 MiB (1024 pages): older
    * MediaTek Helio G80/G85/G95 kernels cap EXEC_VA at 1 GiB, while newer
    * Android 16 MT6789 r54p1 kernels reject 4 GiB..256 MiB with EPERM and
    * accept smaller EXEC_VA zones (e.g., 4 MiB / 1024 pages). */
   static const uint64_t exec_va_candidates[] = {
      (1ULL << 20), /* 4 GiB */
      (1ULL << 18), /* 1 GiB */
      (1ULL << 16), /* 256 MiB */
      (1ULL << 14), /* 64 MiB */
      (1ULL << 12), /* 16 MiB */
      (1ULL << 10), /* 4 MiB (1024 pages) */
   };
   bool has_exec_va = false;
   uint64_t exec_va_pages = 0;
   void_kbase_init_event("exec_va_begin", 1);
   int exec_va_err = 0;
   for (size_t i = 0; i < sizeof(exec_va_candidates) / sizeof(exec_va_candidates[0]); i++) {
      struct kbase_ioctl_mem_exec_init exec_init = {
         .va_pages = exec_va_candidates[i],
      };
      if (io->ioctl_fn(fd, KBASE_IOCTL_MEM_EXEC_INIT, &exec_init) == 0) {
         has_exec_va = true;
         exec_va_pages = exec_va_candidates[i];
         break;
      }
      exec_va_err = errno;
   }
   void_kbase_probe_event("exec_va_pages", (unsigned)exec_va_pages);
   if (!has_exec_va && exec_va_err)
      void_kbase_probe_event("exec_va_errno", (unsigned)exec_va_err);

   /* 5) Query hardware GPU properties TLV stream. */
   void_kbase_init_event("properties_begin", 1);
   struct void_kbase_raw_props raw_props;
   struct pan_kmod_dev_props dev_props;
   if (void_kbase_query_gpuprops(io, fd, &raw_props, &dev_props) != 0) {
      int saved_err = errno;
      void_kbase_probe_event("properties_errno", (unsigned)saved_err);
      void_kbase_diag_note_error(VOID_DIAG_ERR_GPUPROPS, (uint32_t)saved_err);
      mesa_loge("void_kbase: KBASE_IOCTL_GET_GPUPROPS failed (errno=%d)", saved_err);
      if (tracking_map)
         (void)io->munmap_fn(tracking_map, VOID_KBASE_PAGE_SIZE);
      errno = saved_err;
      return NULL;
   }

   void_kbase_probe_event("product", (unsigned)(dev_props.gpu_id >> 16));
   void_kbase_probe_event("revision", (unsigned)(dev_props.gpu_id & 0xffff));
   void_kbase_probe_event("cores", __builtin_popcountll(raw_props.shader_present));
   void_kbase_probe_event("coherency", raw_props.coherency_mode);
   void_kbase_diag_set_dev_info(ver.major, ver.minor,
                                (uint32_t)(dev_props.gpu_id >> 16),
                                exec_va_pages);
   struct void_kbase_dev *kdev = pan_kmod_alloc(allocator, sizeof(*kdev));
   if (!kdev) {
      int saved_err = errno;
      if (tracking_map)
         (void)io->munmap_fn(tracking_map, VOID_KBASE_PAGE_SIZE);
      errno = saved_err;
      return NULL;
   }

   struct util_sync_provider *sync_ops = void_kbase_sync_provider_create();
   if (!sync_ops) {
      int saved_err = errno;
      pan_kmod_free(allocator, kdev);
      if (tracking_map)
         (void)io->munmap_fn(tracking_map, VOID_KBASE_PAGE_SIZE);
      errno = saved_err;
      return NULL;
   }

   struct pan_kmod_driver drv_info = {
      .version = {
         .major = ver.major,
         .minor = ver.minor,
      },
   };

   if (pan_kmod_dev_init(&kdev->base, fd, flags, &drv_info, allocator,
                         &void_kbase_kmod_ops, sync_ops) != 0) {
      int saved_err = errno;
      sync_ops->finalize(sync_ops);
      pan_kmod_free(allocator, kdev);
      if (tracking_map)
         (void)io->munmap_fn(tracking_map, VOID_KBASE_PAGE_SIZE);
      errno = saved_err;
      return NULL;
   }

   kdev->io = io;
   kdev->raw_props = raw_props;
   kdev->base.props = dev_props;
   kdev->tracking_map = tracking_map;
   kdev->has_exec_va = has_exec_va;
   pthread_mutex_init(&kdev->bo_table_lock, NULL);

   void_kbase_init_event("jm_begin", 1);
   if (void_kbase_jm_init(&kdev->jm, fd, io, sync_ops) != 0) {
      int saved_err = errno;
      void_kbase_probe_event("jm_errno", (unsigned)saved_err);
      mesa_loge("void_kbase: failed to start JM event loop (errno=%d)", saved_err);
      pthread_mutex_destroy(&kdev->bo_table_lock);
      /* Don't double-close fd on error — caller owns fd if dev_create fails. */
      kdev->base.flags &= ~PAN_KMOD_DEV_FLAG_OWNS_FD;
      pan_kmod_dev_cleanup(&kdev->base);
      pan_kmod_free(allocator, kdev);
      if (tracking_map)
         (void)io->munmap_fn(tracking_map, VOID_KBASE_PAGE_SIZE);
      errno = saved_err;
      return NULL;
   }

   kdev->jm.bo_release_cb = kbase_bo_release_cb;
   kdev->jm.bo_cb_ctx = kdev;
   kdev->jm.fault_cb = void_kbase_inspect_fault;

   mesa_logi("void_kbase: initialized /dev/mali0 (kbase %u.%u, gpu_id=0x%llx, cores=0x%llx, exec_va=%d, exec_va_pages=%llu)",
             ver.major, ver.minor, (unsigned long long)dev_props.gpu_id,
             (unsigned long long)dev_props.shader_present,
             has_exec_va ? 1 : 0, (unsigned long long)exec_va_pages);

   void_kbase_probe_event("initialized", 1);
   kdev->jm.allow_wide = ver.minor >= 22;
   const char *serial = getenv("VOID_MALI_SERIAL");
   kdev->jm.serial = serial && strcmp(serial, "1") == 0;
   void_kbase_init_event("serial", kdev->jm.serial);
   void_kbase_diag_set_stage(VOID_DIAG_STAGE_INITIALIZED);
   return &kdev->base;
}

static void
void_kbase_dev_destroy(struct pan_kmod_dev *dev)
{
   struct void_kbase_dev *kdev = to_kbase_dev(dev);

   void_kbase_jm_finish(&kdev->jm);
   void_kbase_diag_set_stage(VOID_DIAG_STAGE_DESTROYED);
   void_kbase_diag_flush();

   if (kdev->tracking_map) {
      (void)kdev->io->munmap_fn(kdev->tracking_map, VOID_KBASE_PAGE_SIZE);
      kdev->tracking_map = NULL;
   }

   pthread_mutex_destroy(&kdev->bo_table_lock);
   pan_kmod_dev_cleanup(dev);
   pan_kmod_free(dev->allocator, kdev);
}

static struct pan_kmod_va_range
void_kbase_dev_query_user_va_range(const struct pan_kmod_dev *dev)
{
   uint32_t va_bits = MMU_FEATURES_VA_BITS(dev->props.mmu_features);
   if (va_bits == 0 || va_bits > 48)
      va_bits = 48;
   return (struct pan_kmod_va_range){
      .start = VOID_KBASE_PAGE_SIZE,
      .size = (1ULL << va_bits) - VOID_KBASE_PAGE_SIZE,
   };
}

static uint64_t
void_kbase_query_timestamp(const struct pan_kmod_dev *dev)
{
   const struct void_kbase_dev *kdev =
      container_of(dev, const struct void_kbase_dev, base);

   union kbase_ioctl_get_cpu_gpu_timeinfo ti;
   memset(&ti, 0, sizeof(ti));
   ti.in.request_flags = BASE_TIMEINFO_TIMESTAMP_FLAG;
   if (kdev->io->ioctl_fn(dev->fd, KBASE_IOCTL_GET_CPU_GPU_TIMEINFO, &ti) == 0 &&
       ti.out.timestamp != 0) {
      return ti.out.timestamp;
   }

   struct timespec ts;
   clock_gettime(CLOCK_MONOTONIC_RAW, &ts);
   return (uint64_t)ts.tv_sec * 1000000000ULL + (uint64_t)ts.tv_nsec;
}

static void
void_kbase_bo_set_label(struct pan_kmod_dev *dev, struct pan_kmod_bo *bo,
                        const char *label)
{
   (void)dev;
   (void)bo;
   (void)label;
}

const struct pan_kmod_ops void_kbase_kmod_ops = {
   .dev_create = void_kbase_dev_create,
   .dev_destroy = void_kbase_dev_destroy,
   .dev_query_user_va_range = void_kbase_dev_query_user_va_range,
   .bo_alloc = void_kbase_bo_alloc,
   .bo_free = void_kbase_bo_free,
   .bo_import = void_kbase_bo_import,
   .bo_export = void_kbase_bo_export,
   .bo_mmap = void_kbase_bo_mmap,
   .flush_bo_map_syncs = void_kbase_flush_bo_map_syncs,
   .bo_wait = void_kbase_bo_wait,
   .vm_create = void_kbase_vm_create,
   .vm_destroy = void_kbase_vm_destroy,
   .vm_bind = void_kbase_vm_bind,
   .query_timestamp = void_kbase_query_timestamp,
   .bo_set_label = void_kbase_bo_set_label,
};

/* ============================================================================
 * JM PanVK submission & syncobj ioctl bridge
 * ============================================================================ */

int
void_kbase_panfrost_submit(struct pan_kmod_dev *dev,
                           struct drm_panfrost_submit *submit)
{
   if (!pan_kmod_dev_is_void_kbase(dev) || !submit) {
      errno = EINVAL;
      return -1;
   }

   struct void_kbase_dev *kdev = to_kbase_dev(dev);
   const uint32_t *handles = (const uint32_t *)(uintptr_t)submit->bo_handles;
   uint32_t nr_handles = submit->bo_handle_count;

   void **bos = NULL;
   uint32_t nr_bos = 0;
   uint64_t *extres_vas = NULL;
   uint32_t nr_extres = 0;

   if (nr_handles > 0 && handles) {
      bos = (void **)calloc(nr_handles, sizeof(void *));
      extres_vas = (uint64_t *)calloc(nr_handles, sizeof(uint64_t));
      if (!bos || !extres_vas) {
         free(bos);
         free(extres_vas);
         errno = ENOMEM;
         return -1;
      }

      simple_mtx_lock(&dev->handle_to_bo.lock);
      for (uint32_t i = 0; i < nr_handles; i++) {
         struct pan_kmod_bo **slot = (struct pan_kmod_bo **)
            util_sparse_array_get(&dev->handle_to_bo.array, handles[i]);
         if (slot && *slot) {
            struct void_kbase_bo *kbo = to_kbase_bo(*slot);
            pan_kmod_bo_get(*slot);
            pthread_mutex_lock(&kbo->wait_lock);
            kbo->in_flight++;
            pthread_mutex_unlock(&kbo->wait_lock);
            bos[nr_bos++] = kbo;

            if ((kbo->is_imported_umm || kbo->is_imported_user_buf) &&
                !kbo->is_sticky && kbo->gpu_va)
               extres_vas[nr_extres++] = kbo->gpu_va;
         }
      }
      simple_mtx_unlock(&dev->handle_to_bo.lock);
   }

   struct void_kbase_submit_desc sdesc = {
      .jc = submit->jc,
      .requirements = submit->requirements,
      .in_syncs = (const uint32_t *)(uintptr_t)submit->in_syncs,
      .in_sync_count = submit->in_sync_count,
      .out_sync = submit->out_sync,
      .extres_vas = extres_vas,
      .nr_extres = nr_extres,
      .bos = bos,
      .nr_bos = nr_bos,
   };

   int rc = void_kbase_jm_submit(&kdev->jm, &sdesc);
   if (rc != 0) {
      for (uint32_t i = 0; i < nr_bos; i++)
         kbase_bo_release_cb(bos[i], kdev);
   } else if (kdev->jm.serial && sdesc.out_sync) {
      /* Compatibility mode keeps the queue fence attached to one job until
       * its event arrives. Accepted jobs still own their BO refs on timeout. */
      rc = void_kbase_sync_wait_job(kdev->jm.sync, &sdesc.out_sync, 1);
      if (rc != 0)
         void_kbase_diag_note_error(VOID_DIAG_ERR_WAIT_OUTPUT, errno);
      else if (void_kbase_sync_get_fault(kdev->jm.sync, sdesc.out_sync)) {
         errno = EIO;
         rc = -1;
      }
   }

   free(bos);
   free(extres_vas);
   return rc;
}

int
void_kbase_syncobj_ioctl(struct pan_kmod_dev *dev, unsigned long req, void *arg)
{
   if (!pan_kmod_dev_is_void_kbase(dev) || !dev->sync_ops || !arg) {
      errno = EINVAL;
      return -1;
   }

   struct util_sync_provider *sp = dev->sync_ops;

   switch (req) {
   case DRM_IOCTL_SYNCOBJ_CREATE: {
      struct drm_syncobj_create *a = (struct drm_syncobj_create *)arg;
      return sp->create(sp, a->flags, &a->handle);
   }
   case DRM_IOCTL_SYNCOBJ_DESTROY: {
      struct drm_syncobj_destroy *a = (struct drm_syncobj_destroy *)arg;
      return sp->destroy(sp, a->handle);
   }
   case DRM_IOCTL_SYNCOBJ_WAIT: {
      struct drm_syncobj_wait *a = (struct drm_syncobj_wait *)arg;
      return sp->wait(sp, (uint32_t *)(uintptr_t)a->handles, a->count_handles,
                      a->timeout_nsec, a->flags, &a->first_signaled);
   }
   case DRM_IOCTL_SYNCOBJ_RESET: {
      struct drm_syncobj_array *a = (struct drm_syncobj_array *)arg;
      return sp->reset(sp, (const uint32_t *)(uintptr_t)a->handles,
                       a->count_handles);
   }
   case DRM_IOCTL_SYNCOBJ_SIGNAL: {
      struct drm_syncobj_array *a = (struct drm_syncobj_array *)arg;
      return sp->signal(sp, (const uint32_t *)(uintptr_t)a->handles,
                        a->count_handles);
   }
   case DRM_IOCTL_SYNCOBJ_TIMELINE_WAIT: {
      struct drm_syncobj_timeline_wait *a =
         (struct drm_syncobj_timeline_wait *)arg;
      return sp->timeline_wait(sp, (uint32_t *)(uintptr_t)a->handles,
                               (uint64_t *)(uintptr_t)a->points,
                               a->count_handles, a->timeout_nsec, a->flags,
                               &a->first_signaled);
   }
   case DRM_IOCTL_SYNCOBJ_TIMELINE_SIGNAL: {
      struct drm_syncobj_timeline_array *a =
         (struct drm_syncobj_timeline_array *)arg;
      return sp->timeline_signal(sp, (const uint32_t *)(uintptr_t)a->handles,
                                 (uint64_t *)(uintptr_t)a->points,
                                 a->count_handles);
   }
   case DRM_IOCTL_SYNCOBJ_QUERY: {
      struct drm_syncobj_timeline_array *a =
         (struct drm_syncobj_timeline_array *)arg;
      return sp->query(sp, (uint32_t *)(uintptr_t)a->handles,
                       (uint64_t *)(uintptr_t)a->points, a->count_handles,
                       a->flags);
   }
   case DRM_IOCTL_SYNCOBJ_TRANSFER: {
      struct drm_syncobj_transfer *a = (struct drm_syncobj_transfer *)arg;
      return sp->transfer(sp, a->dst_handle, a->dst_point, a->src_handle,
                          a->src_point, a->flags);
   }
   default:
      errno = ENOTTY;
      return -1;
   }
}

#endif /* !VOID_KBASE_STANDALONE_TEST */

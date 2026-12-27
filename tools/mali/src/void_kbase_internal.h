/*
 * Void Studio Independent Mali kbase Backend — Internal Interface
 *
 * SPDX-License-Identifier: MIT
 */

#ifndef VOID_KBASE_INTERNAL_H
#define VOID_KBASE_INTERNAL_H

#include <pthread.h>
#include <poll.h>
#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>
#include <sys/types.h>

#include "mali_kbase_uapi.h"
#include "void_kbase_hooks.h"

#ifdef VOID_KBASE_STANDALONE_TEST
/* Minimal standalone stubs when compiling pure unit tests outside Mesa */
#include <errno.h>
#include <stdlib.h>
#include <string.h>

struct util_sync_provider {
   int (*create)(struct util_sync_provider *p, uint32_t flags, uint32_t *handle);
   int (*destroy)(struct util_sync_provider *p, uint32_t handle);
   int (*handle_to_fd)(struct util_sync_provider *p, uint32_t handle, int *out_obj_fd);
   int (*fd_to_handle)(struct util_sync_provider *p, int obj_fd, uint32_t *handle);
   int (*import_sync_file)(struct util_sync_provider *p, uint32_t handle, int sync_file_fd);
   int (*export_sync_file)(struct util_sync_provider *p, uint32_t handle, int *out_sync_file_fd);
   int (*wait)(struct util_sync_provider *p, uint32_t *handles, unsigned num_handles,
               int64_t timeout_nsec, unsigned flags, uint32_t *first_signaled);
   int (*reset)(struct util_sync_provider *p, const uint32_t *handles, uint32_t handle_count);
   int (*signal)(struct util_sync_provider *p, const uint32_t *handles, uint32_t handle_count);
   int (*timeline_signal)(struct util_sync_provider *p, const uint32_t *handles,
                          uint64_t *points, uint32_t handle_count);
   int (*timeline_wait)(struct util_sync_provider *p, uint32_t *handles, uint64_t *points,
                        unsigned num_handles, int64_t timeout_nsec, unsigned flags,
                        uint32_t *first_signaled);
   int (*query)(struct util_sync_provider *p, uint32_t *handles, uint64_t *points,
                uint32_t handle_count, uint32_t flags);
   int (*transfer)(struct util_sync_provider *p, uint32_t dst_handle, uint64_t dst_point,
                   uint32_t src_handle, uint64_t src_point, uint32_t flags);
   void (*finalize)(struct util_sync_provider *p);
   struct util_sync_provider *(*clone)(struct util_sync_provider *p);
   uint32_t binary_wait_available;
};

struct pan_kmod_dev_props {
   uint64_t gpu_id;
   uint32_t gpu_variant;
   uint64_t gpu_features;
   uint64_t shader_present;
   uint32_t tiler_features;
   uint32_t mem_features;
   uint32_t mmu_features;
   uint32_t texture_features[4];
   uint32_t l2_features;
   uint32_t max_threads_per_core;
   uint8_t max_tasks_per_core;
   uint32_t max_threads_per_wg;
   uint32_t num_registers_per_core;
   uint32_t max_tls_instance_per_core;
   uint32_t afbc_features;
   bool gpu_can_query_timestamp;
   bool timestamp_device_coherent;
   uint64_t timestamp_frequency;
   double timestamp_cycles_to_ns_factor;
   uint32_t allowed_group_priorities_mask;
   uint32_t supported_bo_flags;
   uint32_t supported_vm_op_flags;
   bool is_io_coherent;
   uint64_t pgsize_bitmap;
};

#define DRM_SYNCOBJ_CREATE_SIGNALED         (1U << 0)
#define DRM_SYNCOBJ_WAIT_FLAGS_WAIT_ALL     (1U << 0)
#define DRM_SYNCOBJ_WAIT_FLAGS_WAIT_FOR_SUBMIT (1U << 1)
#define DRM_SYNCOBJ_WAIT_FLAGS_WAIT_AVAILABLE  (1U << 2)
#define DRM_SYNCOBJ_QUERY_FLAGS_LAST_SUBMITTED (1U << 0)

#else
#include "drm-uapi/drm.h"
#include "drm-uapi/panfrost_drm.h"
#include "kmod/pan_kmod.h"
#include "kmod/pan_kmod_backend.h"
#include "util/u_sync_provider.h"
#endif

#ifdef __cplusplus
extern "C" {
#endif

/* ============================================================================
 * Mockable low-level OS I/O vtable (real syscalls in production, injectable in
 * host unit/integration tests without root or Mali hardware).
 * ============================================================================ */

struct void_kbase_io_ops {
   int (*ioctl_fn)(int fd, unsigned long req, void *arg);
   void *(*mmap_fn)(void *addr, size_t len, int prot, int flags, int fd, off_t off);
   int (*munmap_fn)(void *addr, size_t len);
   ssize_t (*read_fn)(int fd, void *buf, size_t count);
   int (*poll_fn)(struct pollfd *fds, nfds_t nfds, int timeout_ms);
   int (*open_fn)(const char *path, int flags);
   int (*close_fn)(int fd);
};

extern const struct void_kbase_io_ops void_kbase_default_io_ops;

/* Override active I/O ops (intended for tests; NULL restores real syscalls). */
void void_kbase_set_io_ops(const struct void_kbase_io_ops *ops);
const struct void_kbase_io_ops *void_kbase_get_io_ops(void);

/* ============================================================================
 * GPU properties TLV decoder
 * ============================================================================ */

struct void_kbase_raw_props {
   uint64_t gpu_id;
   uint32_t product_id;
   uint32_t major_rev;
   uint32_t minor_rev;
   uint32_t status_rev;
   uint64_t gpu_features;
   uint64_t shader_present;
   uint64_t tiler_present;
   uint64_t l2_present;
   uint32_t l2_features;
   uint32_t core_features;
   uint32_t mem_features;
   uint32_t mmu_features;
   uint32_t as_present;
   uint32_t js_present;
   uint32_t tiler_features;
   uint32_t texture_features[4];
   uint32_t thread_max_threads;
   uint32_t thread_max_workgroup_size;
   uint32_t thread_max_barrier_size;
   uint32_t thread_features;
   uint32_t thread_tls_alloc;
   uint32_t coherency_mode;
   uint64_t available_memory_bytes;
   bool has_raw_gpu_id;
   bool has_raw_tiler_features;
   bool has_raw_thread_features;
   uint32_t tiler_bin_size_bytes;
   uint32_t tiler_max_active_levels;
   uint32_t max_registers;
   uint32_t max_task_queue;
};

/* Parse KBASE_IOCTL_GET_GPUPROPS TLV buffer into raw & pan_kmod_dev_props. */
int void_kbase_parse_gpuprops_tlv(const uint8_t *buf, size_t len,
                                  struct void_kbase_raw_props *raw_out,
                                  struct pan_kmod_dev_props *props_out);

/* Query properties directly from an open /dev/mali0 fd. */
int void_kbase_query_gpuprops(const struct void_kbase_io_ops *io, int fd,
                              struct void_kbase_raw_props *raw_out,
                              struct pan_kmod_dev_props *props_out);

/* ============================================================================
 * Userspace syncobj provider (implements Mesa util_sync_provider)
 * ============================================================================ */

struct util_sync_provider *void_kbase_sync_provider_create(void);

/* Internal helpers used by the JM event thread & job submitter */
int void_kbase_sync_complete_atom(struct util_sync_provider *p, uint32_t handle,
                                  uint64_t seqno, int fault_status);
int void_kbase_sync_reset_binary(struct util_sync_provider *p, uint32_t handle);
/* Bounded wait for one job in compatibility mode; time spent frozen is free. */
int void_kbase_sync_wait_job(struct util_sync_provider *p,
                             const uint32_t *handles, uint32_t count);
int void_kbase_sync_wait_binary(struct util_sync_provider *p,
                                const uint32_t *handles, uint32_t count,
                                int64_t timeout_ns, bool wait_all);
int void_kbase_sync_get_fault(struct util_sync_provider *p, uint32_t handle);
void void_kbase_sync_attach_atom(struct util_sync_provider *p, uint32_t handle,
                                 uint8_t atom_id, uint64_t seqno);
bool void_kbase_sync_peek_atom(struct util_sync_provider *p, uint32_t handle,
                               uint8_t *atom_id_out, uint64_t *seqno_out);

/* ============================================================================
 * JM Job Manager dispatcher & event loop
 * ============================================================================ */

#define VOID_KBASE_MAX_ATOMS 255U

struct void_kbase_atom_slot {
   bool active;
   bool fragment;
   uint8_t atom_id;
   uint64_t seqno;
   uint32_t out_sync;
   uint32_t event_code;
   uint64_t jc;
   uint64_t submit_ms;
   void **bos;
   uint32_t nr_bos;
};

enum void_jm_layout {
   VOID_JM_V2 = 0,
   VOID_JM_PADDED = 1,
   VOID_JM_PREFIXED = 2,
   VOID_JM_CHECKING = 3,
   VOID_JM_REJECTED = 4,
};

#define VOID_JM_COMPAT_TIMEOUT_NS INT64_C(5000000000)
#define VOID_JM_COMPAT_SLICE_NS INT64_C(500000000)

struct void_kbase_jm {
   enum void_jm_layout layout;
   bool allow_wide;
   bool serial;
   int fd;
   const struct void_kbase_io_ops *io;
   struct util_sync_provider *sync;

   pthread_mutex_t lock;
   pthread_cond_t slot_cond;
   pthread_t event_thread;
   bool thread_started;
   bool stopping;
   int wake_pipe[2];

   uint8_t next_atom_cursor;
   uint64_t next_seqno;
   uint64_t completed_seqno;
   uint32_t last_fault_code;
   uint64_t total_submitted;
   uint64_t total_completed;
   uint64_t total_faults;

   struct void_kbase_atom_slot slots[VOID_KBASE_MAX_ATOMS + 1];

   /* Optional callback invoked when a BO finishes an atom (for bo_wait). */
   void (*bo_release_cb)(void *bo_ptr, void *user_ctx);
   void *bo_cb_ctx;

   /* Optional callback for a failed job, called while its memory is still held
    * and before anything waiting for it can continue. */
   void (*fault_cb)(void *user_ctx, uint64_t jc, uint32_t event_code,
                    uint64_t elapsed_ms);
};

int void_kbase_jm_init(struct void_kbase_jm *jm, int fd,
                       const struct void_kbase_io_ops *io,
                       struct util_sync_provider *sync);
void void_kbase_jm_finish(struct void_kbase_jm *jm);

struct void_kbase_submit_desc {
   uint64_t jc;
   uint32_t requirements; /* PANFROST_JD_REQ_FS or 0 for vertex/tiler/compute */
   const uint32_t *in_syncs;
   uint32_t in_sync_count;
   uint32_t out_sync;
   const uint64_t *extres_vas;
   uint32_t nr_extres;
   void **bos;
   uint32_t nr_bos;
};

int void_kbase_jm_submit(struct void_kbase_jm *jm,
                         const struct void_kbase_submit_desc *desc);
int void_kbase_jm_wait_idle(struct void_kbase_jm *jm, int64_t timeout_ns);
bool void_kbase_jm_has_fault(struct void_kbase_jm *jm, uint32_t *last_fault_out);

/* ============================================================================
 * Opt-in bounded, non-sensitive numeric runtime breadcrumbs (VOID_MALI_DIAG_PATH)
 * ============================================================================ */

enum void_kbase_diag_stage {
   VOID_DIAG_STAGE_NONE = 0,
   VOID_DIAG_STAGE_OPENED = 1,
   VOID_DIAG_STAGE_INITIALIZED = 2,
   VOID_DIAG_STAGE_BO_ALLOC = 3,
   VOID_DIAG_STAGE_EXPORTABLE_BO = 4,
   VOID_DIAG_STAGE_FIRST_SUBMIT = 5,
   VOID_DIAG_STAGE_FIRST_COMPLETE = 6,
   VOID_DIAG_STAGE_DESTROYED = 7,
};

enum void_kbase_diag_err_op {
   VOID_DIAG_ERR_NONE = 0,
   VOID_DIAG_ERR_OPEN = 1,
   VOID_DIAG_ERR_VERSION = 2,
   VOID_DIAG_ERR_SET_FLAGS = 3,
   VOID_DIAG_ERR_GPUPROPS = 4,
   VOID_DIAG_ERR_MEM_ALLOC = 5,
   VOID_DIAG_ERR_SAME_VA_MMAP = 6,
   VOID_DIAG_ERR_BO_MMAP = 7,
   VOID_DIAG_ERR_DMABUF_ALLOC = 8,
   VOID_DIAG_ERR_MEM_IMPORT_UMM = 9,
   VOID_DIAG_ERR_MEM_IMPORT_USER_BUF = 10,
   VOID_DIAG_ERR_BO_EXPORT = 11,
   VOID_DIAG_ERR_MEM_SYNC = 12,
   VOID_DIAG_ERR_JOB_SUBMIT = 13,
   VOID_DIAG_ERR_GPU_FAULT = 14,
   VOID_DIAG_ERR_EVENT_EOF = 15,
   VOID_DIAG_ERR_WAIT_INPUT = 16,
   VOID_DIAG_ERR_WAIT_OUTPUT = 17,
};

enum void_kbase_dmabuf_source {
   VOID_DMABUF_SRC_NONE = 0,
   VOID_DMABUF_SRC_DMA_HEAP = 1,
   VOID_DMABUF_SRC_ION = 2,
   VOID_DMABUF_SRC_USER_BUF_MEMFD = 3,
   VOID_DMABUF_SRC_MEMFD_UMM = 4,
};

void void_kbase_diag_set_stage(enum void_kbase_diag_stage stage);
void void_kbase_diag_set_dev_info(uint32_t major, uint32_t minor,
                                  uint32_t gpu_prod, uint64_t exec_va_pages);
void void_kbase_diag_note_error(enum void_kbase_diag_err_op op, uint32_t code);
void void_kbase_diag_inc_bo_alloc(bool ok, uint32_t err);
void void_kbase_diag_inc_bo_alloc_exec(void);
void void_kbase_diag_note_bo_alloc_pages(uint64_t commit_pages);
void void_kbase_diag_inc_bo_free(uint64_t commit_pages);
void void_kbase_diag_note_bo_alloc_fail(uint64_t va_pages,
                                        uint64_t commit_pages,
                                        uint32_t pan_flags,
                                        uint64_t kbase_flags, uint32_t err,
                                        bool retried);
void void_kbase_diag_inc_same_va_mmap(void);
void void_kbase_diag_note_same_va_mmap_fail(uint32_t err);
void void_kbase_diag_note_bo_mmap_fail(uint32_t err);
void void_kbase_diag_note_dmabuf(enum void_kbase_dmabuf_source src, uint32_t err);
void void_kbase_diag_inc_umm_import(bool ok, uint32_t err);
void void_kbase_diag_inc_user_buf_import(bool ok, uint32_t err);
void void_kbase_diag_inc_sticky(bool ok, uint32_t err);
void void_kbase_diag_inc_bo_export(bool ok);
void void_kbase_diag_note_mem_sync_ok(uint8_t op);
void void_kbase_diag_note_mem_sync_fail(uint32_t err);
void void_kbase_diag_note_draw(bool indexed, bool instanced,
                               uint32_t varying_bytes, uint32_t prim_mode);
void void_kbase_diag_note_render_pass(bool color_load, bool color_clear,
                                      bool layered);
void void_kbase_diag_inc_jm_submit(bool ok, uint32_t err, enum void_jm_layout layout);
void void_kbase_diag_inc_jm_complete(uint32_t fault_code, bool fragment, uint64_t seqno);
void void_kbase_diag_note_jm_event_eof(void);

/* What a failed job was doing. Addresses never leave the driver: only which
 * kind of buffer they fall in, and how far into it. */
enum void_kbase_fault_job_state {
   VOID_FAULT_JOB_UNREADABLE = 0,
   VOID_FAULT_JOB_FAILED = 1,     /* the GPU wrote an error status */
   VOID_FAULT_JOB_UNFINISHED = 2, /* first job without a "done" status */
   VOID_FAULT_JOB_ALL_DONE = 3,
};

enum void_kbase_fault_where {
   VOID_FAULT_WHERE_NOT_WRITTEN = 0,
   VOID_FAULT_WHERE_INSIDE = 1,
   VOID_FAULT_WHERE_PAST_END = 2, /* within 64 KiB after a live buffer */
   VOID_FAULT_WHERE_FREED = 3,
   VOID_FAULT_WHERE_NULL = 4,     /* no address, or the first page */
   VOID_FAULT_WHERE_UNKNOWN = 5,
};

enum void_kbase_buffer_kind {
   VOID_BUFFER_NONE = 0,
   VOID_BUFFER_CPU_VISIBLE = 1, /* commands, descriptors, app buffers */
   VOID_BUFFER_SHADER = 2,
   VOID_BUFFER_HEAP = 3,        /* geometry memory, grown by the GPU */
   VOID_BUFFER_GPU_ONLY = 4,
   VOID_BUFFER_SHARED = 5,      /* window images */
};

struct void_kbase_fault_info {
   uint32_t code;
   uint32_t elapsed_ms;
   uint32_t job_state;
   uint32_t job_type; /* hardware job type, e.g. 9 fragment, 11 draw */
   uint32_t job_status;
   uint32_t job_task;
   uint32_t job_position; /* 1-based */
   uint32_t jobs_done;
   uint32_t jobs_total;
   uint32_t addr_where;
   uint32_t addr_buffer;
   uint64_t addr_page;
   uint64_t addr_buffer_pages;
   uint64_t heap_pages;
   uint64_t heap_max_pages;
   uint32_t free_ram_mb;
   uint32_t draw_mode;
   uint32_t draw_vertices;
   uint32_t draw_instances;
   uint32_t draw_index_type;
   uint32_t draw_varying_bytes;
   uint32_t draw_flags0;
   uint32_t draw_flags1;
   uint32_t draw_blends;
   uint32_t draw_width;
   uint32_t draw_height;
};
void void_kbase_diag_note_fault(const struct void_kbase_fault_info *info);
void void_kbase_diag_inc_indirect_draw(void);
void void_kbase_diag_inc_indirect_dispatch(void);
void void_kbase_diag_flush(void);
void void_kbase_init_event(const char *stage, unsigned value);

/* ============================================================================
 * Mesa pan_kmod backend integration (compiled when building inside Mesa)
 * ============================================================================ */

#ifndef VOID_KBASE_STANDALONE_TEST

struct void_kbase_vm {
   struct pan_kmod_vm base;
};

struct void_kbase_bo {
   struct pan_kmod_bo base;
   uint64_t gpu_va;
   uint64_t kbase_flags;
   uint64_t commit_pages; /* committed pages accounted in live/peak diag counters */
   void *cpu_map;       /* free_on_close=1 SAME_VA backing VMA (kept until bo_free) */
   void *last_cpu_map;  /* most recent CPU-accessible mapping for KBASE_IOCTL_MEM_SYNC */
   size_t map_size;
   void *user_buf_map;  /* MAP_SHARED memfd mapping for BASE_MEM_IMPORT_TYPE_USER_BUFFER */
   size_t user_buf_size;
   int dmabuf_fd;       /* >= 0 for imported or exportable DMA-BUF / memfd BOs */
   bool same_va_mapped; /* true iff cpu_map holds the free_on_close=1 SAME_VA VMA */
   bool is_imported_umm;
   bool is_imported_user_buf;
   bool is_sticky;
   bool needs_mmap_for_va;
   pthread_mutex_t wait_lock;
   pthread_cond_t wait_cond;
   uint32_t in_flight;
   enum void_kbase_buffer_kind kind;
   struct void_kbase_bo *prev, *next; /* void_kbase_dev.live_bos */
};

#define VOID_KBASE_FREED_RANGES 256U
struct void_kbase_freed_range {
   uint64_t va;
   uint64_t size;
   enum void_kbase_buffer_kind kind;
};

struct void_kbase_dev {
   struct pan_kmod_dev base;
   const struct void_kbase_io_ops *io;
   struct void_kbase_raw_props raw_props;
   struct void_kbase_vm *vm;
   struct void_kbase_jm jm;
   void *tracking_map;
   uint32_t next_bo_handle;
   pthread_mutex_t bo_table_lock;
   /* Under bo_table_lock, oldest live buffer last. */
   struct void_kbase_bo *live_bos;
   struct void_kbase_freed_range freed[VOID_KBASE_FREED_RANGES];
   uint32_t freed_count;
   uint32_t faults_inspected; /* event thread only */
   bool has_exec_va;
};

extern const struct pan_kmod_ops void_kbase_kmod_ops;

/* Check if a pan_kmod_dev is backed by void_kbase (/dev/mali0). */
bool pan_kmod_dev_is_void_kbase(const struct pan_kmod_dev *dev);

/* Open /dev/mali0 (or VOID_MALI_DEVICE override). Returns fd >= 0 or -1. */
int void_kbase_open_device(void);

/* Emit a numeric startup-probe diagnostic to fd 3 when SD_PANVK_PROBE is set.
 * Preserves errno and never writes paths or arbitrary strings. */
void void_kbase_probe_event(const char *stage, unsigned value);

/* Route JM panfrost_submit & syncobj ioctls when running on void_kbase. */
int void_kbase_panfrost_submit(struct pan_kmod_dev *dev,
                               struct drm_panfrost_submit *submit);
int void_kbase_syncobj_ioctl(struct pan_kmod_dev *dev, unsigned long req,
                             void *arg);

/* Memory & VM operations implemented in void_kbase_mem.c */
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

/* Describe a failed job chain for the debug report (void_kbase_jm.fault_cb). */
void void_kbase_inspect_fault(void *user_ctx, uint64_t jc, uint32_t event_code,
                              uint64_t elapsed_ms);

/* Allocate an exportable DMA-BUF fd (dma_heap -> ion -> memfd fallback). */
int void_kbase_alloc_dmabuf(const struct void_kbase_io_ops *io, size_t size,
                            bool cached);

#else
int void_kbase_alloc_dmabuf(const struct void_kbase_io_ops *io, size_t size,
                            bool cached);
#endif /* VOID_KBASE_STANDALONE_TEST */

#ifdef __cplusplus
}
#endif

#endif /* VOID_KBASE_INTERNAL_H */

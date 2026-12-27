/*
 * Void Studio Independent Mali kbase Backend — Standalone Host Unit Tests
 *
 * Exercises the clean-room kbase UAPI ABI, Mali-G57 MC2 (0x9093) GPU property
 * TLV decoder, userspace syncobj provider (binary + timeline + sync_file),
 * DMA-BUF allocator fallback, and JM job dispatcher with a simulated /dev/mali0
 * kernel driver (including hardware pre_dep chaining and fault injection).
 *
 * SPDX-License-Identifier: MIT
 */

#define _GNU_SOURCE
#define VOID_KBASE_STANDALONE_TEST 1

#include "../include/mali_kbase_uapi.h"
#include "../src/void_kbase_internal.h"

#include <assert.h>
#include <errno.h>
#include <fcntl.h>
#include <poll.h>
#include <pthread.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <signal.h>
#include <sys/stat.h>
#include <sys/wait.h>
#include <time.h>
#include <unistd.h>

static int g_tests_passed = 0;

#define RUN_TEST(fn)                                                           \
   do {                                                                        \
      printf("  [RUN ] %s\n", #fn);                                            \
      fn();                                                                    \
      g_tests_passed++;                                                        \
      printf("  [PASS] %s\n", #fn);                                            \
   } while (0)

/* ============================================================================
 * TLV builder helper for simulated Mali-G57 MC2 (Samsung A175F / Helio G99)
 * ============================================================================ */

struct tlv_buf {
   uint8_t data[2048];
   size_t len;
};

static void
tlv_put(struct tlv_buf *b, uint32_t prop_id, uint32_t size_code, uint64_t val)
{
   uint32_t key = (prop_id << 2) | (size_code & 0x3U);
   uint32_t nbytes = 1U << (size_code & 0x3U);
   assert(b->len + 4 + nbytes <= sizeof(b->data));
   b->data[b->len++] = (uint8_t)(key & 0xFFU);
   b->data[b->len++] = (uint8_t)((key >> 8) & 0xFFU);
   b->data[b->len++] = (uint8_t)((key >> 16) & 0xFFU);
   b->data[b->len++] = (uint8_t)((key >> 24) & 0xFFU);
   for (uint32_t i = 0; i < nbytes; i++)
      b->data[b->len++] = (uint8_t)((val >> (8U * i)) & 0xFFU);
}

static void
build_g57_mc2_tlv(struct tlv_buf *b)
{
   memset(b, 0, sizeof(*b));
   /* Mali-G57 MC2 (Valhall v9, product_id 0x9093, r0p1 -> 0x90930010) */
   tlv_put(b, KBASE_GPUPROP_PRODUCT_ID, KBASE_GPUPROP_VALUE_SIZE_U32, 0x9093U);
   tlv_put(b, KBASE_GPUPROP_MAJOR_REVISION, KBASE_GPUPROP_VALUE_SIZE_U16, 0U);
   tlv_put(b, KBASE_GPUPROP_MINOR_REVISION, KBASE_GPUPROP_VALUE_SIZE_U16, 1U);
   tlv_put(b, KBASE_GPUPROP_VERSION_STATUS, KBASE_GPUPROP_VALUE_SIZE_U16, 0U);
   tlv_put(b, KBASE_GPUPROP_RAW_GPU_ID, KBASE_GPUPROP_VALUE_SIZE_U32, 0x90930010U);
   tlv_put(b, KBASE_GPUPROP_RAW_SHADER_PRESENT, KBASE_GPUPROP_VALUE_SIZE_U64, 0x3ULL);
   tlv_put(b, KBASE_GPUPROP_RAW_TILER_PRESENT, KBASE_GPUPROP_VALUE_SIZE_U64, 0x1ULL);
   tlv_put(b, KBASE_GPUPROP_RAW_L2_PRESENT, KBASE_GPUPROP_VALUE_SIZE_U64, 0x1ULL);
   tlv_put(b, KBASE_GPUPROP_RAW_L2_FEATURES, KBASE_GPUPROP_VALUE_SIZE_U32, 0x07130206U);
   tlv_put(b, KBASE_GPUPROP_RAW_MEM_FEATURES, KBASE_GPUPROP_VALUE_SIZE_U32, 0x00000001U);
   tlv_put(b, KBASE_GPUPROP_RAW_MMU_FEATURES, KBASE_GPUPROP_VALUE_SIZE_U32, 0x00002830U);
   tlv_put(b, KBASE_GPUPROP_RAW_TILER_FEATURES, KBASE_GPUPROP_VALUE_SIZE_U32, 0x00000809U);
   tlv_put(b, KBASE_GPUPROP_RAW_TEXTURE_FEATURES_0, KBASE_GPUPROP_VALUE_SIZE_U32, 0xFFFFFFFFU);
   tlv_put(b, KBASE_GPUPROP_RAW_TEXTURE_FEATURES_1, KBASE_GPUPROP_VALUE_SIZE_U32, 0x0000FFFFU);
   tlv_put(b, KBASE_GPUPROP_RAW_THREAD_MAX_THREADS, KBASE_GPUPROP_VALUE_SIZE_U32, 512U);
   tlv_put(b, KBASE_GPUPROP_RAW_THREAD_MAX_WORKGROUP_SIZE, KBASE_GPUPROP_VALUE_SIZE_U32, 512U);
   tlv_put(b, KBASE_GPUPROP_RAW_THREAD_FEATURES, KBASE_GPUPROP_VALUE_SIZE_U32, (4U << 24) | 16384U);
   tlv_put(b, KBASE_GPUPROP_RAW_THREAD_TLS_ALLOC, KBASE_GPUPROP_VALUE_SIZE_U32, 512U);
   tlv_put(b, KBASE_GPUPROP_RAW_COHERENCY_MODE, KBASE_GPUPROP_VALUE_SIZE_U32, 31U); /* none */
   tlv_put(b, KBASE_GPUPROP_GPU_AVAILABLE_MEMORY_SIZE, KBASE_GPUPROP_VALUE_SIZE_U64, 6ULL << 30);
}

/* ============================================================================
 * Simulated /dev/mali0 JM kernel driver for offline unit testing
 * ============================================================================ */

struct mock_kbase_kernel {
   int ev_pipe[2];
   struct tlv_buf props_tlv;
   pthread_mutex_t lock;
   int submit_count;
   bool hold_events;
   int inject_submit_errno;
   uint32_t inject_event_code;
   struct base_jd_atom_v2 last_atoms[8];
   int recorded_atoms;
   bool post_term_called;
   bool inject_post_term_enotty;
};

static struct mock_kbase_kernel g_mock;

static int
mock_ioctl(int fd, unsigned long req, void *arg)
{
   (void)fd;
   pthread_mutex_lock(&g_mock.lock);

   if (req == KBASE_IOCTL_GET_GPUPROPS) {
      struct kbase_ioctl_get_gpuprops *gp = (struct kbase_ioctl_get_gpuprops *)arg;
      if (gp->size == 0) {
         int needed = (int)g_mock.props_tlv.len;
         pthread_mutex_unlock(&g_mock.lock);
         return needed;
      }
      assert(gp->size >= g_mock.props_tlv.len);
      memcpy((void *)(uintptr_t)gp->buffer, g_mock.props_tlv.data,
             g_mock.props_tlv.len);
      int written = (int)g_mock.props_tlv.len;
      pthread_mutex_unlock(&g_mock.lock);
      return written;
   }

   if (req == KBASE_IOCTL_JOB_SUBMIT) {
      if (g_mock.inject_submit_errno != 0) {
         errno = g_mock.inject_submit_errno;
         pthread_mutex_unlock(&g_mock.lock);
         return -1;
      }
      struct kbase_ioctl_job_submit *js = (struct kbase_ioctl_job_submit *)arg;
      assert(js->stride == sizeof(struct base_jd_atom_v2));
      const struct base_jd_atom_v2 *atoms =
         (const struct base_jd_atom_v2 *)(uintptr_t)js->addr;

      for (uint32_t i = 0; i < js->nr_atoms; i++) {
         if (g_mock.recorded_atoms < 8)
            g_mock.last_atoms[g_mock.recorded_atoms++] = atoms[i];
         g_mock.submit_count++;
         if (g_mock.hold_events)
            continue;

         struct base_jd_event_v2 ev;
         memset(&ev, 0, sizeof(ev));
         ev.event_code = g_mock.inject_event_code ? g_mock.inject_event_code
                                                  : BASE_JD_EVENT_DONE;
         ev.atom_number = atoms[i].atom_number;
         ev.udata = atoms[i].udata;
         ssize_t w = write(g_mock.ev_pipe[1], &ev, sizeof(ev));
         assert(w == (ssize_t)sizeof(ev));
      }
      pthread_mutex_unlock(&g_mock.lock);
      return 0;
   }

   if (req == KBASE_IOCTL_POST_TERM) {
      g_mock.post_term_called = true;
      if (g_mock.inject_post_term_enotty) {
         pthread_mutex_unlock(&g_mock.lock);
         errno = ENOTTY;
         return -1;
      }
      struct base_jd_event_v2 ev;
      memset(&ev, 0, sizeof(ev));
      ev.event_code = BASE_JD_EVENT_DRV_TERMINATED;
      (void)write(g_mock.ev_pipe[1], &ev, sizeof(ev));
      pthread_mutex_unlock(&g_mock.lock);
      return 0;
   }

   pthread_mutex_unlock(&g_mock.lock);
   errno = ENOTTY;
   return -1;
}

static ssize_t
mock_read(int fd, void *buf, size_t count)
{
   (void)fd;
   return read(g_mock.ev_pipe[0], buf, count);
}

static int
mock_poll(struct pollfd *fds, nfds_t nfds, int timeout_ms)
{
   struct pollfd local[2];
   assert(nfds <= 2);
   memcpy(local, fds, nfds * sizeof(struct pollfd));
   local[0].fd = g_mock.ev_pipe[0];
   int rc = poll(local, nfds, timeout_ms);
   for (nfds_t i = 0; i < nfds; i++)
      fds[i].revents = local[i].revents;
   return rc;
}

static const struct void_kbase_io_ops g_mock_io = {
   .ioctl_fn = mock_ioctl,
   .mmap_fn = NULL,
   .munmap_fn = NULL,
   .read_fn = mock_read,
   .poll_fn = mock_poll,
   .open_fn = NULL,
   .close_fn = NULL,
};

/* ============================================================================
 * Test cases
 * ============================================================================ */

static void
test_uapi_abi_constants(void)
{
   assert(_IOC_TYPE(KBASE_IOCTL_VERSION_CHECK) == 0x80);
   assert(_IOC_NR(KBASE_IOCTL_VERSION_CHECK) == 0);
   assert(_IOC_NR(KBASE_IOCTL_SET_FLAGS) == 1);
   assert(_IOC_NR(KBASE_IOCTL_JOB_SUBMIT) == 2);
   assert(_IOC_NR(KBASE_IOCTL_GET_GPUPROPS) == 3);
   assert(_IOC_NR(KBASE_IOCTL_POST_TERM) == 4);
   assert(_IOC_NR(KBASE_IOCTL_MEM_ALLOC) == 5);
   assert(_IOC_NR(KBASE_IOCTL_MEM_FREE) == 7);
   assert(_IOC_NR(KBASE_IOCTL_MEM_SYNC) == 15);
   assert(_IOC_NR(KBASE_IOCTL_MEM_COMMIT) == 20);
   assert(_IOC_NR(KBASE_IOCTL_MEM_IMPORT) == 22);
   assert(_IOC_NR(KBASE_IOCTL_MEM_FLAGS_CHANGE) == 23);
   assert(_IOC_NR(KBASE_IOCTL_STICKY_RESOURCE_MAP) == 29);
   assert(_IOC_NR(KBASE_IOCTL_MEM_EXEC_INIT) == 38);
   assert(_IOC_NR(KBASE_IOCTL_GET_CPU_GPU_TIMEINFO) == 50);

   assert(BASE_MEM_SAME_VA == (1ULL << 13));
   assert(BASE_MEM_NEED_MMAP == (1ULL << 14));
   assert(BASE_MEM_MAP_TRACKING_HANDLE == (3ULL << 12));
   assert(sizeof(struct base_jd_atom_v2) == 56);
   assert(sizeof(struct base_jd_event_v2) == 24);
   assert(sizeof(struct base_mem_import_user_buffer) == 16);
   assert(sizeof(struct void_ion_allocation_data) == 24);
   assert(sizeof(struct void_ion_legacy_allocation_data) == 32);
   assert(VOID_ION_IOC_ALLOC != VOID_ION_IOC_ALLOC_LEGACY);
}

static void
test_gpuprops_g57_mc2_decode(void)
{
   struct tlv_buf tlv;
   build_g57_mc2_tlv(&tlv);

   struct void_kbase_raw_props raw;
   struct pan_kmod_dev_props props;
   assert(void_kbase_parse_gpuprops_tlv(tlv.data, tlv.len, &raw, &props) == 0);

   assert(props.gpu_id == 0x90930010ULL);
   assert(props.gpu_variant == 0U);             /* JM GPUs always have variant 0 */
   assert(((props.gpu_id >> 28) & 0xFU) == 9U); /* Valhall v9 */
   assert(props.shader_present == 0x3ULL);      /* MC2 = 2 shader cores */
   assert((props.mmu_features & 0xFFU) == 48U); /* 48-bit VA */
   assert(props.max_threads_per_core == 512U);
   assert(props.max_threads_per_wg == 512U);
   assert(props.max_tasks_per_core == 4U);
   assert(props.num_registers_per_core == 16384U);
   assert(props.pgsize_bitmap == 4096ULL);
   assert(!props.is_io_coherent);
   assert(raw.available_memory_bytes == (6ULL << 30));

   /* Verify truncated / malformed TLV is rejected cleanly */
   assert(void_kbase_parse_gpuprops_tlv(tlv.data, tlv.len - 2, &raw, &props) < 0);
   assert(errno == EPROTO);
   assert(void_kbase_parse_gpuprops_tlv(NULL, 0, &raw, &props) < 0);
   assert(errno == EINVAL);
}

static void
test_gpuprops_g76_mc4_decode(void)
{
   struct tlv_buf tlv;
   memset(&tlv, 0, sizeof(tlv));
   /* Mali-G76 MC4 (Bifrost v7, Helio G95 / Redmi Note 10S, r1p0 -> 0x72111000) */
   tlv_put(&tlv, KBASE_GPUPROP_PRODUCT_ID, KBASE_GPUPROP_VALUE_SIZE_U32, 0x7211U);
   tlv_put(&tlv, KBASE_GPUPROP_MAJOR_REVISION, KBASE_GPUPROP_VALUE_SIZE_U16, 1U);
   tlv_put(&tlv, KBASE_GPUPROP_MINOR_REVISION, KBASE_GPUPROP_VALUE_SIZE_U16, 0U);
   tlv_put(&tlv, KBASE_GPUPROP_VERSION_STATUS, KBASE_GPUPROP_VALUE_SIZE_U16, 0U);
   tlv_put(&tlv, KBASE_GPUPROP_RAW_GPU_ID, KBASE_GPUPROP_VALUE_SIZE_U32, 0x72111000U);
   tlv_put(&tlv, KBASE_GPUPROP_RAW_SHADER_PRESENT, KBASE_GPUPROP_VALUE_SIZE_U64, 0xFULL);
   tlv_put(&tlv, KBASE_GPUPROP_RAW_TILER_PRESENT, KBASE_GPUPROP_VALUE_SIZE_U64, 0x1ULL);
   tlv_put(&tlv, KBASE_GPUPROP_RAW_L2_PRESENT, KBASE_GPUPROP_VALUE_SIZE_U64, 0x1ULL);
   tlv_put(&tlv, KBASE_GPUPROP_RAW_L2_FEATURES, KBASE_GPUPROP_VALUE_SIZE_U32, 0x07130206U);
   tlv_put(&tlv, KBASE_GPUPROP_RAW_MEM_FEATURES, KBASE_GPUPROP_VALUE_SIZE_U32, 0x00000001U);
   tlv_put(&tlv, KBASE_GPUPROP_RAW_MMU_FEATURES, KBASE_GPUPROP_VALUE_SIZE_U32, 0x00002830U);
   tlv_put(&tlv, KBASE_GPUPROP_RAW_TILER_FEATURES, KBASE_GPUPROP_VALUE_SIZE_U32, 0x00000809U);
   tlv_put(&tlv, KBASE_GPUPROP_RAW_TEXTURE_FEATURES_0, KBASE_GPUPROP_VALUE_SIZE_U32, 0xFFFFFFFFU);
   tlv_put(&tlv, KBASE_GPUPROP_RAW_TEXTURE_FEATURES_1, KBASE_GPUPROP_VALUE_SIZE_U32, 0x0000FFFFU);
   tlv_put(&tlv, KBASE_GPUPROP_RAW_THREAD_MAX_THREADS, KBASE_GPUPROP_VALUE_SIZE_U32, 768U);
   tlv_put(&tlv, KBASE_GPUPROP_RAW_THREAD_MAX_WORKGROUP_SIZE, KBASE_GPUPROP_VALUE_SIZE_U32, 384U);
   tlv_put(&tlv, KBASE_GPUPROP_RAW_THREAD_FEATURES, KBASE_GPUPROP_VALUE_SIZE_U32, (4U << 24) | 24576U);
   tlv_put(&tlv, KBASE_GPUPROP_RAW_THREAD_TLS_ALLOC, KBASE_GPUPROP_VALUE_SIZE_U32, 768U);
   tlv_put(&tlv, KBASE_GPUPROP_RAW_COHERENCY_MODE, KBASE_GPUPROP_VALUE_SIZE_U32, 31U);
   tlv_put(&tlv, KBASE_GPUPROP_GPU_AVAILABLE_MEMORY_SIZE, KBASE_GPUPROP_VALUE_SIZE_U64, 6ULL << 30);

   struct void_kbase_raw_props raw;
   struct pan_kmod_dev_props props;
   assert(void_kbase_parse_gpuprops_tlv(tlv.data, tlv.len, &raw, &props) == 0);

   assert(props.gpu_id == 0x72111000ULL);
   assert(props.gpu_variant == 0U);             /* Must be 0 even for r1p0! */
   assert(((props.gpu_id >> 28) & 0xFU) == 7U); /* Bifrost v7 */
   assert(props.shader_present == 0xFULL);      /* MC4 = 4 shader cores */
   assert((props.mmu_features & 0xFFU) == 48U); /* 48-bit VA */
   assert(props.max_threads_per_core == 768U);
   assert(props.max_threads_per_wg == 384U);
   assert(props.max_tasks_per_core == 4U);
   assert(props.num_registers_per_core == 24576U);
   assert(props.pgsize_bitmap == 4096ULL);
}

static void
test_gpuprops_g52_mc2_decode(void)
{
   /* 1) Mali-G52 MC2 (Bifrost v7, 0x72120020 r0p2, 2 cores, 16 KiB color TIB) */
   struct tlv_buf tlv;
   memset(&tlv, 0, sizeof(tlv));
   tlv_put(&tlv, KBASE_GPUPROP_PRODUCT_ID, KBASE_GPUPROP_VALUE_SIZE_U32, 0x7212U);
   tlv_put(&tlv, KBASE_GPUPROP_MAJOR_REVISION, KBASE_GPUPROP_VALUE_SIZE_U16, 0U);
   tlv_put(&tlv, KBASE_GPUPROP_MINOR_REVISION, KBASE_GPUPROP_VALUE_SIZE_U16, 2U);
   tlv_put(&tlv, KBASE_GPUPROP_VERSION_STATUS, KBASE_GPUPROP_VALUE_SIZE_U16, 0U);
   tlv_put(&tlv, KBASE_GPUPROP_RAW_GPU_ID, KBASE_GPUPROP_VALUE_SIZE_U32, 0x72120020U);
   tlv_put(&tlv, KBASE_GPUPROP_RAW_SHADER_PRESENT, KBASE_GPUPROP_VALUE_SIZE_U64, 0x3ULL);
   tlv_put(&tlv, KBASE_GPUPROP_RAW_TILER_PRESENT, KBASE_GPUPROP_VALUE_SIZE_U64, 0x1ULL);
   tlv_put(&tlv, KBASE_GPUPROP_RAW_L2_PRESENT, KBASE_GPUPROP_VALUE_SIZE_U64, 0x1ULL);
   tlv_put(&tlv, KBASE_GPUPROP_RAW_L2_FEATURES, KBASE_GPUPROP_VALUE_SIZE_U32, 0x07120206U);
   tlv_put(&tlv, KBASE_GPUPROP_RAW_MEM_FEATURES, KBASE_GPUPROP_VALUE_SIZE_U32, 0x00000001U);
   tlv_put(&tlv, KBASE_GPUPROP_RAW_MMU_FEATURES, KBASE_GPUPROP_VALUE_SIZE_U32, 0x00002830U);
   tlv_put(&tlv, KBASE_GPUPROP_RAW_TILER_FEATURES, KBASE_GPUPROP_VALUE_SIZE_U32, 0x00000809U);
   tlv_put(&tlv, KBASE_GPUPROP_RAW_TEXTURE_FEATURES_0, KBASE_GPUPROP_VALUE_SIZE_U32, 0xFFFFFFFFU);
   tlv_put(&tlv, KBASE_GPUPROP_RAW_TEXTURE_FEATURES_1, KBASE_GPUPROP_VALUE_SIZE_U32, 0x0000FFFFU);
   tlv_put(&tlv, KBASE_GPUPROP_RAW_THREAD_MAX_THREADS, KBASE_GPUPROP_VALUE_SIZE_U32, 768U);
   tlv_put(&tlv, KBASE_GPUPROP_RAW_THREAD_MAX_WORKGROUP_SIZE, KBASE_GPUPROP_VALUE_SIZE_U32, 384U);
   tlv_put(&tlv, KBASE_GPUPROP_RAW_THREAD_FEATURES, KBASE_GPUPROP_VALUE_SIZE_U32, (4U << 24) | 24576U);
   tlv_put(&tlv, KBASE_GPUPROP_RAW_THREAD_TLS_ALLOC, KBASE_GPUPROP_VALUE_SIZE_U32, 768U);
   tlv_put(&tlv, KBASE_GPUPROP_RAW_COHERENCY_MODE, KBASE_GPUPROP_VALUE_SIZE_U32, 31U);
   tlv_put(&tlv, KBASE_GPUPROP_GPU_AVAILABLE_MEMORY_SIZE, KBASE_GPUPROP_VALUE_SIZE_U64, 4ULL << 30);

   struct void_kbase_raw_props raw;
   struct pan_kmod_dev_props props;
   assert(void_kbase_parse_gpuprops_tlv(tlv.data, tlv.len, &raw, &props) == 0);
   assert(props.gpu_id == 0x72120020ULL);
   assert(props.gpu_variant == 0U);
   assert(((props.gpu_id >> 28) & 0xFU) == 7U);
   assert(((props.gpu_id >> 24) & 0xFU) == 2U);
   assert(((props.gpu_id >> 16) & 0xFU) == 2U);
   assert(props.shader_present == 0x3ULL);
   assert(props.max_threads_per_core == 768U);
   assert(props.max_threads_per_wg == 384U);
   assert(props.num_registers_per_core == 24576U);

   /* 2) Mali-G52 r1 MC2 (Bifrost v7, Helio G80/G85/G81 MT6769, 0x74021000 r1p0, 2 cores, 8 KiB TIB) */
   memset(&tlv, 0, sizeof(tlv));
   tlv_put(&tlv, KBASE_GPUPROP_PRODUCT_ID, KBASE_GPUPROP_VALUE_SIZE_U32, 0x7402U);
   tlv_put(&tlv, KBASE_GPUPROP_MAJOR_REVISION, KBASE_GPUPROP_VALUE_SIZE_U16, 1U);
   tlv_put(&tlv, KBASE_GPUPROP_MINOR_REVISION, KBASE_GPUPROP_VALUE_SIZE_U16, 0U);
   tlv_put(&tlv, KBASE_GPUPROP_VERSION_STATUS, KBASE_GPUPROP_VALUE_SIZE_U16, 0U);
   tlv_put(&tlv, KBASE_GPUPROP_RAW_GPU_ID, KBASE_GPUPROP_VALUE_SIZE_U32, 0x74021000U);
   tlv_put(&tlv, KBASE_GPUPROP_RAW_SHADER_PRESENT, KBASE_GPUPROP_VALUE_SIZE_U64, 0x3ULL);
   tlv_put(&tlv, KBASE_GPUPROP_RAW_TILER_PRESENT, KBASE_GPUPROP_VALUE_SIZE_U64, 0x1ULL);
   tlv_put(&tlv, KBASE_GPUPROP_RAW_L2_PRESENT, KBASE_GPUPROP_VALUE_SIZE_U64, 0x1ULL);
   tlv_put(&tlv, KBASE_GPUPROP_RAW_L2_FEATURES, KBASE_GPUPROP_VALUE_SIZE_U32, 0x07120206U);
   tlv_put(&tlv, KBASE_GPUPROP_RAW_MEM_FEATURES, KBASE_GPUPROP_VALUE_SIZE_U32, 0x00000001U);
   tlv_put(&tlv, KBASE_GPUPROP_RAW_MMU_FEATURES, KBASE_GPUPROP_VALUE_SIZE_U32, 0x00002830U);
   tlv_put(&tlv, KBASE_GPUPROP_RAW_TILER_FEATURES, KBASE_GPUPROP_VALUE_SIZE_U32, 0x00000809U);
   tlv_put(&tlv, KBASE_GPUPROP_RAW_TEXTURE_FEATURES_0, KBASE_GPUPROP_VALUE_SIZE_U32, 0xFFFFFFFFU);
   tlv_put(&tlv, KBASE_GPUPROP_RAW_TEXTURE_FEATURES_1, KBASE_GPUPROP_VALUE_SIZE_U32, 0x0000FFFFU);
   tlv_put(&tlv, KBASE_GPUPROP_RAW_THREAD_MAX_THREADS, KBASE_GPUPROP_VALUE_SIZE_U32, 512U);
   tlv_put(&tlv, KBASE_GPUPROP_RAW_THREAD_MAX_WORKGROUP_SIZE, KBASE_GPUPROP_VALUE_SIZE_U32, 384U);
   tlv_put(&tlv, KBASE_GPUPROP_RAW_THREAD_FEATURES, KBASE_GPUPROP_VALUE_SIZE_U32, (4U << 24) | 16384U);
   tlv_put(&tlv, KBASE_GPUPROP_RAW_THREAD_TLS_ALLOC, KBASE_GPUPROP_VALUE_SIZE_U32, 512U);
   tlv_put(&tlv, KBASE_GPUPROP_RAW_COHERENCY_MODE, KBASE_GPUPROP_VALUE_SIZE_U32, 31U);
   tlv_put(&tlv, KBASE_GPUPROP_GPU_AVAILABLE_MEMORY_SIZE, KBASE_GPUPROP_VALUE_SIZE_U64, 4ULL << 30);

   assert(void_kbase_parse_gpuprops_tlv(tlv.data, tlv.len, &raw, &props) == 0);
   assert(props.gpu_id == 0x74021000ULL);
   assert(props.gpu_variant == 0U);
   assert(((props.gpu_id >> 28) & 0xFU) == 7U);
   assert(((props.gpu_id >> 24) & 0xFU) == 4U);
   assert(((props.gpu_id >> 16) & 0xFU) == 2U);
   assert(props.shader_present == 0x3ULL);
   assert(props.max_threads_per_core == 512U);
   assert(props.max_threads_per_wg == 384U);
   assert(props.num_registers_per_core == 16384U);
   assert(props.pgsize_bitmap == 4096ULL);
}

static void
test_gpuprops_g68_mc4_decode(void)
{
   /* Mali-G68 MC4 (Valhall v9.2 JM, Dimensity 900/920/1080/7050, 0x92041010 r1p1, 4 cores) */
   struct tlv_buf tlv;
   memset(&tlv, 0, sizeof(tlv));
   tlv_put(&tlv, KBASE_GPUPROP_PRODUCT_ID, KBASE_GPUPROP_VALUE_SIZE_U32, 0x9204U);
   tlv_put(&tlv, KBASE_GPUPROP_MAJOR_REVISION, KBASE_GPUPROP_VALUE_SIZE_U16, 1U);
   tlv_put(&tlv, KBASE_GPUPROP_MINOR_REVISION, KBASE_GPUPROP_VALUE_SIZE_U16, 1U);
   tlv_put(&tlv, KBASE_GPUPROP_VERSION_STATUS, KBASE_GPUPROP_VALUE_SIZE_U16, 0U);
   tlv_put(&tlv, KBASE_GPUPROP_RAW_GPU_ID, KBASE_GPUPROP_VALUE_SIZE_U32, 0x92041010U);
   tlv_put(&tlv, KBASE_GPUPROP_RAW_SHADER_PRESENT, KBASE_GPUPROP_VALUE_SIZE_U64, 0xFULL);
   tlv_put(&tlv, KBASE_GPUPROP_RAW_TILER_PRESENT, KBASE_GPUPROP_VALUE_SIZE_U64, 0x1ULL);
   tlv_put(&tlv, KBASE_GPUPROP_RAW_L2_PRESENT, KBASE_GPUPROP_VALUE_SIZE_U64, 0x1ULL);
   tlv_put(&tlv, KBASE_GPUPROP_RAW_L2_FEATURES, KBASE_GPUPROP_VALUE_SIZE_U32, 0x07130206U);
   tlv_put(&tlv, KBASE_GPUPROP_RAW_MEM_FEATURES, KBASE_GPUPROP_VALUE_SIZE_U32, 0x00000001U);
   tlv_put(&tlv, KBASE_GPUPROP_RAW_MMU_FEATURES, KBASE_GPUPROP_VALUE_SIZE_U32, 0x00002830U);
   tlv_put(&tlv, KBASE_GPUPROP_RAW_TILER_FEATURES, KBASE_GPUPROP_VALUE_SIZE_U32, 0x00000809U);
   tlv_put(&tlv, KBASE_GPUPROP_RAW_TEXTURE_FEATURES_0, KBASE_GPUPROP_VALUE_SIZE_U32, 0xFFFFFFFFU);
   tlv_put(&tlv, KBASE_GPUPROP_RAW_TEXTURE_FEATURES_1, KBASE_GPUPROP_VALUE_SIZE_U32, 0x0000FFFFU);
   tlv_put(&tlv, KBASE_GPUPROP_RAW_THREAD_MAX_THREADS, KBASE_GPUPROP_VALUE_SIZE_U32, 512U);
   tlv_put(&tlv, KBASE_GPUPROP_RAW_THREAD_MAX_WORKGROUP_SIZE, KBASE_GPUPROP_VALUE_SIZE_U32, 512U);
   tlv_put(&tlv, KBASE_GPUPROP_RAW_THREAD_FEATURES, KBASE_GPUPROP_VALUE_SIZE_U32, (4U << 24) | 16384U);
   tlv_put(&tlv, KBASE_GPUPROP_RAW_THREAD_TLS_ALLOC, KBASE_GPUPROP_VALUE_SIZE_U32, 512U);
   tlv_put(&tlv, KBASE_GPUPROP_RAW_COHERENCY_MODE, KBASE_GPUPROP_VALUE_SIZE_U32, 31U);
   tlv_put(&tlv, KBASE_GPUPROP_GPU_AVAILABLE_MEMORY_SIZE, KBASE_GPUPROP_VALUE_SIZE_U64, 8ULL << 30);

   struct void_kbase_raw_props raw;
   struct pan_kmod_dev_props props;
   assert(void_kbase_parse_gpuprops_tlv(tlv.data, tlv.len, &raw, &props) == 0);
   assert(props.gpu_id == 0x92041010ULL);
   assert(props.gpu_variant == 0U);             /* Must be 0 even for r1p1! */
   assert(((props.gpu_id >> 28) & 0xFU) == 9U); /* Valhall v9 */
   assert(((props.gpu_id >> 24) & 0xFU) == 2U); /* arch_minor = 2 */
   assert(((props.gpu_id >> 16) & 0xFU) == 4U); /* product_major = 4 (LBEX) */
   assert(props.shader_present == 0xFULL);      /* MC4 = 4 shader cores */
   assert((props.mmu_features & 0xFFU) == 48U); /* 48-bit VA */
   assert(props.max_threads_per_core == 512U);
   assert(props.max_threads_per_wg == 512U);
   assert(props.max_tasks_per_core == 4U);
   assert(props.num_registers_per_core == 16384U);
   assert(props.pgsize_bitmap == 4096ULL);
   assert(raw.available_memory_bytes == (8ULL << 30));
}

static void
test_gpuprops_ioctl_query(void)
{
   memset(&g_mock, 0, sizeof(g_mock));
   pthread_mutex_init(&g_mock.lock, NULL);
   build_g57_mc2_tlv(&g_mock.props_tlv);

   struct void_kbase_raw_props raw;
   struct pan_kmod_dev_props props;
   assert(void_kbase_query_gpuprops(&g_mock_io, 99, &raw, &props) == 0);
   assert(props.gpu_id == 0x90930010ULL);
   assert(props.gpu_variant == 0U);
   assert(props.shader_present == 0x3ULL);

   pthread_mutex_destroy(&g_mock.lock);
}

static void
test_sync_provider_binary_and_timeline(void)
{
   struct util_sync_provider *sp = void_kbase_sync_provider_create();
   assert(sp != NULL);

   uint32_t h1 = 0, h2 = 0;
   assert(sp->create(sp, 0, &h1) == 0 && h1 > 0);
   assert(sp->create(sp, DRM_SYNCOBJ_CREATE_SIGNALED, &h2) == 0 && h2 > 0);

   /* Mesa can poll an empty fence on the thread that will submit it. */
   int empty_fd = -1;
   assert(sp->export_sync_file(sp, h1, &empty_fd) < 0 && errno == EINVAL);
   uint64_t point = 0;
   unsigned available = DRM_SYNCOBJ_WAIT_FLAGS_WAIT_AVAILABLE;
   assert(sp->timeline_wait(sp, &h1, &point, 1, 0, available, NULL) < 0 && errno == ETIME);
   void_kbase_sync_attach_atom(sp, h1, 7, 11);
   assert(sp->timeline_wait(sp, &h1, &point, 1, 0, available, NULL) == 0);
   assert(sp->wait(sp, &h1, 1, 0, 0, NULL) < 0 && errno == ETIME);
   assert(void_kbase_sync_complete_atom(sp, h1, 11, 0) == 0);
   assert(sp->wait(sp, &h1, 1, 0, 0, NULL) == 0);
   assert(sp->reset(sp, &h1, 1) == 0);

   /* Immediate wait on unsignaled h1 times out with ETIME */
   uint32_t first = 99;
   assert(sp->wait(sp, &h1, 1, 0, DRM_SYNCOBJ_WAIT_FLAGS_WAIT_ALL, &first) < 0);
   assert(errno == ETIME);

   /* Wait on signaled h2 succeeds */
   assert(sp->wait(sp, &h2, 1, 0, DRM_SYNCOBJ_WAIT_FLAGS_WAIT_ALL, &first) == 0);
   assert(first == 0);

   /* Wait-any on {h1, h2} returns index 1 */
   uint32_t pair[2] = { h1, h2 };
   assert(sp->wait(sp, pair, 2, 0, 0, &first) == 0);
   assert(first == 1);

   /* Reset h2 -> now unsignaled, signal h1 -> ready */
   assert(sp->reset(sp, &h2, 1) == 0);
   assert(sp->signal(sp, &h1, 1) == 0);
   assert(sp->wait(sp, pair, 2, 0, 0, &first) == 0);
   assert(first == 0);

   /* Timeline signal, query, wait, and transfer */
   uint64_t pt = 42;
   assert(sp->timeline_signal(sp, &h1, &pt, 1) == 0);
   uint64_t queried = 0;
   assert(sp->query(sp, &h1, &queried, 1, 0) == 0);
   assert(queried == 42);

   uint64_t want = 40;
   assert(sp->timeline_wait(sp, &h1, &want, 1, 0, DRM_SYNCOBJ_WAIT_FLAGS_WAIT_ALL, NULL) == 0);
   uint64_t future = 50;
   assert(sp->timeline_wait(sp, &h1, &future, 1, 0, DRM_SYNCOBJ_WAIT_FLAGS_WAIT_ALL, NULL) < 0);
   assert(errno == ETIME);

   assert(sp->transfer(sp, h2, 7, h1, 42, 0) == 0);
   assert(sp->query(sp, &h2, &queried, 1, 0) == 0);
   assert(queried == 7);

   /* export_sync_file returns -1 (signaled SYNC_FD) so Mesa's
    * vk_drm_copy_sync_file_payloads() never calls SYNC_IOC_MERGE on eventfd. */
   int sfd = 99;
   assert(sp->export_sync_file(sp, h1, &sfd) == 0 && sfd == -1);
   /* handle_to_fd returns an eventfd for OPAQUE_FD export, importable back. */
   int ofd = -1;
   assert(sp->handle_to_fd(sp, h1, &ofd) == 0 && ofd >= 0);
   uint32_t h3 = 0;
   assert(sp->fd_to_handle(sp, ofd, &h3) == 0 && h3 > 0);
   assert(sp->wait(sp, &h3, 1, 0, DRM_SYNCOBJ_WAIT_FLAGS_WAIT_ALL, NULL) == 0);
   close(ofd);

   /* Timeline follower wakeup: threshold src_point + >16 followers + generation safety */
   uint32_t tl_src = 0, tl_dst = 0;
   assert(sp->create(sp, 0, &tl_src) == 0);
   assert(sp->create(sp, 0, &tl_dst) == 0);
   assert(sp->transfer(sp, tl_dst, 9, tl_src, 5, 0) == 0);

   /* Attach 24 followers to exceed the old 16-entry cap */
   uint32_t extra_dsts[24];
   for (int i = 0; i < 24; i++) {
      assert(sp->create(sp, 0, &extra_dsts[i]) == 0);
      assert(sp->transfer(sp, extra_dsts[i], (uint64_t)(100 + i), tl_src, 5, 0) == 0);
   }

   /* Generation safety: destroy a follower destination and reuse its handle slot */
   uint32_t stale_dst = 0, reused_dst = 0;
   assert(sp->create(sp, 0, &stale_dst) == 0);
   assert(sp->transfer(sp, stale_dst, 77, tl_src, 5, 0) == 0);
   assert(sp->destroy(sp, stale_dst) == 0);
   assert(sp->create(sp, 0, &reused_dst) == 0);

   /* Signaling below src_point (3 < 5) must NOT trigger followers */
   uint64_t pt3 = 3, pt5 = 5;
   assert(sp->timeline_signal(sp, &tl_src, &pt3, 1) == 0);
   assert(sp->query(sp, &tl_dst, &queried, 1, 0) == 0 && queried == 0);

   /* Signaling at src_point (5 >= 5) must wake tl_dst and all 24 extra followers,
    * while NOT signaling reused_dst (different generation). */
   assert(sp->timeline_signal(sp, &tl_src, &pt5, 1) == 0);
   assert(sp->query(sp, &tl_dst, &queried, 1, 0) == 0 && queried == 9);
   for (int i = 0; i < 24; i++) {
      assert(sp->query(sp, &extra_dsts[i], &queried, 1, 0) == 0);
      assert(queried == (uint64_t)(100 + i));
      assert(sp->destroy(sp, extra_dsts[i]) == 0);
   }
   assert(sp->query(sp, &reused_dst, &queried, 1, 0) == 0 && queried == 0);
   assert(sp->destroy(sp, reused_dst) == 0);
   assert(sp->destroy(sp, tl_dst) == 0);
   assert(sp->destroy(sp, tl_src) == 0);

   /* Refcounted clone / finalize */
   struct util_sync_provider *sp2 = sp->clone(sp);
   assert(sp2 == sp);
   sp2->finalize(sp2);

   assert(sp->destroy(sp, h1) == 0);
   assert(sp->destroy(sp, h2) == 0);
   assert(sp->destroy(sp, h3) == 0);
   sp->finalize(sp);
}

static void
test_dmabuf_fallback_alloc(void)
{
   /* On host without /dev/dma_heap or /dev/ion, falls back to memfd_create. */
   int fd = void_kbase_alloc_dmabuf(&void_kbase_default_io_ops, 16384, true);
   assert(fd >= 0);
   struct stat st;
   assert(fstat(fd, &st) == 0);
   assert(st.st_size == 16384);
   close(fd);
}

static int g_bo_releases = 0;
static void
test_bo_release_cb(void *bo_ptr, void *ctx)
{
   (void)bo_ptr;
   (void)ctx;
   __sync_fetch_and_add(&g_bo_releases, 1);
}

static void
test_queue_fence_reuse(void)
{
   memset(&g_mock, 0, sizeof(g_mock));
   pthread_mutex_init(&g_mock.lock, NULL);
   assert(pipe(g_mock.ev_pipe) == 0);
   g_mock.hold_events = true;
   struct util_sync_provider *sp = void_kbase_sync_provider_create();
   struct void_kbase_jm jm;
   assert(void_kbase_jm_init(&jm, 77, &g_mock_io, sp) == 0);
   uint32_t queue, first, second;
   assert(sp->create(sp, 0, &queue) == 0);
   assert(sp->create(sp, 0, &first) == 0);
   assert(sp->create(sp, 0, &second) == 0);
   struct void_kbase_submit_desc desc = { .jc = 0x20001000, .out_sync = queue };
   assert(void_kbase_jm_submit(&jm, &desc) == 0);
   assert(sp->transfer(sp, first, 0, queue, 0, 0) == 0);
   desc.in_syncs = &queue;
   desc.in_sync_count = 1;
   desc.requirements = 1;
   desc.jc += 4096;
   assert(void_kbase_jm_submit(&jm, &desc) == 0);
   assert(sp->transfer(sp, second, 0, queue, 0, 0) == 0);
   assert(g_mock.last_atoms[1].pre_dep[0].atom_id == g_mock.last_atoms[0].atom_number);
   struct base_jd_event_v2 ev = { .event_code = BASE_JD_EVENT_DONE,
      .atom_number = g_mock.last_atoms[0].atom_number, .udata = g_mock.last_atoms[0].udata };
   assert(write(g_mock.ev_pipe[1], &ev, sizeof(ev)) == sizeof(ev));
   assert(void_kbase_sync_wait_binary(sp, &first, 1, 2000000000LL, true) == 0);
   /* The first completion must not retire the pending fragment job. */
   assert(void_kbase_sync_wait_binary(sp, &second, 1, 0, true) != 0);
   assert(void_kbase_sync_wait_binary(sp, &queue, 1, 0, true) != 0);
   uint8_t id;
   uint64_t seq;
   assert(void_kbase_sync_peek_atom(sp, queue, &id, &seq));
   assert(id == g_mock.last_atoms[1].atom_number);
   ev.atom_number = id;
   ev.udata = g_mock.last_atoms[1].udata;
   ev.event_code = BASE_JD_EVENT_JOB_READ_FAULT;
   assert(write(g_mock.ev_pipe[1], &ev, sizeof(ev)) == sizeof(ev));
   assert(void_kbase_sync_wait_binary(sp, &second, 1, 2000000000LL, true) == 0);
   assert(void_kbase_sync_get_fault(sp, first) == 0);
   assert(void_kbase_sync_get_fault(sp, second) == BASE_JD_EVENT_JOB_READ_FAULT);
   assert(void_kbase_sync_get_fault(sp, queue) == BASE_JD_EVENT_JOB_READ_FAULT);
   void_kbase_jm_finish(&jm);
   sp->finalize(sp);
   close(g_mock.ev_pipe[0]);
   close(g_mock.ev_pipe[1]);
   pthread_mutex_destroy(&g_mock.lock);
}

static void
test_jm_submit_chaining_and_faults(void)
{
   memset(&g_mock, 0, sizeof(g_mock));
   pthread_mutex_init(&g_mock.lock, NULL);
   assert(pipe(g_mock.ev_pipe) == 0);
   g_bo_releases = 0;

   struct util_sync_provider *sp = void_kbase_sync_provider_create();
   struct void_kbase_jm jm;
   assert(void_kbase_jm_init(&jm, 77, &g_mock_io, sp) == 0);
   jm.bo_release_cb = test_bo_release_cb;

   uint32_t s_vtc = 0, s_frag = 0;
   assert(sp->create(sp, 0, &s_vtc) == 0);
   assert(sp->create(sp, 0, &s_frag) == 0);

   /* 1) Submit vertex/tiler job + fragment job with dependency */
   void *dummy_bos[2] = { (void *)0x1111, (void *)0x2222 };
   uint64_t extres_vas[1] = { 0x000010000000ULL };
   struct void_kbase_submit_desc vtc_desc = {
      .jc = 0x000020001000ULL,
      .requirements = 0,
      .out_sync = s_vtc,
      .bos = dummy_bos,
      .nr_bos = 2,
   };
   assert(void_kbase_jm_submit(&jm, &vtc_desc) == 0);

   struct void_kbase_submit_desc frag_desc = {
      .jc = 0x000020002000ULL,
      .requirements = 1U, /* PANFROST_JD_REQ_FS */
      .in_syncs = &s_vtc,
      .in_sync_count = 1,
      .out_sync = s_frag,
      .extres_vas = extres_vas,
      .nr_extres = 1,
   };
   assert(void_kbase_jm_submit(&jm, &frag_desc) == 0);

   assert(void_kbase_sync_wait_binary(sp, &s_frag, 1, 2000000000LL, true) == 0);
   assert(void_kbase_jm_wait_idle(&jm, 2000000000LL) == 0);
   assert(void_kbase_sync_get_fault(sp, s_vtc) == 0);
   assert(void_kbase_sync_get_fault(sp, s_frag) == 0);
   assert(g_bo_releases == 2);
   assert(g_mock.submit_count == 2);
   assert(g_mock.last_atoms[0].core_req == (BASE_JD_REQ_CS | BASE_JD_REQ_T));
   assert(g_mock.last_atoms[1].core_req ==
          (BASE_JD_REQ_FS | BASE_JD_REQ_EXTERNAL_RESOURCES));
   assert(g_mock.last_atoms[1].nr_extres == 1);

   /* 2) Inject GPU hardware fault (DATA_INVALID_FAULT) and verify detection */
   uint32_t s_fault = 0;
   assert(sp->create(sp, 0, &s_fault) == 0);
   pthread_mutex_lock(&g_mock.lock);
   g_mock.inject_event_code = BASE_JD_EVENT_DATA_INVALID_FAULT;
   pthread_mutex_unlock(&g_mock.lock);

   struct void_kbase_submit_desc fault_desc = {
      .jc = 0x000020003000ULL,
      .requirements = 0,
      .out_sync = s_fault,
   };
   assert(void_kbase_jm_submit(&jm, &fault_desc) == 0);
   assert(void_kbase_sync_wait_binary(sp, &s_fault, 1, 2000000000LL, true) == 0);
   assert(void_kbase_sync_get_fault(sp, s_fault) ==
          (int)BASE_JD_EVENT_DATA_INVALID_FAULT);
   assert(jm.last_fault_code == BASE_JD_EVENT_DATA_INVALID_FAULT);
   assert(jm.total_faults == 1);
   uint32_t fault_out = 0;
   assert(void_kbase_jm_has_fault(&jm, &fault_out) &&
          fault_out == BASE_JD_EVENT_DATA_INVALID_FAULT);

   /* 3) Inject ioctl failure (-ENOMEM) and verify clean error propagation */
   uint32_t s_err = 0;
   assert(sp->create(sp, 0, &s_err) == 0);
   pthread_mutex_lock(&g_mock.lock);
   g_mock.inject_submit_errno = ENOMEM;
   pthread_mutex_unlock(&g_mock.lock);

   struct void_kbase_submit_desc err_desc = {
      .jc = 0x000020004000ULL,
      .requirements = 0,
      .out_sync = s_err,
   };
   assert(void_kbase_jm_submit(&jm, &err_desc) < 0);
   assert(errno == ENOMEM);
   assert(void_kbase_sync_get_fault(sp, s_err) == -ENOMEM);

   void_kbase_jm_finish(&jm);
   assert(g_mock.post_term_called);

   sp->destroy(sp, s_vtc);
   sp->destroy(sp, s_frag);
   sp->destroy(sp, s_fault);
   sp->destroy(sp, s_err);
   sp->finalize(sp);
   close(g_mock.ev_pipe[0]);
   close(g_mock.ev_pipe[1]);
   pthread_mutex_destroy(&g_mock.lock);
}

static void
test_gpuprops_mt6789_r54p1_edge_cases(void)
{
   /* 1) Live MT6789 r54p1 ordering: TLS_ALLOC=1024 precedes RAW_THREAD_TLS_ALLOC=0,
    * sparse RAW_SHADER_PRESENT=0x5, RAW_THREAD_FEATURES=0x00048000 (MAX_TASK_QUEUE=4
    * in [23:16], TGS=0 in [29:24] -> max_tasks_per_core=1 matching panfrost_kmod.c). */
   struct tlv_buf b;
   memset(&b, 0, sizeof(b));
   tlv_put(&b, KBASE_GPUPROP_PRODUCT_ID, KBASE_GPUPROP_VALUE_SIZE_U32, 0x9093U);
   tlv_put(&b, KBASE_GPUPROP_MAJOR_REVISION, KBASE_GPUPROP_VALUE_SIZE_U16, 0U);
   tlv_put(&b, KBASE_GPUPROP_MINOR_REVISION, KBASE_GPUPROP_VALUE_SIZE_U16, 1U);
   tlv_put(&b, KBASE_GPUPROP_VERSION_STATUS, KBASE_GPUPROP_VALUE_SIZE_U16, 0U);
   tlv_put(&b, KBASE_GPUPROP_MAX_TASK_QUEUE, KBASE_GPUPROP_VALUE_SIZE_U8, 4U);
   tlv_put(&b, KBASE_GPUPROP_TLS_ALLOC, KBASE_GPUPROP_VALUE_SIZE_U32, 1024U);
   tlv_put(&b, KBASE_GPUPROP_RAW_SHADER_PRESENT, KBASE_GPUPROP_VALUE_SIZE_U64, 0x5ULL);
   tlv_put(&b, KBASE_GPUPROP_RAW_GPU_ID, KBASE_GPUPROP_VALUE_SIZE_U64, 0x90930010ULL);
   tlv_put(&b, KBASE_GPUPROP_RAW_THREAD_MAX_THREADS, KBASE_GPUPROP_VALUE_SIZE_U32, 1024U);
   tlv_put(&b, KBASE_GPUPROP_RAW_THREAD_MAX_WORKGROUP_SIZE, KBASE_GPUPROP_VALUE_SIZE_U32, 512U);
   tlv_put(&b, KBASE_GPUPROP_RAW_THREAD_FEATURES, KBASE_GPUPROP_VALUE_SIZE_U32, 0x00048000U);
   tlv_put(&b, KBASE_GPUPROP_RAW_COHERENCY_MODE, KBASE_GPUPROP_VALUE_SIZE_U32, 31U);
   tlv_put(&b, KBASE_GPUPROP_RAW_THREAD_TLS_ALLOC, KBASE_GPUPROP_VALUE_SIZE_U32, 0U);

   struct void_kbase_raw_props raw;
   struct pan_kmod_dev_props props;
   assert(void_kbase_parse_gpuprops_tlv(b.data, b.len, &raw, &props) == 0);
   assert(props.gpu_id == 0x90930010ULL);
   assert(props.shader_present == 0x5ULL);
   assert(props.max_threads_per_core == 1024U);
   assert(props.max_threads_per_wg == 512U);
   assert(props.num_registers_per_core == 32768U);
   assert(props.max_tasks_per_core == 1U);
   assert(raw.thread_tls_alloc == 1024U);
   assert(props.max_tls_instance_per_core == 1024U);
   assert(!props.is_io_coherent);

   /* 2) RAW_GPU_ID == 0 must fall back to PRODUCT_ID/REV reconstruction. */
   struct tlv_buf b_zero_id;
   memset(&b_zero_id, 0, sizeof(b_zero_id));
   tlv_put(&b_zero_id, KBASE_GPUPROP_PRODUCT_ID, KBASE_GPUPROP_VALUE_SIZE_U32, 0x9093U);
   tlv_put(&b_zero_id, KBASE_GPUPROP_MAJOR_REVISION, KBASE_GPUPROP_VALUE_SIZE_U16, 0U);
   tlv_put(&b_zero_id, KBASE_GPUPROP_MINOR_REVISION, KBASE_GPUPROP_VALUE_SIZE_U16, 1U);
   tlv_put(&b_zero_id, KBASE_GPUPROP_VERSION_STATUS, KBASE_GPUPROP_VALUE_SIZE_U16, 0U);
   tlv_put(&b_zero_id, KBASE_GPUPROP_RAW_GPU_ID, KBASE_GPUPROP_VALUE_SIZE_U64, 0ULL);
   tlv_put(&b_zero_id, KBASE_GPUPROP_RAW_SHADER_PRESENT, KBASE_GPUPROP_VALUE_SIZE_U64, 0x5ULL);
   assert(void_kbase_parse_gpuprops_tlv(b_zero_id.data, b_zero_id.len, &raw, &props) == 0);
   assert(props.gpu_id == 0x90930010ULL);
   assert(props.max_tasks_per_core == 1U);

   /* 3) Trailing 2-byte zero alignment padding and 4-byte zero tail tolerated. */
   b_zero_id.data[b_zero_id.len++] = 0;
   b_zero_id.data[b_zero_id.len++] = 0;
   assert(void_kbase_parse_gpuprops_tlv(b_zero_id.data, b_zero_id.len, &raw, &props) == 0);
   assert(props.gpu_id == 0x90930010ULL);

   struct tlv_buf b_zero4 = b;
   for (int i = 0; i < 4; i++)
      b_zero4.data[b_zero4.len++] = 0;
   assert(void_kbase_parse_gpuprops_tlv(b_zero4.data, b_zero4.len, &raw, &props) == 0);

   /* 4) Non-zero trailing garbage still rejected with EPROTO. */
   struct tlv_buf b_garbage = b;
   b_garbage.data[b_garbage.len++] = 0xAA;
   b_garbage.data[b_garbage.len++] = 0xBB;
   assert(void_kbase_parse_gpuprops_tlv(b_garbage.data, b_garbage.len, &raw, &props) < 0);
   assert(errno == EPROTO);

   /* 5) IMPL_TECH bits [31:30] in RAW_THREAD_FEATURES must not leak into max_tasks_per_core. */
   struct tlv_buf b_impl;
   memset(&b_impl, 0, sizeof(b_impl));
   tlv_put(&b_impl, KBASE_GPUPROP_RAW_GPU_ID, KBASE_GPUPROP_VALUE_SIZE_U32, 0x72120020U);
   tlv_put(&b_impl, KBASE_GPUPROP_RAW_THREAD_FEATURES, KBASE_GPUPROP_VALUE_SIZE_U32,
           (1U << 30) | (4U << 16) | 16384U);
   assert(void_kbase_parse_gpuprops_tlv(b_impl.data, b_impl.len, &raw, &props) == 0);
   assert(props.max_tasks_per_core == 1U);
   assert(props.num_registers_per_core == 16384U);
}

static void
test_jm_post_term_enotty_clean_shutdown(void)
{
   memset(&g_mock, 0, sizeof(g_mock));
   pthread_mutex_init(&g_mock.lock, NULL);
   assert(pipe(g_mock.ev_pipe) == 0);
   g_mock.inject_post_term_enotty = true;

   struct util_sync_provider *sp = void_kbase_sync_provider_create();
   assert(sp != NULL);

   struct void_kbase_jm jm;
   assert(void_kbase_jm_init(&jm, g_mock.ev_pipe[0], &g_mock_io, sp) == 0);

   /* Shutdown must exit cleanly via wake_pipe even when POST_TERM returns -ENOTTY. */
   void_kbase_jm_finish(&jm);
   assert(g_mock.post_term_called);
   assert(!jm.thread_started);

   sp->finalize(sp);
   close(g_mock.ev_pipe[0]);
   close(g_mock.ev_pipe[1]);
   pthread_mutex_destroy(&g_mock.lock);
}

static void
test_diag_breadcrumbs_opt_in_and_bounded(void)
{
   char path[] = "/tmp/void-mali-unit-diag-XXXXXX";
   int fd = mkstemp(path);
   assert(fd >= 0);
   assert(write(fd, "old", 3) == 3);

   setenv("VOID_MALI_DIAG_PATH", path, 1);
   errno = ENOENT;
   void_kbase_diag_set_stage(VOID_DIAG_STAGE_OPENED);
   assert(errno == ENOENT); /* Must preserve errno */
   void_kbase_diag_set_dev_info(11, 46, 37011, 1024);
   void_kbase_diag_inc_bo_alloc_exec();
   void_kbase_diag_note_bo_alloc_fail(4, 4, 65, 0x3b, 12, false);
   void_kbase_diag_inc_indirect_draw();
   void_kbase_diag_inc_indirect_dispatch();
   void_kbase_diag_flush();
   unsetenv("VOID_MALI_DIAG_PATH");
   /* A reader with the previous snapshot open must still see its old bytes. */
   char old[4] = {0};
   assert(pread(fd, old, 3, 0) == 3 && !strcmp(old, "old"));
   close(fd);

   FILE *f = fopen(path, "r");
   assert(f != NULL);
   char buf[2048];
   size_t n = fread(buf, 1, sizeof(buf) - 1, f);
   buf[n] = '\0';
   fclose(f);
   unlink(path);

   assert(strstr(buf, "schema=1\n") != NULL);
   assert(strstr(buf, "jm_first_hw_fault=88\n") != NULL);
   assert(strstr(buf, "jm_last_fault=66\n") != NULL);
   assert(strstr(buf, "kbase_major=11\n") != NULL);
   assert(strstr(buf, "kbase_minor=46\n") != NULL);
   assert(strstr(buf, "gpu_prod=37011\n") != NULL);
   assert(strstr(buf, "exec_va_pages=1024\n") != NULL);
   assert(strstr(buf, "bo_alloc_exec_ok=1\n") != NULL);
   assert(strstr(buf, "bo_alloc_fail_va_pages=4\n") != NULL);
   assert(strstr(buf, "bo_alloc_fail_commit_pages=4\n") != NULL);
   assert(strstr(buf, "bo_alloc_fail_pan_flags=65\n") != NULL);
   assert(strstr(buf, "bo_alloc_fail_kbase_flags=59\n") != NULL);
   assert(strstr(buf, "bo_alloc_fail_retry=0\n") != NULL);
   assert(strstr(buf, "indirect_draws=1\n") != NULL);
   assert(strstr(buf, "indirect_dispatches=1\n") != NULL);
}

static void
test_x11_present_trace_bounded(void)
{
   char path[] = "/tmp/void-mali-unit-init-XXXXXX";
   int fd = mkstemp(path);
   assert(fd >= 0);
   close(fd);
   setenv("VOID_MALI_INIT_PATH", path, 1);
   unsetenv("SD_PANVK_PROBE");

   errno = ENOENT;
   void_kbase_note_x11_present(false, -2, VOID_KBASE_PRESENT_STAGE_PRE_SUBMIT);
   assert(errno == ENOENT);
   /* Large loops prove only bounded milestones reach the init trace. */
   for (unsigned i = 0; i < 100000; i++)
      void_kbase_note_x11_present(true, 1000001003, VOID_KBASE_PRESENT_STAGE_X11_SUBMIT);
   for (unsigned i = 0; i < 100000; i++)
      void_kbase_note_x11_present(false, -2, VOID_KBASE_PRESENT_STAGE_PRE_SUBMIT);
   unsetenv("VOID_MALI_INIT_PATH");

   struct stat st;
   assert(stat(path, &st) == 0 && st.st_size > 0 && st.st_size <= 4096);
   FILE *f = fopen(path, "r");
   assert(f != NULL);
   char line[128];
   unsigned ok_lines = 0, fail_lines = 0, result_lines = 0, stage_lines = 0;
   uint64_t last_ok = 0, last_fail = 0;
   while (fgets(line, sizeof(line), f)) {
      unsigned value = 0;
      if (sscanf(line, "x11_present_ok=%u\n", &value) == 1) {
         assert(value == (1U << ok_lines));
         last_ok = value;
         ok_lines++;
      } else if (sscanf(line, "x11_present_fail=%u\n", &value) == 1) {
         assert(value == (1U << fail_lines));
         last_fail = value;
         fail_lines++;
      } else if (strcmp(line, "x11_present_fail_result=4294967294\n") == 0) {
         result_lines++;
      } else if (strcmp(line, "x11_present_fail_stage=1\n") == 0) {
         stage_lines++;
      } else {
         assert(!"unexpected init trace line");
      }
   }
   fclose(f);
   unlink(path);
   assert(ok_lines == 12 && last_ok == 2048);
   assert(fail_lines == 12 && last_fail == 2048);
   assert(result_lines == 1 && stage_lines == 1);
}

struct late_signal {
   struct util_sync_provider *sp;
   uint32_t handle;
   unsigned delay_ms;
};

static void *
late_signal_thread(void *arg)
{
   struct late_signal *late = arg;
   struct timespec ts = { late->delay_ms / 1000, (late->delay_ms % 1000) * 1000000L };
   nanosleep(&ts, NULL);
   assert(late->sp->signal(late->sp, &late->handle, 1) == 0);
   return NULL;
}

/* Freeze the whole process past the job timeout, as Android does to an app. */
static void
test_job_wait_survives_process_freeze(void)
{
   pid_t child = fork();
   assert(child >= 0);
   if (child == 0) {
      struct util_sync_provider *sp = void_kbase_sync_provider_create();
      struct late_signal late = { .sp = sp, .delay_ms = 1200 };
      assert(sp && sp->create(sp, 0, &late.handle) == 0);
      pthread_t thread;
      assert(pthread_create(&thread, NULL, late_signal_thread, &late) == 0);
      int rc = void_kbase_sync_wait_job(sp, &late.handle, 1);
      pthread_join(thread, NULL);
      _exit(rc == 0 ? 0 : 1);
   }
   struct timespec run = { 0, 600000000L }, frozen = { 6, 0 };
   nanosleep(&run, NULL);
   assert(kill(child, SIGSTOP) == 0);
   nanosleep(&frozen, NULL);
   assert(kill(child, SIGCONT) == 0);
   int status;
   assert(waitpid(child, &status, 0) == child);
   assert(WIFEXITED(status) && WEXITSTATUS(status) == 0);

   /* A job which really never finishes still times out after five seconds. */
   struct util_sync_provider *sp = void_kbase_sync_provider_create();
   uint32_t handle;
   assert(sp && sp->create(sp, 0, &handle) == 0);
   struct timespec a, b;
   clock_gettime(CLOCK_MONOTONIC, &a);
   assert(void_kbase_sync_wait_job(sp, &handle, 1) != 0 && errno == ETIME);
   clock_gettime(CLOCK_MONOTONIC, &b);
   assert(b.tv_sec - a.tv_sec >= 4 && b.tv_sec - a.tv_sec <= 8);
   sp->finalize(sp);
}

static void
test_diag_heartbeat_dates_last_frame(void)
{
   char path[] = "/tmp/void-mali-unit-beat-XXXXXX";
   char init[] = "/tmp/void-mali-unit-swap-XXXXXX";
   int fd = mkstemp(path);
   assert(fd >= 0);
   close(fd);
   fd = mkstemp(init);
   assert(fd >= 0);
   close(fd);
   setenv("VOID_MALI_DIAG_PATH", path, 1);
   setenv("VOID_MALI_INIT_PATH", init, 1);
   uint64_t before = (uint64_t)time(NULL) * 1000U;
   struct timespec wait = { 5, 100000000L };
   void_kbase_note_x11_present(true, 0, VOID_KBASE_PRESENT_STAGE_X11_SUBMIT);
   nanosleep(&wait, NULL);
   void_kbase_note_x11_present(true, 0, VOID_KBASE_PRESENT_STAGE_X11_SUBMIT);
   struct stat first, second;
   assert(stat(path, &first) == 0);
   for (unsigned i = 0; i < 1000; i++)
      void_kbase_note_x11_present(true, 0, VOID_KBASE_PRESENT_STAGE_X11_SUBMIT);
   /* Each write replaces the file, so an unchanged inode means no more I/O. */
   assert(stat(path, &second) == 0 && first.st_ino == second.st_ino);
   for (unsigned i = 0; i < 100; i++)
      void_kbase_note_x11_swapchain_error(-1000001004);
   unsetenv("VOID_MALI_DIAG_PATH");
   unsetenv("VOID_MALI_INIT_PATH");

   char buf[4096] = { 0 };
   FILE *f = fopen(path, "r");
   assert(f && fread(buf, 1, sizeof(buf) - 1, f) > 0);
   fclose(f);
   unsigned long long present = 0, snapshot = 0;
   assert(strstr(buf, "\nlast_present_ms="));
   sscanf(strstr(buf, "\nlast_present_ms="), "\nlast_present_ms=%llu", &present);
   sscanf(strstr(buf, "\nsnapshot_ms="), "\nsnapshot_ms=%llu", &snapshot);
   assert(present >= before + 5000 && snapshot >= present);

   f = fopen(init, "r");
   assert(f);
   char line[128];
   unsigned errors = 0;
   while (fgets(line, sizeof(line), f))
      errors += strcmp(line, "x11_swapchain_error=3294966292\n") == 0;
   fclose(f);
   assert(errors == 8);
   unlink(path);
   unlink(init);
}

int
main(void)
{
   printf("=== Void Mali kbase Standalone Unit Tests ===\n");
   RUN_TEST(test_uapi_abi_constants);
   RUN_TEST(test_gpuprops_g57_mc2_decode);
   RUN_TEST(test_gpuprops_g76_mc4_decode);
   RUN_TEST(test_gpuprops_g52_mc2_decode);
   RUN_TEST(test_gpuprops_g68_mc4_decode);
   RUN_TEST(test_gpuprops_mt6789_r54p1_edge_cases);
   RUN_TEST(test_gpuprops_ioctl_query);
   RUN_TEST(test_sync_provider_binary_and_timeline);
   RUN_TEST(test_dmabuf_fallback_alloc);
   RUN_TEST(test_jm_submit_chaining_and_faults);
   RUN_TEST(test_queue_fence_reuse);
   RUN_TEST(test_jm_post_term_enotty_clean_shutdown);
   RUN_TEST(test_diag_breadcrumbs_opt_in_and_bounded);
   RUN_TEST(test_x11_present_trace_bounded);
   RUN_TEST(test_job_wait_survives_process_freeze);
   RUN_TEST(test_diag_heartbeat_dates_last_frame);
   printf("=== ALL %d STANDALONE KBASE TESTS PASSED ===\n", g_tests_passed);
   return 0;
}

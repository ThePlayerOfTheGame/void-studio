/*
 * Void Studio Independent Mali kbase Simulator (LD_PRELOAD)
 *
 * Intercepts open/openat/close/ioctl/mmap/munmap calls targeting /dev/mali0
 * (or $VOID_MALI_DEVICE) to simulate ARM Mali JM kernel drivers for offline
 * end-to-end Vulkan ICD and probe testing on x86_64 host and under qemu-aarch64.
 *
 * Profiles selected via VOID_MALI_MOCK_PROFILE:
 *   - "g57" (default): Mali-G57 MC2 (Valhall v9.0, 0x90930010 r0p1, 2 cores, kbase 11.35)
 *   - "g68":           Mali-G68 MC4 (Valhall v9.2, 0x92041010 r1p1, 4 cores, kbase 11.35,
 *                      MediaTek Dimensity 900/920/1080/7050)
 *   - "g76":           Mali-G76 MC4 (Bifrost v7, 0x72111000 r1p0, 4 cores, kbase 11.20,
 *                      Helio G95 / Redmi Note 10S; caps EXEC_VA at 1 GiB to test fallback)
 *   - "g52":           Mali-G52 MC2 (Bifrost v7, 0x72120020 r0p2, 2 cores, kbase 11.20)
 *   - "g52r1":         Mali-G52 r1 MC2 (Bifrost v7, 0x74021000 r1p0, 2 cores, kbase 11.24,
 *                      Helio G80/G85/G81 MT6769; caps EXEC_VA at 1 GiB to test fallback)
 *   - "g31":           Unsupported Mali-G31 MC1 (Bifrost v7, 0x70930000, 1 core) for rejection tests
 *
 * Also walks submitted JM job chains in memory at KBASE_IOCTL_JOB_SUBMIT to
 * record the actual hardware Job Header types (Compute, Vertex, Tiler,
 * Indexed Vertex, Malloc Vertex, Fragment).
 *
 * SPDX-License-Identifier: MIT
 */

#ifndef _GNU_SOURCE
#define _GNU_SOURCE
#endif

#include "../include/mali_kbase_uapi.h"

#include <dlfcn.h>
#include <errno.h>
#include <fcntl.h>
#include <poll.h>
#include <pthread.h>
#include <stdarg.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/mman.h>
#include <sys/stat.h>
#include <sys/syscall.h>
#include <unistd.h>

#define MAX_MOCK_CTX 16
#define MAX_MOCK_BOS 2048
#define MAX_MOCK_EXTRA_VMAS 8
#define MOCK_COOKIE_MASK (~1ULL) /* KBASE_COOKIE_MASK: bit 0 reserved -> 63 slots */
#define MOCK_COOKIE_BASE_PFN 64ULL
#define MOCK_FIRST_FREE_VA ((MOCK_COOKIE_BASE_PFN + 64ULL) << VOID_KBASE_PAGE_SHIFT)

enum mock_gpu_profile {
   MOCK_PROFILE_G57 = 0,
   MOCK_PROFILE_G76 = 1,
   MOCK_PROFILE_G52 = 2,
   MOCK_PROFILE_G52R1 = 3,
   MOCK_PROFILE_G31 = 4,
   MOCK_PROFILE_G68 = 5,
};

struct mock_bo {
   bool in_use;
   uint64_t cookie;
   uint32_t cookie_bit; /* 1..63 when bound to a pending cookie slot, 0 otherwise */
   uint64_t gpu_va;
   uint64_t size;
   uint64_t flags;
   int backing_fd;
   void *same_va_vma;
   void *extra_vmas[MAX_MOCK_EXTRA_VMAS];
   size_t extra_vma_lens[MAX_MOCK_EXTRA_VMAS];
   bool is_same_va;
   bool is_umm;
   bool is_user_buf;
   bool sticky;
};

#define MAX_MOCK_DMA_HEAPS 16

struct mock_ctx {
   bool in_use;
   int fd;         /* read end of event pipe (returned as the /dev/mali0 fd) */
   int ev_write;   /* write end of event pipe */
   bool version_checked;
   bool flags_set;
   bool tracking_mapped;
   bool exec_va_inited;
   uint64_t next_va;
   uint64_t next_exec_va;
   uint64_t cookies; /* KBASE_COOKIE_MASK (~1ULL): 63 slots (bits 1..63) */
   uint32_t active_cookies;
   struct mock_bo bos[MAX_MOCK_BOS];
};

struct mock_stats {
   uint32_t opens;
   uint32_t closes;
   uint32_t version_checks;
   uint32_t set_flags;
   uint32_t tracking_mmaps;
   uint32_t exec_inits;
   uint32_t exec_init_retries;
   uint32_t gpuprops_queries;
   uint32_t mem_allocs;
   uint32_t mem_alloc_exec;
   uint32_t alloc_bad_flags_enomem;
   uint32_t alloc_gpu_ex_bad_flags;
   uint32_t cookie_pool_exhausted;
   uint32_t max_pending_cookies;
   uint32_t leaked_cookies_on_close;
   uint32_t same_va_cookie_materialized;
   uint32_t mmap_fixed_einval;
   uint32_t mem_frees;
   uint32_t same_va_munmap_frees;
   uint32_t same_va_mem_free_einval;
   uint32_t mem_imports;
   uint32_t umm_cookie_materialized;
   uint32_t user_buf_imports;
   uint32_t user_buf_cookie_materialized;
   uint32_t sticky_maps;
   uint32_t sticky_cookie_einval;
   uint32_t mem_syncs;
   uint32_t mem_sync_einval;
   uint32_t mem_sync_vma_einval;
   uint32_t job_submits;
   uint32_t self_dep_einval;
   uint32_t jc_cookie_einval;
   uint32_t vtc_atoms;
   uint32_t frag_atoms;
   uint32_t job_compute;
   uint32_t job_vertex;
   uint32_t job_tiler;
   uint32_t job_fragment;
   uint32_t job_indexed_vertex;
   uint32_t job_malloc_vertex;
   uint32_t job_other;
   uint32_t v9_packet_bit_ok;
   uint32_t v9_packet_bit_bad;
   uint32_t v9_blended_draws;
   uint32_t v9_blended_kill_bad;
   uint32_t v9_opaque_kill_ok;
   uint32_t post_terms;
   uint32_t post_term_enotty;
   uint32_t no_mmap_prot_none;
};

static pthread_mutex_t g_lock = PTHREAD_MUTEX_INITIALIZER;
static struct mock_ctx g_ctxs[MAX_MOCK_CTX];
static int g_mock_dma_heap_fds[MAX_MOCK_DMA_HEAPS];
static struct mock_stats g_stats;
static uint64_t g_last_freed_va;

static int (*real_open)(const char *, int, ...) = NULL;
static int (*real_open64)(const char *, int, ...) = NULL;
static int (*real_openat)(int, const char *, int, ...) = NULL;
static int (*real_close)(int) = NULL;
static int (*real_ioctl)(int, unsigned long, ...) = NULL;
static void *(*real_mmap)(void *, size_t, int, int, int, off_t) = NULL;
static void *(*real_mmap64)(void *, size_t, int, int, int, off64_t) = NULL;
static int (*real_munmap)(void *, size_t) = NULL;

static enum mock_gpu_profile
active_profile(void)
{
   const char *p = getenv("VOID_MALI_MOCK_PROFILE");
   if (p) {
      if (strcmp(p, "g76") == 0 || strcmp(p, "G76") == 0)
         return MOCK_PROFILE_G76;
      if (strcmp(p, "g52") == 0 || strcmp(p, "G52") == 0)
         return MOCK_PROFILE_G52;
      if (strcmp(p, "g52r1") == 0 || strcmp(p, "G52R1") == 0)
         return MOCK_PROFILE_G52R1;
      if (strcmp(p, "g31") == 0 || strcmp(p, "G31") == 0)
         return MOCK_PROFILE_G31;
      if (strcmp(p, "g68") == 0 || strcmp(p, "G68") == 0)
         return MOCK_PROFILE_G68;
   }
   return MOCK_PROFILE_G57;
}

static void
resolve_real_syms(void)
{
   if (!real_open)
      real_open = dlsym(RTLD_NEXT, "open");
   if (!real_open64)
      real_open64 = dlsym(RTLD_NEXT, "open64");
   if (!real_openat)
      real_openat = dlsym(RTLD_NEXT, "openat");
   if (!real_close)
      real_close = dlsym(RTLD_NEXT, "close");
   if (!real_ioctl)
      real_ioctl = dlsym(RTLD_NEXT, "ioctl");
   if (!real_mmap)
      real_mmap = dlsym(RTLD_NEXT, "mmap");
   if (!real_mmap64)
      real_mmap64 = dlsym(RTLD_NEXT, "mmap64");
   if (!real_munmap)
      real_munmap = dlsym(RTLD_NEXT, "munmap");
}

static const char *
active_fault(void)
{
   const char *f = getenv("VOID_MALI_MOCK_FAULT");
   return (f && f[0]) ? f : NULL;
}

static bool
fault_is(const char *name)
{
   const char *f = active_fault();
   return f && strcmp(f, name) == 0;
}

static void
write_stats_file(void)
{
   const char *out = getenv("VOID_MALI_MOCK_STATS");
   if (!out || !out[0])
      return;
   FILE *f = fopen(out, "w");
   if (!f)
      return;
   fprintf(f,
           "opens=%u\ncloses=%u\nversion_checks=%u\nset_flags=%u\n"
           "tracking_mmaps=%u\nexec_inits=%u\nexec_init_retries=%u\n"
           "gpuprops_queries=%u\nmem_allocs=%u\nmem_alloc_exec=%u\n"
           "alloc_bad_flags_enomem=%u\nalloc_gpu_ex_bad_flags=%u\n"
           "cookie_pool_exhausted=%u\nmax_pending_cookies=%u\n"
           "leaked_cookies_on_close=%u\nsame_va_cookie_materialized=%u\n"
           "mmap_fixed_einval=%u\nmem_frees=%u\n"
           "same_va_munmap_frees=%u\nsame_va_mem_free_einval=%u\n"
           "mem_imports=%u\numm_cookie_materialized=%u\n"
           "user_buf_imports=%u\nuser_buf_cookie_materialized=%u\n"
           "sticky_maps=%u\nsticky_cookie_einval=%u\n"
           "mem_syncs=%u\nmem_sync_einval=%u\nmem_sync_vma_einval=%u\n"
           "job_submits=%u\nself_dep_einval=%u\njc_cookie_einval=%u\n"
           "vtc_atoms=%u\nfrag_atoms=%u\n"
           "job_compute=%u\njob_vertex=%u\njob_tiler=%u\n"
           "job_fragment=%u\njob_indexed_vertex=%u\n"
           "job_malloc_vertex=%u\njob_other=%u\n"
           "v9_packet_bit_ok=%u\nv9_packet_bit_bad=%u\n"
           "v9_blended_draws=%u\nv9_blended_kill_bad=%u\nv9_opaque_kill_ok=%u\n"
           "post_terms=%u\npost_term_enotty=%u\nno_mmap_prot_none=%u\n",
           g_stats.opens, g_stats.closes, g_stats.version_checks,
           g_stats.set_flags, g_stats.tracking_mmaps, g_stats.exec_inits,
           g_stats.exec_init_retries, g_stats.gpuprops_queries,
           g_stats.mem_allocs, g_stats.mem_alloc_exec,
           g_stats.alloc_bad_flags_enomem, g_stats.alloc_gpu_ex_bad_flags,
           g_stats.cookie_pool_exhausted, g_stats.max_pending_cookies,
           g_stats.leaked_cookies_on_close, g_stats.same_va_cookie_materialized,
           g_stats.mmap_fixed_einval, g_stats.mem_frees,
           g_stats.same_va_munmap_frees, g_stats.same_va_mem_free_einval,
           g_stats.mem_imports, g_stats.umm_cookie_materialized,
           g_stats.user_buf_imports, g_stats.user_buf_cookie_materialized,
           g_stats.sticky_maps, g_stats.sticky_cookie_einval,
           g_stats.mem_syncs, g_stats.mem_sync_einval, g_stats.mem_sync_vma_einval,
           g_stats.job_submits, g_stats.self_dep_einval, g_stats.jc_cookie_einval,
           g_stats.vtc_atoms, g_stats.frag_atoms,
           g_stats.job_compute, g_stats.job_vertex, g_stats.job_tiler,
           g_stats.job_fragment, g_stats.job_indexed_vertex,
           g_stats.job_malloc_vertex, g_stats.job_other,
           g_stats.v9_packet_bit_ok, g_stats.v9_packet_bit_bad,
           g_stats.v9_blended_draws, g_stats.v9_blended_kill_bad, g_stats.v9_opaque_kill_ok,
           g_stats.post_terms, g_stats.post_term_enotty,
           g_stats.no_mmap_prot_none);
   fclose(f);
}

static bool
is_mali_path(const char *path)
{
   if (!path)
      return false;
   const char *override = getenv("VOID_MALI_DEVICE");
   if (override && override[0] && strcmp(path, override) == 0)
      return true;
   return strcmp(path, "/dev/mali0") == 0;
}

static bool
is_dma_heap_or_ion_path(const char *path)
{
   if (!path)
      return false;
   return strncmp(path, "/dev/dma_heap/", 14) == 0 ||
          strcmp(path, "/dev/ion") == 0;
}

static int
create_mock_memfd(const char *name, size_t size)
{
   int mfd = (int)syscall(__NR_memfd_create, name, 1U /* MFD_CLOEXEC */);
   if (mfd < 0)
      return -1;
   if (size > 0 && ftruncate(mfd, (off_t)size) != 0) {
      int saved = errno;
      real_close(mfd);
      errno = saved;
      return -1;
   }
   return mfd;
}

static int
open_mock_dma_heap(const char *path)
{
   if (fault_is("dmabuf_eacces")) {
      errno = EACCES;
      return -1;
   }
   if (strcmp(path, "/dev/dma_heap/system") != 0) {
      errno = ENOENT;
      return -1;
   }
   int mfd = create_mock_memfd("mock_dma_heap", 0);
   if (mfd < 0)
      return -1;
   pthread_mutex_lock(&g_lock);
   for (int i = 0; i < MAX_MOCK_DMA_HEAPS; i++) {
      if (g_mock_dma_heap_fds[i] <= 0) {
         g_mock_dma_heap_fds[i] = mfd;
         pthread_mutex_unlock(&g_lock);
         return mfd;
      }
   }
   pthread_mutex_unlock(&g_lock);
   real_close(mfd);
   errno = EMFILE;
   return -1;
}

static bool
is_mock_dma_heap_fd_locked(int fd)
{
   if (fd <= 0)
      return false;
   for (int i = 0; i < MAX_MOCK_DMA_HEAPS; i++) {
      if (g_mock_dma_heap_fds[i] == fd)
         return true;
   }
   return false;
}

static void
release_mock_dma_heap_fd_locked(int fd)
{
   for (int i = 0; i < MAX_MOCK_DMA_HEAPS; i++) {
      if (g_mock_dma_heap_fds[i] == fd)
         g_mock_dma_heap_fds[i] = 0;
   }
}

static struct mock_ctx *
find_ctx_locked(int fd)
{
   if (fd < 0)
      return NULL;
   for (int i = 0; i < MAX_MOCK_CTX; i++) {
      if (g_ctxs[i].in_use && g_ctxs[i].fd == fd)
         return &g_ctxs[i];
   }
   return NULL;
}

static int
create_mock_ctx(void)
{
   if (fault_is("exit_during_open"))
      _exit(87);
   if (fault_is("open_eacces")) {
      errno = EACCES;
      return -1;
   }
   int pfd[2];
   if (pipe(pfd) != 0)
      return -1;
   fcntl(pfd[0], F_SETFD, FD_CLOEXEC);
   fcntl(pfd[1], F_SETFD, FD_CLOEXEC);

   pthread_mutex_lock(&g_lock);
   for (int i = 0; i < MAX_MOCK_CTX; i++) {
      if (!g_ctxs[i].in_use) {
         memset(&g_ctxs[i], 0, sizeof(g_ctxs[i]));
         g_ctxs[i].in_use = true;
         g_ctxs[i].fd = pfd[0];
         g_ctxs[i].ev_write = pfd[1];
         g_ctxs[i].next_va = 0x0000010000000000ULL;
         g_ctxs[i].next_exec_va = 0x0000008000000000ULL;
         g_ctxs[i].cookies = MOCK_COOKIE_MASK;
         g_ctxs[i].active_cookies = 0;
         g_stats.opens++;
         write_stats_file();
         pthread_mutex_unlock(&g_lock);
         return pfd[0];
      }
   }
   pthread_mutex_unlock(&g_lock);
   close(pfd[0]);
   close(pfd[1]);
   errno = EMFILE;
   return -1;
}

static void
tlv_put(uint8_t *buf, size_t *len, uint32_t id, uint32_t sz_code, uint64_t val)
{
   uint32_t key = (id << 2) | (sz_code & 3U);
   uint32_t nb = 1U << (sz_code & 3U);
   buf[(*len)++] = (uint8_t)(key & 0xFF);
   buf[(*len)++] = (uint8_t)((key >> 8) & 0xFF);
   buf[(*len)++] = (uint8_t)((key >> 16) & 0xFF);
   buf[(*len)++] = (uint8_t)((key >> 24) & 0xFF);
   for (uint32_t i = 0; i < nb; i++)
      buf[(*len)++] = (uint8_t)((val >> (8U * i)) & 0xFF);
}

static size_t
build_profile_props(uint8_t *buf, enum mock_gpu_profile prof)
{
   size_t n = 0;
   if (prof == MOCK_PROFILE_G76) {
      /* Mali-G76 MC4 (Bifrost v7 JM, Helio G95 / Redmi Note 10S, r1p0) */
      tlv_put(buf, &n, KBASE_GPUPROP_PRODUCT_ID, KBASE_GPUPROP_VALUE_SIZE_U32, 0x7211U);
      tlv_put(buf, &n, KBASE_GPUPROP_MAJOR_REVISION, KBASE_GPUPROP_VALUE_SIZE_U16, 1U);
      tlv_put(buf, &n, KBASE_GPUPROP_MINOR_REVISION, KBASE_GPUPROP_VALUE_SIZE_U16, 0U);
      tlv_put(buf, &n, KBASE_GPUPROP_VERSION_STATUS, KBASE_GPUPROP_VALUE_SIZE_U16, 0U);
      tlv_put(buf, &n, KBASE_GPUPROP_RAW_GPU_ID, KBASE_GPUPROP_VALUE_SIZE_U32, 0x72111000U);
      tlv_put(buf, &n, KBASE_GPUPROP_RAW_SHADER_PRESENT, KBASE_GPUPROP_VALUE_SIZE_U64, 0xFULL);
      tlv_put(buf, &n, KBASE_GPUPROP_RAW_TILER_PRESENT, KBASE_GPUPROP_VALUE_SIZE_U64, 0x1ULL);
      tlv_put(buf, &n, KBASE_GPUPROP_RAW_L2_PRESENT, KBASE_GPUPROP_VALUE_SIZE_U64, 0x1ULL);
      tlv_put(buf, &n, KBASE_GPUPROP_RAW_L2_FEATURES, KBASE_GPUPROP_VALUE_SIZE_U32, 0x07130206U);
      tlv_put(buf, &n, KBASE_GPUPROP_RAW_MEM_FEATURES, KBASE_GPUPROP_VALUE_SIZE_U32, 0x00000001U);
      tlv_put(buf, &n, KBASE_GPUPROP_RAW_MMU_FEATURES, KBASE_GPUPROP_VALUE_SIZE_U32, 0x00002830U);
      tlv_put(buf, &n, KBASE_GPUPROP_RAW_TILER_FEATURES, KBASE_GPUPROP_VALUE_SIZE_U32, 0x00000809U);
      tlv_put(buf, &n, KBASE_GPUPROP_RAW_TEXTURE_FEATURES_0, KBASE_GPUPROP_VALUE_SIZE_U32, 0xFFFFFFFFU);
      tlv_put(buf, &n, KBASE_GPUPROP_RAW_TEXTURE_FEATURES_1, KBASE_GPUPROP_VALUE_SIZE_U32, 0x0000FFFFU);
      tlv_put(buf, &n, KBASE_GPUPROP_RAW_THREAD_MAX_THREADS, KBASE_GPUPROP_VALUE_SIZE_U32, 768U);
      tlv_put(buf, &n, KBASE_GPUPROP_RAW_THREAD_MAX_WORKGROUP_SIZE, KBASE_GPUPROP_VALUE_SIZE_U32, 384U);
      tlv_put(buf, &n, KBASE_GPUPROP_RAW_THREAD_FEATURES, KBASE_GPUPROP_VALUE_SIZE_U32, (4U << 24) | 24576U);
      tlv_put(buf, &n, KBASE_GPUPROP_RAW_THREAD_TLS_ALLOC, KBASE_GPUPROP_VALUE_SIZE_U32, 768U);
      tlv_put(buf, &n, KBASE_GPUPROP_RAW_COHERENCY_MODE, KBASE_GPUPROP_VALUE_SIZE_U32, 31U);
      tlv_put(buf, &n, KBASE_GPUPROP_GPU_AVAILABLE_MEMORY_SIZE, KBASE_GPUPROP_VALUE_SIZE_U64, 6ULL << 30);
   } else if (prof == MOCK_PROFILE_G52) {
      /* Mali-G52 MC2 (Bifrost v7 JM, 0x72120020 r0p2, 2 cores, 16 KiB color TIB) */
      tlv_put(buf, &n, KBASE_GPUPROP_PRODUCT_ID, KBASE_GPUPROP_VALUE_SIZE_U32, 0x7212U);
      tlv_put(buf, &n, KBASE_GPUPROP_MAJOR_REVISION, KBASE_GPUPROP_VALUE_SIZE_U16, 0U);
      tlv_put(buf, &n, KBASE_GPUPROP_MINOR_REVISION, KBASE_GPUPROP_VALUE_SIZE_U16, 2U);
      tlv_put(buf, &n, KBASE_GPUPROP_VERSION_STATUS, KBASE_GPUPROP_VALUE_SIZE_U16, 0U);
      tlv_put(buf, &n, KBASE_GPUPROP_RAW_GPU_ID, KBASE_GPUPROP_VALUE_SIZE_U32, 0x72120020U);
      tlv_put(buf, &n, KBASE_GPUPROP_RAW_SHADER_PRESENT, KBASE_GPUPROP_VALUE_SIZE_U64, 0x3ULL);
      tlv_put(buf, &n, KBASE_GPUPROP_RAW_TILER_PRESENT, KBASE_GPUPROP_VALUE_SIZE_U64, 0x1ULL);
      tlv_put(buf, &n, KBASE_GPUPROP_RAW_L2_PRESENT, KBASE_GPUPROP_VALUE_SIZE_U64, 0x1ULL);
      tlv_put(buf, &n, KBASE_GPUPROP_RAW_L2_FEATURES, KBASE_GPUPROP_VALUE_SIZE_U32, 0x07120206U);
      tlv_put(buf, &n, KBASE_GPUPROP_RAW_MEM_FEATURES, KBASE_GPUPROP_VALUE_SIZE_U32, 0x00000001U);
      tlv_put(buf, &n, KBASE_GPUPROP_RAW_MMU_FEATURES, KBASE_GPUPROP_VALUE_SIZE_U32, 0x00002830U);
      tlv_put(buf, &n, KBASE_GPUPROP_RAW_TILER_FEATURES, KBASE_GPUPROP_VALUE_SIZE_U32, 0x00000809U);
      tlv_put(buf, &n, KBASE_GPUPROP_RAW_TEXTURE_FEATURES_0, KBASE_GPUPROP_VALUE_SIZE_U32, 0xFFFFFFFFU);
      tlv_put(buf, &n, KBASE_GPUPROP_RAW_TEXTURE_FEATURES_1, KBASE_GPUPROP_VALUE_SIZE_U32, 0x0000FFFFU);
      tlv_put(buf, &n, KBASE_GPUPROP_RAW_THREAD_MAX_THREADS, KBASE_GPUPROP_VALUE_SIZE_U32, 768U);
      tlv_put(buf, &n, KBASE_GPUPROP_RAW_THREAD_MAX_WORKGROUP_SIZE, KBASE_GPUPROP_VALUE_SIZE_U32, 384U);
      tlv_put(buf, &n, KBASE_GPUPROP_RAW_THREAD_FEATURES, KBASE_GPUPROP_VALUE_SIZE_U32, (4U << 24) | 24576U);
      tlv_put(buf, &n, KBASE_GPUPROP_RAW_THREAD_TLS_ALLOC, KBASE_GPUPROP_VALUE_SIZE_U32, 768U);
      tlv_put(buf, &n, KBASE_GPUPROP_RAW_COHERENCY_MODE, KBASE_GPUPROP_VALUE_SIZE_U32, 31U);
      tlv_put(buf, &n, KBASE_GPUPROP_GPU_AVAILABLE_MEMORY_SIZE, KBASE_GPUPROP_VALUE_SIZE_U64, 4ULL << 30);
   } else if (prof == MOCK_PROFILE_G52R1) {
      /* Mali-G52 r1 MC2 (Bifrost v7 JM, Helio G80/G85/G81 MT6769, 0x74021000 r1p0, 2 cores, 8 KiB TIB) */
      tlv_put(buf, &n, KBASE_GPUPROP_PRODUCT_ID, KBASE_GPUPROP_VALUE_SIZE_U32, 0x7402U);
      tlv_put(buf, &n, KBASE_GPUPROP_MAJOR_REVISION, KBASE_GPUPROP_VALUE_SIZE_U16, 1U);
      tlv_put(buf, &n, KBASE_GPUPROP_MINOR_REVISION, KBASE_GPUPROP_VALUE_SIZE_U16, 0U);
      tlv_put(buf, &n, KBASE_GPUPROP_VERSION_STATUS, KBASE_GPUPROP_VALUE_SIZE_U16, 0U);
      tlv_put(buf, &n, KBASE_GPUPROP_RAW_GPU_ID, KBASE_GPUPROP_VALUE_SIZE_U32, 0x74021000U);
      tlv_put(buf, &n, KBASE_GPUPROP_RAW_SHADER_PRESENT, KBASE_GPUPROP_VALUE_SIZE_U64, 0x3ULL);
      tlv_put(buf, &n, KBASE_GPUPROP_RAW_TILER_PRESENT, KBASE_GPUPROP_VALUE_SIZE_U64, 0x1ULL);
      tlv_put(buf, &n, KBASE_GPUPROP_RAW_L2_PRESENT, KBASE_GPUPROP_VALUE_SIZE_U64, 0x1ULL);
      tlv_put(buf, &n, KBASE_GPUPROP_RAW_L2_FEATURES, KBASE_GPUPROP_VALUE_SIZE_U32, 0x07120206U);
      tlv_put(buf, &n, KBASE_GPUPROP_RAW_MEM_FEATURES, KBASE_GPUPROP_VALUE_SIZE_U32, 0x00000001U);
      tlv_put(buf, &n, KBASE_GPUPROP_RAW_MMU_FEATURES, KBASE_GPUPROP_VALUE_SIZE_U32, 0x00002830U);
      tlv_put(buf, &n, KBASE_GPUPROP_RAW_TILER_FEATURES, KBASE_GPUPROP_VALUE_SIZE_U32, 0x00000809U);
      tlv_put(buf, &n, KBASE_GPUPROP_RAW_TEXTURE_FEATURES_0, KBASE_GPUPROP_VALUE_SIZE_U32, 0xFFFFFFFFU);
      tlv_put(buf, &n, KBASE_GPUPROP_RAW_TEXTURE_FEATURES_1, KBASE_GPUPROP_VALUE_SIZE_U32, 0x0000FFFFU);
      tlv_put(buf, &n, KBASE_GPUPROP_RAW_THREAD_MAX_THREADS, KBASE_GPUPROP_VALUE_SIZE_U32, 512U);
      tlv_put(buf, &n, KBASE_GPUPROP_RAW_THREAD_MAX_WORKGROUP_SIZE, KBASE_GPUPROP_VALUE_SIZE_U32, 384U);
      tlv_put(buf, &n, KBASE_GPUPROP_RAW_THREAD_FEATURES, KBASE_GPUPROP_VALUE_SIZE_U32, (4U << 24) | 16384U);
      tlv_put(buf, &n, KBASE_GPUPROP_RAW_THREAD_TLS_ALLOC, KBASE_GPUPROP_VALUE_SIZE_U32, 512U);
      tlv_put(buf, &n, KBASE_GPUPROP_RAW_COHERENCY_MODE, KBASE_GPUPROP_VALUE_SIZE_U32, 31U);
      tlv_put(buf, &n, KBASE_GPUPROP_GPU_AVAILABLE_MEMORY_SIZE, KBASE_GPUPROP_VALUE_SIZE_U64, 4ULL << 30);
   } else if (prof == MOCK_PROFILE_G31) {
      /* Unsupported Mali-G31 MC1 (Bifrost v7, 0x70930000) for negative & override rejection tests */
      tlv_put(buf, &n, KBASE_GPUPROP_PRODUCT_ID, KBASE_GPUPROP_VALUE_SIZE_U32, 0x7093U);
      tlv_put(buf, &n, KBASE_GPUPROP_MAJOR_REVISION, KBASE_GPUPROP_VALUE_SIZE_U16, 0U);
      tlv_put(buf, &n, KBASE_GPUPROP_MINOR_REVISION, KBASE_GPUPROP_VALUE_SIZE_U16, 0U);
      tlv_put(buf, &n, KBASE_GPUPROP_VERSION_STATUS, KBASE_GPUPROP_VALUE_SIZE_U16, 0U);
      tlv_put(buf, &n, KBASE_GPUPROP_RAW_GPU_ID, KBASE_GPUPROP_VALUE_SIZE_U32, 0x70930000U);
      tlv_put(buf, &n, KBASE_GPUPROP_RAW_SHADER_PRESENT, KBASE_GPUPROP_VALUE_SIZE_U64, 0x1ULL);
      tlv_put(buf, &n, KBASE_GPUPROP_RAW_TILER_PRESENT, KBASE_GPUPROP_VALUE_SIZE_U64, 0x1ULL);
      tlv_put(buf, &n, KBASE_GPUPROP_RAW_L2_PRESENT, KBASE_GPUPROP_VALUE_SIZE_U64, 0x1ULL);
      tlv_put(buf, &n, KBASE_GPUPROP_RAW_L2_FEATURES, KBASE_GPUPROP_VALUE_SIZE_U32, 0x07110206U);
      tlv_put(buf, &n, KBASE_GPUPROP_RAW_MEM_FEATURES, KBASE_GPUPROP_VALUE_SIZE_U32, 0x00000001U);
      tlv_put(buf, &n, KBASE_GPUPROP_RAW_MMU_FEATURES, KBASE_GPUPROP_VALUE_SIZE_U32, 0x00002830U);
      tlv_put(buf, &n, KBASE_GPUPROP_RAW_TILER_FEATURES, KBASE_GPUPROP_VALUE_SIZE_U32, 0x00000809U);
      tlv_put(buf, &n, KBASE_GPUPROP_RAW_TEXTURE_FEATURES_0, KBASE_GPUPROP_VALUE_SIZE_U32, 0xFFFFFFFFU);
      tlv_put(buf, &n, KBASE_GPUPROP_RAW_THREAD_MAX_THREADS, KBASE_GPUPROP_VALUE_SIZE_U32, 512U);
      tlv_put(buf, &n, KBASE_GPUPROP_RAW_THREAD_MAX_WORKGROUP_SIZE, KBASE_GPUPROP_VALUE_SIZE_U32, 384U);
      tlv_put(buf, &n, KBASE_GPUPROP_RAW_THREAD_FEATURES, KBASE_GPUPROP_VALUE_SIZE_U32, (4U << 24) | 16384U);
      tlv_put(buf, &n, KBASE_GPUPROP_RAW_COHERENCY_MODE, KBASE_GPUPROP_VALUE_SIZE_U32, 31U);
      tlv_put(buf, &n, KBASE_GPUPROP_GPU_AVAILABLE_MEMORY_SIZE, KBASE_GPUPROP_VALUE_SIZE_U64, 4ULL << 30);
   } else if (prof == MOCK_PROFILE_G68) {
      /* Mali-G68 MC4 (Valhall v9.2 JM, Dimensity 900/920/1080/7050, r1p1) */
      tlv_put(buf, &n, KBASE_GPUPROP_PRODUCT_ID, KBASE_GPUPROP_VALUE_SIZE_U32, 0x9204U);
      tlv_put(buf, &n, KBASE_GPUPROP_MAJOR_REVISION, KBASE_GPUPROP_VALUE_SIZE_U16, 1U);
      tlv_put(buf, &n, KBASE_GPUPROP_MINOR_REVISION, KBASE_GPUPROP_VALUE_SIZE_U16, 1U);
      tlv_put(buf, &n, KBASE_GPUPROP_VERSION_STATUS, KBASE_GPUPROP_VALUE_SIZE_U16, 0U);
      tlv_put(buf, &n, KBASE_GPUPROP_RAW_GPU_ID, KBASE_GPUPROP_VALUE_SIZE_U32, 0x92041010U);
      tlv_put(buf, &n, KBASE_GPUPROP_RAW_SHADER_PRESENT, KBASE_GPUPROP_VALUE_SIZE_U64, 0xFULL);
      tlv_put(buf, &n, KBASE_GPUPROP_RAW_TILER_PRESENT, KBASE_GPUPROP_VALUE_SIZE_U64, 0x1ULL);
      tlv_put(buf, &n, KBASE_GPUPROP_RAW_L2_PRESENT, KBASE_GPUPROP_VALUE_SIZE_U64, 0x1ULL);
      tlv_put(buf, &n, KBASE_GPUPROP_RAW_L2_FEATURES, KBASE_GPUPROP_VALUE_SIZE_U32, 0x07130206U);
      tlv_put(buf, &n, KBASE_GPUPROP_RAW_MEM_FEATURES, KBASE_GPUPROP_VALUE_SIZE_U32, 0x00000001U);
      tlv_put(buf, &n, KBASE_GPUPROP_RAW_MMU_FEATURES, KBASE_GPUPROP_VALUE_SIZE_U32, 0x00002830U);
      tlv_put(buf, &n, KBASE_GPUPROP_RAW_TILER_FEATURES, KBASE_GPUPROP_VALUE_SIZE_U32, 0x00000809U);
      tlv_put(buf, &n, KBASE_GPUPROP_RAW_TEXTURE_FEATURES_0, KBASE_GPUPROP_VALUE_SIZE_U32, 0xFFFFFFFFU);
      tlv_put(buf, &n, KBASE_GPUPROP_RAW_TEXTURE_FEATURES_1, KBASE_GPUPROP_VALUE_SIZE_U32, 0x0000FFFFU);
      tlv_put(buf, &n, KBASE_GPUPROP_RAW_THREAD_MAX_THREADS, KBASE_GPUPROP_VALUE_SIZE_U32, 512U);
      tlv_put(buf, &n, KBASE_GPUPROP_RAW_THREAD_MAX_WORKGROUP_SIZE, KBASE_GPUPROP_VALUE_SIZE_U32, 512U);
      tlv_put(buf, &n, KBASE_GPUPROP_RAW_THREAD_FEATURES, KBASE_GPUPROP_VALUE_SIZE_U32, (4U << 24) | 16384U);
      tlv_put(buf, &n, KBASE_GPUPROP_RAW_THREAD_TLS_ALLOC, KBASE_GPUPROP_VALUE_SIZE_U32, 512U);
      tlv_put(buf, &n, KBASE_GPUPROP_RAW_COHERENCY_MODE, KBASE_GPUPROP_VALUE_SIZE_U32, 31U);
      tlv_put(buf, &n, KBASE_GPUPROP_GPU_AVAILABLE_MEMORY_SIZE, KBASE_GPUPROP_VALUE_SIZE_U64, 8ULL << 30);
   } else {
      /* Mali-G57 MC2 (Valhall v9 JM, Helio G99 / MT6789 / Samsung A175F, r0p1,
       * strict MT6789 Android 16 kbase r54p1 UAPI 11.46 profile: sparse core
       * mask 0x5, BC1-BC3 texture features, RAW_THREAD_FEATURES=0x00048000,
       * TLS_ALLOC=1024 preceding RAZ RAW_THREAD_TLS_ALLOC=0, COHERENCY_NONE). */
      uint32_t prod_id = fault_is("unknown_gpu_id") ? 0x9080U : 0x9093U;
      uint64_t raw_gpu_id = fault_is("unknown_gpu_id")
                               ? 0x90800011ULL
                               : (fault_is("props_raw_gpu_id_zero") ? 0ULL : 0x90930010ULL);
      tlv_put(buf, &n, KBASE_GPUPROP_PRODUCT_ID, KBASE_GPUPROP_VALUE_SIZE_U32, prod_id);
      tlv_put(buf, &n, KBASE_GPUPROP_VERSION_STATUS, KBASE_GPUPROP_VALUE_SIZE_U16, 0U);
      tlv_put(buf, &n, KBASE_GPUPROP_MINOR_REVISION, KBASE_GPUPROP_VALUE_SIZE_U16, 1U);
      tlv_put(buf, &n, KBASE_GPUPROP_MAJOR_REVISION, KBASE_GPUPROP_VALUE_SIZE_U16, 0U);
      tlv_put(buf, &n, KBASE_GPUPROP_TEXTURE_FEATURES_0, KBASE_GPUPROP_VALUE_SIZE_U32, 0xf7fe03feU);
      tlv_put(buf, &n, KBASE_GPUPROP_TEXTURE_FEATURES_1, KBASE_GPUPROP_VALUE_SIZE_U32, 0xc3fff7ffU);
      tlv_put(buf, &n, KBASE_GPUPROP_TEXTURE_FEATURES_2, KBASE_GPUPROP_VALUE_SIZE_U32, 0xbfe1ff9fU);
      tlv_put(buf, &n, KBASE_GPUPROP_TEXTURE_FEATURES_3, KBASE_GPUPROP_VALUE_SIZE_U32, 0x0000020eU);
      tlv_put(buf, &n, KBASE_GPUPROP_GPU_AVAILABLE_MEMORY_SIZE, KBASE_GPUPROP_VALUE_SIZE_U64, 6ULL << 30);
      tlv_put(buf, &n, KBASE_GPUPROP_MAX_THREADS, KBASE_GPUPROP_VALUE_SIZE_U32, 1024U);
      tlv_put(buf, &n, KBASE_GPUPROP_MAX_WORKGROUP_SIZE, KBASE_GPUPROP_VALUE_SIZE_U32, 512U);
      tlv_put(buf, &n, KBASE_GPUPROP_MAX_BARRIER_SIZE, KBASE_GPUPROP_VALUE_SIZE_U32, 512U);
      tlv_put(buf, &n, KBASE_GPUPROP_MAX_REGISTERS, KBASE_GPUPROP_VALUE_SIZE_U32, 32768U);
      tlv_put(buf, &n, KBASE_GPUPROP_MAX_TASK_QUEUE, KBASE_GPUPROP_VALUE_SIZE_U8, 4U);
      tlv_put(buf, &n, KBASE_GPUPROP_TLS_ALLOC, KBASE_GPUPROP_VALUE_SIZE_U32, 1024U);
      tlv_put(buf, &n, KBASE_GPUPROP_RAW_SHADER_PRESENT, KBASE_GPUPROP_VALUE_SIZE_U64, 0x5ULL);
      tlv_put(buf, &n, KBASE_GPUPROP_RAW_TILER_PRESENT, KBASE_GPUPROP_VALUE_SIZE_U64, 0x1ULL);
      tlv_put(buf, &n, KBASE_GPUPROP_RAW_L2_PRESENT, KBASE_GPUPROP_VALUE_SIZE_U64, 0x1ULL);
      tlv_put(buf, &n, KBASE_GPUPROP_RAW_STACK_PRESENT, KBASE_GPUPROP_VALUE_SIZE_U64, 0x5ULL);
      tlv_put(buf, &n, KBASE_GPUPROP_RAW_L2_FEATURES, KBASE_GPUPROP_VALUE_SIZE_U64, 0x08120206ULL);
      tlv_put(buf, &n, KBASE_GPUPROP_RAW_CORE_FEATURES, KBASE_GPUPROP_VALUE_SIZE_U64, 0ULL);
      tlv_put(buf, &n, KBASE_GPUPROP_RAW_MEM_FEATURES, KBASE_GPUPROP_VALUE_SIZE_U64, 0x1ULL);
      tlv_put(buf, &n, KBASE_GPUPROP_RAW_MMU_FEATURES, KBASE_GPUPROP_VALUE_SIZE_U64, 0x00002830ULL);
      tlv_put(buf, &n, KBASE_GPUPROP_RAW_TILER_FEATURES, KBASE_GPUPROP_VALUE_SIZE_U64, 0x00000809ULL);
      tlv_put(buf, &n, KBASE_GPUPROP_RAW_TEXTURE_FEATURES_0, KBASE_GPUPROP_VALUE_SIZE_U32, 0xf7fe03feU);
      tlv_put(buf, &n, KBASE_GPUPROP_RAW_TEXTURE_FEATURES_1, KBASE_GPUPROP_VALUE_SIZE_U32, 0xc3fff7ffU);
      tlv_put(buf, &n, KBASE_GPUPROP_RAW_TEXTURE_FEATURES_2, KBASE_GPUPROP_VALUE_SIZE_U32, 0xbfe1ff9fU);
      tlv_put(buf, &n, KBASE_GPUPROP_RAW_TEXTURE_FEATURES_3, KBASE_GPUPROP_VALUE_SIZE_U32, 0x0000020eU);
      tlv_put(buf, &n, KBASE_GPUPROP_RAW_GPU_ID, KBASE_GPUPROP_VALUE_SIZE_U64, raw_gpu_id);
      tlv_put(buf, &n, KBASE_GPUPROP_RAW_THREAD_MAX_THREADS, KBASE_GPUPROP_VALUE_SIZE_U32, 1024U);
      tlv_put(buf, &n, KBASE_GPUPROP_RAW_THREAD_MAX_WORKGROUP_SIZE, KBASE_GPUPROP_VALUE_SIZE_U32, 512U);
      tlv_put(buf, &n, KBASE_GPUPROP_RAW_THREAD_MAX_BARRIER_SIZE, KBASE_GPUPROP_VALUE_SIZE_U32, 512U);
      tlv_put(buf, &n, KBASE_GPUPROP_RAW_THREAD_FEATURES, KBASE_GPUPROP_VALUE_SIZE_U32, 0x00048000U);
      tlv_put(buf, &n, KBASE_GPUPROP_RAW_COHERENCY_MODE, KBASE_GPUPROP_VALUE_SIZE_U32, 31U);
      tlv_put(buf, &n, KBASE_GPUPROP_RAW_THREAD_TLS_ALLOC, KBASE_GPUPROP_VALUE_SIZE_U32, 0U);
      tlv_put(buf, &n, KBASE_GPUPROP_RAW_GPU_FEATURES, KBASE_GPUPROP_VALUE_SIZE_U64, 0ULL);
      if (fault_is("props_trailing_zero_pad")) {
         buf[n++] = 0;
         buf[n++] = 0;
      }
   }
   return n;
}

static bool
read_gpu_va_locked(const struct mock_ctx *ctx, uint64_t va, void *out, size_t need)
{
   for (int i = 0; i < MAX_MOCK_BOS; i++) {
      const struct mock_bo *bo = &ctx->bos[i];
      if (!bo->in_use || bo->backing_fd < 0 || bo->gpu_va == 0)
         continue;
      if (va >= bo->gpu_va && (va - bo->gpu_va) + need <= bo->size) {
         ssize_t n = pread(bo->backing_fd, out, need, (off_t)(va - bo->gpu_va));
         return n == (ssize_t)need;
      }
   }
   return false;
}

static void
inspect_job_chain_locked(const struct mock_ctx *ctx, uint64_t jc_va)
{
   uint64_t cur = jc_va;
   for (int hop = 0; hop < 64 && cur != 0; hop++) {
      uint8_t hdr[32];
      if (!read_gpu_va_locked(ctx, cur, hdr, sizeof(hdr)))
         break;

      uint32_t w4 = 0;
      uint64_t next_va = 0;
      memcpy(&w4, hdr + 16, sizeof(w4));
      memcpy(&next_va, hdr + 24, sizeof(next_va));

      uint32_t job_type = (w4 >> 1) & 0x7FU;
      switch (job_type) {
      case 4:  g_stats.job_compute++; break;
      case 5:  g_stats.job_vertex++; break;
      case 7:  g_stats.job_tiler++; break;
      case 9:  g_stats.job_fragment++; break;
      case 10: g_stats.job_indexed_vertex++; break;
      case 11: {
         g_stats.job_malloc_vertex++;
         /* Verify Valhall v9 MALLOC_VERTEX_JOB Draw.vertex_array.packet == 1
          * (Draw at offset 128, Vertex Array at word 2 = byte offset 136, bit 0)
          * and Allocation.vertex_packet_stride >= 16 (offset 52). */
         uint32_t va_word0 = 0;
         uint16_t alloc_pkt_stride = 0;
         bool ok_va = read_gpu_va_locked(ctx, cur + 136, &va_word0, sizeof(va_word0));
         bool ok_al = read_gpu_va_locked(ctx, cur + 52, &alloc_pkt_stride, sizeof(alloc_pkt_stride));
         if (ok_va && ok_al && (va_word0 & 1U) == 1U && alloc_pkt_stride >= 16U)
            g_stats.v9_packet_bit_ok++;
         else
            g_stats.v9_packet_bit_bad++;

         /* A draw which reads the destination (Blend word 0, bit 0) needs the
          * pixels under it: it must not kill them (Draw flags 0, bit 0) nor
          * promise that alpha 0/1 skips or replaces them (bits 7 and 8). */
         uint32_t dcd_flags = 0, blend_word0 = 0;
         uint64_t blend = 0;
         if (read_gpu_va_locked(ctx, cur + 128, &dcd_flags, sizeof(dcd_flags)) &&
             read_gpu_va_locked(ctx, cur + 128 + 48, &blend, sizeof(blend)) &&
             (blend & 0xF) != 0) {
            bool reads_dest = false;
            for (uint64_t i = 0; i < (blend & 0xF); i++) {
               if (read_gpu_va_locked(ctx, (blend & ~0xFULL) + i * 16, &blend_word0,
                                      sizeof(blend_word0)) &&
                   (blend_word0 & 1U))
                  reads_dest = true;
            }
            if (reads_dest) {
               g_stats.v9_blended_draws++;
               if (dcd_flags & ((1U << 0) | (1U << 7) | (1U << 8)))
                  g_stats.v9_blended_kill_bad++;
            } else if (dcd_flags & 1U) {
               g_stats.v9_opaque_kill_ok++;
            }
         }
         break;
      }
      default: g_stats.job_other++; break;
      }

      if (next_va == cur)
         break;
      cur = next_va;
   }
}

/* Whether a chain ends in a v9 draw, the job which the mock makes fail. */
static bool
chain_ends_in_draw_locked(const struct mock_ctx *ctx, uint64_t jc)
{
   uint32_t type = 0;
   for (int hop = 0; hop < 64 && jc; hop++) {
      if (!read_gpu_va_locked(ctx, jc + 16, &type, sizeof(type)) ||
          !read_gpu_va_locked(ctx, jc + 24, &jc, sizeof(jc)))
         return false;
   }
   return ((type >> 1) & 0x7F) == 11;
}

static void
write_gpu_va_locked(const struct mock_ctx *ctx, uint64_t va, const void *in, size_t size)
{
   for (int i = 0; i < MAX_MOCK_BOS; i++) {
      const struct mock_bo *bo = &ctx->bos[i];
      if (bo->in_use && bo->backing_fd >= 0 && bo->gpu_va && va >= bo->gpu_va &&
          va - bo->gpu_va + size <= bo->size) {
         (void)pwrite(bo->backing_fd, in, size, (off_t)(va - bo->gpu_va));
         return;
      }
   }
}

/* What the hardware leaves in the job headers: finished jobs are marked done;
 * the last one in a failing chain gets the error and VOID_MALI_MOCK_FAULT_AT. */
static void
finish_job_chain_locked(const struct mock_ctx *ctx, uint64_t jc, uint32_t event)
{
   if (fault_is("header_not_written"))
      return;
   while (jc) {
      uint64_t next = 0, addr = 0;
      if (!read_gpu_va_locked(ctx, jc + 24, &next, sizeof(next)))
         return;
      uint32_t status = next ? BASE_JD_EVENT_DONE : event;
      if (status != BASE_JD_EVENT_DONE) {
         const char *at = getenv("VOID_MALI_MOCK_FAULT_AT");
         if (at && !strcmp(at, "self"))
            addr = jc;
         else if (at && !strcmp(at, "unknown"))
            addr = UINT64_C(0x123456789000);
         else if (at && !strcmp(at, "freed"))
            addr = g_last_freed_va;
         for (int i = 0; at && i < MAX_MOCK_BOS; i++) {
            const struct mock_bo *bo = &ctx->bos[i];
            if (bo->in_use && !strcmp(at, "past_shader") && (bo->flags & BASE_MEM_PROT_GPU_EX))
               addr = bo->gpu_va + bo->size + 64;
            if (bo->in_use && !strcmp(at, "heap") && (bo->flags & BASE_MEM_GROW_ON_GPF)) {
               addr = bo->gpu_va + 40 * VOID_KBASE_PAGE_SIZE;
               break;
            }
         }
         write_gpu_va_locked(ctx, jc + 8, &addr, sizeof(addr));
      }
      write_gpu_va_locked(ctx, jc, &status, sizeof(status));
      if (next == jc)
         return;
      jc = next;
   }
}

int
open(const char *path, int flags, ...)
{
   resolve_real_syms();
   if (is_mali_path(path))
      return create_mock_ctx();
   if (is_dma_heap_or_ion_path(path))
      return open_mock_dma_heap(path);
   mode_t mode = 0;
   if (flags & O_CREAT) {
      va_list ap;
      va_start(ap, flags);
      mode = (mode_t)va_arg(ap, int);
      va_end(ap);
      return real_open(path, flags, mode);
   }
   return real_open(path, flags);
}

int
open64(const char *path, int flags, ...)
{
   resolve_real_syms();
   if (is_mali_path(path))
      return create_mock_ctx();
   if (is_dma_heap_or_ion_path(path))
      return open_mock_dma_heap(path);
   mode_t mode = 0;
   if (flags & O_CREAT) {
      va_list ap;
      va_start(ap, flags);
      mode = (mode_t)va_arg(ap, int);
      va_end(ap);
      return real_open64(path, flags, mode);
   }
   return real_open64(path, flags);
}

int
openat(int dirfd, const char *path, int flags, ...)
{
   resolve_real_syms();
   if (is_mali_path(path))
      return create_mock_ctx();
   if (is_dma_heap_or_ion_path(path))
      return open_mock_dma_heap(path);
   mode_t mode = 0;
   if (flags & O_CREAT) {
      va_list ap;
      va_start(ap, flags);
      mode = (mode_t)va_arg(ap, int);
      va_end(ap);
      return real_openat(dirfd, path, flags, mode);
   }
   return real_openat(dirfd, path, flags);
}

int
close(int fd)
{
   resolve_real_syms();
   pthread_mutex_lock(&g_lock);
   if (is_mock_dma_heap_fd_locked(fd)) {
      release_mock_dma_heap_fd_locked(fd);
      pthread_mutex_unlock(&g_lock);
      return real_close(fd);
   }
   struct mock_ctx *ctx = find_ctx_locked(fd);
   if (ctx) {
      int ev_w = ctx->ev_write;
      g_stats.leaked_cookies_on_close += ctx->active_cookies;
      for (int i = 0; i < MAX_MOCK_BOS; i++) {
         if (ctx->bos[i].in_use && ctx->bos[i].backing_fd >= 0) {
            real_close(ctx->bos[i].backing_fd);
            ctx->bos[i].backing_fd = -1;
         }
         ctx->bos[i].in_use = false;
      }
      ctx->active_cookies = 0;
      ctx->cookies = 0;
      ctx->in_use = false;
      ctx->fd = -1;
      ctx->ev_write = -1;
      g_stats.closes++;
      write_stats_file();
      pthread_mutex_unlock(&g_lock);
      if (ev_w >= 0)
         real_close(ev_w);
      return real_close(fd);
   }
   pthread_mutex_unlock(&g_lock);
   return real_close(fd);
}

static struct mock_bo *
alloc_bo_slot(struct mock_ctx *ctx)
{
   for (int i = 0; i < MAX_MOCK_BOS; i++) {
      if (!ctx->bos[i].in_use) {
         memset(&ctx->bos[i], 0, sizeof(ctx->bos[i]));
         ctx->bos[i].in_use = true;
         ctx->bos[i].backing_fd = -1;
         return &ctx->bos[i];
      }
   }
   return NULL;
}

static bool
alloc_cookie_locked(struct mock_ctx *ctx, struct mock_bo *bo)
{
   /* Real kbase_mem_alloc() / kbase_mem_import() allocate from the per-context
    * 64-bit cookie bitmap initialized to KBASE_COOKIE_MASK (~1UL): bit 0 is
    * reserved, leaving 63 concurrent pending cookie slots (mali_base_kernel.h:152,
    * mali_kbase_context.c:241, mali_kbase_mem_linux.c:450-465). */
   if (ctx->cookies == 0ULL) {
      g_stats.cookie_pool_exhausted++;
      return false;
   }
   uint32_t bit = (uint32_t)__builtin_ctzll(ctx->cookies);
   ctx->cookies &= ~(1ULL << bit);
   ctx->active_cookies++;
   if (ctx->active_cookies > g_stats.max_pending_cookies)
      g_stats.max_pending_cookies = ctx->active_cookies;
   bo->cookie_bit = bit;
   bo->cookie = (MOCK_COOKIE_BASE_PFN + (uint64_t)bit) << VOID_KBASE_PAGE_SHIFT;
   return true;
}

static void
release_cookie_locked(struct mock_ctx *ctx, struct mock_bo *bo)
{
   if (bo->cookie_bit >= 1U && bo->cookie_bit < 64U) {
      ctx->cookies |= (1ULL << bo->cookie_bit);
      bo->cookie_bit = 0;
      bo->cookie = 0;
      if (ctx->active_cookies > 0)
         ctx->active_cookies--;
   }
}

static void
free_bo_slot_locked(struct mock_ctx *ctx, struct mock_bo *bo)
{
   release_cookie_locked(ctx, bo);
   if (bo->backing_fd >= 0) {
      real_close(bo->backing_fd);
      bo->backing_fd = -1;
   }
   if (bo->gpu_va)
      g_last_freed_va = bo->gpu_va;
   bo->in_use = false;
   bo->same_va_vma = NULL;
   memset(bo->extra_vmas, 0, sizeof(bo->extra_vmas));
   memset(bo->extra_vma_lens, 0, sizeof(bo->extra_vma_lens));
   bo->gpu_va = 0;
   bo->cookie = 0;
}

int
ioctl(int fd, unsigned long req, ...)
{
   resolve_real_syms();
   va_list ap;
   va_start(ap, req);
   void *arg = va_arg(ap, void *);
   va_end(ap);

   pthread_mutex_lock(&g_lock);
   if (is_mock_dma_heap_fd_locked(fd)) {
      if (req == VOID_DMA_HEAP_IOCTL_ALLOC) {
         struct void_dma_heap_allocation_data *da =
            (struct void_dma_heap_allocation_data *)arg;
         int mfd = create_mock_memfd("mock_dmabuf", (size_t)da->len);
         pthread_mutex_unlock(&g_lock);
         if (mfd < 0)
            return -1;
         da->fd = (uint32_t)mfd;
         return 0;
      }
      pthread_mutex_unlock(&g_lock);
      errno = ENOTTY;
      return -1;
   }
   struct mock_ctx *ctx = find_ctx_locked(fd);
   if (!ctx) {
      pthread_mutex_unlock(&g_lock);
      return real_ioctl(fd, req, arg);
   }

   enum mock_gpu_profile prof = active_profile();
   int rc = 0;

   if (req == KBASE_IOCTL_VERSION_CHECK) {
      if (fault_is("ver_eacces")) {
         errno = EACCES;
         rc = -1;
      } else {
         struct kbase_ioctl_version_check *v =
            (struct kbase_ioctl_version_check *)arg;
         if (fault_is("ver_csf_major1")) {
            v->major = 1;
            v->minor = 18;
         } else {
            uint16_t k_minor = 46; /* MT6789 Android 16 r54p1 JM 11.46 */
            if (prof == MOCK_PROFILE_G76 || prof == MOCK_PROFILE_G52 || prof == MOCK_PROFILE_G31)
               k_minor = 20;
            else if (prof == MOCK_PROFILE_G52R1)
               k_minor = 24;
            else if (prof == MOCK_PROFILE_G68)
               k_minor = 38;
            if (v->major == 11) {
               if (v->minor > k_minor)
                  v->minor = k_minor;
            } else {
               v->major = 11;
               v->minor = k_minor;
            }
         }
         ctx->version_checked = true;
         g_stats.version_checks++;
      }
   } else if (req == KBASE_IOCTL_VERSION_CHECK_RESERVED) {
      errno = EPERM;
      rc = -1;
   } else if (req == KBASE_IOCTL_SET_FLAGS) {
      if (fault_is("set_flags_enomem")) {
         errno = ENOMEM;
         rc = -1;
      } else if (fault_is("set_flags_eacces")) {
         errno = EACCES;
         rc = -1;
      } else if (ctx->flags_set) {
         errno = EINVAL;
         rc = -1;
      } else {
         ctx->flags_set = true;
         g_stats.set_flags++;
      }
   } else if (req == KBASE_IOCTL_MEM_EXEC_INIT) {
      struct kbase_ioctl_mem_exec_init *ei =
         (struct kbase_ioctl_mem_exec_init *)arg;
      /* Simulate real MediaTek EXEC_VA limits:
       * - MT6789 r54p1 (g57): rejects > 1024 pages (4 MiB) with EPERM
       * - Helio G95/G80/G85 (g76/g52r1): rejects > 1 GiB with EINVAL */
      if (fault_is("exec_va_all_eperm")) {
         g_stats.exec_init_retries++;
         errno = EPERM;
         rc = -1;
      } else if (prof == MOCK_PROFILE_G57 && ei->va_pages > (1ULL << 10)) {
         g_stats.exec_init_retries++;
         errno = EPERM;
         rc = -1;
      } else if ((prof == MOCK_PROFILE_G76 || prof == MOCK_PROFILE_G52R1) &&
                 ei->va_pages > (1ULL << 18)) {
         g_stats.exec_init_retries++;
         errno = EINVAL;
         rc = -1;
      } else {
         ctx->exec_va_inited = true;
         g_stats.exec_inits++;
      }
   } else if (req == KBASE_IOCTL_GET_GPUPROPS) {
      if (fault_is("props_eacces")) {
         errno = EACCES;
         rc = -1;
      } else {
         struct kbase_ioctl_get_gpuprops *gp =
            (struct kbase_ioctl_get_gpuprops *)arg;
         uint8_t tmp[1024];
         size_t n = build_profile_props(tmp, prof);
         if (gp->size == 0) {
            rc = (int)n;
         } else if (gp->size < n) {
            errno = EINVAL;
            rc = -1;
         } else {
            memcpy((void *)(uintptr_t)gp->buffer, tmp, n);
            g_stats.gpuprops_queries++;
            rc = (int)n;
         }
      }
   } else if (req == KBASE_IOCTL_MEM_ALLOC) {
      union kbase_ioctl_mem_alloc *ma = (union kbase_ioctl_mem_alloc *)arg;
      uint64_t inflags = ma->in.flags;
      /* Strictly enforce AOSP android16-6.12 kbase_check_alloc_flags() and
       * kbase_check_alloc_sizes(), returning -ENOMEM on any rejection just
       * like kbase_api_mem_alloc() (kbase_mem.c:2061-2333). */
      bool bad_gpu_ex =
         (inflags & BASE_MEM_PROT_GPU_EX) &&
         (inflags & (BASE_MEM_PROT_GPU_WR | BASE_MEM_GROW_ON_GPF |
                     BASE_MEM_TILER_ALIGN_TOP | BASE_MEM_GPU_VA_SAME_4GB_PAGE));
      bool bad_flags =
         (inflags == 0) ||
         ((inflags & (BASE_MEM_PROT_CPU_RD | BASE_MEM_PROT_GPU_RD)) == 0) ||
         ((inflags & (BASE_MEM_PROT_CPU_WR | BASE_MEM_PROT_GPU_WR)) == 0) ||
         ((inflags & (BASE_MEM_PROT_GPU_RD | BASE_MEM_PROT_GPU_WR)) == 0) ||
         bad_gpu_ex ||
         ((inflags & (BASE_MEM_COHERENT_LOCAL | BASE_MEM_COHERENT_SYSTEM)) ==
          (BASE_MEM_COHERENT_LOCAL | BASE_MEM_COHERENT_SYSTEM)) ||
         ((prof == MOCK_PROFILE_G57) &&
          (inflags & (BASE_MEM_DONT_NEED | BASE_MEM_PROTECTED)));
      bool bad_sizes =
         (ma->in.va_pages == 0) ||
         (ma->in.commit_pages > ma->in.va_pages) ||
         ((inflags & BASE_MEM_GROW_ON_GPF) && ma->in.extent == 0) ||
         (!(inflags & (BASE_MEM_GROW_ON_GPF | BASE_MEM_TILER_ALIGN_TOP)) &&
          ma->in.extent != 0) ||
         ((inflags & BASE_MEM_PROT_GPU_EX) &&
          (prof == MOCK_PROFILE_G76 || prof == MOCK_PROFILE_G52 ||
           prof == MOCK_PROFILE_G52R1) &&
          ma->in.va_pages > (1ULL << 12));

      if (bad_flags || bad_sizes) {
         if (bad_gpu_ex)
            g_stats.alloc_gpu_ex_bad_flags++;
         g_stats.alloc_bad_flags_enomem++;
         errno = ENOMEM;
         rc = -1;
      } else if (fault_is("mem_alloc_exec_enomem") &&
                 (inflags & BASE_MEM_PROT_GPU_EX)) {
         errno = ENOMEM;
         rc = -1;
      } else if (fault_is("mem_alloc_same_va_enomem") &&
                 !(inflags & BASE_MEM_PROT_GPU_EX) &&
                 !(inflags & BASE_MEM_GROW_ON_GPF) &&
                 (inflags & BASE_MEM_PROT_CPU_WR) &&
                 ma->in.va_pages == 16ULL) {
         errno = ENOMEM;
         rc = -1;
      } else {
         struct mock_bo *bo = alloc_bo_slot(ctx);
         if (!bo) {
            errno = ENOMEM;
            rc = -1;
         } else {
            uint64_t sz = ma->in.va_pages * VOID_KBASE_PAGE_SIZE;
            uint64_t effective_flags = inflags;
            /* Match real 64-bit mali_kbase_context_jm.c:195-198 &
             * mali_kbase_core_linux.c:1076-1079: ALL 64-bit non-compat contexts
             * set KCTX_FORCE_SAME_VA, forcing BASE_MEM_SAME_VA on every
             * allocation except GPU_EX when EXEC_VA_ZONE is initialized. */
            if (!(effective_flags & BASE_MEM_PROT_GPU_EX) || !ctx->exec_va_inited) {
               effective_flags |= BASE_MEM_SAME_VA;
            }
            bo->size = sz;
            bo->flags = effective_flags;
            if (effective_flags & BASE_MEM_SAME_VA) {
               if (!alloc_cookie_locked(ctx, bo)) {
                  bo->in_use = false;
                  errno = ENOMEM;
                  rc = -1;
               } else {
                  /* Real kbase_mem_alloc() (mali_kbase_mem_linux.c:446-465)
                   * returns a cookie with BASE_MEM_SAME_VA set and does NOT
                   * set BASE_MEM_NEED_MMAP (only MEM_IMPORT/MEM_ALIAS do). */
                  ma->out.flags = effective_flags;
                  ma->out.gpu_va = bo->cookie;
               }
            } else {
               uint64_t va;
               if (effective_flags & BASE_MEM_PROT_GPU_EX) {
                  va = ctx->next_exec_va;
                  ctx->next_exec_va += (sz + 0xFFFFULL) & ~0xFFFFULL;
               } else {
                  va = ctx->next_va;
                  ctx->next_va += (sz + 0xFFFFULL) & ~0xFFFFULL;
               }
               bo->gpu_va = va;
               ma->out.flags = effective_flags;
               ma->out.gpu_va = va;
            }
            if (rc == 0) {
               g_stats.mem_allocs++;
               if (effective_flags & BASE_MEM_PROT_GPU_EX)
                  g_stats.mem_alloc_exec++;
            }
         }
      }
   } else if (req == KBASE_IOCTL_MEM_IMPORT) {
      union kbase_ioctl_mem_import *mi = (union kbase_ioctl_mem_import *)arg;
      struct mock_bo *bo = alloc_bo_slot(ctx);
      if (!bo) {
         errno = ENOMEM;
         rc = -1;
      } else if (mi->in.type == BASE_MEM_IMPORT_TYPE_UMM) {
         if (fault_is("dmabuf_eacces")) {
            /* Without dma_heap/ion, a plain memfd is not a kernel dma_buf. */
            bo->in_use = false;
            errno = EINVAL;
            rc = -1;
         } else {
            int imp_fd = *(const int *)(uintptr_t)mi->in.phandle;
            struct stat st;
            uint64_t sz = VOID_KBASE_PAGE_SIZE;
            if (fstat(imp_fd, &st) == 0 && st.st_size > 0)
               sz = (uint64_t)st.st_size;
            sz = (sz + VOID_KBASE_PAGE_SIZE - 1ULL) & ~(VOID_KBASE_PAGE_SIZE - 1ULL);
            /* 64-bit kbase_mem_from_umm() (mali_kbase_mem_linux.c:1494,1522)
             * clears BASE_MEM_SAME_VA, places UMM in SAME_VA_ZONE, and returns
             * a cookie from kctx->cookies with BASE_MEM_NEED_MMAP set. */
            if (!alloc_cookie_locked(ctx, bo)) {
               bo->in_use = false;
               errno = ENOMEM;
               rc = -1;
            } else {
               bo->size = sz;
               bo->flags = (mi->in.flags & ~BASE_MEM_SAME_VA) | BASE_MEM_NEED_MMAP;
               bo->is_umm = true;
               mi->out.flags = bo->flags;
               mi->out.gpu_va = bo->cookie;
               mi->out.va_pages = sz >> VOID_KBASE_PAGE_SHIFT;
               g_stats.mem_imports++;
            }
         }
      } else if (mi->in.type == BASE_MEM_IMPORT_TYPE_USER_BUFFER) {
         const struct base_mem_import_user_buffer *ub =
            (const struct base_mem_import_user_buffer *)(uintptr_t)mi->in.phandle;
         if (!ub || !ub->ptr || ub->length == 0) {
            bo->in_use = false;
            errno = EINVAL;
            rc = -1;
         } else {
            uint64_t sz =
               (ub->length + VOID_KBASE_PAGE_SIZE - 1ULL) &
               ~(VOID_KBASE_PAGE_SIZE - 1ULL);
            if (!alloc_cookie_locked(ctx, bo)) {
               bo->in_use = false;
               errno = ENOMEM;
               rc = -1;
            } else {
               bo->size = sz;
               bo->flags = (mi->in.flags & ~BASE_MEM_SAME_VA) | BASE_MEM_NEED_MMAP;
               bo->is_user_buf = true;
               mi->out.flags = bo->flags;
               mi->out.gpu_va = bo->cookie;
               mi->out.va_pages = sz >> VOID_KBASE_PAGE_SHIFT;
               g_stats.user_buf_imports++;
            }
         }
      } else {
         bo->in_use = false;
         errno = EINVAL;
         rc = -1;
      }
   } else if (req == KBASE_IOCTL_STICKY_RESOURCE_MAP) {
      struct kbase_ioctl_sticky_resource_map *sm =
         (struct kbase_ioctl_sticky_resource_map *)arg;
      const uint64_t *vas = (const uint64_t *)(uintptr_t)sm->address;
      bool bad = false;
      for (uint64_t c = 0; c < sm->count; c++) {
         uint64_t va = vas[c];
         if (va < MOCK_FIRST_FREE_VA) {
            bad = true;
            break;
         }
         bool found = false;
         for (int i = 0; i < MAX_MOCK_BOS; i++) {
            if (ctx->bos[i].in_use && ctx->bos[i].gpu_va == va) {
               ctx->bos[i].sticky = true;
               found = true;
               break;
            }
         }
         if (!found) {
            bad = true;
            break;
         }
      }
      if (bad) {
         g_stats.sticky_cookie_einval++;
         errno = EINVAL;
         rc = -1;
      } else {
         g_stats.sticky_maps++;
      }
   } else if (req == KBASE_IOCTL_STICKY_RESOURCE_UNMAP) {
      rc = 0;
   } else if (req == KBASE_IOCTL_MEM_FREE) {
      struct kbase_ioctl_mem_free *mf = (struct kbase_ioctl_mem_free *)arg;
      for (int i = 0; i < MAX_MOCK_BOS; i++) {
         if (ctx->bos[i].in_use &&
             (ctx->bos[i].gpu_va == mf->gpu_addr ||
              ctx->bos[i].cookie == mf->gpu_addr)) {
            /* Real kbase_mem_free() rejects materialized SAME_VA regions with
             * -EINVAL (they must be freed by munmap() on the free_on_close=1 VMA). */
            if (ctx->bos[i].is_same_va && ctx->bos[i].same_va_vma != NULL) {
               g_stats.same_va_mem_free_einval++;
               errno = EINVAL;
               rc = -1;
               break;
            }
            free_bo_slot_locked(ctx, &ctx->bos[i]);
            g_stats.mem_frees++;
            break;
         }
      }
   } else if (req == KBASE_IOCTL_MEM_QUERY) {
      union kbase_ioctl_mem_query *mq = arg;
      rc = -1;
      errno = EINVAL;
      for (int i = 0; i < MAX_MOCK_BOS; i++) {
         if (ctx->bos[i].in_use && ctx->bos[i].gpu_va == mq->in.gpu_addr &&
             mq->in.query == KBASE_MEM_QUERY_COMMIT_SIZE) {
            mq->out.value = (ctx->bos[i].flags & BASE_MEM_GROW_ON_GPF)
                               ? 20 : ctx->bos[i].size / VOID_KBASE_PAGE_SIZE;
            rc = 0;
            break;
         }
      }
   } else if (req == KBASE_IOCTL_MEM_SYNC) {
      struct kbase_ioctl_mem_sync *ms = (struct kbase_ioctl_mem_sync *)arg;
      /* Real kbase_sync_now() only accepts BASE_SYNCSET_OP_MSYNC (1) or
       * BASE_SYNCSET_OP_CSYNC (2); combined 1|2 = 3 returns -EINVAL.
       * Furthermore, kbasep_find_enclosing_cpu_mapping() (mali_kbase_mem.c:625-649)
       * requires [user_addr, user_addr + size) to lie within a live /dev/mali0
       * VMA (kbase_vm_ops) belonging to this context. */
      bool valid_op = (ms->type == BASE_SYNCSET_OP_MSYNC ||
                       ms->type == BASE_SYNCSET_OP_CSYNC);
      struct mock_bo *sbo = NULL;
      if (valid_op && (ms->handle & (VOID_KBASE_PAGE_SIZE - 1ULL)) == 0 &&
          ms->handle >= MOCK_FIRST_FREE_VA) {
         for (int i = 0; i < MAX_MOCK_BOS; i++) {
            if (ctx->bos[i].in_use && ctx->bos[i].gpu_va == ms->handle) {
               sbo = &ctx->bos[i];
               break;
            }
         }
      }
      bool vma_ok = false;
      if (sbo) {
         uint64_t ustart = ms->user_addr;
         uint64_t uend = ustart + ms->size;
         if (uend >= ustart) {
            if (sbo->same_va_vma) {
               uint64_t vstart = (uint64_t)(uintptr_t)sbo->same_va_vma;
               if (ustart >= vstart && uend <= vstart + sbo->size)
                  vma_ok = true;
            }
            for (int m = 0; !vma_ok && m < MAX_MOCK_EXTRA_VMAS; m++) {
               if (sbo->extra_vmas[m]) {
                  uint64_t vstart = (uint64_t)(uintptr_t)sbo->extra_vmas[m];
                  if (ustart >= vstart && uend <= vstart + sbo->extra_vma_lens[m])
                     vma_ok = true;
               }
            }
         }
      }
      if (!valid_op || !sbo || !vma_ok) {
         if (sbo && valid_op && !vma_ok)
            g_stats.mem_sync_vma_einval++;
         g_stats.mem_sync_einval++;
         errno = EINVAL;
         rc = -1;
      } else {
         g_stats.mem_syncs++;
      }
   } else if (req == KBASE_IOCTL_JOB_SUBMIT) {
      struct kbase_ioctl_job_submit *js = arg;
      /* MT6789 11.46 takes a 64-byte record with jc at offset zero.
       * Also model the distinct upstream sequence-prefixed 64-byte ABI. */
      bool prefixed = fault_is("jm_prefix64");
      unsigned stride = prof == MOCK_PROFILE_G57 && !fault_is("jm_legacy") ? 64 : 56;
      if (fault_is("job_submit_einval") || js->stride != stride || js->nr_atoms != 1) {
         errno = EINVAL;
         rc = -1;
      } else {
         const struct base_jd_atom_v2 *atoms =
            (const struct base_jd_atom_v2 *)(uintptr_t)(js->addr + (prefixed ? 8 : 0));
         for (uint32_t i = 0; i < js->nr_atoms; i++) {
            if (!atoms[i].jc && !atoms[i].core_req && !atoms[i].atom_number) {
               struct base_jd_event_v2 echo = {
                  .event_code = BASE_JD_EVENT_DONE, .udata = atoms[i].udata,
               };
               if (fault_is("jm_bad_echo"))
                  memset(&echo.udata, 0, sizeof(echo.udata));
               if (!fault_is("jm_no_echo"))
                  (void)write(ctx->ev_write, &echo, sizeof(echo));
               continue;
            }
            if (!atoms[i].jc || !atoms[i].atom_number || !atoms[i].core_req) {
               errno = EINVAL;
               rc = -1;
               break;
            }
            if (atoms[i].jc != 0 && atoms[i].jc < MOCK_FIRST_FREE_VA) {
               g_stats.jc_cookie_einval++;
               errno = EINVAL;
               rc = -1;
               break;
            }
            /* Reject self-dependency just like kbase_jd.c */
            if ((atoms[i].pre_dep[0].dependency_type &&
                 atoms[i].pre_dep[0].atom_id == atoms[i].atom_number) ||
                (atoms[i].pre_dep[1].dependency_type &&
                 atoms[i].pre_dep[1].atom_id == atoms[i].atom_number)) {
               g_stats.self_dep_einval++;
               errno = EINVAL;
               rc = -1;
               break;
            }
            /* Reject unmaterialized cookies in extres_list */
            if ((atoms[i].core_req & BASE_JD_REQ_EXTERNAL_RESOURCES) &&
                atoms[i].nr_extres > 0) {
               const struct base_external_resource *er =
                  (const struct base_external_resource *)(uintptr_t)atoms[i].extres_list;
               bool bad_er = false;
               for (uint16_t e = 0; e < atoms[i].nr_extres; e++) {
                  if ((er[e].ext_resource & ~3ULL) < MOCK_FIRST_FREE_VA) {
                     bad_er = true;
                     break;
                  }
               }
               if (bad_er) {
                  errno = EINVAL;
                  rc = -1;
                  break;
               }
            }

            g_stats.job_submits++;
            if (atoms[i].core_req & BASE_JD_REQ_FS)
               g_stats.frag_atoms++;
            else
               g_stats.vtc_atoms++;

            inspect_job_chain_locked(ctx, atoms[i].jc);

            struct base_jd_event_v2 ev;
            memset(&ev, 0, sizeof(ev));
            ev.event_code = fault_is("gpu_fault_data_invalid") || fault_is("header_not_written")
                               ? BASE_JD_EVENT_DATA_INVALID_FAULT
                               : BASE_JD_EVENT_DONE;
            if (fault_is("fragment_read_fault") && (atoms[i].core_req & BASE_JD_REQ_FS))
               ev.event_code = BASE_JD_EVENT_JOB_READ_FAULT;
            if (fault_is("draw_read_fault") && chain_ends_in_draw_locked(ctx, atoms[i].jc))
               ev.event_code = BASE_JD_EVENT_JOB_READ_FAULT;
            finish_job_chain_locked(ctx, atoms[i].jc, ev.event_code);
            ev.atom_number = atoms[i].atom_number;
            ev.udata = atoms[i].udata;
            if (!fault_is("missing_completion"))
               (void)write(ctx->ev_write, &ev, sizeof(ev));
         }
      }
   } else if (req == KBASE_IOCTL_POST_TERM) {
      /* Live MT6789 r54p1 omits KBASE_IOCTL_POST_TERM (-ENOTTY); exercise clean
       * wake_pipe shutdown on g57 while retaining POST_TERM on older profiles. */
      if (prof == MOCK_PROFILE_G57) {
         g_stats.post_term_enotty++;
         errno = ENOTTY;
         rc = -1;
      } else {
         g_stats.post_terms++;
         struct base_jd_event_v2 ev;
         memset(&ev, 0, sizeof(ev));
         ev.event_code = BASE_JD_EVENT_DRV_TERMINATED;
         (void)write(ctx->ev_write, &ev, sizeof(ev));
      }
   } else {
      errno = ENOTTY;
      rc = -1;
   }

   write_stats_file();
   pthread_mutex_unlock(&g_lock);
   return rc;
}

static void *
mock_mmap_impl(void *addr, size_t len, int prot, int flags, int fd, off64_t off)
{
   resolve_real_syms();
   pthread_mutex_lock(&g_lock);
   struct mock_ctx *ctx = find_ctx_locked(fd);
   if (!ctx) {
      pthread_mutex_unlock(&g_lock);
      return real_mmap64 ? real_mmap64(addr, len, prot, flags, fd, off)
                         : real_mmap(addr, len, prot, flags, fd, (off_t)off);
   }

   /* Real kbase_context_get_unmapped_area() (mali_kbase_mmap.c:402) rejects
    * MAP_FIXED or any non-NULL addr with -EINVAL, and kbase_context_mmap()
    * (mali_kbase_mem_linux.c:2777) requires MAP_SHARED. */
   if ((flags & MAP_FIXED) || addr != NULL) {
      g_stats.mmap_fixed_einval++;
      write_stats_file();
      pthread_mutex_unlock(&g_lock);
      errno = EINVAL;
      return MAP_FAILED;
   }
   if (!(flags & MAP_SHARED) || len == 0) {
      pthread_mutex_unlock(&g_lock);
      errno = EINVAL;
      return MAP_FAILED;
   }

   if ((uint64_t)off == BASE_MEM_MAP_TRACKING_HANDLE) {
      ctx->tracking_mapped = true;
      g_stats.tracking_mmaps++;
      write_stats_file();
      pthread_mutex_unlock(&g_lock);
      return real_mmap(NULL, len, PROT_NONE, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
   }

   /* Enforce real kbase_mmap CPU permission checks: a NO_MMAP BO forced into
    * SAME_VA by KCTX_FORCE_SAME_VA lacks BASE_MEM_PROT_CPU_RD|WR and MUST be
    * mapped with PROT_NONE (PROT_READ/PROT_WRITE fails with EPERM per
    * mali_kbase_mem_linux.c:2718). */
   struct mock_bo *target_bo = NULL;
   for (int i = 0; i < MAX_MOCK_BOS; i++) {
      if (ctx->bos[i].in_use &&
          ((ctx->bos[i].cookie && ctx->bos[i].cookie == (uint64_t)off) ||
           (ctx->bos[i].gpu_va && ctx->bos[i].gpu_va == (uint64_t)off))) {
         target_bo = &ctx->bos[i];
         break;
      }
   }
   if (!target_bo) {
      pthread_mutex_unlock(&g_lock);
      errno = ENOMEM;
      return MAP_FAILED;
   }

   bool is_cookie_map = (target_bo->cookie != 0 && target_bo->cookie == (uint64_t)off);
   if (is_cookie_map && !(target_bo->flags & BASE_MEM_PROT_GPU_EX) &&
       len != target_bo->size) {
      pthread_mutex_unlock(&g_lock);
      errno = ENOMEM;
      return MAP_FAILED;
   }
   if (target_bo->is_umm || target_bo->is_user_buf) {
      /* Imported UMM / USER_BUFFER cookie materialization must use PROT_NONE */
      if (is_cookie_map && prot != PROT_NONE) {
         pthread_mutex_unlock(&g_lock);
         errno = EPERM;
         return MAP_FAILED;
      }
   } else {
      if (((prot & PROT_READ) && !(target_bo->flags & BASE_MEM_PROT_CPU_RD)) ||
          ((prot & PROT_WRITE) && !(target_bo->flags & BASE_MEM_PROT_CPU_WR))) {
         pthread_mutex_unlock(&g_lock);
         errno = EPERM;
         return MAP_FAILED;
      }
      if (prot == PROT_NONE &&
          !(target_bo->flags & (BASE_MEM_PROT_CPU_RD | BASE_MEM_PROT_CPU_WR))) {
         g_stats.no_mmap_prot_none++;
         write_stats_file();
      }
   }

   int mprot = (prot == PROT_NONE) ? PROT_NONE : (PROT_READ | PROT_WRITE);
   void *ptr = MAP_FAILED;
   if (!target_bo->is_umm && !target_bo->is_user_buf &&
       (target_bo->flags & (BASE_MEM_PROT_CPU_RD | BASE_MEM_PROT_CPU_WR))) {
      if (target_bo->backing_fd < 0)
         target_bo->backing_fd = create_mock_memfd("mock_mali_bo", (size_t)target_bo->size);
      if (target_bo->backing_fd >= 0) {
         ptr = real_mmap(NULL, len, mprot, MAP_SHARED, target_bo->backing_fd, 0);
      }
   } else {
      ptr = real_mmap(NULL, len, mprot, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
   }

   if (ptr != MAP_FAILED) {
      if (is_cookie_map) {
         release_cookie_locked(ctx, target_bo);
         target_bo->gpu_va = (uint64_t)(uintptr_t)ptr;
         target_bo->same_va_vma = ptr;
         target_bo->is_same_va = true;
         g_stats.same_va_cookie_materialized++;
         if (target_bo->is_umm)
            g_stats.umm_cookie_materialized++;
         else if (target_bo->is_user_buf)
            g_stats.user_buf_cookie_materialized++;
         write_stats_file();
      } else {
         for (int m = 0; m < MAX_MOCK_EXTRA_VMAS; m++) {
            if (!target_bo->extra_vmas[m]) {
               target_bo->extra_vmas[m] = ptr;
               target_bo->extra_vma_lens[m] = len;
               break;
            }
         }
      }
   }
   pthread_mutex_unlock(&g_lock);
   return ptr;
}

void *
mmap(void *addr, size_t len, int prot, int flags, int fd, off_t off)
{
   return mock_mmap_impl(addr, len, prot, flags, fd, (off64_t)off);
}

void *
mmap64(void *addr, size_t len, int prot, int flags, int fd, off64_t off)
{
   return mock_mmap_impl(addr, len, prot, flags, fd, off);
}

int
munmap(void *addr, size_t len)
{
   resolve_real_syms();
   if (addr) {
      pthread_mutex_lock(&g_lock);
      for (int c = 0; c < MAX_MOCK_CTX; c++) {
         if (!g_ctxs[c].in_use)
            continue;
         for (int i = 0; i < MAX_MOCK_BOS; i++) {
            struct mock_bo *bo = &g_ctxs[c].bos[i];
            if (!bo->in_use)
               continue;
            if (bo->is_same_va && bo->same_va_vma == addr) {
               free_bo_slot_locked(&g_ctxs[c], bo);
               g_stats.mem_frees++;
               g_stats.same_va_munmap_frees++;
               write_stats_file();
               goto done_munmap;
            }
            for (int m = 0; m < MAX_MOCK_EXTRA_VMAS; m++) {
               if (bo->extra_vmas[m] == addr) {
                  bo->extra_vmas[m] = NULL;
                  bo->extra_vma_lens[m] = 0;
                  goto done_munmap;
               }
            }
         }
      }
   done_munmap:
      pthread_mutex_unlock(&g_lock);
   }
   return real_munmap(addr, len);
}

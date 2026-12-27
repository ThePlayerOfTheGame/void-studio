/*
 * Void Studio Independent Mali kbase Backend — GPU Properties TLV Decoder
 *
 * Parses the binary TLV stream returned by KBASE_IOCTL_GET_GPUPROPS into
 * Mesa's struct pan_kmod_dev_props. Supports Bifrost JM (v6/v7, including
 * Mali-G76 MC4 0x7211 and Mali-G52 MC2 0x7212 / 0x7402) and Valhall JM
 * (v9, including Mali-G57 MC2 0x9091 / 0x9093 and Mali-G68 MC4 0x9204).
 *
 * SPDX-License-Identifier: MIT
 */

#ifndef _GNU_SOURCE
#define _GNU_SOURCE
#endif

#include "void_kbase_internal.h"

#include <errno.h>
#include <fcntl.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ioctl.h>
#include <sys/mman.h>
#include <unistd.h>

/* ============================================================================
 * Default OS I/O ops & test injection hooks
 * ============================================================================ */

static int default_ioctl(int fd, unsigned long req, void *arg)
{
   int ret;
   do {
      ret = ioctl(fd, req, arg);
   } while (ret < 0 && errno == EINTR);
   return ret;
}

static void *default_mmap(void *addr, size_t len, int prot, int flags, int fd,
                          off_t off)
{
   return mmap(addr, len, prot, flags, fd, off);
}

static int default_munmap(void *addr, size_t len)
{
   return munmap(addr, len);
}

static ssize_t default_read(int fd, void *buf, size_t count)
{
   ssize_t ret;
   do {
      ret = read(fd, buf, count);
   } while (ret < 0 && errno == EINTR);
   return ret;
}

static int default_poll(struct pollfd *fds, nfds_t nfds, int timeout_ms)
{
   int ret;
   do {
      ret = poll(fds, nfds, timeout_ms);
   } while (ret < 0 && errno == EINTR);
   return ret;
}

static int default_open(const char *path, int flags)
{
   return open(path, flags);
}

static int default_close(int fd)
{
   return close(fd);
}

const struct void_kbase_io_ops void_kbase_default_io_ops = {
   .ioctl_fn = default_ioctl,
   .mmap_fn = default_mmap,
   .munmap_fn = default_munmap,
   .read_fn = default_read,
   .poll_fn = default_poll,
   .open_fn = default_open,
   .close_fn = default_close,
};

static const struct void_kbase_io_ops *g_active_io_ops =
   &void_kbase_default_io_ops;

void
void_kbase_set_io_ops(const struct void_kbase_io_ops *ops)
{
   g_active_io_ops = ops ? ops : &void_kbase_default_io_ops;
}

const struct void_kbase_io_ops *
void_kbase_get_io_ops(void)
{
   return g_active_io_ops;
}

/* ============================================================================
 * Little-endian readers for the kbase TLV stream
 * ============================================================================ */

static uint32_t
read_le32(const uint8_t *p)
{
   return (uint32_t)p[0] | ((uint32_t)p[1] << 8) | ((uint32_t)p[2] << 16) |
          ((uint32_t)p[3] << 24);
}

static uint64_t
read_le_val(const uint8_t *p, uint32_t size_bytes)
{
   uint64_t v = 0;
   for (uint32_t i = 0; i < size_bytes; i++)
      v |= ((uint64_t)p[i]) << (8U * i);
   return v;
}

static uint32_t
arch_from_gpu_id(uint64_t gpu_id)
{
   /* ARM Mali GPU_ID encoding (v6+): arch_major is bits [31:28] of 32-bit
    * GPU_ID (or bits [15:12] of the 16-bit product_id). */
   return (uint32_t)((gpu_id >> 28) & 0xFU);
}

static uint32_t
log2_u32_floor(uint32_t v)
{
   uint32_t r = 0;
   while (v > 1U) {
      v >>= 1U;
      r++;
   }
   return r;
}

int
void_kbase_parse_gpuprops_tlv(const uint8_t *buf, size_t len,
                              struct void_kbase_raw_props *raw_out,
                              struct pan_kmod_dev_props *props_out)
{
   if (!buf || len < 4) {
      errno = EINVAL;
      return -1;
   }

   struct void_kbase_raw_props raw;
   memset(&raw, 0, sizeof(raw));
   /* Default to COHERENCY_NONE (31) if property 60 is absent from the TLV stream,
    * so we never skip KBASE_IOCTL_MEM_SYNC on non-coherent hardware. */
   raw.coherency_mode = 31U;

   size_t pos = 0;
   bool parsed_any = false;
   while (pos < len) {
      if (len - pos < 4) {
         /* Tolerate trailing 1-3 byte zero alignment padding if valid
          * properties were already decoded; reject truncated garbage. */
         bool all_zero = true;
         for (size_t z = pos; z < len; z++) {
            if (buf[z] != 0) {
               all_zero = false;
               break;
            }
         }
         if (parsed_any && all_zero)
            break;
         errno = EPROTO;
         return -1;
      }

      uint32_t key = read_le32(buf + pos);
      if (key == 0) {
         /* Property ID 0 is never emitted by kbase (IDs start at 1). Stop
          * cleanly if the remainder is zero padding; otherwise fail. */
         bool all_zero = true;
         for (size_t z = pos; z < len; z++) {
            if (buf[z] != 0) {
               all_zero = false;
               break;
            }
         }
         if (parsed_any && all_zero)
            break;
         errno = EPROTO;
         return -1;
      }
      pos += 4;

      uint32_t prop_id = key >> 2;
      uint32_t size_code = key & 0x3U;
      uint32_t val_size = 1U << size_code; /* 1, 2, 4, or 8 bytes */

      if (len - pos < val_size) {
         errno = EPROTO;
         return -1;
      }

      uint64_t val = read_le_val(buf + pos, val_size);
      pos += val_size;
      parsed_any = true;

      switch (prop_id) {
      case KBASE_GPUPROP_PRODUCT_ID:
         raw.product_id = (uint32_t)val;
         break;
      case KBASE_GPUPROP_VERSION_STATUS:
         raw.status_rev = (uint32_t)val;
         break;
      case KBASE_GPUPROP_MINOR_REVISION:
         raw.minor_rev = (uint32_t)val;
         break;
      case KBASE_GPUPROP_MAJOR_REVISION:
         raw.major_rev = (uint32_t)val;
         break;
      case KBASE_GPUPROP_GPU_AVAILABLE_MEMORY_SIZE:
         raw.available_memory_bytes = val;
         break;
      case KBASE_GPUPROP_TILER_BIN_SIZE_BYTES:
         raw.tiler_bin_size_bytes = (uint32_t)val;
         break;
      case KBASE_GPUPROP_TILER_MAX_ACTIVE_LEVELS:
         raw.tiler_max_active_levels = (uint32_t)val;
         break;
      case KBASE_GPUPROP_MAX_THREADS:
         if (!raw.thread_max_threads)
            raw.thread_max_threads = (uint32_t)val;
         break;
      case KBASE_GPUPROP_MAX_WORKGROUP_SIZE:
         if (!raw.thread_max_workgroup_size)
            raw.thread_max_workgroup_size = (uint32_t)val;
         break;
      case KBASE_GPUPROP_MAX_BARRIER_SIZE:
         if (!raw.thread_max_barrier_size)
            raw.thread_max_barrier_size = (uint32_t)val;
         break;
      case KBASE_GPUPROP_MAX_REGISTERS:
         raw.max_registers = (uint32_t)val;
         break;
      case KBASE_GPUPROP_MAX_TASK_QUEUE:
         raw.max_task_queue = (uint32_t)val;
         break;
      case KBASE_GPUPROP_RAW_SHADER_PRESENT:
         raw.shader_present = val;
         break;
      case KBASE_GPUPROP_RAW_TILER_PRESENT:
         raw.tiler_present = val;
         break;
      case KBASE_GPUPROP_RAW_L2_PRESENT:
         raw.l2_present = val;
         break;
      case KBASE_GPUPROP_RAW_L2_FEATURES:
         raw.l2_features = (uint32_t)val;
         break;
      case KBASE_GPUPROP_RAW_CORE_FEATURES:
         raw.core_features = (uint32_t)val;
         break;
      case KBASE_GPUPROP_RAW_MEM_FEATURES:
         raw.mem_features = (uint32_t)val;
         break;
      case KBASE_GPUPROP_RAW_MMU_FEATURES:
         raw.mmu_features = (uint32_t)val;
         break;
      case KBASE_GPUPROP_RAW_AS_PRESENT:
         raw.as_present = (uint32_t)val;
         break;
      case KBASE_GPUPROP_RAW_JS_PRESENT:
         raw.js_present = (uint32_t)val;
         break;
      case KBASE_GPUPROP_RAW_TILER_FEATURES:
         raw.tiler_features = (uint32_t)val;
         raw.has_raw_tiler_features = true;
         break;
      case KBASE_GPUPROP_RAW_TEXTURE_FEATURES_0:
         raw.texture_features[0] = (uint32_t)val;
         break;
      case KBASE_GPUPROP_RAW_TEXTURE_FEATURES_1:
         raw.texture_features[1] = (uint32_t)val;
         break;
      case KBASE_GPUPROP_RAW_TEXTURE_FEATURES_2:
         raw.texture_features[2] = (uint32_t)val;
         break;
      case KBASE_GPUPROP_RAW_TEXTURE_FEATURES_3:
         raw.texture_features[3] = (uint32_t)val;
         break;
      case KBASE_GPUPROP_TEXTURE_FEATURES_0:
         if (!raw.texture_features[0])
            raw.texture_features[0] = (uint32_t)val;
         break;
      case KBASE_GPUPROP_TEXTURE_FEATURES_1:
         if (!raw.texture_features[1])
            raw.texture_features[1] = (uint32_t)val;
         break;
      case KBASE_GPUPROP_TEXTURE_FEATURES_2:
         if (!raw.texture_features[2])
            raw.texture_features[2] = (uint32_t)val;
         break;
      case KBASE_GPUPROP_TEXTURE_FEATURES_3:
         if (!raw.texture_features[3])
            raw.texture_features[3] = (uint32_t)val;
         break;
      case KBASE_GPUPROP_RAW_GPU_ID:
         raw.gpu_id = val;
         raw.has_raw_gpu_id = true;
         break;
      case KBASE_GPUPROP_RAW_THREAD_MAX_THREADS:
         raw.thread_max_threads = (uint32_t)val;
         break;
      case KBASE_GPUPROP_RAW_THREAD_MAX_WORKGROUP_SIZE:
         raw.thread_max_workgroup_size = (uint32_t)val;
         break;
      case KBASE_GPUPROP_RAW_THREAD_MAX_BARRIER_SIZE:
         raw.thread_max_barrier_size = (uint32_t)val;
         break;
      case KBASE_GPUPROP_RAW_THREAD_FEATURES:
         raw.thread_features = (uint32_t)val;
         raw.has_raw_thread_features = true;
         break;
      case KBASE_GPUPROP_RAW_COHERENCY_MODE:
         raw.coherency_mode = (uint32_t)val;
         break;
      case KBASE_GPUPROP_RAW_THREAD_TLS_ALLOC:
         /* Real MT6789 r54p1 emits TLS_ALLOC=1024 before RAW_THREAD_TLS_ALLOC=0;
          * do not clobber a non-zero TLS_ALLOC with a RAZ raw register. */
         if (val != 0)
            raw.thread_tls_alloc = (uint32_t)val;
         break;
      case KBASE_GPUPROP_TLS_ALLOC:
         if (!raw.thread_tls_alloc && val != 0)
            raw.thread_tls_alloc = (uint32_t)val;
         break;
      case KBASE_GPUPROP_RAW_GPU_FEATURES:
         raw.gpu_features = val;
         break;
      default:
         /* Ignore unconsumed properties cleanly. */
         break;
      }
   }

   /* Reconstruct full 32-bit GPU_ID if kernel omitted RAW_GPU_ID or sent 0. */
   if (raw.gpu_id == 0 && raw.product_id != 0) {
      raw.gpu_id = ((uint64_t)raw.product_id << 16) |
                   ((uint64_t)(raw.major_rev & 0xFU) << 12) |
                   ((uint64_t)(raw.minor_rev & 0xFFU) << 4) |
                   ((uint64_t)(raw.status_rev & 0xFU));
   }

   if (raw.gpu_id == 0) {
      errno = ENODEV;
      return -1;
   }

   if (raw_out)
      *raw_out = raw;

   if (props_out) {
      struct pan_kmod_dev_props p;
      memset(&p, 0, sizeof(p));

      /* Mesa pan_kmod_dev_props expects full 32-bit GPU_ID (arch/prod/rev).
       * All JM GPUs (arch <= 9: Bifrost v6/v7 and Valhall v9) use gpu_variant
       * == 0 in pan_model_list (matching panfrost_kmod.c); only CSF arch >= 10
       * encodes CORE_FEATURES in gpu_variant. */
      p.gpu_id = raw.gpu_id;
      p.gpu_variant = 0;
      p.gpu_features = raw.gpu_features;
      p.shader_present = raw.shader_present ? raw.shader_present : 0x1ULL;
      p.l2_features = raw.l2_features;
      p.mem_features = raw.mem_features;
      p.mmu_features = raw.mmu_features ? raw.mmu_features : 0x00002830U; /* 48-bit VA, 40-bit PA default */

      if (raw.has_raw_tiler_features && raw.tiler_features != 0) {
         p.tiler_features = raw.tiler_features;
      } else {
         uint32_t bin_log2 = raw.tiler_bin_size_bytes
                                ? log2_u32_floor(raw.tiler_bin_size_bytes)
                                : 9U;
         uint32_t levels = raw.tiler_max_active_levels
                              ? raw.tiler_max_active_levels
                              : 8U;
         p.tiler_features = (bin_log2 & 0x1FU) | ((levels & 0xFU) << 8);
      }

      for (int i = 0; i < 4; i++)
         p.texture_features[i] = raw.texture_features[i];

      uint32_t arch = arch_from_gpu_id(p.gpu_id);

      p.max_threads_per_core = raw.thread_max_threads;
      if (!p.max_threads_per_core) {
         if (arch == 6)
            p.max_threads_per_core = 384;
         else if (arch == 7)
            p.max_threads_per_core = 768;
         else
            p.max_threads_per_core = 512; /* Valhall v9 (Mali-G57) */
      }

      p.max_threads_per_wg = raw.thread_max_workgroup_size
                                ? raw.thread_max_workgroup_size
                                : p.max_threads_per_core;

      /* Match upstream Mesa panfrost_kmod.c (MAX2(thread_features >> 24, 1)):
       * on JM GPUs bits [23:16] are MAX_TASK_QUEUE (queue depth, not concurrent
       * tasks per core), bits [29:24] are MAX_THREAD_GROUP_SPLIT (0 on G57),
       * and bits [31:30] are IMPL_TECH (0 on silicon). Exclude IMPL_TECH bits. */
      if (raw.has_raw_thread_features && raw.thread_features != 0) {
         p.max_tasks_per_core = (uint8_t)((raw.thread_features >> 24) & 0x3FU);
         if (!p.max_tasks_per_core)
            p.max_tasks_per_core = 1;
         p.num_registers_per_core = raw.thread_features & 0xFFFFU;
      } else {
         p.max_tasks_per_core = 1;
         p.num_registers_per_core = raw.max_registers;
      }

      if (!p.num_registers_per_core) {
         if (arch == 6)
            p.num_registers_per_core = p.max_threads_per_core * 64U;
         else
            p.num_registers_per_core = p.max_threads_per_core * 32U;
      }

      p.max_tls_instance_per_core = raw.thread_tls_alloc
                                       ? raw.thread_tls_alloc
                                       : p.max_threads_per_core;

      /* AFBC is supported on Valhall/Bifrost when afbc_features == 0. */
      p.afbc_features = 0;

      /* Coherency mode: 0 = ACE-Lite (IO coherent), 1 = ACE, 31 = none. */
      p.is_io_coherent = (raw.coherency_mode == 0 || raw.coherency_mode == 1);

      /* Standard 4K pages (matches Samsung A175F Android 16 4K page config). */
      p.pgsize_bitmap = VOID_KBASE_PAGE_SIZE;

      /* Timestamps exposed via KBASE_IOCTL_GET_CPU_GPU_TIMEINFO / monotonic. */
      p.gpu_can_query_timestamp = false;
      p.timestamp_device_coherent = false;
      p.timestamp_frequency = 1000000000ULL;
      p.timestamp_cycles_to_ns_factor = 1.0;

      p.supported_vm_op_flags = 0;
#ifndef VOID_KBASE_STANDALONE_TEST
      p.allowed_group_priorities_mask = PAN_KMOD_GROUP_ALLOW_PRIORITY_MEDIUM;
      p.supported_bo_flags = PAN_KMOD_BO_FLAG_EXECUTABLE |
                             PAN_KMOD_BO_FLAG_ALLOC_ON_FAULT |
                             PAN_KMOD_BO_FLAG_NO_MMAP |
                             PAN_KMOD_BO_FLAG_GPU_UNCACHED |
                             PAN_KMOD_BO_FLAG_WB_MMAP;
#endif
      *props_out = p;
   }

   return 0;
}

int
void_kbase_query_gpuprops(const struct void_kbase_io_ops *io, int fd,
                          struct void_kbase_raw_props *raw_out,
                          struct pan_kmod_dev_props *props_out)
{
   if (!io || fd < 0) {
      errno = EINVAL;
      return -1;
   }

   struct kbase_ioctl_get_gpuprops req = {0};
   int needed = io->ioctl_fn(fd, KBASE_IOCTL_GET_GPUPROPS, &req);
   if (needed <= 0 || needed > (1 << 20)) {
      if (needed == 0)
         errno = ENODATA;
      return -1;
   }

   uint8_t *buf = (uint8_t *)calloc(1, (size_t)needed);
   if (!buf) {
      errno = ENOMEM;
      return -1;
   }

   req.buffer = (uintptr_t)buf;
   req.size = (uint32_t)needed;
   req.flags = 0;

   int got = io->ioctl_fn(fd, KBASE_IOCTL_GET_GPUPROPS, &req);
   if (got < 0) {
      int saved = errno;
      free(buf);
      errno = saved;
      return -1;
   }

   size_t actual_len = (got > 0 && got <= needed) ? (size_t)got : (size_t)needed;
   int rc = void_kbase_parse_gpuprops_tlv(buf, actual_len, raw_out, props_out);
   int saved = errno;
   free(buf);
   errno = saved;
   return rc;
}

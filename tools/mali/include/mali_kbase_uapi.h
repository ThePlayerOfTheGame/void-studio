/*
 * Void Studio Independent Mali kbase UAPI Definitions
 *
 * Clean-room user-space header defining the public ARM Mali kbase Job Manager
 * (JM) ioctl interface (/dev/mali0) and Android DMA-BUF heap / ION allocation
 * ioctls, written solely from the public Linux kernel UAPI ABI specification.
 *
 * SPDX-License-Identifier: MIT
 */

#ifndef VOID_MALI_KBASE_UAPI_H
#define VOID_MALI_KBASE_UAPI_H

#include <linux/ioctl.h>
#include <linux/types.h>
#include <stddef.h>
#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

/* ============================================================================
 * Public ARM mali_kbase ioctl magic and version handshake
 * ============================================================================ */

#define VOID_KBASE_IOCTL_TYPE 0x80

struct kbase_ioctl_version_check {
   __u16 major;
   __u16 minor;
};

#define KBASE_IOCTL_VERSION_CHECK \
   _IOWR(VOID_KBASE_IOCTL_TYPE, 0, struct kbase_ioctl_version_check)

#define KBASE_IOCTL_VERSION_CHECK_RESERVED \
   _IOWR(VOID_KBASE_IOCTL_TYPE, 52, struct kbase_ioctl_version_check)

/* ============================================================================
 * Context creation flags
 * ============================================================================ */

typedef __u32 base_context_create_flags;

#define BASE_CONTEXT_CREATE_FLAG_NONE                  ((base_context_create_flags)0)
#define BASE_CONTEXT_CCTX_EMBEDDED                     ((base_context_create_flags)1U << 0)
#define BASE_CONTEXT_SYSTEM_MONITOR_SUBMIT_DISABLED    ((base_context_create_flags)1U << 1)
#define BASEP_CONTEXT_MMU_GROUP_ID_SHIFT               3U
#define BASEP_CONTEXT_MMU_GROUP_ID_MASK                ((base_context_create_flags)0xFU << BASEP_CONTEXT_MMU_GROUP_ID_SHIFT)

struct kbase_ioctl_set_flags {
   __u32 create_flags;
};

#define KBASE_IOCTL_SET_FLAGS \
   _IOW(VOID_KBASE_IOCTL_TYPE, 1, struct kbase_ioctl_set_flags)

/* ============================================================================
 * GPU properties TLV query (KBASE_IOCTL_GET_GPUPROPS)
 * ============================================================================ */

struct kbase_ioctl_get_gpuprops {
   __u64 buffer;
   __u32 size;
   __u32 flags;
};

#define KBASE_IOCTL_GET_GPUPROPS \
   _IOW(VOID_KBASE_IOCTL_TYPE, 3, struct kbase_ioctl_get_gpuprops)

/* TLV key encoding: key = (prop_id << 2) | size_code */
#define KBASE_GPUPROP_VALUE_SIZE_U8  0U
#define KBASE_GPUPROP_VALUE_SIZE_U16 1U
#define KBASE_GPUPROP_VALUE_SIZE_U32 2U
#define KBASE_GPUPROP_VALUE_SIZE_U64 3U

#define KBASE_GPUPROP_PRODUCT_ID                   1
#define KBASE_GPUPROP_VERSION_STATUS               2
#define KBASE_GPUPROP_MINOR_REVISION               3
#define KBASE_GPUPROP_MAJOR_REVISION               4
#define KBASE_GPUPROP_GPU_FREQ_KHZ_MAX             6
#define KBASE_GPUPROP_LOG2_PROGRAM_COUNTER_SIZE    8
#define KBASE_GPUPROP_TEXTURE_FEATURES_0           9
#define KBASE_GPUPROP_TEXTURE_FEATURES_1           10
#define KBASE_GPUPROP_TEXTURE_FEATURES_2           11
#define KBASE_GPUPROP_GPU_AVAILABLE_MEMORY_SIZE    12
#define KBASE_GPUPROP_L2_LOG2_LINE_SIZE            13
#define KBASE_GPUPROP_L2_LOG2_CACHE_SIZE           14
#define KBASE_GPUPROP_L2_NUM_L2_SLICES             15
#define KBASE_GPUPROP_TILER_BIN_SIZE_BYTES         16
#define KBASE_GPUPROP_TILER_MAX_ACTIVE_LEVELS      17
#define KBASE_GPUPROP_MAX_THREADS                  18
#define KBASE_GPUPROP_MAX_WORKGROUP_SIZE           19
#define KBASE_GPUPROP_MAX_BARRIER_SIZE             20
#define KBASE_GPUPROP_MAX_REGISTERS                21
#define KBASE_GPUPROP_MAX_TASK_QUEUE               22
#define KBASE_GPUPROP_MAX_THREAD_GROUP_SPLIT       23
#define KBASE_GPUPROP_IMPL_TECH                    24
#define KBASE_GPUPROP_RAW_SHADER_PRESENT           25
#define KBASE_GPUPROP_RAW_TILER_PRESENT            26
#define KBASE_GPUPROP_RAW_L2_PRESENT               27
#define KBASE_GPUPROP_RAW_STACK_PRESENT            28
#define KBASE_GPUPROP_RAW_L2_FEATURES              29
#define KBASE_GPUPROP_RAW_CORE_FEATURES            30
#define KBASE_GPUPROP_RAW_MEM_FEATURES             31
#define KBASE_GPUPROP_RAW_MMU_FEATURES             32
#define KBASE_GPUPROP_RAW_AS_PRESENT               33
#define KBASE_GPUPROP_RAW_JS_PRESENT               34
#define KBASE_GPUPROP_RAW_TILER_FEATURES           51
#define KBASE_GPUPROP_RAW_TEXTURE_FEATURES_0       52
#define KBASE_GPUPROP_RAW_TEXTURE_FEATURES_1       53
#define KBASE_GPUPROP_RAW_TEXTURE_FEATURES_2       54
#define KBASE_GPUPROP_RAW_GPU_ID                   55
#define KBASE_GPUPROP_RAW_THREAD_MAX_THREADS       56
#define KBASE_GPUPROP_RAW_THREAD_MAX_WORKGROUP_SIZE 57
#define KBASE_GPUPROP_RAW_THREAD_MAX_BARRIER_SIZE  58
#define KBASE_GPUPROP_RAW_THREAD_FEATURES          59
#define KBASE_GPUPROP_RAW_COHERENCY_MODE           60
#define KBASE_GPUPROP_COHERENCY_NUM_GROUPS         61
#define KBASE_GPUPROP_COHERENCY_NUM_CORE_GROUPS    62
#define KBASE_GPUPROP_COHERENCY_COHERENCY          63
#define KBASE_GPUPROP_COHERENCY_GROUP_0            64
#define KBASE_GPUPROP_TEXTURE_FEATURES_3           80
#define KBASE_GPUPROP_RAW_TEXTURE_FEATURES_3       81
#define KBASE_GPUPROP_NUM_EXEC_ENGINES             82
#define KBASE_GPUPROP_RAW_THREAD_TLS_ALLOC         83
#define KBASE_GPUPROP_TLS_ALLOC                    84
#define KBASE_GPUPROP_RAW_GPU_FEATURES             85

/* ============================================================================
 * Memory management flags, special mmap offsets, and ioctls
 * ============================================================================ */

typedef __u64 base_mem_alloc_flags;

#define BASE_MEM_PROT_CPU_RD              ((base_mem_alloc_flags)1ULL << 0)
#define BASE_MEM_PROT_CPU_WR              ((base_mem_alloc_flags)1ULL << 1)
#define BASE_MEM_PROT_GPU_RD              ((base_mem_alloc_flags)1ULL << 2)
#define BASE_MEM_PROT_GPU_WR              ((base_mem_alloc_flags)1ULL << 3)
#define BASE_MEM_PROT_GPU_EX              ((base_mem_alloc_flags)1ULL << 4)
#define BASE_MEM_GPU_VA_SAME_4GB_PAGE     ((base_mem_alloc_flags)1ULL << 6)
#define BASE_MEM_GROW_ON_GPF              ((base_mem_alloc_flags)1ULL << 9)
#define BASE_MEM_COHERENT_SYSTEM          ((base_mem_alloc_flags)1ULL << 10)
#define BASE_MEM_COHERENT_LOCAL           ((base_mem_alloc_flags)1ULL << 11)
#define BASE_MEM_CACHED_CPU               ((base_mem_alloc_flags)1ULL << 12)
#define BASE_MEM_SAME_VA                  ((base_mem_alloc_flags)1ULL << 13)
#define BASE_MEM_NEED_MMAP                ((base_mem_alloc_flags)1ULL << 14)
#define BASE_MEM_COHERENT_SYSTEM_REQUIRED ((base_mem_alloc_flags)1ULL << 15)
#define BASE_MEM_PROTECTED                ((base_mem_alloc_flags)1ULL << 16)
#define BASE_MEM_DONT_NEED                ((base_mem_alloc_flags)1ULL << 17)
#define BASE_MEM_IMPORT_SHARED            ((base_mem_alloc_flags)1ULL << 18)
#define BASE_MEM_TILER_ALIGN_TOP          ((base_mem_alloc_flags)1ULL << 20)
#define BASE_MEM_UNCACHED_GPU             ((base_mem_alloc_flags)1ULL << 21)
#define BASE_MEM_IMPORT_SYNC_ON_MAP_UNMAP ((base_mem_alloc_flags)1ULL << 26)
#define BASE_MEM_KERNEL_SYNC              ((base_mem_alloc_flags)1ULL << 28)

/* Special page-shifted handles for mmap() on /dev/mali0 (4K page shift = 12) */
#define VOID_KBASE_PAGE_SHIFT 12U
#define VOID_KBASE_PAGE_SIZE  (1ULL << VOID_KBASE_PAGE_SHIFT)
#define BASE_MEM_MAP_TRACKING_HANDLE (3ULL << VOID_KBASE_PAGE_SHIFT)

union kbase_ioctl_mem_alloc {
   struct {
      __u64 va_pages;
      __u64 commit_pages;
      __u64 extent;
      __u64 flags;
   } in;
   struct {
      __u64 flags;
      __u64 gpu_va;
   } out;
};

#define KBASE_IOCTL_MEM_ALLOC \
   _IOWR(VOID_KBASE_IOCTL_TYPE, 5, union kbase_ioctl_mem_alloc)

union kbase_ioctl_mem_query {
   struct {
      __u64 gpu_addr;
      __u64 query;
   } in;
   struct {
      __u64 value;
   } out;
};

#define KBASE_MEM_QUERY_COMMIT_SIZE 1ULL
#define KBASE_MEM_QUERY_VA_SIZE     2ULL
#define KBASE_MEM_QUERY_FLAGS       3ULL

#define KBASE_IOCTL_MEM_QUERY \
   _IOWR(VOID_KBASE_IOCTL_TYPE, 6, union kbase_ioctl_mem_query)

struct kbase_ioctl_mem_free {
   __u64 gpu_addr;
};

#define KBASE_IOCTL_MEM_FREE \
   _IOW(VOID_KBASE_IOCTL_TYPE, 7, struct kbase_ioctl_mem_free)

#define BASE_SYNCSET_OP_MSYNC (1U << 0)
#define BASE_SYNCSET_OP_CSYNC (1U << 1)

struct kbase_ioctl_mem_sync {
   __u64 handle;
   __u64 user_addr;
   __u64 size;
   __u8 type;
   __u8 padding[7];
};

#define KBASE_IOCTL_MEM_SYNC \
   _IOW(VOID_KBASE_IOCTL_TYPE, 15, struct kbase_ioctl_mem_sync)

struct kbase_ioctl_get_context_id {
   __u32 id;
};

#define KBASE_IOCTL_GET_CONTEXT_ID \
   _IOR(VOID_KBASE_IOCTL_TYPE, 17, struct kbase_ioctl_get_context_id)

struct kbase_ioctl_mem_commit {
   __u64 gpu_addr;
   __u64 pages;
};

#define KBASE_IOCTL_MEM_COMMIT \
   _IOW(VOID_KBASE_IOCTL_TYPE, 20, struct kbase_ioctl_mem_commit)

enum base_mem_import_type {
   BASE_MEM_IMPORT_TYPE_INVALID = 0,
   BASE_MEM_IMPORT_TYPE_UMM = 2,
   BASE_MEM_IMPORT_TYPE_USER_BUFFER = 3,
};

struct base_mem_import_user_buffer {
   __u64 ptr;
   __u64 length;
};

union kbase_ioctl_mem_import {
   struct {
      __u64 flags;
      __u64 phandle;
      __u32 type;
      __u32 padding;
   } in;
   struct {
      __u64 flags;
      __u64 gpu_va;
      __u64 va_pages;
   } out;
};

#define KBASE_IOCTL_MEM_IMPORT \
   _IOWR(VOID_KBASE_IOCTL_TYPE, 22, union kbase_ioctl_mem_import)

struct kbase_ioctl_mem_flags_change {
   __u64 gpu_va;
   __u64 flags;
   __u64 mask;
};

#define KBASE_IOCTL_MEM_FLAGS_CHANGE \
   _IOW(VOID_KBASE_IOCTL_TYPE, 23, struct kbase_ioctl_mem_flags_change)

struct kbase_ioctl_sticky_resource_map {
   __u64 count;
   __u64 address;
};

#define KBASE_IOCTL_STICKY_RESOURCE_MAP \
   _IOW(VOID_KBASE_IOCTL_TYPE, 29, struct kbase_ioctl_sticky_resource_map)

struct kbase_ioctl_sticky_resource_unmap {
   __u64 count;
   __u64 address;
};

#define KBASE_IOCTL_STICKY_RESOURCE_UNMAP \
   _IOW(VOID_KBASE_IOCTL_TYPE, 30, struct kbase_ioctl_sticky_resource_unmap)

struct kbase_ioctl_mem_exec_init {
   __u64 va_pages;
};

#define KBASE_IOCTL_MEM_EXEC_INIT \
   _IOW(VOID_KBASE_IOCTL_TYPE, 38, struct kbase_ioctl_mem_exec_init)

union kbase_ioctl_get_cpu_gpu_timeinfo {
   struct {
      __u32 request_flags;
      __u32 paddings[7];
   } in;
   struct {
      __u64 sec;
      __u32 nsec;
      __u32 padding;
      __u64 timestamp;
      __u64 cycle_counter;
   } out;
};

#define BASE_TIMEINFO_MONOTONIC_FLAG     (1U << 0)
#define BASE_TIMEINFO_TIMESTAMP_FLAG     (1U << 1)
#define BASE_TIMEINFO_CYCLE_COUNTER_FLAG (1U << 2)

#define KBASE_IOCTL_GET_CPU_GPU_TIMEINFO \
   _IOWR(VOID_KBASE_IOCTL_TYPE, 50, union kbase_ioctl_get_cpu_gpu_timeinfo)

/* ============================================================================
 * Job Manager (JM) submission and completion event ABI
 * ============================================================================ */

typedef __u8 base_atom_id;
typedef __u8 base_jd_prio;
typedef __u8 base_jd_dep_type;
typedef __u32 base_jd_core_req;

#define BASE_JD_DEP_TYPE_INVALID 0U
#define BASE_JD_DEP_TYPE_DATA    (1U << 0)
#define BASE_JD_DEP_TYPE_ORDER   (1U << 1)

#define BASE_JD_REQ_DEP                   ((base_jd_core_req)0U)
#define BASE_JD_REQ_FS                    ((base_jd_core_req)1U << 0)
#define BASE_JD_REQ_CS                    ((base_jd_core_req)1U << 1)
#define BASE_JD_REQ_T                     ((base_jd_core_req)1U << 2)
#define BASE_JD_REQ_CF                    ((base_jd_core_req)1U << 3)
#define BASE_JD_REQ_V                     ((base_jd_core_req)1U << 4)
#define BASE_JD_REQ_COHERENT_GROUP        ((base_jd_core_req)1U << 6)
#define BASE_JD_REQ_EXTERNAL_RESOURCES    ((base_jd_core_req)1U << 8)
#define BASE_JD_REQ_SOFT_JOB              ((base_jd_core_req)1U << 9)
#define BASE_JD_REQ_ONLY_COMPUTE          ((base_jd_core_req)1U << 10)
#define BASE_JD_REQ_EVENT_ONLY_ON_FAILURE ((base_jd_core_req)1U << 12)
#define BASE_JD_REQ_FS_AFBC               ((base_jd_core_req)1U << 13)
#define BASE_JD_REQ_SKIP_CACHE_START      ((base_jd_core_req)1U << 15)
#define BASE_JD_REQ_SKIP_CACHE_END        ((base_jd_core_req)1U << 16)
#define BASE_JD_REQ_JOB_SLOT              ((base_jd_core_req)1U << 17)

#define BASE_JD_PRIO_MEDIUM 0U

struct base_jd_udata {
   __u64 blob[2];
};

struct base_dependency {
   base_atom_id atom_id;
   base_jd_dep_type dependency_type;
};

struct base_external_resource {
   __u64 ext_resource;
};

#define BASE_EXT_RES_ACCESS_SHARED    0ULL
#define BASE_EXT_RES_ACCESS_EXCLUSIVE 1ULL

struct base_jd_atom_v2 {
   __u64 jc;
   struct base_jd_udata udata;
   __u64 extres_list;
   __u16 nr_extres;
   __u8 jit_id[2];
   struct base_dependency pre_dep[2];
   base_atom_id atom_number;
   base_jd_prio prio;
   __u8 device_nr;
   __u8 jobslot;
   base_jd_core_req core_req;
   __u8 renderpass_id;
   __u8 padding[7];
};

struct kbase_ioctl_job_submit {
   __u64 addr;
   __u32 nr_atoms;
   __u32 stride;
};

#define KBASE_IOCTL_JOB_SUBMIT \
   _IOW(VOID_KBASE_IOCTL_TYPE, 2, struct kbase_ioctl_job_submit)

#define KBASE_IOCTL_POST_TERM \
   _IO(VOID_KBASE_IOCTL_TYPE, 4)

enum base_jd_event_code {
   BASE_JD_EVENT_NOT_STARTED              = 0x00,
   BASE_JD_EVENT_DONE                     = 0x01,
   BASE_JD_EVENT_STOPPED                  = 0x03,
   BASE_JD_EVENT_TERMINATED               = 0x04,
   BASE_JD_EVENT_ACTIVE                   = 0x08,
   BASE_JD_EVENT_JOB_CONFIG_FAULT         = 0x40,
   BASE_JD_EVENT_JOB_POWER_FAULT          = 0x41,
   BASE_JD_EVENT_JOB_READ_FAULT           = 0x42,
   BASE_JD_EVENT_JOB_WRITE_FAULT          = 0x43,
   BASE_JD_EVENT_JOB_AFFINITY_FAULT       = 0x44,
   BASE_JD_EVENT_JOB_BUS_FAULT            = 0x48,
   BASE_JD_EVENT_INSTR_INVALID_PC         = 0x50,
   BASE_JD_EVENT_INSTR_INVALID_ENC        = 0x51,
   BASE_JD_EVENT_INSTR_TYPE_MISMATCH      = 0x52,
   BASE_JD_EVENT_INSTR_OPERAND_FAULT      = 0x53,
   BASE_JD_EVENT_INSTR_TLS_FAULT          = 0x54,
   BASE_JD_EVENT_INSTR_BARRIER_FAULT      = 0x55,
   BASE_JD_EVENT_INSTR_ALIGN_FAULT        = 0x56,
   BASE_JD_EVENT_DATA_INVALID_FAULT       = 0x58,
   BASE_JD_EVENT_TILE_RANGE_FAULT         = 0x59,
   BASE_JD_EVENT_STATE_FAULT              = 0x5A,
   BASE_JD_EVENT_OUT_OF_MEMORY            = 0x60,
   BASE_JD_EVENT_UNKNOWN                  = 0x7F,
   BASE_JD_EVENT_DELAYED_BUS_FAULT        = 0x80,
   BASE_JD_EVENT_SHAREABILITY_FAULT       = 0x88,
   BASE_JD_EVENT_TRANSLATION_FAULT_LEVEL1 = 0xC1,
   BASE_JD_EVENT_TRANSLATION_FAULT_LEVEL2 = 0xC2,
   BASE_JD_EVENT_TRANSLATION_FAULT_LEVEL3 = 0xC3,
   BASE_JD_EVENT_TRANSLATION_FAULT_LEVEL4 = 0xC4,
   BASE_JD_EVENT_PERMISSION_FAULT         = 0xC8,
   BASE_JD_EVENT_DRV_TERMINATED           = 0x4004,
};

struct base_jd_event_v2 {
   __u32 event_code;
   base_atom_id atom_number;
   __u8 padding[3];
   struct base_jd_udata udata;
};

/* ============================================================================
 * Android DMA-BUF heap & legacy ION UAPI (for X11 DRI3 swapchain export)
 * ============================================================================ */

struct void_dma_heap_allocation_data {
   __u64 len;
   __u32 fd;
   __u32 fd_flags;
   __u64 heap_flags;
};

#define VOID_DMA_HEAP_IOCTL_ALLOC \
   _IOWR('H', 0x0, struct void_dma_heap_allocation_data)

struct void_ion_allocation_data {
   __u64 len;
   __u32 heap_id_mask;
   __u32 flags;
   __u32 fd;
   __u32 unused;
};

#define VOID_ION_IOC_ALLOC \
   _IOWR('I', 0, struct void_ion_allocation_data)

/* Pre-4.12 / MediaTek vendor 4.14 legacy handle-based ION UAPI */
struct void_ion_legacy_allocation_data {
   __u64 len;
   __u64 align;
   __u32 heap_id_mask;
   __u32 flags;
   __s32 handle;
   __u32 padding;
};

struct void_ion_handle_data {
   __s32 handle;
};

struct void_ion_fd_data {
   __s32 handle;
   __s32 fd;
};

#define VOID_ION_IOC_ALLOC_LEGACY \
   _IOWR('I', 0, struct void_ion_legacy_allocation_data)
#define VOID_ION_IOC_FREE_LEGACY \
   _IOWR('I', 1, struct void_ion_handle_data)
#define VOID_ION_IOC_SHARE_LEGACY \
   _IOWR('I', 4, struct void_ion_fd_data)

#define VOID_ION_FLAG_CACHED 1U

/* ============================================================================
 * Compile-time ABI layout verification
 * ============================================================================ */

#if defined(__STDC_VERSION__) && __STDC_VERSION__ >= 201112L
_Static_assert(sizeof(struct kbase_ioctl_version_check) == 4, "version_check ABI");
_Static_assert(sizeof(struct kbase_ioctl_set_flags) == 4, "set_flags ABI");
_Static_assert(sizeof(struct kbase_ioctl_get_gpuprops) == 16, "get_gpuprops ABI");
_Static_assert(sizeof(union kbase_ioctl_mem_alloc) == 32, "mem_alloc ABI");
_Static_assert(sizeof(union kbase_ioctl_mem_query) == 16, "mem_query ABI");
_Static_assert(sizeof(struct kbase_ioctl_mem_free) == 8, "mem_free ABI");
_Static_assert(sizeof(struct kbase_ioctl_mem_sync) == 32, "mem_sync ABI");
_Static_assert(sizeof(struct kbase_ioctl_mem_commit) == 16, "mem_commit ABI");
_Static_assert(sizeof(union kbase_ioctl_mem_import) == 24, "mem_import ABI");
_Static_assert(sizeof(struct base_mem_import_user_buffer) == 16, "user_buffer ABI");
_Static_assert(sizeof(struct kbase_ioctl_mem_flags_change) == 24, "mem_flags_change ABI");
_Static_assert(sizeof(struct kbase_ioctl_sticky_resource_map) == 16, "sticky_map ABI");
_Static_assert(sizeof(struct kbase_ioctl_mem_exec_init) == 8, "mem_exec_init ABI");
_Static_assert(sizeof(union kbase_ioctl_get_cpu_gpu_timeinfo) == 32, "timeinfo ABI");
_Static_assert(sizeof(struct kbase_ioctl_job_submit) == 16, "job_submit ABI");
_Static_assert(sizeof(struct base_jd_atom_v2) == 56, "base_jd_atom_v2 ABI");
_Static_assert(offsetof(struct base_jd_atom_v2, extres_list) == 24, "extres_list offset");
_Static_assert(offsetof(struct base_jd_atom_v2, nr_extres) == 32, "nr_extres offset");
_Static_assert(offsetof(struct base_jd_atom_v2, pre_dep) == 36, "pre_dep offset");
_Static_assert(offsetof(struct base_jd_atom_v2, atom_number) == 40, "atom_number offset");
_Static_assert(offsetof(struct base_jd_atom_v2, core_req) == 44, "core_req offset");
_Static_assert(sizeof(struct base_jd_event_v2) == 24, "base_jd_event_v2 ABI");
_Static_assert(offsetof(struct base_jd_event_v2, udata) == 8, "event udata offset");
_Static_assert(sizeof(struct void_dma_heap_allocation_data) == 24, "dma_heap ABI");
_Static_assert(sizeof(struct void_ion_allocation_data) == 24, "ion_alloc ABI");
_Static_assert(sizeof(struct void_ion_legacy_allocation_data) == 32, "ion_legacy_alloc ABI");
_Static_assert(sizeof(struct void_ion_handle_data) == 4, "ion_handle ABI");
_Static_assert(sizeof(struct void_ion_fd_data) == 8, "ion_fd ABI");
#endif

#ifdef __cplusplus
}
#endif

#endif /* VOID_MALI_KBASE_UAPI_H */

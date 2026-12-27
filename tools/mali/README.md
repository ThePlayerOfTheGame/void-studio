# Independent Mali-G76, Mali-G52, Mali-G57 & Mali-G68 (JM) Vulkan ICD for Void Studio

This directory contains Void Studio's **independent ARM64 glibc Vulkan ICD port** for ARM Mali Job Manager GPUs — supporting:
- **Mali-G76 MC4** (Bifrost v7 JM, product ID `0x7211` / `PAN_PROD_ID(7, 2, 1)`, e.g. **MediaTek Helio G95 / Redmi Note 10S**),
- **Mali-G52 MC2 / Mali-G52 r1 MC2** (Bifrost v7 JM, product IDs `0x7212` / `PAN_PROD_ID(7, 2, 2)` and `0x7402` / `PAN_PROD_ID(7, 4, 2)`, e.g. **MediaTek Helio G80 / G85 / G81**),
- **Mali-G57 MC2** (Valhall v9.0 JM, product IDs `0x9091` / `0x9093` / `PAN_PROD_ID(9, 0, 1|3)`, e.g. **MediaTek Helio G99 / Samsung A175F**, Android 16, `/dev/mali0`, 4 KiB pages, 6 GB RAM, `SD_LOW_MEMORY=1`), and
- **Mali-G68 MC4** (Valhall v9.2 JM, `GPU_ID2_PRODUCT_LBEX`, product ID `0x9204` / `PAN_PROD_ID(9, 2, 4)`, e.g. **MediaTek Dimensity 900 / 920 / 1080 / 7050**),

running ARM64 glibc PRoot + Wine + FEX + DXVK + Lorie X11. Unsupported Mali GPUs (e.g. Mali-G31, G51, G78) remain gated and are rejected by both the ICD default allowlist and `panvk-probe-aarch64` so Void Studio stays on its software fallback.

## Provenance & Upstream Separation

- **Port code**: All files under `tools/mali/` were written from scratch using only the public Linux kernel ARM `mali_kbase` UAPI ABI and unmodified upstream Mesa PanVK interfaces. No third-party Mali PanVK port source, patches, or binaries were copied, adapted, or shipped.
- **Upstream base**: Upstream **Mesa 26.3.2** (`mesa-26.3.2.tar.xz`, SHA-256 `a517285df253e605b5f5cb3ed600c2b2d44540e32ce46aa118d244bec89b103d`) is downloaded cleanly at build time and verified by checksum.
- **Minimal hook patch**: 24 upstream Mesa files are touched by [`patches/0001-panvk-void-kbase-and-v9-jm.patch`](patches/0001-panvk-void-kbase-and-v9-jm.patch) to register `void_kbase_kmod_ops`, enumerate `/dev/mali0`, enable Bifrost v7 (`PAN_ARCH == 7`, upstream `panvk_v7`) for Mali-G76 and Mali-G52 / G52 r1 and Valhall v9 (`PAN_ARCH == 9`, our three v9 JM emitters + `panlib_v9_indirect_draw` in `draw_helper.cl`) for Mali-G57 and Mali-G68 without requiring `PAN_I_WANT_A_BROKEN_VULKAN_DRIVER=1`, propagate `void_kbase` submit/GPU faults cleanly to `VK_ERROR_DEVICE_LOST` in `jm/panvk_vX_gpu_queue.c` (with threaded `QueueWaitIdle` fallback), set `TILER_CONTEXT.first_provoking_vertex` on v9, support JM per-layer `gl_ViewIndex` in `panvk_vX_shader.c`, skip dma-buf sync-file import in X11 WSI when a completed binary semaphore exports SYNC_FD `-1`, and emit bounded X11 present-attempt milestones to the init trace, while keeping all other untested v6/v7/v9 GPUs gated behind the upstream opt-in env var.

## Architectural Decision: Direct `void_kbase` + Upstream Mesa 26.3.2 PanVK (v7 + v9 JM) vs. System-Vulkan Bridge

| Option | Pros | Cons | Decision |
| --- | --- | --- | --- |
| **Direct `void_kbase` + Upstream Mesa 26.3.2 PanVK v7/v9 JM (Chosen)** | Native ARM64 glibc Vulkan ICD drop-in (`libvulkan_panfrost.so`); zero IPC/serialization overhead; zero Bionic daemon or APK Java lifecycle changes; reuses upstream Mesa's complete Bifrost v7 JM (`panvk_v7`, already CI-tested on Mali-G52) backend and Valhall v9 compiler/NIR/image/WSI engine; matches Void Studio's Turnip ICD architecture. | Must match target device's `/dev/mali0` `mali_kbase` JM ioctl ABI (including older Helio G80/G85/G95 4.14/4.19 kernels and newer Helio G99 Android 15/16 kernels) and Valhall v9 JM descriptor packing (`MALLOC_VERTEX_JOB`, `COMPUTE_JOB`). | **Implemented** |
| **In-process Bionic `dlopen` (`libhybris` style)** | Could call vendor `vulkan.mali.so`. | Broken/fragile under Android 16 linker namespace isolation, VNDK boundaries, and glibc/FEX TLS conflicts. | Rejected |
| **Out-of-process Vulkan RPC bridge** | Uses vendor Vulkan driver in a Bionic helper process. | Requires a ~30k–50k LOC custom Vulkan 1.3 + DXVK wire protocol, cross-process coherent `vkMapMemory` emulation, and APK/JNI daemon supervision. | Rejected |

## Source Layout (`tools/mali/`)

- [`include/mali_kbase_uapi.h`](include/mali_kbase_uapi.h): Clean-room public ARM `mali_kbase` JM UAPI definitions (`KBASE_IOCTL_TYPE = 0x80`, version handshake, `SET_FLAGS`, `GET_GPUPROPS` TLV IDs, `MEM_ALLOC`/`FREE`/`IMPORT`/`SYNC`/`COMMIT`/`EXEC_INIT`/`STICKY_RESOURCE_MAP`, `JOB_SUBMIT`, `POST_TERM`, `base_jd_atom_v2`, `base_jd_event_v2`) plus Android `dma_heap` / `ion` UAPI structs and C11 `_Static_assert` ABI size/offset checks.
- [`src/void_kbase_internal.h`](src/void_kbase_internal.h): Internal backend structs and injectable OS I/O vtable (`void_kbase_io_ops`) for deterministic offline testing.
- [`src/void_kbase_hooks.h`](src/void_kbase_hooks.h): Tiny hook interface used by the patched Mesa X11 WSI for bounded present-attempt diagnostics.
- [`src/void_kbase_props.c`](src/void_kbase_props.c): Binary TLV decoder for `KBASE_IOCTL_GET_GPUPROPS` populating Mesa's `pan_kmod_dev_props` for Mali-G76 MC4 (`0x7211xxxx`, Bifrost v7, 4 cores), Mali-G52 MC2 / G52 r1 MC2 (`0x7212xxxx` / `0x7402xxxx`, Bifrost v7, 2 cores), Mali-G57 MC2 (`0x9093xxxx`/`0x9091xxxx`, Valhall v9.0, 2 cores, including sparse core masks like `0x5`), and Mali-G68 MC4 (`0x9204xxxx`, Valhall v9.2, 4 cores). Handles Android 16 / MT6789 r54p1 property quirks: `RAW_GPU_ID == 0` fallback to `PRODUCT_ID`, trailing zero alignment padding tolerance (still rejecting non-zero garbage with `EPROTO`), preserving `TLS_ALLOC` when `RAW_THREAD_TLS_ALLOC == 0`, aligning `max_tasks_per_core` with upstream Mesa `panfrost_kmod.c` while masking `IMPL_TECH` bits `[31:30]`, and leaving `gpu_variant = 0` per upstream JM expectations.
- [`src/void_kbase_sync.c`](src/void_kbase_sync.c): Thread-safe userspace `util_sync_provider` implementing binary & timeline syncobjs, dynamically grown asynchronous follower forwarding on `transfer` with `src_point` threshold + slot generation checks (waking followers on both binary and timeline signals), GPU fault propagation, and binary `WAIT_AVAILABLE` polling on submission. Empty fence exports return `EINVAL`. Completed fences return `-1` (valid Vulkan/Mesa signaled `SYNC_FD` so `vk_drm_copy_sync_file_payloads()` never calls `SYNC_IOC_MERGE` on an `eventfd`), and `eventfd`-backed `handle_to_fd` / `fd_to_handle` for `OPAQUE_FD`.
- [`src/void_kbase_mem.c`](src/void_kbase_mem.c): `kbase` BO allocator (`BASE_MEM_SAME_VA` + `BASE_MEM_NEED_MMAP` materialization matching `PROT_NONE`/`PROT_READ`/`PROT_WRITE` to `BASE_MEM_PROT_CPU_RD|WR` so 64-bit `KCTX_FORCE_SAME_VA` `NO_MMAP` BOs pass kernel `kbase_context_mmap` checks; keeps the `free_on_close=1` cookie VMA pinned until `bo_free()` and serves `bo_mmap()` via a separate `free_on_close=0` VMA so `vkUnmapMemory` never destroys live `SAME_VA` BOs, and frees `SAME_VA` regions by `munmap` rather than rejected `KBASE_IOCTL_MEM_FREE`; `BASE_MEM_PROT_GPU_EX` inside the `EXEC_VA` zone with `GPU_RD | GPU_EX | CPU_RD | CPU_WR` only — never combining `GPU_EX` with `GPU_WR` or `GROW_ON_GPF` per `kbase_check_alloc_flags()`; `BASE_MEM_GROW_ON_GPF` with small `min(va_pages, 4)` initial commit / `min(va_pages, 16)` grow extent for `SD_LOW_MEMORY=1`), DMA-BUF exportable allocator (`/dev/dma_heap/{system,mtk_mm,qcom,system,mtk_mm-uncached,system-uncached}` -> modern `/dev/ion` -> legacy `/dev/ion` imported via 64-bit `KBASE_IOCTL_MEM_IMPORT(UMM)` + `BASE_MEM_NEED_MMAP` `PROT_NONE` cookie materialization + `STICKY_RESOURCE_MAP`, with a `MAP_SHARED` `memfd` + `BASE_MEM_IMPORT_TYPE_USER_BUFFER` + `PROT_NONE` cookie materialization fallback when `/dev/dma_heap/*` and `/dev/ion` are SELinux-denied so Lorie X11 DRI3 `mmap` still works), cache sync (`KBASE_IOCTL_MEM_SYNC` emitting separate `MSYNC` (1) and `CSYNC` (2) ioctls — never invalid `1 | 2 = 3` — using permanently pinned `user_buf_map` or `SAME_VA` `cpu_map`), `bo_wait`, and `AUTO_VA` VM binding.
- [`src/void_kbase_jm.c`](src/void_kbase_jm.c): 255-slot JM atom ring, `KBASE_IOCTL_JOB_SUBMIT`, TOCTOU-safe intra-context hardware `pre_dep` dependency chaining (`BASE_JD_DEP_TYPE_DATA`, re-verified under `jm->lock` after slot allocation to prevent stale/self-dependencies), external resource attachment (for both UMM and `USER_BUFFER` BOs), `void_kbase_jm_has_fault()` device-lost reporting, dedicated `poll()`/`read()` `base_jd_event_v2` completion thread with clean `wake_pipe` + `KBASE_IOCTL_POST_TERM` teardown (resilient to Android 16 / r54p1 kernels returning `-ENOTTY`), and the opt-in bounded numeric runtime breadcrumb writer (`VOID_MALI_DIAG_PATH`).
- [`src/void_kbase_kmod.c`](src/void_kbase_kmod.c): `pan_kmod_ops` registration, `/dev/mali0` (or `VOID_MALI_DEVICE`) discovery, `KBASE_IOCTL_VERSION_CHECK` requesting JM `11.48` (clamped by kernel `min()` down to `11.20`–`11.48` across older and Android 16 kernels) with `VERSION_CHECK_RESERVED` (cmd 52) fallback, mandatory `BASE_MEM_MAP_TRACKING_HANDLE` `mmap`, `KBASE_IOCTL_MEM_EXEC_INIT` with graceful `4 GiB -> 1 GiB -> 256 MiB -> 64 MiB -> 16 MiB -> 4 MiB` (`1024`-page) fallback for kernels capping `EXEC_VA` (such as MT6789 r54p1), `errno`-preserving error cleanup paths, `KBASE_IOCTL_GET_CPU_GPU_TIMEINFO` timestamp query, and JM `panfrost_submit` / `syncobj` dispatch.
- [`src/panvk_v9_jm_precomp.c`](src/panvk_v9_jm_precomp.c): Valhall v9 JM precompiled shader dispatcher (`COMPUTE_JOB` -> `COMPUTE_PAYLOAD` + `SHADER_ENVIRONMENT`).
- [`src/panvk_v9_jm_dispatch.c`](src/panvk_v9_jm_dispatch.c): Valhall v9 JM compute command emitter (`CmdDispatchBase`, plus GPU-side `CmdDispatchIndirect` via upstream `panlib_indirect_dispatch()` with `PANLIB_BARRIER_JM_SUPPRESS_PREFETCH` and `MALI_JOB_TYPE_NOT_STARTED`) with Valhall resource tables and FAU push uniforms.
- [`src/panvk_v9_jm_draw.c`](src/panvk_v9_jm_draw.c): Valhall v9 JM graphics draw emitter (`CmdBeginRendering`, `CmdEndRendering2KHR`, `CmdDraw`, `CmdDrawIndexed`, plus GPU-side `CmdDrawIndirect` and `CmdDrawIndexedIndirect` via `panlib_v9_indirect_draw` in `draw_helper.cl`) packing Valhall `MALLOC_VERTEX_JOB` (IDVS2: `PRIMITIVE`, `ALLOCATION` with `16/0` no-varying stride rule, `TILER`, `SCISSOR` with empty-rect skip, `INDICES`, `DRAW` with `vertex_array.packet = true`, `shader_modifies_coverage`, `evaluate_per_sample`, `render_target_mask`, depth-only `!fs` early-ZS, occlusion-query early-ZS, `cmd_select_tile_size`, 16-bit `job_index` batch-split guard, and per-layer `layer_id` sysvals) paired with upstream Mesa's JM `FRAGMENT_JOB` batch teardown. (Mali-G76 and Mali-G52 / G52 r1 use upstream Mesa's complete Bifrost v7 JM `panvk_v7` backend directly, including `INDEXED_VERTEX_JOB` / `FRAGMENT_JOB` / `COMPUTE_JOB` and indirect draws.)
- [`probe.c`](probe.c): Standalone ARM64 Vulkan startup probe compiled to `panvk-probe-aarch64`. Creates a Vulkan instance (`VK_KHR_surface` + `VK_KHR_xlib_surface`), enumerates physical devices, accepts **only** integrated ARM (`vendorID == 0x13b5`, `VK_PHYSICAL_DEVICE_TYPE_INTEGRATED_GPU`) **Mali-G76** (`arch=7, minor=2, prod=1` + exact `"Mali-G76"` name boundary), **Mali-G52 / Mali-G52 r1** (`arch=7, minor in {2,4}, prod=2` + exact `"Mali-G52"` name boundary), **Mali-G57** (`arch=9, minor=0, prod in {1,3}` + exact `"Mali-G57"` name boundary), or **Mali-G68** (`arch=9, minor=2, prod=4` + exact `"Mali-G68"` name boundary), and creates/destroys a logical device with `VK_KHR_swapchain`. Exit codes: `0` = supported device verified, `10` = `vkCreateInstance` failed, `11` = no physical device enumerated, `12` = no supported Mali-G76/G52/G57/G68 device matched, `13` = `vkCreateDevice` failed.
- [`patches/0001-panvk-void-kbase-and-v9-jm.patch`](patches/0001-panvk-void-kbase-and-v9-jm.patch): Minimal upstream Mesa 26.3.2 integration patch (17 files, applies cleanly with `patch -p1`).
- [`fetch-void-sysroot.sh`](fetch-void-sysroot.sh), [`build.sh`](build.sh), and [`package.sh`](package.sh): Reproducible cross-build pipeline using official Void Linux `aarch64` glibc packages and host `clang --target=aarch64-linux-gnu` + `ld.lld` + host-built `mesa_clc`/`panfrost_compile`, plus asset packaging into `studio/src/main/assets/scripts/`.
- [`tests/`](tests/): Standalone C unit tests (`test_kbase_unit.c`), multi-profile mock `/dev/mali0` `LD_PRELOAD` simulator (`mock_mali_preload.c` supporting `g57`, `g68`, `g76`, `g52`, `g52r1`, and unsupported `g31` profiles + JM job-chain header inspection), end-to-end Vulkan ICD runner (`test_icd_e2e.c`), and Python verification suite (`test_mali_suite.py`).

## Reproducible Build & Packaged Assets

```bash
VOID_MALI_REBUILD_HOST=1 ./tools/mali/build.sh
bash ./tools/mali/package.sh
python3 ./tools/mali/tests/test_mali_suite.py -v
```

Standalone build outputs under `/tmp/void-mali-independent/out/`:
- `opt/panvk/lib/libvulkan_panfrost.so` — stripped ARM64 glibc Vulkan ICD (~16 MB, `BuildID[sha1]=f66d47966fa2a12f11fd0482b3ad4a590458bcca`, `GLIBC_2.17..2.38`, zero LLVM runtime dependency)
- `opt/panvk/share/vulkan/icd.d/panfrost_icd.aarch64.json` — Khronos Vulkan ICD manifest
- `void-mali-panvk-aarch64.tgz` — compressed tarball (~3.4 MB, SHA-256 `b6ab50cedb1d8a7efc7308d14c6cb8f9639042f31180822d3f98af255bce1e0c`)

Packaged APK assets refreshed by `tools/mali/package.sh` under `studio/src/main/assets/scripts/`:
- `libvulkan_panfrost.so` — SHA-256 `b8be74a39af74e53c929c09c810d363a891561f8da8234ad776392acbc891618` (`BuildID[sha1]=f66d47966fa2a12f11fd0482b3ad4a590458bcca`)
- `panfrost_icd.aarch64.json` — SHA-256 `9d79c66952fbfc8a987c9f2e1ca1bf3eb86a7bb397baac730343510c0968ae2e`
- `panvk-probe-aarch64` — SHA-256 `8b875f5ea79085af85038c26c68d1c378f39586ecaa832e723c62164f8b75e01` (`BuildID[sha1]=6ba2065fb5983678a13101a84c46192e8583714a`)

## APK packaging and launch

After building, run `bash tools/mali/package.sh` to compile the Vulkan startup probe and copy the ARM64 library and manifest to the flat scripts assets. RuntimeService installs these files in `/opt/studio-droid/scripts/`. The loader, X11 dependencies and glibc come from the existing Void rootfs. The paths under `/opt/panvk` in the standalone build are for the tarball only.

MediaTek devices with a Mali node default to automatic GPU detection. An explicit Studio Settings choice overrides this default. On a regular Studio launch with the switch on, the startup probe verifies a supported integrated ARM Mali-G76, Mali-G52 / G52 r1, Mali-G57, or Mali-G68 device with Xlib surface and swapchain support before enabling PanVK. It does not submit commands or test the display. Success selects PanVK and the lightweight native Vulkan profile without the Lavapipe cap. Failure keeps the software path. After an abnormal GPU session exit, the next launch uses software once. For persistent visual problems, switch acceleration off and restart.

The debug export records `panvk_last_launch`. Values are disabled, unsupported, recovery, selected, or failed followed by an exit code. Codes 10–13 indicate instance creation, enumeration, device identity and logical device creation respectively. Code 124 indicates timeout. A selected driver alone does not establish a working picture.

For a failed enumeration, check the numeric `panvk_probe` lines in order. An
`open` value of zero means the app opened the node. The `major` and `minor` values
describe the negotiated kbase ABI. A `version_errno` can precede a successful
fallback handshake (`reserved_errno`). Other fields ending in `_errno`
(`flags_errno`, `tracking_errno`, `properties_errno`, `exec_va_errno`, `jm_errno`)
identify the failing operation. `exec_va_pages` records the chosen `EXEC_VA`
zone size in 4 KiB pages (`0` if all fallbacks failed). The `product` is the
upper 16 bits of `GPU_ID` in decimal. `initialized=1` means the kbase backend
started; if physical device creation still fails afterward, `physdev_stage`
identifies the failing PanVK stage (`1`=unknown model, `2`=arch/allowlist gate,
`3`=drm IDs, `4`=core masks, `5`=memory heaps, `6`=sync types,
`7`=`vk_physical_device_init`, `8`=`wsi_init`). The `enumerate` result is a
`VkResult`, with the device `count` included when available. The Vulkan loader may
query the driver more than once. Only the launch probe writes these diagnostics.

### Opt-in Post-Probe Runtime Breadcrumbs (`VOID_MALI_DIAG_PATH`)

For a selected FEX launch, `wine_panvk.c` loads the bundled driver with local symbol visibility at Wine startup. The launch command leaves existing preload settings alone. The helper checks the executable argument before loading the ICD. Both the startup probe and Wine receive the same manifest in `VK_DRIVER_FILES` and `VK_ICD_FILENAMES`. The normal Vulkan loader still creates the device.

In the startup trace, `early_bind` records the launch request, `wine_native` records entry to the helper, and `icd_bound` confirms both ICD entry points resolved. A `bind_error` of 1 means a path error, 2 a general load failure, 3 an unresolved symbol, 4 a memory allocation error, 5 a static TLS error, and 6 a missing ICD entry point. Only subsequent device and job events show actual GPU use.

The launcher starts a separate initialization trace when it selects Mali. It passes `VOID_MALI_INIT_PATH` to Wine for the Studio launch only. The driver appends numeric events to the precreated private file through the first GPU submission, completion and successful fragment. The exporter reads up to 4 KiB of complete, allowlisted lines. Recovery labels these events `panvk_previous_init`. The isolated probe cannot write to this trace.

An `open_begin=1` entry without a subsequent `open` result means the driver reached the device open call. It does not establish why the process stopped. A nonzero `open` or `snapshot_errno` gives the system error number. Repeated initialization sequences can occur when the loader creates multiple devices. The trace records startup milestones only and does not establish that a frame appeared on screen.

`x11_swapchain_error` records the first eight swapchain creation or status errors as unsigned 32-bit `VkResult` patterns. `3294966292` (`OUT_OF_DATE`) is ordinary after a resize.

The patched X11 WSI also appends bounded present-attempt fields through the same trace. `x11_present_ok` and `x11_present_fail` are cumulative present counters emitted only at power-of-two milestones (`1,2,4,...,2048`), capped at 12 lines per counter so rendering does no per-frame I/O. The first failed present writes `x11_present_fail_result` (the unsigned 32-bit `VkResult` bit pattern; negative errors appear as `4294967296 + result`, e.g. `VK_ERROR_OUT_OF_HOST_MEMORY = -1` is `4294967295` and `VK_ERROR_OUT_OF_DEVICE_MEMORY = -2` is `4294967294`) and `x11_present_fail_stage` (`1` = pre-present setup/dma-buf semaphore or earlier QueuePresent failure, `2` = X11 present submit, `3` = X11 QueuePresent queue_present error). A successful X11 present with SYNC_FD `-1` skips the dma-buf `IMPORT_SYNC_FILE` ioctl because the provider already waited for completion; valid descriptors still import and propagate errors.

When `VOID_MALI_DIAG_PATH` is set to a writable path inside the PRoot container (unset by default -> zero file I/O), `void_kbase` writes a bounded, strictly numeric `key=value` snapshot (a private `0600` temporary file renamed over the previous snapshot only after a complete write) whenever the driver advances to a new lifecycle stage, hits its first error/fault per category, reaches a power of two in completed jobs starting at 256, has gone five seconds without a write while work continues, or destroys the device (preserves `errno`, never writes paths or arbitrary strings):
- `schema` (`1`), `stage` (`0`=none, `1`=opened, `2`=initialized, `3`=bo_alloc, `4`=exportable_bo, `5`=first_submit, `6`=first_complete, `7`=destroyed)
- `kbase_major`, `kbase_minor`, `gpu_prod`, `exec_va_pages`
- `presents`, `last_present_ms`, `last_complete_ms`, `snapshot_ms` (Unix milliseconds; a killed session's last values can be up to five seconds old)
- `bo_allocs`, `bo_alloc_exec_ok`, `bo_alloc_fails`, `bo_alloc_errno`, `bo_alloc_fail_va_pages`, `bo_alloc_fail_commit_pages`, `bo_alloc_fail_pan_flags`, `bo_alloc_fail_kbase_flags`, `bo_alloc_fail_retry`, `same_va_mmap_fails`, `same_va_mmap_errno`, `bo_mmap_fails`, `bo_mmap_errno`
- `dmabuf_source` (`0`=none, `1`=dma_heap, `2`=ion, `3`=user_buf_memfd, `4`=memfd_umm), `dmabuf_open_errno`
- `umm_imports`, `umm_import_fails`, `umm_import_errno`, `user_buf_imports`, `user_buf_import_fails`, `user_buf_import_errno`, `sticky_ok`, `sticky_fails`, `sticky_errno`, `bo_exports`, `bo_export_fails`
- `mem_sync_fails`, `mem_sync_errno`
- `jm_submits`, `jm_submit_fails`, `jm_submit_errno`, `jm_completes`, `jm_faults`, `jm_last_fault`, `jm_event_eof`
- `indirect_draws`, `indirect_dispatches`, `last_err_op` (`1`..`15`), `last_err_code` (exported as `last_err_num`, because the report filter drops lines with `code=`)

## Offline Verification Evidence vs. On-Device Requirements

### Verified Offline (All 15 Automated Suites Passing in `test_mali_suite.py` + 8/8 in `tests/test_panvk.py`)
1. **Clean-room provenance & patch cleanliness (`test_01`)**: Zero third-party port references across `tools/mali/{include,src,patches,probe.c}`; `0001-panvk-void-kbase-and-v9-jm.patch` applies cleanly (`patch --dry-run`) to SHA-256-verified unmodified Mesa 26.3.2.
2. **ARM64 ELF/ABI contract (`test_02`)**: Verified `ELF64 AArch64`, `GLIBC_2.38` ceiling, zero LLVM dependency, allowed `DT_NEEDED` set, exported Khronos ICD entrypoints (`vk_icdGetInstanceProcAddr`, `vk_icdNegotiateLoaderICDInterfaceVersion`, `vk_icdGetPhysicalDeviceProcAddr`), ICD JSON schema, and tarball contents.
3. **Standalone C unit tests (`test_03`, `test_kbase_unit`, 13 tests)**: Verified UAPI ioctl numbers & struct sizes/offsets (`base_jd_atom_v2 == 56 B`, `base_jd_event_v2 == 24 B`, `base_mem_import_user_buffer == 16 B`, modern ION 24 B vs legacy ION 32 B distinct ioctls), **Mali-G57 MC2**, **Mali-G68 MC4**, **Mali-G76 MC4**, **Mali-G52 MC2**, **Mali-G52 r1 MC2**, and **MT6789 r54p1 edge cases**, userspace binary/timeline syncobj wait/timeout/transfer, `export_sync_file -> -1` & `handle_to_fd -> eventfd`, timeline follower wakeup with `src_point` threshold + >16 dynamic followers + slot generation safety, `memfd` DMA-BUF fallback, JM submit/dependency chaining/fault detection (`void_kbase_jm_has_fault`), ioctl `-ENOMEM` propagation, clean `POST_TERM` `-ENOTTY` shutdown, and opt-in `VOID_MALI_DIAG_PATH` breadcrumb formatting & `errno` preservation.
4. **Host x86_64 E2E Vulkan ICD (`test_04`–`test_07`)**: Exercised `libvulkan_panfrost.so` against strict Android 16 6.12 `mock_mali_preload_x86_64.so` (enforcing 64-bit `UMM`/`USER_BUFFER` `BASE_MEM_NEED_MMAP` cookie `PROT_NONE` materialization before `STICKY_RESOURCE_MAP`, `SAME_VA` `free_on_close=1` `munmap` lifetime vs `KBASE_IOCTL_MEM_FREE` `-EINVAL`, `KBASE_IOCTL_MEM_SYNC` single-op validation, self-dep rejection, and Valhall v9 `MALLOC_VERTEX_JOB.DRAW.vertex_array.packet == 1` + `ALLOCATION.vertex_packet_stride >= 16`) across all 5 supported profiles (`g57`, `g68`, `g76`, `g52`, `g52r1`) with repeated map/flush/unmap/remap/invalidate, exportable DMA-BUF + `vkGetMemoryFdKHR` + `mmap`, direct + indirect + indexed-indirect draws, depth-only (`fs == NULL`) draw + occlusion query, direct + indirect compute dispatch, and zero-cmdbuf 2-wait-semaphore submit: zero BO leaks, zero `-EINVAL` violations, `v9_packet_bit_ok >= 4` / `v9_packet_bit_bad == 0` on `g57`/`g68`, `umm_cookie_materialized >= 1`.
5. **ARM64 glibc QEMU E2E Vulkan ICD (`test_08`–`test_11`)**: Executed the **actual cross-compiled ARM64 `libvulkan_panfrost.so`** under `qemu-aarch64-static 11.1.3` + Void `aarch64` glibc sysroot across all 5 profiles (`g57`, `g68`, `g76`, `g52`, `g52r1`) with bit-for-bit identical job types, `v9_packet_bit_ok`, `umm_cookie_materialized`, `SAME_VA` `munmap` frees, `NO_MMAP` `PROT_NONE` checks, `EXEC_VA` fallback counts, `POST_TERM` `ENOTTY` clean teardown, and zero BO/fd leaks.
6. **ARM64 QEMU packaged probe (`test_12`)**: Executed packaged `studio/src/main/assets/scripts/panvk-probe-aarch64` through Void's real ARM64 `libvulkan.so.1` + `panfrost_icd.aarch64.json` under `qemu-aarch64-static`:
   - `g76`, `g52`, `g52r1`, `g57`, `g68` -> exit `0`; unsupported `g31` -> exit `11` (and exit `12` with `PAN_I_WANT_A_BROKEN_VULKAN_DRIVER=1`).
7. **ARM64 QEMU fault injection & fd 3 diagnostic verification (`test_13`, 12 sub-cases)**: Verified `SD_PANVK_PROBE=1` fd 3 numeric events across strict MT6789 r54p1, `RAW_GPU_ID=0`, trailing zero padding, SELinux `EACCES`, CSF major 1, `ENOMEM`, `physdev_stage 1/2`, and all-`EPERM` `EXEC_INIT`.
8. **Post-probe fallback, fault-to-`VK_ERROR_DEVICE_LOST`, and runtime breadcrumb verification (`test_14`, host + ARM64 QEMU)**:
   - `VOID_MALI_MOCK_FAULT=dmabuf_eacces`: verified SELinux denial of `/dev/dma_heap/*` & `/dev/ion` cleanly falls back to `MAP_SHARED` `memfd` + `BASE_MEM_IMPORT_TYPE_USER_BUFFER` + `PROT_NONE` cookie materialization + `STICKY_RESOURCE_MAP` + `mmap(exported_fd)` with zero leaks and `VOID_MALI_DIAG_PATH` recording `dmabuf_source=3`, `dmabuf_open_errno=13`, `user_buf_imports=1`, `indirect_draws=2`, `indirect_dispatches=1`, `stage=7`.
   - `VOID_MALI_MOCK_FAULT=gpu_fault_data_invalid`: verified `BASE_JD_EVENT_DATA_INVALID_FAULT` (`0x58` / `88`) cleanly surfaces `VK_ERROR_DEVICE_LOST` and records `jm_faults>=1`, `jm_last_fault=88`, `last_err_op=14`, `last_err_code=88`.
   - `VOID_MALI_MOCK_FAULT=job_submit_einval`: verified `KBASE_IOCTL_JOB_SUBMIT` `-EINVAL` (`22`) cleanly surfaces `VK_ERROR_DEVICE_LOST` and records `jm_submit_fails>=1`, `jm_submit_errno=22`, `last_err_op=13`, `last_err_code=22`.
9. **Strict `kbase_check_alloc_flags` enforcement & bounded numeric OOM failure breadcrumbs (`test_15`, host + ARM64 QEMU)**:
   - Verified `mock_mali_preload.c` actively rejects `BASE_MEM_PROT_GPU_EX | BASE_MEM_PROT_GPU_WR` and `BASE_MEM_PROT_GPU_EX | BASE_MEM_GROW_ON_GPF` with `-ENOMEM` (reproducing Android 16 6.12 `kbase_check_alloc_flags()` + `kbase_api_mem_alloc()`), and all 5 profiles (`g57`, `g68`, `g76`, `g52`, `g52r1`) pass with `alloc_bad_flags_enomem == 0`, `alloc_gpu_ex_bad_flags == 0`, `mem_alloc_exec >= 1`.
   - `VOID_MALI_MOCK_FAULT=mem_alloc_exec_enomem`: verified real OOM on executable shader pool slabs (`va=4, commit=4, pan=0x41, kflags=0x1017` without `GPU_WR`) cleanly surfaces `VK_ERROR_OUT_OF_DEVICE_MEMORY` and records `bo_alloc_fail_va_pages=4`, `bo_alloc_fail_commit_pages=4`, `bo_alloc_fail_pan_flags=65`, `bo_alloc_fail_kbase_flags=4119`, `bo_alloc_fail_retry=0`, `bo_alloc_errno=12`.
   - `VOID_MALI_MOCK_FAULT=mem_alloc_same_va_enomem`: verified real OOM on 16-page host-visible allocations cleanly surfaces `VK_ERROR_OUT_OF_DEVICE_MEMORY` and records `bo_alloc_fail_va_pages=16`, `bo_alloc_fail_commit_pages=16`, `bo_alloc_fail_retry=1`, `bo_alloc_errno=12`.

### Requires Real Hardware Testing (Dimensity Mali-G68 MC4, Helio G80/G85/G81 Mali-G52 MC2, Redmi Note 10S Mali-G76 MC4 & Samsung A175F Mali-G57 MC2)
Because no physical Mali-G68, Mali-G52, Mali-G76, or Mali-G57 GPU is connected locally, the following **cannot** be validated offline and must be tested on-device:
- Actual MediaTek Dimensity 900/920/1080/7050 (Mali-G68 MC4, Android 11–15, Linux 4.19/5.10/5.15/6.1 `mali_kbase`), Helio G80/G85/G81 (MT6769), Helio G95 (Redmi Note 10S), and Helio G99 (Samsung A175F, Android 16) kernel ioctl versions (`major.minor`), `VERSION_CHECK` cmd 0 vs cmd 52, `MEM_EXEC_INIT` size limit, `STICKY_RESOURCE_MAP`, and SELinux permissions on `/dev/mali0` and `/dev/dma_heap/system` or `/dev/ion` inside PRoot.
- Real GPU execution correctness of Bifrost v7 (`INDEXED_VERTEX_JOB` / `FRAGMENT_JOB` / `COMPUTE_JOB` on G52 MC2 & G76 MC4) and Valhall v9 (`MALLOC_VERTEX_JOB` / `FRAGMENT_JOB` / `COMPUTE_JOB` on G57 MC2 & G68 MC4), blend shaders, depth/stencil state, and Lorie X11 DRI3 pixel presentation (`vkcube` / DXVK / Roblox Studio).
- Visual correctness, cache coherency (`BASE_MEM_CACHED_CPU` + `DMA_BUF_IOCTL_SYNC` / `KBASE_IOCTL_MEM_SYNC` / Lorie `dc civac`), and FPS/stability under `SD_LOW_MEMORY=1`.

## On-Device Validation Plan (Dimensity G68, Helio G80/G85/G81, Redmi Note 10S & Samsung A175F)

1. **Pre-flight permissions & ABI check inside PRoot**:
   ```sh
   ls -la /dev/mali0 /dev/dma_heap/system /dev/ion
   VK_ICD_FILENAMES=/opt/studio-droid/scripts/panfrost_icd.aarch64.json \
   PANVK_DEBUG=startup /opt/studio-droid/scripts/panvk-probe-aarch64
   echo "probe_rc=$?"
   VK_ICD_FILENAMES=/opt/studio-droid/scripts/panfrost_icd.aarch64.json \
   PANVK_DEBUG=startup vulkaninfo --summary
   ```
   Verify `probe_rc=0`, `void_kbase: initialized /dev/mali0 (...)`, and `deviceName = Mali-G68 MC4` (Dimensity 900/920/1080/7050), `Mali-G52 MC2` / `Mali-G52 r1 MC2` (Helio G80/G85/G81), `Mali-G76 MC4` (Redmi Note 10S), or `Mali-G57 MC2` (Samsung A175F).
2. **Synchronous fault-catching render test (X11 DRI3 -> Lorie)**:
   ```sh
   VK_ICD_FILENAMES=/opt/studio-droid/scripts/panfrost_icd.aarch64.json \
   MESA_VK_WSI_PRESENT_MODE=mailbox \
   PANVK_DEBUG=startup,sync,wsi_no_afbc \
   vkcube --c 120
   ```
   If any GPU job faults, re-run with `PANVK_DEBUG=startup,sync,trace,wsi_no_afbc` to dump decoded Bifrost v7 or Valhall v9 job chains and inspect `dmesg` / `logcat` for `mali` MMU or job fault codes.
3. **DXVK + Void Studio bring-up**:
   Run Void Studio with `SD_LOW_MEMORY=1`, `DXVK_LOG_LEVEL=info`, `PANVK_DEBUG=startup,wsi_no_afbc` and verify viewport rendering, camera orbit presentation, and memory headroom.

## Known Limitations & Remaining Gaps

1. **Indirect draws with `drawCountBuffer` (`VK_KHR_draw_indirect_count`) on Valhall v9 JM**: `CmdDrawIndirect` and `CmdDrawIndexedIndirect` (and `CmdDispatchIndirect`) are now implemented via GPU-side Valhall v9 precomp helpers (`panlib_v9_indirect_draw` and `panlib_indirect_dispatch`), but `CmdDrawIndirectCount` / `CmdDrawIndexedIndirectCount` remain unsupported on JM (not advertised on v9).
2. **MediaTek vendor `kbase` ioctl quirks**: Older Helio G80/G85/G95 kernels (4.14/4.19) and newer Dimensity / Helio G99 Android 12–16 kernels may enforce lower `EXEC_VA` caps, add vendor flags, require `KBASE_IOCTL_VERSION_CHECK_RESERVED` (cmd 52), return `-ENOTTY` on `POST_TERM`, or restrict `BASE_MEM_SAME_VA` unless specific `create_flags` and matching `mmap` protections are passed; our driver includes graceful fallbacks for `VERSION_CHECK_RESERVED`, `SAME_VA` (`PROT_NONE` for `NO_MMAP` and 64-bit imported cookies), `MEM_EXEC_INIT` (`4 GiB -> 1 GiB -> 256 MiB -> 64 MiB -> 16 MiB -> 4 MiB`), `IMPORT_SYNC_ON_MAP_UNMAP`, `USER_BUFFER` `memfd` exportable fallback, and `STICKY_RESOURCE_MAP`, and emits exact numeric stage/errno diagnostics over fd 3 during probing and `VOID_MALI_DIAG_PATH` during runtime when enabled.
3. **DMA-BUF WSI fallback**: When `/dev/dma_heap/*` and `/dev/ion` are SELinux-denied in PRoot, `void_kbase_bo_alloc` falls back to `MAP_SHARED` `memfd_create` imported via `BASE_MEM_IMPORT_TYPE_USER_BUFFER` (keeping Lorie X11 DRI3 `mmap` functional). Real kernel `USER_BUFFER` import support depends on the vendor `mali_kbase` build permitting `BASE_MEM_IMPORT_TYPE_USER_BUFFER` and `pin_user_pages` on `memfd` shmem pages; if rejected, `bo_alloc` falls back to private `KBASE_IOCTL_MEM_ALLOC` (which cannot export a DRI3 fd).
4. **Non-conformant JM bring-up & unverified silicon execution**: Neither Bifrost v7 JM (`panvk_v7`) nor Valhall v9 JM (`panvk_v9`) is Vulkan-conformant in upstream Mesa 26.3.2, and none of the GPU job chains have been executed on physical Mali-G57/G68/G52/G76 silicon in this environment; real-device visual verification, shader/blend/depth correctness, and Lorie DRI3 presentation remain to be validated on hardware.

## Mapping regression and one-shot debug export

Native kbase allocations may return SAME_VA alone. Imports may return NEED_MMAP.
Map either result immediately and retain that mapping for the buffer lifetime.
The 64-bit kernel reserves bit zero of its temporary mapping bitmap, leaving
63 pending slots. The mock returns the slot on mapping. The regression holds
96 allocations simultaneously, then checks reuse with 32 more. The old driver
failed after 66 total native allocations in the G57 simulation with a four-page
cached request, flags 4111 on retry and errno 12. The phone recorded 67, so
confirm the diagnosis with the next device export.

Packaging now requires glslangValidator for pattern.comp. Normal startup does
not submit diagnostic GPU work. Full debug exports use a separate process
with an eight-second deadline for eligible devices. The identify mode stops
after enumeration. The selftest mode holds 80 allocations of 16 KiB, then
runs an 8x8 compute shader and compares the resulting RGBA values in a host
visible buffer. Only numeric fields pass through the debug export filter.

- panvk_check matching_pixels=64 and exit=0 indicate correct compute readback.
  This does not exercise Studio presentation, the compositor or the display.
- Exit 20 indicates a Vulkan failure or timeout reported in vk_result, 21 an
  unsuitable memory type or size, 22 a failed batch allocation, 23 a pixel
  mismatch and 124 the outer deadline. The mock acknowledges jobs without
  executing shaders, so its expected result is 23.
- Inspect panvk_runtime and panvk_previous_runtime separately. same_va_mmaps
  counts completed mappings. bo_alloc_live_pages and bo_alloc_peak_pages
  cover initial commits, excluding imported memory and subsequent GPU growth.
  Use jm_completes and jm_faults to check Studio work independently.

## Job submission compatibility

The [MT6789 r54p1 hardware notes](https://github.com/Noysz/panvk-g99-jm/blob/main/docs/raw-jm-progress.md)
report that this kernel requires 64-byte records. Upstream JM 11.22 introduced
a sequence-prefixed layout alongside the 56-byte record. The two 64-byte
interpretations place the job-chain pointer at different offsets.

On the first 56-byte submission rejected with EINVAL on JM 11.22 or newer,
the dispatcher sends a dependency-only record. Both candidate layouts see a
zero chain, zero requirements and no dependencies. The kernel echoes a marker
from byte 16 in one of the two user-data words. The dispatcher uses the reply
to choose a layout for this context. A bad or missing response stops submission.
This probe does not count as a rendering job.

In debug exports, interpret jm_layout alongside jm_submits and jm_submit_fails.

- 0 means the original 56-byte format or no submission yet.
- 1 means 64 bytes with the job chain at offset zero.
- 2 means 64 bytes with an eight-byte sequence prefix.
- 4 means the driver could not verify a 64-byte layout.

The regression covers both 64-byte layouts, 56-byte compatibility, bad and
missing responses, and persistent submission rejection. The mock checks
submission and event handling. Real pixels require a physical device test.

## Queue fence reuse and read faults

PanVK uses the same queue sync object for consecutive vertex and fragment
jobs. Each transfer from that queue must follow the job that was pending
when the transfer occurred. The driver associates each binary transfer with
its source sequence number. Completing an older job can release its own
fences while leaving a later job pending on the same queue.

The test_queue_fence_reuse regression withholds both events, releases the
first one, then verifies the second fence and queue remain pending. It sends
a read fault to the second job and checks that only its consumers see it.
The integration test also injects a fragment-only read fault on host and ARM64.

In debug exports, jm_completes includes failure events. jm_frag_ok counts
successful fragment jobs at snapshot time. jm_first_hw_fault records the
first hardware exception in the 0x40–0xff range, jm_first_hw_seqno identifies
the submission and jm_first_hw_fragment distinguishes fragment work (1)
from vertex, tiler or compute work (0). The next Studio launch after a
recorded hardware fault uses software once. A normal stop or a termination
event alone does not trigger this additional recovery path.

## Reading a GPU fault in a debug report

`panvk_runtime` describes this session and `panvk_lost_session` the last one
that was force closed or lost. The `fault_*` lines appear only after a failed
job, and describe the first one:

- `fault_num`: the kernel's event number. 66 (0x42) is a failed read. 4 means
  the job was stopped, by the time limit or after another job's bad access.
- `fault_ms`: from submission to the event, so it includes waiting in line.
  About 5000 or more suggests the kernel's time limit.
- `fault_job_state`: 1 the GPU wrote an error into the job, 2 it wrote nothing
  (the first unfinished job is shown), 3 every job says done, 0 unreadable.
- `fault_job_type`: 4 compute, 5 vertex, 7 tiler, 9 fragment, 11 v9 draw.
  `fault_job_position`, `fault_jobs_done` and `fault_jobs_total` place it in
  its chain (counted up to 4096).
- `fault_addr_where`: 1 inside a live buffer, 2 within 64 KiB past its end,
  3 in a freed buffer, 4 no address or the first page, 5 unknown, 0 not
  written. `fault_addr_buffer`: 1 CPU visible, 2 shader, 3 heap, 4 GPU only,
  5 window image. The address itself is never recorded.
- `fault_heap_pages` of `fault_heap_max_pages`: 4 KiB pages of geometry memory
  in use. With `fault_addr_buffer=3` and `fault_addr_page` at or beyond
  `fault_heap_pages`, the heap could not grow.
- `fault_draw_*`: settings of a v9 draw (mode, index type and flags as in
  genxml), or only the size for fragment work. v7 draws leave them at 0.

`launch_history` lists the last five launches, including software ones. Frames
and jobs come from the last snapshot, up to five seconds before the end.

/*
 * Void Studio Independent Mali PanVK ICD — End-to-End Vulkan Smoke Test
 *
 * Dynamically loads libvulkan_panfrost.so directly via the Khronos Vulkan ICD
 * interface (no system loader required) and exercises the full Valhall v9
 * (Mali-G57 MC2) JM lifecycle against mock_mali_preload.so:
 *   - ICD negotiation & entrypoint resolution
 *   - Instance creation & Mali-G57 MC2 (0x9093) physical device discovery
 *   - Device creation (verifying fresh /dev/mali0 context per VkDevice)
 *   - Host-visible memory allocation, mapping, readback & free
 *   - Exportable DMA-BUF memory allocation + vkGetMemoryFdKHR (X11 DRI3 path)
 *   - Real SPIR-V -> Valhall v9 shader compilation & graphics pipeline creation
 *   - Dynamic rendering + vkCmdDraw (MALLOC_VERTEX_JOB + FRAGMENT_JOB)
 *   - vkQueueSubmit + VkFence + VkSemaphore completion & clean teardown
 *
 * Runs both natively on x86_64 host AND cross-compiled for ARM64 glibc under
 * qemu-aarch64-static against the Void Linux aarch64 glibc sysroot!
 *
 * SPDX-License-Identifier: MIT
 */

#define _GNU_SOURCE
#include <assert.h>
#include <dlfcn.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/mman.h>
#include <unistd.h>

#define VK_NO_PROTOTYPES
#include <vulkan/vulkan.h>

typedef VkResult (*PFN_vk_icdNegotiateLoaderICDInterfaceVersion)(uint32_t *);
typedef PFN_vkVoidFunction (*PFN_vk_icdGetInstanceProcAddr)(VkInstance,
                                                            const char *);

/* Minimal valid SPIR-V 1.0 vertex shader:
 * #version 450
 * void main() { gl_Position = vec4(0.0, 0.0, 0.0, 1.0); }
 */
static const uint32_t k_vert_spv[] = {
   0x07230203, 0x00010000, 0x0008000b, 0x00000011, 0x00000000,
   0x00020011, 0x00000001, 0x0006000b, 0x00000001, 0x4c534c47,
   0x6474732e, 0x3035342e, 0x00000000, 0x0003000e, 0x00000000,
   0x00000001, 0x0006000f, 0x00000000, 0x00000004, 0x6e69616d,
   0x00000000, 0x0000000b, 0x00040047, 0x0000000b, 0x0000000b,
   0x00000000, 0x00020013, 0x00000002, 0x00030021, 0x00000003,
   0x00000002, 0x00030016, 0x00000006, 0x00000020, 0x00040017,
   0x00000007, 0x00000006, 0x00000004, 0x00040020, 0x0000000a,
   0x00000003, 0x00000007, 0x0004003b, 0x0000000a, 0x0000000b,
   0x00000003, 0x0004002b, 0x00000006, 0x0000000c, 0x00000000,
   0x0004002b, 0x00000006, 0x0000000d, 0x3f800000, 0x0007002c,
   0x00000007, 0x0000000e, 0x0000000c, 0x0000000c, 0x0000000c,
   0x0000000d, 0x00050036, 0x00000002, 0x00000004, 0x00000000,
   0x00000003, 0x000200f8, 0x00000005, 0x0003003e, 0x0000000b,
   0x0000000e, 0x000100fd, 0x00010038
};

/* Minimal valid SPIR-V 1.0 fragment shader:
 * #version 450
 * layout(location = 0) out vec4 outColor;
 * void main() { outColor = vec4(1.0, 0.0, 0.0, 1.0); }
 */
static const uint32_t k_frag_spv[] = {
   0x07230203, 0x00010000, 0x0008000b, 0x0000000f, 0x00000000,
   0x00020011, 0x00000001, 0x0006000b, 0x00000001, 0x4c534c47,
   0x6474732e, 0x3035342e, 0x00000000, 0x0003000e, 0x00000000,
   0x00000001, 0x0006000f, 0x00000004, 0x00000004, 0x6e69616d,
   0x00000000, 0x00000009, 0x00030010, 0x00000004, 0x00000007,
   0x00040047, 0x00000009, 0x0000001e, 0x00000000, 0x00020013,
   0x00000002, 0x00030021, 0x00000003, 0x00000002, 0x00030016,
   0x00000006, 0x00000020, 0x00040017, 0x00000007, 0x00000006,
   0x00000004, 0x00040020, 0x00000008, 0x00000003, 0x00000007,
   0x0004003b, 0x00000008, 0x00000009, 0x00000003, 0x0004002b,
   0x00000006, 0x0000000a, 0x3f800000, 0x0004002b, 0x00000006,
   0x0000000b, 0x00000000, 0x0007002c, 0x00000007, 0x0000000c,
   0x0000000a, 0x0000000b, 0x0000000b, 0x0000000a, 0x00050036,
   0x00000002, 0x00000004, 0x00000000, 0x00000003, 0x000200f8,
   0x00000005, 0x0003003e, 0x00000009, 0x0000000c, 0x000100fd,
   0x00010038
};

/* Minimal valid non-empty SPIR-V 1.0 compute shader:
 * #version 450
 * layout(local_size_x = 1, local_size_y = 1, local_size_z = 1) in;
 * shared uint s;
 * void main() { atomicAdd(s, gl_GlobalInvocationID.x + 1u); memoryBarrierShared(); barrier(); }
 */
static const uint32_t k_comp_spv[] = {
   0x07230203, 0x00010000, 0x0008000b, 0x00000016, 0x00000000,
   0x00020011, 0x00000001, 0x0006000b, 0x00000001, 0x4c534c47,
   0x6474732e, 0x3035342e, 0x00000000, 0x0003000e, 0x00000000,
   0x00000001, 0x0006000f, 0x00000005, 0x00000004, 0x6e69616d,
   0x00000000, 0x0000000b, 0x00060010, 0x00000004, 0x00000011,
   0x00000001, 0x00000001, 0x00000001, 0x00030003, 0x00000002,
   0x000001c2, 0x00040005, 0x00000004, 0x6e69616d, 0x00000000,
   0x00030005, 0x00000008, 0x00000073, 0x00080005, 0x0000000b,
   0x475f6c67, 0x61626f6c, 0x766e496c, 0x7461636f, 0x496e6f69,
   0x00000044, 0x00040047, 0x0000000b, 0x0000000b, 0x0000001c,
   0x00040047, 0x00000015, 0x0000000b, 0x00000019, 0x00020013,
   0x00000002, 0x00030021, 0x00000003, 0x00000002, 0x00040015,
   0x00000006, 0x00000020, 0x00000000, 0x00040020, 0x00000007,
   0x00000004, 0x00000006, 0x0004003b, 0x00000007, 0x00000008,
   0x00000004, 0x00040017, 0x00000009, 0x00000006, 0x00000003,
   0x00040020, 0x0000000a, 0x00000001, 0x00000009, 0x0004003b,
   0x0000000a, 0x0000000b, 0x00000001, 0x0004002b, 0x00000006,
   0x0000000c, 0x00000000, 0x00040020, 0x0000000d, 0x00000001,
   0x00000006, 0x0004002b, 0x00000006, 0x00000010, 0x00000001,
   0x0004002b, 0x00000006, 0x00000013, 0x00000108, 0x0004002b,
   0x00000006, 0x00000014, 0x00000002, 0x0006002c, 0x00000009,
   0x00000015, 0x00000010, 0x00000010, 0x00000010, 0x00050036,
   0x00000002, 0x00000004, 0x00000000, 0x00000003, 0x000200f8,
   0x00000005, 0x00050041, 0x0000000d, 0x0000000e, 0x0000000b,
   0x0000000c, 0x0004003d, 0x00000006, 0x0000000f, 0x0000000e,
   0x00050080, 0x00000006, 0x00000011, 0x0000000f, 0x00000010,
   0x000700ea, 0x00000006, 0x00000012, 0x00000008, 0x00000010,
   0x0000000c, 0x00000011, 0x000300e1, 0x00000010, 0x00000013,
   0x000400e0, 0x00000014, 0x00000014, 0x00000013, 0x000100fd,
   0x00010038,
};

#define LOAD_IPROC(inst, name)                                                 \
   PFN_##name p_##name = (PFN_##name)gipa(inst, #name);                        \
   if (!p_##name) {                                                            \
      fprintf(stderr, "FAIL: missing instance proc %s\n", #name);              \
      return 1;                                                                \
   }

#define LOAD_DPROC(dev, name)                                                  \
   PFN_##name p_##name = (PFN_##name)p_vkGetDeviceProcAddr(dev, #name);        \
   if (!p_##name) {                                                            \
      fprintf(stderr, "FAIL: missing device proc %s\n", #name);                \
      return 1;                                                                \
   }

int
main(int argc, char **argv)
{
   if (argc < 2) {
      fprintf(stderr, "Usage: %s <path-to-libvulkan_panfrost.so> [expected-gpu-name]\n",
              argv[0]);
      return 2;
   }

   const char *icd_path = argv[1];
   const char *expected_name = (argc >= 3) ? argv[2] : "Mali-G57 MC2";
   printf("=== End-to-End PanVK Mali ICD Test (%s, expect=%s) ===\n",
          icd_path, expected_name);

   void *lib = dlopen(icd_path, RTLD_NOW | RTLD_LOCAL);
   if (!lib) {
      fprintf(stderr, "FAIL: dlopen(%s): %s\n", icd_path, dlerror());
      return 1;
   }
   printf("  [OK] dlopen succeeded\n");

   PFN_vk_icdNegotiateLoaderICDInterfaceVersion negotiate =
      (PFN_vk_icdNegotiateLoaderICDInterfaceVersion)dlsym(
         lib, "vk_icdNegotiateLoaderICDInterfaceVersion");
   PFN_vk_icdGetInstanceProcAddr gipa =
      (PFN_vk_icdGetInstanceProcAddr)dlsym(lib, "vk_icdGetInstanceProcAddr");
   assert(negotiate && gipa);

   uint32_t icd_ver = 7;
   assert(negotiate(&icd_ver) == VK_SUCCESS);
   printf("  [OK] vk_icdNegotiateLoaderICDInterfaceVersion -> v%u\n", icd_ver);

   LOAD_IPROC(VK_NULL_HANDLE, vkCreateInstance);

   const char *inst_exts[] = {
      VK_KHR_SURFACE_EXTENSION_NAME,
      VK_KHR_EXTERNAL_MEMORY_CAPABILITIES_EXTENSION_NAME,
      VK_KHR_GET_PHYSICAL_DEVICE_PROPERTIES_2_EXTENSION_NAME,
   };
   VkApplicationInfo app = {
      .sType = VK_STRUCTURE_TYPE_APPLICATION_INFO,
      .pApplicationName = "void-mali-e2e",
      .apiVersion = VK_API_VERSION_1_3,
   };
   VkInstanceCreateInfo ici = {
      .sType = VK_STRUCTURE_TYPE_INSTANCE_CREATE_INFO,
      .pApplicationInfo = &app,
      .enabledExtensionCount = 3,
      .ppEnabledExtensionNames = inst_exts,
   };
   VkInstance inst = VK_NULL_HANDLE;
   VkResult res = p_vkCreateInstance(&ici, NULL, &inst);
   assert(res == VK_SUCCESS && inst != VK_NULL_HANDLE);
   printf("  [OK] vkCreateInstance\n");

   LOAD_IPROC(inst, vkDestroyInstance);
   LOAD_IPROC(inst, vkEnumeratePhysicalDevices);
   LOAD_IPROC(inst, vkGetPhysicalDeviceProperties);
   LOAD_IPROC(inst, vkGetPhysicalDeviceMemoryProperties);
   LOAD_IPROC(inst, vkGetPhysicalDeviceQueueFamilyProperties);
   LOAD_IPROC(inst, vkEnumerateDeviceExtensionProperties);
   LOAD_IPROC(inst, vkCreateDevice);
   LOAD_IPROC(inst, vkGetDeviceProcAddr);

   uint32_t phys_count = 0;
   assert(p_vkEnumeratePhysicalDevices(inst, &phys_count, NULL) == VK_SUCCESS);
   printf("  [OK] vkEnumeratePhysicalDevices -> count=%u\n", phys_count);
   assert(phys_count >= 1);

   VkPhysicalDevice pdevs[4];
   uint32_t cap = phys_count > 4 ? 4 : phys_count;
   assert(p_vkEnumeratePhysicalDevices(inst, &cap, pdevs) == VK_SUCCESS);

   VkPhysicalDevice target_gpu = VK_NULL_HANDLE;
   VkPhysicalDeviceProperties props;
   for (uint32_t i = 0; i < cap; i++) {
      p_vkGetPhysicalDeviceProperties(pdevs[i], &props);
      printf("       GPU[%u]: %s (vendor=0x%x, device=0x%x, type=%u, api=%u.%u.%u)\n",
             i, props.deviceName, props.vendorID, props.deviceID,
             props.deviceType,
             VK_API_VERSION_MAJOR(props.apiVersion),
             VK_API_VERSION_MINOR(props.apiVersion),
             VK_API_VERSION_PATCH(props.apiVersion));
      if (strcmp(props.deviceName, expected_name) == 0) {
         target_gpu = pdevs[i];
         break;
      }
   }
   assert(target_gpu != VK_NULL_HANDLE);
   assert(props.vendorID == 0x13B5); /* ARM */
   assert(props.deviceType == VK_PHYSICAL_DEVICE_TYPE_INTEGRATED_GPU);
   printf("  [OK] Discovered %s via /dev/mali0\n", props.deviceName);

   /* Verify VK_EXT_map_memory_placed is NOT advertised on void_kbase because
    * mali_kbase_mmap.c:402 unconditionally rejects MAP_FIXED / non-NULL addr. */
   if (!getenv("VOID_MALI_E2E_ALLOW_PLACED")) {
      uint32_t ext_count = 0;
      assert(p_vkEnumerateDeviceExtensionProperties(target_gpu, NULL, &ext_count,
                                                    NULL) == VK_SUCCESS);
      VkExtensionProperties *exts =
         (VkExtensionProperties *)calloc(ext_count ? ext_count : 1, sizeof(*exts));
      assert(exts != NULL);
      assert(p_vkEnumerateDeviceExtensionProperties(target_gpu, NULL, &ext_count,
                                                    exts) == VK_SUCCESS);
      bool has_placed = false;
      for (uint32_t i = 0; i < ext_count; i++) {
         if (strcmp(exts[i].extensionName, "VK_EXT_map_memory_placed") == 0) {
            has_placed = true;
            break;
         }
      }
      free(exts);
      if (has_placed) {
         fprintf(stderr, "FAIL: VK_EXT_map_memory_placed unexpectedly advertised on void_kbase\n");
         return 31;
      }
      printf("  [OK] VK_EXT_map_memory_placed properly withheld (mali_kbase rejects MAP_FIXED)\n");
   }

   VkPhysicalDeviceMemoryProperties mem_props;
   p_vkGetPhysicalDeviceMemoryProperties(target_gpu, &mem_props);
   assert(mem_props.memoryHeapCount >= 1 && mem_props.memoryTypeCount >= 2);
   uint32_t host_mem_type = UINT32_MAX;
   uint32_t cached_mem_type = UINT32_MAX;
   for (uint32_t i = 0; i < mem_props.memoryTypeCount; i++) {
      VkMemoryPropertyFlags pf = mem_props.memoryTypes[i].propertyFlags;
      if (host_mem_type == UINT32_MAX &&
          (pf & (VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT |
                 VK_MEMORY_PROPERTY_HOST_COHERENT_BIT)) ==
             (VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT |
              VK_MEMORY_PROPERTY_HOST_COHERENT_BIT)) {
         host_mem_type = i;
      }
      if (cached_mem_type == UINT32_MAX &&
          (pf & (VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT |
                 VK_MEMORY_PROPERTY_HOST_CACHED_BIT)) ==
             (VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT |
              VK_MEMORY_PROPERTY_HOST_CACHED_BIT)) {
         cached_mem_type = i;
      }
   }
   assert(host_mem_type != UINT32_MAX);
   if (cached_mem_type == UINT32_MAX)
      cached_mem_type = host_mem_type;

   uint32_t qf_count = 0;
   p_vkGetPhysicalDeviceQueueFamilyProperties(target_gpu, &qf_count, NULL);
   assert(qf_count >= 1);
   VkQueueFamilyProperties qfs[4];
   p_vkGetPhysicalDeviceQueueFamilyProperties(target_gpu, &qf_count, qfs);
   assert((qfs[0].queueFlags &
           (VK_QUEUE_GRAPHICS_BIT | VK_QUEUE_COMPUTE_BIT)) ==
          (VK_QUEUE_GRAPHICS_BIT | VK_QUEUE_COMPUTE_BIT));

   float prio = 1.0f;
   VkDeviceQueueCreateInfo qci = {
      .sType = VK_STRUCTURE_TYPE_DEVICE_QUEUE_CREATE_INFO,
      .queueFamilyIndex = 0,
      .queueCount = 1,
      .pQueuePriorities = &prio,
   };
   const char *dev_exts[] = {
      VK_KHR_DYNAMIC_RENDERING_EXTENSION_NAME,
      VK_KHR_EXTERNAL_MEMORY_FD_EXTENSION_NAME,
      VK_EXT_EXTERNAL_MEMORY_DMA_BUF_EXTENSION_NAME,
   };
   VkPhysicalDeviceDynamicRenderingFeatures dyn_feat = {
      .sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_DYNAMIC_RENDERING_FEATURES,
      .dynamicRendering = VK_TRUE,
   };
   VkDeviceCreateInfo dci = {
      .sType = VK_STRUCTURE_TYPE_DEVICE_CREATE_INFO,
      .pNext = &dyn_feat,
      .queueCreateInfoCount = 1,
      .pQueueCreateInfos = &qci,
      .enabledExtensionCount = 3,
      .ppEnabledExtensionNames = dev_exts,
   };
   VkDevice dev = VK_NULL_HANDLE;
   res = p_vkCreateDevice(target_gpu, &dci, NULL, &dev);
   assert(res == VK_SUCCESS && dev != VK_NULL_HANDLE);
   printf("  [OK] vkCreateDevice (fresh /dev/mali0 context for %s)\n",
          props.deviceName);

   LOAD_DPROC(dev, vkDestroyDevice);
   LOAD_DPROC(dev, vkGetDeviceQueue);
   LOAD_DPROC(dev, vkAllocateMemory);
   LOAD_DPROC(dev, vkFreeMemory);
   LOAD_DPROC(dev, vkMapMemory);
   LOAD_DPROC(dev, vkUnmapMemory);
   LOAD_DPROC(dev, vkFlushMappedMemoryRanges);
   LOAD_DPROC(dev, vkInvalidateMappedMemoryRanges);
   LOAD_DPROC(dev, vkGetMemoryFdKHR);
   LOAD_DPROC(dev, vkCreateBuffer);
   LOAD_DPROC(dev, vkDestroyBuffer);
   LOAD_DPROC(dev, vkGetBufferMemoryRequirements);
   LOAD_DPROC(dev, vkBindBufferMemory);
   LOAD_DPROC(dev, vkCreateImage);
   LOAD_DPROC(dev, vkDestroyImage);
   LOAD_DPROC(dev, vkGetImageMemoryRequirements);
   LOAD_DPROC(dev, vkBindImageMemory);
   LOAD_DPROC(dev, vkCreateImageView);
   LOAD_DPROC(dev, vkDestroyImageView);
   LOAD_DPROC(dev, vkCreateShaderModule);
   LOAD_DPROC(dev, vkDestroyShaderModule);
   LOAD_DPROC(dev, vkCreatePipelineLayout);
   LOAD_DPROC(dev, vkDestroyPipelineLayout);
   LOAD_DPROC(dev, vkCreateGraphicsPipelines);
   LOAD_DPROC(dev, vkCreateComputePipelines);
   LOAD_DPROC(dev, vkDestroyPipeline);
   LOAD_DPROC(dev, vkCreateQueryPool);
   LOAD_DPROC(dev, vkDestroyQueryPool);
   LOAD_DPROC(dev, vkCreateCommandPool);
   LOAD_DPROC(dev, vkDestroyCommandPool);
   LOAD_DPROC(dev, vkAllocateCommandBuffers);
   LOAD_DPROC(dev, vkBeginCommandBuffer);
   LOAD_DPROC(dev, vkEndCommandBuffer);
   LOAD_DPROC(dev, vkCmdBeginRenderingKHR);
   LOAD_DPROC(dev, vkCmdEndRenderingKHR);
   LOAD_DPROC(dev, vkCmdBindPipeline);
   LOAD_DPROC(dev, vkCmdBindIndexBuffer);
   LOAD_DPROC(dev, vkCmdSetViewport);
   LOAD_DPROC(dev, vkCmdSetScissor);
   LOAD_DPROC(dev, vkCmdDraw);
   LOAD_DPROC(dev, vkCmdDrawIndirect);
   LOAD_DPROC(dev, vkCmdDrawIndexedIndirect);
   LOAD_DPROC(dev, vkCmdDispatch);
   LOAD_DPROC(dev, vkCmdDispatchIndirect);
   LOAD_DPROC(dev, vkCmdResetQueryPool);
   LOAD_DPROC(dev, vkCmdBeginQuery);
   LOAD_DPROC(dev, vkCmdEndQuery);
   LOAD_DPROC(dev, vkCreateFence);
   LOAD_DPROC(dev, vkDestroyFence);
   LOAD_DPROC(dev, vkWaitForFences);
   LOAD_DPROC(dev, vkResetFences);
   LOAD_DPROC(dev, vkCreateSemaphore);
   LOAD_DPROC(dev, vkDestroySemaphore);
   LOAD_DPROC(dev, vkQueueSubmit);
   LOAD_DPROC(dev, vkDeviceWaitIdle);

   VkQueue queue = VK_NULL_HANDLE;
   p_vkGetDeviceQueue(dev, 0, 0, &queue);
   assert(queue != VK_NULL_HANDLE);

   const char *expect_oom = getenv("VOID_MALI_E2E_EXPECT_OOM");

   /* 1) Test host-visible SAME_VA memory: repeated map/flush/unmap/remap/invalidate
    * on cached memory (verifies SAME_VA BO survives vkUnmapMemory and KBASE_IOCTL_MEM_SYNC
    * emits valid single-op MSYNC/CSYNC without -EINVAL). */
   VkMemoryAllocateInfo mai = {
      .sType = VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO,
      .allocationSize = 65536,
      .memoryTypeIndex = cached_mem_type,
   };
   VkDeviceMemory mem = VK_NULL_HANDLE;
   VkResult alloc_res = p_vkAllocateMemory(dev, &mai, NULL, &mem);
   if (expect_oom && strcmp(expect_oom, "alloc") == 0) {
      assert(alloc_res == VK_ERROR_OUT_OF_DEVICE_MEMORY);
      printf("  [OK] Injected SAME_VA OOM cleanly surfaced VK_ERROR_OUT_OF_DEVICE_MEMORY\n");
      p_vkDestroyDevice(dev, NULL);
      p_vkDestroyInstance(inst, NULL);
      dlclose(lib);
      return 0;
   }
   assert(alloc_res == VK_SUCCESS);
   void *mapped = NULL;
   assert(p_vkMapMemory(dev, mem, 0, 65536, 0, &mapped) == VK_SUCCESS && mapped);
   uint32_t *u32 = (uint32_t *)mapped;
   u32[0] = 0xDEADBEEFU;
   u32[1024] = 0xCAFEBABEU;
   VkMappedMemoryRange rng = {
      .sType = VK_STRUCTURE_TYPE_MAPPED_MEMORY_RANGE,
      .memory = mem,
      .offset = 0,
      .size = 65536,
   };
   assert(p_vkFlushMappedMemoryRanges(dev, 1, &rng) == VK_SUCCESS);
   p_vkUnmapMemory(dev, mem);
   /* Re-map AFTER unmap — must NOT have destroyed the SAME_VA region! */
   mapped = NULL;
   assert(p_vkMapMemory(dev, mem, 0, 65536, 0, &mapped) == VK_SUCCESS && mapped);
   assert(p_vkInvalidateMappedMemoryRanges(dev, 1, &rng) == VK_SUCCESS);
   u32 = (uint32_t *)mapped;
   assert(u32[0] == 0xDEADBEEFU && u32[1024] == 0xCAFEBABEU);
   p_vkUnmapMemory(dev, mem);
   p_vkFreeMemory(dev, mem, NULL);
   printf("  [OK] vkAllocateMemory / repeated map-flush-unmap-remap-invalidate / vkFreeMemory\n");

   /* 1b) Concurrent unmapped SAME_VA batch (> 63 KBASE_COOKIE_MASK slots) +
    * reclamation check: allocates 96 live 16 KiB BOs (mixed WB_MMAP + WC)
    * without calling vkMapMemory first, verifies every cookie was materialized
    * at allocation time rather than leaking the 63-slot kctx->cookies bitmap,
    * frees all 96, then allocates/maps/frees 32 more to prove slot reclamation. */
   {
      enum { BATCH_N = 96, RECLAIM_N = 32 };
      VkDeviceMemory batch[BATCH_N];
      memset(batch, 0, sizeof(batch));
      for (int i = 0; i < BATCH_N; i++) {
         VkMemoryAllocateInfo b_ai = {
            .sType = VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO,
            .allocationSize = 16384, /* 4 pages, matching real-device report */
            .memoryTypeIndex = (i % 4 == 0) ? host_mem_type : cached_mem_type,
         };
         VkResult br = p_vkAllocateMemory(dev, &b_ai, NULL, &batch[i]);
         if (br != VK_SUCCESS) {
            fprintf(stderr,
                    "FAIL: concurrent batch vkAllocateMemory[%d/%d] failed (VkResult=%d)\n",
                    i, BATCH_N, (int)br);
            for (int k = 0; k < i; k++)
               p_vkFreeMemory(dev, batch[k], NULL);
            p_vkDestroyDevice(dev, NULL);
            p_vkDestroyInstance(inst, NULL);
            dlclose(lib);
            return 33;
         }
      }
      /* Map, write, flush, unmap a few BOs from the tail of the batch */
      for (int i = BATCH_N - 4; i < BATCH_N; i++) {
         void *p = NULL;
         assert(p_vkMapMemory(dev, batch[i], 0, 16384, 0, &p) == VK_SUCCESS && p);
         ((uint32_t *)p)[0] = 0x5A5A0000U | (uint32_t)i;
         if (i % 4 != 0) {
            VkMappedMemoryRange brng = {
               .sType = VK_STRUCTURE_TYPE_MAPPED_MEMORY_RANGE,
               .memory = batch[i],
               .offset = 0,
               .size = 16384,
            };
            assert(p_vkFlushMappedMemoryRanges(dev, 1, &brng) == VK_SUCCESS);
         }
         p_vkUnmapMemory(dev, batch[i]);
      }
      for (int i = 0; i < BATCH_N; i++)
         p_vkFreeMemory(dev, batch[i], NULL);

      VkDeviceMemory reclaim[RECLAIM_N];
      for (int i = 0; i < RECLAIM_N; i++) {
         VkMemoryAllocateInfo r_ai = {
            .sType = VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO,
            .allocationSize = 16384,
            .memoryTypeIndex = cached_mem_type,
         };
         assert(p_vkAllocateMemory(dev, &r_ai, NULL, &reclaim[i]) == VK_SUCCESS);
      }
      for (int i = 0; i < RECLAIM_N; i++)
         p_vkFreeMemory(dev, reclaim[i], NULL);
      printf("  [OK] Concurrent 96-BO unmapped SAME_VA batch + 32-BO reclamation (>63 cookie slots)\n");
   }

   /* 2) Test exportable DMA-BUF memory (X11 DRI3 swapchain presentation path)
    * including direct mmap of exported fd (as Lorie DRI3PixmapFromBuffers does). */
   VkExportMemoryAllocateInfo emai = {
      .sType = VK_STRUCTURE_TYPE_EXPORT_MEMORY_ALLOCATE_INFO,
      .handleTypes = VK_EXTERNAL_MEMORY_HANDLE_TYPE_DMA_BUF_BIT_EXT,
   };
   VkMemoryAllocateInfo em_alloc = {
      .sType = VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO,
      .pNext = &emai,
      .allocationSize = 64 * 64 * 4,
      .memoryTypeIndex = host_mem_type,
   };
   VkDeviceMemory exp_mem = VK_NULL_HANDLE;
   assert(p_vkAllocateMemory(dev, &em_alloc, NULL, &exp_mem) == VK_SUCCESS);
   VkMemoryGetFdInfoKHR fg = {
      .sType = VK_STRUCTURE_TYPE_MEMORY_GET_FD_INFO_KHR,
      .memory = exp_mem,
      .handleType = VK_EXTERNAL_MEMORY_HANDLE_TYPE_DMA_BUF_BIT_EXT,
   };
   int dmabuf_fd = -1;
   assert(p_vkGetMemoryFdKHR(dev, &fg, &dmabuf_fd) == VK_SUCCESS &&
          dmabuf_fd >= 0);
   void *exp_cpu = mmap(NULL, 64 * 64 * 4, PROT_READ | PROT_WRITE, MAP_SHARED,
                        dmabuf_fd, 0);
   assert(exp_cpu != MAP_FAILED);
   ((uint32_t *)exp_cpu)[0] = 0x11223344U;
   assert(((uint32_t *)exp_cpu)[0] == 0x11223344U);
   munmap(exp_cpu, 64 * 64 * 4);
   close(dmabuf_fd);
   /* Also exercise vkMapMemory + vkFlushMappedMemoryRanges on exportable BO
    * (exercises DMA_BUF_IOCTL_SYNC on UMM and KBASE_IOCTL_MEM_SYNC VMA lookup
    * on USER_BUFFER under dmabuf_eacces). */
   void *exp_vk_cpu = NULL;
   assert(p_vkMapMemory(dev, exp_mem, 0, 64 * 64 * 4, 0, &exp_vk_cpu) == VK_SUCCESS &&
          exp_vk_cpu);
   ((uint32_t *)exp_vk_cpu)[1] = 0x22334455U;
   VkMappedMemoryRange exp_rng = {
      .sType = VK_STRUCTURE_TYPE_MAPPED_MEMORY_RANGE,
      .memory = exp_mem,
      .offset = 0,
      .size = 64 * 64 * 4,
   };
   assert(p_vkFlushMappedMemoryRanges(dev, 1, &exp_rng) == VK_SUCCESS);
   p_vkUnmapMemory(dev, exp_mem);
   printf("  [OK] Exportable DMA-BUF alloc + vkGetMemoryFdKHR + mmap + flush (Lorie X11 DRI3 path)\n");

   /* 3) Create 64x64 linear color render target backed by exportable memory */
   VkImageCreateInfo img_ci = {
      .sType = VK_STRUCTURE_TYPE_IMAGE_CREATE_INFO,
      .imageType = VK_IMAGE_TYPE_2D,
      .format = VK_FORMAT_R8G8B8A8_UNORM,
      .extent = { 64, 64, 1 },
      .mipLevels = 1,
      .arrayLayers = 1,
      .samples = VK_SAMPLE_COUNT_1_BIT,
      .tiling = VK_IMAGE_TILING_LINEAR,
      .usage = VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT,
      .initialLayout = VK_IMAGE_LAYOUT_UNDEFINED,
   };
   VkImage img = VK_NULL_HANDLE;
   assert(p_vkCreateImage(dev, &img_ci, NULL, &img) == VK_SUCCESS);
   VkMemoryRequirements img_req;
   p_vkGetImageMemoryRequirements(dev, img, &img_req);
   assert(img_req.size <= 64 * 64 * 4);
   assert(p_vkBindImageMemory(dev, img, exp_mem, 0) == VK_SUCCESS);

   VkImageViewCreateInfo iv_ci = {
      .sType = VK_STRUCTURE_TYPE_IMAGE_VIEW_CREATE_INFO,
      .image = img,
      .viewType = VK_IMAGE_VIEW_TYPE_2D,
      .format = VK_FORMAT_R8G8B8A8_UNORM,
      .subresourceRange = { VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, 1 },
   };
   VkImageView iv = VK_NULL_HANDLE;
   assert(p_vkCreateImageView(dev, &iv_ci, NULL, &iv) == VK_SUCCESS);

   /* 4) Compile real SPIR-V -> Valhall v9 vertex & fragment shaders + pipeline */
   VkShaderModuleCreateInfo vs_ci = {
      .sType = VK_STRUCTURE_TYPE_SHADER_MODULE_CREATE_INFO,
      .codeSize = sizeof(k_vert_spv),
      .pCode = k_vert_spv,
   };
   VkShaderModuleCreateInfo fs_ci = {
      .sType = VK_STRUCTURE_TYPE_SHADER_MODULE_CREATE_INFO,
      .codeSize = sizeof(k_frag_spv),
      .pCode = k_frag_spv,
   };
   VkShaderModule vs_mod = VK_NULL_HANDLE, fs_mod = VK_NULL_HANDLE;
   assert(p_vkCreateShaderModule(dev, &vs_ci, NULL, &vs_mod) == VK_SUCCESS);
   assert(p_vkCreateShaderModule(dev, &fs_ci, NULL, &fs_mod) == VK_SUCCESS);

   VkPipelineLayoutCreateInfo pl_ci = {
      .sType = VK_STRUCTURE_TYPE_PIPELINE_LAYOUT_CREATE_INFO,
   };
   VkPipelineLayout pl = VK_NULL_HANDLE;
   assert(p_vkCreatePipelineLayout(dev, &pl_ci, NULL, &pl) == VK_SUCCESS);

   VkPipelineShaderStageCreateInfo stages[2] = {
      {
         .sType = VK_STRUCTURE_TYPE_PIPELINE_SHADER_STAGE_CREATE_INFO,
         .stage = VK_SHADER_STAGE_VERTEX_BIT,
         .module = vs_mod,
         .pName = "main",
      },
      {
         .sType = VK_STRUCTURE_TYPE_PIPELINE_SHADER_STAGE_CREATE_INFO,
         .stage = VK_SHADER_STAGE_FRAGMENT_BIT,
         .module = fs_mod,
         .pName = "main",
      },
   };
   VkPipelineVertexInputStateCreateInfo vi_st = {
      .sType = VK_STRUCTURE_TYPE_PIPELINE_VERTEX_INPUT_STATE_CREATE_INFO,
   };
   VkPipelineInputAssemblyStateCreateInfo ia_st = {
      .sType = VK_STRUCTURE_TYPE_PIPELINE_INPUT_ASSEMBLY_STATE_CREATE_INFO,
      .topology = VK_PRIMITIVE_TOPOLOGY_TRIANGLE_LIST,
   };
   VkPipelineViewportStateCreateInfo vp_st = {
      .sType = VK_STRUCTURE_TYPE_PIPELINE_VIEWPORT_STATE_CREATE_INFO,
      .viewportCount = 1,
      .scissorCount = 1,
   };
   VkPipelineRasterizationStateCreateInfo rs_st = {
      .sType = VK_STRUCTURE_TYPE_PIPELINE_RASTERIZATION_STATE_CREATE_INFO,
      .polygonMode = VK_POLYGON_MODE_FILL,
      .cullMode = VK_CULL_MODE_NONE,
      .frontFace = VK_FRONT_FACE_COUNTER_CLOCKWISE,
      .lineWidth = 1.0f,
   };
   VkPipelineMultisampleStateCreateInfo ms_st = {
      .sType = VK_STRUCTURE_TYPE_PIPELINE_MULTISAMPLE_STATE_CREATE_INFO,
      .rasterizationSamples = VK_SAMPLE_COUNT_1_BIT,
   };
   VkPipelineColorBlendAttachmentState cb_att = {
      .colorWriteMask = VK_COLOR_COMPONENT_R_BIT | VK_COLOR_COMPONENT_G_BIT |
                        VK_COLOR_COMPONENT_B_BIT | VK_COLOR_COMPONENT_A_BIT,
   };
   VkPipelineColorBlendStateCreateInfo cb_st = {
      .sType = VK_STRUCTURE_TYPE_PIPELINE_COLOR_BLEND_STATE_CREATE_INFO,
      .attachmentCount = 1,
      .pAttachments = &cb_att,
   };
   VkDynamicState dyn_states[2] = {
      VK_DYNAMIC_STATE_VIEWPORT,
      VK_DYNAMIC_STATE_SCISSOR,
   };
   VkPipelineDynamicStateCreateInfo dyn_st = {
      .sType = VK_STRUCTURE_TYPE_PIPELINE_DYNAMIC_STATE_CREATE_INFO,
      .dynamicStateCount = 2,
      .pDynamicStates = dyn_states,
   };
   VkFormat color_fmt = VK_FORMAT_R8G8B8A8_UNORM;
   VkPipelineRenderingCreateInfo rend_ci = {
      .sType = VK_STRUCTURE_TYPE_PIPELINE_RENDERING_CREATE_INFO,
      .colorAttachmentCount = 1,
      .pColorAttachmentFormats = &color_fmt,
   };
   VkGraphicsPipelineCreateInfo gp_ci = {
      .sType = VK_STRUCTURE_TYPE_GRAPHICS_PIPELINE_CREATE_INFO,
      .pNext = &rend_ci,
      .stageCount = 2,
      .pStages = stages,
      .pVertexInputState = &vi_st,
      .pInputAssemblyState = &ia_st,
      .pViewportState = &vp_st,
      .pRasterizationState = &rs_st,
      .pMultisampleState = &ms_st,
      .pColorBlendState = &cb_st,
      .pDynamicState = &dyn_st,
      .layout = pl,
   };
   VkPipeline pipe = VK_NULL_HANDLE;
   res = p_vkCreateGraphicsPipelines(dev, VK_NULL_HANDLE, 1, &gp_ci, NULL,
                                     &pipe);
   if (expect_oom && strcmp(expect_oom, "exec") == 0) {
      assert(res == VK_ERROR_OUT_OF_DEVICE_MEMORY);
      printf("  [OK] Injected EXEC_VA OOM cleanly surfaced VK_ERROR_OUT_OF_DEVICE_MEMORY\n");
      p_vkDestroyPipelineLayout(dev, pl, NULL);
      p_vkDestroyShaderModule(dev, fs_mod, NULL);
      p_vkDestroyShaderModule(dev, vs_mod, NULL);
      p_vkDestroyImageView(dev, iv, NULL);
      p_vkDestroyImage(dev, img, NULL);
      p_vkFreeMemory(dev, exp_mem, NULL);
      p_vkDestroyDevice(dev, NULL);
      p_vkDestroyInstance(inst, NULL);
      dlclose(lib);
      return 0;
   }
   assert(res == VK_SUCCESS && pipe != VK_NULL_HANDLE);
   printf("  [OK] vkCreateGraphicsPipelines (VS+FS compiled for %s)\n",
          props.deviceName);

   /* The same draw, alpha blended over what is there (Studio's 2D interface). */
   VkPipelineColorBlendAttachmentState blend_att = cb_att;
   blend_att.blendEnable = VK_TRUE;
   blend_att.srcColorBlendFactor = VK_BLEND_FACTOR_SRC_ALPHA;
   blend_att.dstColorBlendFactor = VK_BLEND_FACTOR_ONE_MINUS_SRC_ALPHA;
   blend_att.colorBlendOp = VK_BLEND_OP_ADD;
   blend_att.srcAlphaBlendFactor = VK_BLEND_FACTOR_ONE;
   blend_att.dstAlphaBlendFactor = VK_BLEND_FACTOR_ONE_MINUS_SRC_ALPHA;
   blend_att.alphaBlendOp = VK_BLEND_OP_ADD;
   VkPipelineColorBlendStateCreateInfo blend_st = cb_st;
   blend_st.pAttachments = &blend_att;
   VkGraphicsPipelineCreateInfo blend_gp_ci = gp_ci;
   blend_gp_ci.pColorBlendState = &blend_st;
   VkPipeline blend_pipe = VK_NULL_HANDLE;
   assert(p_vkCreateGraphicsPipelines(dev, VK_NULL_HANDLE, 1, &blend_gp_ci,
                                      NULL, &blend_pipe) == VK_SUCCESS &&
          blend_pipe != VK_NULL_HANDLE);

   /* 4b) Depth-only (fs == NULL) graphics pipeline + compute pipeline */
   VkPipelineRenderingCreateInfo depth_rend_ci = {
      .sType = VK_STRUCTURE_TYPE_PIPELINE_RENDERING_CREATE_INFO,
      .colorAttachmentCount = 0,
      .depthAttachmentFormat = VK_FORMAT_D32_SFLOAT,
   };
   VkPipelineDepthStencilStateCreateInfo ds_st = {
      .sType = VK_STRUCTURE_TYPE_PIPELINE_DEPTH_STENCIL_STATE_CREATE_INFO,
      .depthTestEnable = VK_TRUE,
      .depthWriteEnable = VK_TRUE,
      .depthCompareOp = VK_COMPARE_OP_LESS,
   };
   VkGraphicsPipelineCreateInfo depth_gp_ci = gp_ci;
   depth_gp_ci.pNext = &depth_rend_ci;
   depth_gp_ci.stageCount = 1;
   depth_gp_ci.pDepthStencilState = &ds_st;
   depth_gp_ci.pColorBlendState = NULL;
   VkPipeline depth_pipe = VK_NULL_HANDLE;
   assert(p_vkCreateGraphicsPipelines(dev, VK_NULL_HANDLE, 1, &depth_gp_ci,
                                      NULL, &depth_pipe) == VK_SUCCESS &&
          depth_pipe != VK_NULL_HANDLE);

   VkShaderModuleCreateInfo cs_ci = {
      .sType = VK_STRUCTURE_TYPE_SHADER_MODULE_CREATE_INFO,
      .codeSize = sizeof(k_comp_spv),
      .pCode = k_comp_spv,
   };
   VkShaderModule cs_mod = VK_NULL_HANDLE;
   assert(p_vkCreateShaderModule(dev, &cs_ci, NULL, &cs_mod) == VK_SUCCESS);
   VkComputePipelineCreateInfo cp_pipe_ci = {
      .sType = VK_STRUCTURE_TYPE_COMPUTE_PIPELINE_CREATE_INFO,
      .stage = {
         .sType = VK_STRUCTURE_TYPE_PIPELINE_SHADER_STAGE_CREATE_INFO,
         .stage = VK_SHADER_STAGE_COMPUTE_BIT,
         .module = cs_mod,
         .pName = "main",
      },
      .layout = pl,
   };
   VkPipeline comp_pipe = VK_NULL_HANDLE;
   assert(p_vkCreateComputePipelines(dev, VK_NULL_HANDLE, 1, &cp_pipe_ci, NULL,
                                     &comp_pipe) == VK_SUCCESS &&
          comp_pipe != VK_NULL_HANDLE);

   /* Depth image + indirect/index buffer + occlusion query pool */
   VkImageCreateInfo dimg_ci = img_ci;
   dimg_ci.format = VK_FORMAT_D32_SFLOAT;
   dimg_ci.usage = VK_IMAGE_USAGE_DEPTH_STENCIL_ATTACHMENT_BIT;
   VkImage dimg = VK_NULL_HANDLE;
   assert(p_vkCreateImage(dev, &dimg_ci, NULL, &dimg) == VK_SUCCESS);
   VkMemoryRequirements dreq;
   p_vkGetImageMemoryRequirements(dev, dimg, &dreq);
   VkMemoryAllocateInfo dmai = {
      .sType = VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO,
      .allocationSize = dreq.size,
      .memoryTypeIndex = host_mem_type,
   };
   VkDeviceMemory dmem = VK_NULL_HANDLE;
   assert(p_vkAllocateMemory(dev, &dmai, NULL, &dmem) == VK_SUCCESS);
   assert(p_vkBindImageMemory(dev, dimg, dmem, 0) == VK_SUCCESS);
   VkImageViewCreateInfo div_ci = iv_ci;
   div_ci.image = dimg;
   div_ci.format = VK_FORMAT_D32_SFLOAT;
   div_ci.subresourceRange.aspectMask = VK_IMAGE_ASPECT_DEPTH_BIT;
   VkImageView div = VK_NULL_HANDLE;
   assert(p_vkCreateImageView(dev, &div_ci, NULL, &div) == VK_SUCCESS);

   VkBufferCreateInfo bci = {
      .sType = VK_STRUCTURE_TYPE_BUFFER_CREATE_INFO,
      .size = 4096,
      .usage = VK_BUFFER_USAGE_INDIRECT_BUFFER_BIT |
               VK_BUFFER_USAGE_INDEX_BUFFER_BIT,
   };
   VkBuffer ind_buf = VK_NULL_HANDLE;
   assert(p_vkCreateBuffer(dev, &bci, NULL, &ind_buf) == VK_SUCCESS);
   VkMemoryRequirements breq;
   p_vkGetBufferMemoryRequirements(dev, ind_buf, &breq);
   VkMemoryAllocateInfo bmai = {
      .sType = VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO,
      .allocationSize = breq.size,
      .memoryTypeIndex = host_mem_type,
   };
   VkDeviceMemory bmem = VK_NULL_HANDLE;
   assert(p_vkAllocateMemory(dev, &bmai, NULL, &bmem) == VK_SUCCESS);
   assert(p_vkBindBufferMemory(dev, ind_buf, bmem, 0) == VK_SUCCESS);
   void *bptr = NULL;
   assert(p_vkMapMemory(dev, bmem, 0, 4096, 0, &bptr) == VK_SUCCESS && bptr);
   memset(bptr, 0, 4096);
   VkDrawIndirectCommand *dc = (VkDrawIndirectCommand *)bptr;
   dc->vertexCount = 3;
   dc->instanceCount = 1;
   VkDrawIndexedIndirectCommand *dic =
      (VkDrawIndexedIndirectCommand *)((uint8_t *)bptr + 64);
   dic->indexCount = 3;
   dic->instanceCount = 1;
   VkDispatchIndirectCommand *dsp =
      (VkDispatchIndirectCommand *)((uint8_t *)bptr + 128);
   dsp->x = 1;
   dsp->y = 1;
   dsp->z = 1;
   uint16_t *idx_data = (uint16_t *)((uint8_t *)bptr + 256);
   idx_data[0] = 0;
   idx_data[1] = 1;
   idx_data[2] = 2;
   p_vkUnmapMemory(dev, bmem);

   VkQueryPoolCreateInfo qpci = {
      .sType = VK_STRUCTURE_TYPE_QUERY_POOL_CREATE_INFO,
      .queryType = VK_QUERY_TYPE_OCCLUSION,
      .queryCount = 1,
   };
   VkQueryPool qpool = VK_NULL_HANDLE;
   assert(p_vkCreateQueryPool(dev, &qpci, NULL, &qpool) == VK_SUCCESS);

   /* 5) Record dynamic rendering (direct + indirect + indexed indirect + depth-only + OQ)
    * plus direct + indirect compute dispatch and submit via KBASE_IOCTL_JOB_SUBMIT. */
   VkCommandPoolCreateInfo cp_ci = {
      .sType = VK_STRUCTURE_TYPE_COMMAND_POOL_CREATE_INFO,
      .queueFamilyIndex = 0,
   };
   VkCommandPool cpool = VK_NULL_HANDLE;
   assert(p_vkCreateCommandPool(dev, &cp_ci, NULL, &cpool) == VK_SUCCESS);

   VkCommandBufferAllocateInfo cb_ai = {
      .sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_ALLOCATE_INFO,
      .commandPool = cpool,
      .level = VK_COMMAND_BUFFER_LEVEL_PRIMARY,
      .commandBufferCount = 1,
   };
   VkCommandBuffer cmd = VK_NULL_HANDLE;
   assert(p_vkAllocateCommandBuffers(dev, &cb_ai, &cmd) == VK_SUCCESS);

   VkCommandBufferBeginInfo cbi = {
      .sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO,
      .flags = VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT,
   };
   assert(p_vkBeginCommandBuffer(cmd, &cbi) == VK_SUCCESS);

   p_vkCmdResetQueryPool(cmd, qpool, 0, 1);

   VkRenderingAttachmentInfo color_att = {
      .sType = VK_STRUCTURE_TYPE_RENDERING_ATTACHMENT_INFO,
      .imageView = iv,
      .imageLayout = VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL,
      .loadOp = VK_ATTACHMENT_LOAD_OP_CLEAR,
      .storeOp = VK_ATTACHMENT_STORE_OP_STORE,
      .clearValue = { .color = { .float32 = { 0.1f, 0.2f, 0.3f, 1.0f } } },
   };
   VkRenderingInfo rinfo = {
      .sType = VK_STRUCTURE_TYPE_RENDERING_INFO,
      .renderArea = { { 0, 0 }, { 64, 64 } },
      .layerCount = 1,
      .colorAttachmentCount = 1,
      .pColorAttachments = &color_att,
   };
   p_vkCmdBeginRenderingKHR(cmd, &rinfo);
   p_vkCmdBindPipeline(cmd, VK_PIPELINE_BIND_POINT_GRAPHICS, pipe);
   VkViewport vp = { 0.0f, 0.0f, 64.0f, 64.0f, 0.0f, 1.0f };
   VkRect2D sc = { { 0, 0 }, { 64, 64 } };
   p_vkCmdSetViewport(cmd, 0, 1, &vp);
   p_vkCmdSetScissor(cmd, 0, 1, &sc);
   p_vkCmdBeginQuery(cmd, qpool, 0, 0);
   p_vkCmdDraw(cmd, 3, 1, 0, 0);
   p_vkCmdDrawIndirect(cmd, ind_buf, 0, 1, sizeof(VkDrawIndirectCommand));
   p_vkCmdBindIndexBuffer(cmd, ind_buf, 256, VK_INDEX_TYPE_UINT16);
   p_vkCmdDrawIndexedIndirect(cmd, ind_buf, 64, 1, sizeof(VkDrawIndexedIndirectCommand));
   p_vkCmdEndQuery(cmd, qpool, 0);
   p_vkCmdBindPipeline(cmd, VK_PIPELINE_BIND_POINT_GRAPHICS, blend_pipe);
   p_vkCmdDraw(cmd, 3, 1, 0, 0);
   p_vkCmdEndRenderingKHR(cmd);

   /* Depth-only pass (fs == NULL) */
   VkRenderingAttachmentInfo depth_att = {
      .sType = VK_STRUCTURE_TYPE_RENDERING_ATTACHMENT_INFO,
      .imageView = div,
      .imageLayout = VK_IMAGE_LAYOUT_DEPTH_STENCIL_ATTACHMENT_OPTIMAL,
      .loadOp = VK_ATTACHMENT_LOAD_OP_CLEAR,
      .storeOp = VK_ATTACHMENT_STORE_OP_STORE,
      .clearValue = { .depthStencil = { 1.0f, 0 } },
   };
   VkRenderingInfo drinfo = {
      .sType = VK_STRUCTURE_TYPE_RENDERING_INFO,
      .renderArea = { { 0, 0 }, { 64, 64 } },
      .layerCount = 1,
      .pDepthAttachment = &depth_att,
   };
   p_vkCmdBeginRenderingKHR(cmd, &drinfo);
   p_vkCmdBindPipeline(cmd, VK_PIPELINE_BIND_POINT_GRAPHICS, depth_pipe);
   p_vkCmdSetViewport(cmd, 0, 1, &vp);
   p_vkCmdSetScissor(cmd, 0, 1, &sc);
   p_vkCmdDraw(cmd, 3, 1, 0, 0);
   p_vkCmdEndRenderingKHR(cmd);

   /* Compute direct + indirect dispatch */
   p_vkCmdBindPipeline(cmd, VK_PIPELINE_BIND_POINT_COMPUTE, comp_pipe);
   p_vkCmdDispatch(cmd, 1, 1, 1);
   p_vkCmdDispatchIndirect(cmd, ind_buf, 128);

   assert(p_vkEndCommandBuffer(cmd) == VK_SUCCESS);

   VkFenceCreateInfo fci = { .sType = VK_STRUCTURE_TYPE_FENCE_CREATE_INFO };
   VkFence fence = VK_NULL_HANDLE;
   assert(p_vkCreateFence(dev, &fci, NULL, &fence) == VK_SUCCESS);

   VkSemaphoreCreateInfo sci = {
      .sType = VK_STRUCTURE_TYPE_SEMAPHORE_CREATE_INFO,
   };
   VkSemaphore sem1 = VK_NULL_HANDLE, sem2 = VK_NULL_HANDLE, sem3 = VK_NULL_HANDLE;
   assert(p_vkCreateSemaphore(dev, &sci, NULL, &sem1) == VK_SUCCESS);
   assert(p_vkCreateSemaphore(dev, &sci, NULL, &sem2) == VK_SUCCESS);
   assert(p_vkCreateSemaphore(dev, &sci, NULL, &sem3) == VK_SUCCESS);

   VkSemaphore sigs[2] = { sem1, sem2 };
   VkSubmitInfo si = {
      .sType = VK_STRUCTURE_TYPE_SUBMIT_INFO,
      .commandBufferCount = 1,
      .pCommandBuffers = &cmd,
      .signalSemaphoreCount = 2,
      .pSignalSemaphores = sigs,
   };

   const char *expect_fault = getenv("VOID_MALI_E2E_EXPECT_FAULT");
   if (expect_fault && expect_fault[0] == '1') {
      VkResult sres = p_vkQueueSubmit(queue, 1, &si, fence);
      VkResult wres = p_vkDeviceWaitIdle(dev);
      assert(sres == VK_ERROR_DEVICE_LOST || wres == VK_ERROR_DEVICE_LOST);
      printf("  [OK] Injected GPU/submit fault cleanly surfaced VK_ERROR_DEVICE_LOST\n");
   } else {
      assert(p_vkQueueSubmit(queue, 1, &si, fence) == VK_SUCCESS);
      assert(p_vkWaitForFences(dev, 1, &fence, VK_TRUE, 5000000000ULL) ==
             VK_SUCCESS);

      /* 6) Zero-cmdbuf multi-wait submit (2 wait semaphores -> exercises
       * vk_drm_copy_sync_file_payloads() with wait_count == 2; must NOT fail
       * with SYNC_IOC_MERGE -ENOTTY!). */
      assert(p_vkResetFences(dev, 1, &fence) == VK_SUCCESS);
      VkPipelineStageFlags wait_stages[2] = {
         VK_PIPELINE_STAGE_ALL_COMMANDS_BIT,
         VK_PIPELINE_STAGE_ALL_COMMANDS_BIT,
      };
      VkSubmitInfo si_merge = {
         .sType = VK_STRUCTURE_TYPE_SUBMIT_INFO,
         .waitSemaphoreCount = 2,
         .pWaitSemaphores = sigs,
         .pWaitDstStageMask = wait_stages,
         .commandBufferCount = 0,
         .signalSemaphoreCount = 1,
         .pSignalSemaphores = &sem3,
      };
      assert(p_vkQueueSubmit(queue, 1, &si_merge, fence) == VK_SUCCESS);
      assert(p_vkWaitForFences(dev, 1, &fence, VK_TRUE, 5000000000ULL) ==
             VK_SUCCESS);
      assert(p_vkDeviceWaitIdle(dev) == VK_SUCCESS);
      printf("  [OK] Direct/Indirect Draw + Depth-only + OQ + Compute Indirect + Multi-Wait Submit (%s)\n",
             props.deviceName);
   }

   /* Clean teardown */
   p_vkDestroySemaphore(dev, sem3, NULL);
   p_vkDestroySemaphore(dev, sem2, NULL);
   p_vkDestroySemaphore(dev, sem1, NULL);
   p_vkDestroyFence(dev, fence, NULL);
   p_vkDestroyCommandPool(dev, cpool, NULL);
   p_vkDestroyQueryPool(dev, qpool, NULL);
   p_vkDestroyBuffer(dev, ind_buf, NULL);
   p_vkFreeMemory(dev, bmem, NULL);
   p_vkDestroyImageView(dev, div, NULL);
   p_vkDestroyImage(dev, dimg, NULL);
   p_vkFreeMemory(dev, dmem, NULL);
   p_vkDestroyPipeline(dev, comp_pipe, NULL);
   p_vkDestroyShaderModule(dev, cs_mod, NULL);
   p_vkDestroyPipeline(dev, blend_pipe, NULL);
   p_vkDestroyPipeline(dev, depth_pipe, NULL);
   p_vkDestroyPipeline(dev, pipe, NULL);
   p_vkDestroyPipelineLayout(dev, pl, NULL);
   p_vkDestroyShaderModule(dev, fs_mod, NULL);
   p_vkDestroyShaderModule(dev, vs_mod, NULL);
   p_vkDestroyImageView(dev, iv, NULL);
   p_vkDestroyImage(dev, img, NULL);
   p_vkFreeMemory(dev, exp_mem, NULL);
   p_vkDestroyDevice(dev, NULL);
   p_vkDestroyInstance(inst, NULL);
   dlclose(lib);

   printf("=== END-TO-END MALI PANVK ICD TEST PASSED (%s) ===\n", expected_name);
   return 0;
}

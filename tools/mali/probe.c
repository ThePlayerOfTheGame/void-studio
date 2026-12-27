/* Run in an isolated process with only the bundled PanVK ICD selected.
 * Exercise the guest loader and the X11/swapchain extensions before Wine.
 * Accepts only supported integrated ARM Mali-G76 (Bifrost v7), Mali-G52 /
 * Mali-G52 r1 (Bifrost v7), Mali-G57 (Valhall v9), or Mali-G68 (Valhall v9)
 * devices. Only the explicit debug export --selftest submits GPU work. */
#include <stdbool.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <vulkan/vulkan.h>
#include "selftest.h"

static bool is_supported_mali_device(const VkPhysicalDeviceProperties *props) {
    if (props->vendorID != 0x13b5 ||
        props->deviceType != VK_PHYSICAL_DEVICE_TYPE_INTEGRATED_GPU)
        return false;

    uint32_t arch_major = (props->deviceID >> 28) & 0xFU;
    uint32_t arch_minor = (props->deviceID >> 24) & 0xFU;
    uint32_t prod_major = (props->deviceID >> 16) & 0xFU;

    bool is_g76 =
        arch_major == 7 && arch_minor == 2 && prod_major == 1 &&
        strncmp(props->deviceName, "Mali-G76", 8) == 0 &&
        (props->deviceName[8] == '\0' || props->deviceName[8] == ' ');
    bool is_g52 =
        arch_major == 7 && (arch_minor == 2 || arch_minor == 4) &&
        prod_major == 2 &&
        strncmp(props->deviceName, "Mali-G52", 8) == 0 &&
        (props->deviceName[8] == '\0' || props->deviceName[8] == ' ');
    bool is_g57 =
        arch_major == 9 && arch_minor == 0 &&
        (prod_major == 1 || prod_major == 3) &&
        strncmp(props->deviceName, "Mali-G57", 8) == 0 &&
        (props->deviceName[8] == '\0' || props->deviceName[8] == ' ');
    bool is_g68 =
        arch_major == 9 && arch_minor == 2 && prod_major == 4 &&
        strncmp(props->deviceName, "Mali-G68", 8) == 0 &&
        (props->deviceName[8] == '\0' || props->deviceName[8] == ' ');

    return is_g76 || is_g52 || is_g57 || is_g68;
}

int main(int argc, char **argv) {
    VkApplicationInfo app = {.sType = VK_STRUCTURE_TYPE_APPLICATION_INFO,
                             .apiVersion = VK_API_VERSION_1_1};
    const char *extensions[] = {"VK_KHR_surface", "VK_KHR_xlib_surface"};
    VkInstanceCreateInfo info = {
        .sType = VK_STRUCTURE_TYPE_INSTANCE_CREATE_INFO, .pApplicationInfo = &app,
        .enabledExtensionCount = 2, .ppEnabledExtensionNames = extensions,
    };
    VkInstance instance;
    if (vkCreateInstance(&info, NULL, &instance) != VK_SUCCESS)
        return 10;
    int status = 11;
    uint32_t count = 1;
    VkPhysicalDevice gpu;
    VkResult result = vkEnumeratePhysicalDevices(instance, &count, &gpu);
    if (getenv("SD_PANVK_PROBE")) {
        dprintf(3, "enumerate %d\n", result);
        if (result == VK_SUCCESS || result == VK_INCOMPLETE)
            dprintf(3, "count %u\n", count);
    }
    if (result != VK_SUCCESS || count != 1)
        goto done;
    VkPhysicalDeviceProperties props;
    vkGetPhysicalDeviceProperties(gpu, &props);
    status = 12;
    if (!is_supported_mali_device(&props))
        goto done;
    if (argc == 2 && !strcmp(argv[1], "--identify")) {
        status = 0;
        goto done;
    }
    float priority = 1;
    VkDeviceQueueCreateInfo queue = {
        .sType = VK_STRUCTURE_TYPE_DEVICE_QUEUE_CREATE_INFO,
        .queueCount = 1, .pQueuePriorities = &priority,
    };
    const char *swapchain = "VK_KHR_swapchain";
    VkDeviceCreateInfo device_info = {
        .sType = VK_STRUCTURE_TYPE_DEVICE_CREATE_INFO,
        .queueCreateInfoCount = 1, .pQueueCreateInfos = &queue,
        .enabledExtensionCount = 1, .ppEnabledExtensionNames = &swapchain,
    };
    VkDevice device;
    status = 13;
    if (vkCreateDevice(gpu, &device_info, NULL, &device) == VK_SUCCESS) {
        if (argc == 2 && !strcmp(argv[1], "--selftest")) selftest(gpu, device);
        vkDestroyDevice(device, NULL);
        status = 0;
    }
done:
    vkDestroyInstance(instance, NULL);
    return status;
}

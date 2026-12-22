/*
 * Loads the Vulkan driver chosen in the launcher (through libadrenotools) and hands
 * it to Zink, which accepts a ready-made libvulkan handle in VULKAN_PTR.
 */
#include <adrenotools/driver.h>
#include <dlfcn.h>
#include <inttypes.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#define VK_NO_PROTOTYPES
#include <vulkan/vulkan.h>

#include "shim.h"

static void *vulkan; /* the custom driver, if one is used */

bool shim_setup_vulkan(void) {
    const char *native_dir = getenv("NECESSE_NATIVE_DIR");
    const char *driver_dir = getenv("NECESSE_DRIVER_DIR");
    const char *driver_name = getenv("NECESSE_DRIVER_NAME");
    if (!native_dir) return false;

    if (!driver_dir || !driver_name || !*driver_dir) {
        LOGI("Vulkan: system driver");
        return true;
    }

    char hooks[1024];
    snprintf(hooks, sizeof(hooks), "%s/", native_dir);
    void *custom_vulkan = adrenotools_open_libvulkan(RTLD_NOW, ADRENOTOOLS_DRIVER_CUSTOM, NULL, hooks,
                                               driver_dir, driver_name, NULL, NULL);
    if (!custom_vulkan) {
        LOGE("custom driver %s%s failed to load: %s", driver_dir, driver_name, dlerror());
        return false;
    }

    vulkan = custom_vulkan;
    char pointer[32];
    snprintf(pointer, sizeof(pointer), "%" PRIxPTR, (uintptr_t) custom_vulkan);
    setenv("VULKAN_PTR", pointer, 1);
    LOGI("Vulkan: custom driver %s%s", driver_dir, driver_name);
    return true;
}

void shim_report_vulkan(void) {
    /* Required by zink_device_info.py and zink_screen.c in Mesa 23.0, and the Vulkan version that includes each. */
    static const struct { const char *name; uint32_t core; } needed[] = {
            {"VK_KHR_maintenance1", VK_API_VERSION_1_1},
            {"VK_KHR_descriptor_update_template", VK_API_VERSION_1_1},
            {"VK_KHR_create_renderpass2", VK_API_VERSION_1_2},
            {"VK_KHR_imageless_framebuffer", VK_API_VERSION_1_2},
            {"VK_KHR_timeline_semaphore", VK_API_VERSION_1_2},
    };
    void *library = vulkan ? vulkan : dlopen("libvulkan.so", RTLD_NOW);
    PFN_vkGetInstanceProcAddr get = library ? (PFN_vkGetInstanceProcAddr) dlsym(library, "vkGetInstanceProcAddr") : NULL;
    if (!get) {
        LOGE("Vulkan: no usable libvulkan.so");
        return;
    }
    uint32_t loader = VK_API_VERSION_1_0;
    PFN_vkEnumerateInstanceVersion version = (PFN_vkEnumerateInstanceVersion) get(NULL, "vkEnumerateInstanceVersion");
    if (version) version(&loader);
    PFN_vkCreateInstance create = (PFN_vkCreateInstance) get(NULL, "vkCreateInstance");
    VkApplicationInfo app = {.sType = VK_STRUCTURE_TYPE_APPLICATION_INFO, .apiVersion = loader};
    VkInstanceCreateInfo info = {.sType = VK_STRUCTURE_TYPE_INSTANCE_CREATE_INFO, .pApplicationInfo = &app};
    VkInstance instance;
    VkResult result = create ? create(&info, NULL, &instance) : VK_ERROR_INITIALIZATION_FAILED;
    if (result != VK_SUCCESS) {
        LOGE("Vulkan: vkCreateInstance failed (%d)", result);
        return;
    }
    PFN_vkEnumeratePhysicalDevices devices = (PFN_vkEnumeratePhysicalDevices) get(instance, "vkEnumeratePhysicalDevices");
    PFN_vkGetPhysicalDeviceProperties properties =
            (PFN_vkGetPhysicalDeviceProperties) get(instance, "vkGetPhysicalDeviceProperties");
    PFN_vkEnumerateDeviceExtensionProperties extensions =
            (PFN_vkEnumerateDeviceExtensionProperties) get(instance, "vkEnumerateDeviceExtensionProperties");
    PFN_vkDestroyInstance destroy = (PFN_vkDestroyInstance) get(instance, "vkDestroyInstance");
    VkPhysicalDevice device;
    uint32_t count = 1;
    result = devices(instance, &count, &device);
    if ((result == VK_SUCCESS || result == VK_INCOMPLETE) && count > 0) {
        VkPhysicalDeviceProperties p;
        properties(device, &p);
        LOGI("Vulkan: %s, device %u.%u.%u, loader %u.%u", p.deviceName, VK_API_VERSION_MAJOR(p.apiVersion),
             VK_API_VERSION_MINOR(p.apiVersion), VK_API_VERSION_PATCH(p.apiVersion),
             VK_API_VERSION_MAJOR(loader), VK_API_VERSION_MINOR(loader));
        uint32_t usable = p.apiVersion < loader ? p.apiVersion : loader;
        uint32_t total = 0;
        extensions(device, NULL, &total, NULL);
        VkExtensionProperties *list = calloc(total ? total : 1, sizeof *list);
        if (list) {
            extensions(device, NULL, &total, list);
            for (size_t i = 0; i < sizeof needed / sizeof *needed; i++) {
                bool found = usable >= needed[i].core;
                for (uint32_t j = 0; j < total && !found; j++) found = !strcmp(list[j].extensionName, needed[i].name);
                if (!found) LOGE("Vulkan: Zink needs %s, which this driver lacks", needed[i].name);
            }
            free(list);
        }
    } else {
        LOGE("Vulkan: no device (%d)", result);
    }
    destroy(instance, NULL);
}

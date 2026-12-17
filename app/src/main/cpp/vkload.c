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

#include "shim.h"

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

    char pointer[32];
    snprintf(pointer, sizeof(pointer), "%" PRIxPTR, (uintptr_t) custom_vulkan);
    setenv("VULKAN_PTR", pointer, 1);
    LOGI("Vulkan: custom driver %s%s", driver_dir, driver_name);
    return true;
}

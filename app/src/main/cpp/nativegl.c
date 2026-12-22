/*
 * Native OpenGL: the device's own desktop OpenGL driver instead of Zink. Only NVIDIA Tegra drivers have one.
 *
 * Android's libEGL works for displays, surfaces and contexts, but not for looking up functions: its
 * eglGetProcAddress has 256 slots for everything outside OpenGL ES, and desktop OpenGL needs far more. So the
 * functions come from the vendor's EGL library, which Android has already loaded into a namespace that apps
 * cannot reach without linkernsbypass.
 */
#include <dlfcn.h>
#include <link.h>
#include <stdbool.h>
#include <stdlib.h>
#include <string.h>

#include <android_linker_ns.h>

#include "shim.h"

bool shim_native_gl(void) {
    const char *value = getenv("NECESSE_NATIVE_GL");
    return value && *value == '1';
}

/* Finds .../egl/libEGL_<vendor>.so (or the combined libGLES_<vendor>.so) among the loaded libraries. */
static int find_driver(struct dl_phdr_info *info, size_t size, void *out) {
    (void) size;
    const char *path = info->dlpi_name;
    const char *name = path ? strstr(path, "/egl/lib") : NULL;
    if (!name) return 0;
    name += strlen("/egl/lib");
    if (strncmp(name, "EGL", 3) != 0 && strncmp(name, "GLES_", 5) != 0) return 0;
    strlcpy(out, path, 512);
    return 1;
}

void *shim_driver_get_proc_address(void) {
    char path[512] = "";
    dl_iterate_phdr(find_driver, path);
    if (!*path) {
        LOGE("native OpenGL: no vendor EGL library is loaded");
        return NULL;
    }
    if (!linkernsbypass_load_status()) {
        LOGE("native OpenGL: linker namespaces are not accessible");
        return NULL;
    }
    static const char *const namespaces[] = {"sphal", "vendor", "default"};
    for (size_t i = 0; i < sizeof namespaces / sizeof *namespaces; i++) {
        struct android_namespace_t *ns = android_get_exported_namespace(namespaces[i]);
        void *driver = ns ? linkernsbypass_namespace_dlopen(path, RTLD_NOW | RTLD_LOCAL, ns) : NULL;
        void *function = driver ? dlsym(driver, "eglGetProcAddress") : NULL;
        if (function) {
            LOGI("native OpenGL: functions from %s", path);
            return function;
        }
    }
    LOGE("native OpenGL: cannot open %s", path);
    return NULL;
}

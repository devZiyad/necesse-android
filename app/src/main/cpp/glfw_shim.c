/*
 * A GLFW 3.4 implementation for a single Android ANativeWindow.
 *
 * The game's unmodified lwjgl-glfw jar loads this library in place of the desktop
 * libglfw.so. OpenGL contexts are created through Mesa's EGL (Zink) or, if the launcher
 * says so, the device's own (nativegl.c). Input arrives from the Android activity
 * through shim_push_event().
 */
#define _GLFW_BUILD_DLL
#define GLFW_INCLUDE_NONE
#include <GLFW/glfw3.h>

#include <EGL/egl.h>
#include <EGL/eglext.h>
#include <dlfcn.h>
#include <errno.h>
#include <pthread.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <time.h>
#include <unistd.h>

#include "shim.h"

#define EVENT_CAPACITY 1024
#define MAX_WINDOWS 8

struct GLFWmonitor {
    void *user;
};

struct GLFWcursor {
    unsigned char *pixels;
    int width, height, xhot, yhot;
};

struct GLFWwindow {
    EGLContext context;
    EGLSurface surface;
    EGLConfig config;
    bool surface_is_window;
    bool needs_default_framebuffer; /* first made current without a surface */
    bool was_current;
    ANativeWindow *native; /* reference held while surface_is_window */
    int surface_generation;
    int swap_interval;

    bool visible, should_close;
    char *title;
    void *user;
    int cursor_mode;
    bool sticky_keys, sticky_mouse;
    int lock_key_mods, raw_motion;
    int hint_resizable, hint_decorated, hint_major, hint_minor, hint_profile, hint_floating;
    double cursor_x, cursor_y;
    unsigned char keys[GLFW_KEY_LAST + 1];
    unsigned char mouse[GLFW_MOUSE_BUTTON_LAST + 1];
    int last_width, last_height;

    GLFWwindowposfun pos_cb;
    GLFWwindowsizefun size_cb;
    GLFWwindowclosefun close_cb;
    GLFWwindowrefreshfun refresh_cb;
    GLFWwindowfocusfun focus_cb;
    GLFWwindowiconifyfun iconify_cb;
    GLFWwindowmaximizefun maximize_cb;
    GLFWframebuffersizefun framebuffer_cb;
    GLFWwindowcontentscalefun scale_cb;
    GLFWkeyfun key_cb;
    GLFWcharfun char_cb;
    GLFWcharmodsfun charmods_cb;
    GLFWmousebuttonfun mouse_cb;
    GLFWcursorposfun cursorpos_cb;
    GLFWcursorenterfun cursorenter_cb;
    GLFWscrollfun scroll_cb;
    GLFWdropfun drop_cb;
};

/* EGL entry points resolved at glfwInit. */
static struct {
    EGLDisplay (*GetDisplay)(EGLNativeDisplayType);
    EGLBoolean (*Initialize)(EGLDisplay, EGLint *, EGLint *);
    EGLBoolean (*Terminate)(EGLDisplay);
    EGLBoolean (*BindAPI)(EGLenum);
    EGLBoolean (*ChooseConfig)(EGLDisplay, const EGLint *, EGLConfig *, EGLint, EGLint *);
    EGLBoolean (*GetConfigAttrib)(EGLDisplay, EGLConfig, EGLint, EGLint *);
    EGLContext (*CreateContext)(EGLDisplay, EGLConfig, EGLContext, const EGLint *);
    EGLBoolean (*DestroyContext)(EGLDisplay, EGLContext);
    EGLSurface (*CreateWindowSurface)(EGLDisplay, EGLConfig, EGLNativeWindowType, const EGLint *);
    EGLSurface (*CreatePbufferSurface)(EGLDisplay, EGLConfig, const EGLint *);
    EGLBoolean (*DestroySurface)(EGLDisplay, EGLSurface);
    EGLBoolean (*MakeCurrent)(EGLDisplay, EGLSurface, EGLSurface, EGLContext);
    EGLBoolean (*SwapBuffers)(EGLDisplay, EGLSurface);
    EGLBoolean (*SwapInterval)(EGLDisplay, EGLint);
    EGLint (*GetError)(void);
    const char *(*QueryString)(EGLDisplay, EGLint);
    __eglMustCastToProperFunctionPointerType (*GetProcAddress)(const char *);
} egl;

static pthread_mutex_t lock = PTHREAD_MUTEX_INITIALIZER;
static pthread_cond_t window_released = PTHREAD_COND_INITIALIZER;
static pthread_cond_t events_available = PTHREAD_COND_INITIALIZER;

/* Guarded by lock. */
static ANativeWindow *current_native;
static int native_generation = 1;
static int surface_width = 1280, surface_height = 720;
static bool app_paused; /* the activity is not visible */
static int native_users; /* window surfaces still alive on any ANativeWindow */
static shim_event events[EVENT_CAPACITY];
static int event_head, event_count;
static GLFWgamepadstate pad;
static unsigned char pad_hat;
static bool pad_present;
static int cursor_serial;
static GLFWcursor *active_cursor;
static int shared_cursor_mode = GLFW_CURSOR_NORMAL;
static double shared_cursor_x, shared_cursor_y;

static bool initialized;
static EGLDisplay display = EGL_NO_DISPLAY;
static struct GLFWmonitor monitor;
static GLFWwindow *windows[MAX_WINDOWS];
static GLFWwindow *screen_owner;
static __thread GLFWwindow *current_window;
static GLFWvidmode video_mode = {1280, 720, 8, 8, 8, 60};
static float display_dpi = 320.0f;
static struct timespec time_base;
static double time_offset;
static char *clipboard_cache;

static GLFWerrorfun error_cb;
static GLFWmonitorfun monitor_cb;
static GLFWjoystickfun joystick_cb;
static __thread int last_error;
static __thread char last_error_text[256];

/* Window hints. */
static struct {
    int visible, resizable, decorated, floating, major, minor, profile;
    int depth, stencil, samples, alpha;
} hints;

static void report(int code, const char *fmt, ...) {
    va_list args;
    va_start(args, fmt);
    vsnprintf(last_error_text, sizeof(last_error_text), fmt, args);
    va_end(args);
    last_error = code;
    LOGE("GLFW error 0x%x: %s", code, last_error_text);
    if (error_cb) error_cb(code, last_error_text);
}

/* ------------------------------------------------------------------ Android side */

void shim_push_event(const shim_event *ev) {
    pthread_mutex_lock(&lock);
    /* Collapse consecutive motion so a slow frame cannot overflow the queue. */
    if (ev->type == EV_CURSOR_POS && event_count > 0) {
        shim_event *last = &events[(event_head + event_count - 1) % EVENT_CAPACITY];
        if (last->type == EV_CURSOR_POS) {
            *last = *ev;
            pthread_cond_signal(&events_available);
            pthread_mutex_unlock(&lock);
            return;
        }
    }
    if (ev->type == EV_CURSOR_POS) {
        shared_cursor_x = ev->x;
        shared_cursor_y = ev->y;
    }
    if (event_count < EVENT_CAPACITY) {
        events[(event_head + event_count) % EVENT_CAPACITY] = *ev;
        event_count++;
    } else {
        /* Drop the oldest rather than a key release. */
        event_head = (event_head + 1) % EVENT_CAPACITY;
        events[(event_head + event_count - 1) % EVENT_CAPACITY] = *ev;
    }
    pthread_cond_signal(&events_available);
    pthread_mutex_unlock(&lock);
}

void shim_set_window(ANativeWindow *window) {
    pthread_mutex_lock(&lock);
    ANativeWindow *old = current_native;
    current_native = window;
    if (window) {
        ANativeWindow_acquire(window);
        surface_width = ANativeWindow_getWidth(window);
        surface_height = ANativeWindow_getHeight(window);
    }
    native_generation++;
    if (!window) {
        /* surfaceDestroyed must not return while the renderer still draws into it. */
        struct timespec until;
        clock_gettime(CLOCK_REALTIME, &until);
        until.tv_sec += 2;
        while (native_users > 0) {
            if (pthread_cond_timedwait(&window_released, &lock, &until) == ETIMEDOUT) break;
        }
    }
    pthread_cond_signal(&events_available);
    pthread_mutex_unlock(&lock);
    if (old) ANativeWindow_release(old);
}

void shim_resize(int width, int height) {
    pthread_mutex_lock(&lock);
    surface_width = width;
    surface_height = height;
    pthread_mutex_unlock(&lock);
}

void shim_set_paused(bool paused) {
    pthread_mutex_lock(&lock);
    app_paused = paused;
    pthread_mutex_unlock(&lock);
}

void shim_set_display(int refresh_rate, float dpi) {
    pthread_mutex_lock(&lock);
    video_mode.refreshRate = refresh_rate;
    display_dpi = dpi;
    pthread_mutex_unlock(&lock);
}

void shim_gamepad_state(const float *axes, const unsigned char *buttons, unsigned char hat) {
    pthread_mutex_lock(&lock);
    memcpy(pad.axes, axes, sizeof(pad.axes));
    memcpy(pad.buttons, buttons, sizeof(pad.buttons));
    pad_hat = hat;
    pthread_mutex_unlock(&lock);
}

void shim_gamepad_connected(bool connected, const char *name) {
    pthread_mutex_lock(&lock);
    bool changed = pad_present != connected;
    pad_present = connected;
    LOGI("gamepad %s: %s", connected ? "connected" : "disconnected", name ? name : "");
    if (!connected) {
        memset(&pad, 0, sizeof(pad));
        pad_hat = 0;
    }
    pthread_mutex_unlock(&lock);
    if (changed) {
        shim_event ev = {.type = EV_GAMEPAD_CONNECTION, .a = connected};
        shim_push_event(&ev);
    }
}

int shim_cursor_serial(void) {
    pthread_mutex_lock(&lock);
    int serial = cursor_serial;
    pthread_mutex_unlock(&lock);
    return serial;
}

int shim_cursor_mode(void) {
    pthread_mutex_lock(&lock);
    int mode = shared_cursor_mode;
    pthread_mutex_unlock(&lock);
    return mode;
}

bool shim_cursor_position(double *x, double *y) {
    pthread_mutex_lock(&lock);
    *x = shared_cursor_x;
    *y = shared_cursor_y;
    pthread_mutex_unlock(&lock);
    return true;
}

unsigned char *shim_cursor_image(int *width, int *height, int *xhot, int *yhot) {
    unsigned char *copy = NULL;
    pthread_mutex_lock(&lock);
    if (active_cursor && active_cursor->pixels) {
        size_t size = (size_t) active_cursor->width * active_cursor->height * 4;
        copy = malloc(size);
        if (copy) {
            memcpy(copy, active_cursor->pixels, size);
            *width = active_cursor->width;
            *height = active_cursor->height;
            *xhot = active_cursor->xhot;
            *yhot = active_cursor->yhot;
        }
    }
    pthread_mutex_unlock(&lock);
    return copy;
}

/* ------------------------------------------------------------------ EGL helpers */

static bool load_egl(void) {
    const char *path = getenv("NECESSE_EGL");
    void *handle = dlopen(path ? path : "libEGL_mesa.so", RTLD_NOW | RTLD_GLOBAL);
    if (!handle) {
        report(GLFW_API_UNAVAILABLE, "cannot load EGL: %s", dlerror());
        return false;
    }
#define LOAD(name) \
    do { \
        *(void **) &egl.name = dlsym(handle, "egl" #name); \
        if (!egl.name) { report(GLFW_API_UNAVAILABLE, "missing egl" #name); return false; } \
    } while (0)
    LOAD(GetDisplay); LOAD(Initialize); LOAD(Terminate); LOAD(BindAPI); LOAD(ChooseConfig);
    LOAD(GetConfigAttrib); LOAD(CreateContext); LOAD(DestroyContext); LOAD(CreateWindowSurface);
    LOAD(CreatePbufferSurface); LOAD(DestroySurface); LOAD(MakeCurrent); LOAD(SwapBuffers);
    LOAD(SwapInterval); LOAD(GetError); LOAD(GetProcAddress);
    LOAD(QueryString);
#undef LOAD
    return true;
}

static EGLConfig choose_config(void) {
    EGLint attribs[] = {
            EGL_RENDERABLE_TYPE, EGL_OPENGL_BIT,
            EGL_SURFACE_TYPE, EGL_WINDOW_BIT | EGL_PBUFFER_BIT,
            EGL_RED_SIZE, 8, EGL_GREEN_SIZE, 8, EGL_BLUE_SIZE, 8,
            EGL_DEPTH_SIZE, hints.depth > 0 ? hints.depth : 0,
            EGL_STENCIL_SIZE, hints.stencil > 0 ? hints.stencil : 0,
            EGL_NONE
    };
    EGLConfig configs[128];
    EGLint count = 0;
    if (!egl.ChooseConfig(display, attribs, configs, 128, &count) || count == 0) {
        attribs[3] = EGL_WINDOW_BIT;
        if (!egl.ChooseConfig(display, attribs, configs, 128, &count) || count == 0) return NULL;
    }
    /* Prefer an opaque RGBX window so stray framebuffer alpha is not composited. */
    for (int i = 0; i < count; i++) {
        EGLint visual = 0, samples = 0;
        egl.GetConfigAttrib(display, configs[i], EGL_NATIVE_VISUAL_ID, &visual);
        egl.GetConfigAttrib(display, configs[i], EGL_SAMPLES, &samples);
        if (visual == WINDOW_FORMAT_RGBX_8888 && samples <= 1) return configs[i];
    }
    /* The first config may have more than 8 bits per channel, or multisampling. */
    for (int i = 0; i < count; i++) {
        EGLint visual = 0, samples = 0;
        egl.GetConfigAttrib(display, configs[i], EGL_NATIVE_VISUAL_ID, &visual);
        egl.GetConfigAttrib(display, configs[i], EGL_SAMPLES, &samples);
        if (visual == WINDOW_FORMAT_RGBA_8888 && samples <= 1) return configs[i];
    }
    return configs[0];
}

/* Destroys w's window surface and drops the ANativeWindow reference. */
static void release_native_surface(GLFWwindow *w) {
    if (!w->surface_is_window) return;
    if (current_window == w) egl.MakeCurrent(display, EGL_NO_SURFACE, EGL_NO_SURFACE, EGL_NO_CONTEXT);
    egl.DestroySurface(display, w->surface);
    w->surface = EGL_NO_SURFACE;
    w->surface_is_window = false;
    ANativeWindow *native = w->native;
    w->native = NULL;
    pthread_mutex_lock(&lock);
    native_users--;
    pthread_cond_broadcast(&window_released);
    pthread_mutex_unlock(&lock);
    ANativeWindow_release(native);
}

/* Gives the on-screen window a surface matching the current ANativeWindow. */
static bool update_surface(GLFWwindow *w) {
    pthread_mutex_lock(&lock);
    int generation = native_generation;
    ANativeWindow *native = screen_owner == w ? current_native : NULL;
    bool stale = w->surface_generation != generation ||
                 (screen_owner == w && native && !w->surface_is_window) ||
                 (screen_owner != w && w->surface_is_window);
    if (stale && native) ANativeWindow_acquire(native);
    pthread_mutex_unlock(&lock);
    if (!stale) return false;

    release_native_surface(w);
    w->surface_generation = generation;
    if (native) {
        if (w->surface != EGL_NO_SURFACE) {
            if (current_window == w) egl.MakeCurrent(display, EGL_NO_SURFACE, EGL_NO_SURFACE, EGL_NO_CONTEXT);
            egl.DestroySurface(display, w->surface);
            w->surface = EGL_NO_SURFACE;
        }
        EGLint format = 0;
        egl.GetConfigAttrib(display, w->config, EGL_NATIVE_VISUAL_ID, &format);
        ANativeWindow_setBuffersGeometry(native, 0, 0, format);
        EGLSurface surface = egl.CreateWindowSurface(display, w->config, (EGLNativeWindowType) native, NULL);
        if (surface != EGL_NO_SURFACE) {
            w->surface = surface;
            w->surface_is_window = true;
            w->native = native;
            pthread_mutex_lock(&lock);
            native_users++;
            pthread_mutex_unlock(&lock);
            LOGI("window surface created (%dx%d)", surface_width, surface_height);
        } else {
            LOGE("eglCreateWindowSurface failed: 0x%x", egl.GetError());
            ANativeWindow_release(native);
        }
    }
    return true;
}

/* Binds w's context. Hidden and backgrounded windows are bound with no surface: Mesa's Android
 * EGL crashes on a pbuffer, asking a window it does not have for its size. A native driver that
 * insists on a surface gets a pbuffer, which update_surface() replaces when there is a window. */
static bool bind_context(GLFWwindow *w) {
    if (!egl.MakeCurrent(display, w->surface, w->surface, w->context)) {
        if (!shim_native_gl() || w->surface != EGL_NO_SURFACE) return false;
        const EGLint size[] = {EGL_WIDTH, 16, EGL_HEIGHT, 16, EGL_NONE};
        w->surface = egl.CreatePbufferSurface(display, w->config, size);
        if (w->surface == EGL_NO_SURFACE || !egl.MakeCurrent(display, w->surface, w->surface, w->context))
            return false;
    }
    if (!w->was_current) w->needs_default_framebuffer = !w->surface_is_window;
    w->was_current = true;
    if (w->needs_default_framebuffer && w->surface_is_window) {
        /* GL leaves a context that started without a surface drawing to nothing. */
        void (*draw_buffer)(unsigned int) = (void *) egl.GetProcAddress("glDrawBuffer");
        void (*read_buffer)(unsigned int) = (void *) egl.GetProcAddress("glReadBuffer");
        void (*viewport)(int, int, int, int) = (void *) egl.GetProcAddress("glViewport");
        void (*scissor)(int, int, int, int) = (void *) egl.GetProcAddress("glScissor");
        if (draw_buffer && read_buffer && viewport && scissor) {
            draw_buffer(0x0405); /* GL_BACK */
            read_buffer(0x0405);
            viewport(0, 0, surface_width, surface_height);
            scissor(0, 0, surface_width, surface_height);
        }
        w->needs_default_framebuffer = false;
    }
    return true;
}

static void claim_screen(GLFWwindow *w) {
    if (!screen_owner && w->visible) screen_owner = w;
}

static void window_dimensions(GLFWwindow *w, int *width, int *height) {
    (void) w;
    pthread_mutex_lock(&lock);
    if (width) *width = surface_width;
    if (height) *height = surface_height;
    pthread_mutex_unlock(&lock);
}

static void emit_size_if_changed(GLFWwindow *w) {
    int width, height;
    window_dimensions(w, &width, &height);
    if (width == w->last_width && height == w->last_height) return;
    w->last_width = width;
    w->last_height = height;
    if (w->size_cb) w->size_cb(w, width, height);
    if (w->framebuffer_cb) w->framebuffer_cb(w, width, height);
}

/* ------------------------------------------------------------------ init */

static void default_hints(void) {
    memset(&hints, 0, sizeof(hints));
    hints.visible = GLFW_TRUE;
    hints.resizable = GLFW_TRUE;
    hints.decorated = GLFW_TRUE;
    hints.major = 1;
    hints.minor = 0;
    hints.profile = GLFW_OPENGL_ANY_PROFILE;
    hints.depth = 24;
    hints.stencil = 8;
    hints.alpha = 8;
}

GLFWAPI int glfwInit(void) {
    if (initialized) return GLFW_TRUE;
    clock_gettime(CLOCK_MONOTONIC, &time_base);
    bool native = shim_native_gl();
    if (!native && !shim_setup_vulkan()) {
        report(GLFW_PLATFORM_ERROR, "Vulkan driver setup failed");
        return GLFW_FALSE;
    }
    if (!load_egl()) return GLFW_FALSE;
    display = egl.GetDisplay(EGL_DEFAULT_DISPLAY);
    if (display == EGL_NO_DISPLAY || !egl.Initialize(display, NULL, NULL)) {
        report(GLFW_PLATFORM_ERROR, "eglInitialize failed: 0x%x", egl.GetError());
        if (!native) shim_report_vulkan();
        return GLFW_FALSE;
    }
    if (native) {
        LOGI("native OpenGL: EGL %s, %s, APIs: %s", egl.QueryString(display, EGL_VERSION),
             egl.QueryString(display, EGL_VENDOR), egl.QueryString(display, EGL_CLIENT_APIS));
        *(void **) &egl.GetProcAddress = shim_driver_get_proc_address();
        if (!egl.GetProcAddress) {
            report(GLFW_API_UNAVAILABLE, "cannot reach the device's OpenGL driver");
            return GLFW_FALSE;
        }
    }
    if (!egl.BindAPI(EGL_OPENGL_API)) {
        report(GLFW_API_UNAVAILABLE, "desktop OpenGL not available: 0x%x", egl.GetError());
        return GLFW_FALSE;
    }
    default_hints();
    initialized = true;
    LOGI("GLFW shim initialised");
    return GLFW_TRUE;
}

GLFWAPI void glfwTerminate(void) {
    if (!initialized) return;
    for (int i = 0; i < MAX_WINDOWS; i++)
        if (windows[i]) glfwDestroyWindow(windows[i]);
    egl.Terminate(display);
    display = EGL_NO_DISPLAY;
    initialized = false;
}

GLFWAPI void glfwInitHint(int hint, int value) { (void) hint; (void) value; }
GLFWAPI void glfwInitAllocator(const GLFWallocator *allocator) { (void) allocator; }
/* Declared by the header only when Vulkan headers are included. */
GLFWAPI void glfwInitVulkanLoader(void *loader);
GLFWAPI void glfwInitVulkanLoader(void *loader) { (void) loader; }

GLFWAPI void glfwGetVersion(int *major, int *minor, int *rev) {
    if (major) *major = GLFW_VERSION_MAJOR;
    if (minor) *minor = GLFW_VERSION_MINOR;
    if (rev) *rev = GLFW_VERSION_REVISION;
}

GLFWAPI const char *glfwGetVersionString(void) { return "3.4.0 Android EGL"; }

GLFWAPI int glfwGetError(const char **description) {
    int code = last_error;
    if (description) *description = code ? last_error_text : NULL;
    last_error = GLFW_NO_ERROR;
    return code;
}

GLFWAPI GLFWerrorfun glfwSetErrorCallback(GLFWerrorfun callback) {
    GLFWerrorfun old = error_cb;
    error_cb = callback;
    return old;
}

GLFWAPI int glfwGetPlatform(void) { return GLFW_PLATFORM_X11; }
GLFWAPI int glfwPlatformSupported(int platform) { return platform == GLFW_PLATFORM_X11; }

/* ------------------------------------------------------------------ monitor */

GLFWAPI GLFWmonitor **glfwGetMonitors(int *count) {
    static GLFWmonitor *list[1] = {&monitor};
    if (count) *count = 1;
    return list;
}

GLFWAPI GLFWmonitor *glfwGetPrimaryMonitor(void) { return &monitor; }

GLFWAPI void glfwGetMonitorPos(GLFWmonitor *m, int *x, int *y) {
    (void) m;
    if (x) *x = 0;
    if (y) *y = 0;
}

GLFWAPI void glfwGetMonitorWorkarea(GLFWmonitor *m, int *x, int *y, int *width, int *height) {
    glfwGetMonitorPos(m, x, y);
    window_dimensions(NULL, width, height);
}

GLFWAPI void glfwGetMonitorPhysicalSize(GLFWmonitor *m, int *width_mm, int *height_mm) {
    (void) m;
    int width, height;
    window_dimensions(NULL, &width, &height);
    if (width_mm) *width_mm = (int) (width * 25.4f / display_dpi);
    if (height_mm) *height_mm = (int) (height * 25.4f / display_dpi);
}

GLFWAPI void glfwGetMonitorContentScale(GLFWmonitor *m, float *x, float *y) {
    (void) m;
    if (x) *x = 1.0f;
    if (y) *y = 1.0f;
}

GLFWAPI const char *glfwGetMonitorName(GLFWmonitor *m) { (void) m; return "Android Display"; }
GLFWAPI void glfwSetMonitorUserPointer(GLFWmonitor *m, void *pointer) { m->user = pointer; }
GLFWAPI void *glfwGetMonitorUserPointer(GLFWmonitor *m) { return m->user; }

GLFWAPI GLFWmonitorfun glfwSetMonitorCallback(GLFWmonitorfun callback) {
    GLFWmonitorfun old = monitor_cb;
    monitor_cb = callback;
    return old;
}

static const GLFWvidmode *refresh_video_mode(void) {
    static GLFWvidmode snapshot;
    pthread_mutex_lock(&lock);
    snapshot = video_mode;
    snapshot.width = surface_width;
    snapshot.height = surface_height;
    pthread_mutex_unlock(&lock);
    return &snapshot;
}

GLFWAPI const GLFWvidmode *glfwGetVideoModes(GLFWmonitor *m, int *count) {
    (void) m;
    if (count) *count = 1;
    return refresh_video_mode();
}

GLFWAPI const GLFWvidmode *glfwGetVideoMode(GLFWmonitor *m) { (void) m; return refresh_video_mode(); }
GLFWAPI void glfwSetGamma(GLFWmonitor *m, float gamma) { (void) m; (void) gamma; }

GLFWAPI const GLFWgammaramp *glfwGetGammaRamp(GLFWmonitor *m) {
    (void) m;
    static unsigned short channel[256];
    static GLFWgammaramp ramp;
    for (int i = 0; i < 256; i++) channel[i] = (unsigned short) (i * 257);
    ramp.red = ramp.green = ramp.blue = channel;
    ramp.size = 256;
    return &ramp;
}

GLFWAPI void glfwSetGammaRamp(GLFWmonitor *m, const GLFWgammaramp *ramp) { (void) m; (void) ramp; }

/* ------------------------------------------------------------------ windows */

GLFWAPI void glfwDefaultWindowHints(void) { default_hints(); }

GLFWAPI void glfwWindowHint(int hint, int value) {
    switch (hint) {
        case GLFW_VISIBLE: hints.visible = value; break;
        case GLFW_RESIZABLE: hints.resizable = value; break;
        case GLFW_DECORATED: hints.decorated = value; break;
        case GLFW_FLOATING: hints.floating = value; break;
        case GLFW_CONTEXT_VERSION_MAJOR: hints.major = value; break;
        case GLFW_CONTEXT_VERSION_MINOR: hints.minor = value; break;
        case GLFW_OPENGL_PROFILE: hints.profile = value; break;
        case GLFW_DEPTH_BITS: hints.depth = value; break;
        case GLFW_STENCIL_BITS: hints.stencil = value; break;
        case GLFW_SAMPLES: hints.samples = value; break;
        case GLFW_ALPHA_BITS: hints.alpha = value; break;
        default: break;
    }
}

GLFWAPI void glfwWindowHintString(int hint, const char *value) { (void) hint; (void) value; }

GLFWAPI GLFWwindow *glfwCreateWindow(int width, int height, const char *title,
                                     GLFWmonitor *m, GLFWwindow *share) {
    (void) width; (void) height; (void) m;
    if (!initialized) {
        report(GLFW_NOT_INITIALIZED, "glfwInit has not been called");
        return NULL;
    }
    int slot = 0;
    while (slot < MAX_WINDOWS && windows[slot]) slot++;
    if (slot == MAX_WINDOWS) {
        report(GLFW_PLATFORM_ERROR, "too many windows");
        return NULL;
    }
    GLFWwindow *w = calloc(1, sizeof(*w));
    if (!w) return NULL;
    w->surface = EGL_NO_SURFACE;
    w->swap_interval = 1;
    w->cursor_mode = GLFW_CURSOR_NORMAL;
    w->visible = hints.visible;
    w->hint_resizable = hints.resizable;
    w->hint_decorated = hints.decorated;
    w->hint_floating = hints.floating;
    w->hint_major = hints.major;
    w->hint_minor = hints.minor;
    w->hint_profile = hints.profile;
    w->title = strdup(title ? title : "");

    egl.BindAPI(EGL_OPENGL_API);
    w->config = choose_config();
    if (!w->config) {
        report(GLFW_FORMAT_UNAVAILABLE, "no EGL config for desktop OpenGL: 0x%x", egl.GetError());
        free(w->title);
        free(w);
        return NULL;
    }

    EGLint attribs[16];
    int n = 0;
    if (hints.major >= 3) {
        attribs[n++] = EGL_CONTEXT_MAJOR_VERSION;
        attribs[n++] = hints.major;
        attribs[n++] = EGL_CONTEXT_MINOR_VERSION;
        attribs[n++] = hints.minor;
        if (hints.profile == GLFW_OPENGL_CORE_PROFILE) {
            attribs[n++] = EGL_CONTEXT_OPENGL_PROFILE_MASK;
            attribs[n++] = EGL_CONTEXT_OPENGL_CORE_PROFILE_BIT;
        } else if (shim_native_gl() && (hints.major > 3 || hints.minor >= 2)) {
            /* EGL's default is core. Zink is told to be a compatibility context by the environment. */
            attribs[n++] = EGL_CONTEXT_OPENGL_PROFILE_MASK;
            attribs[n++] = EGL_CONTEXT_OPENGL_COMPATIBILITY_PROFILE_BIT;
        }
    }
    attribs[n] = EGL_NONE;
    EGLContext shared = share ? share->context : EGL_NO_CONTEXT;
    w->context = egl.CreateContext(display, w->config, shared, attribs);
    if (w->context == EGL_NO_CONTEXT) {
        const EGLint none[] = {EGL_NONE};
        LOGE("context %d.%d failed (0x%x), retrying with defaults", hints.major, hints.minor, egl.GetError());
        w->context = egl.CreateContext(display, w->config, shared, none);
    }
    if (w->context == EGL_NO_CONTEXT) {
        report(GLFW_VERSION_UNAVAILABLE, "eglCreateContext failed: 0x%x", egl.GetError());
        free(w->title);
        free(w);
        return NULL;
    }
    windows[slot] = w;
    claim_screen(w);
    window_dimensions(w, &w->last_width, &w->last_height);
    LOGI("window %d created: '%s' visible=%d gl=%d.%d", slot, w->title, w->visible, hints.major, hints.minor);
    if (w->visible) {
        shim_event ev = {.type = EV_FOCUS, .a = 1};
        shim_push_event(&ev);
    }
    return w;
}

GLFWAPI void glfwDestroyWindow(GLFWwindow *w) {
    if (!w) return;
    release_native_surface(w);
    if (current_window == w) {
        egl.MakeCurrent(display, EGL_NO_SURFACE, EGL_NO_SURFACE, EGL_NO_CONTEXT);
        current_window = NULL;
    }
    if (w->surface != EGL_NO_SURFACE) egl.DestroySurface(display, w->surface);
    egl.DestroyContext(display, w->context);
    for (int i = 0; i < MAX_WINDOWS; i++)
        if (windows[i] == w) windows[i] = NULL;
    if (screen_owner == w) {
        screen_owner = NULL;
        for (int i = 0; i < MAX_WINDOWS && !screen_owner; i++)
            if (windows[i]) claim_screen(windows[i]);
    }
    free(w->title);
    free(w);
}

GLFWAPI int glfwWindowShouldClose(GLFWwindow *w) { return w->should_close; }
GLFWAPI void glfwSetWindowShouldClose(GLFWwindow *w, int value) { w->should_close = value; }
GLFWAPI const char *glfwGetWindowTitle(GLFWwindow *w) { return w->title; }

GLFWAPI void glfwSetWindowTitle(GLFWwindow *w, const char *title) {
    free(w->title);
    w->title = strdup(title ? title : "");
}

GLFWAPI void glfwSetWindowIcon(GLFWwindow *w, int count, const GLFWimage *images) {
    (void) w; (void) count; (void) images;
}

GLFWAPI void glfwGetWindowPos(GLFWwindow *w, int *x, int *y) {
    (void) w;
    if (x) *x = 0;
    if (y) *y = 0;
}

GLFWAPI void glfwSetWindowPos(GLFWwindow *w, int x, int y) { (void) w; (void) x; (void) y; }
GLFWAPI void glfwGetWindowSize(GLFWwindow *w, int *width, int *height) { window_dimensions(w, width, height); }
GLFWAPI void glfwGetFramebufferSize(GLFWwindow *w, int *width, int *height) { window_dimensions(w, width, height); }

GLFWAPI void glfwSetWindowSizeLimits(GLFWwindow *w, int a, int b, int c, int d) {
    (void) w; (void) a; (void) b; (void) c; (void) d;
}

GLFWAPI void glfwSetWindowAspectRatio(GLFWwindow *w, int numer, int denom) { (void) w; (void) numer; (void) denom; }

/* The surface has a fixed size; report it back so the game lays out correctly. */
GLFWAPI void glfwSetWindowSize(GLFWwindow *w, int width, int height) {
    (void) width; (void) height;
    w->last_width = w->last_height = -1;
}

GLFWAPI void glfwGetWindowFrameSize(GLFWwindow *w, int *left, int *top, int *right, int *bottom) {
    (void) w;
    if (left) *left = 0;
    if (top) *top = 0;
    if (right) *right = 0;
    if (bottom) *bottom = 0;
}

GLFWAPI void glfwGetWindowContentScale(GLFWwindow *w, float *x, float *y) {
    (void) w;
    glfwGetMonitorContentScale(&monitor, x, y);
}

GLFWAPI float glfwGetWindowOpacity(GLFWwindow *w) { (void) w; return 1.0f; }
GLFWAPI void glfwSetWindowOpacity(GLFWwindow *w, float opacity) { (void) w; (void) opacity; }
GLFWAPI void glfwIconifyWindow(GLFWwindow *w) { (void) w; }
GLFWAPI void glfwRestoreWindow(GLFWwindow *w) { (void) w; }
GLFWAPI void glfwMaximizeWindow(GLFWwindow *w) { (void) w; }

GLFWAPI void glfwShowWindow(GLFWwindow *w) {
    if (w->visible) return;
    w->visible = true;
    claim_screen(w);
    shim_event ev = {.type = EV_FOCUS, .a = 1};
    shim_push_event(&ev);
}

GLFWAPI void glfwHideWindow(GLFWwindow *w) { w->visible = false; }
GLFWAPI void glfwFocusWindow(GLFWwindow *w) { (void) w; }
GLFWAPI void glfwRequestWindowAttention(GLFWwindow *w) { (void) w; }
GLFWAPI GLFWmonitor *glfwGetWindowMonitor(GLFWwindow *w) { (void) w; return NULL; }

GLFWAPI void glfwSetWindowMonitor(GLFWwindow *w, GLFWmonitor *m, int x, int y, int width, int height, int hz) {
    (void) m; (void) x; (void) y; (void) width; (void) height; (void) hz;
    w->last_width = w->last_height = -1;
}

GLFWAPI int glfwGetWindowAttrib(GLFWwindow *w, int attrib) {
    switch (attrib) {
        case GLFW_FOCUSED:
        case GLFW_HOVERED:
            return current_native != NULL;
        case GLFW_ICONIFIED: return current_native == NULL;
        case GLFW_MAXIMIZED: return GLFW_TRUE;
        case GLFW_VISIBLE: return w->visible;
        case GLFW_RESIZABLE: return w->hint_resizable;
        case GLFW_DECORATED: return w->hint_decorated;
        case GLFW_FLOATING: return w->hint_floating;
        case GLFW_CLIENT_API: return GLFW_OPENGL_API;
        case GLFW_CONTEXT_CREATION_API: return GLFW_EGL_CONTEXT_API;
        case GLFW_CONTEXT_VERSION_MAJOR: return w->hint_major;
        case GLFW_CONTEXT_VERSION_MINOR: return w->hint_minor;
        case GLFW_OPENGL_PROFILE: return w->hint_profile;
        default: return 0;
    }
}

GLFWAPI void glfwSetWindowAttrib(GLFWwindow *w, int attrib, int value) {
    if (attrib == GLFW_RESIZABLE) w->hint_resizable = value;
    else if (attrib == GLFW_DECORATED) w->hint_decorated = value;
    else if (attrib == GLFW_FLOATING) w->hint_floating = value;
}

GLFWAPI void glfwSetWindowUserPointer(GLFWwindow *w, void *pointer) { w->user = pointer; }
GLFWAPI void *glfwGetWindowUserPointer(GLFWwindow *w) { return w->user; }

#define SETTER(name, type, field) \
    GLFWAPI type name(GLFWwindow *w, type callback) { \
        type old = w->field; \
        w->field = callback; \
        return old; \
    }
SETTER(glfwSetWindowPosCallback, GLFWwindowposfun, pos_cb)
SETTER(glfwSetWindowSizeCallback, GLFWwindowsizefun, size_cb)
SETTER(glfwSetWindowCloseCallback, GLFWwindowclosefun, close_cb)
SETTER(glfwSetWindowRefreshCallback, GLFWwindowrefreshfun, refresh_cb)
SETTER(glfwSetWindowFocusCallback, GLFWwindowfocusfun, focus_cb)
SETTER(glfwSetWindowIconifyCallback, GLFWwindowiconifyfun, iconify_cb)
SETTER(glfwSetWindowMaximizeCallback, GLFWwindowmaximizefun, maximize_cb)
SETTER(glfwSetFramebufferSizeCallback, GLFWframebuffersizefun, framebuffer_cb)
SETTER(glfwSetWindowContentScaleCallback, GLFWwindowcontentscalefun, scale_cb)
SETTER(glfwSetKeyCallback, GLFWkeyfun, key_cb)
SETTER(glfwSetCharCallback, GLFWcharfun, char_cb)
SETTER(glfwSetCharModsCallback, GLFWcharmodsfun, charmods_cb)
SETTER(glfwSetMouseButtonCallback, GLFWmousebuttonfun, mouse_cb)
SETTER(glfwSetCursorPosCallback, GLFWcursorposfun, cursorpos_cb)
SETTER(glfwSetCursorEnterCallback, GLFWcursorenterfun, cursorenter_cb)
SETTER(glfwSetScrollCallback, GLFWscrollfun, scroll_cb)
SETTER(glfwSetDropCallback, GLFWdropfun, drop_cb)
#undef SETTER

/* ------------------------------------------------------------------ events */

static bool pop_event(shim_event *out) {
    bool ok = false;
    pthread_mutex_lock(&lock);
    if (event_count > 0) {
        *out = events[event_head];
        ok = true;
    }
    pthread_mutex_unlock(&lock);
    return ok;
}

static void consume_event(void) {
    pthread_mutex_lock(&lock);
    if (event_count > 0) {
        event_head = (event_head + 1) % EVENT_CAPACITY;
        event_count--;
    }
    pthread_mutex_unlock(&lock);
}

static void dispatch(GLFWwindow *w, const shim_event *e) {
    switch (e->type) {
        case EV_KEY:
            if (e->a < 0 || e->a > GLFW_KEY_LAST) break;
            if (e->c == GLFW_RELEASE) w->keys[e->a] = (w->sticky_keys && w->keys[e->a]) ? 3 : GLFW_RELEASE;
            else w->keys[e->a] = GLFW_PRESS;
            if (w->key_cb) w->key_cb(w, e->a, e->b, e->c, e->d);
            break;
        case EV_CHAR:
            if (w->char_cb) w->char_cb(w, (unsigned int) e->a);
            if (w->charmods_cb) w->charmods_cb(w, (unsigned int) e->a, e->d);
            break;
        case EV_MOUSE_BUTTON:
            if (e->a < 0 || e->a > GLFW_MOUSE_BUTTON_LAST) break;
            if (e->c == GLFW_RELEASE) w->mouse[e->a] = (w->sticky_mouse && w->mouse[e->a]) ? 3 : GLFW_RELEASE;
            else w->mouse[e->a] = GLFW_PRESS;
            if (w->mouse_cb) w->mouse_cb(w, e->a, e->c, e->d);
            break;
        case EV_CURSOR_POS:
            w->cursor_x = e->x;
            w->cursor_y = e->y;
            if (w->cursorpos_cb) w->cursorpos_cb(w, e->x, e->y);
            break;
        case EV_SCROLL:
            if (w->scroll_cb) w->scroll_cb(w, e->x, e->y);
            break;
        case EV_FOCUS:
            if (w->iconify_cb) w->iconify_cb(w, !e->a);
            if (w->focus_cb) w->focus_cb(w, e->a);
            if (w->cursorenter_cb) w->cursorenter_cb(w, e->a);
            break;
        case EV_GAMEPAD_CONNECTION:
            if (joystick_cb) joystick_cb(GLFW_JOYSTICK_1, e->a ? GLFW_CONNECTED : GLFW_DISCONNECTED);
            break;
    }
}

/*
 * Touch produces move+press+release within microseconds. Games that poll state once
 * per frame would miss that, so a batch stops before (a) a release whose press was
 * delivered in this batch and (b) a button press that follows a cursor move.
 */
static void process_events(void) {
    GLFWwindow *w = screen_owner;
    if (!w) return;
    unsigned char pressed_keys[GLFW_KEY_LAST + 1] = {0};
    unsigned char pressed_buttons[GLFW_MOUSE_BUTTON_LAST + 1] = {0};
    bool moved = false;
    shim_event e;
    for (int i = 0; i < EVENT_CAPACITY && pop_event(&e); i++) {
        if (e.type == EV_KEY && e.a >= 0 && e.a <= GLFW_KEY_LAST) {
            if (e.c == GLFW_PRESS) pressed_keys[e.a] = 1;
            else if (e.c == GLFW_RELEASE && pressed_keys[e.a]) break;
        } else if (e.type == EV_MOUSE_BUTTON && e.a >= 0 && e.a <= GLFW_MOUSE_BUTTON_LAST) {
            if (e.c == GLFW_PRESS) {
                if (moved) break;
                pressed_buttons[e.a] = 1;
            } else if (pressed_buttons[e.a]) break;
        } else if (e.type == EV_CURSOR_POS) {
            moved = true;
        }
        consume_event();
        dispatch(w, &e);
        if (screen_owner != w) return; /* a callback destroyed the window */
    }
    emit_size_if_changed(w);
}

GLFWAPI void glfwPollEvents(void) { process_events(); }

static void wait_events(double timeout) {
    struct timespec until;
    clock_gettime(CLOCK_REALTIME, &until);
    until.tv_sec += (time_t) timeout;
    until.tv_nsec += (long) ((timeout - (time_t) timeout) * 1e9);
    if (until.tv_nsec >= 1000000000L) {
        until.tv_sec++;
        until.tv_nsec -= 1000000000L;
    }
    pthread_mutex_lock(&lock);
    while (event_count == 0) {
        if (pthread_cond_timedwait(&events_available, &lock, &until) != 0) break;
    }
    pthread_mutex_unlock(&lock);
}

GLFWAPI void glfwWaitEvents(void) {
    wait_events(0.1);
    process_events();
}

GLFWAPI void glfwWaitEventsTimeout(double timeout) {
    if (timeout > 0) wait_events(timeout);
    process_events();
}

GLFWAPI void glfwPostEmptyEvent(void) { pthread_cond_broadcast(&events_available); }

/* ------------------------------------------------------------------ input */

GLFWAPI int glfwGetInputMode(GLFWwindow *w, int mode) {
    switch (mode) {
        case GLFW_CURSOR: return w->cursor_mode;
        case GLFW_STICKY_KEYS: return w->sticky_keys;
        case GLFW_STICKY_MOUSE_BUTTONS: return w->sticky_mouse;
        case GLFW_LOCK_KEY_MODS: return w->lock_key_mods;
        case GLFW_RAW_MOUSE_MOTION: return w->raw_motion;
        default: return 0;
    }
}

GLFWAPI void glfwSetInputMode(GLFWwindow *w, int mode, int value) {
    switch (mode) {
        case GLFW_CURSOR:
            w->cursor_mode = value;
            pthread_mutex_lock(&lock);
            shared_cursor_mode = value;
            cursor_serial++;
            pthread_mutex_unlock(&lock);
            break;
        case GLFW_STICKY_KEYS: w->sticky_keys = value; break;
        case GLFW_STICKY_MOUSE_BUTTONS: w->sticky_mouse = value; break;
        case GLFW_LOCK_KEY_MODS: w->lock_key_mods = value; break;
        case GLFW_RAW_MOUSE_MOTION: w->raw_motion = value; break;
        default: break;
    }
}

GLFWAPI int glfwRawMouseMotionSupported(void) { return GLFW_FALSE; }

GLFWAPI const char *glfwGetKeyName(int key, int scancode) {
    static char name[2];
    if (key == GLFW_KEY_UNKNOWN) key = scancode;
    if (key >= GLFW_KEY_A && key <= GLFW_KEY_Z) name[0] = (char) ('a' + key - GLFW_KEY_A);
    else if (key >= GLFW_KEY_0 && key <= GLFW_KEY_9) name[0] = (char) key;
    else if (key >= GLFW_KEY_KP_0 && key <= GLFW_KEY_KP_9) name[0] = (char) ('0' + key - GLFW_KEY_KP_0);
    else {
        switch (key) {
            case GLFW_KEY_APOSTROPHE: case GLFW_KEY_COMMA: case GLFW_KEY_MINUS: case GLFW_KEY_PERIOD:
            case GLFW_KEY_SLASH: case GLFW_KEY_SEMICOLON: case GLFW_KEY_EQUAL: case GLFW_KEY_LEFT_BRACKET:
            case GLFW_KEY_BACKSLASH: case GLFW_KEY_RIGHT_BRACKET: case GLFW_KEY_GRAVE_ACCENT:
                name[0] = (char) key;
                break;
            default:
                return NULL;
        }
    }
    return name;
}

GLFWAPI int glfwGetKeyScancode(int key) { return key; }

GLFWAPI int glfwGetKey(GLFWwindow *w, int key) {
    if (key < 0 || key > GLFW_KEY_LAST) return GLFW_RELEASE;
    if (w->keys[key] == 3) {
        w->keys[key] = GLFW_RELEASE;
        return GLFW_PRESS;
    }
    return w->keys[key];
}

GLFWAPI int glfwGetMouseButton(GLFWwindow *w, int button) {
    if (button < 0 || button > GLFW_MOUSE_BUTTON_LAST) return GLFW_RELEASE;
    if (w->mouse[button] == 3) {
        w->mouse[button] = GLFW_RELEASE;
        return GLFW_PRESS;
    }
    return w->mouse[button];
}

GLFWAPI void glfwGetCursorPos(GLFWwindow *w, double *x, double *y) {
    if (x) *x = w->cursor_x;
    if (y) *y = w->cursor_y;
}

GLFWAPI void glfwSetCursorPos(GLFWwindow *w, double x, double y) {
    w->cursor_x = x;
    w->cursor_y = y;
    pthread_mutex_lock(&lock);
    shared_cursor_x = x;
    shared_cursor_y = y;
    pthread_mutex_unlock(&lock);
}

GLFWAPI GLFWcursor *glfwCreateCursor(const GLFWimage *image, int xhot, int yhot) {
    GLFWcursor *c = calloc(1, sizeof(*c));
    if (!c) return NULL;
    size_t size = (size_t) image->width * image->height * 4;
    c->pixels = malloc(size);
    if (!c->pixels) {
        free(c);
        return NULL;
    }
    memcpy(c->pixels, image->pixels, size);
    c->width = image->width;
    c->height = image->height;
    c->xhot = xhot;
    c->yhot = yhot;
    return c;
}

GLFWAPI GLFWcursor *glfwCreateStandardCursor(int shape) {
    (void) shape;
    return calloc(1, sizeof(GLFWcursor));
}

GLFWAPI void glfwDestroyCursor(GLFWcursor *cursor) {
    if (!cursor) return;
    pthread_mutex_lock(&lock);
    if (active_cursor == cursor) {
        active_cursor = NULL;
        cursor_serial++;
    }
    pthread_mutex_unlock(&lock);
    free(cursor->pixels);
    free(cursor);
}

GLFWAPI void glfwSetCursor(GLFWwindow *w, GLFWcursor *cursor) {
    (void) w;
    pthread_mutex_lock(&lock);
    if (active_cursor != cursor) {
        active_cursor = cursor;
        cursor_serial++;
    }
    pthread_mutex_unlock(&lock);
}

/* ------------------------------------------------------------------ joysticks */

static bool has_pad(int jid) {
    pthread_mutex_lock(&lock);
    bool present = jid == GLFW_JOYSTICK_1 && pad_present;
    pthread_mutex_unlock(&lock);
    return present;
}

GLFWAPI int glfwJoystickPresent(int jid) { return has_pad(jid); }
GLFWAPI int glfwJoystickIsGamepad(int jid) { return has_pad(jid); }

GLFWAPI const float *glfwGetJoystickAxes(int jid, int *count) {
    static float axes[6];
    *count = 0;
    if (!has_pad(jid)) return NULL;
    pthread_mutex_lock(&lock);
    memcpy(axes, pad.axes, sizeof(axes));
    pthread_mutex_unlock(&lock);
    *count = 6;
    return axes;
}

GLFWAPI const unsigned char *glfwGetJoystickButtons(int jid, int *count) {
    static unsigned char buttons[15];
    *count = 0;
    if (!has_pad(jid)) return NULL;
    pthread_mutex_lock(&lock);
    memcpy(buttons, pad.buttons, sizeof(buttons));
    pthread_mutex_unlock(&lock);
    *count = 15;
    return buttons;
}

GLFWAPI const unsigned char *glfwGetJoystickHats(int jid, int *count) {
    static unsigned char hat;
    *count = 0;
    if (!has_pad(jid)) return NULL;
    pthread_mutex_lock(&lock);
    hat = pad_hat;
    pthread_mutex_unlock(&lock);
    *count = 1;
    return &hat;
}

/* Every pad is reported in the Xbox layout (GamepadState), so name it that way: the game gives
 * default bindings only to names it recognises, and ignores some real pad names on Steam. */
GLFWAPI const char *glfwGetJoystickName(int jid) { return has_pad(jid) ? "XInput Gamepad" : NULL; }
GLFWAPI const char *glfwGetGamepadName(int jid) { return has_pad(jid) ? "XInput Gamepad" : NULL; }

GLFWAPI const char *glfwGetJoystickGUID(int jid) {
    return has_pad(jid) ? "030000005e0400008e02000014010000" : NULL;
}

static void *joystick_user;
GLFWAPI void glfwSetJoystickUserPointer(int jid, void *pointer) { (void) jid; joystick_user = pointer; }
GLFWAPI void *glfwGetJoystickUserPointer(int jid) { (void) jid; return joystick_user; }

GLFWAPI GLFWjoystickfun glfwSetJoystickCallback(GLFWjoystickfun callback) {
    GLFWjoystickfun old = joystick_cb;
    joystick_cb = callback;
    return old;
}

GLFWAPI int glfwUpdateGamepadMappings(const char *string) { (void) string; return GLFW_TRUE; }

GLFWAPI int glfwGetGamepadState(int jid, GLFWgamepadstate *state) {
    if (!has_pad(jid)) {
        memset(state, 0, sizeof(*state));
        return GLFW_FALSE;
    }
    pthread_mutex_lock(&lock);
    *state = pad;
    pthread_mutex_unlock(&lock);
    return GLFW_TRUE;
}

/* ------------------------------------------------------------------ clipboard, time */

GLFWAPI void glfwSetClipboardString(GLFWwindow *w, const char *string) {
    (void) w;
    shim_clipboard_set(string);
}

GLFWAPI const char *glfwGetClipboardString(GLFWwindow *w) {
    (void) w;
    free(clipboard_cache);
    clipboard_cache = shim_clipboard_get();
    return clipboard_cache ? clipboard_cache : "";
}

static double monotonic_seconds(void) {
    struct timespec now;
    clock_gettime(CLOCK_MONOTONIC, &now);
    return (now.tv_sec - time_base.tv_sec) + (now.tv_nsec - time_base.tv_nsec) / 1e9;
}

GLFWAPI double glfwGetTime(void) { return monotonic_seconds() + time_offset; }
GLFWAPI void glfwSetTime(double time) { time_offset = time - monotonic_seconds(); }

GLFWAPI uint64_t glfwGetTimerValue(void) {
    struct timespec now;
    clock_gettime(CLOCK_MONOTONIC, &now);
    return (uint64_t) now.tv_sec * 1000000000ULL + (uint64_t) now.tv_nsec;
}

GLFWAPI uint64_t glfwGetTimerFrequency(void) { return 1000000000ULL; }

/* ------------------------------------------------------------------ context */

GLFWAPI void glfwMakeContextCurrent(GLFWwindow *w) {
    if (!w) {
        if (current_window) egl.MakeCurrent(display, EGL_NO_SURFACE, EGL_NO_SURFACE, EGL_NO_CONTEXT);
        current_window = NULL;
        return;
    }
    current_window = NULL; /* so update_surface does not unbind the previous context */
    claim_screen(w);
    update_surface(w);
    egl.BindAPI(EGL_OPENGL_API);
    if (!bind_context(w)) {
        report(GLFW_PLATFORM_ERROR, "eglMakeCurrent failed: 0x%x", egl.GetError());
        return;
    }
    current_window = w;
    egl.SwapInterval(display, w->swap_interval);

    static bool logged;
    if (!logged) {
        logged = true;
        const unsigned char *(*get_string)(unsigned int) = (void *) egl.GetProcAddress("glGetString");
        if (get_string) {
            LOGI("GL_RENDERER: %s", get_string(0x1F01));
            LOGI("GL_VERSION: %s", get_string(0x1F02));
        }
    }
}

GLFWAPI GLFWwindow *glfwGetCurrentContext(void) { return current_window; }

/*
 * Presentation through the TextureView does not block on vsync, so honour the swap
 * interval here rather than rendering hundreds of unseen frames on battery.
 */
static void limit_frame_rate(int interval) {
    static struct timespec deadline;
    if (interval <= 0) return;
    pthread_mutex_lock(&lock);
    int hz = video_mode.refreshRate > 0 ? video_mode.refreshRate : 60;
    pthread_mutex_unlock(&lock);
    long period = 1000000000L / hz * interval;

    struct timespec now;
    clock_gettime(CLOCK_MONOTONIC, &now);
    deadline.tv_nsec += period;
    while (deadline.tv_nsec >= 1000000000L) {
        deadline.tv_nsec -= 1000000000L;
        deadline.tv_sec++;
    }
    long ahead = (deadline.tv_sec - now.tv_sec) * 1000000000L + (deadline.tv_nsec - now.tv_nsec);
    if (ahead <= 0 || ahead > period) {
        deadline = now; /* we are late, or just started: resynchronise */
        return;
    }
    clock_nanosleep(CLOCK_MONOTONIC, TIMER_ABSTIME, &deadline, NULL);
}

GLFWAPI void glfwSwapBuffers(GLFWwindow *w) {
    pthread_mutex_lock(&lock);
    bool paused = app_paused;
    pthread_mutex_unlock(&lock);
    if (current_window == w && update_surface(w)) {
        bind_context(w);
        egl.SwapInterval(display, w->swap_interval);
    }
    if (w->surface_is_window && !paused) {
        static bool first = true;
        if (!egl.SwapBuffers(display, w->surface)) {
            LOGE("eglSwapBuffers failed: 0x%x", egl.GetError());
            usleep(16000);
        } else if (first) {
            first = false;
            shim_notify_first_frame();
        }
        limit_frame_rate(w->swap_interval);
    } else if (screen_owner == w) {
        usleep(100000); /* backgrounded: let the game idle at about 10 Hz */
    }
}

GLFWAPI void glfwSwapInterval(int interval) {
    if (!current_window) return;
    current_window->swap_interval = interval < 0 ? 1 : interval;
    egl.SwapInterval(display, current_window->swap_interval);
}

GLFWAPI GLFWglproc glfwGetProcAddress(const char *name) {
    return (GLFWglproc) egl.GetProcAddress(name);
}

/* With native OpenGL, LWJGL loads this library as libGL and asks it for the OpenGL functions. */
__attribute__((visibility("default"))) void *glXGetProcAddress(const char *name);
__attribute__((visibility("default"))) void *glXGetProcAddress(const char *name) {
    return egl.GetProcAddress ? (void *) egl.GetProcAddress(name) : NULL;
}

GLFWAPI int glfwExtensionSupported(const char *extension) {
    const unsigned char *(*get_stringi)(unsigned int, unsigned int) = (void *) egl.GetProcAddress("glGetStringi");
    void (*get_integer)(unsigned int, int *) = (void *) egl.GetProcAddress("glGetIntegerv");
    if (!get_stringi || !get_integer) return GLFW_FALSE;
    int count = 0;
    get_integer(0x821D /* GL_NUM_EXTENSIONS */, &count);
    for (int i = 0; i < count; i++) {
        const char *found = (const char *) get_stringi(0x1F03 /* GL_EXTENSIONS */, i);
        if (found && !strcmp(found, extension)) return GLFW_TRUE;
    }
    return GLFW_FALSE;
}

/* The renderer is reached through OpenGL only. */
GLFWAPI int glfwVulkanSupported(void) { return GLFW_FALSE; }

GLFWAPI const char **glfwGetRequiredInstanceExtensions(uint32_t *count) {
    *count = 0;
    return NULL;
}

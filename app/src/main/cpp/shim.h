/* Shared declarations between the GLFW replacement, the Vulkan loader and the JNI bridge. */
#pragma once

#include <android/log.h>
#include <android/native_window.h>
#include <jni.h>
#include <stdbool.h>
#include <stdint.h>

#define LOG_TAG "NecesseNative"
#define LOGI(...) do { __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__); shim_log(__VA_ARGS__); } while (0)
#define LOGE(...) do { __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__); shim_log(__VA_ARGS__); } while (0)

void shim_log(const char *fmt, ...) __attribute__((format(printf, 1, 2)));

typedef enum {
    EV_KEY,          /* a=key, b=scancode, c=action, d=mods */
    EV_CHAR,         /* a=codepoint, d=mods */
    EV_MOUSE_BUTTON, /* a=button, c=action, d=mods */
    EV_CURSOR_POS,   /* x, y */
    EV_SCROLL,       /* x, y */
    EV_FOCUS,        /* a=focused */
    EV_GAMEPAD_CONNECTION /* a=connected */
} shim_event_type;

typedef struct {
    shim_event_type type;
    int a, b, c, d;
    double x, y;
} shim_event;

/* Called from the Android UI thread. */
void shim_push_event(const shim_event *ev);
void shim_set_window(ANativeWindow *window);
void shim_resize(int width, int height);
void shim_set_paused(bool paused);
void shim_set_display(int refresh_rate, float dpi);
void shim_gamepad_state(const float *axes, const unsigned char *buttons, unsigned char hat);
void shim_gamepad_connected(bool connected, const char *name);

/* Cursor image set by the game, polled by the Android overlay. */
int shim_cursor_serial(void);
int shim_cursor_mode(void);
bool shim_cursor_position(double *x, double *y);
/* Returns a malloc'ed RGBA copy or NULL when the default pointer should be drawn. */
unsigned char *shim_cursor_image(int *width, int *height, int *xhot, int *yhot);

/* vkload.c: makes Zink use the selected Vulkan driver. Returns false on failure. */
bool shim_setup_vulkan(void);
/* Logs what Zink needs and the Vulkan driver lacks: Zink itself fails without a word. */
void shim_report_vulkan(void);

/* nativegl.c */
bool shim_native_gl(void); /* the launcher chose the device's own desktop OpenGL */
void *shim_driver_get_proc_address(void); /* the vendor driver's eglGetProcAddress, or NULL */

/* bridge.c */
void shim_clipboard_set(const char *text);
char *shim_clipboard_get(void); /* malloc'ed, may be NULL */
void shim_notify_first_frame(void);

/* JNI bridge: Android UI -> GLFW shim, and the in-process Java 17 launcher. */
#define _GNU_SOURCE
#include <android/native_window_jni.h>
#include <dlfcn.h>
#include <errno.h>
#include <fcntl.h>
#include <pthread.h>
#include <signal.h>
#include <stdarg.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>

#include "shim.h"

static JavaVM *android_vm;
static jclass bridge_class;
static jmethodID set_clipboard_method, get_clipboard_method, first_frame_method;
static int log_fd = -1;

void shim_log(const char *fmt, ...) {
    if (log_fd < 0) return;
    char line[1024];
    va_list args;
    va_start(args, fmt);
    int length = vsnprintf(line, sizeof(line) - 1, fmt, args);
    va_end(args);
    if (length < 0) return;
    if (length > (int) sizeof(line) - 2) length = sizeof(line) - 2;
    line[length++] = '\n';
    if (write(log_fd, line, length) < 0) return;
}

JNIEXPORT jint JNI_OnLoad(JavaVM *vm, void *reserved) {
    (void) reserved;
    JNIEnv *env;
    /* The embedded HotSpot VM also sees this library; only register for ART. */
    if ((*vm)->GetEnv(vm, (void **) &env, JNI_VERSION_1_6) != JNI_OK) return JNI_VERSION_1_6;
    jclass local = (*env)->FindClass(env, "com/devziyad/necesse/NativeBridge");
    if (!local) {
        (*env)->ExceptionClear(env);
        return JNI_VERSION_1_6;
    }
    android_vm = vm;
    bridge_class = (*env)->NewGlobalRef(env, local);
    set_clipboard_method = (*env)->GetStaticMethodID(env, local, "setClipboard", "([B)V");
    get_clipboard_method = (*env)->GetStaticMethodID(env, local, "getClipboard", "()[B");
    first_frame_method = (*env)->GetStaticMethodID(env, local, "onFirstFrame", "()V");
    return JNI_VERSION_1_6;
}

/* Runs fn on the calling (game) thread with an ART environment attached. */
static JNIEnv *attach_android(bool *attached) {
    JNIEnv *env = NULL;
    *attached = false;
    if (!android_vm) return NULL;
    if ((*android_vm)->GetEnv(android_vm, (void **) &env, JNI_VERSION_1_6) == JNI_OK) return env;
    if ((*android_vm)->AttachCurrentThread(android_vm, &env, NULL) != JNI_OK) return NULL;
    *attached = true;
    return env;
}

static void detach_android(bool attached) {
    if (attached) (*android_vm)->DetachCurrentThread(android_vm);
}

/* Text crosses as UTF-8 byte arrays: JNI's "UTF" strings cannot carry emoji. */
void shim_clipboard_set(const char *text) {
    bool attached;
    JNIEnv *env = attach_android(&attached);
    if (!env) return;
    jsize length = text ? (jsize) strlen(text) : 0;
    jbyteArray bytes = (*env)->NewByteArray(env, length);
    if (bytes) {
        if (length) (*env)->SetByteArrayRegion(env, bytes, 0, length, (const jbyte *) text);
        (*env)->CallStaticVoidMethod(env, bridge_class, set_clipboard_method, bytes);
        (*env)->ExceptionClear(env);
        (*env)->DeleteLocalRef(env, bytes);
    }
    detach_android(attached);
}

char *shim_clipboard_get(void) {
    bool attached;
    JNIEnv *env = attach_android(&attached);
    if (!env) return NULL;
    char *result = NULL;
    jbyteArray bytes = (*env)->CallStaticObjectMethod(env, bridge_class, get_clipboard_method);
    (*env)->ExceptionClear(env);
    if (bytes) {
        jsize length = (*env)->GetArrayLength(env, bytes);
        result = calloc((size_t) length + 1, 1);
        if (result) (*env)->GetByteArrayRegion(env, bytes, 0, length, (jbyte *) result);
        (*env)->DeleteLocalRef(env, bytes);
    }
    detach_android(attached);
    return result;
}

void shim_notify_first_frame(void) {
    LOGI("first frame presented");
    bool attached;
    JNIEnv *env = attach_android(&attached);
    if (!env) return;
    (*env)->CallStaticVoidMethod(env, bridge_class, first_frame_method);
    (*env)->ExceptionClear(env);
    detach_android(attached);
}

/* ------------------------------------------------------------------ surface and input */

#define BRIDGE(type, name) JNIEXPORT type JNICALL Java_com_devziyad_necesse_NativeBridge_##name

BRIDGE(void, setSurface)(JNIEnv *env, jclass clazz, jobject surface) {
    (void) clazz;
    ANativeWindow *window = surface ? ANativeWindow_fromSurface(env, surface) : NULL;
    shim_set_window(window);
    if (window) ANativeWindow_release(window); /* the shim holds its own reference */
}

BRIDGE(void, resize)(JNIEnv *env, jclass clazz, jint width, jint height) {
    (void) env; (void) clazz;
    shim_resize(width, height);
}

BRIDGE(void, setPaused)(JNIEnv *env, jclass clazz, jboolean paused) {
    (void) env; (void) clazz;
    shim_set_paused(paused);
}

BRIDGE(void, setDisplay)(JNIEnv *env, jclass clazz, jint refresh, jfloat dpi) {
    (void) env; (void) clazz;
    shim_set_display(refresh, dpi);
}

static void push(shim_event_type type, int a, int b, int c, int d, double x, double y) {
    shim_event ev = {.type = type, .a = a, .b = b, .c = c, .d = d, .x = x, .y = y};
    shim_push_event(&ev);
}

BRIDGE(void, sendKey)(JNIEnv *env, jclass clazz, jint key, jint action, jint mods) {
    (void) env; (void) clazz;
    push(EV_KEY, key, key, action, mods, 0, 0);
}

BRIDGE(void, sendChar)(JNIEnv *env, jclass clazz, jint codepoint, jint mods) {
    (void) env; (void) clazz;
    push(EV_CHAR, codepoint, 0, 0, mods, 0, 0);
}

BRIDGE(void, sendMouseButton)(JNIEnv *env, jclass clazz, jint button, jint action, jint mods) {
    (void) env; (void) clazz;
    push(EV_MOUSE_BUTTON, button, 0, action, mods, 0, 0);
}

BRIDGE(void, sendCursorPos)(JNIEnv *env, jclass clazz, jfloat x, jfloat y) {
    (void) env; (void) clazz;
    push(EV_CURSOR_POS, 0, 0, 0, 0, x, y);
}

BRIDGE(void, sendScroll)(JNIEnv *env, jclass clazz, jfloat x, jfloat y) {
    (void) env; (void) clazz;
    push(EV_SCROLL, 0, 0, 0, 0, x, y);
}

BRIDGE(void, sendFocus)(JNIEnv *env, jclass clazz, jboolean focused) {
    (void) env; (void) clazz;
    push(EV_FOCUS, focused, 0, 0, 0, 0, 0);
}

BRIDGE(void, gamepadConnected)(JNIEnv *env, jclass clazz, jboolean connected, jstring name) {
    (void) clazz;
    const char *chars = name ? (*env)->GetStringUTFChars(env, name, NULL) : NULL;
    shim_gamepad_connected(connected, chars);
    if (chars) (*env)->ReleaseStringUTFChars(env, name, chars);
}

BRIDGE(void, gamepadState)(JNIEnv *env, jclass clazz, jfloatArray axes, jbyteArray buttons, jint hat) {
    (void) clazz;
    float a[6];
    unsigned char b[15];
    (*env)->GetFloatArrayRegion(env, axes, 0, 6, a);
    (*env)->GetByteArrayRegion(env, buttons, 0, 15, (jbyte *) b);
    shim_gamepad_state(a, b, (unsigned char) hat);
}

BRIDGE(jint, cursorSerial)(JNIEnv *env, jclass clazz) {
    (void) env; (void) clazz;
    return shim_cursor_serial();
}

BRIDGE(jint, cursorMode)(JNIEnv *env, jclass clazz) {
    (void) env; (void) clazz;
    return shim_cursor_mode();
}

/* Returns {width, height, xhot, yhot, argb...} or null for the default pointer. */
BRIDGE(jintArray, cursorImage)(JNIEnv *env, jclass clazz) {
    (void) clazz;
    int width, height, xhot, yhot;
    unsigned char *rgba = shim_cursor_image(&width, &height, &xhot, &yhot);
    if (!rgba) return NULL;
    jintArray result = NULL;
    if (width > 0 && height > 0 && width <= 256 && height <= 256) {
        result = (*env)->NewIntArray(env, 4 + width * height);
        jint header[4] = {width, height, xhot, yhot};
        (*env)->SetIntArrayRegion(env, result, 0, 4, header);
        for (int i = 0; i < width * height; i++) {
            const unsigned char *p = rgba + i * 4;
            jint argb = (jint) (((uint32_t) p[3] << 24) | (p[0] << 16) | (p[1] << 8) | p[2]);
            (*env)->SetIntArrayRegion(env, result, 4 + i, 1, &argb);
        }
    }
    free(rgba);
    return result;
}

/* ------------------------------------------------------------------ JVM launcher */

typedef jint (*jli_launch_fn)(int, char **, int, const char **, int, const char **, const char *,
                              const char *, const char *, const char *, jboolean, jboolean,
                              jboolean, jint);

static char **copy_strings(JNIEnv *env, jobjectArray array, int *count) {
    *count = (*env)->GetArrayLength(env, array);
    char **result = calloc(*count + 1, sizeof(char *));
    for (int i = 0; i < *count; i++) {
        jstring item = (*env)->GetObjectArrayElement(env, array, i);
        const char *chars = (*env)->GetStringUTFChars(env, item, NULL);
        result[i] = strdup(chars);
        (*env)->ReleaseStringUTFChars(env, item, chars);
        (*env)->DeleteLocalRef(env, item);
    }
    return result;
}

static bool load_runtime_library(const char *dir, const char *name, bool required) {
    char path[1024];
    snprintf(path, sizeof(path), "%s/%s", dir, name);
    if (dlopen(path, RTLD_NOW | RTLD_GLOBAL)) return true;
    if (required) LOGE("cannot load %s: %s", path, dlerror());
    return !required;
}

/*
 * env is a list of KEY=VALUE strings. Does not return on success: the Java launcher
 * calls exit() when the game quits.
 */
BRIDGE(jint, launch)(JNIEnv *env, jclass clazz, jstring jre_home, jstring work_dir, jstring log_path,
                     jobjectArray jargs, jobjectArray jenv) {
    (void) clazz;
    const char *home = (*env)->GetStringUTFChars(env, jre_home, NULL);
    const char *cwd = (*env)->GetStringUTFChars(env, work_dir, NULL);
    const char *log_file = (*env)->GetStringUTFChars(env, log_path, NULL);

    log_fd = open(log_file, O_WRONLY | O_CREAT | O_TRUNC | O_APPEND, 0644);
    if (log_fd >= 0) {
        dup2(log_fd, STDOUT_FILENO);
        dup2(log_fd, STDERR_FILENO);
        setvbuf(stdout, NULL, _IOLBF, 0);
        setvbuf(stderr, NULL, _IONBF, 0);
    }

    int env_count;
    char **env_list = copy_strings(env, jenv, &env_count);
    for (int i = 0; i < env_count; i++) {
        char *equals = strchr(env_list[i], '=');
        if (!equals) continue;
        *equals = '\0';
        setenv(env_list[i], equals + 1, 1);
    }

    if (chdir(cwd) != 0) {
        LOGE("cannot enter %s: %s", cwd, strerror(errno));
        return 1;
    }

    /* The dynamic linker read LD_LIBRARY_PATH before we changed it, so tell it again. */
    const char *library_path = getenv("LD_LIBRARY_PATH");
    void (*update_path)(const char *) = dlsym(RTLD_DEFAULT, "android_update_LD_LIBRARY_PATH");
    if (!update_path) {
        void *libdl = dlopen("libdl.so", RTLD_NOW);
        if (libdl) update_path = dlsym(libdl, "__loader_android_update_LD_LIBRARY_PATH");
    }
    if (update_path && library_path) update_path(library_path);

    char dir[1024], server_dir[1100];
    snprintf(dir, sizeof(dir), "%s/lib", home);
    snprintf(server_dir, sizeof(server_dir), "%s/server", dir);
    if (!load_runtime_library(dir, "libjli.so", true)) return 2;
    if (!load_runtime_library(server_dir, "libjvm.so", true)) return 3;
    const char *runtime_libs[] = {"libverify.so", "libjava.so", "libnet.so", "libnio.so",
                                  "libawt.so", "libawt_headless.so", "libfreetype.so",
                                  "libfontmanager.so"};
    for (size_t i = 0; i < sizeof(runtime_libs) / sizeof(runtime_libs[0]); i++)
        load_runtime_library(dir, runtime_libs[i], false);

    int argc;
    char **argv = copy_strings(env, jargs, &argc);

    /* HotSpot installs its own handlers and must not inherit ART's. */
    struct sigaction action;
    memset(&action, 0, sizeof(action));
    for (int signal_number = 1; signal_number < NSIG; signal_number++) {
        action.sa_handler = signal_number == SIGSEGV ? SIG_IGN : SIG_DFL;
        sigaction(signal_number, &action, NULL);
    }

    void *jli = dlopen("libjli.so", RTLD_NOW | RTLD_GLOBAL);
    jli_launch_fn launch = jli ? (jli_launch_fn) dlsym(jli, "JLI_Launch") : NULL;
    if (!launch) {
        LOGE("JLI_Launch not found: %s", dlerror());
        return 4;
    }
    LOGI("starting Java with %d arguments", argc);
    return launch(argc, argv, 0, NULL, 0, NULL, "17", "17", argv[0], argv[0],
                  JNI_FALSE, JNI_TRUE, JNI_FALSE, 0);
}

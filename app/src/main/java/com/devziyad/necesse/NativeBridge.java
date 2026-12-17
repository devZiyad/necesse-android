package com.devziyad.necesse;

import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.view.Surface;

import java.nio.charset.StandardCharsets;

/** JNI entry points implemented in libglfw.so (the GLFW replacement and JVM launcher). */
final class NativeBridge {
    static final int RELEASE = 0, PRESS = 1, REPEAT = 2;

    private static Context context;
    private static volatile Runnable firstFrameListener;

    static void load(Context appContext) {
        context = appContext;
        System.loadLibrary("glfw");
    }

    static void setFirstFrameListener(Runnable listener) {
        firstFrameListener = listener;
    }

    static native void setSurface(Surface surface);
    static native void resize(int width, int height);
    static native void setPaused(boolean paused);
    static native void setDisplay(int refreshRate, float dpi);
    static native void sendKey(int key, int action, int mods);
    static native void sendChar(int codepoint, int mods);
    static native void sendMouseButton(int button, int action, int mods);
    static native void sendCursorPos(float x, float y);
    static native void sendScroll(float x, float y);
    static native void sendFocus(boolean focused);
    static native void gamepadConnected(boolean connected, String name);
    static native void gamepadState(float[] axes, byte[] buttons, int hat);
    static native int cursorSerial();
    static native int cursorMode();
    static native int[] cursorImage();
    static native int launch(String jreHome, String workDir, String logFile, String[] args, String[] env);

    // Called from native code on the game thread.
    @SuppressWarnings("unused")
    static void setClipboard(byte[] utf8) {
        ClipboardManager clipboard = context.getSystemService(ClipboardManager.class);
        clipboard.setPrimaryClip(ClipData.newPlainText("Necesse", new String(utf8, StandardCharsets.UTF_8)));
    }

    @SuppressWarnings("unused")
    static byte[] getClipboard() {
        ClipboardManager clipboard = context.getSystemService(ClipboardManager.class);
        ClipData clip = clipboard.getPrimaryClip();
        if (clip == null || clip.getItemCount() == 0) return null;
        CharSequence text = clip.getItemAt(0).coerceToText(context);
        return text == null ? null : text.toString().getBytes(StandardCharsets.UTF_8);
    }

    @SuppressWarnings("unused")
    static void onFirstFrame() {
        Runnable listener = firstFrameListener;
        if (listener != null) listener.run();
    }
}

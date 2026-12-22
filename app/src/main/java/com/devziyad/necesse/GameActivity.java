package com.devziyad.necesse;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Point;
import android.graphics.SurfaceTexture;
import android.hardware.input.InputManager;
import android.net.Uri;
import android.os.Bundle;
import android.util.Log;
import android.view.Display;
import android.view.InputDevice;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.Surface;
import android.view.TextureView;
import android.view.View;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.view.inputmethod.InputMethodManager;
import android.widget.FrameLayout;
import android.widget.TextView;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.TimeZone;

/** Hosts the game's surface and input in its own process, which dies with the JVM. */
public class GameActivity extends Activity implements TextureView.SurfaceTextureListener, InputManager.InputDeviceListener {
    static final String EXTRA_SELF_TEST = "selfTest";
    static final String EXTRA_LAUNCH_ID = "launchId";
    /* Made by the game's patched Runtime.exec when the game asks to restart itself. */
    private static final String RESTART_FILE = "restart";
    private static final String OPEN_URL_FILE = "open-url";
    private static final String TAG = "Necesse";
    private File selfTest;

    private TouchOverlay overlay;
    private TextView loading;
    private final GamepadState gamepad = new GamepadState();
    private Surface surface;
    private boolean gameStarted;
    private int renderWidth, renderHeight;

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        if (!claimLaunch()) {
            finish();
            return;
        }
        NativeBridge.load(getApplicationContext());
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        WindowManager.LayoutParams params = getWindow().getAttributes();
        params.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
        getWindow().setAttributes(params);

        computeRenderSize();

        // A TextureView, not a SurfaceView: a SurfaceView reports the panel's rotation to
        // Vulkan, Zink does not pre-rotate, and the picture arrives sideways and stretched.
        TextureView view = new TextureView(this);
        view.setSurfaceTextureListener(this);

        overlay = new TouchOverlay(this, renderWidth, renderHeight, this::toggleKeyboard);

        loading = new TextView(this);
        loading.setText("Starting Necesse…\nThe first start takes longer.");
        loading.setTextColor(0xffffffff);
        loading.setGravity(android.view.Gravity.CENTER);

        FrameLayout root = new FrameLayout(this);
        root.addView(view);
        root.addView(loading);
        root.addView(overlay);
        setContentView(root);
        overlay.requestFocus();
        new File(getFilesDir(), RESTART_FILE).delete();
        new File(getFilesDir(), OPEN_URL_FILE).delete();
        overlay.post(openLinks);

        NativeBridge.setFirstFrameListener(() -> runOnUiThread(() -> loading.setVisibility(View.GONE)));

        InputManager inputs = getSystemService(InputManager.class);
        inputs.registerInputDeviceListener(this, null);
        updateGamepadPresence();
    }

    /**
     * The JVM ends this process when the game exits, and Android then recreates the
     * activity from the same intent. Each launch request is honoured only once.
     */
    private boolean claimLaunch() {
        long id = getIntent().getLongExtra(EXTRA_LAUNCH_ID, 0);
        // Restarting ends this process; Android then recreates the activity, and that is wanted.
        if (new File(getFilesDir(), RESTART_FILE).delete()) return id != 0;
        File marker = new File(getFilesDir(), "last-launch");
        String text = Long.toString(id);
        try {
            if (marker.isFile() && text.equals(new String(Files.readAllBytes(marker.toPath()), StandardCharsets.UTF_8)))
                return false;
            Files.write(marker.toPath(), text.getBytes(StandardCharsets.UTF_8));
        } catch (IOException e) {
            Log.w(TAG, "cannot record launch", e);
        }
        return id != 0;
    }

    /** The panel is rendered at a reduced size and scaled up by the compositor. */
    private void computeRenderSize() {
        Display display = getSystemService(WindowManager.class).getDefaultDisplay();
        Point size = new Point();
        display.getRealSize(size);
        int longSide = Math.max(size.x, size.y), shortSide = Math.min(size.x, size.y);
        int wanted = AppFiles.prefs(this).getInt("height", 720);
        renderHeight = wanted == 0 || wanted > shortSide ? shortSide : wanted;
        renderWidth = Math.round((float) longSide * renderHeight / shortSide) & ~1;
        float dpi = getResources().getDisplayMetrics().densityDpi * (float) renderHeight / shortSide;
        NativeBridge.setDisplay(Math.round(display.getRefreshRate()), dpi);
    }

    @Override
    public void onSurfaceTextureAvailable(SurfaceTexture texture, int viewWidth, int viewHeight) {
        if (viewWidth < viewHeight) return; // wait for the landscape layout
        attachSurface(texture);
    }

    @Override
    public void onSurfaceTextureSizeChanged(SurfaceTexture texture, int viewWidth, int viewHeight) {
        if (viewWidth < viewHeight) return;
        // TextureView resets the buffer to the view's size on every layout change.
        texture.setDefaultBufferSize(renderWidth, renderHeight);
        if (surface == null) attachSurface(texture);
    }

    @Override
    public void onSurfaceTextureUpdated(SurfaceTexture texture) {
    }

    @Override
    public boolean onSurfaceTextureDestroyed(SurfaceTexture texture) {
        if (surface != null) {
            overlay.releaseAll();
            NativeBridge.sendFocus(false);
            NativeBridge.setSurface(null); // returns once the renderer has let go
            surface.release();
            surface = null;
        }
        return true;
    }

    private void attachSurface(SurfaceTexture texture) {
        texture.setDefaultBufferSize(renderWidth, renderHeight);
        surface = new Surface(texture);
        NativeBridge.setSurface(surface);
        NativeBridge.resize(renderWidth, renderHeight);
        NativeBridge.sendFocus(true);
        if (!gameStarted) {
            gameStarted = true;
            startGame();
        }
    }

    /* The game's patched Desktop.browse writes a link to a file. */
    private final Runnable openLinks = new Runnable() {
        @Override
        public void run() {
            File file = new File(getFilesDir(), OPEN_URL_FILE);
            if (file.isFile()) {
                try {
                    String link = new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8).trim();
                    file.delete();
                    Uri uri = Uri.parse(link);
                    String scheme = uri.getScheme();
                    if ("https".equalsIgnoreCase(scheme) || "http".equalsIgnoreCase(scheme))
                        startActivity(new Intent(Intent.ACTION_VIEW, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
                    else Log.w(TAG, "not opening " + link);
                } catch (IOException | RuntimeException e) {
                    Log.w(TAG, "cannot open link", e);
                }
            }
            overlay.postDelayed(this, 300);
        }
    };

    private void startGame() {
        Thread thread = new Thread(null, this::runGame, "necesse-launch", 8L * 1024 * 1024);
        thread.start();
    }

    private void runGame() {
        try {
            RuntimeInstaller.ensureInstalled(this);
            AppFiles.logDir(this).mkdirs();
            AppFiles.homeDir(this).mkdirs();
            File tmp = new File(getCacheDir(), "tmp");
            tmp.mkdirs();

            selfTest = new File(getFilesDir(), "gltest.jar");
            if (getIntent().getBooleanExtra(EXTRA_SELF_TEST, false)) {
                try (InputStream in = getAssets().open("gltest.jar")) {
                    Files.copy(in, selfTest.toPath(), StandardCopyOption.REPLACE_EXISTING);
                }
            }

            SharedPreferences prefs = AppFiles.prefs(this);
            String jre = AppFiles.jreDir(this).getAbsolutePath();
            String libs = getApplicationInfo().nativeLibraryDir;
            DriverManager.Driver driver = DriverManager.find(this, prefs.getString("driver", ""));

            if (!getIntent().getBooleanExtra(EXTRA_SELF_TEST, false)) {
                runOnUiThread(() -> loading.setText("Signing in to Steam…"));
                SteamHost.start(this, SteamLogin.load(this), true);
                runOnUiThread(() -> loading.setText("Checking Workshop mods…"));
                SteamHost.prepareWorkshop();
                runOnUiThread(() -> loading.setText("Starting Necesse…\nThe first start takes longer."));
            }

            int result = NativeBridge.launch(jre, AppFiles.gameDir(this).getAbsolutePath(),
                    AppFiles.logFile(this).getAbsolutePath(),
                    javaArguments(jre, libs, tmp, prefs), environment(jre, libs, tmp, driver));
            Log.i(TAG, "Java launcher returned " + result);
            if (result == 0 && new File(getFilesDir(), RESTART_FILE).isFile()) {
                // The game asked to restart. A JVM cannot start twice in one process, so have the launcher
                // (which lives in the other process) start a new game once this one is gone.
                runOnUiThread(() -> {
                    startActivity(new Intent(this, LauncherActivity.class)
                            .putExtra(LauncherActivity.EXTRA_RELAUNCH, true));
                    finish();
                });
                return;
            }
            if (result == 0) {
                // The game quit. Closing the activity ends this process, Steam client included.
                runOnUiThread(this::finish);
                return;
            }
            runOnUiThread(() -> loading.setText("Necesse stopped with an error (code " + result
                    + ").\nSee the last log in the launcher."));
        } catch (Exception e) {
            Log.e(TAG, "launch failed", e);
            // The launcher's "Show last log" is where the user looks, and Java has not started one yet.
            try {
                AppFiles.logDir(this).mkdirs();
                Files.write(AppFiles.logFile(this).toPath(),
                        ("Launch failed: " + e.getMessage() + "\n").getBytes(StandardCharsets.UTF_8));
            } catch (IOException ignored) {
                Log.w(TAG, "cannot write the log", ignored);
            }
            runOnUiThread(() -> loading.setText("Launch failed: " + e.getMessage()));
        }
    }

    private String[] javaArguments(String jre, String libs, File tmp, SharedPreferences prefs) {
        List<String> args = new ArrayList<>();
        args.add(jre + "/bin/java");
        args.add("-Xms512M");
        args.add("-Xmx" + prefs.getInt("memory", 2048) + "M");
        Collections.addAll(args,
                "-XX:+UnlockExperimentalVMOptions", "-XX:+UseG1GC", "-XX:+ExplicitGCInvokesConcurrent",
                "-XX:G1NewSizePercent=20", "-XX:G1ReservePercent=20", "-XX:MaxGCPauseMillis=30",
                "-XX:G1HeapRegionSize=16M");
        args.add("-XX:ActiveProcessorCount=" + Runtime.getRuntime().availableProcessors());
        args.add("-XX:ErrorFile=" + new File(AppFiles.logDir(this), "hs_err.log"));
        args.add("-Djava.home=" + jre);
        args.add("-Djava.io.tmpdir=" + tmp);
        args.add("-Duser.home=" + AppFiles.homeDir(this));
        args.add("-Duser.timezone=" + TimeZone.getDefault().getID());
        args.add("-Duser.language=" + Locale.getDefault().getLanguage());
        args.add("-Dos.name=Linux");
        args.add("-Djava.awt.headless=true");
        // The game restarts itself by running a second Java and opens links through the desktop. Neither
        // exists here, so two patched classes (tools/build-patches.sh) hand both to this app.
        File base = new File(jre, "lib/necesse-base.jar"), desktop = new File(jre, "lib/necesse-desktop.jar");
        if (base.isFile()) args.add("--patch-module=java.base=" + base);
        if (desktop.isFile()) args.add("--patch-module=java.desktop=" + desktop);
        args.add("-Dnecesse.restart=" + new File(getFilesDir(), RESTART_FILE));
        args.add("-Dnecesse.openurl=" + new File(getFilesDir(), OPEN_URL_FILE));
        args.add("-Djava.library.path=" + libs);
        args.add("-Dorg.lwjgl.librarypath=" + libs);
        args.add("-Dorg.lwjgl.glfw.libname=" + libs + "/libglfw.so");
        args.add("-Dorg.lwjgl.opengl.libname=" + libs
                + (AppFiles.nativeGl(this) ? "/libglfw.so" : "/libglxshim.so"));
        args.add("-Dorg.lwjgl.openal.libname=" + libs + "/libopenal.so");
        args.add("-Dorg.lwjgl.system.SharedLibraryExtractPath=" + tmp);
        args.add("-Djna.boot.library.path=" + libs);
        args.add("-Djna.nounpack=true");
        args.add("-Djna.tmpdir=" + tmp);
        if (getIntent().getBooleanExtra(EXTRA_SELF_TEST, false)) args.add("-Dorg.lwjgl.util.Debug=true");
        // Mods patch the game through a Java agent. Attaching one to a running JVM fails here (Android
        // keeps SIGQUIT for itself), so load the game's own copy of it from the start.
        File[] agents = new File(AppFiles.gameDir(this), "lib").listFiles(
                (dir, name) -> name.startsWith("byte-buddy-agent") && name.endsWith(".jar"));
        if (agents != null && agents.length > 0) args.add("-javaagent:" + agents[0].getAbsolutePath());
        args.add("-cp");
        if (getIntent().getBooleanExtra(EXTRA_SELF_TEST, false)) {
            args.add(selfTest.getAbsolutePath() + ":lib/lwjgl-3.4.1.jar:lib/lwjgl-glfw-3.4.1.jar"
                    + ":lib/lwjgl-opengl-3.4.1.jar:lib/lwjgl-openal-3.4.1.jar");
            args.add("GlTest");
        } else {
            args.add("Necesse.jar");
            // The entry point named in the game jar's manifest.
            args.add("StartSteamClient");
        }
        String extra = prefs.getString("arguments", "").trim();
        if (!extra.isEmpty()) Collections.addAll(args, extra.split("\\s+"));
        return args.toArray(new String[0]);
    }

    private String[] environment(String jre, String libs, File tmp, DriverManager.Driver driver) {
        List<String> env = new ArrayList<>();
        env.add("HOME=" + AppFiles.homeDir(this));
        env.add("TMPDIR=" + tmp);
        env.add("JAVA_HOME=" + jre);
        env.add("LD_LIBRARY_PATH=" + jre + "/lib/server:" + jre + "/lib:" + libs);
        env.add("NECESSE_NATIVE_DIR=" + libs);
        boolean nativeGl = AppFiles.nativeGl(this);
        env.add("NECESSE_NATIVE_GL=" + (nativeGl ? "1" : "0"));
        env.add("NECESSE_EGL=" + (nativeGl ? "libEGL.so" : libs + "/libEGL_mesa.so"));
        env.add("POJAVEXEC_EGL=" + libs + "/libEGL_mesa.so"); // read by libglxshim
        env.add("LIBGL_DRIVERS_PATH=" + libs);
        env.add("MESA_LOADER_DRIVER_OVERRIDE=zink");
        env.add("GALLIUM_DRIVER=zink");
        env.add("MESA_ANDROID_NO_KMS_SWRAST=1");
        env.add("MESA_GL_VERSION_OVERRIDE=4.6COMPAT");
        env.add("MESA_GLSL_VERSION_OVERRIDE=460");
        env.add("MESA_GLSL_CACHE_DIR=" + getCacheDir());
        env.add("force_glsl_extensions_warn=true");
        env.add("allow_higher_compat_version=true");
        env.add("allow_glsl_extension_directive_midshader=true");
        if (driver != null) {
            env.add("NECESSE_DRIVER_DIR=" + driver.dir.getAbsolutePath() + "/");
            env.add("NECESSE_DRIVER_NAME=" + driver.library);
            // Turnip needs this on Samsung's One UI to avoid corrupted frames.
            if (android.os.Build.MANUFACTURER.equalsIgnoreCase("samsung"))
                env.add("FD_DEV_FEATURES=enable_tp_ubwc_flag_hint=1");
        }
        return env.toArray(new String[0]);
    }

    private void toggleKeyboard() {
        InputMethodManager keyboard = (InputMethodManager) getSystemService(Context.INPUT_METHOD_SERVICE);
        overlay.requestFocus();
        WindowInsets insets = overlay.getRootWindowInsets();
        if (insets != null && insets.isVisible(WindowInsets.Type.ime()))
            keyboard.hideSoftInputFromWindow(overlay.getWindowToken(), 0);
        else
            keyboard.showSoftInput(overlay, 0);
    }

    @Override
    public void onWindowFocusChanged(boolean focused) {
        super.onWindowFocusChanged(focused);
        if (!focused) {
            overlay.releaseAll();
            return;
        }
        WindowInsetsController controller = getWindow().getInsetsController();
        if (controller != null) {
            controller.setSystemBarsBehavior(WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
            controller.hide(WindowInsets.Type.systemBars());
        }
    }

    // A TextureView keeps its surface while stopped, so pausing must be explicit.
    @Override
    protected void onStart() {
        super.onStart();
        if (overlay == null) return;
        NativeBridge.setPaused(false);
        NativeBridge.sendFocus(true);
    }

    @Override
    protected void onStop() {
        if (overlay != null) {
            overlay.releaseAll();
            NativeBridge.sendFocus(false);
            NativeBridge.setPaused(true);
        }
        super.onStop();
    }

    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        int code = event.getKeyCode();
        if (code == KeyEvent.KEYCODE_VOLUME_UP || code == KeyEvent.KEYCODE_VOLUME_DOWN
                || code == KeyEvent.KEYCODE_VOLUME_MUTE || code == KeyEvent.KEYCODE_POWER)
            return super.dispatchKeyEvent(event);
        if (event.getAction() == KeyEvent.ACTION_MULTIPLE) return true;
        boolean down = event.getAction() == KeyEvent.ACTION_DOWN;

        if (gamepad.key(event)) {
            if (down) overlay.setControllerMode(true);
            return true;
        }

        // Back, from gesture navigation or a mouse's side button, opens the menu.
        int key = code == KeyEvent.KEYCODE_BACK ? Keys.ESCAPE : Keys.fromAndroid(code);
        int mods = Keys.modifiers(event.getMetaState());
        if (key != Keys.UNKNOWN) {
            int action = !down ? NativeBridge.RELEASE
                    : event.getRepeatCount() > 0 ? NativeBridge.REPEAT : NativeBridge.PRESS;
            NativeBridge.sendKey(key, action, mods);
        }
        if (down && !event.isCtrlPressed()) {
            int character = event.getUnicodeChar();
            if (character >= 32 && character != 127) NativeBridge.sendChar(character, mods);
        }
        return true;
    }

    @Override
    public boolean dispatchGenericMotionEvent(MotionEvent event) {
        if (gamepad.motion(event)) {
            if (gamepad.active()) overlay.setControllerMode(true);
            return true;
        }
        return super.dispatchGenericMotionEvent(event);
    }

    private void updateGamepadPresence() {
        for (int id : InputDevice.getDeviceIds()) {
            InputDevice device = InputDevice.getDevice(id);
            if (device != null && !device.isVirtual() && device.supportsSource(InputDevice.SOURCE_GAMEPAD)
                    && device.supportsSource(InputDevice.SOURCE_JOYSTICK)) {
                NativeBridge.gamepadConnected(true, device.getName());
                return;
            }
        }
        NativeBridge.gamepadConnected(false, null);
        if (overlay != null) overlay.setControllerMode(false);
    }

    @Override
    public void onInputDeviceAdded(int id) { updateGamepadPresence(); }

    @Override
    public void onInputDeviceRemoved(int id) { updateGamepadPresence(); }

    @Override
    public void onInputDeviceChanged(int id) { updateGamepadPresence(); }

    @Override
    protected void onDestroy() {
        if (overlay == null) { // a refused relaunch
            super.onDestroy();
            return;
        }
        getSystemService(InputManager.class).unregisterInputDeviceListener(this);
        super.onDestroy();
        // A JVM cannot be restarted inside a process.
        if (isFinishing()) android.os.Process.killProcess(android.os.Process.myPid());
    }
}

package com.devziyad.necesse;

import android.content.Context;
import android.os.StatFs;
import android.util.Log;

import in.dragonbra.javasteam.depotdownloader.DepotDownloader;
import in.dragonbra.javasteam.depotdownloader.IDownloadListener;
import in.dragonbra.javasteam.depotdownloader.data.AppItem;
import in.dragonbra.javasteam.depotdownloader.data.DownloadItem;
import in.dragonbra.javasteam.enums.EResult;
import in.dragonbra.javasteam.steam.handlers.steamapps.License;
import in.dragonbra.javasteam.steam.handlers.steamapps.callback.LicenseListCallback;
import in.dragonbra.javasteam.steam.handlers.steamuser.LogOnDetails;
import in.dragonbra.javasteam.steam.handlers.steamuser.SteamUser;
import in.dragonbra.javasteam.steam.handlers.steamuser.callback.LoggedOffCallback;
import in.dragonbra.javasteam.steam.handlers.steamuser.callback.LoggedOnCallback;
import in.dragonbra.javasteam.steam.steamclient.SteamClient;
import in.dragonbra.javasteam.steam.steamclient.callbackmgr.CallbackManager;
import in.dragonbra.javasteam.steam.steamclient.callbacks.ConnectedCallback;
import in.dragonbra.javasteam.steam.steamclient.callbacks.DisconnectedCallback;
import in.dragonbra.javasteam.steam.steamclient.configuration.SteamConfiguration;
import in.dragonbra.javasteam.util.log.LogListener;
import in.dragonbra.javasteam.util.log.LogManager;

import okhttp3.OkHttpClient;

import java.io.File;
import java.io.IOException;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

/**
 * Downloads and updates the game from Steam's content servers, as the signed-in account.
 *
 * Steam itself decides whether the account owns Necesse; nothing here can get around that. The depot
 * downloader remembers which manifest is installed, so an update fetches only what changed, and an
 * interrupted download is checked in full the next time.
 *
 * One download runs at a time, in the main process, started from {@link GameFilesService}. The screen
 * reads the public fields.
 */
final class GameFiles {
    static final int APP_ID = 1169040;
    /** The game folder without its own Java, which this app replaces. */
    private static final String EXCLUDE_JRE = "(?!jre/).*";
    private static final long MIN_FREE_BYTES = 1_300_000_000L;
    private static final String TAG = "GameFiles";

    enum State { IDLE, RUNNING, DONE, FAILED }

    static volatile State state = State.IDLE;
    /** What is happening, or the result once it is over. */
    static volatile String message = "";
    static volatile String file = "";
    /** 0 to 1 for the depot being downloaded; negative while unknown. */
    static volatile float progress = -1;
    static volatile long downloadedBytes;
    static volatile boolean cancelled;

    private static final long STALL_MS = 120_000;
    private static volatile long lastActivity;
    private static boolean logging;
    private static boolean bouncyCastleReady;
    private static volatile Runnable onChange;
    private static volatile DepotDownloader downloader;
    private static volatile SteamClient client;
    private static File logFile;

    private GameFiles() {}

    static boolean running() { return state == State.RUNNING; }

    /** Called from any thread whenever the public fields change. */
    static void setOnChange(Runnable listener) { onChange = listener; }

    static void cancel() {
        cancelled = true;
        DepotDownloader d = downloader;
        SteamClient c = client;
        if (d != null) try { d.close(); } catch (Exception ignored) { Log.w(TAG, "close", ignored); }
        if (c != null) try { c.disconnect(); } catch (Exception ignored) { Log.w(TAG, "disconnect", ignored); }
    }

    /** Claims the single download slot. False if one is already running. */
    static synchronized boolean begin() {
        if (state == State.RUNNING) return false;
        state = State.RUNNING;
        message = "Starting\u2026";
        file = "";
        progress = -1;
        downloadedBytes = 0;
        cancelled = false;
        lastActivity = System.currentTimeMillis();
        return true;
    }

    private static void update(String text) {
        message = text;
        Log.i(TAG, text);
        note(text);
        changed();
    }

    private static void changed() {
        lastActivity = System.currentTimeMillis();
        Runnable r = onChange;
        if (r != null) r.run();
    }

    private static void note(String text) {
        File f = logFile;
        if (f == null) return;
        try {
            Files.write(f.toPath(), (text + "\n").getBytes(StandardCharsets.UTF_8),
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (IOException ignored) {
            // The log is a convenience; do not fail a download over it.
        }
    }

    private static void finish(State result, String text) {
        message = text;
        state = result;
        Log.i(TAG, result + ": " + text);
        note(result + ": " + text);
        changed();
    }

    /**
     * Blocks until the download is over. Call begin() first. Never throws; the outcome is in state and message.
     * With verify, every file is checked against Steam's copy, not only what changed.
     */
    static synchronized void run(Context context, boolean verify) {
        useBouncyCastle();
        File game = AppFiles.gameDir(context);
        File logs = AppFiles.logDir(context);
        logs.mkdirs();
        logFile = new File(logs, "download.log");
        try {
            Files.deleteIfExists(logFile.toPath());
        } catch (IOException ignored) {
            Log.w(TAG, "old log", ignored);
        }
        if (!logging) {
            logging = true;
        LogManager.addListener(new LogListener() {
            @Override public void onLog(Class<?> clazz, String text, Throwable t) { note("[" + clazz.getSimpleName() + "] " + text); }
            @Override public void onError(Class<?> clazz, String text, Throwable t) {
                note("[" + clazz.getSimpleName() + "] ERROR " + text + (t == null ? "" : " " + t));
            }
        });
        }
        try {
            game.mkdirs();
            StatFs disk = new StatFs(game.getPath());
            if (disk.getAvailableBytes() < MIN_FREE_BYTES && !AppFiles.hasGame(context)) {
                finish(State.FAILED, "Not enough free space. Necesse needs about "
                        + MIN_FREE_BYTES / 1_000_000_000.0 + " GB; this phone has "
                        + String.format(java.util.Locale.US, "%.1f", disk.getAvailableBytes() / 1e9) + " GB free.");
                return;
            }
            if (!SteamLogin.exists(context)) {
                finish(State.FAILED, "Sign in to Steam first.");
                return;
            }
            download(SteamLogin.load(context), game, verify);
        } catch (Throwable e) {
            Log.e(TAG, "download failed", e);
            note(Log.getStackTraceString(e));
            finish(State.FAILED, cancelled ? "Cancelled." : describe(e));
        } finally {
            downloader = null;
            client = null;
        }
    }

    /**
     * Android has its own cut-down provider named "BC". JavaSteam registers Bouncy Castle under that name,
     * which fails while Android's is there, and it then asks the cut-down one for SHA-1.
     * So: drop Android's, let JavaSteam register its own, then move that one to the end of the list. JavaSteam
     * finds it by name, and everything else (TLS, the key store holding the sign-in) keeps using Android's providers.
     * Bouncy Castle also supplies the BKS key store that TLS setup asks for.
     */
    private static void useBouncyCastle() {
        // Once per process: JavaSteam registers its provider only when its crypto class first loads, so a second
        // pass would remove it and leave Steam's replies undecryptable.
        if (bouncyCastleReady) return;
        bouncyCastleReady = true;
        try {
            java.security.Security.removeProvider("BC");
            Class.forName("in.dragonbra.javasteam.util.crypto.CryptoHelper");
            java.security.Provider bc = java.security.Security.getProvider("BC");
            if (bc != null) {
                java.security.Security.removeProvider("BC");
                java.security.Security.addProvider(bc);
            }
        } catch (ClassNotFoundException | RuntimeException e) {
            Log.w(TAG, "cannot set up Bouncy Castle", e);
        }
    }

    /** For the log: where every thread is, to find out why nothing moves. */
    private static void dumpThreads() {
        StringBuilder out = new StringBuilder("STALLED. Threads:\n");
        for (java.util.Map.Entry<Thread, StackTraceElement[]> entry : Thread.getAllStackTraces().entrySet()) {
            out.append("-- ").append(entry.getKey().getName()).append(' ').append(entry.getKey().getState()).append('\n');
            for (StackTraceElement frame : entry.getValue()) out.append("     ").append(frame).append('\n');
        }
        note(out.toString());
    }

    private static String describe(Throwable e) {
        Throwable root = e;
        while (root.getCause() != null && root.getCause() != root) root = root.getCause();
        String text = root.getMessage();
        return text == null || text.isEmpty() ? root.toString() : text;
    }

    private static void download(SteamLogin login, File game, boolean verify) throws Exception {
        SteamConfiguration configuration = SteamConfiguration.create(builder -> builder.withHttpClient(
                new OkHttpClient.Builder()
                        .connectTimeout(15, TimeUnit.SECONDS)
                        .readTimeout(60, TimeUnit.SECONDS)
                        .writeTimeout(30, TimeUnit.SECONDS)
                        .build()));
        SteamClient steam = new SteamClient(configuration);
        client = steam;
        CallbackManager manager = new CallbackManager(steam);
        SteamUser user = steam.getHandler(SteamUser.class);

        // Written from callbacks (this thread) and the download thread.
        final String[] failure = {null};
        final boolean[] over = {false};
        final long[] deadline = {System.currentTimeMillis() + 45_000};
        final boolean[] downloading = {false};

        update("Connecting to Steam\u2026");
        manager.subscribe(ConnectedCallback.class, cb -> {
            update("Signing in\u2026");
            LogOnDetails details = new LogOnDetails();
            details.setUsername(login.account);
            details.setAccessToken(login.token);
            details.setShouldRememberPassword(true);
            // A second sign-in of the same account with the same id would end the first one.
            details.setLoginID(APP_ID);
            user.logOn(details);
            deadline[0] = System.currentTimeMillis() + 45_000;
        });
        final int[] reconnects = {0};
        manager.subscribe(DisconnectedCallback.class, cb -> {
            if (over[0] || cancelled) return;
            // The first server tried may be unreachable; Steam's server list marks it bad and offers the next.
            if (reconnects[0]++ < 5) {
                update("Reconnecting to Steam\u2026");
                try { Thread.sleep(2000); } catch (InterruptedException ignored) { Thread.currentThread().interrupt(); }
                if (!over[0] && !cancelled) steam.connect();
                return;
            }
            failure[0] = "Lost the connection to Steam. Try again; the download continues where it stopped.";
            over[0] = true;
        });
        manager.subscribe(LoggedOnCallback.class, cb -> {
            if (cb.getResult() != EResult.OK) {
                EResult result = cb.getResult();
                failure[0] = result == EResult.InvalidPassword || result == EResult.AccessDenied
                        || result == EResult.Expired || result == EResult.LoggedInElsewhere
                        ? "Steam did not accept the saved sign-in (" + result + "). Sign out of Steam in the launcher and sign in again."
                        : "Steam sign-in failed: " + result;
                over[0] = true;
                return;
            }
            update("Checking what this account owns\u2026");
            deadline[0] = System.currentTimeMillis() + 60_000;
        });
        manager.subscribe(LoggedOffCallback.class, cb -> {
            if (!over[0] && !cancelled) {
                failure[0] = "Steam ended the session (" + cb.getResult() + ").";
                over[0] = true;
            }
        });
        manager.subscribe(LicenseListCallback.class, cb -> {
            if (downloading[0]) return;
            if (cb.getResult() != EResult.OK) {
                failure[0] = "Could not read the account's games (" + cb.getResult() + ").";
                over[0] = true;
                return;
            }
            downloading[0] = true;
            List<License> licenses = cb.getLicenseList();
            Thread worker = new Thread(() -> {
                try {
                    fetch(steam, licenses, game, verify);
                } catch (Throwable e) {
                    Log.e(TAG, "fetch failed", e);
                    note(Log.getStackTraceString(e));
                    if (failure[0] == null) failure[0] = cancelled ? "Cancelled." : describe(e);
                } finally {
                    over[0] = true;
                }
            }, "game-files");
            worker.start();
        });

        steam.connect();
        try {
            while (!over[0] && !cancelled) {
                manager.runWaitCallbacks(500L);
                if (!downloading[0] && System.currentTimeMillis() > deadline[0]) {
                    failure[0] = "Steam did not answer. Check the connection and try again.";
                    over[0] = true;
                } else if (downloading[0] && System.currentTimeMillis() - lastActivity > STALL_MS) {
                    dumpThreads();
                    failure[0] = "The download stalled and was stopped. Try again; it continues where it stopped.";
                    over[0] = true;
                    DepotDownloader d = downloader;
                    if (d != null) try { d.close(); } catch (Exception ignored) { Log.w(TAG, "close", ignored); }
                }
            }
        } finally {
            try { user.logOff(); } catch (Exception ignored) { Log.w(TAG, "logOff", ignored); }
            try { steam.disconnect(); } catch (Exception ignored) { Log.w(TAG, "disconnect", ignored); }
        }
        if (cancelled) {
            finish(State.FAILED, "Cancelled.");
        } else if (failure[0] != null) {
            finish(State.FAILED, failure[0]);
        }
        // Otherwise fetch() has already reported success.
    }

    private static void fetch(SteamClient steam, List<License> licenses, File game, boolean verify) throws Exception {
        final String[] error = {null};
        final long[] downloaded = {0};
        final boolean[] started = {false};
        try (DepotDownloader depots = new DepotDownloader(steam, licenses, false)) {
            downloader = depots;
            excludeJre(depots, verify);
            depots.addListener(new IDownloadListener() {
                @Override public void onDownloadStarted(DownloadItem item) {
                    started[0] = true;
                    update(verify ? "Checking every file\u2026" : "Checking for updates\u2026");
                }
                @Override public void onStatusUpdate(String text) {
                    // One line per file would flood the screen and the log; show the name as detail instead.
                    if (text.startsWith("Allocating file: ") || text.startsWith("Validating: ")) {
                        file = text.substring(text.indexOf(": ") + 2);
                        changed();
                    } else {
                        update(text);
                    }
                }
                @Override public void onFileCompleted(int depot, String name, float percent) {
                    note("downloaded " + name);
                    file = name;
                    progress = percent;
                    changed();
                }
                @Override public void onChunkCompleted(int depot, float percent, long compressed, long uncompressed) {
                    progress = percent;
                    downloadedBytes = compressed;
                    changed();
                }
                @Override public void onDepotCompleted(int depot, long compressed, long uncompressed) {
                    downloaded[0] += compressed;
                }
                @Override public void onDownloadFailed(DownloadItem item, Throwable t) {
                    Log.e(TAG, "depot download failed", t);
                    note(Log.getStackTraceString(t));
                    error[0] = describe(t);
                }
            });
            depots.add(new AppItem(APP_ID,
                    false, game.getAbsolutePath(), "public", null,
                    false, "linux", false, "64",
                    false, "english", false,
                    List.of(), List.of(), verify, false));
            depots.finishAdding();
            depots.awaitCompletion();

            if (cancelled) throw new IOException("Cancelled.");
            if (error[0] != null) throw new IOException(error[0]);
            if (!started[0]) throw new IOException("Steam did not start the download. This account may not own Necesse.");
            // The filter leaves an empty folder; without the filter this removes the whole extra Java.
            AppFiles.deleteRecursively(new File(game, "jre"));
            AppFiles.deleteRecursively(new File(game, ".DepotDownloader/staging"));
            if (!AppFiles.hasGameIn(game)) {
                throw new IOException("The download finished but Necesse.jar, res.data and lib/ are not all there.");
            }
            progress = 1;
            downloadedBytes = downloaded[0];
            finish(State.DONE, downloaded[0] == 0 ? "Game files are up to date."
                    : "Game files are up to date. Downloaded "
                    + (downloaded[0] < 1_000_000 ? (downloaded[0] + 500) / 1000 + " KB."
                    : (downloaded[0] + 500_000) / 1_000_000 + " MB."));
        }
    }

    /**
     * The depot downloader has a file filter it does not expose, and ignores the item's verify flag.
     * Turning the filter on keeps the Linux depot's own Java (some 100 MB) off the phone. Pinned to the library version in app/build.gradle; if it does not
     * fit, everything is downloaded and the extra folder is deleted afterwards, which still works.
     */
    private static boolean excludeJre(DepotDownloader depots, boolean verify) {
        try {
            Field field = DepotDownloader.class.getDeclaredField("config");
            field.setAccessible(true);
            Object config = field.get(depots);
            Class<?> type = config.getClass();
            String[] getters = {"getInstallPath", "getBetaPassword", "getDownloadAllPlatforms", "getDownloadAllArchs",
                    "getDownloadAllLanguages", "getAndroidEmulation", "getDownloadManifestOnly",
                    "getInstallToGameNameDirectory", "getUsingFileList", "getFilesToDownloadRegex",
                    "getFilesToDownload", "getVerifyAll"};
            Object[] values = new Object[getters.length];
            for (int i = 0; i < getters.length; i++) {
                Method getter = type.getDeclaredMethod(getters[i]);
                getter.setAccessible(true);
                values[i] = getter.invoke(config);
            }
            values[8] = Boolean.TRUE;
            // The item's own verify flag never reaches the downloader's settings in this version.
            values[11] = verify;
            List<kotlin.text.Regex> patterns = new ArrayList<>();
            patterns.add(new kotlin.text.Regex(Pattern.compile(EXCLUDE_JRE)));
            values[9] = patterns;
            Method copy = null;
            for (Method m : type.getDeclaredMethods())
                if (m.getName().equals("copy") && m.getParameterCount() == getters.length) copy = m;
            if (copy == null) throw new NoSuchMethodException("Config.copy");
            copy.setAccessible(true);
            field.set(depots, copy.invoke(config, values));
            return true;
        } catch (ReflectiveOperationException | RuntimeException e) {
            Log.w(TAG, "cannot filter the depot; the extra Java will be deleted afterwards", e);
            note("filter unavailable: " + e);
            return false;
        }
    }
}

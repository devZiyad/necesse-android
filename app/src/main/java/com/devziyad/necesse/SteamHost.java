package com.devziyad.necesse;

import android.content.Context;

import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;

/** Signs in Valve's Steam client inside the game process (steamhost.cpp). */
final class SteamHost {
    private static native String start(String token, String account, long steamId, String home, String certificates,
            boolean online);

    /** After start: opens the Steam API for Workshop downloads. Empty means success. */
    static native String openWorkshop();

    /** After start, before the game: gives the client up to 30 s to have subscribed mods ready. */
    static native void prepareWorkshop();

    /** Returns {subscribed, ready, bytes downloaded, bytes to download}, starting missing downloads. */
    static native long[] checkWorkshop();

    /** With subscribedOf a Steam account number, lists that account's subscriptions instead of searching.
     *  UTF-8 lines of "id, subscribed, subscribers, title", tab separated; null if Steam did not answer. */
    static native byte[] searchWorkshop(String text, long subscribedOf);

    static native void setSubscribed(long item, boolean subscribed);

    /**
     * Returns when Steam is ready for the game, or throws with the reason it is not.
     * With online false, friends see nothing.
     */
    static void start(Context context, SteamLogin login, boolean online) throws IOException {
        File home = new File(context.getFilesDir(), "steam");
        home.mkdirs();
        // The client brings its own OpenSSL, which needs the device's root certificates as one file.
        File certificates = new File(home, "cacert.pem");
        try (OutputStream out = Files.newOutputStream(certificates.toPath())) {
            File[] all = new File("/system/etc/security/cacerts").listFiles();
            if (all != null) for (File certificate : all) Files.copy(certificate.toPath(), out);
        }
        System.loadLibrary("steamhost");
        String error = start(login.token, login.account, login.steamId, home.getPath(), certificates.getPath(),
                online);
        if (!error.isEmpty()) throw new IOException("Steam: " + error);
    }
}

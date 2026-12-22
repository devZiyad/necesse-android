package com.devziyad.necesse;

import android.content.Context;
import android.content.SharedPreferences;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/** Where things live, plus the settings shared by both processes. */
final class AppFiles {
    static File gameDir(Context c) { return new File(c.getExternalFilesDir(null), "game"); }
    static File homeDir(Context c) { return new File(c.getExternalFilesDir(null), "home"); }
    static File logDir(Context c) { return new File(c.getExternalFilesDir(null), "logs"); }
    static File logFile(Context c) { return new File(logDir(c), "latest.log"); }
    static File jreDir(Context c) { return new File(c.getFilesDir(), "jre"); }
    static File driversDir(Context c) { return new File(c.getFilesDir(), "drivers"); }

    static boolean hasGame(Context c) { return hasGameIn(gameDir(c)); }

    static boolean hasGameIn(File game) {
        return new File(game, "Necesse.jar").isFile() && new File(game, "res.data").isFile()
                && new File(game, "lib").isDirectory();
    }

    /**
     * True if a download from Steam was interrupted: the downloader marks the install unverified while it works
     * and only records the real version at the end. A game imported or copied by hand has no such record.
     */
    static boolean incomplete(Context c) {
        File config = new File(gameDir(c), ".DepotDownloader/depot.config");
        if (!config.isFile()) return false;
        try {
            org.json.JSONObject ids = new org.json.JSONObject(new String(Files.readAllBytes(config.toPath()),
                    java.nio.charset.StandardCharsets.UTF_8)).getJSONObject("installedManifestIDs");
            for (java.util.Iterator<String> it = ids.keys(); it.hasNext(); )
                if (ids.getLong(it.next()) == Long.MAX_VALUE) return true;
            return false;
        } catch (IOException | org.json.JSONException e) {
            return false;
        }
    }

    /** The device's own desktop OpenGL instead of Zink on Vulkan. */
    static boolean nativeGl(Context c) { return prefs(c).getBoolean("nativeGl", false); }

    static SharedPreferences prefs(Context c) {
        // MODE_MULTI_PROCESS is not needed: the game process reads once, at start.
        return c.getSharedPreferences("settings", Context.MODE_PRIVATE);
    }

    static void deleteRecursively(File file) {
        File[] children = file.listFiles();
        if (children != null) for (File child : children) deleteRecursively(child);
        file.delete();
    }

    /** Extracts a zip, refusing entries that would escape the target directory. */
    static void unzip(InputStream source, File target) throws IOException {
        String root = target.getCanonicalPath() + File.separator;
        try (ZipInputStream zip = new ZipInputStream(source)) {
            for (ZipEntry entry; (entry = zip.getNextEntry()) != null; ) {
                File out = new File(target, entry.getName());
                if (!out.getCanonicalPath().startsWith(root))
                    throw new IOException("Unsafe path in zip: " + entry.getName());
                if (entry.isDirectory()) {
                    Files.createDirectories(out.toPath());
                } else {
                    Files.createDirectories(out.getParentFile().toPath());
                    Files.copy(zip, out.toPath(), StandardCopyOption.REPLACE_EXISTING);
                }
            }
        }
    }
}

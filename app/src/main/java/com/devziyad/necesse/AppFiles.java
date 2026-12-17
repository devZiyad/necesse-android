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

    static boolean hasGame(Context c) {
        File game = gameDir(c);
        return new File(game, "Necesse.jar").isFile() && new File(game, "res.data").isFile()
                && new File(game, "lib").isDirectory();
    }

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

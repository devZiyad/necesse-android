package com.devziyad.necesse;

import android.content.Context;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

/** Unpacks the bundled Java runtime on first start and after it changes. */
final class RuntimeInstaller {
    static synchronized void ensureInstalled(Context context) throws IOException {
        String wanted;
        try (InputStream in = context.getAssets().open("jre.version")) {
            wanted = new String(in.readAllBytes(), StandardCharsets.UTF_8).trim();
        }
        File target = AppFiles.jreDir(context);
        File marker = new File(target, ".installed");
        if (marker.isFile() && wanted.equals(new String(Files.readAllBytes(marker.toPath()), StandardCharsets.UTF_8)))
            return;
        AppFiles.deleteRecursively(target);
        Files.createDirectories(target.toPath());
        try (InputStream in = context.getAssets().open("jre.zip")) {
            AppFiles.unzip(in, target);
        }
        Files.write(marker.toPath(), wanted.getBytes(StandardCharsets.UTF_8));
    }
}

package com.devziyad.necesse;

import android.content.Context;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;

/** Custom Vulkan (Turnip) drivers in the AdrenoTools package format. */
final class DriverManager {
    static final String[] SOURCES = {
            "MrPurple666/purple-turnip",
            "K11MCH1/AdrenoToolsDrivers",
            "StevenMXZ/Adreno-Tools-Drivers",
            "The412Banner/Banners-Turnip",
    };

    static final class Driver {
        final String id, name, library;
        final File dir;

        Driver(File dir, String name, String library) {
            this.id = dir.getName();
            this.dir = dir;
            this.name = name;
            this.library = library;
        }
    }

    static final class Download {
        final String name, url;

        Download(String name, String url) {
            this.name = name;
            this.url = url;
        }
    }

    static List<Driver> installed(Context context) {
        List<Driver> drivers = new ArrayList<>();
        File[] dirs = AppFiles.driversDir(context).listFiles(File::isDirectory);
        if (dirs == null) return drivers;
        for (File dir : dirs) {
            Driver driver = read(dir);
            if (driver != null) drivers.add(driver);
        }
        return drivers;
    }

    static Driver find(Context context, String id) {
        for (Driver driver : installed(context)) if (driver.id.equals(id)) return driver;
        return null;
    }

    private static Driver read(File dir) {
        try {
            String text = new String(Files.readAllBytes(new File(dir, "meta.json").toPath()), StandardCharsets.UTF_8);
            JSONObject meta = new JSONObject(text);
            String library = meta.getString("libraryName");
            if (library.contains("/") || !new File(dir, library).isFile()) return null;
            return new Driver(dir, meta.optString("name", dir.getName()), library);
        } catch (IOException | JSONException e) {
            return null;
        }
    }

    static Driver install(Context context, InputStream zip, String fileName) throws IOException {
        String id = fileName.replaceAll("(?i)\\.zip$", "").replaceAll("[^A-Za-z0-9._-]", "_");
        if (id.isEmpty() || id.startsWith(".")) id = "driver" + System.currentTimeMillis();
        File dir = new File(AppFiles.driversDir(context), id);
        AppFiles.deleteRecursively(dir);
        Files.createDirectories(dir.toPath());
        AppFiles.unzip(zip, dir);
        Driver driver = read(dir);
        if (driver == null) {
            AppFiles.deleteRecursively(dir);
            throw new IOException("Not an AdrenoTools driver package (needs meta.json and its library)");
        }
        return driver;
    }

    static List<Download> releases(String repository) throws IOException, JSONException {
        HttpURLConnection connection = open("https://api.github.com/repos/" + repository + "/releases?per_page=15");
        String body;
        try (InputStream in = connection.getInputStream()) {
            body = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } finally {
            connection.disconnect();
        }
        List<Download> result = new ArrayList<>();
        JSONArray releases = new JSONArray(body);
        for (int i = 0; i < releases.length(); i++) {
            JSONArray assets = releases.getJSONObject(i).getJSONArray("assets");
            for (int j = 0; j < assets.length(); j++) {
                JSONObject asset = assets.getJSONObject(j);
                String name = asset.getString("name");
                if (name.toLowerCase().endsWith(".zip"))
                    result.add(new Download(name, asset.getString("browser_download_url")));
            }
        }
        return result;
    }

    static Driver download(Context context, Download download) throws IOException {
        if (!download.url.startsWith("https://github.com/")) throw new IOException("Unexpected download host");
        HttpURLConnection connection = open(download.url);
        try (InputStream in = connection.getInputStream()) {
            return install(context, in, download.name);
        } finally {
            connection.disconnect();
        }
    }

    private static HttpURLConnection open(String url) throws IOException {
        HttpURLConnection connection = (HttpURLConnection) new URL(url).openConnection();
        connection.setRequestProperty("User-Agent", "necesse-launcher");
        connection.setConnectTimeout(15000);
        connection.setReadTimeout(30000);
        if (connection.getResponseCode() != 200)
            throw new IOException("HTTP " + connection.getResponseCode() + " from " + connection.getURL().getHost());
        return connection;
    }
}

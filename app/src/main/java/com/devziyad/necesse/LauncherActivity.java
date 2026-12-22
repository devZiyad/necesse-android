package com.devziyad.necesse;

import android.app.Activity;
import android.app.ActivityManager;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Bundle;
import android.provider.OpenableColumns;
import android.text.InputType;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.function.Consumer;

public class LauncherActivity extends Activity {
    private static final int PICK_DRIVER = 1, PICK_GAME = 2;
    static final int[] HEIGHTS = {0, 1080, 900, 720, 540};
    private static final String[] RENDERERS = {"Zink (Vulkan)", "Native OpenGL (NVIDIA Tegra only)"};
    static final int[] MEMORY = {1536, 2048, 3072, 4096};

    private TextView status;
    private Button rendererButton, driverButton, resolutionButton, memoryButton, playButton, steamButton;

    static final String EXTRA_RELAUNCH = "relaunch";

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        if (getIntent().getBooleanExtra(EXTRA_RELAUNCH, false)) {
            relaunchWhenGone();
            return;
        }
        // Opening the icon while a game runs must return to it, not stack a launcher on top.
        if (!isTaskRoot()) {
            finish();
            return;
        }
        LinearLayout column = new LinearLayout(this);
        column.setOrientation(LinearLayout.VERTICAL);
        int padding = dp(20);
        column.setPadding(padding, padding, padding, padding);
        column.setFitsSystemWindows(true);

        TextView title = new TextView(this);
        title.setText("Necesse");
        title.setTextSize(28);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        column.addView(title);

        status = new TextView(this);
        status.setPadding(0, dp(8), 0, dp(12));
        column.addView(status);

        playButton = button(column, "Play", v -> {
            if (GameFiles.running()) toast("Game files are still downloading");
            else if (SteamLogin.exists(this)) startGame(false);
            else signIn();
        });
        steamButton = button(column, "", v -> {
            if (SteamLogin.exists(this)) confirmSignOut();
            else signIn();
        });
        rendererButton = button(column, "", v -> chooseRenderer());
        driverButton = button(column, "", v -> chooseDriver());
        button(column, "Download GPU driver", v -> chooseSource());
        button(column, "Install GPU driver from zip", v -> pick(PICK_DRIVER));
        resolutionButton = button(column, "", v -> chooseResolution());
        memoryButton = button(column, "", v -> chooseMemory());
        button(column, "Extra game arguments", v -> editArguments());
        button(column, "Workshop mods", v -> {
            if (!SteamLogin.exists(this)) signIn();
            else if (gameRunning()) toast("Close the game first");
            else startActivity(new Intent(this, ModsActivity.class));
        });
        button(column, "Download or update game files", v -> {
            if (!SteamLogin.exists(this)) signIn();
            else if (gameRunning()) toast("Close the game first");
            else startActivity(new Intent(this, GameFilesActivity.class));
        });
        button(column, "Import game files from zip", v -> pick(PICK_GAME));
        button(column, "Show last log", v -> showLog());
        button(column, "Graphics and input self-test", v -> startGame(true));

        ScrollView scroll = new ScrollView(this);
        scroll.addView(column);
        setContentView(scroll);

        AppFiles.gameDir(this).mkdirs();
        AppFiles.homeDir(this).mkdirs();
    }

    private void startGame(boolean selfTest) {
        startActivity(new Intent(this, GameActivity.class)
                .putExtra(GameActivity.EXTRA_SELF_TEST, selfTest)
                .putExtra(GameActivity.EXTRA_LAUNCH_ID, System.currentTimeMillis()));
    }

    @Override
    protected void onResume() {
        super.onResume();
        refresh();
    }

    private void refresh() {
        SharedPreferences prefs = AppFiles.prefs(this);
        boolean game = AppFiles.hasGame(this);
        boolean unfinished = game && AppFiles.incomplete(this);
        if (unfinished) game = false;
        status.setText(unfinished ? "The last game download did not finish. Open \"Download or update game files\""
                + " and choose Check for updates."
                : game ? "Game files found."
                : "Game files missing. Use \"Download or update game files\" (needs Steam sign-in and a copy of Necesse"
                + " on your account), or copy Necesse.jar, res.data, lib/ and locale/ to\n"
                + AppFiles.gameDir(this) + "\nor import a zip of the game folder.");
        playButton.setEnabled(game);
        steamButton.setText(SteamLogin.exists(this) ? "Sign out of Steam" : "Sign in to Steam");
        DriverManager.Driver driver = DriverManager.find(this, prefs.getString("driver", ""));
        boolean nativeGl = AppFiles.nativeGl(this);
        rendererButton.setText("Renderer: " + RENDERERS[nativeGl ? 1 : 0]);
        driverButton.setText("GPU driver: " + (nativeGl || driver == null ? "System" : driver.name));
        driverButton.setEnabled(!nativeGl); // the choice is a Vulkan driver, for Zink
        int height = prefs.getInt("height", 720);
        resolutionButton.setText("Render resolution: " + (height == 0 ? "Native" : height + "p"));
        memoryButton.setText("Java memory: " + prefs.getInt("memory", 2048) + " MB");
    }

    private Button button(LinearLayout parent, String text, View.OnClickListener listener) {
        Button button = new Button(this);
        button.setText(text);
        button.setAllCaps(false);
        button.setOnClickListener(listener);
        parent.addView(button, new LinearLayout.LayoutParams(-1, -2));
        return button;
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    private void list(String title, List<String> items, Consumer<Integer> onPick) {
        new AlertDialog.Builder(this).setTitle(title)
                .setItems(items.toArray(new String[0]), (d, which) -> onPick.accept(which))
                .show();
    }

    private void chooseRenderer() {
        list("Renderer", List.of(RENDERERS), which -> {
            AppFiles.prefs(this).edit().putBoolean("nativeGl", which == 1).apply();
            refresh();
        });
    }

    private void chooseDriver() {
        List<DriverManager.Driver> drivers = DriverManager.installed(this);
        List<String> names = new ArrayList<>();
        names.add("System");
        for (DriverManager.Driver driver : drivers) names.add(driver.name);
        list("GPU driver", names, which -> {
            AppFiles.prefs(this).edit()
                    .putString("driver", which == 0 ? "" : drivers.get(which - 1).id).apply();
            refresh();
        });
    }

    /** The game restarted itself: start it again once its old process has ended. */
    private void relaunchWhenGone() {
        View blank = new View(this);
        setContentView(blank);
        Runnable[] wait = new Runnable[1];
        int[] tries = {0};
        wait[0] = () -> {
            if (gameRunning() && ++tries[0] < 100) {
                blank.postDelayed(wait[0], 200);
                return;
            }
            startGame(false);
            finish();
        };
        blank.post(wait[0]);
    }

    private boolean gameRunning() {
        List<ActivityManager.RunningAppProcessInfo> processes = getSystemService(ActivityManager.class)
                .getRunningAppProcesses();
        if (processes != null)
            for (ActivityManager.RunningAppProcessInfo process : processes)
                if (process.processName.endsWith(":game")) return true;
        return false;
    }

    private void signIn() {
        EditText account = new EditText(this);
        account.setHint("Steam account name");
        account.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        EditText password = new EditText(this);
        password.setHint("Password");
        password.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        LinearLayout fields = new LinearLayout(this);
        fields.setOrientation(LinearLayout.VERTICAL);
        fields.setPadding(dp(20), 0, dp(20), 0);
        fields.addView(account);
        fields.addView(password);
        new AlertDialog.Builder(this).setTitle("Sign in to Steam")
                .setMessage("Sent encrypted to Valve only. The password is not saved.")
                .setView(fields)
                .setPositiveButton("Sign in", (d, w) -> {
                    String name = account.getText().toString().trim(), secret = password.getText().toString();
                    background("Contacting Steam…", () -> SteamAuth.begin(name, secret), this::confirmSignIn);
                })
                .setNegativeButton("Cancel", null).show();
    }

    /** Waits for approval in the Steam app, or for a Steam Guard code. */
    private void confirmSignIn(SteamAuth auth) {
        EditText code = new EditText(this);
        code.setHint("Steam Guard code");
        code.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS
                | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        AlertDialog.Builder builder = new AlertDialog.Builder(this).setTitle("Confirm the sign-in")
                .setMessage(auth.wantsApproval() ? "Approve it in the Steam app, then come back here."
                        : auth.acceptsCode() ? "Enter your Steam Guard code." : "Waiting for Steam…")
                .setNegativeButton("Cancel", null).setCancelable(false);
        if (auth.acceptsCode()) builder.setView(code).setPositiveButton("Send code", null);
        AlertDialog dialog = builder.show();
        // Set after show() so that sending a code does not close the dialog.
        Button send = dialog.getButton(AlertDialog.BUTTON_POSITIVE);
        if (send != null) send.setOnClickListener(v -> {
            String entered = code.getText().toString().trim();
            new Thread(() -> {
                try {
                    auth.submitCode(entered);
                } catch (IOException e) {
                    runOnUiThread(() -> toast(e.getMessage()));
                }
            }).start();
        });
        new Thread(() -> {
            long deadline = System.currentTimeMillis() + 180_000;
            String failure = "Timed out waiting for the confirmation";
            while (dialog.isShowing() && System.currentTimeMillis() < deadline) {
                try {
                    Thread.sleep(3000);
                    SteamLogin login = auth.poll();
                    if (login == null) continue;
                    login.save(this);
                    runOnUiThread(() -> {
                        dialog.dismiss();
                        toast("Signed in to Steam");
                        refresh();
                    });
                    return;
                } catch (IOException | InterruptedException e) {
                    // Switching to the Steam app can drop a request; keep trying until the deadline.
                    failure = e.getMessage();
                }
            }
            String reason = failure;
            runOnUiThread(() -> {
                if (!dialog.isShowing()) return;
                dialog.dismiss();
                toast(reason);
            });
        }).start();
    }

    private void confirmSignOut() {
        new AlertDialog.Builder(this).setMessage("Sign out of Steam on this phone?")
                .setPositiveButton("Sign out", (d, w) -> {
                    SteamLogin.delete(this);
                    refresh();
                })
                .setNegativeButton("Cancel", null).show();
    }

    private void chooseSource() {
        List<String> sources = List.of(DriverManager.SOURCES);
        list("Download from", sources, which -> background("Fetching releases…",
                () -> DriverManager.releases(sources.get(which)), downloads -> {
                    if (downloads.isEmpty()) {
                        toast("No driver zips found");
                        return;
                    }
                    List<String> names = new ArrayList<>();
                    for (DriverManager.Download download : downloads) names.add(download.name);
                    list(sources.get(which), names, index -> background("Downloading…",
                            () -> DriverManager.download(this, downloads.get(index)), this::useDriver));
                }));
    }

    private void useDriver(DriverManager.Driver driver) {
        AppFiles.prefs(this).edit().putString("driver", driver.id).apply();
        toast("Installed and selected " + driver.name);
        refresh();
    }

    private void chooseResolution() {
        List<String> names = new ArrayList<>();
        for (int height : HEIGHTS) names.add(height == 0 ? "Native" : height + "p");
        list("Render resolution", names, which -> {
            AppFiles.prefs(this).edit().putInt("height", HEIGHTS[which]).apply();
            refresh();
        });
    }

    private void chooseMemory() {
        List<String> names = new ArrayList<>();
        for (int megabytes : MEMORY) names.add(megabytes + " MB");
        list("Java memory", names, which -> {
            AppFiles.prefs(this).edit().putInt("memory", MEMORY[which]).apply();
            refresh();
        });
    }

    private void editArguments() {
        EditText input = new EditText(this);
        input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        input.setText(AppFiles.prefs(this).getString("arguments", ""));
        new AlertDialog.Builder(this).setTitle("Extra game arguments").setView(input)
                .setPositiveButton("Save", (d, w) -> AppFiles.prefs(this).edit()
                        .putString("arguments", input.getText().toString().trim()).apply())
                .setNegativeButton("Cancel", null).show();
    }

    private void showLog() {
        String text = "No log yet.";
        File log = AppFiles.logFile(this);
        try (RandomAccessFile file = new RandomAccessFile(log, "r")) {
            long start = Math.max(0, file.length() - 16000);
            byte[] bytes = new byte[(int) (file.length() - start)];
            file.seek(start);
            file.readFully(bytes);
            text = new String(bytes, StandardCharsets.UTF_8);
        } catch (IOException ignored) {
            // no log has been written
        }
        TextView view = new TextView(this);
        view.setText(text);
        view.setTextSize(10);
        view.setTypeface(Typeface.MONOSPACE);
        view.setTextIsSelectable(true);
        ScrollView scroll = new ScrollView(this);
        scroll.addView(view);
        new AlertDialog.Builder(this).setTitle("Last log").setView(scroll).setPositiveButton("Close", null).show();
    }

    private void pick(int request) {
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("application/zip");
        startActivityForResult(intent, request);
    }

    @Override
    protected void onActivityResult(int request, int result, Intent data) {
        if (result != RESULT_OK || data == null || data.getData() == null) return;
        Uri uri = data.getData();
        if (request == PICK_DRIVER) {
            String name = displayName(uri);
            background("Installing driver…", () -> {
                try (InputStream in = getContentResolver().openInputStream(uri)) {
                    return DriverManager.install(this, in, name);
                }
            }, this::useDriver);
        } else if (request == PICK_GAME) {
            background("Importing game, this takes a minute…", () -> importGame(uri), done -> {
                toast("Game imported");
                refresh();
            });
        }
    }

    /** Accepts a zip of the game folder, with or without a single top-level directory. */
    private Boolean importGame(Uri uri) throws IOException {
        File staging = new File(getExternalFilesDir(null), "import");
        AppFiles.deleteRecursively(staging);
        staging.mkdirs();
        try (InputStream in = getContentResolver().openInputStream(uri)) {
            AppFiles.unzip(in, staging);
            File root = staging;
            File[] children = staging.listFiles();
            if (!new File(root, "Necesse.jar").isFile() && children != null && children.length == 1)
                root = children[0];
            if (!new File(root, "Necesse.jar").isFile() || !new File(root, "res.data").isFile())
                throw new IOException("The zip does not contain Necesse.jar and res.data");
            File game = AppFiles.gameDir(this);
            AppFiles.deleteRecursively(game);
            if (!root.renameTo(game)) throw new IOException("Could not move the game into place");
            return true;
        } finally {
            AppFiles.deleteRecursively(staging);
        }
    }

    private String displayName(Uri uri) {
        try (Cursor cursor = getContentResolver().query(uri, new String[]{OpenableColumns.DISPLAY_NAME},
                null, null, null)) {
            if (cursor != null && cursor.moveToFirst() && cursor.getString(0) != null) return cursor.getString(0);
        }
        return "driver.zip";
    }

    private <T> void background(String message, Callable<T> work, Consumer<T> done) {
        AlertDialog progress = new AlertDialog.Builder(this).setMessage(message).setCancelable(false).show();
        new Thread(() -> {
            try {
                T value = work.call();
                runOnUiThread(() -> {
                    progress.dismiss();
                    done.accept(value);
                });
            } catch (Exception e) {
                runOnUiThread(() -> {
                    progress.dismiss();
                    toast(e.getMessage() == null ? e.toString() : e.getMessage());
                });
            }
        }).start();
    }

    private void toast(String text) {
        Toast.makeText(this, text, Toast.LENGTH_LONG).show();
    }
}

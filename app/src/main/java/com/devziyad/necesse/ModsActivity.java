package com.devziyad.necesse;

import android.app.Activity;
import android.os.Bundle;
import android.view.WindowManager;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * Searches the Workshop, subscribes and downloads. Runs in its own process, which ends with it:
 * the Steam client cannot be shut down and started again inside one.
 */
public class ModsActivity extends Activity {
    /* Every Steam call runs on this one thread. */
    private final ScheduledExecutorService steam = Executors.newSingleThreadScheduledExecutor();
    private TextView status;
    private EditText search;
    private Button searchButton, myModsButton;
    private long account;
    private LinearLayout results;

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);

        LinearLayout column = new LinearLayout(this);
        column.setOrientation(LinearLayout.VERTICAL);
        column.setPadding(dp(16), dp(16), dp(16), dp(16));
        column.setFitsSystemWindows(true);

        status = new TextView(this);
        status.setText("Signing in to Steam\u2026");
        status.setTextSize(16);
        column.addView(status);

        LinearLayout row = new LinearLayout(this);
        search = new EditText(this);
        search.setHint("Mod name (empty for most popular)");
        search.setSingleLine(true);
        search.setImeOptions(EditorInfo.IME_ACTION_SEARCH);
        search.setOnEditorActionListener((view, action, event) -> {
            search();
            return true;
        });
        row.addView(search, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1));
        searchButton = new Button(this);
        searchButton.setText("Search");
        searchButton.setEnabled(false);
        searchButton.setOnClickListener(view -> search());
        row.addView(searchButton);
        myModsButton = new Button(this);
        myModsButton.setText("My mods");
        myModsButton.setEnabled(false);
        myModsButton.setOnClickListener(view -> showMine());
        row.addView(myModsButton);
        column.addView(row);

        results = new LinearLayout(this);
        results.setOrientation(LinearLayout.VERTICAL);
        ScrollView scroll = new ScrollView(this);
        scroll.addView(results);
        column.addView(scroll);
        setContentView(column);

        steam.execute(this::open);
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    private void show(TextView view, String message) {
        runOnUiThread(() -> view.setText(message));
    }

    private void open() {
        try {
            SteamLogin login = SteamLogin.load(this);
            account = login.steamId & 0xffffffffL;
            SteamHost.start(this, login, false);
            String error = SteamHost.openWorkshop();
            if (!error.isEmpty()) throw new IOException("Steam: " + error);
            runOnUiThread(() -> {
                searchButton.setEnabled(true);
                myModsButton.setEnabled(true);
                showMine();
            });
            steam.scheduleWithFixedDelay(this::poll, 1, 1, TimeUnit.SECONDS);
        } catch (IOException e) {
            show(status, e.getMessage());
        }
    }

    private void poll() {
        long[] mods = SteamHost.checkWorkshop();
        long total = mods[0], ready = mods[1];
        if (total == 0) show(status, "No subscribed mods yet.");
        else if (ready == total) show(status, total + " subscribed mods, all downloaded.");
        else show(status, String.format(Locale.US, "Downloading: %d of %d ready (%.1f of %.1f MB)",
                    ready, total, mods[2] / 1e6, mods[3] / 1e6));
    }

    private void showMine() {
        search.setText("");
        query("", account);
    }

    private void search() {
        if (searchButton.isEnabled()) query(search.getText().toString().trim(), 0);
    }

    private void query(String text, long subscribedOf) {
        getSystemService(InputMethodManager.class).hideSoftInputFromWindow(search.getWindowToken(), 0);
        results.removeAllViews();
        TextView waiting = new TextView(this);
        waiting.setText("Searching\u2026");
        results.addView(waiting);
        steam.execute(() -> {
            byte[] found = SteamHost.searchWorkshop(text, subscribedOf);
            runOnUiThread(() -> list(found));
        });
    }

    private void list(byte[] found) {
        results.removeAllViews();
        String lines = found == null ? "" : new String(found, StandardCharsets.UTF_8);
        if (lines.isEmpty()) {
            TextView none = new TextView(this);
            none.setText(found == null ? "Steam did not answer. Try again."
                    : "No mods here. Search for one to subscribe.");
            results.addView(none);
            return;
        }
        for (String line : lines.split("\n")) {
            String[] part = line.split("\t", 4);
            long id = Long.parseUnsignedLong(part[0]);
            LinearLayout row = new LinearLayout(this);
            TextView name = new TextView(this);
            name.setText(part[3] + "\n" + part[2] + " subscribers");
            name.setTextSize(16);
            name.setPadding(0, dp(8), dp(8), dp(8));
            row.addView(name, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1));
            Button button = new Button(this);
            boolean[] subscribed = {part[1].equals("1")};
            button.setText(subscribed[0] ? "Remove" : "Subscribe");
            button.setOnClickListener(view -> {
                boolean wanted = !subscribed[0];
                subscribed[0] = wanted;
                button.setText(wanted ? "Remove" : "Subscribe");
                steam.execute(() -> SteamHost.setSubscribed(id, wanted));
            });
            row.addView(button);
            results.addView(row);
        }
    }

    /* Steam counts this screen as the game running, so do not leave it signed in out of sight. */
    @Override
    protected void onStop() {
        super.onStop();
        if (!isChangingConfigurations()) finish();
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        if (isFinishing()) android.os.Process.killProcess(android.os.Process.myPid());
    }
}

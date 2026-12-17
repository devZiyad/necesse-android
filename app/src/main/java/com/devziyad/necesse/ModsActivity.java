package com.devziyad.necesse;

import android.app.Activity;
import android.os.Bundle;
import android.view.Gravity;
import android.view.WindowManager;
import android.widget.TextView;

import java.io.IOException;
import java.util.Locale;

/**
 * Downloads the account's subscribed Workshop mods. Runs in its own process, which ends with it:
 * the Steam client cannot be shut down and started again inside one.
 */
public class ModsActivity extends Activity {
    private TextView text;
    private volatile boolean closed;

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        text = new TextView(this);
        text.setGravity(Gravity.CENTER);
        text.setTextSize(18);
        int padding = Math.round(24 * getResources().getDisplayMetrics().density);
        text.setPadding(padding, padding, padding, padding);
        setContentView(text);
        new Thread(this::sync, "mods").start();
    }

    private void show(String message) {
        runOnUiThread(() -> text.setText(message));
    }

    private void sync() {
        try {
            show("Signing in to Steam\u2026");
            SteamHost.start(this, SteamLogin.load(this));
            String error = SteamHost.openWorkshop();
            if (!error.isEmpty()) throw new IOException("Steam: " + error);
            // Subscriptions can take a few seconds to arrive, so "none" or "done" must hold for a while.
            for (int seconds = 0, settled = 0; !closed; seconds++) {
                long[] mods = SteamHost.checkWorkshop();
                long total = mods[0], ready = mods[1];
                settled = ready == total ? settled + 1 : 0;
                if (settled >= 5 && seconds >= 15) {
                    show(total == 0 ? "No Workshop subscriptions.\n\nSubscribe to mods in the Steam app, then try again."
                            : total + " mods downloaded and up to date.\n\nPress back, then Play.");
                    return;
                }
                show(String.format(Locale.US, "Workshop mods: %d of %d ready\n%.1f of %.1f MB\n\n%d s",
                        ready, total, mods[2] / 1e6, mods[3] / 1e6, seconds));
                Thread.sleep(1000);
            }
        } catch (IOException | InterruptedException e) {
            show(e.getMessage());
        }
    }

    @Override
    protected void onDestroy() {
        closed = true;
        super.onDestroy();
        if (isFinishing()) android.os.Process.killProcess(android.os.Process.myPid());
    }
}

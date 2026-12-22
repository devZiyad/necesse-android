package com.devziyad.necesse;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;

/** Downloads Necesse from Steam with the signed-in account, and updates or verifies it later. */
public class GameFilesActivity extends Activity {
    private final Handler handler = new Handler(Looper.getMainLooper());
    private TextView status, detail;
    private ProgressBar bar;
    private Button update, verify, cancel;

    private final Runnable refresh = new Runnable() {
        @Override public void run() {
            show();
            handler.postDelayed(this, 400);
        }
    };

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);

        LinearLayout column = new LinearLayout(this);
        column.setOrientation(LinearLayout.VERTICAL);
        column.setPadding(dp(16), dp(16), dp(16), dp(16));
        column.setFitsSystemWindows(true);

        TextView title = new TextView(this);
        title.setText("Game files");
        title.setTextSize(24);
        column.addView(title);

        status = new TextView(this);
        status.setTextSize(16);
        status.setPadding(0, dp(12), 0, dp(8));
        column.addView(status);

        bar = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        bar.setMax(1000);
        column.addView(bar, new LinearLayout.LayoutParams(-1, -2));

        detail = new TextView(this);
        detail.setTextSize(12);
        detail.setPadding(0, dp(4), 0, dp(12));
        column.addView(detail);

        update = button(column, "", v -> start(false));
        verify = button(column, "Verify every file", v -> start(true));
        cancel = button(column, "Cancel", v -> GameFiles.cancel());
        setContentView(column);
    }

    @Override
    protected void onResume() {
        super.onResume();
        handler.post(refresh);
    }

    @Override
    protected void onPause() {
        super.onPause();
        handler.removeCallbacks(refresh);
    }

    private void start(boolean verifyAll) {
        if (!GameFiles.begin()) return;
        // The download runs without it; the permission only lets Android show its progress.
        if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED)
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, 1);
        try {
            startForegroundService(new Intent(this, GameFilesService.class)
                    .putExtra(GameFilesService.EXTRA_VERIFY, verifyAll));
        } catch (RuntimeException e) {
            GameFiles.message = "Could not start the download: " + e.getMessage();
            GameFiles.state = GameFiles.State.FAILED;
        }
        show();
    }

    private void show() {
        boolean running = GameFiles.running();
        boolean installed = AppFiles.hasGame(this);
        GameFiles.State state = GameFiles.state;
        if (state == GameFiles.State.IDLE) {
            status.setText(installed ? "Necesse is installed on this phone."
                    : "Necesse is not on this phone yet. It is downloaded from Steam with your account, "
                    + "so you must own it.");
        } else {
            status.setText(GameFiles.message);
        }
        float progress = GameFiles.progress;
        bar.setIndeterminate(running && progress < 0);
        bar.setProgress(progress < 0 ? 0 : Math.round(progress * 1000));
        bar.setVisibility(running || state == GameFiles.State.DONE ? android.view.View.VISIBLE : android.view.View.GONE);
        detail.setText(running && !GameFiles.file.isEmpty() ? GameFiles.file : "");
        update.setText(installed ? "Check for updates" : "Download game files");
        update.setEnabled(!running);
        verify.setEnabled(!running);
        verify.setVisibility(installed ? android.view.View.VISIBLE : android.view.View.GONE);
        cancel.setVisibility(running ? android.view.View.VISIBLE : android.view.View.GONE);
    }

    private Button button(LinearLayout parent, String text, android.view.View.OnClickListener listener) {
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
}

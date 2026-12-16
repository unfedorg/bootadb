package io.github.unfedorg.bootadb;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.io.FileInputStream;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Settings UI for configuring on-device loopback ADB (key generation and overlay pairing),
 * editing commands.txt, running BootAdbService, and viewing last_run.log.
 */
public class SettingsActivity extends Activity {
    private final ExecutorService executor = Executors.newSingleThreadExecutor();
    private final Handler mainHandler = new Handler(Looper.getMainLooper());

    private TextView statusView;
    private TextView actionResultView;
    private EditText commandsInput;
    private TextView logView;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(buildUi());
    }

    @Override
    protected void onResume() {
        super.onResume();
        refreshAll();
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        executor.shutdownNow();
    }

    private View buildUi() {
        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(Color.parseColor("#121212"));

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        int pad = dp(20);
        root.setPadding(pad, pad, pad, pad);
        scroll.addView(root, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        TextView title = makeHeading("BootAdb Settings", 22);
        root.addView(title);

        // Status section
        root.addView(makeSectionLabel("Status"));
        statusView = makeMonospaceBox();
        root.addView(statusView);

        // Setup & Pairing section
        root.addView(makeSectionLabel("Loopback ADB Setup"));

        TextView guide = new TextView(this);
        guide.setTextColor(Color.parseColor("#B0BEC5"));
        guide.setTextSize(12);
        guide.setText("Tap 'Show Pairing Overlay' -> open Wireless debugging -> Pair device with pairing code; "
                + "the overlay input activates after 15s.");
        guide.setPadding(0, 0, 0, dp(8));
        root.addView(guide);

        LinearLayout btnRow = makeRow();
        btnRow.addView(makeButton("Generate ADB Keys", v -> onGenerateKeys()));
        btnRow.addView(makeButton("Show Pairing Overlay", v -> onShowPairingOverlay()));
        btnRow.addView(makeButton("Run BootAdbService Now", v -> onRunServiceNow()));
        root.addView(btnRow);

        actionResultView = new TextView(this);
        actionResultView.setTextColor(Color.parseColor("#80CBC4"));
        actionResultView.setTextSize(13);
        actionResultView.setPadding(0, dp(6), 0, dp(8));
        root.addView(actionResultView);

        // commands.txt section
        root.addView(makeSectionLabel("commands.txt"));
        commandsInput = new EditText(this);
        commandsInput.setTypeface(Typeface.MONOSPACE);
        commandsInput.setTextSize(12);
        commandsInput.setTextColor(Color.parseColor("#EEEEEE"));
        commandsInput.setHintTextColor(Color.parseColor("#777777"));
        commandsInput.setHint("No commands.txt found");
        commandsInput.setBackgroundColor(Color.parseColor("#1E1E1E"));
        commandsInput.setPadding(dp(10), dp(10), dp(10), dp(10));
        commandsInput.setGravity(Gravity.TOP | Gravity.START);
        commandsInput.setMinLines(6);
        root.addView(commandsInput);

        LinearLayout cmdBtnRow = makeRow();
        cmdBtnRow.addView(makeButton("Save commands.txt", v -> onSaveCommands()));
        cmdBtnRow.addView(makeButton("Reload", v -> loadCommandsFile()));
        root.addView(cmdBtnRow);

        // last_run.log section
        root.addView(makeSectionLabel("last_run.log"));
        logView = makeMonospaceBox();
        root.addView(logView);

        LinearLayout logBtnRow = makeRow();
        logBtnRow.addView(makeButton("Refresh Log & Status", v -> refreshAll()));
        root.addView(logBtnRow);

        return scroll;
    }

    private void refreshAll() {
        updateStatusView();
        loadCommandsFile();
        loadLogFile();
    }

    private void updateStatusView() {
        File filesDir = getExternalFilesDir(null);
        boolean hasKeys = filesDir != null
                && new File(filesDir, BootAdbService.FILE_ADB_KEY).isFile()
                && new File(filesDir, BootAdbService.FILE_ADB_KEY_PUB).isFile();
        boolean hasSecurePerm = checkSelfPermission(Manifest.permission.WRITE_SECURE_SETTINGS)
                == PackageManager.PERMISSION_GRANTED;
        boolean hasOverlayPerm = Settings.canDrawOverlays(this);
        boolean adbWifiEnabled = Settings.Global.getInt(getContentResolver(), "adb_wifi_enabled", 0) == 1;

        String dirPath = filesDir != null ? filesDir.getAbsolutePath() : "(unavailable)";
        String text = "Files Dir: " + dirPath + "\n"
                + "ADB Keys (adbkey / adbkey.pub): " + (hasKeys ? "READY" : "MISSING") + "\n"
                + "WRITE_SECURE_SETTINGS: " + (hasSecurePerm ? "GRANTED" : "NOT GRANTED") + "\n"
                + "Overlay (SYSTEM_ALERT_WINDOW): " + (hasOverlayPerm ? "GRANTED" : "NOT GRANTED") + "\n"
                + "Wireless Debugging (adb_wifi_enabled): " + (adbWifiEnabled ? "ON" : "OFF");
        statusView.setText(text);
    }

    private void loadCommandsFile() {
        File filesDir = getExternalFilesDir(null);
        if (filesDir == null) {
            commandsInput.setText("");
            return;
        }
        File cmdFile = new File(filesDir, BootAdbService.FILE_COMMANDS);
        if (!cmdFile.isFile()) {
            commandsInput.setText("");
            return;
        }
        try {
            commandsInput.setText(BootAdbService.readAllUtf8(new FileInputStream(cmdFile)));
        } catch (Exception e) {
            setActionResult("Failed to read commands.txt: " + e.getMessage());
        }
    }

    private void loadLogFile() {
        File filesDir = getExternalFilesDir(null);
        if (filesDir == null) {
            logView.setText("(external files dir unavailable)");
            return;
        }
        File logFile = new File(filesDir, BootAdbService.FILE_LOG);
        if (!logFile.isFile()) {
            logView.setText("(no last_run.log yet)");
            return;
        }
        try {
            String content = BootAdbService.readAllUtf8(new FileInputStream(logFile));
            logView.setText(content.isEmpty() ? "(empty)" : content);
        } catch (Exception e) {
            logView.setText("Failed to read last_run.log: " + e.getMessage());
        }
    }

    private void onGenerateKeys() {
        File filesDir = getExternalFilesDir(null);
        if (filesDir == null) {
            setActionResult("Error: external files dir unavailable.");
            return;
        }
        setActionResult("Generating 2048-bit RSA ADB keys...");
        executor.execute(() -> {
            try {
                BootAdbService.generateAndSaveKeys(filesDir);
                mainHandler.post(() -> {
                    setActionResult("Generated adbkey and adbkey.pub. Please pair via overlay.");
                    updateStatusView();
                });
            } catch (Exception e) {
                mainHandler.post(() -> setActionResult("Key generation failed: " + e.getMessage()));
            }
        });
    }

    private void onShowPairingOverlay() {
        if (!Settings.canDrawOverlays(this)) {
            setActionResult("Grant 'Display over other apps' for BootAdb, then tap Show Pairing Overlay again.");
            try {
                startActivity(new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                        Uri.parse("package:" + getPackageName())));
            } catch (Exception e) {
                try {
                    startActivity(new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION));
                } catch (Exception ex) {
                    setActionResult("Unable to open overlay settings: " + ex.getMessage());
                }
            }
            return;
        }
        Intent overlayIntent = new Intent(this, BootAdbService.class);
        overlayIntent.setAction(BootAdbService.ACTION_SHOW_PAIRING_OVERLAY);
        startForegroundService(overlayIntent);
        setActionResult("Overlay started (15s until input focus). Opening Developer Options...");
        openDeveloperOptions();
    }

    private void openDeveloperOptions() {
        try {
            startActivity(new Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS));
        } catch (Exception e) {
            try {
                startActivity(new Intent(Settings.ACTION_SETTINGS));
            } catch (Exception ex) {
                setActionResult("Unable to open settings: " + ex.getMessage());
            }
        }
    }

    private void onRunServiceNow() {
        setActionResult("Starting BootAdbService...");
        startForegroundService(new Intent(this, BootAdbService.class));
        mainHandler.postDelayed(() -> {
            refreshAll();
            setActionResult("BootAdbService triggered. Check last_run.log below.");
        }, 4000);
    }

    private void onSaveCommands() {
        File filesDir = getExternalFilesDir(null);
        if (filesDir == null) {
            setActionResult("Error: external files dir unavailable.");
            return;
        }
        File cmdFile = new File(filesDir, BootAdbService.FILE_COMMANDS);
        try {
            BootAdbService.writeTextFile(cmdFile, commandsInput.getText().toString());
            Toast.makeText(this, "Saved commands.txt", Toast.LENGTH_SHORT).show();
            setActionResult("Saved " + cmdFile.getAbsolutePath());
        } catch (Exception e) {
            setActionResult("Failed to save commands.txt: " + e.getMessage());
        }
    }

    private void setActionResult(String text) {
        actionResultView.setText(text);
    }

    private TextView makeHeading(String text, float sp) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextSize(sp);
        tv.setTextColor(Color.WHITE);
        tv.setTypeface(null, Typeface.BOLD);
        tv.setPadding(0, 0, 0, dp(10));
        return tv;
    }

    private TextView makeSectionLabel(String text) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextSize(15);
        tv.setTextColor(Color.parseColor("#90CAF9"));
        tv.setTypeface(null, Typeface.BOLD);
        tv.setPadding(0, dp(12), 0, dp(6));
        return tv;
    }

    private TextView makeMonospaceBox() {
        TextView tv = new TextView(this);
        tv.setTypeface(Typeface.MONOSPACE);
        tv.setTextSize(12);
        tv.setTextColor(Color.parseColor("#E0E0E0"));
        tv.setBackgroundColor(Color.parseColor("#1E1E1E"));
        tv.setPadding(dp(10), dp(10), dp(10), dp(10));
        return tv;
    }

    private LinearLayout makeRow() {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(8);
        row.setLayoutParams(lp);
        return row;
    }

    private Button makeButton(String label, View.OnClickListener listener) {
        Button btn = new Button(this);
        btn.setText(label);
        btn.setAllCaps(false);
        btn.setFocusable(true);
        btn.setOnClickListener(listener);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        lp.rightMargin = dp(6);
        btn.setLayoutParams(lp);
        return btn;
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }
}

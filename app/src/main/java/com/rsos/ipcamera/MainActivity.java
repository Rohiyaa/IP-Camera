package com.rsos.ipcamera;

import android.Manifest;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.graphics.drawable.Drawable;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.view.View;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;
import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.app.ActivityCompat;
import androidx.core.content.ContextCompat;
import androidx.core.graphics.Insets;
import androidx.core.graphics.drawable.DrawableCompat;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowCompat;
import androidx.core.view.WindowInsetsCompat;
import androidx.core.view.WindowInsetsControllerCompat;
import com.google.android.material.button.MaterialButton;
import com.google.android.material.card.MaterialCardView;
import com.google.android.material.switchmaterial.SwitchMaterial;
import com.rsos.ipcamera.audio.AudioSpeakerEngine;
import com.rsos.ipcamera.security.AuthManager;
import com.rsos.ipcamera.service.IpCameraService;
import com.rsos.ipcamera.status.StatusExporter;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;

public class MainActivity extends AppCompatActivity {
    private static final int PERMISSION_REQUEST_CODE = 200;

    private MaterialCardView cardDefaultPassWarning;
    private TextView tvServiceStatusBadge;
    private TextView tvStreamUrls;
    private TextView tvTimerRemaining;
    private MaterialButton btnToggleService;
    private MaterialButton btnSwitchCamera;
    private MaterialButton btnCopyUrl;
    private MaterialButton btnQualityEco;
    private MaterialButton btnQualityBalanced;
    private MaterialButton btnQualitySmooth;
    private MaterialButton btnQualityHd;
    private SwitchMaterial switchLanOnly;
    private SwitchMaterial switchTermux;
    private SwitchMaterial switchMuteSpeaker;
    private MaterialButton btnChangePassword;
    private TextView tvActiveSessions;
    private TextView tvBannedIps;
    private MaterialButton btnUnbanIps;

    private Handler handler;
    private Runnable statusUpdateRunnable;
    private boolean isServiceRunning = false;
    private String selectedCamera = "front";
    private String selectedQuality = "balanced";
    private String primaryCopyUrl = null;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        WindowCompat.enableEdgeToEdge(getWindow());
        setContentView(R.layout.activity_main);

        WindowInsetsControllerCompat insetsController =
                WindowCompat.getInsetsController(getWindow(), getWindow().getDecorView());
        insetsController.setAppearanceLightStatusBars(false);
        insetsController.setAppearanceLightNavigationBars(false);

        ViewCompat.setOnApplyWindowInsetsListener(findViewById(R.id.main), (v, insets) -> {
            Insets systemBars = insets.getInsets(WindowInsetsCompat.Type.systemBars());
            v.setPadding(systemBars.left, systemBars.top, systemBars.right, systemBars.bottom);
            return insets;
        });

        initViews();
        checkAndRequestPermissions();
        setupListeners();

        handler = new Handler(Looper.getMainLooper());
        statusUpdateRunnable = new Runnable() {
            @Override
            public void run() {
                refreshUiStatus();
                handler.postDelayed(this, 1000);
            }
        };
    }

    private void initViews() {
        cardDefaultPassWarning = findViewById(R.id.cardDefaultPassWarning);
        tvServiceStatusBadge = findViewById(R.id.tvServiceStatusBadge);
        tvStreamUrls = findViewById(R.id.tvStreamUrls);
        tvTimerRemaining = findViewById(R.id.tvTimerRemaining);
        btnToggleService = findViewById(R.id.btnToggleService);
        btnSwitchCamera = findViewById(R.id.btnSwitchCamera);
        btnCopyUrl = findViewById(R.id.btnCopyUrl);
        btnQualityEco = findViewById(R.id.btnQualityEco);
        btnQualityBalanced = findViewById(R.id.btnQualityBalanced);
        btnQualitySmooth = findViewById(R.id.btnQualitySmooth);
        btnQualityHd = findViewById(R.id.btnQualityHd);
        switchLanOnly = findViewById(R.id.switchLanOnly);
        switchTermux = findViewById(R.id.switchTermux);
        switchMuteSpeaker = findViewById(R.id.switchMuteSpeaker);
        btnChangePassword = findViewById(R.id.btnChangePassword);
        tvActiveSessions = findViewById(R.id.tvActiveSessions);
        tvBannedIps = findViewById(R.id.tvBannedIps);
        btnUnbanIps = findViewById(R.id.btnUnbanIps);

        AuthManager authManager = AuthManager.getInstance(this);
        switchLanOnly.setChecked(authManager.isLanOnlyEnabled());
        switchTermux.setChecked(authManager.isTermuxTriggerEnabled());
        switchMuteSpeaker.setChecked(AudioSpeakerEngine.getInstance().isMuted());
        updateQualityButtons();
        updateSwitchCameraLabel();
    }

    private void setupListeners() {
        AuthManager authManager = AuthManager.getInstance(this);

        btnToggleService.setOnClickListener(v -> {
            if (isServiceRunning) {
                Intent stopIntent = new Intent(MainActivity.this, IpCameraService.class);
                stopIntent.setAction(IpCameraService.ACTION_STOP);
                startService(stopIntent);
            } else {
                if (ContextCompat.checkSelfPermission(MainActivity.this, Manifest.permission.CAMERA)
                        != PackageManager.PERMISSION_GRANTED) {
                    checkAndRequestPermissions();
                    Toast.makeText(MainActivity.this, "Please grant Camera permission first.", Toast.LENGTH_LONG).show();
                    return;
                }
                Intent startIntent = new Intent(MainActivity.this, IpCameraService.class);
                startIntent.setAction(IpCameraService.ACTION_START);
                startIntent.putExtra(IpCameraService.EXTRA_CAMERA, selectedCamera);
                startIntent.putExtra(IpCameraService.EXTRA_QUALITY, selectedQuality);
                ContextCompat.startForegroundService(MainActivity.this, startIntent);
            }
        });

        btnSwitchCamera.setOnClickListener(v -> {
            if (isServiceRunning) {
                Intent switchIntent = new Intent(MainActivity.this, IpCameraService.class);
                switchIntent.setAction(IpCameraService.ACTION_SWITCH_CAMERA);
                startService(switchIntent);
            } else {
                selectedCamera = "front".equalsIgnoreCase(selectedCamera) ? "back" : "front";
                updateSwitchCameraLabel();
            }
        });

        btnCopyUrl.setOnClickListener(v -> {
            if (primaryCopyUrl == null || primaryCopyUrl.isEmpty()) {
                Toast.makeText(this, "Start streaming first to get a URL.", Toast.LENGTH_SHORT).show();
                return;
            }
            ClipboardManager clipboard = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
            if (clipboard != null) {
                clipboard.setPrimaryClip(ClipData.newPlainText("IP Camera URL", primaryCopyUrl));
                Toast.makeText(this, "Copied: " + primaryCopyUrl, Toast.LENGTH_SHORT).show();
            }
        });

        btnQualityEco.setOnClickListener(v -> selectQuality("eco"));
        btnQualityBalanced.setOnClickListener(v -> selectQuality("balanced"));
        btnQualitySmooth.setOnClickListener(v -> selectQuality("smooth"));
        btnQualityHd.setOnClickListener(v -> selectQuality("hd"));

        switchLanOnly.setOnCheckedChangeListener((buttonView, isChecked) -> {
            authManager.setLanOnlyEnabled(isChecked);
            Toast.makeText(this, isChecked ? "LAN-only mode enabled" : "LAN-only mode disabled", Toast.LENGTH_SHORT).show();
        });

        switchTermux.setOnCheckedChangeListener((buttonView, isChecked) -> {
            authManager.setTermuxTriggerEnabled(isChecked);
            Toast.makeText(this, isChecked ? "Termux intent triggers allowed" : "Termux intent triggers disallowed", Toast.LENGTH_SHORT).show();
        });

        switchMuteSpeaker.setOnCheckedChangeListener((buttonView, isChecked) -> {
            AudioSpeakerEngine.getInstance().setMuted(isChecked);
            Toast.makeText(this, isChecked ? "Phone speaker muted" : "Phone speaker unmuted", Toast.LENGTH_SHORT).show();
        });

        btnChangePassword.setOnClickListener(v -> showChangeCredentialsDialog());

        btnUnbanIps.setOnClickListener(v -> {
            authManager.clearBannedIps();
            Toast.makeText(this, "All banned IPs cleared", Toast.LENGTH_SHORT).show();
            refreshUiStatus();
        });
    }

    private void selectQuality(String qualityId) {
        selectedQuality = qualityId;
        updateQualityButtons();
        if (isServiceRunning) {
            Intent qualityIntent = new Intent(MainActivity.this, IpCameraService.class);
            qualityIntent.setAction(IpCameraService.ACTION_SET_QUALITY);
            qualityIntent.putExtra(IpCameraService.EXTRA_QUALITY, qualityId);
            startService(qualityIntent);
        }
    }

    private void updateQualityButtons() {
        styleQualityChip(btnQualityEco, "eco".equalsIgnoreCase(selectedQuality));
        styleQualityChip(btnQualityBalanced, "balanced".equalsIgnoreCase(selectedQuality));
        styleQualityChip(btnQualitySmooth, "smooth".equalsIgnoreCase(selectedQuality));
        styleQualityChip(btnQualityHd, "hd".equalsIgnoreCase(selectedQuality));
    }

    private void styleQualityChip(MaterialButton btn, boolean active) {
        if (active) {
            btn.setBackgroundTintList(ColorStateList.valueOf(ContextCompat.getColor(this, R.color.accent_blue_soft)));
            btn.setStrokeColor(ColorStateList.valueOf(ContextCompat.getColor(this, R.color.accent_blue)));
            btn.setTextColor(ContextCompat.getColor(this, R.color.accent_blue_text));
        } else {
            btn.setBackgroundTintList(ColorStateList.valueOf(ContextCompat.getColor(this, R.color.bg_input)));
            btn.setStrokeColor(ColorStateList.valueOf(ContextCompat.getColor(this, R.color.stroke_strong)));
            btn.setTextColor(ContextCompat.getColor(this, R.color.text_secondary));
        }
    }

    private void showChangeCredentialsDialog() {
        AuthManager authManager = AuthManager.getInstance(this);

        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        layout.setPadding(56, 36, 56, 12);

        final EditText etCurrentPass = new EditText(this);
        etCurrentPass.setHint("Current Password");
        etCurrentPass.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        layout.addView(etCurrentPass);

        final EditText etNewUser = new EditText(this);
        etNewUser.setHint("New Username");
        etNewUser.setText(authManager.getUsername());
        layout.addView(etNewUser);

        final EditText etNewPass = new EditText(this);
        etNewPass.setHint("New Password");
        etNewPass.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        layout.addView(etNewPass);

        new AlertDialog.Builder(this)
                .setTitle("Change Credentials")
                .setMessage("Enter your current password and new login details:")
                .setView(layout)
                .setPositiveButton("Save", (dialog, which) -> {
                    String current = etCurrentPass.getText().toString();
                    String newUser = etNewUser.getText().toString();
                    String newPass = etNewPass.getText().toString();

                    boolean success = authManager.updateCredentials(current, newUser, newPass);
                    if (success) {
                        Toast.makeText(MainActivity.this, "Credentials updated successfully!", Toast.LENGTH_LONG).show();
                        refreshUiStatus();
                    } else {
                        Toast.makeText(MainActivity.this, "Failed! Incorrect current password or invalid input.", Toast.LENGTH_LONG).show();
                    }
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    private void updateSwitchCameraLabel() {
        boolean isFront = !"back".equalsIgnoreCase(selectedCamera);
        btnSwitchCamera.setText(isFront ? "Front Camera" : "Main Camera");
    }

    private void setBadgeStyle(String label, int textColorRes, int bgColorRes) {
        tvServiceStatusBadge.setText(label);
        tvServiceStatusBadge.setTextColor(ContextCompat.getColor(this, textColorRes));
        Drawable bg = tvServiceStatusBadge.getBackground();
        if (bg != null) {
            Drawable wrapped = DrawableCompat.wrap(bg.mutate());
            DrawableCompat.setTint(wrapped, ContextCompat.getColor(this, bgColorRes));
            tvServiceStatusBadge.setBackground(wrapped);
        }
    }

    private void refreshUiStatus() {
        AuthManager authManager = AuthManager.getInstance(this);
        cardDefaultPassWarning.setVisibility(authManager.isDefaultPasswordInUse() ? View.VISIBLE : View.GONE);

        StatusExporter.StatusData status = StatusExporter.getInstance(this).getStatusData();
        isServiceRunning = "running".equalsIgnoreCase(status.status);

        if (isServiceRunning) {
            selectedCamera = status.camera != null ? status.camera : "front";
            if (status.quality_preset != null) {
                selectedQuality = status.quality_preset;
            }
            setBadgeStyle("LIVE", R.color.accent_green_text, R.color.accent_green_soft);

            btnToggleService.setText("STOP CAMERA STREAM");
            btnToggleService.setBackgroundTintList(ColorStateList.valueOf(ContextCompat.getColor(this, R.color.accent_red)));

            String user = authManager.getUsername();
            String pass = authManager.getPassword();
            String httpsLine = status.https_port > 0
                    ? "HTTPS:  https://" + status.ip_address + ":" + status.https_port
                    : "HTTPS:  Starting...";
            StringBuilder urlText = new StringBuilder();
            urlText.append("HTTP:   http://").append(status.ip_address).append(":").append(status.http_port).append("\n");
            urlText.append(httpsLine).append("\n");
            if (status.tailscale_ip != null && !status.tailscale_ip.isEmpty()) {
                urlText.append("TS:     http://").append(status.tailscale_ip).append(":").append(status.http_port).append("\n");
                if (status.https_port > 0) {
                    urlText.append("TS TLS: https://").append(status.tailscale_ip).append(":").append(status.https_port).append("\n");
                }
                primaryCopyUrl = (status.https_port > 0 ? "https://" : "http://")
                        + status.tailscale_ip + ":" + (status.https_port > 0 ? status.https_port : status.http_port);
            } else {
                primaryCopyUrl = "http://" + status.ip_address + ":" + status.http_port;
            }
            urlText.append("Login:  ").append(user).append(" / ").append(pass).append("\n");
            urlText.append("RTSP:   rtsp://").append(status.ip_address).append(":").append(status.rtsp_port).append("/live");
            if (("127.0.0.1".equals(status.ip_address) || "0.0.0.0".equals(status.ip_address))
                    && (status.tailscale_ip == null || status.tailscale_ip.isEmpty())) {
                urlText.append("\n(Connect to Wi-Fi, hotspot, or Tailscale)");
            }

            tvStreamUrls.setText(urlText.toString());

            if (status.idle_timer_paused) {
                int count = status.active_clients != null ? status.active_clients.size() : status.active_clients_count;
                tvTimerRemaining.setText("Idle Timeout: Paused (" + Math.max(1, count) + " connected)");
                tvTimerRemaining.setTextColor(ContextCompat.getColor(this, R.color.accent_green_text));
            } else if (status.timeout_remaining_sec > 0) {
                long m = status.timeout_remaining_sec / 60;
                long s = status.timeout_remaining_sec % 60;
                tvTimerRemaining.setText(String.format(Locale.US, "Idle Timeout: %02d:%02d (no devices connected)", m, s));
                tvTimerRemaining.setTextColor(ContextCompat.getColor(this, R.color.accent_amber_text));
            } else {
                tvTimerRemaining.setText("Idle Timeout: Unlimited");
                tvTimerRemaining.setTextColor(ContextCompat.getColor(this, R.color.text_secondary));
            }
            btnCopyUrl.setEnabled(true);
            btnCopyUrl.setAlpha(1f);
        } else {
            primaryCopyUrl = null;
            setBadgeStyle("STOPPED", R.color.text_secondary, R.color.bg_surface);

            btnToggleService.setText("START CAMERA STREAM");
            btnToggleService.setBackgroundTintList(ColorStateList.valueOf(ContextCompat.getColor(this, R.color.accent_blue)));

            tvStreamUrls.setText("Stream server is currently stopped.\nTap Start above to open LAN & Tailscale URLs.");
            tvTimerRemaining.setText("Idle Timeout: Stopped (5 min when idle)");
            tvTimerRemaining.setTextColor(ContextCompat.getColor(this, R.color.text_secondary));
            btnCopyUrl.setEnabled(false);
            btnCopyUrl.setAlpha(0.5f);
        }

        updateQualityButtons();
        updateSwitchCameraLabel();

        if (status.active_clients != null && !status.active_clients.isEmpty()) {
            tvActiveSessions.setText("Connected (" + status.active_clients.size() + "): " + status.active_clients);
            tvActiveSessions.setTextColor(ContextCompat.getColor(this, R.color.text_primary));
        } else {
            tvActiveSessions.setText("Connected Clients: None");
            tvActiveSessions.setTextColor(ContextCompat.getColor(this, R.color.text_secondary));
        }

        Set<String> bannedIps = authManager.getBannedIps();
        if (bannedIps != null && !bannedIps.isEmpty()) {
            tvBannedIps.setText("Banned IPs (" + bannedIps.size() + "): " + bannedIps);
            btnUnbanIps.setVisibility(View.VISIBLE);
        } else {
            tvBannedIps.setText("Banned IPs: None");
            btnUnbanIps.setVisibility(View.GONE);
        }
    }

    private void checkAndRequestPermissions() {
        List<String> neededPermissions = new ArrayList<>();
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            neededPermissions.add(Manifest.permission.CAMERA);
        }
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            neededPermissions.add(Manifest.permission.RECORD_AUDIO);
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                neededPermissions.add(Manifest.permission.POST_NOTIFICATIONS);
            }
        }

        if (!neededPermissions.isEmpty()) {
            ActivityCompat.requestPermissions(this, neededPermissions.toArray(new String[0]), PERMISSION_REQUEST_CODE);
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (handler != null && statusUpdateRunnable != null) {
            handler.post(statusUpdateRunnable);
        }
    }

    @Override
    protected void onPause() {
        super.onPause();
        if (handler != null && statusUpdateRunnable != null) {
            handler.removeCallbacks(statusUpdateRunnable);
        }
    }
}

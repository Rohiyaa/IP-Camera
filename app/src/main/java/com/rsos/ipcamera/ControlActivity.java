package com.rsos.ipcamera;

import android.content.Intent;
import android.os.Bundle;
import android.util.Log;
import android.widget.Toast;
import androidx.annotation.Nullable;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.content.ContextCompat;
import com.rsos.ipcamera.audio.AudioMicEngine;
import com.rsos.ipcamera.audio.AudioSpeakerEngine;
import com.rsos.ipcamera.camera.CameraManager;
import com.rsos.ipcamera.security.AuthManager;
import com.rsos.ipcamera.service.IpCameraService;
import com.rsos.ipcamera.status.StatusExporter;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

public class ControlActivity extends AppCompatActivity {
    private static final String TAG = "ControlActivity";

    public static final String ACTION_SET_CREDENTIALS = "com.rsos.ipcamera.ACTION_SET_CREDENTIALS";
    public static final String ACTION_SET_SETTINGS = "com.rsos.ipcamera.ACTION_SET_SETTINGS";

    @Override
    protected void onCreate(@Nullable Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        AuthManager authManager = AuthManager.getInstance(this);
        if (!authManager.isTermuxTriggerEnabled()) {
            Log.w(TAG, "Termux intent triggers are disabled in app settings.");
            StatusExporter.getInstance(this).exportActionResult("blocked", false, "Termux triggers are disabled in app settings");
            Toast.makeText(this, "Termux triggers are disabled in app settings.", Toast.LENGTH_SHORT).show();
            finish();
            return;
        }

        Intent intent = getIntent();
        if (intent != null) {
            String actionExtra = intent.getStringExtra("action");
            if (actionExtra == null || actionExtra.trim().isEmpty()) {
                actionExtra = intent.getAction();
            }
            String normalized = actionExtra != null ? actionExtra.trim().toLowerCase(Locale.ROOT) : "start";
            Log.d(TAG, "ControlActivity received action: " + normalized);

            if ("stop".equals(normalized) || IpCameraService.ACTION_STOP.equalsIgnoreCase(actionExtra)) {
                handleStop();
            } else if ("status".equals(normalized) || IpCameraService.ACTION_STATUS.equalsIgnoreCase(actionExtra)) {
                StatusExporter.getInstance(this).exportNow();
                StatusExporter.getInstance(this).exportActionResult("status", true, "Status exported");
            } else if ("switch_camera".equals(normalized) || IpCameraService.ACTION_SWITCH_CAMERA.equalsIgnoreCase(actionExtra)) {
                handleSwitchCamera(intent);
            } else if ("credentials".equals(normalized) || "set_credentials".equals(normalized)
                    || ACTION_SET_CREDENTIALS.equalsIgnoreCase(actionExtra)) {
                handleSetCredentials(intent, authManager);
            } else if ("settings".equals(normalized) || "set_settings".equals(normalized)
                    || ACTION_SET_SETTINGS.equalsIgnoreCase(actionExtra)) {
                handleSetSettings(intent, authManager);
            } else {
                handleStart(intent);
            }
        }

        finish();
    }

    private void handleStart(Intent intent) {
        Intent serviceIntent = new Intent(this, IpCameraService.class);
        serviceIntent.setAction(IpCameraService.ACTION_START);

        Long timeoutSec = readLongExtra(intent, IpCameraService.EXTRA_TIMEOUT);
        if (timeoutSec != null && timeoutSec >= 0) {
            serviceIntent.putExtra(IpCameraService.EXTRA_TIMEOUT, timeoutSec);
        }
        String camera = intent.getStringExtra(IpCameraService.EXTRA_CAMERA);
        if (camera != null && !camera.trim().isEmpty()) {
            serviceIntent.putExtra(IpCameraService.EXTRA_CAMERA, camera.trim().toLowerCase(Locale.ROOT));
        }
        String quality = intent.getStringExtra("quality");
        if (quality != null && !quality.trim().isEmpty()) {
            serviceIntent.putExtra(IpCameraService.EXTRA_QUALITY, quality.trim().toLowerCase(Locale.ROOT));
        }
        Boolean audio = readBooleanExtra(intent, IpCameraService.EXTRA_AUDIO);
        if (audio != null) {
            serviceIntent.putExtra(IpCameraService.EXTRA_AUDIO, audio);
        }

        ContextCompat.startForegroundService(this, serviceIntent);
        StatusExporter.getInstance(this).exportActionResult("start", true, "Start command sent");
    }

    private void handleStop() {
        Intent stopIntent = new Intent(this, IpCameraService.class);
        stopIntent.setAction(IpCameraService.ACTION_STOP);
        startService(stopIntent);
        StatusExporter.getInstance(this).exportActionResult("stop", true, "Stop command sent");
    }

    private void handleSwitchCamera(Intent intent) {
        Intent switchIntent = new Intent(this, IpCameraService.class);
        switchIntent.setAction(IpCameraService.ACTION_SWITCH_CAMERA);
        String camera = intent.getStringExtra(IpCameraService.EXTRA_CAMERA);
        if (camera != null && !camera.trim().isEmpty() && !"switch".equalsIgnoreCase(camera.trim())) {
            switchIntent.putExtra(IpCameraService.EXTRA_CAMERA, camera.trim().toLowerCase(Locale.ROOT));
        }
        startService(switchIntent);
        StatusExporter.getInstance(this).exportActionResult("switch_camera", true, "Camera switch command sent");
    }

    private void handleSetCredentials(Intent intent, AuthManager authManager) {
        String currentPass = intent.getStringExtra("current_password");
        if (currentPass == null) {
            currentPass = intent.getStringExtra("old_password");
        }
        String newUser = intent.getStringExtra("username");
        if (newUser == null) {
            newUser = intent.getStringExtra("new_username");
        }
        String newPass = intent.getStringExtra("password");
        if (newPass == null) {
            newPass = intent.getStringExtra("new_password");
        }

        if (currentPass == null) {
            StatusExporter.getInstance(this).exportActionResult("credentials", false, "Missing current_password");
            Toast.makeText(this, "Missing current_password extra.", Toast.LENGTH_LONG).show();
            return;
        }
        if (newUser == null || newUser.trim().isEmpty()) {
            newUser = authManager.getUsername();
        }
        if (newPass == null || newPass.trim().isEmpty()) {
            newPass = currentPass;
        }

        boolean ok = authManager.updateCredentials(currentPass, newUser, newPass);
        String msg = ok ? "Credentials updated for user: " + newUser.trim() : "Failed: incorrect current_password or invalid input";
        StatusExporter.getInstance(this).exportActionResult("credentials", ok, msg);
        StatusExporter.getInstance(this).exportNow();
        Toast.makeText(this, msg, Toast.LENGTH_LONG).show();
    }

    private void handleSetSettings(Intent intent, AuthManager authManager) {
        List<String> applied = new ArrayList<>();
        boolean isRunning = "running".equalsIgnoreCase(StatusExporter.getInstance(this).getStatusData().status);

        String camera = intent.getStringExtra(IpCameraService.EXTRA_CAMERA);
        if (camera != null && !camera.trim().isEmpty()) {
            String camNorm = camera.trim().toLowerCase(Locale.ROOT);
            if ("switch".equals(camNorm)) {
                if (isRunning) {
                    Intent switchIntent = new Intent(this, IpCameraService.class);
                    switchIntent.setAction(IpCameraService.ACTION_SWITCH_CAMERA);
                    startService(switchIntent);
                } else {
                    CameraManager.getInstance(this).switchCamera();
                }
                applied.add("camera=switched");
            } else if ("front".equals(camNorm) || "back".equals(camNorm) || "main".equals(camNorm)) {
                String canonical = "front".equals(camNorm) ? "front" : "back";
                if (isRunning) {
                    Intent switchIntent = new Intent(this, IpCameraService.class);
                    switchIntent.setAction(IpCameraService.ACTION_SWITCH_CAMERA);
                    switchIntent.putExtra(IpCameraService.EXTRA_CAMERA, canonical);
                    startService(switchIntent);
                } else {
                    CameraManager.getInstance(this).setCameraFacing("back".equals(canonical));
                }
                applied.add("camera=" + canonical);
            }
        }

        String quality = intent.getStringExtra(IpCameraService.EXTRA_QUALITY);
        if (quality != null && !quality.trim().isEmpty()) {
            CameraManager.QualityPreset preset = CameraManager.QualityPreset.fromId(quality);
            CameraManager.getInstance(this).setQualityPreset(preset);
            if (isRunning) {
                Intent qualityIntent = new Intent(this, IpCameraService.class);
                qualityIntent.setAction(IpCameraService.ACTION_SET_QUALITY);
                qualityIntent.putExtra(IpCameraService.EXTRA_QUALITY, preset.id);
                startService(qualityIntent);
            }
            applied.add("quality=" + preset.id);
        }

        Boolean audio = readBooleanExtra(intent, IpCameraService.EXTRA_AUDIO);
        if (audio == null) {
            audio = readBooleanExtra(intent, "mic");
        }
        if (audio != null) {
            AudioMicEngine.getInstance().setAudioEnabled(audio);
            applied.add("audio=" + audio);
        }

        Boolean mute = readBooleanExtra(intent, "mute");
        if (mute == null) {
            mute = readBooleanExtra(intent, "speaker_muted");
        }
        if (mute != null) {
            AudioSpeakerEngine.getInstance().setMuted(mute);
            applied.add("mute=" + mute);
        }

        Boolean lanOnly = readBooleanExtra(intent, "lan_only");
        if (lanOnly != null) {
            authManager.setLanOnlyEnabled(lanOnly);
            applied.add("lan_only=" + lanOnly);
        }

        Integer defaultTimeoutMin = readIntExtra(intent, "default_timeout");
        if (defaultTimeoutMin != null && defaultTimeoutMin >= 0) {
            authManager.setDefaultTimeoutMinutes(defaultTimeoutMin);
            applied.add("default_timeout=" + defaultTimeoutMin + "m");
        }

        Boolean unbanAll = readBooleanExtra(intent, "unban_all");
        if (Boolean.TRUE.equals(unbanAll)) {
            authManager.clearBannedIps();
            applied.add("unban_all=true");
        }

        String unbanIp = intent.getStringExtra("unban_ip");
        if (unbanIp != null && !unbanIp.trim().isEmpty()) {
            authManager.unbanIp(unbanIp.trim());
            applied.add("unban_ip=" + unbanIp.trim());
        }

        String banIp = intent.getStringExtra("ban_ip");
        if (banIp != null && !banIp.trim().isEmpty()) {
            authManager.banIp(banIp.trim());
            applied.add("ban_ip=" + banIp.trim());
        }

        Boolean termuxEnabled = readBooleanExtra(intent, "termux_enabled");
        if (termuxEnabled != null) {
            authManager.setTermuxTriggerEnabled(termuxEnabled);
            applied.add("termux_enabled=" + termuxEnabled);
        }

        StatusExporter.getInstance(this).exportNow();
        boolean ok = !applied.isEmpty();
        String msg = ok ? "Updated: " + String.join(", ", applied) : "No valid settings provided";
        StatusExporter.getInstance(this).exportActionResult("settings", ok, msg);
        Toast.makeText(this, msg, Toast.LENGTH_LONG).show();
    }

    private static Boolean readBooleanExtra(Intent intent, String key) {
        Bundle extras = intent.getExtras();
        if (extras == null || !extras.containsKey(key)) {
            return null;
        }
        Object raw = extras.get(key);
        if (raw instanceof Boolean) {
            return (Boolean) raw;
        }
        if (raw instanceof String) {
            String val = ((String) raw).trim().toLowerCase(Locale.ROOT);
            if ("true".equals(val) || "1".equals(val) || "yes".equals(val) || "on".equals(val)) {
                return true;
            }
            if ("false".equals(val) || "0".equals(val) || "no".equals(val) || "off".equals(val)) {
                return false;
            }
        }
        return null;
    }

    private static Integer readIntExtra(Intent intent, String key) {
        Bundle extras = intent.getExtras();
        if (extras == null || !extras.containsKey(key)) {
            return null;
        }
        Object raw = extras.get(key);
        if (raw instanceof Number) {
            return ((Number) raw).intValue();
        }
        if (raw instanceof String) {
            try {
                return Integer.parseInt(((String) raw).trim());
            } catch (NumberFormatException ignored) {}
        }
        return null;
    }

    private static Long readLongExtra(Intent intent, String key) {
        Bundle extras = intent.getExtras();
        if (extras == null || !extras.containsKey(key)) {
            return null;
        }
        Object raw = extras.get(key);
        if (raw instanceof Number) {
            return ((Number) raw).longValue();
        }
        if (raw instanceof String) {
            try {
                return Long.parseLong(((String) raw).trim());
            } catch (NumberFormatException ignored) {}
        }
        return null;
    }
}

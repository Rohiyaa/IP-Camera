package com.rsos.ipcamera.status;

import android.content.Context;
import android.os.Environment;
import android.util.Log;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.rsos.ipcamera.security.AuthManager;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

public class StatusExporter {
    private static final String TAG = "StatusExporter";
    private static StatusExporter instance;

    private final Context context;
    private final Gson gson;

    public static class StatusData {
        public String status = "stopped";
        public String camera = "front";
        public boolean audio_enabled = true;
        public long timeout_remaining_sec = 0;
        public boolean idle_timer_paused = false;
        public String ip_address = "0.0.0.0";
        public String tailscale_ip = null;
        public String quality_preset = "balanced";
        public int http_port = 4444;
        public int https_port = 0;
        public int rtsp_port = 8554;
        public int active_clients_count = 0;
        public List<String> active_clients = new ArrayList<>();
        public List<String> banned_ips = new ArrayList<>();
        public boolean lan_mode = true;
        public boolean speaker_muted = false;
        public long timestamp = System.currentTimeMillis();
    }

    private final StatusData currentStatus = new StatusData();

    private StatusExporter(Context context) {
        this.context = context.getApplicationContext();
        this.gson = new GsonBuilder().setPrettyPrinting().create();
    }

    public static synchronized StatusExporter getInstance(Context context) {
        if (instance == null) {
            instance = new StatusExporter(context);
        }
        return instance;
    }

    public synchronized StatusData getStatusData() {
        return currentStatus;
    }

    public synchronized void updateState(String status, String camera, boolean audioEnabled,
                                        long timeoutRemainingSec, boolean idleTimerPaused,
                                        String ipAddress, String tailscaleIp, String qualityPreset,
                                        int httpsPort,
                                        List<String> activeClients, boolean speakerMuted) {
        currentStatus.status = status;
        currentStatus.camera = camera;
        currentStatus.audio_enabled = audioEnabled;
        currentStatus.timeout_remaining_sec = timeoutRemainingSec;
        currentStatus.idle_timer_paused = idleTimerPaused;
        currentStatus.ip_address = ipAddress != null ? ipAddress : "0.0.0.0";
        currentStatus.tailscale_ip = tailscaleIp;
        currentStatus.quality_preset = qualityPreset != null ? qualityPreset : "balanced";
        currentStatus.https_port = httpsPort;
        currentStatus.active_clients = activeClients != null ? new ArrayList<>(activeClients) : new ArrayList<>();
        currentStatus.active_clients_count = currentStatus.active_clients.size();
        currentStatus.lan_mode = AuthManager.getInstance(context).isLanOnlyEnabled();
        currentStatus.banned_ips = new ArrayList<>(AuthManager.getInstance(context).getBannedIps());
        currentStatus.speaker_muted = speakerMuted;
        currentStatus.timestamp = System.currentTimeMillis();

        exportStatusFile();
    }

    public synchronized void exportNow() {
        currentStatus.lan_mode = AuthManager.getInstance(context).isLanOnlyEnabled();
        currentStatus.banned_ips = new ArrayList<>(AuthManager.getInstance(context).getBannedIps());
        currentStatus.timestamp = System.currentTimeMillis();
        exportStatusFile();
    }

    public synchronized void exportActionResult(String action, boolean ok, String message) {
        Map<String, Object> result = new HashMap<>();
        result.put("action", action);
        result.put("ok", ok);
        result.put("message", message != null ? message : "");
        result.put("timestamp", System.currentTimeMillis());
        writeJsonFile("last_action.json", gson.toJson(result));
    }

    private void exportStatusFile() {
        writeJsonFile("status.json", gson.toJson(currentStatus));
    }

    private void writeJsonFile(String fileName, String jsonStr) {
        // 1. Export to internal app directory (always readable by app)
        try {
            File internalFile = new File(context.getFilesDir(), fileName);
            try (FileOutputStream fos = new FileOutputStream(internalFile)) {
                fos.write(jsonStr.getBytes(StandardCharsets.UTF_8));
            }
        } catch (Exception e) {
            Log.e(TAG, "Failed to write internal " + fileName, e);
        }

        // 2. Best-effort export to /sdcard/ipcam/<fileName> for Termux scripts
        try {
            File sdcardDir = new File(Environment.getExternalStorageDirectory(), "ipcam");
            if (!sdcardDir.exists()) {
                sdcardDir.mkdirs();
            }
            if (sdcardDir.exists()) {
                File sdcardFile = new File(sdcardDir, fileName);
                try (FileOutputStream fos = new FileOutputStream(sdcardFile)) {
                    fos.write(jsonStr.getBytes(StandardCharsets.UTF_8));
                }
            }
        } catch (Exception e) {
            Log.w(TAG, "Could not write /sdcard/ipcam/" + fileName + " (scoped storage may restrict it): " + e.getMessage());
        }
    }
}

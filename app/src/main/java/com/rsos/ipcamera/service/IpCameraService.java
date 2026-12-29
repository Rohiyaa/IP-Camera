package com.rsos.ipcamera.service;

import android.Manifest;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.net.wifi.WifiInfo;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.widget.Toast;
import androidx.core.app.NotificationCompat;
import androidx.core.content.ContextCompat;
import androidx.lifecycle.LifecycleService;
import com.rsos.ipcamera.R;
import com.rsos.ipcamera.audio.AudioMicEngine;
import com.rsos.ipcamera.audio.AudioSpeakerEngine;
import com.rsos.ipcamera.camera.CameraManager;
import com.rsos.ipcamera.security.AuthManager;
import com.rsos.ipcamera.security.LocalTlsCertificate;
import com.rsos.ipcamera.server.ClientSession;
import com.rsos.ipcamera.server.HttpWebServer;
import com.rsos.ipcamera.server.OnvifServer;
import com.rsos.ipcamera.server.RtspServer;
import com.rsos.ipcamera.status.StatusExporter;

import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

public class IpCameraService extends LifecycleService {
    private static final String TAG = "IpCameraService";

    public static final String ACTION_START = "com.rsos.ipcamera.ACTION_START";
    public static final String ACTION_STOP = "com.rsos.ipcamera.ACTION_STOP";
    public static final String ACTION_STATUS = "com.rsos.ipcamera.ACTION_STATUS";
    public static final String ACTION_SWITCH_CAMERA = "com.rsos.ipcamera.ACTION_SWITCH_CAMERA";
    public static final String ACTION_SET_QUALITY = "com.rsos.ipcamera.ACTION_SET_QUALITY";

    public static final String EXTRA_TIMEOUT = "timeout";
    public static final String EXTRA_CAMERA = "camera";
    public static final String EXTRA_AUDIO = "audio";
    public static final String EXTRA_QUALITY = "quality";

    private static final String CHANNEL_ID = "ip_camera_service_channel";
    private static final int NOTIFICATION_ID = 1001;

    private final HttpWebServer.SessionRegistry sessionRegistry = new HttpWebServer.SessionRegistry();
    private HttpWebServer httpWebServer;
    private HttpWebServer httpsWebServer;
    private RtspServer rtspServer;
    private OnvifServer onvifServer;
    private volatile int httpsPort = 0;
    private volatile int serverGeneration = 0;

    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private Runnable idleCheckRunnable;
    private long idleTimeoutSeconds = 300;
    private long remainingSeconds = 300;
    private boolean idleTimerPaused = false;
    private boolean isRunning = false;
    private String cameraFacing = "front";
    private boolean audioEnabled = true;

    /**
     * Advances the idle countdown timer by one second.
     * While at least one client is connected, the timer stays reset at idleTimeoutSeconds.
     */
    public static long advanceIdleSeconds(long remainingSeconds, long idleTimeoutSeconds, int connectedClients) {
        if (idleTimeoutSeconds <= 0) {
            return 0;
        }
        if (connectedClients > 0) {
            return idleTimeoutSeconds;
        }
        return Math.max(0, remainingSeconds - 1);
    }

    @Override
    public void onCreate() {
        super.onCreate();
        createNotificationChannel();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        super.onStartCommand(intent, flags, startId);

        if (intent != null) {
            String action = intent.getAction();
            if (ACTION_STOP.equalsIgnoreCase(action)) {
                stopCameraService();
                return START_NOT_STICKY;
            }
            if (ACTION_SWITCH_CAMERA.equalsIgnoreCase(action)) {
                if (intent.hasExtra(EXTRA_CAMERA)) {
                    boolean useBack = "back".equalsIgnoreCase(intent.getStringExtra(EXTRA_CAMERA))
                            || "main".equalsIgnoreCase(intent.getStringExtra(EXTRA_CAMERA));
                    cameraFacing = CameraManager.getInstance(this).setCameraFacing(useBack);
                } else {
                    cameraFacing = CameraManager.getInstance(this).switchCamera();
                }
                if (isRunning) {
                    updateStatusExport();
                }
                return START_STICKY;
            }
            if (ACTION_SET_QUALITY.equalsIgnoreCase(action)) {
                String qualityId = intent.getStringExtra(EXTRA_QUALITY);
                CameraManager.getInstance(this).setQualityPreset(CameraManager.QualityPreset.fromId(qualityId));
                if (isRunning) {
                    updateStatusExport();
                }
                return START_STICKY;
            }

            if (intent.hasExtra(EXTRA_CAMERA)) {
                cameraFacing = intent.getStringExtra(EXTRA_CAMERA);
            }
            if (intent.hasExtra(EXTRA_AUDIO)) {
                audioEnabled = intent.getBooleanExtra(EXTRA_AUDIO, true);
            }
            if (intent.hasExtra(EXTRA_QUALITY)) {
                String qualityId = intent.getStringExtra(EXTRA_QUALITY);
                CameraManager.getInstance(this).setQualityPreset(CameraManager.QualityPreset.fromId(qualityId));
            }

            long timeoutSec;
            boolean hasExplicitTimeout = false;
            long parsedTimeout = -1;
            if (intent.hasExtra(EXTRA_TIMEOUT)) {
                try {
                    Object raw = intent.getExtras() != null ? intent.getExtras().get(EXTRA_TIMEOUT) : null;
                    if (raw instanceof Number) {
                        parsedTimeout = ((Number) raw).longValue();
                        hasExplicitTimeout = true;
                    } else if (raw instanceof String) {
                        parsedTimeout = Long.parseLong(((String) raw).trim());
                        hasExplicitTimeout = true;
                    }
                } catch (Exception ignored) {}
            }

            if (hasExplicitTimeout && parsedTimeout >= 0) {
                timeoutSec = parsedTimeout;
            } else {
                int defMin = AuthManager.getInstance(this).getDefaultTimeoutMinutes();
                timeoutSec = Math.max(0, defMin) * 60L;
            }

            startCameraService(cameraFacing, audioEnabled, timeoutSec);
        }

        return START_STICKY;
    }

    private void showToast(String message) {
        new Handler(Looper.getMainLooper()).post(() ->
                Toast.makeText(getApplicationContext(), message, Toast.LENGTH_LONG).show()
        );
    }

    private void startCameraService(String camera, boolean audio, long timeoutSeconds) {
        if (isRunning) {
            stopInternal();
        }

        boolean hasCameraPermission = ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA)
                == PackageManager.PERMISSION_GRANTED;
        boolean hasAudioPermission = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
                == PackageManager.PERMISSION_GRANTED;

        if (!hasCameraPermission) {
            Log.e(TAG, "Cannot start camera service without CAMERA permission");
            showToast("Camera permission is required to start streaming.");
            updateStatusExport();
            stopSelf();
            return;
        }

        String localIp = getLocalIpAddress();
        String tailscaleIp = getTailscaleIpAddress();
        String displayIp = (tailscaleIp != null && ("127.0.0.1".equals(localIp) || "0.0.0.0".equals(localIp)))
                ? tailscaleIp : localIp;
        Notification notification = createNotification("Web: http://" + displayIp + ":" + HttpWebServer.DEFAULT_PORT);
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                int serviceType = ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA;
                if (audio && hasAudioPermission) {
                    serviceType |= ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE;
                }
                startForeground(NOTIFICATION_ID, notification, serviceType);
            } else {
                startForeground(NOTIFICATION_ID, notification);
            }
        } catch (Exception e) {
            Log.e(TAG, "Failed to start foreground service", e);
            showToast("Failed to start camera service: " + e.getMessage());
            stopSelf();
            return;
        }

        isRunning = true;
        this.idleTimeoutSeconds = timeoutSeconds;
        this.remainingSeconds = timeoutSeconds;
        this.idleTimerPaused = false;
        this.cameraFacing = "back".equalsIgnoreCase(camera) || "main".equalsIgnoreCase(camera) ? "back" : "front";
        final int generation = ++serverGeneration;

        AudioMicEngine.getInstance().setAudioEnabled(audio && hasAudioPermission);

        Runnable cameraSwitchCallback = () -> mainHandler.post(() -> {
            cameraFacing = CameraManager.getInstance(IpCameraService.this).getCameraFacing();
            updateStatusExport();
        });

        // Start HTTP Web Server first so we fail cleanly if port 4444 is unavailable
        try {
            httpWebServer = new HttpWebServer(this, HttpWebServer.DEFAULT_PORT, false, sessionRegistry);
            httpWebServer.setOnCameraSwitchCallback(cameraSwitchCallback);
            httpWebServer.start();
            if (!httpWebServer.isAlive()) {
                throw new IllegalStateException("HTTP server failed to start");
            }
            Log.d(TAG, "HTTP Server started on port " + HttpWebServer.DEFAULT_PORT);
        } catch (Exception e) {
            Log.e(TAG, "Failed to start HTTP server", e);
            showToast("Failed to start web server on port " + HttpWebServer.DEFAULT_PORT + ": " + e.getMessage());
            stopCameraService();
            return;
        }

        // Start HTTPS server on a background thread so RSA key generation never blocks the main thread
        List<String> sanIps = new ArrayList<>();
        sanIps.add(localIp);
        if (tailscaleIp != null && !tailscaleIp.isEmpty()) {
            sanIps.add(tailscaleIp);
        }
        startHttpsServerAsync(sanIps, generation, cameraSwitchCallback);

        // Start Camera (front camera by default)
        boolean useBack = "back".equalsIgnoreCase(this.cameraFacing);
        CameraManager.getInstance(this).startCamera(this, useBack);

        // Start auxiliary servers
        try {
            rtspServer = new RtspServer(this, RtspServer.DEFAULT_RTSP_PORT);
            rtspServer.start();
            Log.d(TAG, "RTSP Server started on port 8554");
        } catch (Exception e) {
            Log.e(TAG, "Failed to start RTSP server", e);
        }

        try {
            onvifServer = new OnvifServer(this);
            onvifServer.start();
            Log.d(TAG, "ONVIF Discovery Server started on port 3702");
        } catch (Exception e) {
            Log.e(TAG, "Failed to start ONVIF server", e);
        }

        // Start Idle Countdown Timer (only counts down when no devices are connected)
        stopIdleTimer();
        if (idleTimeoutSeconds > 0) {
            idleCheckRunnable = new Runnable() {
                @Override
                public void run() {
                    if (!isRunning || generation != serverGeneration) {
                        return;
                    }
                    int connectedCount = getConnectedDeviceCount();
                    idleTimerPaused = connectedCount > 0;
                    remainingSeconds = advanceIdleSeconds(remainingSeconds, idleTimeoutSeconds, connectedCount);
                    if (connectedCount == 0 && remainingSeconds == 0) {
                        stopCameraService();
                        return;
                    }
                    updateStatusExport();
                    mainHandler.postDelayed(this, 1000L);
                }
            };
            mainHandler.postDelayed(idleCheckRunnable, 1000L);
        }

        updateStatusExport();
    }

    private void startHttpsServerAsync(List<String> sanIps, int generation, Runnable cameraSwitchCallback) {
        Thread tlsThread = new Thread(() -> {
            HttpWebServer candidate = null;
            try {
                LocalTlsCertificate.TlsConfig tlsConfig = LocalTlsCertificate.loadOrCreateTlsConfig(this, sanIps);
                if (!isRunning || generation != serverGeneration) {
                    return;
                }
                candidate = new HttpWebServer(this, HttpWebServer.DEFAULT_HTTPS_PORT, true, sessionRegistry);
                candidate.setOnCameraSwitchCallback(cameraSwitchCallback);
                candidate.makeSecure(tlsConfig.serverSocketFactory, tlsConfig.protocols);
                candidate.start();
                if (!candidate.isAlive()) {
                    throw new IllegalStateException("HTTPS server failed to start");
                }

                synchronized (IpCameraService.this) {
                    if (!isRunning || generation != serverGeneration) {
                        candidate.stop();
                        return;
                    }
                    httpsWebServer = candidate;
                    httpsPort = HttpWebServer.DEFAULT_HTTPS_PORT;
                    if (httpWebServer != null) {
                        httpWebServer.setAdvertisedHttpsPort(httpsPort);
                    }
                    httpsWebServer.setAdvertisedHttpsPort(httpsPort);
                }
                Log.i(TAG, "HTTPS Server started on port " + HttpWebServer.DEFAULT_HTTPS_PORT);
                mainHandler.post(this::updateStatusExport);
            } catch (Exception e) {
                if (candidate != null) {
                    candidate.stop();
                }
                Log.e(TAG, "Failed to start HTTPS server", e);
                if (isRunning && generation == serverGeneration) {
                    showToast("HTTPS server unavailable: " + e.getMessage());
                }
            }
        }, "HttpsServerInitThread");
        tlsThread.setDaemon(true);
        tlsThread.start();
    }

    private void stopIdleTimer() {
        if (idleCheckRunnable != null) {
            mainHandler.removeCallbacks(idleCheckRunnable);
            idleCheckRunnable = null;
        }
    }

    private int getConnectedDeviceCount() {
        int httpClients = sessionRegistry.getActiveClientCount();
        int rtspClients = rtspServer != null ? rtspServer.getActiveClientCount() : 0;
        return httpClients + rtspClients;
    }

    private void stopInternal() {
        isRunning = false;
        serverGeneration++;
        idleTimerPaused = false;
        httpsPort = 0;

        stopIdleTimer();

        CameraManager.getInstance(this).stopCamera();
        AudioMicEngine.getInstance().release();
        AudioSpeakerEngine.getInstance().release();

        sessionRegistry.closeAll();

        if (httpWebServer != null) {
            httpWebServer.setAdvertisedHttpsPort(0);
            httpWebServer.stop();
            httpWebServer = null;
        }

        if (httpsWebServer != null) {
            httpsWebServer.stop();
            httpsWebServer = null;
        }

        if (rtspServer != null) {
            rtspServer.stop();
            rtspServer = null;
        }

        if (onvifServer != null) {
            onvifServer.stop();
            onvifServer = null;
        }
    }

    private void stopCameraService() {
        stopInternal();
        updateStatusExport();
        stopForeground(STOP_FOREGROUND_REMOVE);
        stopSelf();
    }

    private void updateStatusExport() {
        String ip = getLocalIpAddress();
        String tailscaleIp = getTailscaleIpAddress();
        CameraManager cm = CameraManager.getInstance(this);
        cameraFacing = cm.getCameraFacing();
        String qualityId = cm.getQualityPreset().id;
        List<String> clientIps = new ArrayList<>();
        for (ClientSession cs : sessionRegistry.getActiveSessions()) {
            clientIps.add(cs.ip + " (" + cs.protocol + ")");
        }
        boolean muted = AudioSpeakerEngine.getInstance().isMuted();

        StatusExporter.getInstance(this).updateState(
                isRunning ? "running" : "stopped",
                cameraFacing,
                audioEnabled,
                remainingSeconds,
                idleTimerPaused,
                ip,
                tailscaleIp,
                qualityId,
                httpsPort,
                clientIps,
                muted
        );
    }

    public static boolean isTailscaleIpv4(String interfaceName, String hostAddress) {
        if (interfaceName == null || hostAddress == null) {
            return false;
        }
        String lower = interfaceName.toLowerCase(Locale.ROOT);
        boolean isTunnel = lower.startsWith("tun") || lower.startsWith("tailscale") || lower.startsWith("wg");
        if (!isTunnel) {
            return false;
        }
        String[] parts = hostAddress.split("\\.");
        if (parts.length != 4) {
            return false;
        }
        try {
            int first = Integer.parseInt(parts[0]);
            int second = Integer.parseInt(parts[1]);
            return first == 100 && second >= 64 && second <= 127;
        } catch (NumberFormatException e) {
            return false;
        }
    }

    private String getTailscaleIpAddress() {
        try {
            for (NetworkInterface intf : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!intf.isUp() || intf.isLoopback()) {
                    continue;
                }
                String name = intf.getName();
                for (InetAddress addr : Collections.list(intf.getInetAddresses())) {
                    if (addr.isLoopbackAddress() || !(addr instanceof Inet4Address)) {
                        continue;
                    }
                    String host = addr.getHostAddress();
                    if (isTailscaleIpv4(name, host)) {
                        return host;
                    }
                }
            }
        } catch (Exception e) {
            Log.e(TAG, "Error obtaining Tailscale IP address", e);
        }
        return null;
    }

    private static boolean isPreferredLanInterface(String name) {
        if (name == null) return false;
        String lower = name.toLowerCase(Locale.ROOT);
        return lower.startsWith("wlan")
                || lower.startsWith("ap")
                || lower.startsWith("swlan")
                || lower.startsWith("softap")
                || lower.startsWith("eth")
                || lower.startsWith("rndis");
    }

    private static boolean isExcludedInterface(String name) {
        if (name == null) return false;
        String lower = name.toLowerCase(Locale.ROOT);
        return lower.startsWith("rmnet")
                || lower.startsWith("ccmni")
                || lower.startsWith("dummy")
                || lower.startsWith("tun")
                || lower.startsWith("ppp")
                || lower.equals("lo");
    }

    private String getLocalIpAddress() {
        try {
            WifiManager wifiManager = (WifiManager) getApplicationContext().getSystemService(Context.WIFI_SERVICE);
            if (wifiManager != null && wifiManager.isWifiEnabled()) {
                WifiInfo wifiInfo = wifiManager.getConnectionInfo();
                int ipInt = wifiInfo != null ? wifiInfo.getIpAddress() : 0;
                if (ipInt != 0) {
                    return String.format(Locale.US, "%d.%d.%d.%d",
                            (ipInt & 0xff),
                            (ipInt >> 8 & 0xff),
                            (ipInt >> 16 & 0xff),
                            (ipInt >> 24 & 0xff));
                }
            }

            String siteLocalFallback = null;
            String anyIpv4Fallback = null;
            for (NetworkInterface intf : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!intf.isUp() || intf.isLoopback()) {
                    continue;
                }
                String name = intf.getName();
                for (InetAddress addr : Collections.list(intf.getInetAddresses())) {
                    if (addr.isLoopbackAddress() || !(addr instanceof Inet4Address)) {
                        continue;
                    }
                    String hostAddress = addr.getHostAddress();
                    if (hostAddress == null) {
                        continue;
                    }
                    if (isPreferredLanInterface(name) && addr.isSiteLocalAddress()) {
                        return hostAddress;
                    }
                    if (!isExcludedInterface(name) && addr.isSiteLocalAddress() && siteLocalFallback == null) {
                        siteLocalFallback = hostAddress;
                    }
                    if (!isExcludedInterface(name) && anyIpv4Fallback == null) {
                        anyIpv4Fallback = hostAddress;
                    }
                }
            }
            if (siteLocalFallback != null) {
                return siteLocalFallback;
            }
            if (anyIpv4Fallback != null) {
                return anyIpv4Fallback;
            }
        } catch (Exception e) {
            Log.e(TAG, "Error obtaining IP address", e);
        }
        return "127.0.0.1";
    }

    private void createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationChannel channel = new NotificationChannel(
                    CHANNEL_ID,
                    "IP Camera Foreground Service",
                    NotificationManager.IMPORTANCE_LOW
            );
            channel.setDescription("Streaming camera and audio via HTTP/RTSP/ONVIF");
            NotificationManager manager = getSystemService(NotificationManager.class);
            if (manager != null) {
                manager.createNotificationChannel(channel);
            }
        }
    }

    private Notification createNotification(String message) {
        return new NotificationCompat.Builder(this, CHANNEL_ID)
                .setContentTitle("Android IP Camera Active")
                .setContentText(message)
                .setSmallIcon(R.mipmap.ic_launcher)
                .setOngoing(true)
                .setPriority(NotificationCompat.PRIORITY_LOW)
                .build();
    }

    @Override
    public void onDestroy() {
        super.onDestroy();
        stopCameraService();
    }
}

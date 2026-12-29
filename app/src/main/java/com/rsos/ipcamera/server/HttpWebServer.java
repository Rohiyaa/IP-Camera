package com.rsos.ipcamera.server;

import android.content.Context;
import android.util.Log;
import com.google.gson.Gson;
import com.rsos.ipcamera.R;
import com.rsos.ipcamera.audio.AudioMicEngine;
import com.rsos.ipcamera.audio.AudioSpeakerEngine;
import com.rsos.ipcamera.audio.ImaAdpcmCodec;
import com.rsos.ipcamera.camera.CameraManager;
import com.rsos.ipcamera.security.AuthManager;
import com.rsos.ipcamera.status.StatusExporter;
import fi.iki.elonen.NanoHTTPD;

import java.io.ByteArrayInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

public class HttpWebServer extends NanoHTTPD {
    private static final String TAG = "HttpWebServer";
    public static final int DEFAULT_PORT = 4444;
    public static final int DEFAULT_HTTPS_PORT = 4443;
    public static final long CLIENT_IDLE_GRACE_MS = 15_000L;

    private static final int MAX_AUDIO_CHUNK_BYTES = 1024 * 1024;
    private static final int MJPEG_PIPE_BUFFER_BYTES = 24 * 1024;
    private static final int VIDEO_STREAM_PIPE_BUFFER_BYTES = 24 * 1024;
    private static final int AUDIO_PIPE_BUFFER_BYTES = 32 * 1024;
    private static final int AUDIO_QUEUE_CAPACITY = 12;
    private static final String MJPEG_BOUNDARY = "jpgboundary";

    @Override
    protected ClientHandler createClientHandler(final Socket finalAccept, final InputStream inputStream) {
        try {
            finalAccept.setTcpNoDelay(true);
            finalAccept.setSendBufferSize(64 * 1024);
            finalAccept.setReceiveBufferSize(64 * 1024);
        } catch (Exception ignored) {}
        return super.createClientHandler(finalAccept, inputStream);
    }

    @Override
    protected boolean useGzipWhenAccepted(Response r) {
        if (r != null && "identity".equalsIgnoreCase(r.getHeader("content-encoding"))) {
            return false;
        }
        return super.useGzipWhenAccepted(r);
    }

    private final Context context;
    private final boolean isSecure;
    private final SessionRegistry registry;
    private final boolean ownsRegistry;
    private final Gson gson = new Gson();
    private volatile int advertisedHttpsPort = 0;
    private volatile Runnable onCameraSwitchCallback;

    public static final class SessionRegistry {
        private final Map<String, ClientSession> activeSessions = new ConcurrentHashMap<>();
        private final Map<String, CopyOnWriteArrayList<ManagedStream>> activeStreams = new ConcurrentHashMap<>();

        public void recordActivity(String ip, String protocol) {
            ClientSession existing = activeSessions.computeIfAbsent(ip, key -> new ClientSession(key, protocol));
            existing.touch(protocol);
        }

        public boolean containsSession(String ip) {
            return activeSessions.containsKey(ip);
        }

        public boolean hasOpenStream(String ip) {
            CopyOnWriteArrayList<ManagedStream> streams = activeStreams.get(ip);
            return streams != null && !streams.isEmpty();
        }

        public void registerStream(String ip, ManagedStream stream) {
            activeStreams.computeIfAbsent(ip, key -> new CopyOnWriteArrayList<>()).add(stream);
        }

        public void unregisterStream(String ip, ManagedStream stream) {
            CopyOnWriteArrayList<ManagedStream> streams = activeStreams.get(ip);
            if (streams != null) {
                streams.remove(stream);
                if (streams.isEmpty()) {
                    activeStreams.remove(ip, streams);
                }
            }
        }

        public void pruneInactiveSessions(long maxIdleMs) {
            long now = System.currentTimeMillis();
            Iterator<Map.Entry<String, ClientSession>> it = activeSessions.entrySet().iterator();
            while (it.hasNext()) {
                Map.Entry<String, ClientSession> entry = it.next();
                String ip = entry.getKey();
                ClientSession session = entry.getValue();
                if (!hasOpenStream(ip) && (now - session.lastSeenAt) > maxIdleMs) {
                    activeSessions.remove(ip, session);
                }
            }
        }

        public List<ClientSession> getActiveSessions() {
            pruneInactiveSessions(CLIENT_IDLE_GRACE_MS);
            return new ArrayList<>(activeSessions.values());
        }

        public int getActiveClientCount() {
            pruneInactiveSessions(CLIENT_IDLE_GRACE_MS);
            return activeSessions.size();
        }

        public void disconnectSession(String ip) {
            if (ip != null) {
                String normalized = normalizeIp(ip);
                activeSessions.remove(normalized);
                CopyOnWriteArrayList<ManagedStream> streams = activeStreams.remove(normalized);
                if (streams != null) {
                    for (ManagedStream stream : streams) {
                        stream.close();
                    }
                }
            }
        }

        public void closeAll() {
            for (CopyOnWriteArrayList<ManagedStream> streams : activeStreams.values()) {
                for (ManagedStream stream : streams) {
                    stream.close();
                }
            }
            activeStreams.clear();
            activeSessions.clear();
        }
    }

    private static final class ManagedStream {
        final AtomicBoolean active = new AtomicBoolean(true);
        final PipedInputStream pis;
        final PipedOutputStream pos;
        final Object wakeLock = new Object();

        ManagedStream(PipedInputStream pis, PipedOutputStream pos) {
            this.pis = pis;
            this.pos = pos;
        }

        void close() {
            if (active.compareAndSet(true, false)) {
                synchronized (wakeLock) {
                    wakeLock.notifyAll();
                }
                try {
                    pos.close();
                } catch (IOException ignored) {}
                try {
                    pis.close();
                } catch (IOException ignored) {}
            }
        }
    }

    public HttpWebServer(Context context, int port) {
        this(context, port, false, new SessionRegistry(), true);
    }

    public HttpWebServer(Context context, int port, boolean isSecure, SessionRegistry sharedRegistry) {
        this(context, port, isSecure, sharedRegistry, false);
    }

    private HttpWebServer(Context context, int port, boolean isSecure, SessionRegistry registry, boolean ownsRegistry) {
        super(port);
        this.context = context.getApplicationContext();
        this.isSecure = isSecure;
        this.registry = registry;
        this.ownsRegistry = ownsRegistry;
    }

    public void setAdvertisedHttpsPort(int port) {
        this.advertisedHttpsPort = port;
    }

    public void setOnCameraSwitchCallback(Runnable callback) {
        this.onCameraSwitchCallback = callback;
    }

    public static String normalizeIp(String rawIp) {
        if (rawIp == null || rawIp.trim().isEmpty()) {
            return "127.0.0.1";
        }
        String ip = rawIp.trim();
        if (ip.length() > 7 && ip.regionMatches(true, 0, "::ffff:", 0, 7)) {
            return ip.substring(7);
        }
        return ip;
    }

    public static String getRemoteIp(IHTTPSession session) {
        String remoteIp = session.getRemoteIpAddress();
        if (remoteIp == null || remoteIp.isEmpty()) {
            Map<String, String> headers = session.getHeaders();
            remoteIp = headers.get("remote-addr");
        }
        return normalizeIp(remoteIp);
    }

    private static String getQueryParam(IHTTPSession session, String key) {
        Map<String, List<String>> params = session.getParameters();
        if (params == null) {
            return null;
        }
        List<String> values = params.get(key);
        if (values == null || values.isEmpty()) {
            return null;
        }
        return values.get(0);
    }

    public List<ClientSession> getActiveSessions() {
        return registry.getActiveSessions();
    }

    public void disconnectSession(String ip) {
        registry.disconnectSession(ip);
    }

    @Override
    public void stop() {
        if (ownsRegistry) {
            registry.closeAll();
        }
        super.stop();
    }

    @Override
    public Response serve(IHTTPSession session) {
        String uri = session.getUri();
        Method method = session.getMethod();
        String clientIp = getRemoteIp(session);

        // Avoid noisy browser 401/favicon requests before authentication completes
        if ("/favicon.ico".equals(uri)) {
            return newFixedLengthResponse(Response.Status.NO_CONTENT, MIME_PLAINTEXT, "");
        }

        AuthManager authManager = AuthManager.getInstance(context);

        // 1. IP Ban check
        if (authManager.isIpBanned(clientIp)) {
            Log.w(TAG, "Forbidden access attempt from banned IP: " + clientIp);
            return newFixedLengthResponse(Response.Status.FORBIDDEN, MIME_PLAINTEXT, "403 Forbidden: IP address is banned due to failed login attempts.");
        }

        // 2. Authentication check
        String authHeader = session.getHeaders().get("authorization");
        if (!authManager.validateBasicAuthHeader(authHeader, clientIp)) {
            Response response = newFixedLengthResponse(Response.Status.UNAUTHORIZED, MIME_PLAINTEXT, "401 Unauthorized: Basic Auth required");
            response.addHeader("WWW-Authenticate", "Basic realm=\"Android IP Camera\"");
            response.addHeader("Cache-Control", "no-store");
            return response;
        }

        // Record active session and refresh last-seen time for idle timeout tracking
        registry.recordActivity(clientIp, isSecure ? "HTTPS" : "HTTP");

        // 3. Route Handling
        if ("/".equals(uri) || "/index.html".equals(uri)) {
            try {
                InputStream is = context.getResources().openRawResource(R.raw.web_panel);
                Response response = newChunkedResponse(Response.Status.OK, "text/html; charset=UTF-8", is);
                response.addHeader("Cache-Control", "no-cache");
                return response;
            } catch (Exception e) {
                return newFixedLengthResponse(Response.Status.INTERNAL_ERROR, MIME_PLAINTEXT, "Error loading web panel HTML: " + e.getMessage());
            }
        }

        if ("/video/snapshot.jpg".equals(uri) || "/shot.jpg".equals(uri)) {
            byte[] jpeg = CameraManager.getInstance(context).getLatestJpegFrame();
            if (jpeg != null && jpeg.length > 0) {
                Response response = newFixedLengthResponse(Response.Status.OK, "image/jpeg", new ByteArrayInputStream(jpeg), jpeg.length);
                response.addHeader("Cache-Control", "no-store");
                return response;
            } else {
                Response response = newFixedLengthResponse(Response.Status.SERVICE_UNAVAILABLE, MIME_PLAINTEXT, "No JPEG frame available yet");
                response.addHeader("Cache-Control", "no-store");
                response.addHeader("Retry-After", "1");
                return response;
            }
        }

        if ("/video/mjpeg".equals(uri)) {
            return serveMjpegStream(clientIp);
        }

        if ("/video/stream".equals(uri)) {
            return serveFramedVideoStream(clientIp);
        }

        if ("/audio/stream".equals(uri)) {
            return serveAudioStream(session, clientIp);
        }

        if ("/audio/upload".equals(uri) && Method.POST.equals(method)) {
            return handleAudioUpload(session);
        }

        if ("/api/quality".equals(uri) && Method.POST.equals(method)) {
            String presetParam = getQueryParam(session, "preset");
            if ("auto".equalsIgnoreCase(presetParam)) {
                presetParam = "balanced";
            }
            CameraManager.QualityPreset preset = CameraManager.getInstance(context)
                    .setQualityPreset(CameraManager.QualityPreset.fromId(presetParam));
            Runnable callback = onCameraSwitchCallback;
            if (callback != null) {
                callback.run();
            }
            Map<String, Object> body = new HashMap<>();
            body.put("preset", preset.id);
            body.put("label", preset.label);
            body.put("target_fps", preset.targetFps);
            body.put("max_width", preset.maxWidth);
            body.put("max_height", preset.maxHeight);
            body.put("jpeg_quality", preset.jpegQuality);
            Response response = newFixedLengthResponse(Response.Status.OK, "application/json", gson.toJson(body));
            response.addHeader("Cache-Control", "no-store");
            return response;
        }

        if ("/api/camera/switch".equals(uri) && Method.POST.equals(method)) {
            String requestedFacing = getQueryParam(session, "facing");
            CameraManager cameraManager = CameraManager.getInstance(context);
            String activeFacing;
            if ("front".equalsIgnoreCase(requestedFacing)) {
                activeFacing = cameraManager.setCameraFacing(false);
            } else if ("back".equalsIgnoreCase(requestedFacing) || "main".equalsIgnoreCase(requestedFacing)) {
                activeFacing = cameraManager.setCameraFacing(true);
            } else {
                activeFacing = cameraManager.switchCamera();
            }
            Runnable callback = onCameraSwitchCallback;
            if (callback != null) {
                callback.run();
            }
            Response response = newFixedLengthResponse(Response.Status.OK, "application/json", "{\"camera\":\"" + activeFacing + "\"}");
            response.addHeader("Cache-Control", "no-store");
            return response;
        }

        if ("/api/status".equals(uri)) {
            StatusExporter.StatusData data = StatusExporter.getInstance(context).getStatusData();
            AudioMicEngine micEngine = AudioMicEngine.getInstance();
            CameraManager cm = CameraManager.getInstance(context);
            CameraManager.QualityPreset preset = cm.getQualityPreset();
            Map<String, Object> payload = new HashMap<>();
            payload.put("status", data.status);
            payload.put("camera", cm.getCameraFacing());
            payload.put("quality_preset", preset.id);
            payload.put("quality_label", preset.label);
            payload.put("target_fps", preset.targetFps);
            payload.put("audio_enabled", micEngine.isAudioEnabled());
            payload.put("phone_mic_available", micEngine.isAudioAvailable(context));
            payload.put("phone_mic_capturing", micEngine.isCapturing());
            payload.put("phone_mic_sample_rate", micEngine.getSampleRate());
            payload.put("timeout_remaining_sec", data.timeout_remaining_sec);
            payload.put("idle_timer_paused", data.idle_timer_paused);
            payload.put("ip_address", data.ip_address);
            payload.put("tailscale_ip", data.tailscale_ip);
            payload.put("http_port", data.http_port);
            payload.put("https_port", advertisedHttpsPort);
            payload.put("is_secure", isSecure);
            payload.put("rtsp_port", data.rtsp_port);
            payload.put("active_clients_count", registry.getActiveClientCount());
            payload.put("lan_mode", data.lan_mode);
            payload.put("speaker_muted", AudioSpeakerEngine.getInstance().isMuted());
            payload.put("authenticated_user", authManager.getUsername());
            Response response = newFixedLengthResponse(Response.Status.OK, "application/json", gson.toJson(payload));
            response.addHeader("Cache-Control", "no-store");
            return response;
        }

        if ("/api/sessions".equals(uri)) {
            List<Map<String, String>> sessionList = new ArrayList<>();
            for (ClientSession s : registry.getActiveSessions()) {
                Map<String, String> item = new HashMap<>();
                item.put("ip", s.ip);
                item.put("protocol", s.protocol);
                item.put("duration", s.getDuration());
                sessionList.add(item);
            }
            Response response = newFixedLengthResponse(Response.Status.OK, "application/json", gson.toJson(sessionList));
            response.addHeader("Cache-Control", "no-store");
            return response;
        }

        if ("/api/sessions/disconnect".equals(uri) && Method.POST.equals(method)) {
            String targetIp = getQueryParam(session, "ip");
            if (targetIp != null && !targetIp.isEmpty()) {
                disconnectSession(targetIp);
            }
            Response response = newFixedLengthResponse(Response.Status.OK, "application/json", "{\"status\":\"disconnected\"}");
            response.addHeader("Cache-Control", "no-store");
            return response;
        }

        if ("/api/mute".equals(uri) && Method.POST.equals(method)) {
            String stateStr = getQueryParam(session, "state");
            boolean muted = "true".equalsIgnoreCase(stateStr);
            AudioSpeakerEngine.getInstance().setMuted(muted);
            Response response = newFixedLengthResponse(Response.Status.OK, "application/json", "{\"muted\":" + muted + "}");
            response.addHeader("Cache-Control", "no-store");
            return response;
        }

        return newFixedLengthResponse(Response.Status.NOT_FOUND, MIME_PLAINTEXT, "404 Not Found");
    }

    private Response serveAudioStream(IHTTPSession session, String clientIp) {
        String codecParam = getQueryParam(session, "codec");
        String rateParam = getQueryParam(session, "rate");
        final boolean useAdpcm = !"pcm".equalsIgnoreCase(codecParam);
        final boolean useLowRate = useAdpcm && "8000".equals(rateParam);

        AudioMicEngine micEngine = AudioMicEngine.getInstance();
        ArrayBlockingQueue<byte[]> queue = new ArrayBlockingQueue<>(AUDIO_QUEUE_CAPACITY);
        AudioMicEngine.AudioListener listener = new AudioMicEngine.AudioListener() {
            @Override
            public void onAudioPacket(byte[] data, int sampleRate, boolean adpcm) {
                if (!queue.offer(data)) {
                    queue.poll();
                    queue.offer(data);
                }
            }

            @Override
            public boolean wantsAdpcm() {
                return useAdpcm;
            }

            @Override
            public boolean wantsLowRate() {
                return useLowRate;
            }
        };

        if (!micEngine.addListener(context, listener)) {
            String err = micEngine.getLastError();
            if (err == null || err.isEmpty()) {
                err = "Phone microphone unavailable";
            }
            Response response = newFixedLengthResponse(Response.Status.SERVICE_UNAVAILABLE, MIME_PLAINTEXT, err);
            response.addHeader("Cache-Control", "no-store");
            return response;
        }

        PipedInputStream pis = new PipedInputStream(AUDIO_PIPE_BUFFER_BYTES);
        PipedOutputStream pos = null;
        ManagedStream stream = null;
        try {
            pos = new PipedOutputStream(pis);
            final ManagedStream currentStream = new ManagedStream(pis, pos);
            stream = currentStream;
            registry.registerStream(clientIp, currentStream);

            final int captureRate = micEngine.getSampleRate();
            final int effectiveRate = useLowRate ? (captureRate / 2) : captureRate;
            Thread streamThread = new Thread(() -> {
                try {
                    while (currentStream.active.get() && isAlive() && registry.containsSession(clientIp)) {
                        byte[] chunk = queue.poll(500, TimeUnit.MILLISECONDS);
                        if (chunk != null && chunk.length > 0) {
                            currentStream.pos.write(chunk);
                            currentStream.pos.flush();
                        }
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                } catch (Exception ignored) {
                } finally {
                    micEngine.removeListener(listener);
                    currentStream.close();
                    registry.unregisterStream(clientIp, currentStream);
                }
            }, "AudioStreamThread-" + clientIp);
            streamThread.setDaemon(true);
            streamThread.start();

            Response response = newChunkedResponse(Response.Status.OK, "application/octet-stream", pis);
            response.addHeader("X-Audio-Codec", useAdpcm ? "adpcm" : "pcm");
            response.addHeader("X-Audio-Sample-Rate", String.valueOf(effectiveRate));
            response.addHeader("X-Audio-Channels", "1");
            response.addHeader("X-Audio-Bits", useAdpcm ? "4" : "16");
            response.addHeader("Cache-Control", "no-cache, no-store, must-revalidate");
            response.addHeader("Pragma", "no-cache");
            response.addHeader("Expires", "0");
            response.addHeader("Connection", "close");
            response.setKeepAlive(false);
            return response;
        } catch (Exception e) {
            Log.e(TAG, "Error initializing audio stream", e);
            micEngine.removeListener(listener);
            if (stream != null) {
                stream.close();
                registry.unregisterStream(clientIp, stream);
            } else if (pos != null) {
                try {
                    pos.close();
                } catch (IOException ignored) {}
            }
            try {
                pis.close();
            } catch (IOException ignored) {}
            return newFixedLengthResponse(Response.Status.INTERNAL_ERROR, MIME_PLAINTEXT, "Audio stream initialization error");
        }
    }

    private Response handleAudioUpload(IHTTPSession session) {
        try {
            String endParam = getQueryParam(session, "end");
            boolean isEnd = "1".equals(endParam) || "true".equalsIgnoreCase(endParam);

            String contentLengthHeader = session.getHeaders().get("content-length");
            int contentLength = 0;
            if (contentLengthHeader != null) {
                try {
                    contentLength = Integer.parseInt(contentLengthHeader.trim());
                } catch (NumberFormatException e) {
                    Response response = newFixedLengthResponse(Response.Status.BAD_REQUEST, MIME_PLAINTEXT, "Invalid Content-Length header");
                    response.addHeader("Connection", "close");
                    return response;
                }
            } else if (!isEnd) {
                Response response = newFixedLengthResponse(Response.Status.BAD_REQUEST, MIME_PLAINTEXT, "Missing Content-Length header");
                response.addHeader("Connection", "close");
                return response;
            }

            if (contentLength < 0 || contentLength > MAX_AUDIO_CHUNK_BYTES || (contentLength == 0 && !isEnd)) {
                Response response = newFixedLengthResponse(Response.Status.BAD_REQUEST, MIME_PLAINTEXT, "Audio chunk size out of range");
                response.addHeader("Connection", "close");
                return response;
            }

            AudioSpeakerEngine speaker = AudioSpeakerEngine.getInstance();
            if (contentLength > 0) {
                // Read raw binary bytes directly; NanoHTTPD's parseBody() decodes POST bodies as text.
                byte[] payloadBytes = new byte[contentLength];
                InputStream in = session.getInputStream();
                int totalRead = 0;
                while (totalRead < contentLength) {
                    int read = in.read(payloadBytes, totalRead, contentLength - totalRead);
                    if (read == -1) {
                        throw new EOFException("Unexpected end of audio request body");
                    }
                    totalRead += read;
                }

                String codecParam = getQueryParam(session, "codec");
                if ("adpcm".equalsIgnoreCase(codecParam)) {
                    List<ImaAdpcmCodec.DecodedPacket> decodedPackets = ImaAdpcmCodec.decodePackets(payloadBytes);
                    if (decodedPackets == null) {
                        Response response = newFixedLengthResponse(Response.Status.BAD_REQUEST, MIME_PLAINTEXT, "Invalid ADPCM packet");
                        response.addHeader("Cache-Control", "no-store");
                        response.addHeader("Content-Encoding", "identity");
                        return response;
                    }
                    for (ImaAdpcmCodec.DecodedPacket decoded : decodedPackets) {
                        speaker.writePcmAudio(decoded.pcm16LittleEndian, decoded.sampleRate);
                    }
                } else {
                    String sampleRateStr = getQueryParam(session, "samplerate");
                    int sampleRate = 16000;
                    if (sampleRateStr != null) {
                        try {
                            int parsed = Integer.parseInt(sampleRateStr);
                            if (parsed >= 8000 && parsed <= 48000) {
                                sampleRate = parsed;
                            }
                        } catch (NumberFormatException ignored) {}
                    }

                    int alignedLength = payloadBytes.length & ~1;
                    if (alignedLength > 0) {
                        if (alignedLength != payloadBytes.length) {
                            byte[] aligned = new byte[alignedLength];
                            System.arraycopy(payloadBytes, 0, aligned, 0, alignedLength);
                            payloadBytes = aligned;
                        }
                        speaker.writePcmAudio(payloadBytes, sampleRate);
                    }
                }
            }

            if (isEnd) {
                speaker.flush();
            }

            Response response = newFixedLengthResponse(Response.Status.OK, "application/json", "{\"status\":\"ok\"}");
            response.addHeader("Cache-Control", "no-store");
            response.addHeader("Content-Encoding", "identity");
            return response;
        } catch (Exception e) {
            Log.e(TAG, "Audio upload handling error", e);
            Response response = newFixedLengthResponse(Response.Status.INTERNAL_ERROR, MIME_PLAINTEXT, "Error: " + e.getMessage());
            response.addHeader("Connection", "close");
            return response;
        }
    }

    /**
     * Low-latency binary video stream: [4-byte big-endian uint32 length][JPEG bytes].
     * Always drops stale frames on slow links so latency stays minimal over Tailscale.
     */
    private Response serveFramedVideoStream(String clientIp) {
        PipedInputStream pis = new PipedInputStream(VIDEO_STREAM_PIPE_BUFFER_BYTES);
        PipedOutputStream pos = null;
        ManagedStream stream = null;
        try {
            pos = new PipedOutputStream(pis);
            final ManagedStream currentStream = new ManagedStream(pis, pos);
            stream = currentStream;
            registry.registerStream(clientIp, currentStream);

            final CameraManager cameraManager = CameraManager.getInstance(context);
            final AtomicReference<byte[]> pendingFrame = new AtomicReference<>(cameraManager.getLatestJpegFrame());
            final CameraManager.FrameListener frameListener = jpegBytes -> {
                pendingFrame.set(jpegBytes);
                synchronized (currentStream.wakeLock) {
                    currentStream.wakeLock.notifyAll();
                }
            };

            Thread streamThread = new Thread(() -> {
                cameraManager.addFrameListener(frameListener);
                byte[] lenHeader = new byte[4];
                try {
                    byte[] lastSent = null;
                    while (currentStream.active.get() && isAlive() && registry.containsSession(clientIp)) {
                        byte[] jpeg = pendingFrame.getAndSet(null);
                        if (jpeg == null) {
                            jpeg = cameraManager.getLatestJpegFrame();
                        }

                        if (jpeg != null && jpeg.length > 0 && jpeg != lastSent) {
                            lastSent = jpeg;
                            int len = jpeg.length;
                            lenHeader[0] = (byte) ((len >>> 24) & 0xFF);
                            lenHeader[1] = (byte) ((len >>> 16) & 0xFF);
                            lenHeader[2] = (byte) ((len >>> 8) & 0xFF);
                            lenHeader[3] = (byte) (len & 0xFF);
                            currentStream.pos.write(lenHeader);
                            currentStream.pos.write(jpeg);
                            currentStream.pos.flush();
                        } else {
                            synchronized (currentStream.wakeLock) {
                                if (currentStream.active.get() && pendingFrame.get() == null) {
                                    currentStream.wakeLock.wait(500L);
                                }
                            }
                        }
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                } catch (Exception ignored) {
                } finally {
                    cameraManager.removeFrameListener(frameListener);
                    currentStream.close();
                    registry.unregisterStream(clientIp, currentStream);
                }
            }, "VideoStreamThread-" + clientIp);
            streamThread.setDaemon(true);
            streamThread.start();

            Response response = newChunkedResponse(Response.Status.OK, "application/octet-stream", pis);
            response.addHeader("X-Video-Format", "len-jpeg-be32");
            response.addHeader("X-Video-Quality", cameraManager.getQualityPreset().id);
            response.addHeader("Cache-Control", "no-cache, no-store, must-revalidate");
            response.addHeader("Pragma", "no-cache");
            response.addHeader("Expires", "0");
            response.addHeader("Connection", "close");
            response.setKeepAlive(false);
            return response;
        } catch (Exception e) {
            Log.e(TAG, "Error initializing framed video stream", e);
            if (stream != null) {
                stream.close();
                registry.unregisterStream(clientIp, stream);
            } else if (pos != null) {
                try {
                    pos.close();
                } catch (IOException ignored) {}
            }
            try {
                pis.close();
            } catch (IOException ignored) {}
            return newFixedLengthResponse(Response.Status.INTERNAL_ERROR, MIME_PLAINTEXT, "Video stream initialization error");
        }
    }

    private Response serveMjpegStream(String clientIp) {
        PipedInputStream pis = new PipedInputStream(MJPEG_PIPE_BUFFER_BYTES);
        PipedOutputStream pos = null;
        ManagedStream stream = null;
        try {
            pos = new PipedOutputStream(pis);
            final ManagedStream currentStream = new ManagedStream(pis, pos);
            stream = currentStream;
            registry.registerStream(clientIp, currentStream);

            final CameraManager cameraManager = CameraManager.getInstance(context);
            final AtomicReference<byte[]> pendingFrame = new AtomicReference<>(cameraManager.getLatestJpegFrame());
            final CameraManager.FrameListener frameListener = jpegBytes -> {
                pendingFrame.set(jpegBytes);
                synchronized (currentStream.wakeLock) {
                    currentStream.wakeLock.notifyAll();
                }
            };

            Thread streamThread = new Thread(() -> {
                cameraManager.addFrameListener(frameListener);
                try {
                    byte[] lastSent = null;
                    while (currentStream.active.get() && isAlive() && registry.containsSession(clientIp)) {
                        byte[] jpeg = pendingFrame.getAndSet(null);
                        if (jpeg == null) {
                            jpeg = cameraManager.getLatestJpegFrame();
                        }

                        if (jpeg != null && jpeg.length > 0 && jpeg != lastSent) {
                            lastSent = jpeg;
                            String partHeader = "--" + MJPEG_BOUNDARY + "\r\n" +
                                    "Content-Type: image/jpeg\r\n" +
                                    "Content-Length: " + jpeg.length + "\r\n\r\n";
                            currentStream.pos.write(partHeader.getBytes(StandardCharsets.US_ASCII));
                            currentStream.pos.write(jpeg);
                            currentStream.pos.write("\r\n".getBytes(StandardCharsets.US_ASCII));
                            currentStream.pos.flush();
                        } else {
                            synchronized (currentStream.wakeLock) {
                                if (currentStream.active.get() && pendingFrame.get() == null) {
                                    currentStream.wakeLock.wait(500L);
                                }
                            }
                        }
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                } catch (Exception ignored) {
                } finally {
                    cameraManager.removeFrameListener(frameListener);
                    currentStream.close();
                    registry.unregisterStream(clientIp, currentStream);
                }
            }, "MJPEGStreamThread-" + clientIp);
            streamThread.setDaemon(true);
            streamThread.start();

            Response response = newChunkedResponse(Response.Status.OK, "multipart/x-mixed-replace; boundary=" + MJPEG_BOUNDARY, pis);
            response.addHeader("Cache-Control", "no-cache, no-store, must-revalidate");
            response.addHeader("Pragma", "no-cache");
            response.addHeader("Expires", "0");
            response.addHeader("Connection", "close");
            response.setKeepAlive(false);
            return response;

        } catch (Exception e) {
            Log.e(TAG, "Error initializing MJPEG stream", e);
            if (stream != null) {
                stream.close();
                registry.unregisterStream(clientIp, stream);
            } else if (pos != null) {
                try {
                    pos.close();
                } catch (IOException ignored) {}
            }
            try {
                pis.close();
            } catch (IOException ignored) {}
            return newFixedLengthResponse(Response.Status.INTERNAL_ERROR, MIME_PLAINTEXT, "MJPEG initialization error");
        }
    }
}

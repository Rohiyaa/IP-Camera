package com.rsos.ipcamera.server;

import android.content.Context;
import android.util.Base64;
import android.util.Log;
import com.rsos.ipcamera.security.AuthManager;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicInteger;

public class RtspServer {
    private static final String TAG = "RtspServer";
    public static final int DEFAULT_RTSP_PORT = 8554;

    private final Context context;
    private final int port;
    private ServerSocket serverSocket;
    private boolean isRunning = false;
    private Thread serverThread;
    private final AtomicInteger activeClients = new AtomicInteger(0);

    public int getActiveClientCount() {
        return activeClients.get();
    }

    public RtspServer(Context context, int port) {
        this.context = context.getApplicationContext();
        this.port = port;
    }

    public synchronized void start() {
        if (isRunning) return;
        isRunning = true;

        serverThread = new Thread(() -> {
            try {
                serverSocket = new ServerSocket(port);
                Log.d(TAG, "RTSP Server started listening on port " + port);

                while (isRunning && !serverSocket.isClosed()) {
                    Socket clientSocket = serverSocket.accept();
                    new Thread(new RtspClientHandler(clientSocket)).start();
                }
            } catch (Exception e) {
                if (isRunning) {
                    Log.e(TAG, "RTSP Server socket error", e);
                }
            }
        }, "RtspServerThread");

        serverThread.start();
    }

    public synchronized void stop() {
        isRunning = false;
        if (serverSocket != null) {
            try {
                serverSocket.close();
            } catch (Exception ignored) {}
            serverSocket = null;
        }
    }

    private class RtspClientHandler implements Runnable {
        private final Socket socket;
        private String clientIp;

        public RtspClientHandler(Socket socket) {
            this.socket = socket;
            if (socket.getInetAddress() != null) {
                this.clientIp = socket.getInetAddress().getHostAddress();
            } else {
                this.clientIp = "127.0.0.1";
            }
        }

        @Override
        public void run() {
            AuthManager authManager = AuthManager.getInstance(context);
            if (authManager.isIpBanned(clientIp)) {
                try { socket.close(); } catch (Exception ignored) {}
                return;
            }

            boolean counted = false;
            try (BufferedReader reader = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
                 OutputStream os = socket.getOutputStream()) {

                int cseq = 0;
                String line;
                while ((line = reader.readLine()) != null) {
                    if (line.isEmpty()) continue;

                    String[] requestLine = line.split(" ");
                    if (requestLine.length < 3) continue;

                    String method = requestLine[0];
                    String url = requestLine[1];

                    // Read headers
                    int currentCseq = 0;
                    String authHeader = null;
                    while ((line = reader.readLine()) != null && !line.isEmpty()) {
                        if (line.toLowerCase().startsWith("cseq:")) {
                            try {
                                currentCseq = Integer.parseInt(line.substring(5).trim());
                            } catch (NumberFormatException ignored) {}
                        } else if (line.toLowerCase().startsWith("authorization:")) {
                            authHeader = line.substring(14).trim();
                        }
                    }
                    cseq = currentCseq;

                    // Validate Authentication
                    boolean authenticated = false;
                    if (authHeader != null && authHeader.startsWith("Basic ")) {
                        String b64 = authHeader.substring(6).trim();
                        String creds = new String(Base64.decode(b64, Base64.NO_WRAP), StandardCharsets.UTF_8);
                        String[] parts = creds.split(":", 2);
                        if (parts.length == 2 && authManager.validateCredentials(parts[0], parts[1])) {
                            authenticated = true;
                        }
                    }

                    if (!authenticated) {
                        authManager.recordFailedLogin(clientIp);
                        String authResponse = "RTSP/1.0 401 Unauthorized\r\n" +
                                "CSeq: " + cseq + "\r\n" +
                                "WWW-Authenticate: Basic realm=\"Android IP Camera RTSP\"\r\n\r\n";
                        os.write(authResponse.getBytes(StandardCharsets.UTF_8));
                        os.flush();
                        continue;
                    }

                    authManager.resetFailedLogins(clientIp);
                    if (!counted) {
                        activeClients.incrementAndGet();
                        counted = true;
                    }

                    if ("OPTIONS".equalsIgnoreCase(method)) {
                        String resp = "RTSP/1.0 200 OK\r\n" +
                                "CSeq: " + cseq + "\r\n" +
                                "Public: OPTIONS, DESCRIBE, SETUP, TEARDOWN, PLAY\r\n\r\n";
                        os.write(resp.getBytes(StandardCharsets.UTF_8));
                        os.flush();
                    } else if ("DESCRIBE".equalsIgnoreCase(method)) {
                        String sdp = "v=0\r\n" +
                                "o=- 0 0 IN IP4 0.0.0.0\r\n" +
                                "s=Android IP Camera RTSP Stream\r\n" +
                                "c=IN IP4 0.0.0.0\r\n" +
                                "t=0 0\r\n" +
                                "m=video 0 RTP/AVP 96\r\n" +
                                "a=rtpmap:96 H264/90000\r\n" +
                                "a=control:track0\r\n";
                        byte[] sdpBytes = sdp.getBytes(StandardCharsets.UTF_8);

                        String resp = "RTSP/1.0 200 OK\r\n" +
                                "CSeq: " + cseq + "\r\n" +
                                "Content-Type: application/sdp\r\n" +
                                "Content-Length: " + sdpBytes.length + "\r\n\r\n";
                        os.write(resp.getBytes(StandardCharsets.UTF_8));
                        os.write(sdpBytes);
                        os.flush();
                    } else if ("SETUP".equalsIgnoreCase(method)) {
                        String resp = "RTSP/1.0 200 OK\r\n" +
                                "CSeq: " + cseq + "\r\n" +
                                "Session: 12345678;timeout=60\r\n" +
                                "Transport: RTP/AVP;unicast;client_port=8000-8001;server_port=9000-9001\r\n\r\n";
                        os.write(resp.getBytes(StandardCharsets.UTF_8));
                        os.flush();
                    } else if ("PLAY".equalsIgnoreCase(method)) {
                        String resp = "RTSP/1.0 200 OK\r\n" +
                                "CSeq: " + cseq + "\r\n" +
                                "Session: 12345678\r\n" +
                                "Range: npt=0.000-\r\n\r\n";
                        os.write(resp.getBytes(StandardCharsets.UTF_8));
                        os.flush();
                    } else if ("TEARDOWN".equalsIgnoreCase(method)) {
                        String resp = "RTSP/1.0 200 OK\r\n" +
                                "CSeq: " + cseq + "\r\n\r\n";
                        os.write(resp.getBytes(StandardCharsets.UTF_8));
                        os.flush();
                        break;
                    }
                }
            } catch (Exception e) {
                Log.d(TAG, "RTSP client connection closed (" + clientIp + ")");
            } finally {
                if (counted) {
                    activeClients.decrementAndGet();
                }
                try { socket.close(); } catch (Exception ignored) {}
            }
        }
    }
}

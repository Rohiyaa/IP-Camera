package com.rsos.ipcamera.server;

import android.content.Context;
import android.net.wifi.WifiManager;
import android.util.Log;

import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.MulticastSocket;
import java.nio.charset.StandardCharsets;
import java.util.UUID;

public class OnvifServer {
    private static final String TAG = "OnvifServer";
    public static final int WS_DISCOVERY_PORT = 3702;
    private static final String MULTICAST_ADDRESS = "239.255.255.250";

    private final Context context;
    private MulticastSocket multicastSocket;
    private WifiManager.MulticastLock multicastLock;
    private boolean isRunning = false;
    private Thread discoveryThread;

    public OnvifServer(Context context) {
        this.context = context.getApplicationContext();
    }

    public synchronized void start() {
        if (isRunning) return;
        isRunning = true;

        try {
            WifiManager wifiManager = (WifiManager) context.getSystemService(Context.WIFI_SERVICE);
            if (wifiManager != null) {
                multicastLock = wifiManager.createMulticastLock("onvif_multicast_lock");
                multicastLock.acquire();
            }
        } catch (Exception e) {
            Log.w(TAG, "Could not acquire MulticastLock", e);
        }

        discoveryThread = new Thread(() -> {
            try {
                InetAddress group = InetAddress.getByName(MULTICAST_ADDRESS);
                multicastSocket = new MulticastSocket(WS_DISCOVERY_PORT);
                multicastSocket.joinGroup(group);

                Log.d(TAG, "ONVIF WS-Discovery listening on UDP 3702");

                byte[] buffer = new byte[4096];
                while (isRunning && !multicastSocket.isClosed()) {
                    DatagramPacket packet = new DatagramPacket(buffer, buffer.length);
                    multicastSocket.receive(packet);

                    String req = new String(packet.getData(), packet.getOffset(), packet.getLength(), StandardCharsets.UTF_8);
                    if (req.contains("Probe") && req.contains("dn:NetworkVideoTransmitter")) {
                        sendProbeMatch(packet.getAddress(), packet.getPort());
                    }
                }
            } catch (Exception e) {
                if (isRunning) {
                    Log.e(TAG, "ONVIF WS-Discovery error", e);
                }
            }
        }, "OnvifDiscoveryThread");

        discoveryThread.start();
    }

    private void sendProbeMatch(InetAddress clientAddress, int clientPort) {
        try (DatagramSocket socket = new DatagramSocket()) {
            String uuid = UUID.randomUUID().toString();
            String xmlResponse = "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\r\n" +
                    "<e:Envelope xmlns:e=\"http://www.w3.org/2003/05/soap-envelope\" xmlns:w=\"http://schemas.xmlsoap.org/ws/2004/08/addressing\" xmlns:d=\"http://schemas.xmlsoap.org/ws/2005/04/discovery\" xmlns:dn=\"http://www.onvif.org/ver10/network/wsdl\">\r\n" +
                    "  <e:Header>\r\n" +
                    "    <w:MessageID>urn:uuid:" + uuid + "</w:MessageID>\r\n" +
                    "    <w:RelatesTo>urn:uuid:" + uuid + "</w:RelatesTo>\r\n" +
                    "    <w:To>http://schemas.xmlsoap.org/ws/2004/08/addressing/role/anonymous</w:To>\r\n" +
                    "    <w:Action>http://schemas.xmlsoap.org/ws/2005/04/discovery/ProbeMatches</w:Action>\r\n" +
                    "  </e:Header>\r\n" +
                    "  <e:Body>\r\n" +
                    "    <d:ProbeMatches>\r\n" +
                    "      <d:ProbeMatch>\r\n" +
                    "        <w:EndpointReference><w:Address>urn:uuid:" + uuid + "</w:Address></w:EndpointReference>\r\n" +
                    "        <d:Types>dn:NetworkVideoTransmitter</d:Types>\r\n" +
                    "        <d:Scopes>onvif://www.onvif.org/type/NetworkVideoTransmitter onvif://www.onvif.org/name/AndroidIPCamera</d:Scopes>\r\n" +
                    "        <d:XAddrs>http://0.0.0.0:4444/onvif/device_service</d:XAddrs>\r\n" +
                    "        <d:MetadataVersion>1</d:MetadataVersion>\r\n" +
                    "      </d:ProbeMatch>\r\n" +
                    "    </d:ProbeMatches>\r\n" +
                    "  </e:Body>\r\n" +
                    "</e:Envelope>";

            byte[] data = xmlResponse.getBytes(StandardCharsets.UTF_8);
            DatagramPacket reply = new DatagramPacket(data, data.length, clientAddress, clientPort);
            socket.send(reply);
            Log.d(TAG, "Sent ONVIF ProbeMatch to " + clientAddress.getHostAddress());
        } catch (Exception e) {
            Log.e(TAG, "Failed to send ONVIF ProbeMatch", e);
        }
    }

    public synchronized void stop() {
        isRunning = false;
        if (multicastSocket != null) {
            try {
                multicastSocket.leaveGroup(InetAddress.getByName(MULTICAST_ADDRESS));
                multicastSocket.close();
            } catch (Exception ignored) {}
            multicastSocket = null;
        }
        if (multicastLock != null && multicastLock.isHeld()) {
            try {
                multicastLock.release();
            } catch (Exception ignored) {}
            multicastLock = null;
        }
    }
}

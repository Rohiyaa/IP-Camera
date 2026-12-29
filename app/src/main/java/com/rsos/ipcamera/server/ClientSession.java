package com.rsos.ipcamera.server;

public class ClientSession {
    public String ip;
    public volatile String protocol;
    public final long connectedAt;
    public volatile long lastSeenAt;

    public ClientSession(String ip, String protocol) {
        this.ip = ip;
        this.protocol = protocol;
        long now = System.currentTimeMillis();
        this.connectedAt = now;
        this.lastSeenAt = now;
    }

    public void touch(String proto) {
        this.lastSeenAt = System.currentTimeMillis();
        if (proto != null && !proto.isEmpty() && !proto.equals(this.protocol) && !"HTTP/HTTPS".equals(this.protocol)) {
            this.protocol = "HTTP/HTTPS";
        }
    }

    public String getDuration() {
        long sec = (System.currentTimeMillis() - connectedAt) / 1000;
        if (sec < 60) return sec + "s";
        return (sec / 60) + "m " + (sec % 60) + "s";
    }
}

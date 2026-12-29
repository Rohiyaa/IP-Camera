package com.rsos.ipcamera;

import com.rsos.ipcamera.audio.AudioSpeakerEngine;
import com.rsos.ipcamera.audio.ImaAdpcmCodec;
import com.rsos.ipcamera.camera.CameraManager;
import com.rsos.ipcamera.security.LocalTlsCertificate;
import com.rsos.ipcamera.server.ClientSession;
import com.rsos.ipcamera.server.HttpWebServer;
import com.rsos.ipcamera.service.IpCameraService;
import fi.iki.elonen.NanoHTTPD;
import org.junit.Test;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.KeyStore;
import java.security.SecureRandom;
import java.security.cert.X509Certificate;
import java.util.Arrays;
import java.util.Collection;
import java.util.Date;
import java.util.List;

import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

public class BrowserAccessUnitTest {

    @Test
    public void normalizeIp_stripsIpv4MappedPrefix() {
        assertEquals("192.168.1.42", HttpWebServer.normalizeIp("::ffff:192.168.1.42"));
        assertEquals("192.168.1.42", HttpWebServer.normalizeIp("::FFFF:192.168.1.42"));
        assertEquals("10.0.0.5", HttpWebServer.normalizeIp(" 10.0.0.5 "));
        assertEquals("127.0.0.1", HttpWebServer.normalizeIp(null));
        assertEquals("127.0.0.1", HttpWebServer.normalizeIp("   "));
    }

    @Test
    public void yuv420ToNv21_handlesPlanarWithRowPadding() {
        int width = 4;
        int height = 2;
        ByteBuffer y = ByteBuffer.wrap(new byte[]{
                1, 2, 3, 4, 99, 99,
                5, 6, 7, 8, 99, 99
        });
        ByteBuffer u = ByteBuffer.wrap(new byte[]{10, 20, 99});
        ByteBuffer v = ByteBuffer.wrap(new byte[]{30, 40, 99});

        byte[] nv21 = CameraManager.yuv420ToNv21(width, height, y, 6, 1, u, 3, 1, v, 3, 1);

        assertArrayEquals(new byte[]{
                1, 2, 3, 4,
                5, 6, 7, 8,
                30, 10, 40, 20
        }, nv21);
    }

    @Test
    public void yuv420ToNv21_handlesSemiPlanarWithoutTrailingByte() {
        int width = 4;
        int height = 2;
        ByteBuffer y = ByteBuffer.wrap(new byte[]{
                11, 12, 13, 14,
                21, 22, 23, 24
        });
        byte[] vBacking = new byte[]{50, 60, 70};
        byte[] uBacking = new byte[]{60, 70, 80};
        ByteBuffer v = ByteBuffer.wrap(vBacking);
        ByteBuffer u = ByteBuffer.wrap(uBacking);

        byte[] nv21 = CameraManager.yuv420ToNv21(width, height, y, 4, 1, u, 4, 2, v, 4, 2);

        assertArrayEquals(new byte[]{
                11, 12, 13, 14,
                21, 22, 23, 24,
                50, 60, 70, 80
        }, nv21);
    }

    @Test
    public void fitEvenDimensions_preservesAspectRatioAndEvenSizes() {
        assertArrayEquals(new int[]{320, 240}, CameraManager.fitEvenDimensions(640, 480, 320, 240));
        assertArrayEquals(new int[]{480, 360}, CameraManager.fitEvenDimensions(640, 480, 480, 360));
        assertArrayEquals(new int[]{480, 270}, CameraManager.fitEvenDimensions(640, 360, 480, 360));
        assertArrayEquals(new int[]{640, 480}, CameraManager.fitEvenDimensions(640, 480, 1280, 720));
    }

    @Test
    public void downscaleNv21_scalesYAndVuPlanesCleanly() {
        int srcW = 4;
        int srcH = 4;
        byte[] src = new byte[srcW * srcH + (srcW / 2) * (srcH / 2) * 2];
        for (int i = 0; i < srcW * srcH; i++) {
            src[i] = (byte) (i + 1);
        }
        // VU plane (2x2 chroma)
        int uv = srcW * srcH;
        src[uv] = 100; src[uv + 1] = 101;
        src[uv + 2] = 102; src[uv + 3] = 103;
        src[uv + 4] = 104; src[uv + 5] = 105;
        src[uv + 6] = 106; src[uv + 7] = 107;

        byte[] dst = CameraManager.downscaleNv21(src, 4, 4, 2, 2, null);
        assertEquals(6, dst.length);
        assertArrayEquals(new byte[]{1, 3, 9, 11, 100, 101}, dst);
    }

    @Test
    public void imaAdpcm_compressesFourXAndDecodesCleanSineWave() {
        int sampleCount = 2048;
        int sampleRate = 16000;
        byte[] pcm = new byte[sampleCount * 2];
        for (int i = 0; i < sampleCount; i++) {
            int s = (int) Math.round(Math.sin(2.0 * Math.PI * 440.0 * i / sampleRate) * 16000.0);
            pcm[i * 2] = (byte) (s & 0xFF);
            pcm[i * 2 + 1] = (byte) ((s >> 8) & 0xFF);
        }

        ImaAdpcmCodec.EncodedPacket encoded = ImaAdpcmCodec.encodePacket(pcm, pcm.length, sampleRate, 0);
        // Header (10) + ceil(2047 / 2) = 1034 bytes vs 4096 bytes raw (~4x compression)
        assertEquals(1034, encoded.data.length);

        ImaAdpcmCodec.DecodedPacket decoded = ImaAdpcmCodec.decodePacket(encoded.data);
        assertNotNull(decoded);
        assertEquals(sampleRate, decoded.sampleRate);
        assertEquals(sampleCount, decoded.sampleCount);

        double sumSqErr = 0;
        double sumSqSig = 0;
        for (int i = 0; i < sampleCount; i++) {
            int orig = (short) ((pcm[i * 2] & 0xFF) | ((pcm[i * 2 + 1] & 0xFF) << 8));
            int rec = (short) ((decoded.pcm16LittleEndian[i * 2] & 0xFF) | ((decoded.pcm16LittleEndian[i * 2 + 1] & 0xFF) << 8));
            double err = orig - rec;
            sumSqErr += err * err;
            sumSqSig += (double) orig * orig;
        }
        double snrDb = 10.0 * Math.log10(sumSqSig / Math.max(1.0, sumSqErr));
        assertTrue("Expected high ADPCM SNR, got " + snrDb + " dB", snrDb > 25.0);

        byte[] half = ImaAdpcmCodec.downsampleHalf(pcm, pcm.length);
        assertEquals(sampleCount, half.length); // half samples * 2 bytes
    }

    @Test
    public void imaAdpcm_decodePacketsHandlesConcatenatedBatchAndRejectsTruncation() {
        int sampleRate = 16000;
        int samplesPerPacket = 1024;
        byte[] pcm1 = new byte[samplesPerPacket * 2];
        byte[] pcm2 = new byte[samplesPerPacket * 2];
        for (int i = 0; i < samplesPerPacket; i++) {
            int s1 = (int) Math.round(Math.sin(2.0 * Math.PI * 300.0 * i / sampleRate) * 10000.0);
            int s2 = (int) Math.round(Math.sin(2.0 * Math.PI * 600.0 * i / sampleRate) * 10000.0);
            pcm1[i * 2] = (byte) (s1 & 0xFF);
            pcm1[i * 2 + 1] = (byte) ((s1 >> 8) & 0xFF);
            pcm2[i * 2] = (byte) (s2 & 0xFF);
            pcm2[i * 2 + 1] = (byte) ((s2 >> 8) & 0xFF);
        }

        ImaAdpcmCodec.EncodedPacket p1 = ImaAdpcmCodec.encodePacket(pcm1, pcm1.length, sampleRate, 0);
        ImaAdpcmCodec.EncodedPacket p2 = ImaAdpcmCodec.encodePacket(pcm2, pcm2.length, sampleRate, p1.nextStepIndex);

        byte[] batch = new byte[p1.data.length + p2.data.length];
        System.arraycopy(p1.data, 0, batch, 0, p1.data.length);
        System.arraycopy(p2.data, 0, batch, p1.data.length, p2.data.length);

        List<ImaAdpcmCodec.DecodedPacket> decoded = ImaAdpcmCodec.decodePackets(batch);
        assertNotNull(decoded);
        assertEquals(2, decoded.size());
        assertEquals(samplesPerPacket, decoded.get(0).sampleCount);
        assertEquals(samplesPerPacket, decoded.get(1).sampleCount);
        assertEquals(sampleRate, decoded.get(0).sampleRate);
        assertEquals(sampleRate, decoded.get(1).sampleRate);

        byte[] truncated = Arrays.copyOf(batch, batch.length - 5);
        assertEquals(null, ImaAdpcmCodec.decodePackets(truncated));
        assertEquals(null, ImaAdpcmCodec.decodePackets(new byte[0]));
    }

    @Test
    public void speakerJitterBuffer_prebuffersFlushesShortClipsAndAdaptsOnUnderrun() {
        AudioSpeakerEngine.JitterBuffer jb = new AudioSpeakerEngine.JitterBuffer(16000);
        short[] out = new short[320]; // 20 ms chunk at 16 kHz

        // Push 128 ms (2048 samples): below 240 ms prebuffer, should hold before playing
        byte[] chunk128ms = new byte[2048 * 2];
        for (int i = 0; i < 2048; i++) {
            short v = 12000;
            chunk128ms[i * 2] = (byte) (v & 0xFF);
            chunk128ms[i * 2 + 1] = (byte) ((v >> 8) & 0xFF);
        }
        jb.pushPcm16Le(chunk128ms, 16000, 1000L);
        assertEquals(0, jb.pull(out, out.length, 1050L));
        assertFalse(jb.isPlaying());

        // Push another 128 ms (total 256 ms >= 240 ms): should start playing smoothly
        jb.pushPcm16Le(chunk128ms, 16000, 1128L);
        int read = jb.pull(out, out.length, 1130L);
        assertEquals(320, read);
        assertTrue(jb.isPlaying());
        // First sample should fade in from 0 rather than jumping straight to 12000
        assertEquals(0, out[0]);
        assertTrue(out[out.length - 1] > 10000);

        // Drain all buffered audio without flush -> triggers underrun & bumps prebuffer margin
        int guard = 0;
        while (jb.isPlaying() && guard < 30) {
            jb.pull(out, out.length, 1200L + guard * 20L);
            guard++;
        }
        assertEquals(1, jb.getUnderrunCount());
        assertEquals(AudioSpeakerEngine.JitterBuffer.BASE_PREBUFFER_MS + AudioSpeakerEngine.JitterBuffer.PREBUFFER_STEP_MS,
                jb.getEffectivePrebufferMs());

        // Short utterance (< prebuffer) plays immediately when flush() is signaled
        jb.pushPcm16Le(chunk128ms, 16000, 1500L);
        assertEquals(0, jb.pull(out, out.length, 1510L));
        jb.requestFlush();
        assertEquals(320, jb.pull(out, out.length, 1520L));
        assertTrue(jb.isPlaying());

        // Timeout flush also prevents short utterances from staying stuck if end signal is lost
        jb.clear();
        jb.pushPcm16Le(chunk128ms, 16000, 3500L);
        assertEquals(0, jb.pull(out, out.length, 3600L));
        assertEquals(320, jb.pull(out, out.length, 3500L + AudioSpeakerEngine.JitterBuffer.WAIT_FLUSH_TIMEOUT_MS));

        // Overflow trims oldest audio to keep latency bounded
        jb.clear();
        for (int i = 0; i < 15; i++) {
            jb.pushPcm16Le(chunk128ms, 16000, 5000L + i * 10L); // ~1920 ms pushed
        }
        assertTrue("Expected jitter buffer to stay bounded, got " + jb.getBufferedSamples(),
                jb.getBufferedSamples() <= (16000 * AudioSpeakerEngine.JitterBuffer.MAX_BUFFERED_MS) / 1000);
    }

    @Test
    public void isTailscaleIpv4_matchesOnlyTunnelCgnatAddresses() {
        assertTrue(IpCameraService.isTailscaleIpv4("tun0", "100.64.12.34"));
        assertTrue(IpCameraService.isTailscaleIpv4("tailscale0", "100.127.255.1"));
        assertFalse(IpCameraService.isTailscaleIpv4("rmnet_data0", "100.70.1.2"));
        assertFalse(IpCameraService.isTailscaleIpv4("tun0", "100.63.1.2"));
        assertFalse(IpCameraService.isTailscaleIpv4("tun0", "192.168.1.5"));
    }

    @Test
    public void idleCountdown_resetsWhileClientsConnectedAndCountsDownWhenIdle() {
        assertEquals(300L, IpCameraService.advanceIdleSeconds(42L, 300L, 1));
        assertEquals(300L, IpCameraService.advanceIdleSeconds(300L, 300L, 2));
        assertEquals(299L, IpCameraService.advanceIdleSeconds(300L, 300L, 0));
        assertEquals(0L, IpCameraService.advanceIdleSeconds(1L, 300L, 0));
        assertEquals(0L, IpCameraService.advanceIdleSeconds(0L, 300L, 0));
        assertEquals(0L, IpCameraService.advanceIdleSeconds(0L, 0L, 0));
    }

    @Test
    public void sessionRegistry_tracksProtocolAndPrunesInactiveSessions() {
        HttpWebServer.SessionRegistry registry = new HttpWebServer.SessionRegistry();
        registry.recordActivity("192.168.1.50", "HTTP");
        registry.recordActivity("192.168.1.50", "HTTPS");

        List<ClientSession> sessions = registry.getActiveSessions();
        assertEquals(1, sessions.size());
        assertEquals("HTTP/HTTPS", sessions.get(0).protocol);

        sessions.get(0).lastSeenAt = System.currentTimeMillis() - 30_000L;
        assertEquals(0, registry.getActiveClientCount());
    }

    @Test
    public void selfSignedCertificate_isValidV3WithLanAndTailscaleSan() throws Exception {
        KeyPairGenerator kpg = KeyPairGenerator.getInstance("RSA");
        kpg.initialize(2048, new SecureRandom());
        KeyPair keyPair = kpg.generateKeyPair();

        Date notBefore = new Date(System.currentTimeMillis() - 60_000L);
        Date notAfter = new Date(System.currentTimeMillis() + 365L * 24L * 60L * 60L * 1000L);
        X509Certificate cert = LocalTlsCertificate.generateSelfSignedCertificate(
                keyPair,
                Arrays.asList("192.168.1.42", "100.88.10.20"),
                notBefore,
                notAfter
        );

        assertEquals(3, cert.getVersion());
        cert.checkValidity();
        cert.verify(keyPair.getPublic());
        assertTrue(cert.getBasicConstraints() >= 0);
        assertTrue(cert.getExtendedKeyUsage().contains("1.3.6.1.5.5.7.3.1"));

        Collection<List<?>> sans = cert.getSubjectAlternativeNames();
        boolean hasLanIp = false;
        boolean hasTailscaleIp = false;
        boolean hasLoopback = false;
        boolean hasLocalhost = false;
        for (List<?> entry : sans) {
            int type = (Integer) entry.get(0);
            String val = String.valueOf(entry.get(1));
            if (type == 7 && "192.168.1.42".equals(val)) hasLanIp = true;
            if (type == 7 && "100.88.10.20".equals(val)) hasTailscaleIp = true;
            if (type == 7 && "127.0.0.1".equals(val)) hasLoopback = true;
            if (type == 2 && "localhost".equals(val)) hasLocalhost = true;
        }
        assertTrue(hasLanIp);
        assertTrue(hasTailscaleIp);
        assertTrue(hasLoopback);
        assertTrue(hasLocalhost);
    }

    @Test
    public void nanoHttpdTlsHandshake_succeedsWithGeneratedKeyStore() throws Exception {
        char[] password = "test-password".toCharArray();
        KeyStore ks = LocalTlsCertificate.createSelfSignedKeyStore("127.0.0.1", password);
        LocalTlsCertificate.TlsConfig tlsConfig = LocalTlsCertificate.buildTlsConfig(ks, password);

        NanoHTTPD server = new NanoHTTPD("127.0.0.1", 0) {
            @Override
            public Response serve(IHTTPSession session) {
                return newFixedLengthResponse(Response.Status.OK, MIME_PLAINTEXT, "tls-ok");
            }
        };
        server.makeSecure(tlsConfig.serverSocketFactory, tlsConfig.protocols);
        server.start();
        try {
            int port = server.getListeningPort();
            SSLContext clientSsl = SSLContext.getInstance("TLS");
            clientSsl.init(null, new TrustManager[]{new X509TrustManager() {
                @Override public void checkClientTrusted(X509Certificate[] chain, String authType) {}
                @Override public void checkServerTrusted(X509Certificate[] chain, String authType) {}
                @Override public X509Certificate[] getAcceptedIssuers() { return new X509Certificate[0]; }
            }}, new SecureRandom());

            HttpsURLConnection conn = (HttpsURLConnection) new java.net.URL("https://127.0.0.1:" + port + "/").openConnection();
            conn.setSSLSocketFactory(clientSsl.getSocketFactory());
            conn.setHostnameVerifier((hostname, session) -> true);
            assertEquals(200, conn.getResponseCode());
            try (BufferedReader reader = new BufferedReader(new InputStreamReader(conn.getInputStream(), StandardCharsets.UTF_8))) {
                assertEquals("tls-ok", reader.readLine());
            } finally {
                conn.disconnect();
            }
        } finally {
            server.stop();
        }
    }
}

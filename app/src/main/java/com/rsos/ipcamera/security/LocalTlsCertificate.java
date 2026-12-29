package com.rsos.ipcamera.security;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.Log;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.math.BigInteger;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.KeyStore;
import java.security.PrivateKey;
import java.security.SecureRandom;
import java.security.Signature;
import java.security.cert.Certificate;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Date;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.TimeZone;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLServerSocket;
import javax.net.ssl.SSLServerSocketFactory;

/**
 * Generates and persists a local self-signed X.509v3 TLS certificate (with SAN for the
 * phone's LAN IP, 127.0.0.1, and localhost) so browsers can open the HTTPS panel on LAN
 * and use secure-context APIs like navigator.mediaDevices.getUserMedia().
 */
public class LocalTlsCertificate {
    private static final String TAG = "LocalTlsCertificate";
    private static final String CERT_FILE_NAME = "ipcamera_tls.p12";
    private static final String KEY_ALIAS = "ipcamera_tls";
    private static final String PREF_NAME = "ipcamera_tls_prefs";
    private static final String KEY_STORE_PASS = "keystore_password";
    private static final String KEY_CERT_IP = "cert_ip";
    private static final int VALIDITY_DAYS = 365;

    // OID byte encodings (DER value bytes)
    private static final byte[] OID_SHA256_WITH_RSA = new byte[]{
            0x2A, (byte) 0x86, 0x48, (byte) 0x86, (byte) 0xF7, 0x0D, 0x01, 0x01, 0x0B
    };
    private static final byte[] OID_COMMON_NAME = new byte[]{0x55, 0x04, 0x03};
    private static final byte[] OID_BASIC_CONSTRAINTS = new byte[]{0x55, 0x1D, 0x13};
    private static final byte[] OID_KEY_USAGE = new byte[]{0x55, 0x1D, 0x0F};
    private static final byte[] OID_EXT_KEY_USAGE = new byte[]{0x55, 0x1D, 0x25};
    private static final byte[] OID_SUBJECT_ALT_NAME = new byte[]{0x55, 0x1D, 0x11};
    private static final byte[] OID_EKU_SERVER_AUTH = new byte[]{
            0x2B, 0x06, 0x01, 0x05, 0x05, 0x07, 0x03, 0x01
    };

    public static final class TlsConfig {
        public final SSLServerSocketFactory serverSocketFactory;
        public final String[] protocols;

        TlsConfig(SSLServerSocketFactory serverSocketFactory, String[] protocols) {
            this.serverSocketFactory = serverSocketFactory;
            this.protocols = protocols;
        }
    }

    public static synchronized TlsConfig loadOrCreateTlsConfig(Context context, String lanIp) throws Exception {
        List<String> ips = new ArrayList<>();
        if (lanIp != null && !lanIp.trim().isEmpty()) {
            ips.add(lanIp.trim());
        }
        return loadOrCreateTlsConfig(context, ips);
    }

    public static synchronized TlsConfig loadOrCreateTlsConfig(Context context, List<String> sanIps) throws Exception {
        Context appContext = context.getApplicationContext();
        SharedPreferences prefs = appContext.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE);
        String password = prefs.getString(KEY_STORE_PASS, null);
        if (password == null || password.isEmpty()) {
            byte[] random = new byte[24];
            new SecureRandom().nextBytes(random);
            password = toHex(random);
            prefs.edit().putString(KEY_STORE_PASS, password).apply();
        }
        char[] passChars = password.toCharArray();

        List<String> normalizedIps = normalizeSanIps(sanIps);
        String sanKey = String.join(",", normalizedIps);
        String savedKey = prefs.getString(KEY_CERT_IP, null);
        File certFile = new File(appContext.getFilesDir(), CERT_FILE_NAME);

        KeyStore keyStore = null;
        if (certFile.exists() && sanKey.equals(savedKey)) {
            try {
                KeyStore loaded = KeyStore.getInstance("PKCS12");
                try (FileInputStream fis = new FileInputStream(certFile)) {
                    loaded.load(fis, passChars);
                }
                Certificate cert = loaded.getCertificate(KEY_ALIAS);
                if (cert instanceof X509Certificate) {
                    X509Certificate x509 = (X509Certificate) cert;
                    Date soon = new Date(System.currentTimeMillis() + 7L * 24L * 60L * 60L * 1000L);
                    x509.checkValidity(soon);
                    keyStore = loaded;
                }
            } catch (Exception e) {
                Log.w(TAG, "Existing TLS certificate invalid or expiring; regenerating", e);
            }
        }

        if (keyStore == null) {
            keyStore = createSelfSignedKeyStore(normalizedIps, passChars);
            try (FileOutputStream fos = new FileOutputStream(certFile)) {
                keyStore.store(fos, passChars);
            }
            prefs.edit().putString(KEY_CERT_IP, sanKey).apply();
            Log.i(TAG, "Generated new self-signed TLS certificate for IPs " + sanKey);
        }

        return buildTlsConfig(keyStore, passChars);
    }

    public static List<String> normalizeSanIps(List<String> rawIps) {
        Set<String> unique = new LinkedHashSet<>();
        if (rawIps != null) {
            for (String ip : rawIps) {
                if (ip != null && !ip.trim().isEmpty()) {
                    unique.add(ip.trim());
                }
            }
        }
        unique.add("127.0.0.1");
        List<String> sorted = new ArrayList<>(unique);
        Collections.sort(sorted);
        return sorted;
    }

    public static KeyStore createSelfSignedKeyStore(String lanIp, char[] password) throws Exception {
        return createSelfSignedKeyStore(Collections.singletonList(lanIp), password);
    }

    public static KeyStore createSelfSignedKeyStore(List<String> sanIps, char[] password) throws Exception {
        KeyPairGenerator kpg = KeyPairGenerator.getInstance("RSA");
        kpg.initialize(2048, new SecureRandom());
        KeyPair keyPair = kpg.generateKeyPair();

        Date notBefore = new Date(System.currentTimeMillis() - 24L * 60L * 60L * 1000L);
        Date notAfter = new Date(System.currentTimeMillis() + VALIDITY_DAYS * 24L * 60L * 60L * 1000L);
        X509Certificate cert = generateSelfSignedCertificate(keyPair, sanIps, notBefore, notAfter);

        KeyStore keyStore = KeyStore.getInstance("PKCS12");
        keyStore.load(null, null);
        keyStore.setKeyEntry(KEY_ALIAS, keyPair.getPrivate(), password, new Certificate[]{cert});
        return keyStore;
    }

    public static TlsConfig buildTlsConfig(KeyStore keyStore, char[] password) throws Exception {
        KeyManagerFactory kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        kmf.init(keyStore, password);

        SSLContext sslContext = SSLContext.getInstance("TLS");
        sslContext.init(kmf.getKeyManagers(), null, new SecureRandom());
        SSLServerSocketFactory factory = sslContext.getServerSocketFactory();
        String[] protocols = selectModernTlsProtocols(factory);
        return new TlsConfig(factory, protocols);
    }

    private static String[] selectModernTlsProtocols(SSLServerSocketFactory factory) {
        try (SSLServerSocket probe = (SSLServerSocket) factory.createServerSocket()) {
            List<String> supported = Arrays.asList(probe.getSupportedProtocols());
            List<String> selected = new ArrayList<>();
            if (supported.contains("TLSv1.3")) {
                selected.add("TLSv1.3");
            }
            if (supported.contains("TLSv1.2")) {
                selected.add("TLSv1.2");
            }
            return selected.isEmpty() ? null : selected.toArray(new String[0]);
        } catch (Exception e) {
            return new String[]{"TLSv1.2"};
        }
    }

    public static X509Certificate generateSelfSignedCertificate(
            KeyPair keyPair,
            String lanIp,
            Date notBefore,
            Date notAfter
    ) throws Exception {
        return generateSelfSignedCertificate(keyPair, Collections.singletonList(lanIp), notBefore, notAfter);
    }

    public static X509Certificate generateSelfSignedCertificate(
            KeyPair keyPair,
            List<String> sanIps,
            Date notBefore,
            Date notAfter
    ) throws Exception {
        List<String> normalizedIps = normalizeSanIps(sanIps);
        String commonName = normalizedIps.isEmpty() ? "Android IP Camera" : normalizedIps.get(0);
        byte[] sigAlgId = derSequence(derConcat(
                derOid(OID_SHA256_WITH_RSA),
                new byte[]{0x05, 0x00} // NULL
        ));

        byte[] version = derExplicitTag(0, derInteger(BigInteger.valueOf(2))); // X.509 v3
        byte[] serialBytes = new byte[16];
        new SecureRandom().nextBytes(serialBytes);
        BigInteger serial = new BigInteger(1, serialBytes);
        if (serial.equals(BigInteger.ZERO)) {
            serial = BigInteger.ONE;
        }
        byte[] serialNumber = derInteger(serial);

        byte[] name = derSequence(derSet(derSequence(derConcat(
                derOid(OID_COMMON_NAME),
                derUtf8String(commonName)
        ))));

        byte[] validity = derSequence(derConcat(
                derTime(notBefore),
                derTime(notAfter)
        ));

        byte[] spki = keyPair.getPublic().getEncoded();

        byte[] extensions = derExplicitTag(3, derSequence(derConcat(
                // BasicConstraints (critical): CA=TRUE
                derExtension(OID_BASIC_CONSTRAINTS, true, derSequence(new byte[]{0x01, 0x01, (byte) 0xFF})),
                // KeyUsage (critical): digitalSignature (bit 0), keyEncipherment (bit 2), keyCertSign (bit 5)
                derExtension(OID_KEY_USAGE, true, new byte[]{0x03, 0x02, 0x02, (byte) 0xA4}),
                // ExtendedKeyUsage: serverAuth
                derExtension(OID_EXT_KEY_USAGE, false, derSequence(derOid(OID_EKU_SERVER_AUTH))),
                // SubjectAlternativeName: iPAddress entries + dNSName(localhost)
                derExtension(OID_SUBJECT_ALT_NAME, false, buildSanValue(normalizedIps))
        )));

        byte[] tbsCertificate = derSequence(derConcat(
                version,
                serialNumber,
                sigAlgId,
                name,
                validity,
                name,
                spki,
                extensions
        ));

        PrivateKey privateKey = keyPair.getPrivate();
        Signature signature = Signature.getInstance("SHA256withRSA");
        signature.initSign(privateKey);
        signature.update(tbsCertificate);
        byte[] sigBytes = signature.sign();

        byte[] certDer = derSequence(derConcat(
                tbsCertificate,
                sigAlgId,
                derBitString(sigBytes)
        ));

        CertificateFactory cf = CertificateFactory.getInstance("X.509");
        return (X509Certificate) cf.generateCertificate(new java.io.ByteArrayInputStream(certDer));
    }

    private static byte[] buildSanValue(List<String> normalizedIps) {
        ByteArrayOutputStream entries = new ByteArrayOutputStream();
        for (String ip : normalizedIps) {
            byte[] ipBytes = parseLiteralIp(ip);
            if (ipBytes != null) {
                writeTlv(entries, 0x87, ipBytes); // [7] IMPLICIT iPAddress
            }
        }
        writeTlv(entries, 0x82, "localhost".getBytes(StandardCharsets.US_ASCII)); // [2] IMPLICIT dNSName
        return derSequence(entries.toByteArray());
    }

    private static byte[] parseLiteralIp(String ip) {
        if (ip == null || ip.isEmpty()) {
            return null;
        }
        // Avoid DNS lookups by accepting only literal IPv4 / IPv6 addresses
        if (ip.matches("^\\d{1,3}(\\.\\d{1,3}){3}$") || ip.contains(":")) {
            try {
                return InetAddress.getByName(ip).getAddress();
            } catch (Exception ignored) {}
        }
        return null;
    }

    private static byte[] derExtension(byte[] oidValue, boolean critical, byte[] extnValue) {
        if (critical) {
            return derSequence(derConcat(
                    derOid(oidValue),
                    new byte[]{0x01, 0x01, (byte) 0xFF},
                    derOctetString(extnValue)
            ));
        }
        return derSequence(derConcat(
                derOid(oidValue),
                derOctetString(extnValue)
        ));
    }

    private static byte[] derTime(Date date) {
        SimpleDateFormat yearFmt = new SimpleDateFormat("yyyy", Locale.US);
        yearFmt.setTimeZone(TimeZone.getTimeZone("UTC"));
        int year = Integer.parseInt(yearFmt.format(date));
        if (year >= 1950 && year <= 2049) {
            SimpleDateFormat fmt = new SimpleDateFormat("yyMMddHHmmss'Z'", Locale.US);
            fmt.setTimeZone(TimeZone.getTimeZone("UTC"));
            return derTlv(0x17, fmt.format(date).getBytes(StandardCharsets.US_ASCII));
        }
        SimpleDateFormat fmt = new SimpleDateFormat("yyyyMMddHHmmss'Z'", Locale.US);
        fmt.setTimeZone(TimeZone.getTimeZone("UTC"));
        return derTlv(0x18, fmt.format(date).getBytes(StandardCharsets.US_ASCII));
    }

    private static byte[] derInteger(BigInteger value) {
        return derTlv(0x02, value.toByteArray());
    }

    private static byte[] derBitString(byte[] bytes) {
        byte[] content = new byte[bytes.length + 1];
        content[0] = 0x00; // 0 unused bits
        System.arraycopy(bytes, 0, content, 1, bytes.length);
        return derTlv(0x03, content);
    }

    private static byte[] derOctetString(byte[] bytes) {
        return derTlv(0x04, bytes);
    }

    private static byte[] derOid(byte[] oidBytes) {
        return derTlv(0x06, oidBytes);
    }

    private static byte[] derUtf8String(String value) {
        return derTlv(0x0C, value.getBytes(StandardCharsets.UTF_8));
    }

    private static byte[] derSequence(byte[] content) {
        return derTlv(0x30, content);
    }

    private static byte[] derSet(byte[] content) {
        return derTlv(0x31, content);
    }

    private static byte[] derExplicitTag(int tagNumber, byte[] content) {
        return derTlv(0xA0 | tagNumber, content);
    }

    private static byte[] derTlv(int tag, byte[] content) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        writeTlv(out, tag, content);
        return out.toByteArray();
    }

    private static void writeTlv(ByteArrayOutputStream out, int tag, byte[] content) {
        out.write(tag);
        int len = content.length;
        if (len < 128) {
            out.write(len);
        } else {
            int numBytes = 0;
            int tmp = len;
            while (tmp > 0) {
                numBytes++;
                tmp >>= 8;
            }
            out.write(0x80 | numBytes);
            for (int i = numBytes - 1; i >= 0; i--) {
                out.write((len >> (i * 8)) & 0xFF);
            }
        }
        out.write(content, 0, len);
    }

    private static byte[] derConcat(byte[]... parts) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (byte[] part : parts) {
            out.write(part, 0, part.length);
        }
        return out.toByteArray();
    }

    private static String toHex(byte[] bytes) {
        StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) {
            sb.append(String.format(Locale.US, "%02x", b & 0xFF));
        }
        return sb.toString();
    }
}

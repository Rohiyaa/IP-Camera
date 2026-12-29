package com.rsos.ipcamera.security;

import android.content.Context;
import android.content.SharedPreferences;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Collections;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

public class AuthManager {
    private static final String PREF_NAME = "ipcamera_auth_prefs";
    private static final String KEY_USERNAME = "username";
    private static final String KEY_PASSWORD = "password";
    private static final String KEY_LAN_ONLY = "lan_only_enabled";
    private static final String KEY_TERMUX_ENABLED = "termux_enabled";
    private static final String KEY_DEFAULT_TIMEOUT = "default_timeout_minutes";
    private static final String KEY_BANNED_IPS = "banned_ips";

    public static final String DEFAULT_USER = "admin";
    public static final String DEFAULT_PASS = "admin";

    private static AuthManager instance;
    private final SharedPreferences prefs;

    // Track failed login count per IP
    private final Map<String, Integer> failedLoginCounts = new ConcurrentHashMap<>();
    private static final int MAX_FAILED_ATTEMPTS = 5;

    private AuthManager(Context context) {
        prefs = context.getApplicationContext().getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE);
    }

    public static synchronized AuthManager getInstance(Context context) {
        if (instance == null) {
            instance = new AuthManager(context);
        }
        return instance;
    }

    public String getUsername() {
        return prefs.getString(KEY_USERNAME, DEFAULT_USER);
    }

    public String getPassword() {
        return prefs.getString(KEY_PASSWORD, DEFAULT_PASS);
    }

    public boolean isDefaultPasswordInUse() {
        return DEFAULT_USER.equals(getUsername()) && DEFAULT_PASS.equals(getPassword());
    }

    public synchronized boolean updateCredentials(String currentPassword, String newUsername, String newPassword) {
        if (!getPassword().equals(currentPassword)) {
            return false;
        }
        if (newUsername == null || newUsername.trim().isEmpty() || newPassword == null || newPassword.trim().isEmpty()) {
            return false;
        }
        prefs.edit()
                .putString(KEY_USERNAME, newUsername.trim())
                .putString(KEY_PASSWORD, newPassword.trim())
                .apply();
        return true;
    }

    public boolean validateCredentials(String user, String pass) {
        if (user == null || pass == null) return false;
        return getUsername().equals(user) && getPassword().equals(pass);
    }

    public boolean validateBasicAuthHeader(String authHeader, String clientIp) {
        if (isIpBanned(clientIp)) {
            return false;
        }
        // Missing Authorization header is the normal initial browser Basic Auth handshake.
        // Do not count it as a failed login attempt or browsers get banned before prompting.
        if (authHeader == null || authHeader.trim().isEmpty()) {
            return false;
        }
        if (!authHeader.regionMatches(true, 0, "Basic ", 0, 6)) {
            recordFailedLogin(clientIp);
            return false;
        }
        try {
            String base64Credentials = authHeader.substring(6).trim();
            byte[] decoded = Base64.getDecoder().decode(base64Credentials);
            String credentials = new String(decoded, StandardCharsets.UTF_8);
            String[] parts = credentials.split(":", 2);
            if (parts.length == 2 && validateCredentials(parts[0], parts[1])) {
                resetFailedLogins(clientIp);
                return true;
            }
        } catch (Exception ignored) {}

        recordFailedLogin(clientIp);
        return false;
    }

    public synchronized void recordFailedLogin(String clientIp) {
        if (clientIp == null || clientIp.isEmpty()) return;
        Integer current = failedLoginCounts.get(clientIp);
        int count = (current != null ? current : 0) + 1;
        failedLoginCounts.put(clientIp, count);
        if (count >= MAX_FAILED_ATTEMPTS) {
            banIp(clientIp);
        }
    }

    public void resetFailedLogins(String clientIp) {
        if (clientIp != null) {
            failedLoginCounts.remove(clientIp);
        }
    }

    public boolean isIpBanned(String ip) {
        if (ip == null) return false;
        Set<String> banned = prefs.getStringSet(KEY_BANNED_IPS, Collections.emptySet());
        return banned.contains(ip);
    }

    public synchronized void banIp(String ip) {
        if (ip == null || ip.isEmpty()) return;
        Set<String> banned = new HashSet<>(prefs.getStringSet(KEY_BANNED_IPS, Collections.emptySet()));
        banned.add(ip);
        prefs.edit().putStringSet(KEY_BANNED_IPS, banned).apply();
    }

    public synchronized void unbanIp(String ip) {
        if (ip == null) return;
        Set<String> banned = new HashSet<>(prefs.getStringSet(KEY_BANNED_IPS, Collections.emptySet()));
        banned.remove(ip);
        prefs.edit().putStringSet(KEY_BANNED_IPS, banned).apply();
        failedLoginCounts.remove(ip);
    }

    public synchronized void clearBannedIps() {
        prefs.edit().remove(KEY_BANNED_IPS).apply();
        failedLoginCounts.clear();
    }

    public Set<String> getBannedIps() {
        return new HashSet<>(prefs.getStringSet(KEY_BANNED_IPS, Collections.emptySet()));
    }

    public boolean isLanOnlyEnabled() {
        return prefs.getBoolean(KEY_LAN_ONLY, true);
    }

    public void setLanOnlyEnabled(boolean enabled) {
        prefs.edit().putBoolean(KEY_LAN_ONLY, enabled).apply();
    }

    public boolean isTermuxTriggerEnabled() {
        return prefs.getBoolean(KEY_TERMUX_ENABLED, true);
    }

    public void setTermuxTriggerEnabled(boolean enabled) {
        prefs.edit().putBoolean(KEY_TERMUX_ENABLED, enabled).apply();
    }

    public int getDefaultTimeoutMinutes() {
        return prefs.getInt(KEY_DEFAULT_TIMEOUT, 5);
    }

    public void setDefaultTimeoutMinutes(int minutes) {
        prefs.edit().putInt(KEY_DEFAULT_TIMEOUT, minutes).apply();
    }
}

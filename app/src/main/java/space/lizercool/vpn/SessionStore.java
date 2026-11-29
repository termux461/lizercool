package space.lizercool.vpn;

import android.content.Context;
import android.content.SharedPreferences;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyPermanentlyInvalidatedException;
import android.security.keystore.KeyProperties;
import android.util.Base64;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.util.UUID;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import javax.crypto.Cipher;
import javax.crypto.AEADBadTagException;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

import org.json.JSONObject;

final class SessionStore {
    private static final String ALIAS = "lizercool.session.v1";
    private static final Object SESSION_LOCK = new Object();
    private static final Object PROTECTION_LOCK = new Object();
    private static final Object DEVICE_LOCK = new Object();
    private static final Set<String> revokedSessions = ConcurrentHashMap.newKeySet();
    private static boolean protectionWriteFailed;
    private static boolean previousProtection;
    private static boolean deviceWriteFailed;
    private final SharedPreferences prefs;
    record Session(String cookie, boolean unavailable) {}
    private static final class MissingSessionKey extends GeneralSecurityException {}

    SessionStore(Context context) {
        this(context.getSharedPreferences("settings", Context.MODE_PRIVATE));
    }

    SessionStore(SharedPreferences prefs) { this.prefs = prefs; }

    private SecretKey key(boolean create) throws Exception {
        KeyStore store = KeyStore.getInstance("AndroidKeyStore");
        store.load(null);
        if (store.getKey(ALIAS, null) instanceof SecretKey secret) return secret;
        if (!create) throw new MissingSessionKey();
        KeyGenerator generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore");
        generator.init(new KeyGenParameterSpec.Builder(ALIAS,
            KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT).setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build());
        return generator.generateKey();
    }

    void replaceSession(String expected, String cookie) throws Exception {
        synchronized (SESSION_LOCK) {
            Session current = readSession();
            if (current.unavailable || !current.cookie.equals(expected)) {
                throw new GeneralSecurityException("Account session unavailable or changed");
            }
            saveSession(cookie);
        }
    }

    private void saveSession(String cookie) throws Exception {
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.ENCRYPT_MODE, key(true));
        byte[] data = cipher.doFinal(cookie.getBytes(StandardCharsets.UTF_8));
        String sealed = Base64.encodeToString(cipher.getIV(), Base64.NO_WRAP) + ":" + Base64.encodeToString(data, Base64.NO_WRAP);
        String previous = prefs.getString("session", null);
        String selected = prefs.getString("selectedServer", null);
        if (!prefs.edit().putString("session", sealed).remove("selectedServer").commit()) {
            prefs.edit().putString("session", previous).putString("selectedServer", selected).apply();
            throw new GeneralSecurityException("Unable to persist session");
        }
    }

    Session session() {
        synchronized (SESSION_LOCK) { return readSession(); }
    }

    private Session readSession() {
        String saved = prefs.getString("session", "");
        if (saved.isEmpty()) return new Session("", false);
        try {
            String[] parts = saved.split(":", 2);
            if (parts.length != 2) throw new IllegalArgumentException("Invalid session ciphertext");
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, key(false), new GCMParameterSpec(128, Base64.decode(parts[0], Base64.NO_WRAP)));
            String cookie = new String(cipher.doFinal(Base64.decode(parts[1], Base64.NO_WRAP)), StandardCharsets.UTF_8);
            if (!LizercoolApi.validSessionCookie(cookie)) throw new IllegalArgumentException("Invalid stored session");
            if (revokedSessions.contains(cookie)) return new Session("", false);
            return new Session(cookie, false);
        } catch (MissingSessionKey | KeyPermanentlyInvalidatedException | AEADBadTagException | IllegalArgumentException damaged) {
            prefs.edit().remove("session").remove("selectedServer").commit();
            return new Session("", false);
        } catch (Exception unavailable) {
            return new Session("", true);
        }
    }

    void recognizeRevokedSession(String cookie) { revokedSessions.add(cookie); }

    boolean clearSession(String expected) {
        synchronized (SESSION_LOCK) {
            Session current = readSession();
            if (current.unavailable || (!current.cookie.isEmpty() && !current.cookie.equals(expected))) return false;
            return prefs.edit().remove("session").remove("selectedServer").commit();
        }
    }

    String selectedServer() { return prefs.getString("selectedServer", ""); }

    void selectedServer(String session, String fingerprint) {
        synchronized (SESSION_LOCK) {
            Session current = readSession();
            if (!current.unavailable && current.cookie.equals(session)) prefs.edit().putString("selectedServer", fingerprint).apply();
        }
    }
    boolean dark() { return prefs.getBoolean("dark", true); }
    void dark(boolean enabled) { prefs.edit().putBoolean("dark", enabled).apply(); }
    boolean notificationPrompted() { return prefs.getBoolean("notificationsPrompted", false); }
    void markNotificationPrompted() { prefs.edit().putBoolean("notificationsPrompted", true).apply(); }
    boolean protectAfterRestart() {
        synchronized (PROTECTION_LOCK) {
            return protectionWriteFailed ? previousProtection : prefs.getBoolean("protectAfterRestart", false);
        }
    }
    boolean protectAfterRestart(boolean enabled) {
        synchronized (PROTECTION_LOCK) {
            if (!protectionWriteFailed) {
                previousProtection = prefs.getBoolean("protectAfterRestart", false);
                if (previousProtection == enabled) return true;
            }
            // A failed commit can still update the in-memory preference. Retry the disk write.
            protectionWriteFailed = !prefs.edit().putBoolean("protectAfterRestart", enabled).commit();
            return !protectionWriteFailed;
        }
    }

    String deviceId() {
        synchronized (DEVICE_LOCK) {
            String value = prefs.getString("device", "");
            if (!value.isEmpty() && !deviceWriteFailed) return value;
            if (value.isEmpty()) value = UUID.randomUUID().toString();
            deviceWriteFailed = !prefs.edit().putString("device", value).commit();
            if (deviceWriteFailed) throw new IllegalStateException("Не удалось сохранить идентификатор устройства");
            return value;
        }
    }

    RoutePolicy policy() {
        try { return RoutePolicy.fromJson(new JSONObject(prefs.getString("routing", ""))); }
        catch (Exception ignored) { return RoutePolicy.defaults(); }
    }

    void policy(RoutePolicy value) {
        try { prefs.edit().putString("routing", value.toJson().toString()).apply(); }
        catch (org.json.JSONException impossible) { throw new IllegalStateException(impossible); }
    }
}

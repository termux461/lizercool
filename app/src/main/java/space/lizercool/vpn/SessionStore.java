package space.lizercool.vpn;

import android.content.Context;
import android.content.SharedPreferences;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyPermanentlyInvalidatedException;
import android.security.keystore.KeyProperties;
import android.util.Base64;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.Collections;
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
    private static final String ROUTING_CATALOG_AUTH_REQUIRED = "routing_catalog_auth_required";
    private static final String LEGACY_ROUTING_CATALOG = "routing_catalog";
    private static final int MAX_CATALOG_BYTES = 64 * 1024;
    private static final Object CATALOG_LOCK = new Object();
    private static final Object SESSION_LOCK = new Object();
    private static final Object PROTECTION_LOCK = new Object();
    private static final Object DEVICE_LOCK = new Object();
    private static final Set<String> revokedSessions = ConcurrentHashMap.newKeySet();
    private static boolean protectionWriteFailed;
    private static boolean strictWriteFailed;
    private static boolean previousProtection;
    private static boolean deviceWriteFailed;
    private record SessionCatalog(String session, SubscriptionCheck.Catalog catalog, long order) {}
    private static volatile SessionCatalog latest;
    private final SharedPreferences prefs;
    private final File catalogFile;
    record Session(String cookie, boolean unavailable) {}
    record SubscriptionDates(Instant expiresAt, long refreshedAt) {}
    private static final class MissingSessionKey extends GeneralSecurityException {}

    SessionStore(Context context) {
        this(context.getSharedPreferences("settings", Context.MODE_PRIVATE), context.getFilesDir());
    }

    SessionStore(SharedPreferences prefs, File filesDir) {
        this.prefs = prefs;
        catalogFile = new File(filesDir, "routing_catalog.json");
    }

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
            if (current.unavailable || !current.cookie.equals(expected) || revokedSessions.contains(cookie)) {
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
        String expiry = prefs.getString("subscriptionExpiresAt", null);
        long refreshedAt = prefs.getLong("subscriptionRefreshedAt", 0);
        boolean catalogAuthRequired = routingCatalogAuthRequired();
        if (!withoutSubscriptionDates(prefs.edit().putString("session", sealed).remove("selectedServer")
                .remove(ROUTING_CATALOG_AUTH_REQUIRED)).commit()) {
            prefs.edit().putString("session", previous).putString("selectedServer", selected)
                .putString("subscriptionExpiresAt", expiry).putLong("subscriptionRefreshedAt", refreshedAt).putBoolean(ROUTING_CATALOG_AUTH_REQUIRED, catalogAuthRequired).apply();
            throw new GeneralSecurityException("Unable to persist session");
        }
        latest = new SessionCatalog(cookie, SubscriptionCheck.Catalog.EMPTY, 0);
    }

    Session session() {
        synchronized (SESSION_LOCK) { return readSession(); }
    }

    private Session readSession() {
        String saved = prefs.getString("session", "");
        if (saved.isEmpty()) { latest = null; return new Session("", false); }
        try {
            String[] parts = saved.split(":", 2);
            if (parts.length != 2) throw new IllegalArgumentException("Invalid session ciphertext");
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, key(false), new GCMParameterSpec(128, Base64.decode(parts[0], Base64.NO_WRAP)));
            String cookie = new String(cipher.doFinal(Base64.decode(parts[1], Base64.NO_WRAP)), StandardCharsets.UTF_8);
            if (!LizercoolApi.validSessionCookie(cookie)) throw new IllegalArgumentException("Invalid stored session");
            if (revokedSessions.contains(cookie)) return new Session("", false);
            if (latest == null || !latest.session.equals(cookie)) latest = new SessionCatalog(cookie, SubscriptionCheck.Catalog.EMPTY, 0);
            return new Session(cookie, false);
        } catch (MissingSessionKey | KeyPermanentlyInvalidatedException | AEADBadTagException | IllegalArgumentException damaged) {
            latest = null;
            withoutSubscriptionDates(prefs.edit().remove("session").remove("selectedServer")).commit();
            return new Session("", false);
        } catch (Exception unavailable) {
            return new Session("", true);
        }
    }

    void recognizeRevokedSession(String cookie) {
        synchronized (SESSION_LOCK) {
            revokedSessions.add(cookie);
            if (latest != null && latest.session.equals(cookie)) latest = null;
        }
    }

    boolean currentCatalogSession(String cookie) {
        var snapshot = latest;
        return snapshot != null && snapshot.session.equals(cookie);
    }

    SubscriptionCheck.Catalog catalog(String session) {
        var snapshot = latest;
        return snapshot != null && snapshot.session.equals(session) ? snapshot.catalog : SubscriptionCheck.Catalog.EMPTY;
    }

    boolean clearSession(String expected) {
        synchronized (SESSION_LOCK) {
            Session current = readSession();
            if (current.unavailable || (!current.cookie.isEmpty() && !current.cookie.equals(expected))) return false;
            String sealed = prefs.getString("session", null);
            String selected = prefs.getString("selectedServer", null);
            String expiry = prefs.getString("subscriptionExpiresAt", null);
            long refreshed = prefs.getLong("subscriptionRefreshedAt", 0);
            SessionCatalog previous = latest;
            latest = null;
            if (withoutSubscriptionDates(prefs.edit().remove("session").remove("selectedServer")).commit()) return true;
            // Android commit() can change the in-memory map even when disk
            // persistence fails. Restore a consistent view and permit retry.
            prefs.edit().putString("session", sealed).putString("selectedServer", selected)
                .putString("subscriptionExpiresAt", expiry).putLong("subscriptionRefreshedAt", refreshed).apply();
            latest = previous;
            return false;
        }
    }

    private static SharedPreferences.Editor withoutSubscriptionDates(SharedPreferences.Editor changes) {
        return changes.remove("subscriptionExpiresAt").remove("subscriptionRefreshedAt");
    }

    SubscriptionDates subscriptionDates() {
        Instant expiresAt;
        try { expiresAt = Instant.parse(prefs.getString("subscriptionExpiresAt", "")); }
        catch (DateTimeParseException invalid) { expiresAt = null; }
        return new SubscriptionDates(expiresAt, prefs.getLong("subscriptionRefreshedAt", 0));
    }

    void recordSubscription(String session, SubscriptionCheck.Result result, String retained, boolean force, long elapsed) {
        recordSubscription(session, result, retained, force, elapsed, 0);
    }

    void recordSubscription(String session, SubscriptionCheck.Result result, String retained, boolean force, long elapsed, long order) {
        synchronized (SESSION_LOCK) {
            if (latest == null || !latest.session.equals(session)) return;
            boolean denied = result.account() != null && result.account().revoked()
                || result.servers() != null && result.servers().isEmpty();
            if (order < latest.order && !denied) return;
            var previous = latest.catalog;
            boolean refresh = previous.shouldRefresh(force, autoRefreshSubscription(), elapsed);
            long latestOrder = result.hasConfirmedAccount(elapsed) || denied ? Math.max(order, latest.order) : latest.order;
            latest = new SessionCatalog(session, previous.after(result, retained, refresh, elapsed), latestOrder);
            var account = result.account();
            if (account == null || (!account.revoked() && !account.activeAt(elapsed))) return;
            Instant expiry = account.expiresAt();
            var dates = subscriptionDates();
            boolean newExpiry = expiry != null && !expiry.equals(dates.expiresAt);
            boolean newList = refresh && result.refreshedServers();
            if (!newExpiry && !newList) return;
            var changes = prefs.edit();
            if (newExpiry) changes.putString("subscriptionExpiresAt", expiry.toString());
            if (newList) changes.putLong("subscriptionRefreshedAt", System.currentTimeMillis());
            changes.apply();
        }
    }

    boolean autoRefreshSubscription() { return prefs.getBoolean("autoRefreshSubscription", true); }
    void autoRefreshSubscription(boolean enabled) { prefs.edit().putBoolean("autoRefreshSubscription", enabled).apply(); }

    boolean hasSavedSession() { return prefs.contains("session"); }

    ServerFavorites favorites() {
        return new ServerFavorites(prefs.getStringSet("favoriteServers", Collections.emptySet()),
            prefs.getBoolean("autoFavoritesOnly", false));
    }

    void favorites(ServerFavorites value) {
        prefs.edit().putStringSet("favoriteServers", value.fingerprints())
            .putBoolean("autoFavoritesOnly", value.autoOnly()).apply();
    }

    String selectedServer() { return prefs.getString("selectedServer", ""); }

    void selectedServer(String session, String fingerprint) {
        synchronized (SESSION_LOCK) {
            Session current = readSession();
            if (!current.unavailable && current.cookie.equals(session)) prefs.edit().putString("selectedServer", fingerprint).apply();
        }
    }
    PingEndpoint pingEndpoint() {
        PingEndpoint endpoint = PingEndpoint.fromId(prefs.getString("pingEndpoint", ""));
        return endpoint == null ? PingEndpoint.CLOUDFLARE : endpoint;
    }

    void pingEndpoint(PingEndpoint endpoint) {
        prefs.edit().putString("pingEndpoint", endpoint.name()).apply();
    }

    boolean dark() { return prefs.getBoolean("dark", true); }
    void dark(boolean enabled) { prefs.edit().putBoolean("dark", enabled).apply(); }
    boolean notificationPrompted() { return prefs.getBoolean("notificationsPrompted", false); }
    void markNotificationPrompted() { prefs.edit().putBoolean("notificationsPrompted", true).apply(); }
    boolean strictGuard() { return prefs.getBoolean("strictGuard", false); }

    void strictGuard(boolean enabled) {
        synchronized (PROTECTION_LOCK) {
            if (!strictWriteFailed && strictGuard() == enabled) return;
            strictWriteFailed = !prefs.edit().putBoolean("strictGuard", enabled).commit();
            if (strictWriteFailed) VpnLog.add(VpnLog.Event.PROTECTION_STORAGE_FAILED);
        }
    }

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
        RoutePolicy local;
        try { local = RoutePolicy.fromJson(new JSONObject(prefs.getString("routing", ""))); }
        catch (Exception ignored) { local = RoutePolicy.defaults(); }
        return local.withCatalog(routingCatalog());
    }

    private RoutePolicy.Catalog routingCatalog() {
        synchronized (CATALOG_LOCK) {
            if (catalogFile.isFile() && catalogFile.length() <= MAX_CATALOG_BYTES) {
                try {
                    var saved = parseCatalog(new String(Files.readAllBytes(catalogFile.toPath()), StandardCharsets.UTF_8));
                    if (prefs.contains(LEGACY_ROUTING_CATALOG)) prefs.edit().remove(LEGACY_ROUTING_CATALOG).apply();
                    return saved;
                } catch (IOException | org.json.JSONException invalid) {
                    // The previous key may still exist if migration was interrupted.
                }
            }
            String raw = prefs.getString(LEGACY_ROUTING_CATALOG, "");
            if (!raw.isEmpty()) {
                try {
                    var legacy = parseCatalog(raw);
                    try {
                        writeCatalog(raw);
                        prefs.edit().remove(LEGACY_ROUTING_CATALOG).apply();
                    } catch (IOException unavailable) {
                        // Keep using the previous catalog and retry migration on the next read.
                    }
                    return legacy;
                } catch (org.json.JSONException invalid) { /* Recover using the bundled catalog. */ }
            }
            return RoutePolicy.Catalog.bundled();
        }
    }

    private static RoutePolicy.Catalog parseCatalog(String raw) throws org.json.JSONException {
        return RoutePolicy.Catalog.parse(new JSONObject(raw));
    }

    private void writeCatalog(String raw) throws IOException {
        byte[] bytes = raw.getBytes(StandardCharsets.UTF_8);
        if (bytes.length > MAX_CATALOG_BYTES) throw new IOException("Routing catalog exceeds size limit");
        var temporary = new File(catalogFile.getParentFile(), catalogFile.getName() + ".tmp").toPath();
        try {
            try (var output = new FileOutputStream(temporary.toFile())) {
                output.write(bytes);
                output.getFD().sync();
            }
            Files.move(temporary, catalogFile.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    static final long CATALOG_INTERVAL_MS = 6 * 60 * 60_000L;

    long catalogDelay(long now) {
        long checked = prefs.getLong("routing_catalog_checked", 0);
        if (checked <= 0 || now < checked) return 0;
        return Math.max(0, CATALOG_INTERVAL_MS - (now - checked));
    }

    boolean routingCatalogAuthRequired() {
        return prefs.getBoolean(ROUTING_CATALOG_AUTH_REQUIRED, false);
    }

    boolean routingCatalogCanResume() {
        return latest != null && !routingCatalogAuthRequired();
    }

    void rejectRoutingCatalogSession(String cookie) {
        synchronized (SESSION_LOCK) {
            if (currentCatalogSession(cookie)) prefs.edit().putBoolean(ROUTING_CATALOG_AUTH_REQUIRED, true).apply();
        }
    }

    boolean acceptCatalogForSession(String cookie, String raw, long now) throws org.json.JSONException, IOException {
        synchronized (SESSION_LOCK) {
            // A response from an old, logged-out or revoked session is not a
            // successful refresh and must not trigger a restart of the tunnel.
            if (cookie.isEmpty() || !currentCatalogSession(cookie) || revokedSessions.contains(cookie)) return false;
            acceptCatalog(raw, now);
            return true;
        }
    }

    void acceptCatalog(String raw, long now) throws org.json.JSONException, IOException {
        var incoming = parseCatalog(raw);
        synchronized (CATALOG_LOCK) {
            var previous = routingCatalog();
            if (incoming.revision() < previous.revision() || (incoming.revision() == previous.revision()
                    && !incoming.equals(previous))) throw new org.json.JSONException("Stale or conflicting catalog");
            var change = prefs.edit().putLong("routing_catalog_checked", now);
            if (incoming.revision() > previous.revision()) {
                writeCatalog(raw);
                change.remove(LEGACY_ROUTING_CATALOG);
            }
            change.apply();
        }
    }

    void policy(RoutePolicy value) {
        try { prefs.edit().putString("routing", value.toJson().toString()).apply(); }
        catch (org.json.JSONException impossible) { throw new IllegalStateException(impossible); }
    }
}

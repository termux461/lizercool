package space.lizercool.vpn;

import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.os.Build;
import android.os.SystemClock;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.Proxy;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.Locale;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.function.Supplier;

import org.json.JSONObject;

final class LizercoolApi {
    static final String ORIGIN = "https://lizercoolvpn.space";
    private static final String TRUSTED_DOMAIN = "lizercoolvpn.space";
    private static final int MAX_BODY = 1024 * 1024;
    private final Supplier<String> hwid;
    private final ConnectivityManager networkManager;
    private final String userAgent;
    private final BooleanSupplier requirePhysicalNetwork;

    record Account(String status, String subscriptionUrl, boolean blocked, AccessLease lease, Instant expiresAt) {
        boolean active() { return lease != null && activeAt(SystemClock.elapsedRealtime()); }
        boolean activeAt(long now) {
            return !blocked && "active".equals(status) && !subscriptionUrl.isEmpty() && lease != null && lease.validAt(now);
        }
        boolean revoked() { return blocked || (!"unknown".equals(status) && !"active".equals(status)); }

        String description() {
            if (blocked) return "Доступ приостановлен";
            return switch (status) {
                case "active" -> active() ? "Подписка активна" : "Нужно обновить подтверждение подписки";
                case "lease_expired" -> "Срок подтверждения подписки истёк";
                case "pending" -> "Подписка ожидает оплаты";
                case "expired" -> "Подписка закончилась";
                case "limited" -> "Лимит трафика исчерпан";
                case "inactive" -> "Подписка отключена";
                default -> "Не удалось проверить подписку";
            };
        }
    }

    static class Failure extends IOException {
        final int code;
        Failure(int code, String message) { super(message); this.code = code; }
    }

    static final class SessionExpired extends Failure {
        SessionExpired() { super(401, "Сессия истекла. Войдите по ключу."); }
    }

    static final class SubscriptionDenied extends Failure {
        SubscriptionDenied(int code, String message) { super(code, message); }
    }

    LizercoolApi(Supplier<String> hwid, ConnectivityManager networkManager, String version,
                BooleanSupplier requirePhysicalNetwork) {
        this.hwid = hwid;
        this.networkManager = networkManager;
        this.requirePhysicalNetwork = requirePhysicalNetwork;
        userAgent = version.isEmpty() ? "Lizercool (Android)" : "Lizercool/" + version + " (Android)";
    }

    Network physicalNetwork() {
        if (networkManager == null) return null;
        Network physical = null;
        int best = -1;
        Network active = networkManager.getActiveNetwork();
        for (Network network : networkManager.getAllNetworks()) {
            NetworkCapabilities capabilities = networkManager.getNetworkCapabilities(network);
            if (capabilities == null || !capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                    || !capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                    || capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL)
                    || (Build.VERSION.SDK_INT >= 28
                        && !capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_SUSPENDED))) continue;
            int score = capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) ? 4 : 0;
            if (network.equals(active)) score += 2;
            if (capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
                    || capabilities.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) score++;
            if (score > best) {
                best = score;
                physical = network;
            }
        }
        return physical;
    }

    HttpURLConnection connection(URL url) throws IOException {
        if (!requirePhysicalNetwork.getAsBoolean()) return (HttpURLConnection) url.openConnection();
        // Selecting the physical network sets the protection mark for the VPN owner's sockets in Android netd.
        Network physical = physicalNetwork();
        if (physical != null) return (HttpURLConnection) physical.openConnection(url, Proxy.NO_PROXY);
        throw new Failure(0, "Нет доступной сети для связи с Lizercool.");
    }

    String login(String key) throws Exception {
        if (key.length() > 256 || !key.matches("rw_[A-Za-z0-9_-]+")) throw new Failure(400, "Введите ключ Lizercool из личного кабинета.");
        URL url = new URL(ORIGIN + "/api/login");
        HttpURLConnection c = request(url, "", new JSONObject().put("key", key));
        try {
            int status = c.getResponseCode();
            if (status == 401) throw new Failure(status, "Неверный ключ Lizercool.");
            checkStatus(status);
            for (var entry : c.getHeaderFields().entrySet()) {
                if (!"Set-Cookie".equalsIgnoreCase(entry.getKey())) continue;
                for (String value : entry.getValue()) {
                    String pair = value.split(";", 2)[0].trim();
                    if (validSessionCookie(pair)) return pair;
                }
            }
            throw new Failure(0, "Сайт не вернул сессию входа. Повторите попытку.");
        } finally { c.disconnect(); }
    }

    Account me(String cookie) throws Exception {
        long startedAt = SystemClock.elapsedRealtime();
        HttpURLConnection connection = request(new URL(ORIGIN + "/api/me"), cookie, null);
        try {
            connection.setUseCaches(false);
            connection.setRequestProperty("Cache-Control", "no-cache, no-store");
            checkStatus(connection.getResponseCode());
            String age = connection.getHeaderField("Age");
            if (age != null && !"0".equals(age.trim())) throw new IOException("Cached account response");
            long date = connection.getHeaderFieldDate("Date", -1);
            JSONObject profile = new JSONObject(read(connection, false));
            return parseAccount(profile, date < 0 ? null : Instant.ofEpochMilli(date), startedAt);
        } catch (Failure error) {
            if (error.code == 401) throw new SessionExpired();
            throw error;
        } finally {
            connection.disconnect();
        }
    }

    static boolean validSessionCookie(String cookie) {
        return cookie.matches("session=[A-Za-z0-9._~+/=-]{1,512}");
    }

    static Account parseAccount(JSONObject profile, Instant httpDate, long startedAt) {
        String status = clean(profile, "subscription_status");
        Instant expiresAt = subscriptionExpiry(profile);
        if (!clean(profile, "blocked_reason").isEmpty()) return new Account(status, "", true, null, expiresAt);
        if ("expired".equals(status) || "inactive".equals(status) || "limited".equals(status) || "pending".equals(status)) {
            return new Account(status, "", false, null, expiresAt);
        }
        if ("active".equals(status) && expiresAt != null) {
            try {
                Instant serverTime = profile.has("server_time")
                    ? OffsetDateTime.parse(clean(profile, "server_time")).toInstant() : httpDate;
                Instant leaseExpiry = profile.has("lease_expires_at")
                    ? OffsetDateTime.parse(clean(profile, "lease_expires_at")).toInstant() : null;
                if (serverTime == null) return new Account("unknown", "", false, null, null);
                if (!expiresAt.isAfter(serverTime)) return new Account("expired", "", false, null, expiresAt);
                if (leaseExpiry != null && !leaseExpiry.isAfter(serverTime)) {
                    return new Account("lease_expired", "", false, null, expiresAt);
                }
                URL link = trustedSubscription(clean(profile, "subscription_url"));
                return new Account(status, link.toExternalForm(), false,
                    AccessLease.fromServer(startedAt, serverTime, expiresAt, leaseExpiry), expiresAt);
            } catch (DateTimeParseException | IOException ignored) {
                // Incomplete data must not revoke a previously authenticated subscription.
            }
        }
        return new Account("unknown", "", false, null, null);
    }

    private static Instant subscriptionExpiry(JSONObject profile) {
        try { return OffsetDateTime.parse(clean(profile, "expires_at")).toInstant(); }
        catch (DateTimeParseException unavailable) { return null; }
    }

    void logout(String cookie) throws Exception {
        if (!cookie.isEmpty()) read(request(new URL(ORIGIN + "/api/logout"), cookie, new JSONObject()), false);
    }

    record SubscriptionResponse(String target, String etag, String body) {}

    String subscription(Account account) throws IOException {
        return subscription(account, "", "").body();
    }

    SubscriptionResponse subscription(Account account, String cachedTarget, String etag) throws IOException {
        if (!account.active()) throw new IOException(account.description());
        String device;
        try { device = hwid.get(); }
        catch (IllegalStateException failure) { throw new Failure(0, failure.getMessage()); }
        URL start = trustedSubscription(account.subscriptionUrl());
        URL target = start;
        for (int redirects = 0; redirects < 4; redirects++) {
            HttpURLConnection c = request(target, "", null);
            try {
                c.setUseCaches(false);
                c.setRequestProperty("Cache-Control", "no-cache");
                c.setRequestProperty("Accept", "application/json, text/plain;q=0.8, application/octet-stream;q=0.5");
                c.setRequestProperty("x-hwid", device);
                c.setRequestProperty("x-device-os", "Android");
                c.setRequestProperty("x-ver-os", Build.VERSION.RELEASE);
                c.setRequestProperty("x-device-model", Build.MODEL);
                String address = target.toExternalForm();
                boolean conditional = address.equals(cachedTarget) && !etag.isEmpty();
                if (conditional) c.setRequestProperty("If-None-Match", etag);
                int status = c.getResponseCode();
                checkSubscriptionAccess(status, c::getHeaderField);
                if (status == 301 || status == 302 || status == 303 || status == 307 || status == 308) {
                    String location = c.getHeaderField("Location");
                    if (location == null || location.isEmpty()) throw new IOException("Подписка недоступна.");
                    URL next = trustedSubscription(new URL(target, location).toExternalForm());
                    if (!start.getHost().equalsIgnoreCase(next.getHost())) {
                        throw new IOException("Сервис перенаправил запрос на другой адрес.");
                    }
                    target = next;
                    continue;
                }
                if (status == 304 && conditional) return new SubscriptionResponse(address, etag, null);
                String validator = c.getHeaderField("ETag");
                return new SubscriptionResponse(address, validator == null ? "" : validator, read(c, true));
            } finally { c.disconnect(); }
        }
        throw new IOException("Слишком много перенаправлений подписки.");
    }

    private HttpURLConnection request(URL url, String cookie, JSONObject payload) throws IOException {
        if (!"https".equals(url.getProtocol()) || url.getUserInfo() != null || url.getHost().isEmpty()) {
            throw new IOException("Не удалось проверить адрес сервиса.");
        }
        HttpURLConnection c = connection(url);
        configureRequest(c, userAgent);
        if (!cookie.isEmpty()) c.setRequestProperty("Cookie", cookie);
        if (payload == null) return c;
        try {
            byte[] body = payload.toString().getBytes(StandardCharsets.UTF_8);
            c.setRequestMethod("POST");
            c.setRequestProperty("Origin", ORIGIN);
            c.setRequestProperty("Content-Type", "application/json");
            c.setDoOutput(true);
            c.setFixedLengthStreamingMode(body.length);
            try (var output = c.getOutputStream()) { output.write(body); }
            return c;
        } catch (IOException failure) {
            c.disconnect();
            throw failure;
        }
    }

    private static void checkStatus(int status) throws Failure {
        if (status >= 200 && status < 300) return;
        throw new Failure(status, switch (status) {
            case 401 -> "Сессия истекла. Войдите по ключу.";
            case 429 -> "Слишком много попыток. Повторите позже.";
            case 503 -> "Сервис временно недоступен. Повторите позже.";
            default -> "Сервис не смог выполнить запрос.";
        });
    }

    private static void configureRequest(HttpURLConnection c, String userAgent) {
        c.setInstanceFollowRedirects(false);
        c.setConnectTimeout(12_000);
        c.setReadTimeout(15_000);
        c.setRequestProperty("User-Agent", userAgent);
    }

    String routingCatalog(String cookie) throws IOException {
        if (!validSessionCookie(cookie)) throw new SessionExpired();
        URL url = new URL(ORIGIN + "/api/routing/v1/catalog");
        HttpURLConnection c = connection(url);
        configureRequest(c, userAgent);
        c.setUseCaches(false);
        c.setRequestProperty("Cache-Control", "no-cache, no-store");
        c.setRequestProperty("Cookie", cookie);
        c.setRequestProperty("Accept", "application/json");
        return read(c, false, 65536, true);
    }

    private static String read(HttpURLConnection c, boolean subscription) throws IOException {
        return read(c, subscription, MAX_BODY, false);
    }

    private static String read(HttpURLConnection c, boolean subscription, int maxBody, boolean requireJson) throws IOException {
        try {
            int status = c.getResponseCode();
            checkStatus(status);
            String contentType = c.getContentType();
            if (requireJson && (status != 200 || contentType == null
                    || !"application/json".equalsIgnoreCase(contentType.split(";", 2)[0].trim()))) {
                throw new IOException("Каталог маршрутизации недоступен.");
            }
            if (subscription && contentType != null && contentType.toLowerCase(java.util.Locale.ROOT).contains("text/html")) {
                throw new Failure(status, "Remnawave вернул веб-страницу вместо списка серверов.");
            }
            try (InputStream in = c.getInputStream(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
                byte[] buffer = new byte[4096];
                long started = System.nanoTime();
                for (int bytes; (bytes = in.read(buffer)) != -1;) {
                    if (System.nanoTime() - started > 45_000_000_000L)
                        throw new java.net.SocketTimeoutException("Response exceeded time limit");
                    if (out.size() + bytes > maxBody) throw new IOException("Ответ сервиса слишком большой.");
                    out.write(buffer, 0, bytes);
                }
                return new String(out.toByteArray(), StandardCharsets.UTF_8);
            }
        } finally { c.disconnect(); }
    }

    static void checkSubscriptionAccess(int status, Function<String, String> header) throws SubscriptionDenied {
        if (flag(header.apply("x-hwid-max-devices-reached")) || flag(header.apply("x-hwid-limit"))) {
            throw new SubscriptionDenied(status, "Достигнут лимит устройств. Управляйте устройствами в личном кабинете.");
        }
        if (flag(header.apply("x-hwid-not-supported"))) {
            throw new SubscriptionDenied(status, "Remnawave не смог распознать устройство.");
        }
        if (status == 401 || status == 403 || status == 404 || status == 410) {
            throw new SubscriptionDenied(status, "Ссылка подписки недоступна. Проверьте её в личном кабинете.");
        }
    }

    private static boolean flag(String value) { return value != null && "true".equalsIgnoreCase(value.trim()); }

    private static String clean(JSONObject json, String key) {
        Object value = json.opt(key);
        return value instanceof String text ? text.trim() : "";
    }

    static URL trustedSubscription(String address) throws IOException {
        URL url = new URL(address);
        String host = url.getHost().toLowerCase(Locale.ROOT);
        if (!"https".equals(url.getProtocol()) || url.getUserInfo() != null || url.getRef() != null
                || effectivePort(url) != 443
                || !(TRUSTED_DOMAIN.equals(host) || host.endsWith("." + TRUSTED_DOMAIN))) {
            throw new IOException("Адрес подписки не принадлежит Lizercool.");
        }
        return url;
    }

    private static int effectivePort(URL address) {
        return address.getPort() == -1 ? address.getDefaultPort() : address.getPort();
    }
}

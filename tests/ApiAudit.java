package space.lizercool.vpn;

import java.util.Map;
import java.util.List;
import java.io.IOException;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.net.HttpURLConnection;
import java.net.SocketTimeoutException;
import java.net.URL;
import java.net.URLConnection;
import java.net.URLStreamHandler;
import java.net.UnknownHostException;
import java.security.GeneralSecurityException;
import java.time.OffsetDateTime;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import javax.net.ssl.SSLException;

import android.content.SharedPreferences;

import org.json.JSONObject;

public final class ApiAudit {
    public static void main(String[] args) throws Exception {
        for (String header : new String[]{"x-hwid-max-devices-reached", "x-hwid-limit", "x-hwid-not-supported"}) {
            expectDenied(200, Map.of(header, " TrUe "));
            expectDenied(302, Map.of(header, "true"));
        }
        for (int status : new int[]{401, 403, 404, 410}) expectDenied(status, Map.of());
        for (int status : new int[]{200, 302, 429, 503}) {
            LizercoolApi.checkSubscriptionAccess(status, Map.of("x-hwid-limit", "false")::get);
        }
        checkAccountResponses();
        checkSubscriptionOrigin();
        checkProtectionCommitFailure();
        checkSignInMessages();
        checkAccountRequestRouting();
        if (!LizercoolApi.validSessionCookie("session=fixture.v1"))
            throw new AssertionError("Session tokens may contain dots");
        if (LizercoolApi.validSessionCookie("session=fixture.v1; other=fixture"))
            throw new AssertionError("Unexpected cookie syntax");
        System.out.println("Remnawave access control audit passed for HWID, HTTP status, incomplete accounts and URL checks.");
    }

    private static void checkAccountRequestRouting() throws IOException {
        var defaultConnections = new AtomicInteger();
        var physicalRequired = new AtomicBoolean();
        URL fixture = new URL(null, "https://lizercoolvpn.space/fixture", new URLStreamHandler() {
            @Override protected URLConnection openConnection(URL url) {
                defaultConnections.incrementAndGet();
                return new HttpURLConnection(url) {
                    @Override public void connect() {}
                    @Override public void disconnect() {}
                    @Override public boolean usingProxy() { return false; }
                };
            }
        });
        var api = new LizercoolApi(() -> "fixture-device", null, "0.1.14", physicalRequired::get);
        api.connection(fixture).disconnect();
        if (defaultConnections.get() != 1) throw new AssertionError("Use Android default routing before starting VPN");
        physicalRequired.set(true);
        try {
            api.connection(fixture).disconnect();
            throw new AssertionError("Do not use the default network when a physical link is required");
        } catch (LizercoolApi.Failure expected) {
            if (defaultConnections.get() != 1) throw new AssertionError("Do not fall back to default routing in protected mode");
        }
    }

    private static void checkSignInMessages() {
        var login = SubscriptionCheck.SignInStage.LOGIN;
        var account = SubscriptionCheck.SignInStage.ACCOUNT;
        var save = SubscriptionCheck.SignInStage.SAVE_SESSION;
        if (!SubscriptionCheck.signInMessage(login, new UnknownHostException()).contains("адрес Lizercool")
                || !SubscriptionCheck.signInMessage(login, new SSLException("synthetic diagnostic")).contains("защищённое соединение")
                || !SubscriptionCheck.signInMessage(account, new SocketTimeoutException()).contains("вовремя")
                || !SubscriptionCheck.signInMessage(account, new IOException()).contains("данные подписки")
                || !SubscriptionCheck.signInMessage(save, new GeneralSecurityException()).contains("сохранить сессию")) {
            throw new AssertionError("Sign-in errors must identify the failed step");
        }
        String fixture = "synthetic detail must not be shown";
        if (SubscriptionCheck.signInMessage(login, new IOException(fixture)).contains(fixture)) {
            throw new AssertionError("Do not expose exception details during sign-in");
        }
        if (!SubscriptionCheck.signInMessage(login, new LizercoolApi.Failure(401, "Неверный ключ Lizercool."))
                .equals("Неверный ключ Lizercool.")) {
            throw new AssertionError("Keep explicit access errors");
        }
    }

    private static void checkProtectionCommitFailure() {
        final class Disk {
            boolean memory;
            boolean durable;
            boolean writable;
            int attempts;
        }
        var disk = new Disk();
        SharedPreferences.Editor editor = proxy(SharedPreferences.Editor.class, (self, method, args) -> switch (method.getName()) {
            case "putBoolean" -> { disk.memory = (boolean) args[1]; yield self; }
            case "commit" -> {
                disk.attempts++;
                if (disk.writable) disk.durable = disk.memory;
                yield disk.writable;
            }
            default -> throw new AssertionError(method);
        });
        SharedPreferences prefs = proxy(SharedPreferences.class, (self, method, args) -> switch (method.getName()) {
            case "getBoolean" -> disk.memory;
            case "edit" -> editor;
            default -> throw new AssertionError(method);
        });
        var store = new SessionStore(prefs);
        if (store.protectAfterRestart(true) || !disk.memory || disk.durable || store.protectAfterRestart()) {
            throw new AssertionError("A failed commit cannot confirm the restart marker");
        }
        if (store.protectAfterRestart(true) || disk.attempts != 2) {
            throw new AssertionError("Retry the commit even when SharedPreferences already changed in memory");
        }
        disk.writable = true;
        if (!store.protectAfterRestart(true) || !disk.durable || !store.protectAfterRestart()) {
            throw new AssertionError("Only confirm the marker after the disk write succeeds");
        }
        disk.writable = false;
        if (store.protectAfterRestart(false) || !store.protectAfterRestart()) {
            throw new AssertionError("Keep the last saved protection value after a failed disable");
        }
        disk.writable = true;
        if (!store.protectAfterRestart(false) || disk.durable || store.protectAfterRestart()) {
            throw new AssertionError("A later successful manual stop clears the marker");
        }
    }

    private static <T> T proxy(Class<T> type, InvocationHandler handler) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type}, handler));
    }

    private static void checkAccountResponses() throws Exception {
        var active = new JSONObject().put("subscription_status", "active")
            .put("expires_at", OffsetDateTime.now().plusDays(1).toString())
            .put("subscription_url", "https://sub.lizercoolvpn.space/sub/example");
        if (!LizercoolApi.parseAccount(active).active()) throw new AssertionError("Valid active account");

        for (String bad : new String[]{"{}", "{\"subscription_status\":\"active\"}",
                "{\"subscription_status\":\"active\",\"expires_at\":\"2099-01-01T01:00:00\",\"subscription_url\":\"https://sub.lizercoolvpn.space/sub/test\"}"}) {
            var account = LizercoolApi.parseAccount(new JSONObject(bad));
            if (!"unknown".equals(account.status()) || account.blocked())
                throw new AssertionError("Incomplete accounts cannot revoke access");
        }
        var blocked = LizercoolApi.parseAccount(new JSONObject().put("blocked_reason", "Fixture"));
        if (!blocked.blocked()) throw new AssertionError("Confirmed suspension must be retained");
        for (String status : new String[]{"expired", "inactive", "limited", "pending"}) {
            var account = LizercoolApi.parseAccount(new JSONObject().put("subscription_status", status));
            if (!status.equals(account.status()) || account.active()) throw new AssertionError("Confirmed status lost");
        }
        var verified = LizercoolApi.parseAccount(active);
        var present = new Xray.Server("Test", "raw", new JSONObject(), "current");
        if (!new SubscriptionCheck.Result(verified, null, false, "Offline").revokedReason("current").isEmpty()
                || !new SubscriptionCheck.Result(verified, List.of(present), false, "").revokedReason("current").isEmpty()
                || new SubscriptionCheck.Result(verified, List.of(present), false, "").revokedReason("removed").isEmpty()
                || new SubscriptionCheck.Result(blocked, List.of(), false, "").revokedReason("current").isEmpty()
                || new SubscriptionCheck.Result(null, null, true, "").revokedReason("current").isEmpty()) {
            throw new AssertionError("Only confirmed subscription and server revocations should stop the active session");
        }
    }

    private static void checkSubscriptionOrigin() throws Exception {
        LizercoolApi.trustedSubscription("https://lizercoolvpn.space/sub/test");
        LizercoolApi.trustedSubscription("https://sub.lizercoolvpn.space/sub/test");
        for (String bad : new String[]{"http://lizercoolvpn.space/sub/test", "https://lizercoolvpn.space.evil.test/sub/test",
                "https://badlizercoolvpn.space/sub/test", "https://sub.lizercoolvpn.space:8443/sub/test",
                "https://lizercoolvpn.space@evil.test/sub/test", "https://user@lizercoolvpn.space/sub/test"}) {
            try {
                LizercoolApi.trustedSubscription(bad);
                throw new AssertionError("Untrusted subscription origin accepted");
            } catch (IOException expected) { }
        }
    }

    private static void expectDenied(int status, Map<String, String> headers) throws Exception {
        try {
            LizercoolApi.checkSubscriptionAccess(status, headers::get);
            throw new AssertionError("Expected subscription denial");
        } catch (LizercoolApi.SubscriptionDenied expected) {
            if (expected.code != status) throw new AssertionError("Missing response status");
        }
    }
}

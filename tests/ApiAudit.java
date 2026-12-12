package space.lizercool.vpn;

import java.util.Map;
import java.util.List;
import java.io.File;
import java.io.IOException;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.net.HttpURLConnection;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.net.URL;
import java.net.URLConnection;
import java.net.URLStreamHandler;
import java.net.UnknownHostException;
import java.nio.file.Files;
import java.security.GeneralSecurityException;
import java.time.Instant;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import javax.net.ssl.SSLException;

import android.content.SharedPreferences;

import org.json.JSONObject;

public final class ApiAudit {
    public static void main(String[] args) throws Exception {
        File filesDir = Files.createDirectory(new File(args[0], "settings-files").toPath()).toFile();
        for (String header : new String[]{"x-hwid-max-devices-reached", "x-hwid-limit", "x-hwid-not-supported"}) {
            expectDenied(200, Map.of(header, " TrUe "));
            expectDenied(302, Map.of(header, "true"));
        }
        for (int status : new int[]{401, 403, 404, 410}) expectDenied(status, Map.of());
        for (int status : new int[]{200, 302, 429, 503}) {
            LizercoolApi.checkSubscriptionAccess(status, Map.of("x-hwid-limit", "false")::get);
        }
        checkAccountResponses();
        checkConcurrentAccessLimits();
        checkCatalogSchedule();
        checkSubscriptionOrigin();
        checkProtectionCommitFailure(filesDir);
        checkUnavailableKeystore(filesDir);
        checkLocalPreferences(filesDir);
        checkSignInMessages();
        checkAccountRequestRouting();
        checkProbeCancellation();
        checkProbeDeadline();
        if (!LizercoolApi.validSessionCookie("session=fixture.v1"))
            throw new AssertionError("Session tokens may contain dots");
        if (LizercoolApi.validSessionCookie("session=fixture.v1; other=fixture"))
            throw new AssertionError("Unexpected cookie syntax");
        System.out.println("Remnawave and session audit passed for leases, revocation, incomplete replies, Keystore and routing.");
    }

    private static void checkConcurrentAccessLimits() {
        var olderConfirmation = new AccessLease(100, 120_100);
        var newerLimit = new AccessLease(200, 30_200);
        var constraint = AccessLease.latestLimit(newerLimit, olderConfirmation);
        if (!newerLimit.equals(olderConfirmation.cappedBy(constraint, 250))
                || olderConfirmation.cappedBy(constraint, 30_200) != null) {
            throw new AssertionError("A late confirmation cannot extend or reopen a shorter confirmed deadline");
        }
        var renewed = new AccessLease(31_000, 151_000);
        if (!renewed.equals(renewed.cappedBy(AccessLease.latestLimit(constraint, renewed), 32_000))) {
            throw new AssertionError("A fresh confirmation after expiry can renew access");
        }
    }

    private static void checkUnavailableKeystore(File filesDir) {
        // The host JVM has no AndroidKeyStore provider. Treat that as a temporary read failure.
        SharedPreferences prefs = proxy(SharedPreferences.class, (self, method, args) -> {
            if (method.getName().equals("getString")) return "fixture:fixture";
            throw new AssertionError("Temporary Keystore failure must not write preferences");
        });
        SessionStore.Session session = new SessionStore(prefs, filesDir).session();
        if (!session.unavailable() || !session.cookie().isEmpty()) {
            throw new AssertionError("Temporary Keystore failure must retain the sealed session");
        }
    }

    private static void checkLocalPreferences(File filesDir) throws Exception {
        var values = new java.util.HashMap<String, Object>();
        SharedPreferences.Editor editor = proxy(SharedPreferences.Editor.class, (self, method, args) -> {
            return switch (method.getName()) {
                case "putStringSet", "putBoolean", "putString", "putLong" -> {
                    values.put((String) args[0], args[1]);
                    yield self;
                }
                case "remove" -> { values.remove(args[0]); yield self; }
                case "apply" -> null;
                default -> throw new AssertionError("Unexpected favorites write");
            };
        });
        SharedPreferences prefs = proxy(SharedPreferences.class, (self, method, args) -> {
            return switch (method.getName()) {
                case "getStringSet", "getBoolean", "getString", "getLong" -> values.getOrDefault(args[0], args[1]);
                case "contains" -> values.containsKey(args[0]);
                case "edit" -> editor;
                default -> throw new AssertionError("Unexpected favorites read");
            };
        });
        SessionStore store = new SessionStore(prefs, filesDir);
        if (store.favorites().autoOnly() || !store.favorites().fingerprints().isEmpty()) {
            throw new AssertionError("Existing installs should have no favorites filter by default");
        }
        var restorable = new ServerFavorites(java.util.Set.of("fixture-server"), true);
        store.favorites(restorable);
        if (!restorable.equals(new SessionStore(prefs, filesDir).favorites()) || values.size() != 2) {
            throw new AssertionError("Persist favorite fingerprints and the auto-selection setting only");
        }
        if (store.pingEndpoint() != PingEndpoint.CLOUDFLARE) {
            throw new AssertionError("Existing installs should continue to probe Cloudflare by default");
        }
        store.pingEndpoint(PingEndpoint.GOOGLE);
        if (new SessionStore(prefs, filesDir).pingEndpoint() != PingEndpoint.GOOGLE) {
            throw new AssertionError("Restore the chosen endpoint after recreation");
        }
        values.put("pingEndpoint", "unexpected");
        if (store.pingEndpoint() != PingEndpoint.CLOUDFLARE) {
            throw new AssertionError("An unknown preference must restore the built-in default");
        }
        if (!store.autoRefreshSubscription() || store.subscriptionDates().expiresAt() != null
                || store.subscriptionDates().refreshedAt() != 0) {
            throw new AssertionError("Start with automatic refresh enabled and empty subscription dates");
        }
        store.autoRefreshSubscription(false);
        Instant end = Instant.parse("2031-01-01T01:00:00Z");
        values.put("subscriptionExpiresAt", end.toString());
        values.put("subscriptionRefreshedAt", 1_000_000L);
        var restored = new SessionStore(prefs, filesDir);
        if (restored.autoRefreshSubscription() || !end.equals(restored.subscriptionDates().expiresAt())
                || restored.subscriptionDates().refreshedAt() != 1_000_000L) {
            throw new AssertionError("Restore subscription settings and both dates");
        }
        var groups = new JSONObject();
        for (var service : RoutePolicy.Service.values()) groups.put(service.name(), new org.json.JSONArray(service.domains));
        groups.getJSONArray("OZON").put("media.example.net");
        var remote = new JSONObject().put("schema", 1).put("revision", 2).put("services", groups);
        var additions = new JSONObject();
        for (var service : RoutePolicy.Service.values()) additions.put(service.name(), new org.json.JSONArray());
        additions.getJSONArray("OZON").put("ozon.market").put("grs.dbankcloud.com");
        remote.put("serviceDomains", additions).put("domains", new org.json.JSONArray().put("images.habrastorage.org").put("app.adjust.com"));
        long now = 100_000_000L;
        if (store.catalogDelay(now) != 0) throw new AssertionError("Initial catalog fetch is due immediately");
        values.put("routing_catalog", remote.toString());
        var unavailable = new SessionStore(prefs, new File(filesDir, "missing"));
        if (unavailable.policy().catalog.revision() != 2 || !values.containsKey("routing_catalog")) {
            throw new AssertionError("A failed migration must preserve the legacy catalog");
        }
        var file = new File(filesDir, "routing_catalog.json").toPath();
        if (store.policy().catalog.revision() != 2 || !Files.readString(file).equals(remote.toString())
                || values.containsKey("routing_catalog")) {
            throw new AssertionError("Migrate existing catalog to an independent file");
        }
        store.acceptCatalog(remote.toString(), now);
        var cached = new SessionStore(prefs, filesDir).policy();
        var revisedOnly = new JSONObject(remote.toString()).put("revision", 3);
        if (!cached.catalog.sameRoutes(RoutePolicy.Catalog.parse(revisedOnly))
                || cached.catalog.equals(RoutePolicy.Catalog.parse(revisedOnly)))
            throw new AssertionError("Revision-only update preserves effective routes");
        if (cached.catalog.revision() != 2 || !cached.xrayRules().toString().contains("domain:images.habrastorage.org")
                || cached.xrayRules().toString().contains("domain:media.example.net")
                || cached.xrayRules().toString().contains("domain:grs.dbankcloud.com")
                || cached.xrayRules().toString().contains("domain:app.adjust.com")
                || store.catalogDelay(now + 1) != 21_599_999L || store.catalogDelay(now + 21_600_000L) != 0
                || store.catalogDelay(now - 1) != 0) {
            throw new AssertionError("Restore the accepted catalog and expire the refresh interval");
        }
        var override = cached.withServiceRoute(RoutePolicy.Service.OZON, RoutePolicy.Action.VPN);
        var route = override.xrayRules().getJSONObject(1);
        if (!route.getString("outboundTag").equals("vpn") || !route.getJSONArray("domain").toString().contains("domain:ozon.market")) {
            throw new AssertionError("User override must include remote domains");
        }
        groups.getJSONArray("OZON").put("another.example.net");
        for (int revision : new int[]{2, 1, 3}) {
            if (revision == 3) groups.remove("GIS");
            remote.put("revision", revision);
            try {
                store.acceptCatalog(remote.toString(), now + 1);
                throw new AssertionError("Accepted conflicting, old or incomplete catalog");
            } catch (org.json.JSONException expected) { }
        }
        if (!cached.catalog.equals(store.policy().catalog)) throw new AssertionError("Damaged last good snapshot");
        if (store.acceptCatalogForSession("session=stale_fixture", remote.toString(), now + 10)
                || !cached.catalog.equals(store.policy().catalog))
            throw new AssertionError("Ignore stale session's routing catalog without a success notification");
    }

    private static void checkProbeCancellation() throws IOException {
        try (var listener = new ServerSocket(0, 1, java.net.InetAddress.getLoopbackAddress());
             var local = new Socket(listener.getInetAddress(), listener.getLocalPort());
             var peer = listener.accept()) {
            var cancellation = new ProxyGet.Cancellation();
            cancellation.add(local);
            cancellation.cancel();
            peer.setSoTimeout(1_000);
            if (!local.isClosed() || peer.getInputStream().read() != -1) {
                throw new AssertionError("Stopping VPN closes an existing probe socket");
            }
        }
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

    private static void checkProbeDeadline() throws IOException {
        // A silent local listener leaves the GET waiting for its CONNECT response.
        try (var listener = new ServerSocket(0, 1, java.net.InetAddress.getLoopbackAddress())) {
            var limit = new ProxyGet.Cancellation(() -> 35);
            long started = System.nanoTime();
            try {
                ProxyGet.measure(listener.getLocalPort(), "fixture", "", new URL("https://example.invalid"), limit);
                throw new AssertionError("A stalled proxy cannot return a measurement");
            } catch (SocketTimeoutException expected) {
                if (System.nanoTime() - started >= 4_000_000_000L) {
                    throw new AssertionError("The probe must obey the lease budget before its usual timeout");
                }
            }
        }
        try (var socket = new Socket()) {
            try {
                new ProxyGet.Cancellation(() -> 0).add(socket);
                throw new AssertionError("An expired lease cannot admit another socket");
            } catch (SocketTimeoutException expected) { }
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

    private static void checkProtectionCommitFailure(File filesDir) {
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
        var store = new SessionStore(prefs, filesDir);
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
        disk.writable = false;
        store.strictGuard(true);
        if (!store.strictGuard() || disk.durable) throw new AssertionError("Keep strict mode in memory on disk failure");
        disk.writable = true;
        store.strictGuard(true);
        if (!disk.durable || !new SessionStore(prefs, filesDir).strictGuard())
            throw new AssertionError("Retry persisting strict guard across service restoration");
        store.strictGuard(false);
        if (disk.durable) throw new AssertionError("Clear strict marker after verification");
    }

    private static <T> T proxy(Class<T> type, InvocationHandler handler) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type}, handler));
    }

    private static void checkAccountResponses() throws Exception {
        Instant serverTime = Instant.parse("2031-01-01T00:00:00Z");
        long startedAt = 5_000;
        var active = new JSONObject().put("subscription_status", "active")
            .put("expires_at", serverTime.plusSeconds(3600).toString())
            .put("subscription_url", "https://sub.lizercoolvpn.space/sub/example");
        var verified = LizercoolApi.parseAccount(active, serverTime, startedAt);
        long deadline = startedAt + 120_000;
        if (!verified.activeAt(startedAt) || verified.lease().deadline() != deadline || verified.activeAt(deadline)
                || verified.activeAt(startedAt - 1)) throw new AssertionError("Monotonic expiry, legacy cap and elapsed reset");
        if (!serverTime.plusSeconds(3_600).equals(verified.expiresAt())) {
            throw new AssertionError("Keep the end of the subscription separately from the short access lease");
        }
        var past = LizercoolApi.parseAccount(new JSONObject().put("subscription_status", "expired")
            .put("expires_at", "2031-01-01T02:00:00+02:00"), null, startedAt);
        if (!past.revoked() || !serverTime.equals(past.expiresAt())) {
            throw new AssertionError("Keep a confirmed expiry including explicit expired responses and offset times");
        }
        // The wall clock can move backwards after the response. Only elapsed time controls the lease.
        Instant rolledBackWallClock = serverTime.minusSeconds(86_400);
        if (!rolledBackWallClock.isBefore(serverTime) || verified.activeAt(deadline + 1)) {
            throw new AssertionError("A wall-clock rollback cannot revive the lease");
        }
        if (LizercoolApi.parseAccount(active, null, startedAt).lease() != null) {
            throw new AssertionError("No authorization without authenticated time");
        }
        var explicit = new JSONObject(active.toString()).put("server_time", serverTime.toString())
            .put("lease_expires_at", serverTime.plusSeconds(11).toString());
        var shorter = LizercoolApi.parseAccount(explicit, null, startedAt);
        if (shorter.lease().deadline() != startedAt + 10_000 || shorter.activeAt(startedAt + 10_000)) {
            throw new AssertionError("Explicit shorter lease and conservative timestamp precision");
        }
        var endsFirst = AccessLease.fromServer(startedAt, serverTime, serverTime.plusSeconds(6), serverTime.plusSeconds(11));
        if (endsFirst.deadline() != startedAt + 5_000) throw new AssertionError("Subscription end also caps the lease");
        explicit.put("lease_expires_at", serverTime.toString());
        if (!LizercoolApi.parseAccount(explicit, null, startedAt).revoked()) throw new AssertionError("Expired server lease");
        explicit.put("lease_expires_at", "incomplete");
        if (LizercoolApi.parseAccount(explicit, serverTime, startedAt).revoked()) {
            throw new AssertionError("Malformed lease is an incomplete response");
        }

        for (String bad : new String[]{"{}", "{\"subscription_status\":\"active\"}",
                "{\"subscription_status\":\"active\",\"expires_at\":\"2099-01-01T01:00:00\",\"subscription_url\":\"https://sub.lizercoolvpn.space/sub/test\"}"}) {
            var account = LizercoolApi.parseAccount(new JSONObject(bad), serverTime, startedAt);
            if (!"unknown".equals(account.status()) || account.revoked())
                throw new AssertionError("Incomplete accounts cannot revoke access");
        }
        var blocked = LizercoolApi.parseAccount(new JSONObject().put("blocked_reason", "Fixture"), null, startedAt);
        if (!blocked.blocked()) throw new AssertionError("Confirmed suspension must be retained");
        for (String status : new String[]{"expired", "inactive", "limited", "pending"}) {
            var account = LizercoolApi.parseAccount(new JSONObject().put("subscription_status", status), null, startedAt);
            if (!status.equals(account.status()) || account.active()) throw new AssertionError("Confirmed status lost");
        }
        var present = new Xray.Server("Test", "raw", new JSONObject(), "current", "");
        var incomplete = new SubscriptionCheck.Result(verified, null, false, "Offline");
        var unavailable = new SubscriptionCheck.Result(null, null, false, "Offline");
        var complete = new SubscriptionCheck.Result(verified, List.of(present), false, "");
        if (!complete.refreshedServers() || incomplete.refreshedServers() || unavailable.refreshedServers()
                || new SubscriptionCheck.Result(verified, List.of(), false, "Denied").refreshedServers()
                || new SubscriptionCheck.Result(blocked, List.of(), false, "").refreshedServers()) {
            throw new AssertionError("Only a successful server list download advances the last update");
        }
        var other = new Xray.Server("Backup", "raw", new JSONObject(), "other", "");
        var choices = new SubscriptionCheck.Result(verified, List.of(other, present), false, "");
        if (choices.serverForStartup("current", startedAt) != present
                || choices.serverForStartup("", startedAt) != other
                || choices.serverForStartup("missing", startedAt) != null
                || choices.serverForStartup("current", deadline) != null
                || incomplete.serverForStartup("current", startedAt) != null
                || new SubscriptionCheck.Result(blocked, List.of(present), false, "").serverForStartup("current", startedAt) != null) {
            throw new AssertionError("A tile start must use a freshly authorized server and respect the saved choice");
        }
        if (!incomplete.revokedReason("current").isEmpty() || !unavailable.revokedReason("current").isEmpty()
                || incomplete.confirmedLease("current", startedAt) != null || unavailable.confirmedLease("current", startedAt) != null
                || incomplete.hasConfirmedAccount(startedAt) || unavailable.hasConfirmedAccount(startedAt)
                || !complete.revokedReason("current").isEmpty() || complete.confirmedLease("current", startedAt) != verified.lease()
                || complete.confirmedLease("current", deadline) != null || complete.revokedReason("removed").isEmpty()
                || new SubscriptionCheck.Result(blocked, List.of(), false, "").revokedReason("current").isEmpty()
                || new SubscriptionCheck.Result(null, null, true, "").revokedReason("current").isEmpty()) {
            throw new AssertionError("Incomplete data must preserve, and never renew, the prior authorization");
        }
    }

    private static void checkCatalogSchedule() {
        long start = 9_000;
        long sixHours = 6 * 60 * 60_000L;
        var old = new Xray.Server("One", "raw", new JSONObject(), "one", "");
        var added = new Xray.Server("Two", "raw", new JSONObject(), "two", "");
        var initial = confirmedList(start, List.of(old));
        var catalog = SubscriptionCheck.Catalog.EMPTY.after(initial, "one", true, start);
        long due = start + sixHours;
        if (catalog.nextCheck() != due || catalog.due(due - 1) || !catalog.due(due)
                || catalog.shouldRefresh(false, false, due) || !catalog.shouldRefresh(false, true, due)
                || !catalog.shouldRefresh(true, false, start)) {
            throw new AssertionError("Six-hour elapsed clock boundary, opt-out and manual override");
        }
        long poll = start + 30_000;
        var both = confirmedList(poll, List.of(old, added));
        var securityPoll = catalog.after(both, "one", false, poll);
        if (securityPoll.account() != both.account() || securityPoll.servers() != catalog.servers()
                || securityPoll.nextCheck() != due) {
            throw new AssertionError("Tunnel checks renew the lease independently of the displayed catalog");
        }
        var changedRoute = new RoutePolicy.ProviderRouting(java.util.Collections.singletonList(
            new RoutePolicy.ProviderRule("direct", java.util.Collections.singletonList("domain:ru"),
                java.util.Collections.emptyList())), false, false);
        var updated = new Xray.Server("One", "raw", old.outbound(), "one", "", changedRoute);
        if (!confirmedList(poll, List.of(updated)).routingChanged("one", old.routing(), poll)
                || confirmedList(poll, List.of(updated)).routingChanged("one", changedRoute, poll)
                || confirmedList(poll, List.of(added)).routingChanged("one", changedRoute, poll))
            throw new AssertionError("Revalidate changed routing only for a confirmed matching node");
        var verifiedUpdate = catalog.after(confirmedList(poll, List.of(updated, added)), "one", false, poll);
        if (verifiedUpdate.servers().size() != 1 || !verifiedUpdate.servers().get(0).routing().equals(changedRoute)
                || verifiedUpdate.nextCheck() != due)
            throw new AssertionError("Security poll updates existing route policy without adding nodes or delaying scheduled refresh");
        var revokedNode = catalog.after(confirmedList(poll, List.of(added)), "one", false, poll);
        if (!revokedNode.servers().isEmpty() || revokedNode.nextCheck() != due) {
            throw new AssertionError("Remove revoked nodes even with auto-refresh disabled");
        }
        var capped = java.util.stream.IntStream.range(0, Xray.MAX_SERVERS)
            .mapToObj(i -> new Xray.Server("Node", "raw", new JSONObject(), Integer.toString(i), ""))
            .collect(java.util.stream.Collectors.toList());
        var cappedReply = confirmedList(poll, capped);
        if (catalog.after(cappedReply, "two", false, poll).servers().isEmpty()
                || !catalog.after(cappedReply, "one", false, poll).servers().isEmpty()) {
            throw new AssertionError("A capped list only proves absence of its retained fingerprint");
        }
        var manual = securityPoll.after(both, "one", true, poll);
        if (manual.servers().size() != 2 || manual.nextCheck() != poll + sixHours) {
            throw new AssertionError("Manual success publishes the new list and restarts the interval");
        }
        var offline = new SubscriptionCheck.Result(null, null, false, "Offline");
        if (catalog.after(offline, "one", true, poll).nextCheck() != due) {
            throw new AssertionError("An early failed manual check must not displace the scheduled refresh");
        }
        var retry = catalog;
        long now = due;
        for (long delay : new long[]{60_000, 120_000, 240_000, 480_000, 900_000, 900_000}) {
            retry = retry.after(offline, "one", true, now);
            if (retry.servers() != catalog.servers() || retry.account() != catalog.account() || retry.nextCheck() != now + delay) {
                throw new AssertionError("Retain confirmed state and retry an overdue request with bounded backoff");
            }
            now += delay;
        }
        var recovered = retry.after(confirmedList(now, List.of(added)), "two", true, now);
        if (recovered.retryDelay() != 0 || recovered.nextCheck() != now + sixHours || !recovered.servers().equals(List.of(added))) {
            throw new AssertionError("Successful retry resets the backoff");
        }
        var denied = new SubscriptionCheck.Result(both.account(), List.of(), false, "Denied");
        if (!catalog.after(denied, "one", false, poll).servers().isEmpty() || denied.refreshedServers()) {
            throw new AssertionError("An explicit denial clears cached nodes without marking a successful refresh");
        }
        if (!both.authorizesProbes(List.of(added), poll) || initial.authorizesProbes(List.of(added), start)
                || both.authorizesProbes(List.of(old), both.account().lease().deadline())
                || offline.authorizesProbes(List.of(old), poll) || denied.authorizesProbes(List.of(old), poll)
                || new SubscriptionCheck.Result(null, null, true, "").authorizesProbes(List.of(old), poll)) {
            throw new AssertionError("Probe only nodes from a complete, current authorization");
        }
    }

    private static SubscriptionCheck.Result confirmedList(long now, List<Xray.Server> servers) {
        var account = new LizercoolApi.Account("active", "https://example.invalid", false,
            new AccessLease(now, now + 120_000), null);
        return new SubscriptionCheck.Result(account, servers, false, "");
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

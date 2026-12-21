package space.lizercool.vpn;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import org.json.JSONArray;
import org.json.JSONObject;

public final class SubscriptionAudit {
    private static final String ADDRESS = "node.example.net";
    private static final String ID = "00000000-0000-4000-8000-000000000001";
    private static final String PBK = "QEFBQUFBQUFBQUFBQUFBQUFBQUFBQUFBQUFBQUFBQUE";

    private static void check(boolean result, String message) {
        if (!result) throw new AssertionError(message);
    }

    private static JSONObject server(String method, boolean legacy) throws Exception {
        JSONObject reality = new JSONObject().put("serverName", "test.example").put("shortId", "11223344")
            .put("fingerprint", "chrome").put(legacy ? "publicKey" : "password", PBK);
        var stream = new JSONObject().put("network", method).put("security", "reality").put("realitySettings", reality);
        if (method.equals("grpc")) stream.put("grpcSettings", new JSONObject().put("serviceName", "sample"));
        if (method.equals("xhttp")) {
            stream.put("xhttpSettings", new JSONObject().put("path", "/test").put("mode", "auto")
                .put("extra", new JSONObject().put("xPaddingBytes", "100-300")));
        }
        JSONObject user = new JSONObject().put("id", ID).put("encryption", "none");
        JSONObject remote = user.put("address", ADDRESS).put("port", 443);
        if (legacy) remote = new JSONObject().put("vnext", new JSONArray().put(new JSONObject()
            .put("address", ADDRESS).put("port", 443).put("users", new JSONArray()
                .put(new JSONObject().put("id", ID).put("encryption", "none")))));
        return new JSONObject().put("protocol", "vless").put("tag", "proxy")
            .put("settings", remote).put("streamSettings", stream);
    }

    public static void main(String[] args) throws Exception {
        try {
            Xray.parseServers("{\"outbounds\":[{\"protocol\":\"vless\"}]}", "active-fixture");
            throw new AssertionError("An incomplete list cannot confirm server membership");
        } catch (Xray.SubscriptionFormat failure) {
            check(!failure.emptyList, "An incomplete VLESS entry cannot confirm removal");
        }
        try {
            Xray.parseServers("[]", "active-fixture");
            throw new AssertionError("An empty list cannot confirm server membership");
        } catch (Xray.SubscriptionFormat failure) {
            check(failure.emptyList, "An explicitly empty list confirms removal");
        }

        expectRejected("{\"outbounds\":[{\"protocol\":\"vless\"}]}", false);

        checkVlessRoutes(args);
        var raw = server("tcp", true);
        var grpc = server("grpc", false);
        var xhttp = server("xhttp", false);
        var stream = xhttp.getJSONObject("streamSettings");
        stream.put("finalmask", new JSONObject().put("tcp", new JSONArray()));
        stream.put("sockopt", new JSONObject().put("tcpKeepAliveIdle", 120));
        xhttp.put("mux", new JSONObject().put("enabled", false));
        var invalid = server("tcp", false);
        invalid.getJSONObject("settings").remove("id");
        var chained = server("tcp", false);
        chained.getJSONObject("streamSettings").put("sockopt", new JSONObject().put("dialerProxy", "other"));
        var helper = new JSONObject().put("tag", "direct").put("protocol", "freedom");
        var docs = new JSONArray()
            .put(new JSONObject().put("remarks", "🇩🇪 Берлин").put("outbounds", new JSONArray().put(raw).put(helper))
                .put("inbounds", new JSONArray().put(new JSONObject().put("port", 1080)))
                .put("routing", new JSONObject().put("rules", new JSONArray())).put("env", new JSONObject().put("remote", true)))
            .put(new JSONObject().put("remarks", "Хельсинки").put("outbounds", new JSONArray().put(grpc)))
            .put(new JSONObject().put("remarks", "Амстердам").put("outbounds", new JSONArray().put(xhttp)))
            .put(new JSONObject().put("outbounds", new JSONArray().put(xhttp).put(invalid).put(chained)));
        var results = Xray.parseServers("\uFEFF \n" + docs);
        check(results.size() == 3, "Keep real outbounds, deduplicate, skip helper and dependent configs");
        check(results.get(0).name().equals("Берлин") && "DE".equals(results.get(0).countryCode()),
            "Read the country from subscription remarks without using flags as UI icons");
        check(results.get(1).country().isEmpty(), "Do not invent a country for unlabelled servers");
        var latencies = new java.util.HashMap<String, Integer>();
        check(Xray.fastestReachable(results, latencies, 0) == -1, "Auto selection keeps the current choice if no probe responded");
        latencies.put(results.get(0).fingerprint(), -1);
        latencies.put(results.get(1).fingerprint(), 30);
        latencies.put(results.get(2).fingerprint(), 15);
        check(Xray.fastestReachable(results, latencies, 1) == 2, "Auto selection uses the fastest real response");
        latencies.put(results.get(1).fingerprint(), 15);
        check(Xray.fastestReachable(results, latencies, 2) == 2, "Equal results retain the selected server");
        check(results.get(1).outbound().getJSONObject("settings").getString("address").equals(ADDRESS),
            "Preserve current VLESS settings");
        check(results.get(0).outbound().getJSONObject("settings").has("vnext"), "Preserve legacy VLESS settings");
        var imported = results.get(2).outbound();
        check(imported.has("mux"), "Preserve mux");
        var importedStream = imported.getJSONObject("streamSettings");
        check(importedStream.has("finalmask") && importedStream.has("sockopt"), "Preserve transport overrides");
        check(importedStream.getJSONObject("xhttpSettings").getJSONObject("extra").has("xPaddingBytes"),
            "Preserve XHTTP extra");
        var renamed = Xray.parseServers(new JSONObject().put("remarks", "Новый заголовок")
            .put("outbounds", new JSONArray().put(xhttp)).toString()).get(0);
        check(renamed.fingerprint().equals(results.get(2).fingerprint()), "Rename must not change connection identity");
        var refreshed = Xray.parseServers(docs.toString());
        check(Xray.serverIndex(refreshed, results.get(2).fingerprint()) == 2
            && Xray.serverIndex(Arrays.asList(renamed), results.get(2).fingerprint()) == 0
            && Xray.serverIndex(refreshed, "missing") == -1, "Rows identify servers across fresh JSON and renames");
        var favorites = new ServerFavorites(java.util.Set.of(), false).toggled(results.get(2)).toggled(results.get(0));
        var pinned = favorites.displayOrder(results);
        check(pinned.equals(Arrays.asList(results.get(0), results.get(2), results.get(1))),
            "Pin favorites in subscription order without moving the underlying selection");
        check(favorites.autoCandidates(results).equals(results), "Favorites do not limit auto-selection by default");
        var limitedAuto = new ServerFavorites(favorites.fingerprints(), true);
        check(limitedAuto.autoCandidates(results).equals(pinned.subList(0, 2)),
            "Only favorite servers may be probed when the filter is enabled");
        check(limitedAuto.autoCandidates(Arrays.asList(renamed)).equals(Arrays.asList(renamed)),
            "Renaming a server does not remove its favorite marker");
        check(limitedAuto.toggled(results.get(0)).toggled(results.get(2)).autoCandidates(results).isEmpty(),
            "Removing all favorites must not fall back to other servers");
        check(!renamed.fingerprint().equals(results.get(1).fingerprint()), "Different transports must remain distinct");
        var longList = new JSONArray();
        for (int i = 0; i < 128; i++) {
            var node = server("tcp", false);
            node.getJSONObject("settings").put("port", 10000 + i);
            longList.put(new JSONObject().put("outbounds", new JSONArray().put(node)));
        }
        longList.put(new JSONObject().put("outbounds", new JSONArray().put(xhttp)));
        var limited = Xray.parseServers(longList.toString(), renamed.fingerprint());
        check(limited.size() == 128 && limited.get(127).fingerprint().equals(renamed.fingerprint()),
            "A selected server remains valid when it is moved past the first 128 entries");
        checkDownloadSettings(xhttp);
        for (String bad : Arrays.asList("[[", "<!doctype html>", "{} trailing", "[".repeat(33) + "]".repeat(33),
                "{\"error\":\"upstream unavailable\"}", "[{}]", "{\"outbounds\":[{}]}", "[{\"outbounds\":[]},null]")) {
            expectRejected(bad, false);
        }
        expectRejected("[]", true);
        expectRejected("{\"outbounds\":[]}", true);
        RoutePolicy policy = checkRoutes();
        checkHysteria(raw, args);
        // Reproduce the user's template, with only a synthetic VLESS endpoint.
        var actualTemplate = new JSONObject().put("outbounds", new JSONArray().put(raw)
            .put(new JSONObject().put("tag", "direct").put("protocol", "freedom"))
            .put(new JSONObject().put("tag", "block").put("protocol", "blackhole")))
            .put("dns", new JSONObject().put("servers", new JSONArray().put("1.1.1.1").put("1.0.0.1")).put("queryStrategy", "UseIP"))
            .put("routing", new JSONObject().put("domainMatcher", "hybrid").put("domainStrategy", "IPIfNonMatch")
                .put("rules", new JSONArray()
                    .put(new JSONObject().put("type", "field").put("protocol", new JSONArray().put("bittorrent")).put("outboundTag", "direct"))
                    .put(new JSONObject().put("type", "field").put("domain", new JSONArray().put("domain:ru").put("domain:su").put("domain:xn--p1ai")).put("outboundTag", "direct"))));
        var actualRouting = Xray.parseServers(actualTemplate.toString()).get(0).routing();
        check(!actualRouting.partial() && !actualRouting.restrictiveUnsupported() && actualRouting.torrentBypassIgnored()
            && actualRouting.rules().size() == 1, "Exact provider template: preserve RU rule, explicitly omit unrestricted torrent bypass");
        check(!policy.withProvider(actualRouting).effectiveRules(true).toString().contains("bittorrent")
            && !policy.withProvider(actualRouting).effectiveRules(false).toString().contains("bittorrent"),
            "P2P is not given a blanket direct exception");
        check(policy.withProvider(actualRouting).effectiveRules(true).getJSONObject(0).getJSONArray("domain").length() == 3,
            "All three Russian suffixes are retained");
        var ruBase = RoutePolicy.defaults();
        for (String zone : new String[]{"domain:ru", "domain:su", "domain:xn--p1ai"}) {
            check(ruBase.catalog.russianDomains().contains(zone),
                "Bundled baseline covers " + zone + " even without provider or site catalog");
        }
        var providerDoc = new JSONObject().put("outbounds", new JSONArray()
            .put(raw).put(new JSONObject().put("tag", "ru-direct").put("protocol", "freedom"))
            .put(new JSONObject().put("tag", "deny").put("protocol", "blackhole")))
            .put("routing", new JSONObject().put("rules", new JSONArray()
                .put(new JSONObject().put("type", "field").put("domain", new JSONArray().put("full:blocked.ru")).put("outboundTag", "deny"))
                .put(new JSONObject().put("type", "field").put("domain", new JSONArray().put("domain:yandex.ru").put("full:ya.ru").put("geosite:unknown-fixture")).put("outboundTag", "ru-direct"))
                .put(new JSONObject().put("type", "field").put("ip", new JSONArray().put("93.158.134.0/24")).put("outboundTag", "ru-direct"))
                .put(new JSONObject().put("type", "field").put("domain", new JSONArray().put("domain:example.org")).put("port", "443").put("outboundTag", "ru-direct"))
                .put(new JSONObject().put("type", "field").put("ip", new JSONArray().put("0.0.0.0/0").put("::/0")).put("outboundTag", "proxy"))));
        var providerServer = Xray.parseServers(providerDoc.toString()).get(0);
        var conflict = new JSONObject(providerDoc.toString());
        conflict.getJSONObject("routing").put("rules", new JSONArray());
        expectRejected(new JSONArray().put(providerDoc).put(conflict).toString(), false);
        for (Object port : new Object[]{443.5, "443", 4_294_967_739L, 0, 65536}) {
            for (boolean legacy : new boolean[]{false, true}) {
                var malformed = server("tcp", legacy);
                var endpoint = malformed.getJSONObject("settings");
                if (legacy) endpoint = endpoint.getJSONArray("vnext").getJSONObject(0);
                endpoint.put("port", port);
                expectRejected(new JSONObject().put("outbounds", new JSONArray().put(malformed)).toString(), false);
            }
        }
        check(providerServer.routing().partial() && providerServer.routing().rules().size() == 3,
            "Only safe destination rules imported, conditional rule is not broadened");
        var providerPolicy = policy.withProvider(providerServer.routing());
        var importedProviderRules = providerPolicy.effectiveRules(true);
        check(importedProviderRules.getJSONObject(0).getString("outboundTag").equals("blocked")
            && importedProviderRules.getJSONObject(1).getJSONArray("domain").getString(1).equals("full:ya.ru")
            && importedProviderRules.getJSONObject(2).getJSONArray("ip").getString(0).equals("93.158.134.0/24")
            && !importedProviderRules.toString().contains("domain:example.org")
            && !importedProviderRules.toString().contains("geosite:unknown-fixture")
            && !importedProviderRules.toString().contains("0.0.0.0/0"), "Provider tags and priority survive Kill Switch; unsupported direct alternative cannot erase known names");
        check(providerPolicy.withCatalog(RoutePolicy.Catalog.bundled()).provider.equals(providerServer.routing()),
            "API refresh must not erase subscription routing");
        var unknownRestriction = new RoutePolicy.ProviderRouting(providerServer.routing().rules(), true, true);
        var strictGuard = policy.withProvider(unknownRestriction).effectiveRules(true);
        check(strictGuard.length() == 1 && strictGuard.getJSONObject(0).getString("outboundTag").equals("blocked")
            && policy.withProvider(unknownRestriction).effectiveRules(false).toString().equals(strictGuard.toString()),
            "Unrecognized restrictive provider conditions fail closed in both profiles");
        check(policy.withProvider(RoutePolicy.ProviderRouting.STRICT).effectiveRules(true).toString().equals(strictGuard.toString()),
            "A pending strict guard must retain no direct exceptions");
        var profiles = new JSONObject();
        for (var service : RoutePolicy.Service.values()) profiles.put(service.name(), new JSONArray(service.domains));
        var catalog = new JSONObject().put("schema", 1).put("revision", 1).put("services", profiles);
        catalog.put("directCidrs", new JSONArray().put("93.158.134.0/24"));
        catalog.put("directDomains", new JSONArray().put("example.org"));
        catalog.put("proxyDomains", new JSONArray().put("foreign.example.net"));
        catalog.put("blockDomains", new JSONArray().put("blocked.example.net"));
        var catalogPolicy = policy.withCatalog(RoutePolicy.Catalog.parse(catalog));
        var online = catalogPolicy.effectiveRules(false);
        var offline = catalogPolicy.effectiveRules(true);
        check(online.getJSONObject(0).getString("outboundTag").equals("blocked")
            && online.getJSONObject(1).getString("outboundTag").equals("vpn")
            && offline.getJSONObject(1).getString("outboundTag").equals("blocked")
            && offline.toString().contains("93.158.134.0/24") && offline.toString().contains("domain:example.org"),
            "Provider exceptions precede direct routes, and approved routes survive guard");
        for (String invalidDirectHost : Arrays.asList("dns.google", "example.net", "*.example.org")) {
            catalog.put("directDomains", new JSONArray().put(invalidDirectHost));
            try {
                RoutePolicy.Catalog.parse(catalog);
                throw new AssertionError("Invalid direct domain accepted: " + invalidDirectHost);
            } catch (org.json.JSONException expected) { /* rejected */ }
        }
        catalog.put("directDomains", new JSONArray().put("example.org"));
        for (String denied : Arrays.asList("0.0.0.0/0", "::/0", "10.0.0.0/16", "127.0.0.0/16",
                "100.64.0.0/16", "224.0.0.0/16", "8.8.8.8/32", "8.8.0.0/16", "77.88.8.0/24",
                "93.158.134.1/24", "2001:db8::/32", "fc00::/32", "2606:4700:4700::/48", "64:ff9b::/96")) {
            catalog.put("directCidrs", new JSONArray().put(denied));
            try {
                RoutePolicy.Catalog.parse(catalog);
                throw new AssertionError("Unsafe direct CIDR: " + denied);
            } catch (org.json.JSONException expected) { /* rejected */ }
        }
        InetAddress ipv4 = InetAddress.getByName("192.0.2.10");
        InetAddress ipv6 = InetAddress.getByName("2001:db8::10");
        Xray.PeerLookup dualStack = host -> new InetAddress[]{ipv6, ipv4};
        checkNullXhttpExtra(xhttp, policy, dualStack, args.length == 1 ? Path.of(args[0]) : null);
        var resolvedProbe = Xray.resolveServer(results.get(0).outbound(), dualStack);
        if (args.length == 1) {
            var directory = Path.of(args[0]);
            var resolvedProvider = Xray.resolveServer(providerServer.outbound(), dualStack);
            Files.writeString(directory.resolve("provider-online.json"), Xray.config(resolvedProvider, providerPolicy, 17, 18081, "fixture").toString());
            Files.writeString(directory.resolve("provider-guard.json"), Xray.guardConfig(providerPolicy, 17, null, 0, "").toString());
            Files.writeString(directory.resolve("provider-preflight.json"), Xray.guardConfig(providerPolicy, 17, resolvedProvider, 18081, "fixture").toString());
            Files.writeString(directory.resolve("provider-strict.json"), Xray.guardConfig(policy.withProvider(unknownRestriction), 17, null, 0, "").toString());
            Files.writeString(directory.resolve("provider-strict-online.json"), Xray.config(resolvedProvider, policy.withProvider(unknownRestriction), 17, 18081, "fixture").toString());
            var userDirect = policy.withSettings(java.util.Collections.singletonList(new RoutePolicy.Rule(
                RoutePolicy.Kind.DOMAIN, "generic-extra.example.net", RoutePolicy.Action.DIRECT, true)), policy.fallback, policy.killSwitch, policy.dns);
            var extraConfig = Xray.config(resolvedProvider, userDirect, 17, 18081, "fixture");
            check(extraConfig.getJSONObject("dns").getJSONArray("servers").toString().contains("full:generic-extra.example.net")
                && extraConfig.getJSONArray("outbounds").getJSONObject(2).getJSONObject("settings").getJSONArray("rules").toString().contains("full:generic-extra.example.net"),
                "Online custom direct domain gets matching split DNS and DNS outbound classification");
            check(!Xray.guardConfig(userDirect, 17, null, 0, "").getJSONObject("dns").toString().contains("generic-extra.example.net"),
                "Guard DNS must not inherit arbitrary custom DIRECT exceptions");
        }
        var preflight = Xray.preflightConfig(resolvedProbe, 18081, "fixture");
        check(preflight.optJSONObject("env") == null && preflight.getJSONArray("inbounds").length() == 1
            && preflight.getJSONArray("inbounds").getJSONObject(0).getString("listen").equals("127.0.0.1"),
            "Blocked TUN remains unread until the VPN health probe succeeds");
        check(preflight.getJSONArray("outbounds").length() == 2
            && preflight.getJSONArray("outbounds").getJSONObject(0).getString("protocol").equals("blackhole")
            && preflight.getJSONObject("routing").getJSONArray("rules").length() == 1, "Preflight cannot use any direct route");
        var preflightRoute = preflight.getJSONObject("routing").getJSONArray("rules").getJSONObject(0);
        check(preflightRoute.getString("outboundTag").equals("vpn")
            && preflightRoute.getJSONArray("domain").getString(1).equals("full:www.google.com"),
            "Preflight routes the backup probe through the VPN");
        if (args.length == 1) Files.writeString(Path.of(args[0], "preflight.json"), preflight.toString());
        for (int i = 0; i < results.size(); i++) {
            var resolved = Xray.resolveServer(results.get(i).outbound(), dualStack);
            var config = Xray.config(resolved, policy, 17, 18081, "tunnel-test-credential");
            check(config.getJSONObject("dns").getJSONObject("hosts").getJSONArray("full:" + ADDRESS).length() == 2,
                "Keep both address families in the Xray bootstrap mapping");
            checkIpv4Preference(config.getJSONArray("outbounds").getJSONObject(0).getJSONObject("streamSettings"));
            var inbounds = config.getJSONArray("inbounds");
            check(inbounds.length() == 2, "Only local TUN and local health proxy");
            check(inbounds.getJSONObject(0).getJSONObject("settings").getString("name").equals("lizercool0"),
                "Android never asks Xray to enumerate interfaces to name the existing TUN");
            check(inbounds.getJSONObject(1).getString("listen").equals("127.0.0.1"), "Health proxy listens on loopback");
            check(config.getJSONObject("env").length() == 1, "Never import remote env");
            check(!config.getJSONArray("inbounds").getJSONObject(0).getJSONObject("sniffing").getBoolean("routeOnly"),
                "Online profile re-resolves sniffed names like the provider template");
            var localRules = config.getJSONObject("routing").getJSONArray("rules");
            check(localRules.getJSONObject(3).getString("outboundTag").equals("vpn") &&
                localRules.getJSONObject(3).getJSONArray("domain").getString(0).equals("full:cp.cloudflare.com") &&
                localRules.getJSONObject(3).getJSONArray("domain").getString(1).equals("full:www.google.com") &&
                localRules.getJSONObject(4).getString("outboundTag").equals("blocked"),
                "Health proxy tests only the VPN outbound and has no direct fallback");
            check(localRules.getJSONObject(5).getString("outboundTag").equals("direct")
                && localRules.getJSONObject(5).getJSONArray("domain").toString().contains("domain:ru")
                && localRules.getJSONObject(7).getJSONArray("domain").getString(0).equals("full:example.com"),
                "Mandatory Russian rules precede local overrides");
            check(config.getJSONArray("outbounds").getJSONObject(1).getJSONObject("streamSettings")
                .getJSONObject("sockopt").getString("domainStrategy").equals("ForceIP"),
                "Named direct traffic uses internal split DNS in online profile too");
            var dnsOut = config.getJSONArray("outbounds").getJSONObject(2);
            check(dnsOut.getJSONObject("settings").getJSONArray("rules").getJSONObject(0).getString("qType").equals("1,28")
                && dnsOut.getJSONObject("settings").getJSONArray("rules").getJSONObject(1).getInt("rCode") == 0
                && dnsOut.getJSONObject("streamSettings").getJSONObject("sockopt").getString("dialerProxy").equals("vpn"),
                "Address DNS uses DoH and other query types can only dial the public resolver via VLESS");
            check(config.getJSONObject("dns").getJSONArray("servers").getString(0).equals("https://dns.google/dns-query")
                && dnsOut.getJSONObject("settings").getString("rewriteAddress").equals("8.8.8.8")
                && config.getJSONObject("dns").getJSONObject("hosts").getString("full:dns.google").equals("8.8.8.8")
                && !resolved.hosts().has("full:dns.google"),
                "The selected DNS profile applies to both DoH and TCP DNS");
            check("53".equals(localRules.getJSONObject(1).getString("port"))
                && "dns-out".equals(localRules.getJSONObject(1).getString("outboundTag"))
                && "vpn".equals(localRules.getJSONObject(2).getString("outboundTag"))
                && "direct".equals(localRules.getJSONObject(0).getString("outboundTag")), "DNS is handled before direct rules");
            var split = config.getJSONObject("dns");
            check(split.getBoolean("disableFallbackIfMatch")
                && split.getJSONArray("servers").getJSONObject(1).getBoolean("skipFallback")
                && split.getJSONArray("servers").getJSONObject(1).getBoolean("finalQuery"), "DNS cannot fall back across classes");
            var guard = Xray.guardConfig(policy, 17, null, 0, "");
            var guardOut = guard.getJSONArray("outbounds");
            var guardRules = guard.getJSONObject("routing").getJSONArray("rules");
            check(guardOut.length() == 3 && guardOut.getJSONObject(0).getString("tag").equals("blocked")
                && guardRules.getJSONObject(1).getString("outboundTag").equals("blocked")
                && guardRules.getJSONObject(guardRules.length()-1).getString("outboundTag").equals("blocked")
                && !guardRules.toString().contains("full:example.com"), "Guard is default-deny, ignoring arbitrary user DIRECT rules");
            var dnsGuardRules = guardOut.getJSONObject(2).getJSONObject("settings").getJSONArray("rules");
            check(dnsGuardRules.getJSONObject(0).getJSONArray("domain").toString().contains("domain:ru")
                && dnsGuardRules.getJSONObject(1).getInt("rCode") == 0
                && dnsGuardRules.getJSONObject(2).getInt("rCode") == 5, "Guard DNS refuses non-RU and returns NODATA for RU non-address queries");
            check(guardRules.getJSONObject(3).getString("port").equals("853")
                && guardRules.getJSONObject(3).getString("outboundTag").equals("blocked"), "Guard blocks app DoT/DoQ");
            var checking = Xray.guardConfig(policy, 17, resolved, 18081, "fixture");
            check(checking.getJSONArray("outbounds").length() == 4
                && checking.getJSONObject("routing").getJSONArray("rules").getJSONObject(3).getString("outboundTag").equals("vpn"),
                "Guarded preflight permits only the health proxy to use VPN");
            if (args.length == 1) {
                Files.writeString(Path.of(args[0], "config-" + i + ".json"), config.toString());
                if (i == 0) {
                    var yandex = Xray.config(resolved, RoutePolicy.defaults().withServiceRoute(RoutePolicy.Service.YANDEX, RoutePolicy.Action.VPN),
                        17, 18081, "tunnel-test-credential");
                    Files.writeString(Path.of(args[0], "config-yandex.json"), yandex.toString());
                }
            }
        }
        check(PingEndpoint.CLOUDFLARE.url().equals("https://cp.cloudflare.com/generate_204")
            && PingEndpoint.GOOGLE.url().equals("https://www.google.com/generate_204")
            && PingEndpoint.fromId("https://example.org/generate_204") == null,
            "Only the two built-in HTTPS endpoints may be selected");
        for (PingEndpoint endpoint : PingEndpoint.values()) {
            var probe = Xray.proxyProbeConfig(results.stream().map(Xray.Server::outbound).toList(),
                18080, "test-credential", endpoint, dualStack);
            var proxy = probe.getJSONArray("inbounds").getJSONObject(0);
            check(proxy.getString("listen").equals("127.0.0.1"), "Probe binds only to loopback");
            var accounts = proxy.getJSONObject("settings").getJSONArray("accounts");
            var probeOutbounds = probe.getJSONArray("outbounds");
            var probeRules = probe.getJSONObject("routing").getJSONArray("rules");
            check(accounts.length() == results.size() && probeRules.length() == results.size(), "One probe per server");
            check(probeOutbounds.getJSONObject(0).getString("protocol").equals("blackhole"), "Block unmatched routes");
            for (int i = 0; i < results.size(); i++) {
                check(accounts.getJSONObject(i).getString("pass").equals("test-credential"), "Probe proxy requires authentication");
                var rule = probeRules.getJSONObject(i);
                check(rule.getJSONArray("user").getString(0).equals(accounts.getJSONObject(i).getString("user")),
                    "One authenticated request route per server");
                check(rule.getString("outboundTag").equals(probeOutbounds.getJSONObject(i + 1).getString("tag"))
                    && rule.getJSONArray("domain").getString(0).equals("full:" + endpoint.host) && rule.getInt("port") == 443,
                    "Probe uses the selected VLESS outbound and the configured 204 target");
                checkIpv4Preference(probeOutbounds.getJSONObject(i + 1).getJSONObject("streamSettings"));
                check(results.get(i).outbound().getString("tag").equals("vpn"), "Probing keeps the tunnel config unchanged");
            }
            if (args.length == 1 && endpoint == PingEndpoint.CLOUDFLARE) {
                Files.writeString(Path.of(args[0], "probe.json"), probe.toString());
            }
        }
        check(!results.get(0).outbound().getJSONObject("streamSettings").has("sockopt"), "DNS preference never modifies the subscription");
        var ipv6Only = Xray.resolveServer(results.get(0).outbound(), host -> new InetAddress[]{ipv6});
        check(ipv6Only.hosts().getJSONArray("full:" + ADDRESS).getString(0).equals(ipv6.getHostAddress()), "Keep IPv6-only nodes reachable");
        var unresolved = Xray.resolveServer(results.get(0).outbound(), host -> { throw new UnknownHostException(); });
        check(unresolved.hosts().length() == 0 && !unresolved.outbound().getJSONObject("streamSettings").has("sockopt"),
            "A bootstrap failure can fall back to the protected system dialer without a DNS loop");
        var fixed = new JSONObject(results.get(2).outbound().toString());
        fixed.getJSONObject("streamSettings").getJSONObject("sockopt").put("domainStrategy", "UseIPv6");
        check(Xray.resolveServer(fixed, dualStack).outbound().getJSONObject("streamSettings").getJSONObject("sockopt")
            .getString("domainStrategy").equals("UseIPv6"), "Preserve a transport's explicit IP strategy");
        System.out.println("Xray JSON audit passed for Remnawave templates and local routing.");
    }

    private static JSONObject vlessUser(JSONObject outbound) throws Exception {
        var settings = outbound.getJSONObject("settings");
        return settings.has("vnext") ? settings.getJSONArray("vnext").getJSONObject(0)
            .getJSONArray("users").getJSONObject(0) : settings;
    }

    private static void checkVlessRoutes(String[] args) throws Exception {
        for (boolean legacy : new boolean[]{false, true}) {
            var first = server("xhttp", legacy);
            var second = server("xhttp", legacy);
            var embedded = server("xhttp", legacy);
            vlessUser(first).put("routeId", "42001");
            vlessUser(second).put("routeId", 42002);
            vlessUser(embedded).put("id", ID.replace("4000", "a411"));
            var doc = new JSONObject().put("outbounds", new JSONArray().put(first).put(second).put(embedded));
            var routes = Xray.parseServers(doc.toString());
            check(routes.size() == 2, "Deduplicate by effective route, even on a shared endpoint");
            check(routes.get(0).routeId() == 42001 && routes.get(1).routeId() == 42002,
                "Display the unsigned route encoded in each UUID");
            var ping = Xray.proxyProbeConfig(List.of(routes.get(0).outbound(), routes.get(1).outbound()),
                18081, "test", PingEndpoint.CLOUDFLARE, host -> new InetAddress[]{InetAddress.getLoopbackAddress()});
            if (legacy && args.length == 1) Files.writeString(Path.of(args[0], "routes.json"), ping.toString());
            for (int i = 0; i < 2; i++) {
                var user = vlessUser(ping.getJSONArray("outbounds").getJSONObject(i + 1));
                check(!user.has("routeId") && user.getString("id").equals(ID.replace("4000", i == 0 ? "a411" : "a412")),
                    "Probe must use the exact routed UUID");
            }
            var single = new JSONObject().put("outbounds", new JSONArray().put(first));
            for (int route : new int[]{0, 65535}) {
                vlessUser(first).put("routeId", route);
                var parsed = Xray.parseServers(single.toString()).get(0);
                check(parsed.routeId() == route && vlessUser(parsed.outbound()).getString("id").equals(ID.replace("4000", route == 0 ? "0000" : "ffff")),
                    "Support both unsigned route boundaries");
            }
            for (Object bad : new Object[]{-1, 65536, "1.2", 1.5, true, "abcd", JSONObject.NULL}) {
                vlessUser(first).put("routeId", bad);
                expectRejected(single.toString(), false);
            }
            vlessUser(first).put("id", "custom-id").put("routeId", 12);
            expectRejected(single.toString(), false);
            vlessUser(first).remove("routeId");
            var custom = Xray.parseServers(single.toString()).get(0);
            check(custom.routeId() == -1 && vlessUser(custom.outbound()).getString("id").equals("custom-id"),
                "Keep custom Xray IDs without an override");
        }
    }

    private static void checkHysteria(JSONObject vless, String[] args) throws Exception {
        var stream = new JSONObject().put("network", "hysteria").put("security", "tls")
            .put("tlsSettings", new JSONObject().put("serverName", "hy.example.net"))
            .put("hysteriaSettings", new JSONObject().put("version", 2).put("auth", "fixture:password"))
            .put("finalmask", new JSONObject().put("udp", new JSONArray().put(new JSONObject()
                .put("type", "salamander").put("settings", new JSONObject().put("password", "fixture-mask")))));
        var outbound = new JSONObject().put("protocol", "hysteria").put("tag", "hy-node")
            .put("settings", new JSONObject().put("version", 2).put("address", ADDRESS).put("port", 8443))
            .put("streamSettings", stream);
        var document = new JSONObject().put("remarks", "🇫🇮 Finland").put("outbounds", new JSONArray().put(outbound))
            .put("routing", new JSONObject().put("rules", new JSONArray().put(new JSONObject()
                .put("type", "field").put("domain", new JSONArray().put("domain:example.net")).put("outboundTag", "hy-node"))));
        var mixed = new JSONArray().put(new JSONObject().put("outbounds", new JSONArray().put(vless))).put(document);
        var servers = Xray.parseServers(mixed.toString());
        check(servers.size() == 2, "Keep VLESS and Hysteria 2 in the same subscription");
        var server = servers.get(1);
        check(server.transport().equals("hysteria") && server.countryCode().equals("FI")
                && server.outbound().getString("tag").equals("vpn")
                && server.outbound().getJSONObject("streamSettings").similar(stream),
            "Keep Hysteria 2 metadata, TLS, authentication and UDP transport settings");
        check(!server.routing().restrictiveUnsupported() && server.routing().rules().get(0).tag().equals("vpn"),
            "Map subscribed Hysteria 2 routes to the VPN outbound");

        var ipv6 = InetAddress.getByName("2001:db8::6");
        Xray.PeerLookup lookup = host -> new InetAddress[]{ipv6, InetAddress.getByName("192.0.2.10")};
        var resolved = Xray.resolveServer(server.outbound(), lookup);
        var resolvedStream = resolved.outbound().getJSONObject("streamSettings");
        var socket = resolvedStream.getJSONObject("sockopt");
        check(resolved.hosts().getJSONArray("full:" + ADDRESS).length() == 2
                && socket.getString("domainStrategy").equals("UseIPv4v6") && !socket.has("happyEyeballs")
                && resolvedStream.getJSONObject("tlsSettings").getString("serverName").equals("hy.example.net"),
            "Prefer IPv4 for QUIC resolution, keeping IPv6 fallback and TLS server name");
        var policy = RoutePolicy.defaults().withProvider(server.routing());
        var online = Xray.config(resolved, policy, 17, 18081, "fixture");
        var guard = Xray.guardConfig(policy, 17, resolved, 18081, "fixture");
        var preflight = Xray.preflightConfig(resolved, 18081, "fixture");
        var ping = Xray.proxyProbeConfig(servers.stream().map(Xray.Server::outbound).toList(),
            18081, "fixture", PingEndpoint.CLOUDFLARE, lookup);
        check(ping.getJSONArray("outbounds").getJSONObject(2).getString("protocol").equals("hysteria")
                && ping.getJSONObject("routing").getJSONArray("rules").getJSONObject(1).getString("outboundTag").equals("probe-1"),
            "Route each authenticated ping through its own outbound in a mixed test");
        check(!server.outbound().getJSONObject("streamSettings").has("sockopt"), "Keep source settings intact");
        var fixed = new JSONObject(server.outbound().toString());
        fixed.getJSONObject("streamSettings").put("sockopt", new JSONObject().put("domainStrategy", "UseIP"));
        var explicit = Xray.resolveServer(fixed, lookup).outbound().getJSONObject("streamSettings");
        check(explicit.getJSONObject("sockopt").getString("domainStrategy").equals("UseIP"),
            "Preserve an explicit Hysteria 2 address strategy");
        if (args.length == 1) {
            Files.writeString(Path.of(args[0], "hysteria-online.json"), online.toString());
            Files.writeString(Path.of(args[0], "hysteria-guard.json"), guard.toString());
            Files.writeString(Path.of(args[0], "hysteria-preflight.json"), preflight.toString());
            Files.writeString(Path.of(args[0], "hysteria-ping.json"), ping.toString());
        }

        stream.put("security", "none");
        expectRejected(document.toString(), false);
        stream.put("security", "tls");
        var tls = stream.getJSONObject("tlsSettings").put("allowInsecure", true);
        expectRejected(document.toString(), false);
        tls.remove("allowInsecure");
        stream.getJSONObject("hysteriaSettings").put("version", 1);
        expectRejected(document.toString(), false);
        try {
            Xray.parseServers(mixed.toString(), server.fingerprint());
            throw new AssertionError("An incomplete Hysteria 2 entry cannot confirm removal");
        } catch (Xray.SubscriptionFormat failure) {
            check(!failure.emptyList, "Keep prior confirmation on an incomplete mixed subscription");
        }
    }

    private static void checkIpv4Preference(JSONObject stream) throws Exception {
        var socket = stream.getJSONObject("sockopt");
        var race = socket.getJSONObject("happyEyeballs");
        check(socket.getString("domainStrategy").equals("UseIP") && !race.getBoolean("prioritizeIPv6")
            && race.getInt("tryDelayMs") == 250 && race.getInt("maxConcurrentTry") == 2,
            "Prefer IPv4 without filtering IPv6 out of the connection race");
    }

    private static RoutePolicy checkRoutes() throws Exception {
        var direct = RoutePolicy.Action.DIRECT;
        var vpn = RoutePolicy.Action.VPN;
        var zone = RoutePolicy.Kind.ZONE;
        var ip = RoutePolicy.Kind.IP;
        var policy = new RoutePolicy(Arrays.asList(
            new RoutePolicy.Rule(zone, ".ru", direct, true),
            new RoutePolicy.Rule(zone, ".com", vpn, true),
            new RoutePolicy.Rule(RoutePolicy.Kind.DOMAIN, "example.com", direct, true),
            new RoutePolicy.Rule(zone, ".uk", direct, true),
            new RoutePolicy.Rule(zone, ".co.uk", vpn, true),
            new RoutePolicy.Rule(zone, ".рф", direct, true),
            new RoutePolicy.Rule(ip, "192.168.3.151/24", direct, true),
            new RoutePolicy.Rule(ip, "192.168.3.31/32", vpn, true),
            new RoutePolicy.Rule(ip, "2001:db8::5/64", vpn, true),
            new RoutePolicy.Rule(ip, "2001:db8::4", direct, true),
            new RoutePolicy.Rule(RoutePolicy.Kind.LAN, "", vpn, true),
            new RoutePolicy.Rule(zone, ".net", direct, false)), vpn, true, RoutePolicy.Dns.GOOGLE);
        JSONArray generated = policy.xrayRules();
        String[] domains = {"full:example.com", "domain:xn--p1ai", "domain:co.uk", "domain:com", "domain:ru", "domain:uk"};
        String[] tags = {"direct", "direct", "vpn", "vpn", "direct", "direct"};
        for (int i = 0; i < domains.length; i++) {
            JSONObject rule = generated.getJSONObject(i);
            check(rule.getJSONArray("domain").getString(0).equals(domains[i]), "Exact host first, then longest domain suffix");
            check(rule.getString("outboundTag").equals(tags[i]), "Use configured domain route");
        }
        String[] following = {"2001:db8:0:0:0:0:0:4", "2001:db8:0:0:0:0:0:0/64", "192.168.3.31", "192.168.3.0/24"};
        for (int i = 0; i < following.length; i++) {
            check(generated.getJSONObject(domains.length + i).getJSONArray("ip").getString(0).equals(following[i]),
                "Choose the longest prefix within each IP family and canonicalize network");
        }
        var lan = generated.getJSONObject(10);
        check(lan.getJSONArray("ip").length() == 6 && "vpn".equals(lan.getString("outboundTag")),
            "LAN can use VPN and covers private or link-local ranges in both families");
        check(generated.length() == 12 && "vpn".equals(generated.getJSONObject(11).getString("outboundTag")),
            "Ignore disabled rules and retain fallback");
        var roundTrip = RoutePolicy.fromJson(policy.toJson());
        check(roundTrip.rules.equals(policy.rules) && roundTrip.dns == RoutePolicy.Dns.GOOGLE,
            "Routing rules and DNS profile round-trip");
        check(new RoutePolicy.Rule(zone, "。рф。", direct, true).value().equals("xn--p1ai"),
            "Accept a single trailing root separator in an IDN");
        for (String value : Arrays.asList(".com..", ".рф。。", "example.org..")) {
            try {
                new RoutePolicy.Rule(zone, value, direct, true);
                throw new AssertionError("Accepted a malformed domain with two trailing separators");
            } catch (IllegalArgumentException expected) { }
        }

        RoutePolicy defaults = RoutePolicy.defaults();
        check(defaults.killSwitch && defaults.fallback == vpn && defaults.dns == RoutePolicy.Dns.CLOUDFLARE
            && defaults.rules.size() == 2 && defaults.rules.stream().allMatch(rule -> rule.action() == direct && rule.enabled())
            && defaults.rules.get(0).kind() == RoutePolicy.Kind.RU_DOMAINS
            && defaults.rules.get(1).kind() == RoutePolicy.Kind.LAN,
            "Fresh installs route Russian domains and local networks directly");

        check(RoutePolicy.Kind.MANUAL.equals(Arrays.asList(RoutePolicy.Kind.DOMAIN, zone, ip))
            && defaults.rules.stream().noneMatch(RoutePolicy.Rule::manual),
            "Only domain, zone and IP rules are offered in the editor");
        var custom = new RoutePolicy.Rule(zone, ".example.org", direct, true);
        var added = defaults.withManualRule(-1, custom);
        var edited = added.withManualRule(2, new RoutePolicy.Rule(ip, "192.0.2.19/24", vpn, false));
        check(edited.rules.get(2).value().equals("192.0.2.0/24") && !edited.rules.get(2).enabled()
            && edited.withManualRule(2, null).toJson().toString().equals(defaults.toJson().toString()),
            "Manual edits use original indices and preserve mandatory routes");
        for (int i = 0; i < defaults.rules.size(); i++) {
            try {
                added.withManualRule(i, null);
                throw new AssertionError("Deleted a built-in route");
            } catch (IllegalArgumentException expected) { }
            try {
                added.withManualRule(2, defaults.rules.get(i));
                throw new AssertionError("Converted a manual route to a hidden entry");
            } catch (IllegalArgumentException expected) { }
        }
        try {
            added.withManualRule(-1, new RoutePolicy.Rule(zone, "EXAMPLE.ORG.", vpn, true));
            throw new AssertionError("Accepted duplicate manual zone");
        } catch (IllegalArgumentException expected) { }

        JSONObject legacy = new JSONObject().put("fallback", "DIRECT").put("killSwitch", false).put("lanDirect", true)
            .put("rules", new JSONArray().put(new JSONObject().put("zone", true).put("value", "com")
                .put("action", "VPN").put("enabled", false)));
        RoutePolicy restored = RoutePolicy.fromJson(legacy);
        check(restored.fallback == direct && !restored.killSwitch && restored.dns == RoutePolicy.Dns.CLOUDFLARE
            && restored.rules.size() == 2
            && restored.rules.get(0).kind() == zone && !restored.rules.get(0).enabled()
            && restored.rules.get(1).kind() == RoutePolicy.Kind.LAN && restored.rules.get(1).action() == direct,
            "Preserve explicit legacy .com, fallback and LAN choices");
        var changed = restored.withManualRule(0, custom);
        check(changed.rules.get(0).equals(custom) && changed.rules.get(1).equals(restored.rules.get(1))
            && !changed.killSwitch && changed.fallback == direct,
            "Do not assume built-in entries come before a legacy manual rule");
        legacy.remove("lanDirect");
        check(RoutePolicy.fromJson(legacy).rules.size() == 1, "Do not add default LAN bypass to legacy user settings");
        for (String invalid : Arrays.asList("example.org", "2001::/129", "192.0.2.1/33", "192.0.256.1", "fe80::1%wlan0")) {
            try {
                new RoutePolicy.Rule(ip, invalid, direct, true);
                throw new AssertionError("Accepted invalid IP input");
            } catch (IllegalArgumentException expected) { }
        }
        try {
            new RoutePolicy(Arrays.asList(new RoutePolicy.Rule(ip, "192.0.2.1/24", direct, true),
                new RoutePolicy.Rule(ip, "192.0.2.8/24", vpn, true)), vpn, true, RoutePolicy.Dns.CLOUDFLARE);
            throw new AssertionError("Accepted duplicate canonical network");
        } catch (IllegalArgumentException expected) { }
        checkYandexRoute();
        checkRussianDomains(defaults);
        var stores = defaults.withServiceRoute(RoutePolicy.Service.WILDBERRIES, vpn)
            .withServiceRoute(RoutePolicy.Service.OZON, direct)
            .withServiceRoute(RoutePolicy.Service.MAX, vpn);
        var reloadedStores = RoutePolicy.fromJson(stores.toJson());
        for (var service : List.of(RoutePolicy.Service.WILDBERRIES, RoutePolicy.Service.OZON, RoutePolicy.Service.MAX)) {
            var action = service == RoutePolicy.Service.OZON ? direct : vpn;
            check(reloadedStores.services.get(service) == action,
                "Service presets persist independently");
        }
        return policy;
    }

    private static void checkRussianDomains(RoutePolicy defaults) throws Exception {
        var direct = RoutePolicy.Action.DIRECT;
        var vpn = RoutePolicy.Action.VPN;
        var zone = RoutePolicy.Kind.ZONE;
        var rules = defaults.withServiceRoute(RoutePolicy.Service.YANDEX, vpn).xrayRules();
        var imported = rules.getJSONObject(rules.length() - 2);
        var domains = imported.getJSONArray("domain").toList();
        check(imported.getString("outboundTag").equals("direct")
            && domains.containsAll(List.of("domain:ru", "domain:su", "domain:xn--p1ai", "domain:yastatic.net",
                "domain:wbstatic.net", "domain:ozon.com", "domain:rustore.tv", "domain:2gis.com"))
            && !domains.contains("domain:net") && !domains.contains("domain:com")
            && !domains.contains("domain:max.ru"), "Keep service routes compact and avoid overriding the entire .net or .com zone");
        for (var service : RoutePolicy.Service.values()) {
            for (String domain : service.domains) {
                check(domains.stream().anyMatch(rule -> {
                    String suffix = rule.toString().substring("domain:".length());
                    return domain.equals(suffix) || domain.endsWith("." + suffix);
                }), "Cover every service domain by default: " + domain);
            }
        }
        check(rules.getJSONObject(rules.length() - 3).getString("outboundTag").equals("vpn"),
            "Service override precedes the default category");

        var oldRules = List.of(new RoutePolicy.Rule(zone, "ru", direct, true),
            new RoutePolicy.Rule(zone, "su", direct, true), new RoutePolicy.Rule(zone, ".рф", direct, true));
        var oldPolicy = new RoutePolicy(oldRules, vpn, true, RoutePolicy.Dns.GOOGLE);
        var saved = oldPolicy.toJson();
        saved.remove("format");
        var migrated = RoutePolicy.fromJson(saved);
        check(migrated.rules.equals(oldRules) && migrated.dns == RoutePolicy.Dns.GOOGLE,
            "Never silently widen an existing direct bypass");
        saved.getJSONArray("rules").getJSONObject(0).put("enabled", false);
        check(RoutePolicy.fromJson(saved).rules.size() == 3, "Respect a customized legacy rule");
        check(RoutePolicy.fromJson(oldPolicy.toJson()).rules.size() == 3, "Do not restore a deleted group");
    }

    private static void checkYandexRoute() throws Exception {
        var exact = RoutePolicy.Kind.DOMAIN;
        var zone = RoutePolicy.Kind.ZONE;
        var direct = RoutePolicy.Action.DIRECT;
        var vpn = RoutePolicy.Action.VPN;
        var unrelated = new RoutePolicy.Rule(exact, "example.org", direct, true);
        var original = new RoutePolicy(List.of(unrelated, new RoutePolicy.Rule(exact, "yandex.ru", direct, true),
            new RoutePolicy.Rule(zone, "yandex.net", direct, false)), direct, false, RoutePolicy.Dns.GOOGLE);
        var applied = original.withServiceRoute(RoutePolicy.Service.YANDEX, vpn).withServiceRoute(RoutePolicy.Service.YANDEX, vpn);
        check(applied.rules.equals(original.rules) && applied.services.size() == 1 && applied.fallback == direct
            && !applied.killSwitch && applied.dns == RoutePolicy.Dns.GOOGLE,
            "Applying the group twice preserves unrelated settings and adds no duplicates");
        check(applied.withServiceRoute(RoutePolicy.Service.YANDEX, null).xrayRules().toString()
            .equals(original.xrayRules().toString()), "Inherit restores previous routing exactly");
        var rules = applied.xrayRules();
        check(rules.getJSONObject(0).getString("outboundTag").equals("direct"), "Manual domain wins");
        var domains = new HashSet<String>();
        for (int i = 0; i < rules.length(); i++) {
            var rule = rules.getJSONObject(i);
            if (rule.getString("outboundTag").equals("vpn")) {
                for (Object value : rule.getJSONArray("domain").toList()) domains.add(value.toString());
            }
        }
        check(domains.equals(Set.of("domain:yandex.ru", "domain:ya.ru", "domain:yandex.net",
            "domain:yastatic.net", "domain:yastat.net", "domain:dzen.ru", "domain:dzeninfra.ru")),
            "Apply the same route to each root and its subdomains");
    }

    private static void checkNullXhttpExtra(JSONObject original, RoutePolicy policy, Xray.PeerLookup lookup, Path fixtures) throws Exception {
        String downloadHost = "download.example.net";
        for (String name : new String[]{"xhttpSettings", "splithttpSettings"}) {
            var split = new JSONObject(original.toString());
            var stream = split.getJSONObject("streamSettings");
            var settings = stream.getJSONObject("xhttpSettings");
            stream.remove("xhttpSettings");
            stream.put(name, settings);
            var download = new JSONObject().put("address", downloadHost).put("port", 443).put("method", "xhttp");
            settings.put("extra", JSONObject.NULL).put("downloadSettings", download);
            var subscription = new JSONObject().put("outbounds", new JSONArray().put(split));
            var server = Xray.parseServers(subscription.toString()).get(0);

            var vpn = Xray.config(Xray.resolveServer(server.outbound(), lookup), policy, 17, 18081, "fixture");
            var ping = Xray.proxyProbeConfig(Arrays.asList(server.outbound()), 18080, "fixture", PingEndpoint.CLOUDFLARE, lookup);
            checkPreparedDownload(vpn, 0, name, downloadHost);
            checkPreparedDownload(ping, 1, name, downloadHost);
            if (fixtures != null) {
                Files.writeString(fixtures.resolve("vpn-null-extra-" + name + ".json"), vpn.toString());
                Files.writeString(fixtures.resolve("ping-null-extra-" + name + ".json"), ping.toString());
            }
            var imported = server.outbound().getJSONObject("streamSettings").getJSONObject(name);
            check(imported.has("extra") && imported.isNull("extra"), "Prepare a copy and keep the imported server identity");

            String overrideHost = "override.example.net";
            settings.put("extra", new JSONObject().put("downloadSettings",
                new JSONObject(download.toString()).put("address", overrideHost)));
            var override = Xray.resolveServer(Xray.parseServers(subscription.toString()).get(0).outbound(), lookup);
            check(override.hosts().has("full:" + overrideHost) && !override.hosts().has("full:" + downloadHost),
                "An explicit extra object still supplies the effective download stream");
            check(override.outbound().getJSONObject("streamSettings").getJSONObject(name).getJSONObject("extra")
                .getJSONObject("downloadSettings").getString("address").equals(overrideHost),
                "Keep the explicit extra object in the runtime JSON");
        }
    }

    private static void checkPreparedDownload(JSONObject config, int index, String name, String host) throws Exception {
        var addresses = config.getJSONObject("dns").getJSONObject("hosts").optJSONArray("full:" + host);
        check(addresses != null && addresses.length() == 2,
            "Prepare both address families for the download peer when extra is null");
        var settings = config.getJSONArray("outbounds").getJSONObject(index).getJSONObject("streamSettings").getJSONObject(name);
        check(!settings.has("extra"), "Remove extra:null from the runtime JSON so Xray uses the main download settings");
        checkIpv4Preference(settings.getJSONObject("downloadSettings"));
    }

    private static void checkDownloadSettings(JSONObject original) throws Exception {
        for (String name : new String[]{"xhttpSettings", "splithttpSettings"}) {
            for (boolean useExtra : new boolean[]{false, true}) {
                var split = new JSONObject(original.toString());
                var stream = split.getJSONObject("streamSettings");
                var settings = stream.getJSONObject("xhttpSettings");
                stream.remove("xhttpSettings");
                stream.put(name, settings);
                if (!useExtra) settings.remove("extra");
                var container = useExtra ? settings.getJSONObject("extra") : settings;
                var subscription = new JSONObject().put("outbounds", new JSONArray().put(split));
                check(Xray.parseServers(subscription.toString()).size() == 1, "Allow an absent download stream");

                var download = new JSONObject().put("address", "download.example.net").put("port", 443).put("method", "xhttp");
                container.put("downloadSettings", download);
                check(Xray.parseServers(subscription.toString()).size() == 1, "Keep a valid XHTTP download stream");

                download.put("method", "grpc");
                expectRejected(subscription.toString(), true);
                download.put("method", "xhttp");
                for (Object port : new Object[]{"443", 443.5, 0, 65_536, 4_294_967_739L}) {
                    download.put("port", port);
                    expectRejected(subscription.toString(), true);
                }
                for (Object value : new Object[]{"invalid", 1, true, new JSONArray(), JSONObject.NULL}) {
                    container.put("downloadSettings", value);
                    expectRejected(subscription.toString(), true);
                }
                if (useExtra) {
                    container.remove("downloadSettings");
                    settings.put("downloadSettings", new JSONArray());
                    expectRejected(subscription.toString(), true);
                    settings.put("downloadSettings", download.put("port", 443.5));
                    expectRejected(subscription.toString(), true);
                }
            }
        }
    }

    private static void expectRejected(String json, boolean empty) throws Exception {
        try {
            Xray.parseServers(json);
            throw new AssertionError("Invalid or empty JSON was accepted");
        } catch (Xray.SubscriptionFormat failure) {
            check(failure.emptyList == empty, "Only a structurally valid empty subscription can revoke existing servers");
        }
    }
}

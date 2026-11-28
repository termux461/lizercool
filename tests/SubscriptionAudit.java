package space.lizercool.vpn;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;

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
            .put(new JSONObject().put("remarks", "Берлин").put("outbounds", new JSONArray().put(raw).put(helper))
                .put("inbounds", new JSONArray().put(new JSONObject().put("port", 1080)))
                .put("routing", new JSONObject().put("rules", new JSONArray())).put("env", new JSONObject().put("remote", true)))
            .put(new JSONObject().put("remarks", "Хельсинки").put("outbounds", new JSONArray().put(grpc)))
            .put(new JSONObject().put("remarks", "Амстердам").put("outbounds", new JSONArray().put(xhttp)))
            .put(new JSONObject().put("outbounds", new JSONArray().put(xhttp).put(invalid).put(chained)));
        var results = Xray.parseServers("\uFEFF \n" + docs);
        check(results.size() == 3, "Keep real outbounds, deduplicate, skip helper and dependent configs");
        check(results.get(0).name().equals("Берлин"), "Read remarks from the config");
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
        var policy = new RoutePolicy(Arrays.asList(
            new RoutePolicy.Rule(true, ".ru", RoutePolicy.Action.DIRECT, true),
            new RoutePolicy.Rule(true, ".com", RoutePolicy.Action.VPN, true),
            new RoutePolicy.Rule(false, "example.com", RoutePolicy.Action.DIRECT, true),
            new RoutePolicy.Rule(true, ".uk", RoutePolicy.Action.DIRECT, true),
            new RoutePolicy.Rule(true, ".co.uk", RoutePolicy.Action.VPN, true),
            new RoutePolicy.Rule(true, ".рф", RoutePolicy.Action.DIRECT, true)), RoutePolicy.Action.VPN, true, false);
        check(RoutePolicy.defaults().killSwitch, "Kill Switch default");
        var xrayRules = policy.xrayRules();
        String[] domains = {"full:example.com", "domain:xn--p1ai", "domain:co.uk", "domain:com", "domain:ru", "domain:uk"};
        String[] tags = {"direct", "direct", "vpn", "vpn", "direct", "direct"};
        check(xrayRules.length() == domains.length + 1, "Domain rules and fallback");
        for (int i = 0; i < domains.length; i++) {
            JSONObject rule = xrayRules.getJSONObject(i);
            check(rule.getJSONArray("domain").getString(0).equals(domains[i]), "Exact host first, then longest domain suffix");
            check(rule.getString("outboundTag").equals(tags[i]), "Use configured domain route");
        }
        check(xrayRules.getJSONObject(domains.length).getString("outboundTag").equals("vpn"), "Fallback route");
        var local = RoutePolicy.fromJson(new RoutePolicy(policy.rules, policy.fallback, true, true).toJson());
        var lanRule = local.xrayRules().getJSONObject(domains.length);
        check(local.lanDirect && lanRule.getString("outboundTag").equals("direct") && lanRule.getJSONArray("ip").length() == 6,
            "Optional LAN route covers IPv4 and IPv6 ahead of fallback");
        var previousPolicy = policy.toJson();
        previousPolicy.remove("lanDirect");
        check(!RoutePolicy.fromJson(previousPolicy).lanDirect,
            "Old routing preferences default to protecting the LAN");
        InetAddress ipv4 = InetAddress.getByName("192.0.2.10");
        InetAddress ipv6 = InetAddress.getByName("2001:db8::10");
        Xray.PeerLookup dualStack = host -> new InetAddress[]{ipv6, ipv4};
        checkNullXhttpExtra(xhttp, policy, dualStack, args.length == 1 ? Path.of(args[0]) : null);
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
            var localRules = config.getJSONObject("routing").getJSONArray("rules");
            check(localRules.getJSONObject(2).getString("outboundTag").equals("vpn") &&
                localRules.getJSONObject(2).getJSONArray("domain").getString(0).equals("full:cp.cloudflare.com") &&
                localRules.getJSONObject(3).getString("outboundTag").equals("blocked"),
                "Health proxy tests only the VPN outbound and has no direct fallback");
            check(localRules.getJSONObject(4)
                .getJSONArray("domain").getString(0).equals("full:example.com"), "Keep local rule order");
            if (args.length == 1) Files.writeString(Path.of(args[0], "config-" + i + ".json"), config.toString());
        }
        var probe = Xray.proxyProbeConfig(results.stream().map(Xray.Server::outbound).toList(),
            18080, "test-credential", "cp.cloudflare.com", 443, dualStack);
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
                && rule.getJSONArray("domain").getString(0).equals("full:cp.cloudflare.com") && rule.getInt("port") == 443,
                "Probe uses the selected VLESS outbound and the Cloudflare target");
            checkIpv4Preference(probeOutbounds.getJSONObject(i + 1).getJSONObject("streamSettings"));
            check(results.get(i).outbound().getString("tag").equals("vpn"), "Probing keeps the tunnel config unchanged");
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
        if (args.length == 1) Files.writeString(Path.of(args[0], "probe.json"), probe.toString());
        System.out.println("Xray JSON audit passed for Remnawave templates and local routing.");
    }

    private static void checkIpv4Preference(JSONObject stream) throws Exception {
        var socket = stream.getJSONObject("sockopt");
        var race = socket.getJSONObject("happyEyeballs");
        check(socket.getString("domainStrategy").equals("UseIP") && !race.getBoolean("prioritizeIPv6")
            && race.getInt("tryDelayMs") == 250 && race.getInt("maxConcurrentTry") == 2,
            "Prefer IPv4 without filtering IPv6 out of the connection race");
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
            var ping = Xray.proxyProbeConfig(Arrays.asList(server.outbound()), 18080, "fixture", Xray.PROBE_HOST, 443, lookup);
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

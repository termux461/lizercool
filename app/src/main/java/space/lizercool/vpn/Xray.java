package space.lizercool.vpn;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import org.json.JSONTokener;

import java.io.IOException;
import java.net.BindException;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;

import libXray.LibXray;

final class Xray {
    static final int MAX_SERVERS = 128;
    static final String TUN_DNS = "10.77.0.2";
    static final String TUN_DNS6 = "fd77::2";

    record Server(String name, String transport, JSONObject outbound, String fingerprint, String countryCode,
                  RoutePolicy.ProviderRouting routing) {
        Server(String name, String transport, JSONObject outbound, String fingerprint, String countryCode) {
            this(name, transport, outbound, fingerprint, countryCode, RoutePolicy.ProviderRouting.EMPTY);
        }

        int routeId() {
            if (!"vless".equals(outbound.optString("protocol"))) return -1;
            var user = vlessUser(outbound.optJSONObject("settings"));
            if (user == null) return -1;
            var match = VLESS_UUID.matcher(jsonString(user, "id"));
            return match.matches() ? Integer.parseInt(match.group(1), 16) : -1;
        }

        String country() {
            return countryCode.isEmpty() ? "" : new Locale("", countryCode).getDisplayCountry(new Locale("ru"));
        }
    }

    static int serverIndex(List<Server> servers, String fingerprint) {
        for (int i = 0; i < servers.size(); i++) {
            if (servers.get(i).fingerprint().equals(fingerprint)) return i;
        }
        return -1;
    }

    static int fastestReachable(List<Server> servers, java.util.Map<String, Integer> delays, int selected) {
        int best = -1;
        int fastest = Integer.MAX_VALUE;
        for (int i = 0; i < servers.size(); i++) {
            Integer delay = delays.get(servers.get(i).fingerprint());
            if (delay != null && delay > 0 && (delay < fastest || delay == fastest && i == selected)) {
                best = i;
                fastest = delay;
            }
        }
        return best;
    }

    interface PeerLookup { InetAddress[] resolve(String host) throws UnknownHostException; }

    record ResolvedServer(JSONObject outbound, JSONObject hosts) {}

    static final class SubscriptionFormat extends IOException {
        final boolean emptyList;
        SubscriptionFormat(String message) { this(message, false); }
        SubscriptionFormat(String message, boolean emptyList) {
            super(message);
            this.emptyList = emptyList;
        }
    }

    private static Object invoke(String method, JSONObject payload) throws JSONException, IOException {
        JSONObject request = new JSONObject().put("apiVersion", 3).put("method", method).put("payload", payload);
        JSONObject reply = new JSONObject(LibXray.invoke(request.toString()));
        if (!reply.optBoolean("success")) {
            // libXray exposes a textual Go error. Only the local listener failure
            // is retryable and the native error must never leave this method.
            if ("runXray".equals(method) && reply.optString("error").contains(" > listen tcp 127.0.0.1:")) {
                throw new BindException("Xray не смог занять порт прокси.");
            }
            throw new IOException("Xray не смог обработать операцию.");
        }
        return reply.opt("data");
    }

    static List<Server> parseServers(String body) throws JSONException, IOException {
        return parseServers(body, "");
    }

    static List<Server> parseServers(String body, String retainFingerprint) throws JSONException, IOException {
        String text = body.trim();
        if (text.startsWith("\uFEFF")) text = text.substring(1).trim();
        if (text.isEmpty()) throw new SubscriptionFormat("Remnawave вернул пустой ответ.");
        if (text.startsWith("<")) throw new SubscriptionFormat("Remnawave вернул веб-страницу вместо списка серверов.");
        if (!text.startsWith("[") && !text.startsWith("{")) {
            try {
                Object result = invoke("convertShareLinksToXrayJson", new JSONObject().put("text", text));
                JSONObject parsed = result instanceof JSONObject json ? json : new JSONObject(String.valueOf(result));
                return parseDocuments(new JSONArray().put(parsed), retainFingerprint);
            } catch (JSONException | IOException error) {
                throw new SubscriptionFormat("Не удалось прочитать ответ Remnawave.");
            }
        }
        try {
            checkDepth(text);
            JSONTokener input = new JSONTokener(text);
            Object parsed = input.nextValue();
            if (input.nextClean() != 0) throw new JSONException("Trailing subscription data");
            return parseDocuments(parsed instanceof JSONArray array ? array : new JSONArray().put(parsed), retainFingerprint);
        } catch (JSONException error) {
            throw new SubscriptionFormat("Remnawave вернул некорректный Xray JSON.");
        }
    }

    private static List<Server> parseDocuments(JSONArray documents, String retainFingerprint) throws JSONException, IOException {
        List<Server> servers = new ArrayList<>();
        var configurations = new java.util.HashMap<String, RoutePolicy.ProviderRouting>();
        boolean incomplete = false;
        for (int index = 0; index < documents.length(); index++) {
            JSONObject document = documents.getJSONObject(index);
            JSONArray outbounds = document.getJSONArray("outbounds");
            String remarks = document.optString("remarks", "");
            for (int i = 0; i < outbounds.length(); i++) {
                JSONObject outbound = outbounds.getJSONObject(i);
                if (jsonString(outbound, "protocol").isEmpty()) throw new JSONException("Missing outbound protocol");
                if ("vless".equalsIgnoreCase(jsonString(outbound, "protocol"))
                        && !applyVlessRoute(vlessUser(outbound.optJSONObject("settings")))) {
                    incomplete = true;
                    continue;
                }
                boolean full = servers.size() == MAX_SERVERS;
                Server server = readOutbound(outbound, remarks, servers.size() + 1);
                if (server == null) {
                    if ("hysteria".equalsIgnoreCase(jsonString(outbound, "protocol")) || incompleteVless(outbound)) {
                        incomplete = true;
                    }
                    continue;
                }
                server = new Server(server.name(), server.transport(), server.outbound(), server.fingerprint(),
                    server.countryCode(), RoutePolicy.importRouting(document, outbound));
                // Same transport identity must not silently select between
                // contradictory routing policies. Check even after the cap.
                var previous = configurations.get(server.fingerprint());
                if (previous != null) {
                    if (!previous.equals(server.routing()))
                        throw new SubscriptionFormat("В подписке конфликтуют правила одного сервера.");
                    continue;
                }
                if (full && !retainFingerprint.equals(server.fingerprint())) continue;
                if (full) servers.set(MAX_SERVERS - 1, server);
                else servers.add(server);
                configurations.put(server.fingerprint(), server.routing());
            }
        }
        if (incomplete && (servers.isEmpty() || (!retainFingerprint.isEmpty() && !configurations.containsKey(retainFingerprint)))) {
            throw new SubscriptionFormat("Remnawave вернул неполные данные серверов.");
        }
        if (servers.isEmpty()) throw noServers();
        return Collections.unmodifiableList(servers);
    }

    private static boolean incompleteVless(JSONObject outbound) {
        if (!"vless".equalsIgnoreCase(outbound.optString("protocol"))) return false;
        JSONObject stream = outbound.optJSONObject("streamSettings");
        JSONObject settings = outbound.optJSONObject("settings");
        if (stream == null || settings == null) return true;
        String security = jsonString(stream, "security");
        return security.isEmpty() || ("reality".equalsIgnoreCase(security)
            && (!validReality(stream.optJSONObject("realitySettings")) || vlessUser(settings) == null));
    }

    private static Server readOutbound(JSONObject outbound, String remarks, int number) throws JSONException {
        String protocol = jsonString(outbound, "protocol").toLowerCase(Locale.ROOT);
        if (!protocol.equals("vless") && !protocol.equals("hysteria")) return null;
        JSONObject stream = outbound.optJSONObject("streamSettings");
        JSONObject settings = outbound.optJSONObject("settings");
        if (stream == null || settings == null
                || outbound.optJSONObject("proxySettings") != null || !outbound.optString("sendThrough", "").isEmpty()
                || settings.optJSONObject("reverse") != null || hasUnsupportedOptions(stream)) return null;
        String method = transportMethod(stream);
        if (protocol.equals("hysteria")) {
            if (!method.equals("hysteria") || !validHysteria(settings, stream)) return null;
        } else {
            if (!"reality".equalsIgnoreCase(stream.optString("security"))
                    || !validReality(stream.optJSONObject("realitySettings"))
                    || !Arrays.asList("grpc", "xhttp", "splithttp", "raw", "tcp").contains(method)
                    || (isXhttp(method) && !validDownloadStream(stream))) return null;
            if (vlessUser(settings) == null) return null;
        }

        JSONObject local = new JSONObject().put("tag", "vpn").put("protocol", protocol)
            .put("settings", settings).put("streamSettings", stream);
        for (String field : new String[]{"mux", "targetStrategy"}) {
            if (!outbound.isNull(field) && outbound.has(field)) local.put(field, outbound.get(field));
        }
        String tag = cleanName(outbound.optString("tag", ""));
        String title = cleanName(remarks);
        if (title.isEmpty()) title = tag;
        else if (!tag.isEmpty() && !title.equals(tag) && !tag.equals("proxy")) title = cleanName(title + " · " + tag);
        if (title.isEmpty()) title = "Сервер " + number;
        String country = countryCode(title);
        if (!country.isEmpty()) {
            title = FLAG.matcher(title).replaceAll("").trim();
            if (title.isEmpty()) title = "Сервер " + number;
        }
        return new Server(title, method.equals("splithttp") ? "xhttp" : method, local, fingerprint(local), country);
    }

    private static final java.util.regex.Pattern FLAG = java.util.regex.Pattern.compile("[\\x{1F1E6}-\\x{1F1FF}]{2}");

    private static String countryCode(String title) {
        var flag = FLAG.matcher(title);
        if (!flag.find()) return "";
        int first = flag.group().codePointAt(0) - 0x1F1E6;
        int second = flag.group().codePointAt(2) - 0x1F1E6;
        String code = new String(new char[]{(char) ('A' + first), (char) ('A' + second)});
        return Arrays.asList(Locale.getISOCountries()).contains(code) ? code : "";
    }

    private static String transportMethod(JSONObject stream) {
        String method = stream.optString("method", stream.optString("network", "raw")).toLowerCase(Locale.ROOT);
        return method.isEmpty() ? "raw" : method;
    }

    private static boolean isXhttp(String method) { return "xhttp".equals(method) || "splithttp".equals(method); }

    private static boolean validDownloadStream(JSONObject stream) {
        return validXhttpSettings(stream, "xhttpSettings") && validXhttpSettings(stream, "splithttpSettings");
    }

    private static boolean validXhttpSettings(JSONObject stream, String key) {
        if (stream.isNull(key)) return true;
        JSONObject settings = stream.optJSONObject(key);
        if (settings == null || !validDownloadSettings(settings)) return false;
        JSONObject extra = settings.optJSONObject("extra");
        return settings.isNull("extra") || (extra != null && validDownloadSettings(extra));
    }

    private static boolean validDownloadSettings(JSONObject container) {
        if (!container.has("downloadSettings")) return true;
        JSONObject download = container.optJSONObject("downloadSettings");
        if (download == null) return false;
        Object value = download.opt("port");
        if (!(value instanceof Integer || value instanceof Long)) return false;
        long port = ((Number) value).longValue();
        return isXhttp(transportMethod(download)) && !jsonString(download, "address").trim().isEmpty()
            && port > 0 && port <= 65535;
    }

    private static final java.util.regex.Pattern VLESS_UUID = java.util.regex.Pattern.compile(
        "(?i)[0-9a-f]{8}-?[0-9a-f]{4}-?([0-9a-f]{4})-?[0-9a-f]{4}-?[0-9a-f]{12}");

    // Xray reads the route from UUID bytes 6 and 7, in network order.
    // Normalize before fingerprinting so probes and connections use the same identity.
    private static boolean applyVlessRoute(JSONObject user) throws JSONException {
        if (user == null || !user.has("routeId")) return true;
        String digits = jsonString(user, "routeId");
        long route = digits.matches("[0-9]{1,5}") ? Long.parseLong(digits) : jsonInteger(user, "routeId");
        String id = jsonString(user, "id");
        var match = VLESS_UUID.matcher(id);
        if (route < 0 || route > 65535 || !match.matches()) return false;
        String hex = String.format(Locale.ROOT, "%04x", route);
        user.put("id", id.substring(0, match.start(1)) + hex + id.substring(match.end(1)));
        user.remove("routeId");
        return true;
    }

    private static JSONObject vlessUser(JSONObject settings) {
        if (settings == null) return null;
        JSONObject endpoint = settings;
        JSONObject user = settings;
        if (jsonString(settings, "address").isEmpty()) {
            JSONArray list = settings.optJSONArray("vnext");
            if (list == null || list.length() != 1) return null;
            endpoint = list.optJSONObject(0);
            if (endpoint == null) return null;
            JSONArray users = endpoint.optJSONArray("users");
            if (users == null || users.length() != 1) return null;
            user = users.optJSONObject(0);
        }
        if (user == null || !validEndpoint(endpoint) || jsonString(user, "id").trim().isEmpty()) return null;
        return user;
    }

    private static boolean validEndpoint(JSONObject endpoint) {
        long port = jsonInteger(endpoint, "port");
        return !jsonString(endpoint, "address").trim().isEmpty() && port > 0 && port <= 65535;
    }

    private static boolean validHysteria(JSONObject settings, JSONObject stream) {
        JSONObject transport = stream.optJSONObject("hysteriaSettings");
        return jsonInteger(settings, "version") == 2 && validEndpoint(settings)
            && validHysteriaTls(stream)
            && transport != null && jsonInteger(transport, "version") == 2
            && (!transport.has("auth") || transport.opt("auth") instanceof String);
    }

    private static boolean validHysteriaTls(JSONObject stream) {
        if (!"tls".equalsIgnoreCase(jsonString(stream, "security"))) return false;
        if (stream.isNull("tlsSettings")) return true;
        JSONObject tls = stream.optJSONObject("tlsSettings");
        if (tls == null || tls.optBoolean("allowInsecure")) return false;
        if (tls.isNull("certificates")) return true;
        JSONArray certificates = tls.optJSONArray("certificates");
        if (certificates == null) return false;
        for (int i = 0; i < certificates.length(); i++) {
            JSONObject certificate = certificates.optJSONObject(i);
            if (certificate == null || !jsonString(certificate, "certificateFile").isEmpty()
                    || !jsonString(certificate, "keyFile").isEmpty()) return false;
        }
        return true;
    }

    private static long jsonInteger(JSONObject object, String key) {
        Object value = object.opt(key);
        return value instanceof Integer || value instanceof Long ? ((Number) value).longValue() : -1;
    }

    private static boolean validReality(JSONObject reality) {
        if (reality == null) return false;
        String key = jsonString(reality, "password");
        if (key.isEmpty()) key = jsonString(reality, "publicKey");
        if (!key.matches("[A-Za-z0-9_-]{43}") || !jsonString(reality, "shortId").matches("([a-fA-F0-9]{2}){0,8}")) return false;
        return java.util.Base64.getUrlDecoder().decode(key).length == 32;
    }

    private static String jsonString(JSONObject object, String key) {
        Object value = object.opt(key);
        return value instanceof String text ? text : "";
    }

    private static boolean hasUnsupportedOptions(Object value) {
        if (value instanceof JSONObject object) {
            if (!jsonString(object, "dialerProxy").isEmpty() || !jsonString(object, "masterKeyLog").isEmpty()
                    || !jsonString(object, "privateKey").isEmpty()) return true;
            JSONObject socket = object.optJSONObject("sockopt");
            if (socket != null && (!socket.optString("interface", "").isEmpty() || socket.optInt("mark") != 0
                    || socket.optJSONArray("customSockopt") != null)) return true;
            for (var keys = object.keys(); keys.hasNext();) {
                if (hasUnsupportedOptions(object.opt(keys.next()))) return true;
            }
        } else if (value instanceof JSONArray list) {
            for (int i = 0; i < list.length(); i++) if (hasUnsupportedOptions(list.opt(i))) return true;
        }
        return false;
    }

    private static String cleanName(String name) {
        String clean = name.replaceAll("[\\p{Cc}\\p{Cf}]", "").trim();
        return clean.length() <= 100 ? clean : clean.substring(0, 100);
    }

    private static SubscriptionFormat noServers() {
        return new SubscriptionFormat("В подписке нет подходящих серверов VLESS REALITY или Hysteria 2.", true);
    }

    private static void checkDepth(String text) throws JSONException {
        boolean insideString = false;
        int depth = 0;
        for (int i = 0; i < text.length(); i++) {
            char next = text.charAt(i);
            if (insideString && next == '\\') { i++; continue; }
            if (next == '"') {
                insideString = !insideString;
            } else if (!insideString) {
                if ((next == '[' || next == '{') && ++depth > 32) throw new JSONException("Subscription is nested too deeply");
                if ((next == ']' || next == '}') && --depth < 0) throw new JSONException("Unbalanced subscription JSON");
                if (next == '\'') throw new JSONException("Single-quoted subscription JSON");
            }
        }
        if (depth != 0 || insideString) throw new JSONException("Incomplete subscription JSON");
    }

    private static String canonicalJson(Object value) {
        if (value instanceof JSONObject object) {
            var keys = new ArrayList<String>();
            for (var iterator = object.keys(); iterator.hasNext();) keys.add(iterator.next());
            Collections.sort(keys);
            var parts = new ArrayList<String>();
            for (String key : keys) parts.add(JSONObject.quote(key) + ":" + canonicalJson(object.opt(key)));
            return "{" + String.join(",", parts) + "}";
        }
        if (value instanceof JSONArray array) {
            var parts = new ArrayList<String>();
            for (int i = 0; i < array.length(); i++) parts.add(canonicalJson(array.opt(i)));
            return "[" + String.join(",", parts) + "]";
        }
        return value instanceof String text ? JSONObject.quote(text) : String.valueOf(value);
    }

    private static String fingerprint(JSONObject outbound) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                .digest(canonicalJson(outbound).getBytes(StandardCharsets.UTF_8));
            return java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(digest);
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 unavailable", impossible);
        }
    }

    static ResolvedServer resolveServer(JSONObject source, PeerLookup lookup) throws JSONException {
        var hosts = new JSONObject();
        return new ResolvedServer(preferIpv4(source, hosts, lookup), hosts);
    }

    private static JSONObject preferIpv4(JSONObject source, JSONObject hosts, PeerLookup lookup) throws JSONException {
        var outbound = new JSONObject(source.toString());
        JSONObject settings = outbound.getJSONObject("settings");
        String host = jsonString(settings, "address");
        if (host.isEmpty()) host = jsonString(settings.getJSONArray("vnext").getJSONObject(0), "address");
        JSONObject stream = outbound.getJSONObject("streamSettings");
        JSONObject xhttp = isXhttp(transportMethod(stream)) ? xhttpSettings(stream) : null;
        // In Xray a present null extra would replace the main XHTTP settings with an empty object.
        if (xhttp != null && xhttp.opt("extra") == JSONObject.NULL) xhttp.remove("extra");
        JSONObject container = xhttp != null && xhttp.has("extra") ? xhttp.optJSONObject("extra") : xhttp;
        JSONObject download = container == null ? null : container.optJSONObject("downloadSettings");
        if (download != null) {
            // With penetrate enabled XHTTP uses the main socket settings for both peers.
            JSONObject socket = stream.optJSONObject("sockopt");
            boolean shared = socket != null && socket.optBoolean("penetrate");
            String downloadHost = jsonString(download, "address");
            boolean downloadResolved = resolvePeer(downloadHost, hosts, lookup);
            if (!shared && downloadResolved) defaultIpv4Preference(download);
            if (shared && !downloadResolved && !ipLiteral(downloadHost)) return outbound;
        }
        if (resolvePeer(host, hosts, lookup)) defaultIpv4Preference(stream);
        return outbound;
    }

    private static JSONObject xhttpSettings(JSONObject stream) {
        JSONObject settings = stream.optJSONObject("xhttpSettings");
        return settings == null ? stream.optJSONObject("splithttpSettings") : settings;
    }

    private static boolean resolvePeer(String host, JSONObject hosts, PeerLookup lookup) throws JSONException {
        if (host.isEmpty() || ipLiteral(host)) return false;
        String key = "full:" + (host.endsWith(".") ? host.substring(0, host.length() - 1) : host);
        if (hosts.has(key)) return true;
        try {
            var addresses = new JSONArray();
            for (InetAddress address : lookup.resolve(host)) {
                String ip = address.getHostAddress();
                if (ip.indexOf('%') < 0) addresses.put(ip);
            }
            if (addresses.length() == 0) return false;
            hosts.put(key, addresses);
            return true;
        } catch (UnknownHostException | SecurityException unavailable) { return false; }
    }

    private static boolean ipLiteral(String host) { return host.indexOf(':') >= 0 || host.matches("[0-9.]+"); }

    private static void defaultIpv4Preference(JSONObject stream) throws JSONException {
        JSONObject socket = stream.optJSONObject("sockopt");
        if (socket == null) socket = new JSONObject();
        String strategy = socket.optString("domainStrategy", "AsIs");
        // Xray races TCP connections only. QUIC needs an address-family preference at lookup time.
        boolean quic = "hysteria".equals(transportMethod(stream));
        if (!strategy.isEmpty() && !"AsIs".equalsIgnoreCase(strategy)
                && (quic || !"UseIP".equalsIgnoreCase(strategy))) return;
        socket.put("domainStrategy", quic ? "UseIPv4v6" : "UseIP");
        if (!quic && socket.isNull("happyEyeballs")) {
            socket.put("happyEyeballs", new JSONObject().put("prioritizeIPv6", false)
                .put("interleave", 1).put("tryDelayMs", 250).put("maxConcurrentTry", 2));
        }
        stream.put("sockopt", socket);
    }

    static JSONObject config(ResolvedServer server, RoutePolicy policy, int fd, int probePort, String password) throws JSONException {
        JSONArray gateways = new JSONArray().put("10.77.0.1/30").put("fd77::1/126");
        JSONObject tun = new JSONObject().put("tag", "tun").put("protocol", "tun")
            .put("settings", new JSONObject().put("name", "lizercool0").put("mtu", 1400).put("gateway", gateways))
            .put("sniffing", tunSniffing());
        JSONArray inbounds = new JSONArray().put(tun).put(probeInbound(probePort,
            new JSONArray().put(new JSONObject().put("user", probeUser(0)).put("pass", password))));
        JSONArray outbounds = new JSONArray().put(server.outbound()).put(directOutbound()).put(dnsOutbound(policy, false))
            .put(new JSONObject().put("tag", "blocked").put("protocol", "blackhole"));
        JSONArray routes = new JSONArray().put(new JSONObject().put("type", "field").put("port", "53")
            .put("inboundTag", new JSONArray().put("tun")).put("outboundTag", "dns-out"))
            .put(new JSONObject().put("type", "field").put("inboundTag", new JSONArray().put("dns-query"))
            .put("outboundTag", "vpn"))
            .put(healthProbeRoute())
            .put(new JSONObject().put("type", "field").put("inboundTag", new JSONArray().put("probe"))
                .put("outboundTag", "blocked"));
        JSONArray user = policy.effectiveRules(false);
        for (int i = 0; i < user.length(); i++) routes.put(user.get(i));
        // Internal DNS tags precede all destination-based routes.
        routes = domesticDnsRoute(routes);
        var hosts = new JSONObject(server.hosts().toString());
        if (!policy.dns.dohHost.equals(policy.dns.address)) {
            var resolverHost = "full:" + policy.dns.dohHost;
            if (!hosts.has(resolverHost)) hosts.put(resolverHost, policy.dns.address);
        }
        return new JSONObject().put("env", new JSONObject().put("xray.tun.fd", Integer.toString(fd)))
            .put("inbounds", inbounds).put("outbounds", outbounds)
            .put("routing", new JSONObject().put("domainStrategy", "AsIs").put("rules", routes))
            .put("dns", splitDns(policy, hosts, false))
            .put("log", new JSONObject().put("loglevel", "none").put("access", "none").put("error", "none"));
    }

    // Shared default for every hostname, not a per-service workaround.
    private static JSONObject tunSniffing() throws JSONException {
        return new JSONObject().put("enabled", true).put("routeOnly", false)
            .put("destOverride", new JSONArray().put("http").put("tls").put("quic"));
    }

    // Use the same resolver for named DIRECT destinations in both modes.
    // Both profiles use the template's routeOnly=false: a recognized HTTP/TLS/QUIC
    // hostname is the actual destination. Unrecognized traffic keeps its IP.
    private static JSONObject directOutbound() throws JSONException {
        return new JSONObject().put("tag", "direct").put("protocol", "freedom")
            .put("streamSettings", new JSONObject().put("sockopt", new JSONObject().put("domainStrategy", "ForceIP")));
    }

    private static final String DOMESTIC_HOST = "common.dot.dns.yandex.net";

    private static JSONObject splitDns(RoutePolicy policy, JSONObject hosts, boolean guarding) throws JSONException {
        hosts.put("full:" + DOMESTIC_HOST, new JSONArray().put("77.88.8.8").put("77.88.8.1"));
        var servers = new JSONArray().put(policy.dns.dohUrl());
        var effective = policy.effectiveDomainRules(guarding);
        for (int i = 0; i < effective.length(); i++) {
            var rule = effective.getJSONObject(i);
            String tag = rule.getString("outboundTag");
            if (tag.equals("blocked")) continue; // denied by DNS outbound and routing
            boolean direct = tag.equals("direct");
            servers.put(new JSONObject().put("address", direct ? "https://" + DOMESTIC_HOST + "/dns-query" : policy.dns.dohUrl())
                .put("tag", direct ? "dns-domestic" : "dns-query").put("skipFallback", true).put("finalQuery", true)
                .put("domains", rule.getJSONArray("domain")));
        }
        return new JSONObject().put("tag", "dns-query").put("hosts", hosts)
            .put("disableFallbackIfMatch", true).put("servers", servers);
    }

    private static JSONObject taggedRoute(String inbound, String outbound) throws JSONException {
        return new JSONObject().put("type", "field").put("inboundTag", new JSONArray().put(inbound))
            .put("outboundTag", outbound);
    }

    private static JSONArray domesticDnsRoute(JSONArray existing) throws JSONException {
        var routes = new JSONArray().put(taggedRoute("dns-domestic", "direct"));
        for (int i = 0; i < existing.length(); i++) routes.put(existing.get(i));
        return routes;
    }

    // No remote outbound in the disconnected guard. During preflight the optional
    // VPN outbound is reachable ONLY by the authenticated loopback health probe.
    static JSONObject guardConfig(RoutePolicy policy, int fd, ResolvedServer probe, int port, String password) throws JSONException {
        var gateways = new JSONArray().put("10.77.0.1/30").put("fd77::1/126");
        var tun = new JSONObject().put("tag", "tun").put("protocol", "tun")
            .put("settings", new JSONObject().put("name", "lizercool0").put("mtu", 1400).put("gateway", gateways))
            .put("sniffing", tunSniffing());
        var inbounds = new JSONArray().put(tun);
        var outbounds = new JSONArray().put(new JSONObject().put("tag", "blocked").put("protocol", "blackhole"))
            .put(directOutbound()).put(dnsOutbound(policy, true));
        var routes = new JSONArray().put(taggedRoute("dns-domestic", "direct"))
            .put(taggedRoute("dns-query", "blocked"))
            .put(new JSONObject().put("type", "field").put("inboundTag", new JSONArray().put("tun"))
                .put("port", "53").put("outboundTag", "dns-out"));
        if (probe != null) {
            inbounds.put(probeInbound(port, new JSONArray().put(new JSONObject().put("user", probeUser(0)).put("pass", password))));
            outbounds.put(probe.outbound());
            routes.put(healthProbeRoute()).put(taggedRoute("probe", "blocked"));
        }
        // Only the internal tagged DNS client may reach the domestic resolver.
        // Prevent app traffic to common encrypted resolver endpoints from using
        // the broad Russian suffix/LAN exceptions while the VPN is unavailable.
        routes.put(new JSONObject().put("type", "field").put("inboundTag", new JSONArray().put("tun"))
            .put("port", "853").put("outboundTag", "blocked"));
        routes.put(new JSONObject().put("type", "field").put("inboundTag", new JSONArray().put("tun"))
            .put("domain", new JSONArray(RoutePolicy.PUBLIC_DNS_DOMAINS.stream()
                .map(host -> "domain:" + host).collect(java.util.stream.Collectors.toList())))
            .put("outboundTag", "blocked"));
        var user = policy.effectiveRules(true);
        for (int i = 0; i < user.length(); i++) routes.put(user.get(i));
        return new JSONObject().put("env", new JSONObject().put("xray.tun.fd", Integer.toString(fd)))
            .put("inbounds", inbounds).put("outbounds", outbounds)
            .put("routing", new JSONObject().put("domainStrategy", "AsIs").put("rules", routes))
            .put("dns", splitDns(policy, probe == null ? new JSONObject() : new JSONObject(probe.hosts().toString()), true))
            .put("log", new JSONObject().put("loglevel", "none").put("access", "none").put("error", "none"));
    }

    private static JSONObject dnsOutbound(RoutePolicy policy, boolean guarding) throws JSONException {
        var rules = new JSONArray();
        if (policy.provider.restrictiveUnsupported())
            return new JSONObject().put("tag", "dns-out").put("protocol", "dns")
                .put("settings", new JSONObject().put("rules", rules.put(new JSONObject().put("action", "return").put("rCode", 5))));
        var effective = policy.effectiveDomainRules(guarding);
        for (int i = 0; i < effective.length(); i++) {
            var rule = effective.getJSONObject(i);
            String tag = rule.getString("outboundTag");
            var domains = rule.getJSONArray("domain");
            if (tag.equals("blocked")) {
                rules.put(new JSONObject().put("action", "return").put("rCode", 5).put("domain", domains));
            } else {
                rules.put(new JSONObject().put("action", "hijack").put("qType", "1,28").put("domain", domains));
                rules.put(new JSONObject().put("action", tag.equals("direct") ? "return" : "direct")
                    .put("rCode", 0).put("domain", domains));
            }
        }
        if (!guarding) rules.put(new JSONObject().put("qType", "1,28").put("action", "hijack"));
        var settings = new JSONObject().put("rules", rules);
        var outbound = new JSONObject().put("tag", "dns-out").put("protocol", "dns").put("settings", settings);
        if (guarding) rules.put(new JSONObject().put("action", "return").put("rCode", 5));
        else {
            rules.put(new JSONObject().put("action", "direct"));
            settings.put("rewriteNetwork", "tcp").put("rewriteAddress", policy.dns.address).put("rewritePort", 53);
            outbound.put("streamSettings", new JSONObject().put("sockopt", new JSONObject().put("dialerProxy", "vpn")));
        }
        return outbound;
    }

    static JSONObject preflightConfig(ResolvedServer server, int port, String password) throws JSONException {
        // The system TUN stays installed but unread during the health probe.
        var inbounds = new JSONArray().put(probeInbound(port,
            new JSONArray().put(new JSONObject().put("user", probeUser(0)).put("pass", password))));
        var outbounds = new JSONArray().put(new JSONObject().put("tag", "blocked").put("protocol", "blackhole"))
            .put(server.outbound());
        return new JSONObject().put("inbounds", inbounds).put("outbounds", outbounds)
            .put("routing", new JSONObject().put("rules", new JSONArray().put(healthProbeRoute())))
            .put("dns", new JSONObject().put("hosts", server.hosts()))
            .put("log", new JSONObject().put("loglevel", "none").put("access", "none").put("error", "none"));
    }

    static void start(JSONObject configuration) throws JSONException, IOException {
        invoke("runXray", new JSONObject().put("xrayJson", configuration.toString()));
    }

    static String probeUser(int index) { return "probe-" + index + "@local"; }

    static JSONObject proxyProbeConfig(List<JSONObject> servers, int port, String password, PingEndpoint endpoint, PeerLookup lookup)
            throws JSONException {
        var accounts = new JSONArray();
        var rules = new JSONArray();
        var hosts = new JSONObject();
        var outbounds = new JSONArray().put(new JSONObject().put("tag", "blocked").put("protocol", "blackhole"));
        for (int i = 0; i < servers.size(); i++) {
            var source = servers.get(i);
            String protocol = source.optString("protocol");
            if (!"vpn".equals(source.optString("tag"))
                    || (!"vless".equals(protocol) && !"hysteria".equals(protocol))) {
                throw new JSONException("Unsupported probe outbound");
            }
            var outbound = preferIpv4(source, hosts, lookup);
            String user = probeUser(i);
            String tag = "probe-" + i;
            accounts.put(new JSONObject().put("user", user).put("pass", password));
            outbounds.put(outbound.put("tag", tag));
            rules.put(probeRoute(user, endpoint.host, 443, tag));
        }
        return new JSONObject().put("inbounds", new JSONArray().put(probeInbound(port, accounts)))
            .put("outbounds", outbounds).put("routing", new JSONObject().put("rules", rules))
            .put("dns", new JSONObject().put("hosts", hosts))
            .put("log", new JSONObject().put("loglevel", "none").put("access", "none").put("error", "none"));
    }

    private static JSONObject probeInbound(int port, JSONArray accounts) throws JSONException {
        return new JSONObject().put("tag", "probe").put("protocol", "http").put("listen", "127.0.0.1")
            .put("port", port).put("settings", new JSONObject().put("accounts", accounts));
    }

    private static JSONObject probeRoute(String user, String target, int port, String outbound) throws JSONException {
        return new JSONObject().put("type", "field").put("inboundTag", new JSONArray().put("probe"))
            .put("user", new JSONArray().put(user)).put("domain", new JSONArray().put("full:" + target))
            .put("port", port).put("outboundTag", outbound);
    }

    private static JSONObject healthProbeRoute() throws JSONException {
        var rule = probeRoute(probeUser(0), PingEndpoint.CLOUDFLARE.host, 443, "vpn");
        rule.getJSONArray("domain").put("full:" + PingEndpoint.GOOGLE.host);
        return rule;
    }

    static void stop() throws JSONException, IOException { invoke("stopXray", new JSONObject()); }

    static String version() throws JSONException, IOException {
        Object data = invoke("xrayVersion", new JSONObject());
        return data instanceof JSONObject json ? json.optString("version") : String.valueOf(data);
    }
}

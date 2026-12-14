package space.lizercool.vpn;

import java.net.IDN;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.EnumMap;
import java.util.Map;
import java.util.List;
import java.util.Locale;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

final class RoutePolicy {
    // List.of requires Android API 30; keep immutable lists on minSdk 26.
    @SafeVarargs
    private static <T> List<T> immutableList(T... values) {
        for (T value : values) if (value == null) throw new NullPointerException();
        return Collections.unmodifiableList(Arrays.asList(values.clone()));
    }

    enum Action {
        DIRECT("Напрямую", "direct"), VPN("Через VPN", "vpn");
        final String label;
        final String tag;
        Action(String label, String tag) { this.label = label; this.tag = tag; }
    }

    enum Kind {
        DOMAIN("Домен", "example.org"), ZONE("Доменная зона", ".example.org"),
        IP("IP или подсеть", "192.0.2.10 или 2001:db8::/32"), LAN("Локальные сети", ""),
        RU_DOMAINS("Российские домены", "");
        final String label;
        final String example;
        Kind(String label, String example) { this.label = label; this.example = example; }

        // Built-in routes remain readable in old preferences, but are never user choices.
        static final List<Kind> MANUAL = immutableList(DOMAIN, ZONE, IP);
    }

    enum Service {
        YANDEX("Яндекс и Дзен", "yandex.ru", "ya.ru", "yandex.net", "yastatic.net", "yastat.net", "dzen.ru", "dzeninfra.ru"),
        WILDBERRIES("Wildberries", "wildberries.ru", "wb.ru", "wb-basket.ru", "wbbasket.ru", "wbstatic.ru", "wbstatic.net", "wbcontent.net"),
        OZON("Ozon", "ozon.ru", "ozon.com", "ozon.app", "o3.ru", "o3t.ru", "ozonusercontent.com"),
        RUSTORE("RuStore", "rustore.ru", "rustore.team", "rustore.tv"),
        MAX("MAX", "max.ru", "oneme.ru"),
        VK("VK", "vk.com", "vk.ru", "userapi.com", "cdn-vk.net", "vkuseraudio.net", "vkuservideo.net"),
        AVITO("Авито", "avito.ru", "avito.st"),
        GIS("2ГИС", "2gis.ru", "2gis.com"),
        GOSUSLUGI("Госуслуги", "gosuslugi.ru");

        final String label;
        final List<String> domains;

        Service(String label, String... domains) {
            this.label = label;
            this.domains = immutableList(domains);
        }
    }

    enum Dns {
        CLOUDFLARE("Cloudflare", "1.1.1.1", "1.1.1.1"),
        GOOGLE("Google", "8.8.8.8", "dns.google");

        final String label;
        final String address;
        final String dohHost;

        Dns(String label, String address, String dohHost) {
            this.label = label;
            this.address = address;
            this.dohHost = dohHost;
        }

        String dohUrl() { return "https://" + dohHost + "/dns-query"; }

        static Dns fromId(String id) {
            for (Dns dns : values()) if (dns.name().equals(id)) return dns;
            return CLOUDFLARE;
        }
    }

    private static final int FORMAT = 2;
    // V2Fly domain-list-community, tld-ru and service domains outside those zones.
    private static final List<String> RU_ZONES = immutableList("moscow", "ru", "su", "tatar",
        "xn--80adxhks", "xn--80asehdb", "xn--80aswg", "xn--c1avg", "xn--d1acj3b", "xn--p1acf", "xn--p1ai");
    // Only reviewed roots outside the built-in Russian zones may enter the shared direct rule.
    private static final List<String> APPROVED_GENERAL_ROOTS = immutableList(
        "api.cdek.shopping", "detmir.st", "habr.com", "habrastorage.org", "onepricecoffee.com", "x5static.net");

    private static boolean underRoot(String host, String root) {
        return host.equals(root) || host.endsWith("." + root);
    }

    record Catalog(int revision, Map<Service, List<String>> profiles, List<String> otherDomains, List<String> directCidrs,
                   List<String> directDomains, List<String> proxyDomains, List<String> blockDomains) {
        // Revisions are metadata; only a change to the route content needs
        // a native restart. Keep equals() strict for same-revision validation.
        boolean sameRoutes(Catalog other) {
            return other != null && profiles.equals(other.profiles) && otherDomains.equals(other.otherDomains)
                && directCidrs.equals(other.directCidrs) && directDomains.equals(other.directDomains)
                && proxyDomains.equals(other.proxyDomains) && blockDomains.equals(other.blockDomains);
        }

        static Catalog bundled() {
            var profiles = new EnumMap<Service, List<String>>(Service.class);
            for (Service service : Service.values()) profiles.put(service, service.domains);
            return new Catalog(0, Collections.unmodifiableMap(profiles), Collections.emptyList(), Collections.emptyList(),
                Collections.emptyList(), Collections.emptyList(), Collections.emptyList());
        }

        static Catalog parse(JSONObject data) throws JSONException {
            if (!Integer.valueOf(1).equals(data.get("schema")) || !(data.get("revision") instanceof Integer revision)
                    || revision < 1) throw new JSONException("Invalid catalog version");
            var groups = data.getJSONObject("services");
            if (groups.length() != Service.values().length) throw new JSONException("Incomplete service catalog");
            var profiles = new EnumMap<Service, List<String>>(Service.class);
            var owners = new java.util.HashMap<String, Service>();
            for (Service service : Service.values()) {
                var hosts = groups.getJSONArray(service.name());
                if (hosts.length() < 1 || hosts.length() > 64) throw new JSONException("Invalid profile size");
                var domains = new ArrayList<String>();
                for (int i = 0; i < hosts.length(); i++) {
                    domains.add(catalogHost(hosts, i));
                }
                if (data.has("serviceDomains")) {
                    var extraGroups = data.getJSONObject("serviceDomains");
                    if (extraGroups.length() != Service.values().length) throw new JSONException("Incomplete extended profiles");
                    var extra = extraGroups.getJSONArray(service.name());
                    if (extra.length() > 512) throw new JSONException("Oversized service profile");
                    for (int i = 0; i < extra.length(); i++) domains.add(catalogHost(extra, i));
                }
                for (String host : domains) {
                    if (owners.put(host, service) != null) throw new JSONException("Duplicate service domain");
                }
                Collections.sort(domains);
                profiles.put(service, Collections.unmodifiableList(domains));
            }
            for (String host : owners.keySet()) {
                for (int dot = host.indexOf('.'); dot >= 0; dot = host.indexOf('.', dot + 1)) {
                    Service parent = owners.get(host.substring(dot + 1));
                    if (parent != null && parent != owners.get(host)) throw new JSONException("Overlapping service domains");
                }
            }
            var other = new java.util.TreeSet<String>();
            if (data.has("domains")) {
                var list = data.getJSONArray("domains");
                if (list.length() > 2048) throw new JSONException("Oversized domain list");
                for (int i = 0; i < list.length(); i++) other.add(catalogHost(list, i));
            }
            var cidrs = new java.util.TreeSet<String>();
            if (data.has("directCidrs")) {
                var list = data.getJSONArray("directCidrs");
                if (list.length() > 1024) throw new JSONException("Oversized direct CIDR list");
                for (int i = 0; i < list.length(); i++) {
                    String value = list.getString(i);
                    int slash = value.lastIndexOf('/');
                    if (slash < 1 || !value.substring(slash+1).matches("[0-9]{1,3}"))
                        throw new JSONException("CIDR prefix required");
                    int width = value.contains(":") ? 128 : 32;
                    int bits = Integer.parseInt(value.substring(slash+1));
                    if (bits < (width == 128 ? 32 : 16) || bits > width)
                        throw new JSONException("Unsafe direct CIDR prefix");
                    try {
                        String normalized = reviewedCidr(value, bits, width);
                        cidrs.add(normalized);
                    } catch (IllegalArgumentException invalid) { throw new JSONException("Invalid direct CIDR"); }
                }
            }
            var direct = providerDomains(data, "directDomains");
            var proxy = providerDomains(data, "proxyDomains");
            var block = providerDomains(data, "blockDomains");
            for (String host : direct) {
                for (String resolver : PUBLIC_DNS_DOMAINS) {
                    if (underRoot(host, resolver) || underRoot(resolver, host))
                        throw new JSONException("Public resolver cannot be a provider direct domain");
                }
                for (String denied : proxy) if (underRoot(host, denied) || underRoot(denied, host))
                    throw new JSONException("Conflicting explicit direct/proxy domain");
                for (String denied : block) if (underRoot(host, denied) || underRoot(denied, host))
                    throw new JSONException("Conflicting explicit direct/block domain");
            }
            return new Catalog(revision, Collections.unmodifiableMap(profiles),
                Collections.unmodifiableList(new ArrayList<>(other)), Collections.unmodifiableList(new ArrayList<>(cidrs)),
                direct, proxy, block);
        }

        private static List<String> providerDomains(JSONObject data, String key) throws JSONException {
            if (!data.has(key)) return Collections.emptyList();
            var array = data.getJSONArray(key);
            if (array.length() > 1024) throw new JSONException("Oversized provider domain list");
            var result = new java.util.TreeSet<String>();
            for (int i = 0; i < array.length(); i++) {
                try { result.add(catalogHost(array, i)); }
                catch (IllegalArgumentException invalid) { throw new JSONException("Invalid provider domain"); }
            }
            return Collections.unmodifiableList(new ArrayList<>(result));
        }

        List<String> proxyMatchers() { return proxyDomains.stream().map(host -> "domain:" + host).collect(Collectors.toList()); }
        List<String> blockMatchers() { return blockDomains.stream().map(host -> "domain:" + host).collect(Collectors.toList()); }

        private static String catalogHost(JSONArray hosts, int index) throws JSONException {
            if (!(hosts.get(index) instanceof String host) || !host.equals(domain(Kind.DOMAIN, host))
                    || !host.matches("[a-z0-9.-]+\\.(?:[a-z]{2,63}|xn--[a-z0-9-]+)")) {
                throw new JSONException("Invalid catalog domain");
            }
            return host;
        }

        List<String> serviceDomains(Service service) {
            List<String> reviewed = switch (service) {
                case YANDEX -> immutableList("kinopoisk.ru", "yandex.com", "yastatic-net.ru");
                case WILDBERRIES -> immutableList("paywb.com");
                case OZON -> immutableList("ozon.market", "ozon.travel");
                case VK -> immutableList("cdn-vk.ru", "vkmessenger.com", "vkvideo.ru");
                case GOSUSLUGI -> immutableList("gu-st.ru");
                default -> Collections.emptyList();
            };
            return Stream.concat(service.domains.stream(), profiles.get(service).stream()
                .filter(host -> service.domains.stream().anyMatch(root -> underRoot(host, root))
                    || reviewed.stream().anyMatch(root -> underRoot(host, root))))
                .distinct().collect(Collectors.toList());
        }

        List<String> russianDomains() {
            var general = otherDomains.stream().filter(host ->
                APPROVED_GENERAL_ROOTS.stream().anyMatch(root -> underRoot(host, root)));
            var services = Arrays.stream(Service.values()).flatMap(service -> serviceDomains(service).stream());
            return Stream.concat(RU_ZONES.stream(), Stream.concat(directDomains.stream(), Stream.concat(general, services))
                .filter(host -> !RU_ZONES.contains(host.substring(host.lastIndexOf('.') + 1))))
                .distinct().map(host -> "domain:" + host).collect(Collectors.toList());
        }
    }

    static final List<String> PUBLIC_DNS_DOMAINS = immutableList("dns.google", "cloudflare-dns.com", "one.one.one.one", "dns.quad9.net", "quad9.net", "dns.adguard.com", "adguard-dns.com", "dns.nextdns.io", "nextdns.io", "dot.dns.yandex.net");
    private static final List<String> LOCAL_NETWORKS = Arrays.asList("10.0.0.0/8", "172.16.0.0/12",
        "192.168.0.0/16", "169.254.0.0/16", "fc00::/7", "fe80::/10");

    record Rule(Kind kind, String value, Action action, boolean enabled) {
        Rule {
            value = switch (kind) {
                case DOMAIN, ZONE -> domain(kind, value);
                case IP -> address(value);
                case LAN, RU_DOMAINS -> "";
            };
        }
        boolean manual() { return Kind.MANUAL.contains(kind); }

        String display() {
            return switch (kind) {
                case DOMAIN -> IDN.toUnicode(value);
                case ZONE -> "." + IDN.toUnicode(value);
                case IP -> value;
                case LAN, RU_DOMAINS -> kind.label;
            };
        }
        private int specificity() {
            if (kind != Kind.IP) return value.length();
            int slash = value.indexOf('/');
            return slash >= 0 ? Integer.parseInt(value.substring(slash + 1)) : value.contains(":") ? 128 : 32;
        }
    }

    // Only destination rules are imported, not arbitrary native configuration.
    record ProviderRule(String tag, List<String> domains, List<String> ips) {
        ProviderRule {
            domains = Collections.unmodifiableList(new ArrayList<>(domains));
            ips = Collections.unmodifiableList(new ArrayList<>(ips));
        }
    }
    record ProviderRouting(List<ProviderRule> rules, boolean partial, boolean restrictiveUnsupported, boolean torrentBypassIgnored) {
        ProviderRouting(List<ProviderRule> rules, boolean partial, boolean restrictiveUnsupported) {
            this(rules, partial, restrictiveUnsupported, false);
        }
        static final ProviderRouting STRICT = new ProviderRouting(Collections.emptyList(), true, true);
        static final ProviderRouting EMPTY = new ProviderRouting(Collections.emptyList(), false, false);
        ProviderRouting { rules = Collections.unmodifiableList(new ArrayList<>(rules)); }
    }

    static ProviderRouting importRouting(JSONObject document, JSONObject selected) throws JSONException {
        var routing = document.optJSONObject("routing");
        if (routing == null) return document.has("routing") && !document.isNull("routing")
            ? new ProviderRouting(Collections.emptyList(), true, true) : ProviderRouting.EMPTY;
        var input = routing.optJSONArray("rules");
        if (input == null) return new ProviderRouting(Collections.emptyList(), routing.has("rules") || routing.has("balancers"), routing.has("rules") || routing.has("balancers"));
        var tags = new java.util.HashMap<String, String>();
        var outbounds = document.getJSONArray("outbounds");
        String selectedTag = selected.optString("tag");
        boolean partial = routing.has("balancers");
        boolean restrictiveUnsupported = partial;
        boolean torrentBypassIgnored = false;
        for (int i = 0; i < outbounds.length(); i++) {
            JSONObject ob = outbounds.getJSONObject(i);
            String tag = ob.optString("tag");
            if (tag.isEmpty()) continue;
            String protocol = ob.optString("protocol").toLowerCase(Locale.ROOT);
            String local = switch (protocol) {
                case "freedom" -> "direct";
                case "blackhole" -> "blocked";
                case "vless", "hysteria" -> tag.equals(selectedTag) ? "vpn" : "";
                default -> "";
            };
            if (tags.put(tag, local) != null) throw new JSONException("Duplicate provider outbound tag");
        }
        if (input.length() > 512) throw new JSONException("Too many provider rules");
        var rules = new ArrayList<ProviderRule>();
        int total = 0;
        for (int i = 0; i < input.length(); i++) {
            var rule = input.getJSONObject(i);
            String tag = tags.get(rule.optString("outboundTag"));
            if (tag == null || tag.isEmpty()) { partial = true; restrictiveUnsupported = true; continue; }
            var domains = rule.optJSONArray("domain");
            var ips = rule.optJSONArray("ip");
            // The provider template can request unrestricted P2P bypass. It
            // conflicts with the RU/LAN-only policy. Recognize it explicitly,
            // do not import it, and report it separately from unknown rules.
            var protocols = rule.optJSONArray("protocol");
            if (tag.equals("direct") && domains == null && ips == null && protocols != null
                    && protocols.length() == 1 && "bittorrent".equals(protocols.optString(0))
                    && rule.length() == 3 && "field".equals(rule.optString("type"))) {
                torrentBypassIgnored = true;
                continue;
            }
            // Preserve AND semantics: never turn a conditional rule into an unrestricted one.
            boolean simple = (!rule.has("domain") || domains != null) && (!rule.has("ip") || ips != null)
                && (!rule.has("network") || rule.opt("network") instanceof String);
            for (var keys = rule.keys(); keys.hasNext();) {
                String key = keys.next();
                if (!Arrays.asList("type", "outboundTag", "domain", "ip", "network", "ruleTag").contains(key)) simple = false;
            }
            String network = rule.optString("network");
            if (!network.isEmpty() && !network.equals("tcp,udp") && !network.equals("udp,tcp")) simple = false;
            if (rule.has("type") && !rule.optString("type").equals("field")) simple = false;
            // A trailing universal VPN rule is the subscription's fallback,
            // not an explicit override of locally mandatory RU/LAN routes.
            if (simple && tag.equals("vpn") && i == input.length()-1 && domains == null) {
                if (ips == null) continue;
                var all = new HashSet<String>();
                for (int k = 0; k < ips.length(); k++) all.add(ips.getString(k));
                if (all.equals(new HashSet<>(Arrays.asList("0.0.0.0/0", "::/0")))) continue;
            }
            if (!simple || (domains == null) == (ips == null)) {
                partial = true;
                if (!tag.equals("direct")) restrictiveUnsupported = true;
                continue;
            }
            var names = new ArrayList<String>();
            var addresses = new ArrayList<String>();
            var list = domains != null ? domains : ips;
            if (list.length() == 0 || (total += list.length()) > 4096) throw new JSONException("Provider routing limit");
            boolean usable = true;
            for (int k = 0; k < list.length(); k++) {
                String value = list.getString(k);
                try {
                    if (domains != null) {
                        if (value.equals("geosite:ru") && tag.equals("direct")) {
                            // API-only deployment: expand the known RU catalog, not an absent .dat file.
                            names.add(value); partial = true; continue;
                        }
                        int colon = value.indexOf(':');
                        if (colon < 0) throw new IllegalArgumentException();
                        String mode = value.substring(0, colon), host = value.substring(colon+1);
                        if (!mode.equals("domain") && !mode.equals("full")) throw new IllegalArgumentException();
                        if (!host.equals(domain(mode.equals("domain") ? Kind.ZONE : Kind.DOMAIN, host))) throw new IllegalArgumentException();
                        if (mode.equals("domain") && !host.contains(".") && !RU_ZONES.contains(host)) throw new IllegalArgumentException();
                        if (tag.equals("direct")) for (String dns : PUBLIC_DNS_DOMAINS) {
                            if (underRoot(host, dns) || underRoot(dns, host)) throw new IllegalArgumentException();
                        }
                        names.add(value);
                    } else {
                        if (value.equals("geoip:private") && tag.equals("direct")) { addresses.addAll(LOCAL_NETWORKS); continue; }
                        if (value.equals("geoip:ru") && tag.equals("direct")) { addresses.add(value); partial = true; continue; }
                        if (tag.equals("direct")) {
                            int slash = value.lastIndexOf('/');
                            int width = value.contains(":") ? 128 : 32;
                            if (slash < 0) value += "/" + width;
                            slash = value.lastIndexOf('/');
                            int bits = Integer.parseInt(value.substring(slash+1));
                            if (bits < (width == 128 ? 32 : 16) || bits > width) throw new IllegalArgumentException();
                            addresses.add(reviewedCidr(value, bits, width));
                        } else {
                            addresses.add(address(value));
                        }
                    }
                } catch (IllegalArgumentException invalid) {
                    partial = true;
                    // Entries within a domain/IP list are OR alternatives.
                    // Keep known DIRECT entries; dropping one only narrows the rule.
                    // Never silently discard an unsupported restrictive alternative.
                    if (!tag.equals("direct")) { usable = false; break; }
                }
            }
            if (!usable) {
                restrictiveUnsupported = true;
                continue;
            }
            if (!names.isEmpty() || !addresses.isEmpty()) rules.add(new ProviderRule(tag, names, addresses));
        }
        return new ProviderRouting(rules, partial, restrictiveUnsupported, torrentBypassIgnored);
    }

    List<String> providerDomains(ProviderRule rule) {
        var result = new ArrayList<String>();
        for (String host : rule.domains) {
            if (host.equals("geosite:ru")) result.addAll(catalog.russianDomains());
            else result.add(host);
        }
        return result;
    }

    List<String> providerIps(ProviderRule rule) {
        var result = new ArrayList<String>();
        for (String ip : rule.ips) {
            if (ip.equals("geoip:ru")) result.addAll(catalog.directCidrs());
            else result.add(ip);
        }
        return result;
    }

    List<String> directDnsMatchers() {
        var result = new ArrayList<String>();
        for (ProviderRule rule : provider.rules) if (rule.tag.equals("direct")) result.addAll(providerDomains(rule));
        result.addAll(catalog.russianDomains());
        return result.stream().distinct().collect(Collectors.toList());
    }

    final ProviderRouting provider;
    final List<Rule> rules;
    final Action fallback;
    final boolean killSwitch;
    final Dns dns;
    final Map<Service, Action> services;
    final Catalog catalog;

    RoutePolicy(List<Rule> rules, Action fallback, boolean killSwitch, Dns dns) {
        this(rules, fallback, killSwitch, dns, Collections.emptyMap(), Catalog.bundled());
    }

    private RoutePolicy(List<Rule> rules, Action fallback, boolean killSwitch, Dns dns, Map<Service, Action> services, Catalog catalog) {
        this(rules, fallback, killSwitch, dns, services, catalog, ProviderRouting.EMPTY);
    }

    private RoutePolicy(List<Rule> rules, Action fallback, boolean killSwitch, Dns dns, Map<Service, Action> services,
                        Catalog catalog, ProviderRouting provider) {
        this.catalog = catalog;
        this.provider = provider;
        this.services = Collections.unmodifiableMap(services);
        this.rules = Collections.unmodifiableList(new ArrayList<>(rules));
        this.fallback = fallback;
        this.killSwitch = killSwitch;
        this.dns = dns;
        var unique = new HashSet<String>();
        for (Rule rule : rules) {
            if (!unique.add(rule.kind + ":" + rule.value)) throw new IllegalArgumentException("Такое правило уже есть.");
        }
    }

    static RoutePolicy defaults() {
        return new RoutePolicy(immutableList(new Rule(Kind.RU_DOMAINS, "", Action.DIRECT, true),
            new Rule(Kind.LAN, "", Action.DIRECT, true)), Action.VPN, true, Dns.CLOUDFLARE);
    }

    RoutePolicy withServiceRoute(Service service, Action action) {
        var updated = new EnumMap<Service, Action>(Service.class);
        updated.putAll(services);
        if (action == null) updated.remove(service);
        else updated.put(service, action);
        return new RoutePolicy(rules, fallback, killSwitch, dns, updated, catalog, provider);
    }

    RoutePolicy withSettings(List<Rule> rules, Action fallback, boolean killSwitch, Dns dns) {
        return new RoutePolicy(rules, fallback, killSwitch, dns, services, catalog, provider);
    }

    // Indices refer to the full persisted list, including any legacy built-in entries.
    // A negative index adds a rule. A null replacement removes an existing rule.
    RoutePolicy withManualRule(int index, Rule replacement) {
        if ((replacement != null && !replacement.manual()) || (index >= 0 && !rules.get(index).manual())
                || (index < 0 && replacement == null)) {
            throw new IllegalArgumentException("Изменить можно только своё правило.");
        }
        var updated = new ArrayList<>(rules);
        if (index < 0) updated.add(replacement);
        else if (replacement == null) updated.remove(index);
        else updated.set(index, replacement);
        return withSettings(updated, fallback, killSwitch, dns);
    }

    RoutePolicy withCatalog(Catalog value) {
        return new RoutePolicy(rules, fallback, killSwitch, dns, services, value, provider);
    }

    RoutePolicy withProvider(ProviderRouting value) {
        return new RoutePolicy(rules, fallback, killSwitch, dns, services, catalog, value);
    }

    private static String domain(Kind kind, String input) {
        String value = input.trim().replace('。', '.').replace('．', '.').replace('｡', '.');
        if (kind == Kind.ZONE && value.startsWith(".")) value = value.substring(1);
        if (value.endsWith(".")) value = value.substring(0, value.length() - 1);
        if (!value.isEmpty() && !value.startsWith(".") && !value.endsWith(".") && !value.matches("[0-9.]+")) {
            try {
                value = IDN.toASCII(value, IDN.USE_STD3_ASCII_RULES).toLowerCase(Locale.ROOT);
                if (value.length() <= 253 && !value.matches("[0-9.]+") && (kind == Kind.ZONE || value.contains("."))) return value;
            } catch (IllegalArgumentException ignored) { }
        }
        throw new IllegalArgumentException("Введите корректное значение, например " + kind.example + ".");
    }

    private static String address(String input) {
        String[] parts = input.trim().split("/", -1);
        try {
            if (parts.length > 2) throw new IllegalArgumentException();
            String host = parts[0];
            byte[] bytes;
            if (host.contains(":") && host.matches("[0-9a-fA-F:.]+")) {
                bytes = InetAddress.getByName(host).getAddress();
                if (bytes.length != 16) throw new IllegalArgumentException();
            } else {
                String[] octets = host.split("\\.", -1);
                if (octets.length != 4) throw new IllegalArgumentException();
                bytes = new byte[4];
                for (int i = 0; i < octets.length; i++) {
                    if (!octets[i].matches("0|[1-9][0-9]{0,2}")) throw new IllegalArgumentException();
                    int octet = Integer.parseInt(octets[i]);
                    if (octet > 255) throw new IllegalArgumentException();
                    bytes[i] = (byte) octet;
                }
            }
            int width = bytes.length * 8;
            int prefix = width;
            if (parts.length == 2) {
                if (!parts[1].matches("[0-9]{1,3}")) throw new IllegalArgumentException();
                prefix = Integer.parseInt(parts[1]);
                if (prefix > width) throw new IllegalArgumentException();
            }
            for (int bit = prefix; bit < width; bit++) bytes[bit / 8] &= (byte) ~(128 >>> (bit % 8));
            String normalized = InetAddress.getByAddress(bytes).getHostAddress();
            return prefix == width ? normalized : normalized + "/" + prefix;
        } catch (IllegalArgumentException | UnknownHostException invalid) {
            throw new IllegalArgumentException("Введите корректный IPv4, IPv6 или подсеть.");
        }
    }

    // Keep this list in sync with server/routing/update.py. It excludes special-use
    // networks and commonly used public DNS resolvers (including enclosing prefixes).
    private static final List<String> DENIED_DIRECT_CIDRS = immutableList("0.0.0.0/8",
        "10.0.0.0/8",
        "100.64.0.0/10",
        "127.0.0.0/8",
        "169.254.0.0/16",
        "172.16.0.0/12",
        "192.0.0.0/24",
        "192.0.2.0/24",
        "192.88.99.0/24",
        "192.168.0.0/16",
        "198.18.0.0/15",
        "198.51.100.0/24",
        "203.0.113.0/24",
        "224.0.0.0/3",
        "2001::/23",
        "2001:db8::/32",
        "2002::/16",
        "3fff::/20",
        "1.1.1.1/32",
        "1.0.0.1/32",
        "8.8.8.8/32",
        "8.8.4.4/32",
        "9.9.9.9/32",
        "149.112.112.112/32",
        "77.88.8.8/32",
        "77.88.8.1/32",
        "77.88.8.88/32",
        "77.88.8.2/32",
        "77.88.8.7/32",
        "77.88.8.3/32",
        "2606:4700:4700::/48",
        "2001:4860:4860::/48",
        "2620:fe::/48",
        "2a02:6b8::feed:0ff/128",
        "2a02:6b8:0:1::feed:0ff/128",
        "2a02:6b8::feed:bad/128",
        "2a02:6b8:0:1::feed:bad/128",
        "2a02:6b8::feed:a11/128",
        "2a02:6b8:0:1::feed:a11/128");

    private static boolean sharesPrefix(byte[] a, byte[] b, int bits) {
        if (a.length != b.length) return false;
        for (int bit = 0; bit < bits; bit++) {
            int mask = 128 >>> (bit % 8);
            if ((a[bit / 8] & mask) != (b[bit / 8] & mask)) return false;
        }
        return true;
    }

    private static String reviewedCidr(String value, int bits, int width) {
        try {
            if (!value.equals(value.trim())) throw new IllegalArgumentException("Whitespace");
            String host = value.substring(0, value.lastIndexOf('/'));
            String normalized = address(value);
            String network = normalized.split("/", -1)[0];
            byte[] ip = InetAddress.getByName(host).getAddress();
            byte[] start = InetAddress.getByName(network).getAddress();
            if (ip.length * 8 != width || !Arrays.equals(ip, start))
                throw new IllegalArgumentException("CIDR host bits set");
            if (width == 128 && (start[0] & 0xe0) != 0x20)
                throw new IllegalArgumentException("Not global IPv6 unicast");
            for (String denied : DENIED_DIRECT_CIDRS) {
                String[] parts = denied.split("/");
                byte[] blocked = InetAddress.getByName(parts[0]).getAddress();
                if (sharesPrefix(start, blocked, Math.min(bits, Integer.parseInt(parts[1]))))
                    throw new IllegalArgumentException("Special-use or public DNS range");
            }
            return network + "/" + bits;
        } catch (UnknownHostException invalid) { throw new IllegalArgumentException("Invalid CIDR", invalid); }
    }

    // Provider rules take precedence over local overrides. Never use an unreviewed
    // global GeoIP list: shared CDN prefixes can contain non-Russian services.
    JSONArray mandatoryDirectRules() throws JSONException {
        var result = new JSONArray()
            .put(new JSONObject().put("type", "field").put("domain", new JSONArray(catalog.russianDomains())).put("outboundTag", "direct"))
            .put(new JSONObject().put("type", "field").put("ip", new JSONArray(LOCAL_NETWORKS)).put("outboundTag", "direct"));
        if (!catalog.directCidrs().isEmpty()) result.put(new JSONObject().put("type", "field")
            .put("ip", new JSONArray(catalog.directCidrs())).put("outboundTag", "direct"));
        return result;
    }

    JSONArray effectiveRules(boolean guarding) throws JSONException {
        var result = new JSONArray();
        if (provider.restrictiveUnsupported())
            return result.put(new JSONObject().put("type", "field").put("network", "tcp,udp").put("outboundTag", "blocked"));
        for (ProviderRule rule : provider.rules) {
            var names = providerDomains(rule);
            var ips = providerIps(rule);
            if (names.isEmpty() && ips.isEmpty()) continue;
            var row = new JSONObject().put("type", "field").put("outboundTag",
                guarding && rule.tag.equals("vpn") ? "blocked" : rule.tag);
            if (!names.isEmpty()) row.put("domain", new JSONArray(names));
            if (!ips.isEmpty()) row.put("ip", new JSONArray(ips));
            result.put(row);
        }
        if (!catalog.blockDomains().isEmpty()) result.put(new JSONObject().put("type", "field")
            .put("domain", new JSONArray(catalog.blockMatchers())).put("outboundTag", "blocked"));
        if (!catalog.proxyDomains().isEmpty()) result.put(new JSONObject().put("type", "field")
            .put("domain", new JSONArray(catalog.proxyMatchers())).put("outboundTag", guarding ? "blocked" : "vpn"));
        var mandatory = mandatoryDirectRules();
        for (int i = 0; i < mandatory.length(); i++) result.put(mandatory.get(i));
        if (!guarding) {
            var local = xrayRules();
            for (int i = 0; i < local.length() - 1; i++) result.put(local.get(i));
        }
        return result.put(new JSONObject().put("type", "field").put("network", "tcp,udp")
            .put("outboundTag", guarding ? "blocked" : "vpn"));
    }

    // Same precedence for DNS and destination routing. Ignore IP-only rules:
    // a DNS question does not yet have an IP destination to classify.
    JSONArray effectiveDomainRules(boolean guarding) throws JSONException {
        var result = new JSONArray();
        var effective = effectiveRules(guarding);
        for (int i = 0; i < effective.length(); i++) {
            var rule = effective.getJSONObject(i);
            if (rule.has("domain")) result.put(rule);
        }
        return result;
    }

    JSONArray xrayRules() throws JSONException {
        JSONArray rows = new JSONArray();
        var ordered = rules.stream().filter(Rule::enabled).sorted(Comparator.comparing(Rule::kind)
            .thenComparing(Comparator.comparingInt(Rule::specificity).reversed())).collect(Collectors.toList());
        for (Rule rule : ordered) {
            if (rule.kind == Kind.RU_DOMAINS) continue;
            JSONObject row = new JSONObject().put("type", "field").put("outboundTag", rule.action.tag);
            switch (rule.kind) {
                case DOMAIN -> row.put("domain", new JSONArray().put("full:" + rule.value));
                case ZONE -> row.put("domain", new JSONArray().put("domain:" + rule.value));
                case IP -> row.put("ip", new JSONArray().put(rule.value));
                case LAN -> row.put("ip", new JSONArray(LOCAL_NETWORKS));
            }
            rows.put(row);
        }
        for (var entry : services.entrySet()) {
            var domains = new JSONArray();
            for (String domain : catalog.serviceDomains(entry.getKey())) domains.put("domain:" + domain);
            rows.put(new JSONObject().put("type", "field").put("domain", domains)
                .put("outboundTag", entry.getValue().tag));
        }
        for (Rule rule : ordered) {
            if (rule.kind == Kind.RU_DOMAINS) rows.put(new JSONObject().put("type", "field")
                .put("domain", new JSONArray(catalog.russianDomains())).put("outboundTag", rule.action.tag));
        }
        return rows.put(new JSONObject().put("type", "field").put("network", "tcp,udp").put("outboundTag", fallback.tag));
    }

    JSONObject toJson() throws JSONException {
        JSONArray data = new JSONArray();
        for (Rule rule : rules) data.put(new JSONObject().put("kind", rule.kind.name()).put("value", rule.value)
            .put("action", rule.action.name()).put("enabled", rule.enabled));
        var overrides = new JSONObject();
        for (var entry : services.entrySet()) overrides.put(entry.getKey().name(), entry.getValue().name());
        return new JSONObject().put("services", overrides).put("format", FORMAT).put("rules", data).put("fallback", fallback.name())
            .put("killSwitch", killSwitch).put("dns", dns.name());
    }

    static RoutePolicy fromJson(JSONObject json) throws JSONException {
        var rules = new ArrayList<Rule>();
        JSONArray data = json.getJSONArray("rules");
        for (int i = 0; i < data.length(); i++) {
            JSONObject rule = data.getJSONObject(i);
            Kind kind = rule.has("kind") ? Kind.valueOf(rule.getString("kind"))
                : rule.getBoolean("zone") ? Kind.ZONE : Kind.DOMAIN;
            rules.add(new Rule(kind, rule.getString("value"), Action.valueOf(rule.getString("action")),
                rule.optBoolean("enabled", true)));
        }
        if (json.optBoolean("lanDirect", false) && rules.stream().noneMatch(rule -> rule.kind == Kind.LAN)) {
            rules.add(new Rule(Kind.LAN, "", Action.DIRECT, true));
        }
        var services = new EnumMap<Service, Action>(Service.class);
        var overrides = json.optJSONObject("services");
        for (Service service : Service.values()) {
            if (overrides != null && overrides.has(service.name())) {
                services.put(service, Action.valueOf(overrides.getString(service.name())));
            }
        }
        return new RoutePolicy(rules, Action.valueOf(json.getString("fallback")),
            json.optBoolean("killSwitch", true), Dns.fromId(json.optString("dns")), services, Catalog.bundled());
    }
}

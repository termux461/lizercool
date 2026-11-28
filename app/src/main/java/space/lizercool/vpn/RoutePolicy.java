package space.lizercool.vpn;

import java.net.IDN;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.stream.Collectors;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

final class RoutePolicy {
    enum Action {
        DIRECT("Напрямую", "direct"), VPN("Через VPN", "vpn");
        final String label;
        final String tag;
        Action(String label, String tag) { this.label = label; this.tag = tag; }
    }

    record Rule(boolean zone, String value, Action action, boolean enabled) {
        Rule {
            value = normalizeRule(zone, value);
        }
        String display() { return zone ? "." + IDN.toUnicode(value) : IDN.toUnicode(value); }
    }

    final List<Rule> rules;
    final Action fallback;
    final boolean killSwitch;
    final boolean lanDirect;

    RoutePolicy(List<Rule> rules, Action fallback, boolean killSwitch, boolean lanDirect) {
        this.rules = Collections.unmodifiableList(new ArrayList<>(rules));
        this.fallback = fallback;
        this.killSwitch = killSwitch;
        this.lanDirect = lanDirect;
        var unique = new HashSet<String>();
        for (Rule rule : rules) {
            if (!unique.add(rule.zone + ":" + rule.value)) throw new IllegalArgumentException("Такое правило уже есть.");
        }
    }

    static RoutePolicy defaults() {
        return new RoutePolicy(Arrays.asList(new Rule(true, ".ru", Action.DIRECT, true),
            new Rule(true, ".com", Action.VPN, true)), Action.VPN, true, false);
    }

    static String normalizeRule(boolean zone, String input) {
        String value = input.trim();
        if (zone && value.startsWith(".")) value = value.substring(1);
        value = domain(value);
        if (!zone && !value.contains(".")) throw new IllegalArgumentException("Введите полный домен, например example.com.");
        return value;
    }

    private static String domain(String input) {
        String value = input.trim().replace('。', '.').replace('．', '.').replace('｡', '.');
        if (value.endsWith(".")) value = value.substring(0, value.length() - 1);
        if (value.isEmpty() || value.startsWith(".") || value.matches("[0-9.]+")) {
            throw new IllegalArgumentException("Введите домен, например example.com.");
        }
        try {
            value = IDN.toASCII(value, IDN.USE_STD3_ASCII_RULES).toLowerCase(Locale.ROOT);
            if (value.length() <= 253) return value;
        } catch (IllegalArgumentException ignored) {}
        throw new IllegalArgumentException("Введите корректный домен, например example.com.");
    }

    private List<Rule> ordered() {
        return rules.stream().filter(Rule::enabled).sorted(Comparator
            .comparing(Rule::zone).thenComparing(Comparator.comparingInt((Rule r) -> r.value.length()).reversed()))
            .collect(Collectors.toList());
    }

    JSONArray xrayRules() throws JSONException {
        JSONArray rows = new JSONArray();
        for (Rule rule : ordered()) {
            rows.put(new JSONObject().put("type", "field")
                .put("domain", new JSONArray().put((rule.zone ? "domain:" : "full:") + rule.value))
                .put("outboundTag", rule.action.tag));
        }
        if (lanDirect) {
            var networks = new JSONArray().put("10.0.0.0/8").put("172.16.0.0/12").put("192.168.0.0/16")
                .put("169.254.0.0/16").put("fc00::/7").put("fe80::/10");
            rows.put(new JSONObject().put("type", "field").put("ip", networks).put("outboundTag", Action.DIRECT.tag));
        }
        return rows.put(new JSONObject().put("type", "field").put("network", "tcp,udp").put("outboundTag", fallback.tag));
    }

    JSONObject toJson() throws JSONException {
        JSONArray data = new JSONArray();
        for (Rule rule : rules) data.put(new JSONObject().put("zone", rule.zone).put("value", rule.value)
            .put("action", rule.action.name()).put("enabled", rule.enabled));
        return new JSONObject().put("rules", data).put("fallback", fallback.name())
            .put("killSwitch", killSwitch).put("lanDirect", lanDirect);
    }

    static RoutePolicy fromJson(JSONObject json) throws JSONException {
        var rules = new ArrayList<Rule>();
        JSONArray data = json.getJSONArray("rules");
        for (int i = 0; i < data.length(); i++) {
            JSONObject rule = data.getJSONObject(i);
            rules.add(new Rule(rule.getBoolean("zone"), rule.getString("value"),
                Action.valueOf(rule.getString("action")), rule.optBoolean("enabled", true)));
        }
        return new RoutePolicy(rules, Action.valueOf(json.getString("fallback")), json.optBoolean("killSwitch", true),
            json.optBoolean("lanDirect", false));
    }
}

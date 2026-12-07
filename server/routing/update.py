"""Build the registration site's Android routing catalog from IPList Russia."""
import argparse
import fcntl
import json
import ipaddress
import os
from pathlib import Path
import re
import tempfile
from urllib.request import urlopen

SOURCE = "https://russia.iplist.opencck.org/?format=json&data=domains"
PRIMARY = dict(YANDEX="yandex.ru", WILDBERRIES="wb.ru", OZON="ozon.ru", RUSTORE="rustore.ru",
               MAX="max.ru", VK="vk.com", AVITO="avito.ru", GIS="2gis.ru", GOSUSLUGI="gosuslugi.ru")
# Keep these reviewed roots in sync with Android's RoutePolicy.Catalog.
GENERAL_ROOTS = {"api.cdek.shopping", "detmir.st", "habr.com", "habrastorage.org", "onepricecoffee.com", "x5static.net"}
SERVICE_ROOTS = {
    "YANDEX": {"kinopoisk.ru", "yandex.com", "yastatic-net.ru"},
    "WILDBERRIES": {"paywb.com"},
    "OZON": {"ozon.market", "ozon.travel"},
    "VK": {"cdn-vk.ru", "vkmessenger.com", "vkvideo.ru"},
    "GOSUSLUGI": {"gu-st.ru"},
}
MIN_PORTALS = 70
LABEL = re.compile(r"[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?")


def hostname(token):
    if not isinstance(token, str):
        raise ValueError("Expected a domain string")
    name, port, number = token.strip().lower().partition(":")
    if port and not (number.isascii() and number.isdigit() and 1 <= int(number) <= 65535):
        raise ValueError("Invalid domain port")
    name = name.removesuffix(".").encode("idna").decode()
    labels = name.split(".")
    if (len(name) > 253 or len(labels) < 2 or not all(LABEL.fullmatch(part) for part in labels)
            or not re.fullmatch(r"[a-z]{2,63}|xn--[a-z0-9-]+", labels[-1])):
        raise ValueError("Invalid domain in IPList")
    return name


def suffixes(host):
    parts = host.split(".")
    return [".".join(parts[i:]) for i in range(len(parts) - 1)]


def compact(hosts):
    return sorted(host for host in hosts if hosts.isdisjoint(suffixes(host)[1:]))


def build(source, seed):
    if not isinstance(source, dict) or not set(PRIMARY.values()) <= source.keys():
        raise ValueError("Incomplete IPList response")
    profiles = {service: set(hosts) for service, hosts in seed.items()}
    trusted = {service: hosts | SERVICE_ROOTS.get(service, set()) for service, hosts in profiles.items()}
    mapping = {portal: key for key, portal in PRIMARY.items()}
    mapping["dzen.ru"] = "YANDEX"
    extra = set()
    for portal, tokens in source.items():
        if not isinstance(tokens, list) or not tokens:
            raise ValueError("Empty portal: " + portal)
        service = mapping.get(portal) or {"yandex": "YANDEX", "vk": "VK"}.get(portal.partition("@")[0])
        for token in tokens:
            host = hostname(token)
            ancestors = suffixes(host)
            if service and not trusted[service].isdisjoint(ancestors):
                profiles[service].add(host)
            if not GENERAL_ROOTS.isdisjoint(ancestors):
                extra.add(host)
    return {"schema": 1, "services": seed,
            "serviceDomains": {k: sorted(set(compact(v)) - set(seed[k])) for k, v in profiles.items()},
            "domains": compact(extra)}


def read_json(path):
    return json.loads(path.read_bytes()) if path.exists() else {}


def atomic_json(path, value):
    body = json.dumps(value, separators=(",", ":")).encode()
    with tempfile.NamedTemporaryFile(dir=path.parent, delete=False) as temp:
        try:
            temp.write(body)
            temp.flush()
            os.fsync(temp.fileno())
            os.chmod(temp.name, 0o644)
            os.replace(temp.name, path)
            fd = os.open(path.parent, os.O_DIRECTORY)
            try:
                os.fsync(fd)
            finally:
                os.close(fd)
        finally:
            Path(temp.name).unlink(missing_ok=True)


DENIED_DIRECT_CIDRS = tuple(ipaddress.ip_network(cidr) for cidr in (
    "0.0.0.0/8",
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
    "2a02:6b8:0:1::feed:a11/128",
))


def reviewed_cidrs(values):
    """Only explicitly reviewed, globally routed, dedicated service prefixes."""
    if not isinstance(values, list) or len(values) > 1024:
        raise ValueError("Invalid direct CIDR list")
    result = set()
    for value in values:
        if not isinstance(value, str) or "/" not in value:
            raise ValueError("CIDR prefix required")
        network = ipaddress.ip_network(value, strict=True)
        if (network.prefixlen < (16 if network.version == 4 else 32)
                or not network.is_global or network.is_multicast
                or not network.network_address.is_global or not network.broadcast_address.is_global
                or (network.version == 6 and not network.subnet_of(ipaddress.ip_network("2000::/3")))
                or any(network.version == denied.version and network.overlaps(denied)
                       for denied in DENIED_DIRECT_CIDRS)):
            raise ValueError("Unsafe direct CIDR: " + value)
        result.add(str(network))
    return sorted(result)


PUBLIC_DNS_DOMAINS = {"dns.google", "cloudflare-dns.com", "one.one.one.one", "dns.quad9.net", "quad9.net", "dns.adguard.com", "adguard-dns.com", "dns.nextdns.io", "nextdns.io", "dot.dns.yandex.net"}
PROVIDER_FIELDS = ("directDomains", "proxyDomains", "blockDomains")


def provider_domains(value):
    if not isinstance(value, list) or len(value) > 1024:
        raise ValueError("Invalid provider domain list")
    result = set()
    for host in value:
        if not isinstance(host, str) or hostname(host) != host:
            raise ValueError("Provider domains must be canonical ASCII FQDNs")
        result.add(host)
    return sorted(result)


def provider_routes(value):
    if not isinstance(value, dict) or set(value) - set(PROVIDER_FIELDS):
        raise ValueError("Invalid provider routes")
    result = {key: provider_domains(value.get(key, [])) for key in PROVIDER_FIELDS}
    for host in result["directDomains"]:
        for denied in PUBLIC_DNS_DOMAINS | set(result["proxyDomains"]) | set(result["blockDomains"]):
            if host == denied or host.endswith("." + denied) or denied.endswith("." + host):
                raise ValueError("Conflicting or public DNS direct domain")
    return result


def validate_catalog(catalog):
    """Reject documents the Android schema cannot consume."""
    if (not isinstance(catalog, dict) or type(catalog.get("schema")) is not int
            or catalog["schema"] != 1 or type(catalog.get("revision")) is not int
            or not 1 <= catalog["revision"] <= 2147483647):
        raise ValueError("Invalid catalog version")

    def hosts(values, minimum, maximum):
        if not isinstance(values, list) or not minimum <= len(values) <= maximum:
            raise ValueError("Invalid catalog domain list")
        for host in values:
            if not isinstance(host, str) or hostname(host) != host:
                raise ValueError("Invalid canonical catalog domain")
        return values

    services = catalog.get("services")
    if not isinstance(services, dict) or set(services) != set(PRIMARY):
        raise ValueError("Incomplete service catalog")
    extra = catalog.get("serviceDomains", {key: [] for key in PRIMARY})
    if not isinstance(extra, dict) or set(extra) != set(PRIMARY):
        raise ValueError("Incomplete extended service catalog")
    owners = {}
    for service in PRIMARY:
        for host in hosts(services[service], 1, 64) + hosts(extra[service], 0, 512):
            if host in owners:
                raise ValueError("Duplicate service domain")
            owners[host] = service
    for host, service in owners.items():
        if any(parent in owners and owners[parent] != service for parent in suffixes(host)[1:]):
            raise ValueError("Overlapping service domains")
    hosts(catalog.get("domains", []), 0, 2048)
    reviewed_cidrs(catalog.get("directCidrs", []))
    provider_routes({key: catalog.get(key, []) for key in PROVIDER_FIELDS})
    if len(json.dumps(catalog, separators=(",", ":")).encode()) > 65536:
        raise ValueError("Catalog exceeds Android size limit")
    return catalog


def load_catalog_snapshot(path):
    """Return a valid snapshot, or None. Never silently use corrupt rules."""
    try:
        if not path.exists():
            return None
        return validate_catalog(read_json(path))
    except (ValueError, TypeError, OSError, RecursionError):
        return None


def update(output, revision_floor=0, allow_route_removal=False, direct_cidrs=None, routes=None):
    seed = read_json(Path(__file__).with_name("seed.json"))["services"]
    state_path = output.with_suffix(".state.json")
    with output.with_suffix(".lock").open("a") as lock:
        fcntl.flock(lock, fcntl.LOCK_EX)
        published = load_catalog_snapshot(output)
        state = {}
        saved = None
        if state_path.exists():
            try:
                candidate = read_json(state_path)
                if not isinstance(candidate, dict):
                    raise ValueError("Invalid state")
                saved = validate_catalog(candidate.get("catalog"))
                if any(type(candidate.get(key)) is not int or candidate[key] < 0 for key in ("portals", "entries")):
                    raise ValueError("Invalid state counters")
                state = candidate
            except (ValueError, TypeError, OSError, RecursionError):
                # Recover from the published catalog, not from untrusted or
                # truncated state. Preserve all previously published routes.
                saved = None
        if published is None and saved is None and (output.exists() or state_path.exists()):
            raise ValueError("No valid catalog snapshot; restore backup before updating")
        if published is not None and saved is not None and published["revision"] == saved["revision"] and published != saved:
            raise ValueError("Conflicting catalog snapshots at same revision")
        previous = published or {}
        if saved is not None and saved["revision"] > previous.get("revision", 0):
            previous = saved
            atomic_json(output, previous)
        if state_path.exists() and not state:
            # The previous feed counters cannot be reconstructed from a
            # compact catalog. Keep coverage checks and MIN_PORTALS active.
            print("Warning: recovered catalog from published snapshot; rebuilding feed counters", file=__import__("sys").stderr)

        with urlopen(SOURCE, timeout=30) as response:
            raw = response.read(8 * 1024 * 1024 + 1)
        if len(raw) > 8 * 1024 * 1024:
            raise ValueError("Oversized IPList response")
        source = json.loads(raw)
        catalog = build(source, seed)
        # Keep the previous reviewed list if no explicit replacement was supplied.
        catalog["directCidrs"] = reviewed_cidrs(previous.get("directCidrs", []) if direct_cidrs is None
            else json.loads(direct_cidrs.read_text(encoding="utf-8")))
        catalog.update(provider_routes({key: previous.get(key, []) for key in PROVIDER_FIELDS}
            if routes is None else json.loads(routes.read_text(encoding="utf-8"))))
        portals = len(source)
        entries = sum(map(len, source.values()))
        if (portals < MIN_PORTALS or portals * 4 < state.get("portals", 0) * 3
                or entries * 4 < state.get("entries", 0) * 3):
            raise ValueError("IPList feed shrank unexpectedly")

        if previous and not allow_route_removal:
            groups = {"domains": catalog["domains"], **catalog["serviceDomains"]}
            old_groups = {"domains": previous.get("domains", []), **previous.get("serviceDomains", {})}
            for group, old in old_groups.items():
                roots = set(groups.get(group, [])) | set(seed.get(group, []))
                retained = sum(not roots.isdisjoint(suffixes(host)) for host in old)
                if old and retained * 4 < len(old) * 3:
                    raise ValueError("Published routing coverage shrank: " + group)

        revision = previous.get("revision", 0)
        unchanged = revision > revision_floor and all(previous.get(k) == v for k, v in catalog.items())
        if unchanged:
            catalog = previous
        else:
            catalog["revision"] = max(revision, revision_floor) + 1
        body = json.dumps(catalog, separators=(",", ":")).encode()
        if (catalog["revision"] > 2147483647 or len(body) > 65536 or len(catalog["domains"]) > 2048
                or any(len(v) > 512 for v in catalog["serviceDomains"].values())):
            raise ValueError("Android catalog limit exceeded")
        validate_catalog(catalog)
        next_state = {"catalog": catalog, "portals": max(portals, state.get("portals", 0)),
                      "entries": max(entries, state.get("entries", 0))}
        if next_state != state:
            atomic_json(state_path, next_state)
        if not unchanged:
            atomic_json(output, catalog)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("output", type=Path)
    parser.add_argument("--revision-floor", type=int, default=0, help="Last published revision if restoring without backups")
    parser.add_argument("--allow-route-removal", action="store_true", help="Approve a reviewed reduction of published routes")
    parser.add_argument("--direct-cidrs", type=Path, help="JSON array of manually reviewed dedicated Russian service CIDRs")
    parser.add_argument("--routes", type=Path, help="Reviewed JSON object with directDomains, proxyDomains and blockDomains")
    args = parser.parse_args()
    update(args.output, args.revision_floor, args.allow_route_removal, args.direct_cidrs, args.routes)

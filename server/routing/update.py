"""Build the registration site's Android routing catalog from IPList Russia."""
import argparse
import fcntl
import json
import os
from pathlib import Path
import re
import tempfile
from urllib.request import urlopen

SOURCE = "https://russia.iplist.opencck.org/?format=json&data=domains"
PRIMARY = dict(YANDEX="yandex.ru", WILDBERRIES="wb.ru", OZON="ozon.ru", RUSTORE="rustore.ru",
               MAX="max.ru", VK="vk.com", AVITO="avito.ru", GIS="2gis.ru", GOSUSLUGI="gosuslugi.ru")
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
    owners = {host: group for group, hosts in seed.items() for host in hosts}
    profiles = {key: set(values) for key, values in seed.items()}
    mapping = {portal: key for key, portal in PRIMARY.items()}
    mapping["dzen.ru"] = "YANDEX"
    all_hosts = set()
    candidates = {}
    for portal, tokens in source.items():
        if not isinstance(tokens, list) or not tokens:
            raise ValueError("Empty portal: " + portal)
        service = mapping.get(portal) or {"yandex": "YANDEX", "vk": "VK"}.get(portal.partition("@")[0])
        for token in tokens:
            host = hostname(token)
            all_hosts.add(host)
            if service:
                candidates.setdefault(host, set()).add(service)
    for host in sorted(candidates, key=lambda h: (h.count("."), h)):
        if any(parent in owners for parent in suffixes(host)):
            continue
        groups = candidates[host]
        if len(groups) == 1 and not any(root.endswith("." + host) for root in owners):
            group = next(iter(groups))
            owners[host] = group
            profiles[group].add(host)
    extra = {host for host in all_hosts if not any(parent in owners for parent in suffixes(host))}
    return {"schema": 1, "services": seed,
            "serviceDomains": {k: compact(v - set(seed[k])) for k, v in profiles.items()},
            "domains": compact(extra)}


def update(output):
    seed = json.loads(Path(__file__).with_name("seed.json").read_text())["services"]
    with output.with_suffix(".lock").open("a") as lock:
        fcntl.flock(lock, fcntl.LOCK_EX)
        with urlopen(SOURCE, timeout=30) as response:
            raw = response.read(8 * 1024 * 1024 + 1)
        if len(raw) > 8 * 1024 * 1024:
            raise ValueError("Oversized IPList response")
        catalog = build(json.loads(raw), seed)
        previous = json.loads(output.read_bytes()) if output.exists() else {}
        if previous and all(previous.get(k) == v for k, v in catalog.items()):
            return
        revision = previous.get("revision", 0) + 1
        body = json.dumps(dict(catalog, revision=revision), separators=(",", ":")).encode()
        if (revision > 2147483647 or len(body) > 65536 or len(catalog["domains"]) > 2048
                or any(len(v) > 512 for v in catalog["serviceDomains"].values())):
            raise ValueError("Android catalog limit exceeded")
        with tempfile.NamedTemporaryFile(dir=output.parent, delete=False) as temp:
            try:
                temp.write(body)
                temp.flush()
                os.fsync(temp.fileno())
                os.chmod(temp.name, 0o644)
                os.replace(temp.name, output)
            finally:
                Path(temp.name).unlink(missing_ok=True)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("output", type=Path)
    update(parser.parse_args().output)

#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
mkdir "$work/configs"
./tools/test-json.sh "$work/configs"
# Pinned native core matching the current Android libXray release.
curl --fail --silent --show-error --location --retry 2 --proto '=https' --proto-redir '=https' \
  'https://github.com/XTLS/Xray-core/releases/download/v26.11.9/Xray-linux-64.zip' -o "$work/xray.zip"
printf '%s  %s\n' b651f7e1d9966ee2c1b1ee1bf8b52c72771824d3065dce96bbc8bcc19ed95f82 "$work/xray.zip" | sha256sum -c -
unzip -p "$work/xray.zip" xray > "$work/xray"
chmod 700 "$work/xray"
"$work/xray" version
# A Linux host has no Android VpnService-owned fd. Replace only that inbound
# with a loopback SOCKS listener of the same tag. Keep DNS, routing and outbounds.
python3 - "$work/configs" <<'PY'
import json, pathlib, sys
root = pathlib.Path(sys.argv[1])
for path in sorted([*root.glob("provider-*.json"), *root.glob("hysteria-*.json")]):
    config = json.loads(path.read_text())
    config.pop("env", None)
    config["inbounds"] = [
        {"tag": inbound["tag"], "protocol": "socks", "listen": "127.0.0.1", "port": 18082,
         "sniffing": inbound.get("sniffing", {}),
         "settings": {"auth": "noauth", "udp": True}}
        if inbound["protocol"] == "tun" else inbound
        for inbound in config["inbounds"]
    ]
    path.write_text(json.dumps(config))
PY
for config in "$work"/configs/{provider,hysteria}-*.json; do
  printf 'Native Xray validation: %s\n' "$(basename "$config")"
  "$work/xray" run -test -config "$config"
done

python3 tools/test-native-routing.py "$work/xray" "$work/configs"

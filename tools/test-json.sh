#!/usr/bin/env bash
set -euo pipefail

android_dir="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cache="${LIZERCOOL_AUDIT_CACHE:-$HOME/.cache/lizercool-android}"
mkdir -p "$cache"
work="$(mktemp -d)"
trap 'rm -rf "$work"' EXIT
test_json="$cache/json.jar"
verify_json() {
  printf '%s  %s\n' 3cf6cd6892e32e2b4c1c39e0f52f5248a2f5b37646fdfbb79a66b46b618414ed "$1" | sha256sum -c -
}
if [[ ! -f "$test_json" ]]; then
  jar_path="org/json/json/20240303/json-20240303.jar"
  for base in https://repo.maven.apache.org/maven2 https://maven-central.storage-download.googleapis.com/maven2; do
    if curl -fsSL --proto '=https' --proto-redir '=https' --connect-timeout 8 --max-time 30 --retry 1 \
      "$base/$jar_path" -o "$work/json.jar" && verify_json "$work/json.jar"; then
      mv "$work/json.jar" "$test_json"
      break
    fi
  done
  if [[ ! -f "$test_json" ]]; then
    printf 'Could not download the pinned org.json test JAR.\n' >&2
    exit 1
  fi
fi
verify_json "$test_json"
aar="$android_dir/app/libs/libXray.aar"
if [[ ! -f "$aar" ]]; then "$android_dir/tools/fetch-xray.sh"; fi
"$android_dir/tools/fetch-xray.sh" --verify
unzip -p "$aar" classes.jar > "$work/libxray.jar"
src="$android_dir/app/src/main/java/space/lizercool/vpn"
cp="$test_json:$work/libxray.jar"
javac --release 17 -encoding UTF-8 -cp "$cp" -d "$work" "$src/RoutePolicy.java" "$src/Xray.java" "$src/ServerFavorites.java" "$src/PingEndpoint.java" "$android_dir/tests/SubscriptionAudit.java"
java -cp "$work:$cp" space.lizercool.vpn.SubscriptionAudit "$@"
javac --release 17 -encoding UTF-8 -cp "$test_json" -d "$work" \
  "$src/GitHubUpdates.java" "$src/UpdateSchedule.java" "$android_dir/tests/UpdateAudit.java"
java -cp "$work:$test_json" space.lizercool.vpn.UpdateAudit

sdk="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}"
if [[ -n "$sdk" ]]; then
  platform="$sdk/platforms/android-35/android.jar"
  javac --release 17 -encoding UTF-8 -cp "$work:$cp:$platform" -d "$work" \
    "$src/AccessLease.java" "$src/LizercoolApi.java" "$src/ProxyGet.java" "$src/SessionStore.java" "$src/SubscriptionCheck.java" "$src/VpnLog.java" "$android_dir/tests/ApiAudit.java"
  java -cp "$work:$cp:$platform" space.lizercool.vpn.ApiAudit "$work"
fi

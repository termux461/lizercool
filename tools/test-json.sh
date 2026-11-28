#!/usr/bin/env bash
set -euo pipefail

android_dir="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cache="${LIZERCOOL_AUDIT_CACHE:-$HOME/.cache/lizercool-android}"
mkdir -p "$cache"
work="$(mktemp -d)"
trap 'rm -rf "$work"' EXIT
test_json="$cache/json.jar"
if [[ ! -f "$test_json" ]]; then
  curl -fsSL --retry 2 https://repo.maven.apache.org/maven2/org/json/json/20240303/json-20240303.jar -o "$work/json.jar"
  mv "$work/json.jar" "$test_json"
fi
printf '%s  %s\n' 3cf6cd6892e32e2b4c1c39e0f52f5248a2f5b37646fdfbb79a66b46b618414ed "$test_json" | sha256sum -c -
aar="$android_dir/app/libs/libXray.aar"
if [[ ! -f "$aar" ]]; then "$android_dir/tools/fetch-xray.sh"; fi
"$android_dir/tools/fetch-xray.sh" --verify
unzip -p "$aar" classes.jar > "$work/libxray.jar"
src="$android_dir/app/src/main/java/space/lizercool/vpn"
cp="$test_json:$work/libxray.jar"
javac --release 17 -encoding UTF-8 -cp "$cp" -d "$work" "$src/RoutePolicy.java" "$src/Xray.java" "$android_dir/tests/SubscriptionAudit.java"
java -cp "$work:$cp" space.lizercool.vpn.SubscriptionAudit "$@"
javac --release 17 -encoding UTF-8 -cp "$test_json" -d "$work" \
  "$src/GitHubUpdates.java" "$src/UpdateSchedule.java" "$android_dir/tests/UpdateAudit.java"
java -cp "$work:$test_json" space.lizercool.vpn.UpdateAudit

sdk="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}"
if [[ -n "$sdk" ]]; then
  platform="$sdk/platforms/android-35/android.jar"
  javac --release 17 -encoding UTF-8 -cp "$work:$cp:$platform" -d "$work" \
    "$src/AccessLease.java" "$src/LizercoolApi.java" "$src/ProxyGet.java" "$src/SessionStore.java" "$src/SubscriptionCheck.java" "$android_dir/tests/ApiAudit.java"
  java -cp "$work:$cp:$platform" space.lizercool.vpn.ApiAudit
fi

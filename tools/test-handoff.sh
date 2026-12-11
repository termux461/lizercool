#!/usr/bin/env bash
set -euo pipefail

android_dir="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
work="$(mktemp -d)"
trap 'rm -rf "$work"' EXIT
javac --release 17 -d "$work" \
  "$android_dir/app/src/main/java/space/lizercool/vpn/CellularRetry.java" \
  "$android_dir/app/src/main/java/space/lizercool/vpn/NetworkHandoff.java" \
  "$android_dir/app/src/main/java/space/lizercool/vpn/TunnelDnsProbe.java" \
  "$android_dir/app/src/main/java/space/lizercool/vpn/HomeControls.java" \
  "$android_dir/app/src/main/java/space/lizercool/vpn/SubscriptionSchedule.java" \
  "$android_dir/app/src/main/java/space/lizercool/vpn/ProxyGet.java" \
  "$android_dir/tests/HomeControlsAudit.java" \
  "$android_dir/tests/TunnelDnsAudit.java" \
  "$android_dir/tests/SubscriptionScheduleAudit.java" \
  "$android_dir/tests/ProxyStartupAudit.java" \
  "$android_dir/tests/NetworkHandoffAudit.java"
java -cp "$work" space.lizercool.vpn.NetworkHandoffAudit
java -cp "$work" space.lizercool.vpn.TunnelDnsAudit
java -cp "$work" space.lizercool.vpn.HomeControlsAudit
java -cp "$work" space.lizercool.vpn.SubscriptionScheduleAudit
java -cp "$work" space.lizercool.vpn.ProxyStartupAudit

#!/usr/bin/env bash
set -euo pipefail

android_dir="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
aar="$android_dir/app/libs/libXray.aar"
property() { awk -F= -v key="$1" '$1==key {print $2}' "$android_dir/xray.properties"; }
aar_checksum="$(property aarSha256)"
if [[ "${1:-}" == --verify ]]; then
  printf '%s  %s\n' "$aar_checksum" "$aar" | sha256sum -c -
  exit
fi
dist="$(mktemp -d)"
trap 'rm -rf "$dist"' EXIT
archive="$dist/libxray-android.zip"
release="$(property release)"
checksum="$(property zipSha256)"

curl --fail --show-error --silent --location --retry 2 \
  "https://github.com/XTLS/libXray/releases/download/$release/libxray-android.zip" -o "$archive"
printf '%s  %s\n' "$checksum" "$archive" | sha256sum -c -
unzip -p "$archive" libxray-android/libXray.aar > "$dist/libXray.aar"
printf '%s  %s\n' "$aar_checksum" "$dist/libXray.aar" | sha256sum -c -
mkdir -p "$android_dir/app/libs"
mv "$dist/libXray.aar" "$aar"

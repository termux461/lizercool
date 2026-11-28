#!/usr/bin/env bash
set -euo pipefail

android_dir="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
mode="${1:?Specify debug or release}"
shift
case "$mode" in
  debug) flags=(--debug-mode) ;;
  release) flags=() ;;
  *) printf 'Unknown build mode: %s\n' "$mode" >&2; exit 2 ;;
esac
abi=""
if [[ $# -ne 0 ]]; then
  if [[ "$mode" != release || $# -ne 2 || "$1" != --abi ]]; then
    printf 'Usage: build-release.sh [--abi armeabi-v7a|arm64-v8a|x86|x86_64]\n' >&2
    exit 2
  fi
  case "$2" in
    armeabi-v7a|arm64-v8a|x86|x86_64) abi="$2" ;;
    *) printf 'Unsupported Android ABI: %s\n' "$2" >&2; exit 2 ;;
  esac
fi
abi_suffix="${abi:+-$abi}"
sdk="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}"
if [[ -z "$sdk" ]]; then
  printf 'Set ANDROID_HOME to an Android SDK with Android 35 and build-tools 35.0.0.\n' >&2
  exit 1
fi
tools="$sdk/build-tools/35.0.0"
platform="$sdk/platforms/android-35/android.jar"
app="$android_dir/app/src/main"
aar="$android_dir/app/libs/libXray.aar"
out="$android_dir/app/build/outputs/apk/$mode"
version_code="$(awk -F= '$1=="versionCode" {print $2}' "$android_dir/version.properties")"
version_name="$(awk -F= '$1=="versionName" {print $2}' "$android_dir/version.properties")"
[[ "$version_code" =~ ^[1-9][0-9]*$ && "$version_name" =~ ^[0-9]+([.][0-9]+)+$ ]]
work="$(mktemp -d)"
trap 'rm -rf "$work"' EXIT
if [[ ! -r "$aar" ]]; then "$android_dir/tools/fetch-xray.sh"; fi
"$android_dir/tools/fetch-xray.sh" --verify
mkdir -p "$work"/{compiled,generated,classes,dex} "$out"
unzip -p "$aar" classes.jar > "$work/libxray.jar"
sed 's/<manifest /<manifest package="space.lizercool.vpn" /' "$app/AndroidManifest.xml" > "$work/AndroidManifest.xml"

"$tools/aapt2" compile --dir "$app/res" -o "$work/resources.zip"
"$tools/aapt2" link --manifest "$work/AndroidManifest.xml" \
  --rename-manifest-package space.lizercool.vpn --custom-package space.lizercool.vpn \
  --min-sdk-version 26 --target-sdk-version 35 --version-code "$version_code" --version-name "$version_name" \
  "${flags[@]}" -I "$platform" --auto-add-overlay -R "$work/resources.zip" --java "$work/generated" -o "$work/raw.apk"
mapfile -t sources < <(find "$app/java" "$work/generated" -name '*.java' -print)
javac --release 17 -encoding UTF-8 -classpath "$platform:$work/libxray.jar" -d "$work/classes" "${sources[@]}"
jar --create --file "$work/app.jar" -C "$work/classes" .
"$tools/d8" --min-api 26 --lib "$platform" --output "$work/dex" "$work/app.jar" "$work/libxray.jar"
python3 - "$work/raw.apk" "$work/dex" "$aar" "$android_dir" "$abi" <<'PY'
from pathlib import Path
from sys import argv
from zipfile import ZipFile, ZIP_STORED, ZIP_DEFLATED

raw, dex, aar, android = map(Path, argv[1:5])
abis = (argv[5],) if argv[5] else ('armeabi-v7a', 'arm64-v8a', 'x86', 'x86_64')
with ZipFile(raw, 'a', ZIP_DEFLATED) as apk, ZipFile(aar) as library:
    for code in sorted(dex.glob('classes*.dex')):
        apk.write(code, code.name)
    for abi in abis:
        apk.writestr('lib/' + abi + '/libgojni.so', library.read('jni/' + abi + '/libgojni.so'), ZIP_STORED)
    apk.write(android / 'THIRD_PARTY.md', 'assets/THIRD_PARTY.md')
    for license_file in sorted((android / 'licenses').glob('*.txt')):
        apk.write(license_file, 'assets/licenses/' + license_file.name)
PY

"$tools/zipalign" -f -P 16 4 "$work/raw.apk" "$work/aligned.apk"
if [[ "$mode" == debug ]]; then
  keystore="${LIZERCOOL_DEBUG_KEYSTORE:-$out/debug.keystore}"
  if [[ ! -f "$keystore" ]]; then
    keytool -genkeypair -storetype PKCS12 -keystore "$keystore" -storepass android \
      -keypass android -alias androiddebugkey -keyalg RSA -keysize 2048 -validity 10000 \
      -dname 'CN=Android Debug,O=Android,C=US' >/dev/null 2>&1
  fi
  output="$out/lizercool-debug.apk"
  "$tools/apksigner" sign --ks "$keystore" --ks-key-alias androiddebugkey \
    --ks-pass pass:android --key-pass pass:android --out "$output" "$work/aligned.apk"
elif [[ -n "${LIZERCOOL_RELEASE_KEYSTORE:-}" ]]; then
  : "${LIZERCOOL_RELEASE_STORE_PASSWORD:?Supply the release keystore password through the environment}"
  [[ -f "$LIZERCOOL_RELEASE_KEYSTORE" ]]
  release_alias="${LIZERCOOL_RELEASE_KEY_ALIAS:-}"
  if [[ "$release_alias" == androiddebugkey ]]; then
    printf 'The debug key cannot sign a release.\n' >&2
    exit 2
  fi
  signer_options=()
  if [[ -n "$release_alias" ]]; then
    signer_options+=(--ks-key-alias "$release_alias")
  fi
  if [[ -n "${LIZERCOOL_RELEASE_KEY_PASSWORD:-}" ]]; then
    signer_options+=(--key-pass env:LIZERCOOL_RELEASE_KEY_PASSWORD)
  fi
  "$tools/apksigner" sign --ks "$LIZERCOOL_RELEASE_KEYSTORE" --ks-pass env:LIZERCOOL_RELEASE_STORE_PASSWORD \
    "${signer_options[@]}" --out "$work/signed.apk" "$work/aligned.apk"
  certificate="$("$tools/apksigner" verify --print-certs "$work/signed.apk")"
  if [[ "$certificate" == *'CN=Android Debug'* ]]; then
    printf 'An Android debug certificate cannot sign the release.\n' >&2
    exit 2
  fi
  output="$out/lizercool-release$abi_suffix.apk"
  cp "$work/signed.apk" "$output"
else
  output="$out/lizercool-release$abi_suffix-unsigned.apk"
  cp "$work/aligned.apk" "$output"
  printf '%s\n' "$output"
  exit 0
fi
"$tools/apksigner" verify "$output"
printf '%s\n' "$output"

#!/usr/bin/env bash
# This tree's x86_64 release build (R8), signed with a key made for this run, for the tests that drive a
# release build on an emulator (docs/TESTING.md, "Update test"). CI only.
#
#   tools/release_apks.sh OUT               OUT/new.apk
#   tools/release_apks.sh OUT --with-old    also OUT/old.apk, the published release people update from
#
# Android only updates an app when the signatures match, and the release key never leaves the release
# workflow. So both are signed with the throwaway key, which is deleted at the end.
set -euo pipefail

# The release people update from. Move it on after each release; the pre-release checks name it themselves
# (tools/prerelease.sh --previous).
FROM_TAG="${LOCUS_PRERELEASE_PREVIOUS:-v0.7.0}"
BUILD_TOOLS=36.1.0
REPO="${GITHUB_REPOSITORY:-springmusk026/locus}"

OUT="${1:?usage: tools/release_apks.sh OUT [--with-old]}"
WITH_OLD="${2:-}"
cd "$(dirname "$0")/.."
mkdir -p "$OUT"
OUT="$(cd "$OUT" && pwd)"
WORK="$(mktemp -d)"
trap 'rm -rf "$WORK"' EXIT

if [ "$WITH_OLD" = --with-old ]; then
  echo "The published release $FROM_TAG"
  APK="locus-$FROM_TAG-x86_64.apk"
  for FILE in "$APK" SHA256SUMS.txt; do
    curl -fsSL --retry 5 --retry-all-errors -o "$WORK/$FILE" "https://github.com/$REPO/releases/download/$FROM_TAG/$FILE"
  done
  (cd "$WORK" && grep -F "  $APK" SHA256SUMS.txt | sha256sum --check --strict)
  mv "$WORK/$APK" "$WORK/old.apk"
elif [ -n "$WITH_OLD" ]; then
  echo "Unknown argument: $WITH_OLD" >&2
  exit 2
fi

python3 tools/ci_gradle.py run --no-build-cache :app:assembleRelease -Plocus.abi=x86_64 -Plocus.unsigned=true
cp app/build/outputs/apk/release/app-x86_64-release-unsigned.apk "$WORK/new.apk"

APKSIGNER="$ANDROID_HOME/build-tools/$BUILD_TOOLS/apksigner"
if [ ! -x "$APKSIGNER" ]; then
  yes | "$ANDROID_HOME/cmdline-tools/latest/bin/sdkmanager" --install "build-tools;$BUILD_TOOLS" > /dev/null || true
fi
KS_PASS="$(openssl rand -hex 24)"
export KS_PASS
keytool -genkeypair -keystore "$WORK/throwaway.p12" -storetype PKCS12 -storepass:env KS_PASS -alias throwaway \
  -keyalg RSA -keysize 2048 -validity 30 -dname "CN=Locus throwaway key" > /dev/null
for APK in "$WORK"/*.apk; do
  "$APKSIGNER" sign --ks "$WORK/throwaway.p12" --ks-pass env:KS_PASS --ks-key-alias throwaway "$APK"
  mv "$APK" "$OUT/"
  echo "Signed $OUT/$(basename "$APK")"
done

#!/usr/bin/env bash
# Takes the README and store screenshots on a connected phone (docs/screenshots/README.md).
#
#   tools/store-screenshots.sh [play-dir]
#
# 1. Runs StoreScreenshotsTest (app/src/androidTest) on the phone in ANDROID_SERIAL: it installs Locus
#    Debug, seeds demo content (a scripted model, no keys) and saves each screen with screencap.
#    Locus Debug's data on that phone is wiped, as by every instrumentation test.
# 2. Pulls the shots, crops the status and navigation bars (their heights are read from the phone)
#    and writes docs/screenshots/<name>.png and the numbered F-Droid copies.
# 3. With play-dir, also writes Play Store JPEGs there: 24-bit, no alpha, padded at the sides with
#    the screen's own edge colour so the long side is at most twice the short side.
#
# Needs adb and ffmpeg. GRADLE overrides the Gradle command (default ./gradlew).
# SKIP_RUN=1 only pulls and crops what the last run left on the phone.
set -euo pipefail

cd "$(dirname "$0")/.."
: "${ANDROID_SERIAL:?Set ANDROID_SERIAL to the phone to use (adb devices)}"
export ANDROID_SERIAL
PLAY="${1:-}"
ADB="${ADB:-adb}"
SHOTS=/data/local/tmp/locus-shots
FASTLANE=fastlane/metadata/android/en-US/images/phoneScreenshots

# The set, in store order: <file name> (the test saves each under this name).
ORDER=(chat-code coding-agent needs-you subagents terminal browser-panel workspace model-picker connectors insights)

if [ -z "${SKIP_RUN:-}" ]; then
  "$ADB" shell rm -rf "$SHOTS"
  ${GRADLE:-./gradlew} :app:connectedDebugAndroidTest \
    -Pandroid.testInstrumentationRunnerArguments.class=dev.locus.screenshots.StoreScreenshotsTest \
    -Pandroid.testInstrumentationRunnerArguments.storeScreenshots=true || echo "Some screens failed; using what was taken." >&2
fi

TMP="$(mktemp -d)"
trap 'rm -rf "$TMP"' EXIT
"$ADB" pull "$SHOTS/." "$TMP/" >/dev/null

# Bar heights from the window manager's insets ("frame=[0,0][1220,122]" and "frame=[0,2664][1220,2712]").
insets="$("$ADB" shell dumpsys window | grep -m2 -E 'InsetsSource id=[0-9a-f]+ type=(statusBars|navigationBars) frame')"
TOP=$(echo "$insets" | grep statusBars | sed -E 's/.*frame=\[0,0\]\[[0-9]+,([0-9]+)\].*/\1/')
NAV_TOP=$(echo "$insets" | grep navigationBars | sed -E 's/.*frame=\[0,([0-9]+)\]\[[0-9]+,[0-9]+\].*/\1/')
echo "Cropping to rows $TOP..$NAV_TOP"

mkdir -p docs/screenshots "$FASTLANE"
rm -f "$FASTLANE"/*.png
n=0
for name in "${ORDER[@]}"; do
  n=$((n + 1))
  src="$TMP/$name.png"
  [ -f "$src" ] || { echo "Missing $name.png" >&2; continue; }
  out="docs/screenshots/$name.png"
  ffmpeg -loglevel error -y -i "$src" -vf "crop=iw:$((NAV_TOP - TOP)):0:$TOP,format=rgb24" "$out"
  cp "$out" "$FASTLANE/$(printf '%02d' "$n")-$name.png"
  if [ -n "$PLAY" ]; then
    mkdir -p "$PLAY"
    # The colour at the left edge, halfway down, pads both sides.
    edge=$(ffmpeg -loglevel error -i "$out" -vf "crop=1:1:0:ih/2" -f rawvideo -pix_fmt rgb24 - | xxd -p)
    ffmpeg -loglevel error -y -i "$out" \
      -vf "pad=w='max(iw,ceil(ih/2/2)*2)':h=ih:x=(ow-iw)/2:y=0:color=0x$edge,scale=-2:2160" \
      -q:v 2 -pix_fmt yuvj444p "$PLAY/$(printf '%02d' "$n")-$name.jpg"
  fi
done
echo "Wrote $n screenshots."

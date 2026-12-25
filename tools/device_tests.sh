#!/usr/bin/env bash
# Runs the instrumentation suite on the connected emulator and keeps its logcat (docs/TESTING.md, "CI").
# For CI, where the emulator is the only device; on a phone, use ./gradlew :app:connectedDebugAndroidTest.
set -uo pipefail
cd "$(dirname "$0")/.."

OUT=app/build/outputs/device-tests
mkdir -p "$OUT"

# The Android version the workflow asked for: an emulator set up wrong can still boot, as another one.
API=$(adb shell getprop ro.build.version.sdk | tr -d '\r')
echo "Emulator: API $API"
if [ -n "${LOCUS_EXPECT_API:-}" ] && [ "$API" != "$LOCUS_EXPECT_API" ]; then
  echo "::error::The emulator runs API $API, not $LOCUS_EXPECT_API."
  exit 1
fi

adb logcat -G 16M
adb logcat -b all -c
adb logcat -b all -v threadtime > "$OUT/logcat.txt" &
LOGCAT=$!

# Stopped before the job's own limit, so a hang still leaves its logcat and reports.
timeout 30m ./gradlew :app:connectedDebugAndroidTest
STATUS=$?

kill "$LOGCAT" 2>/dev/null
wait "$LOGCAT" 2>/dev/null

# The crashes, where they can be read without opening the whole log.
grep -E 'AndroidRuntime|FATAL EXCEPTION|libc    : Fatal|DEBUG   :|am_crash|am_proc_died' "$OUT/logcat.txt" > "$OUT/crashes.txt"
echo "--- Crashes in logcat ($OUT/crashes.txt) ---"
head -200 "$OUT/crashes.txt"

# A crash while the orchestrator lists the tests ends as "OK (0 tests)" and Gradle passes (#862), so the
# reports are compared with the source.
python3 tools/check_tests_ran.py device || STATUS=1
exit "$STATUS"

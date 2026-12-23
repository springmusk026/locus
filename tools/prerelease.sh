#!/usr/bin/env bash
# Runs every pre-release check against HEAD and prints one report (docs/design/prerelease.md, #871).
#
#   tools/prerelease.sh [--serial SERIAL] [--previous vX.Y.Z] [--skip-ci] [--ref BRANCH]
#                       [--resume RUN] [--reason ID=TEXT]... [--done ID=TEXT]... [--dry-run]
#
#   --serial SERIAL   also run the phone part on this phone (adb devices); without it that part is "not run"
#   --previous V      the last release, passed to the checks that update from it
#   --skip-ci         don't start the workflow; its checks are "not run"
#   --ref BRANCH      the branch holding .github/workflows/prerelease.yml (default main)
#   --resume RUN      report on an earlier workflow run (its number) instead of starting one
#   --reason ID=TEXT  go ahead without a failed or missing check, and why (at least 10 characters)
#   --done ID=TEXT    a person did this check, and what they saw (at least 10 characters)
#   --dry-run         print what it would do, and do nothing
#
# Needs a clean tree with HEAD pushed, gh signed in, and for the phone part adb and the Android SDK.
# It only reports: it never tags, publishes, merges, pushes or signs.
# Exit: 0 ready, 1 something failed, 3 nothing failed but not ready, 2 usage error.
set -euo pipefail
cd "$(dirname "$0")/.."
exec python3 tools/prerelease.py start "$@"

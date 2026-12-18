#!/usr/bin/env python3
"""Decides whether a pull request needs the dependency scan (.github/workflows/dependency-scan.yml).

The workflow's path filter starts it for any Gradle build file, but the scan reads only two things: what
the release APK ships (:app's releaseRuntimeClasspath) and gradle/verification-metadata.xml. Any new
artifact must be added to that metadata (dependency verification), which is under gradle/, so a change
there, to build-logic/, gradle.properties or the workflow always scans. A *.gradle.kts change can only
re-arrange artifacts already listed, and the gate skips the scan only when every changed line of it is
plainly test-only: a call of a test configuration (testImplementation, androidTestImplementation,
debugImplementation, kspTest…), a blank line or a comment. Anything else (a shipped dependency, a
multi-line declaration's argument, a resolution rule, a setting) scans. The weekly scan on main reads
everything anyway.

    gh api --paginate repos/OWNER/NAME/pulls/N/files | python3 tools/dependency_scan_gate.py

Reads the files API's JSON (one array per page, as --paginate prints them) on stdin and prints
`scan=true` or `scan=false`, then the reason, for $GITHUB_OUTPUT. When unsure it scans: no input, input
that isn't the files list, a file without a patch (the API omits it for large diffs), or 3000 files (the
API's limit, past which the list is incomplete).
"""

import json
import re
import sys

# Always scanned: the files the scan reads, the build logic, and this check's own workflow.
ALWAYS = re.compile(r"^(gradle/|build-logic/|gradle\.properties$|\.github/workflows/dependency-scan\.yml$|tools/dependency_scan_gate\.py$)")
BUILD_FILE = re.compile(r"\.gradle\.kts$")

# A call of a test-only configuration at the start of the line: `testImplementation(`, `"kspTest"(`…
TEST_ONLY = re.compile(r"""^\s*"?(test|androidTest|debug|kspTest|kspAndroidTest|testFixtures)\w*"?\s*\(""")
FILES_API_LIMIT = 3000


def _changed_lines(patch):
    for line in patch.splitlines():
        if line.startswith(("+++", "---")):
            continue
        if line.startswith(("+", "-")):
            yield line[1:]


def _harmless(line):
    text = line.strip()
    return not text or text.startswith(("//", "/*", "*")) or TEST_ONLY.match(line) is not None


def decide(files):
    """(scan, reason) for the PR's changed files (dicts with filename and, usually, patch)."""
    if not files:
        return True, "no changed files read (an API error?), so nothing can be ruled out"
    if len(files) >= FILES_API_LIMIT:
        return True, f"{len(files)} files: the API lists at most {FILES_API_LIMIT}, so the list may be incomplete"
    for f in files:
        if not isinstance(f, dict) or "filename" not in f:
            return True, "the input isn't the files API's list"
        name = f.get("filename", "")
        if ALWAYS.search(name):
            return True, f"{name} is read by the scan or decides it"
        if not BUILD_FILE.search(name):
            continue
        patch = f.get("patch")
        if patch is None:
            return True, f"{name}: no patch in the API's answer (a large diff), so it can't be read"
        for line in _changed_lines(patch):
            if not _harmless(line):
                return True, f"{name}: '{line.strip()}' may change what the release ships"
    return False, "only test-only dependency lines changed in build files"


def _read(stream):
    # --paginate prints one JSON array per page, back to back.
    text, files, decoder, i = stream.read(), [], json.JSONDecoder(), 0
    while i < len(text):
        if text[i].isspace():
            i += 1
            continue
        page, i = decoder.raw_decode(text, i)
        files += page if isinstance(page, list) else [page]
    return files


def main():
    scan, reason = decide(_read(sys.stdin))
    print(f"scan={'true' if scan else 'false'}")
    print(f"reason={reason}")
    return 0


if __name__ == "__main__":
    sys.exit(main())

#!/usr/bin/env python3
"""Fails unless the tests written in the source are the tests that ran.

A test run that finds nothing can still end green: for weeks the device-test job passed with 0 tests,
because the test orchestrator reports "OK (0 tests)" when the app crashes while it lists them (#862;
https://github.com/android/android-test/issues/1834). So after a job's tests, this counts the @Test
methods of every class in the source and compares them with the JUnit XML reports the run left.

  tools/check_tests_ran.py unit                 every module's JVM tests (./gradlew unitTests)
  tools/check_tests_ran.py unit --module store/play   one module's (repeatable)
  tools/check_tests_ran.py screenshots          the ScreenshotTest classes (recordRoborazziDebug)
  tools/check_tests_ran.py device               app/src/androidTest (connectedDebugAndroidTest)

It fails when a class's report is missing or has fewer tests than its source, and when a module ran
nothing but skipped tests. Device tests may not be skipped at all, except the classes in DEVICE_SKIPS.
Whether tests passed is Gradle's to say; this only checks that they ran. Needs only Python.
"""

import argparse
import os
import re
import sys
import xml.etree.ElementTree as ET
from collections import Counter

# Classes that may be skipped on a device, each with why.
DEVICE_SKIPS = {
    "dev.locus.screenshots.StoreScreenshotsTest": "takes the store pictures, only when asked to (docs/screenshots/README.md)",
}

# Modules only some builds include (settings.gradle.kts); named with --module by the job that runs them.
OPTIONAL_MODULES = {"store/play"}

PACKAGE = re.compile(r"^package\s+([\w.]+)", re.M)
# A top-level class and what follows its name, up to its body.
CLASS = re.compile(r"^(?:@\w+(?:\([^)\n]*\))?\s+)*(?:(?:internal|public|private|open|abstract|final)\s+)*class\s+(\w+)([^{]*)", re.M)
ABSTRACT = re.compile(r"\babstract\s+(?:\w+\s+)*class\s+\w+")
TEST = re.compile(r"^[ \t]*(?:@[\w.]+(?:\([^)\n]*\))?[ \t]+)*@Test(?![A-Za-z0-9_])", re.M)
SKIP_DIRS = {"build", ".git", ".gradle", "build-logic", "node_modules"}


def source_tests(module_dir, source_set):
    """{class: (tests, is a ScreenshotTest)} for the classes with @Test methods in a module's source set."""
    found = {}
    for folder, dirs, files in os.walk(os.path.join(module_dir, "src", source_set)):
        dirs.sort()
        for name in sorted(files):
            if not name.endswith(".kt"):
                continue
            with open(os.path.join(folder, name), encoding="utf-8") as f:
                text = f.read()
            package = PACKAGE.search(text)
            classes = list(CLASS.finditer(text))
            for i, match in enumerate(classes):
                end = classes[i + 1].start() if i + 1 < len(classes) else len(text)
                tests = len(TEST.findall(text, match.start(), end))
                if not tests or ABSTRACT.search(match.group(0)):
                    continue
                full = (package.group(1) + "." if package else "") + match.group(1)
                found[full] = (tests, bool(re.search(r"\bScreenshotTest\s*\(", match.group(2))))
    return found


def modules(root):
    """Every folder with a src/test, as a path from [root]."""
    result = []
    for folder, dirs, _ in os.walk(root):
        if os.path.isdir(os.path.join(folder, "src", "test")):
            result.append(os.path.relpath(folder, root).replace(os.sep, "/"))
        dirs[:] = sorted(d for d in dirs if d not in SKIP_DIRS and d != "src")
    return result


def reported_tests(folder):
    """(tests per class, skipped per class) from the JUnit XML files under [folder]."""
    ran, skipped = Counter(), Counter()
    for where, _, files in os.walk(folder):
        for name in files:
            if not (name.startswith("TEST-") and name.endswith(".xml")):
                continue
            for case in ET.parse(os.path.join(where, name)).getroot().iter("testcase"):
                cls = case.get("classname", "").split("$")[0]
                ran[cls] += 1
                if case.find("skipped") is not None:
                    skipped[cls] += 1
    return ran, skipped


def compare(label, expected, ran, skipped, allowed_skips=None):
    """The problems of one module. [allowed_skips]: None when any test may skip itself (JVM)."""
    problems = []
    for cls, tests in sorted(expected.items()):
        if ran[cls] < tests:
            problems.append(f"{label}: {cls} has {tests} tests in the source, {ran[cls]} in the report")
        elif allowed_skips is not None and skipped[cls] and cls not in allowed_skips:
            problems.append(f"{label}: {cls} skipped {skipped[cls]} of {ran[cls]} tests")
    if expected and sum(ran.values()) - sum(skipped.values()) <= 0:
        problems.append(f"{label}: no test ran")
    return problems


def check(root, mode, only=()):
    """(problems, tests that ran, tests skipped)."""
    problems, total, skips = [], 0, 0
    if mode == "device":
        names = ["app"]
    else:
        names = list(only) or [m for m in modules(root) if m not in OPTIONAL_MODULES]
    checked = 0
    for name in names:
        module = os.path.join(root, name)
        found = source_tests(module, "androidTest" if mode == "device" else "test")
        expected = {c: n for c, (n, shot) in found.items() if mode != "screenshots" or shot}
        if not expected:
            if only or mode == "device":
                problems.append(f"{name}: no tests in the source")
            continue
        checked += 1
        if mode == "device":
            reports = os.path.join(module, "build/outputs/androidTest-results")
        else:
            results = os.path.join(module, "build/test-results")
            reports = next((p for p in (os.path.join(results, t) for t in ("testDebugUnitTest", "test")) if os.path.isdir(p)), results)
        ran, skipped = reported_tests(reports)
        problems += compare(name, expected, ran, skipped, DEVICE_SKIPS if mode == "device" else None)
        total += sum(ran.values()) - sum(skipped.values())
        skips += sum(skipped.values())
    if not checked and not problems:
        problems.append("no module has tests to check")
    return problems, total, skips


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("mode", choices=["unit", "screenshots", "device"])
    parser.add_argument("--module", action="append", default=[], help="only this module, e.g. store/play")
    parser.add_argument("--root", default=os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
    args = parser.parse_args(argv)
    problems, total, skips = check(args.root, args.mode, args.module)
    for problem in problems:
        print(f"::error::{problem}")
    print(f"{args.mode}: {total} tests ran, {skips} skipped, {len(problems)} problems.")
    return 1 if problems else 0


if __name__ == "__main__":
    sys.exit(main())

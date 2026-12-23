#!/usr/bin/env python3
"""The phone part of the pre-release checks: the device suite in Locus Check on a real phone (#871).

  tools/prerelease_phone.py --serial SERIAL --out DIR --run-id RUN

Usually started by tools/prerelease.sh --serial SERIAL. It builds the debug app as "Locus Check"
(-Plocus.check=true: dev.locus.check, tests in dev.locus.check.test), installs both, runs each test
in its own process and writes DIR/phone-suite.json, in the format of tools/prerelease.py run.

The phone is the owner's, with the real Locus (dev.locus) and Locus Debug (dev.locus.debug) on it, so
(docs/design/prerelease.md, "Phone part"):
- Every command that changes the phone names its package through own(), which accepts only
  dev.locus.check and dev.locus.check.test, by exact match. There is no uninstall at all.
- The serial must be given; every adb call has -s SERIAL. ANDROID_SERIAL and "the only device" are
  never used.
- It refuses to start while Locus or Locus Debug is in front or has a foreground service (a run).
- It stops when any other app comes to the front, and on Ctrl-C.
- Tests the list leaves out (prerelease_checks.json, leave_out) are never started.
- At the end it clears Locus Check's data; the app stays installed.
Python 3.9, standard library only.
"""

import argparse
import json
import os
import re
import shutil
import subprocess
import sys
import threading
import time
import xml.etree.ElementTree as ET
from collections import Counter

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import check_tests_ran  # noqa: E402
import prerelease  # noqa: E402

ALLOWED = ("dev.locus.check", "dev.locus.check.test")
APP, TEST = ALLOWED
OWNERS = ("dev.locus", "dev.locus.debug")  # looked at, never touched
CHECK_ID = "phone-suite"
SYSTEM_FRONT = ("android", "com.android.systemui", "com.android.permissioncontroller",
                "com.google.android.permissioncontroller")
TEST_SECONDS = 5 * 60
UNREADABLE_LIMIT = 10
FRONT_SECONDS = 20  # the most one read of the front apps may take
SERIAL = re.compile(r"[A-Za-z0-9][A-Za-z0-9._:-]{0,63}")  # never starting with "-": adb would read an option
TEST_NAME = prerelease.TEST_NAME
RESUMED = re.compile(r"\b(?:topResumedActivity|mResumedActivity|ResumedActivity)\s*[=:]\s*ActivityRecord\{[^}]*?\s([A-Za-z0-9_.]+)/")
SERVICE = re.compile(r"[ \t]*\* ServiceRecord\{\S+\s+u\d+\s+([A-Za-z0-9_.]+)/")
RUNNER = re.compile(r"[A-Za-z_][A-Za-z0-9_]*(?:\.[A-Za-z_][A-Za-z0-9_]*)+")
APK_PATH = re.compile(r"/data/app/[A-Za-z0-9._~=+/-]+/base\.apk")
PROPS = ("ro.product.cpu.abi", "ro.product.model", "ro.build.version.release", "ro.build.id")
# What a token in a device shell string may hold: adb joins them with spaces for the phone's sh.
SHELL_TOKEN = re.compile(r"[A-Za-z0-9._#/=:~+-]+")


class Stop(Exception):
    """The run can't go on: why."""


class Refused(Stop):
    """Refused, to keep the owner's apps and data safe."""


def own(package):
    """The one place that decides which package a changing command may name: ours, by exact match."""
    if type(package) is str and package in ALLOWED:
        return package
    raise Refused(f"refusing to touch {package!r}: only {' and '.join(ALLOWED)}")


# The only commands that change the phone. Each goes through Adb._change, which calls own().
CHANGES = {
    "install": ("install", "-r", "-d", "-t", "{apk}"),
    "clear": ("shell", "pm", "clear", "{package}"),
    "force-stop": ("shell", "am", "force-stop", "{package}"),
    "list-tests": ("shell", "am", "instrument", "-w", "-r", "-e", "log", "true", "{package}/{runner}"),
    "run-test": ("shell", "am", "instrument", "-w", "-r", "--no-window-animation", "-e", "class", "{test}", "{package}/{runner}"),
}
# The only commands that read.
READS = {
    "devices": ("devices",),
    "prop": ("shell", "getprop", "{prop}"),
    "activities": ("shell", "dumpsys", "activity", "activities"),
    "services": ("shell", "dumpsys", "activity", "services", "{package}"),
    "home": ("shell", "cmd", "package", "resolve-activity", "--brief", "-a", "android.intent.action.MAIN",
             "-c", "android.intent.category.HOME"),
    "instrumentation": ("shell", "pm", "list", "instrumentation"),
    "path": ("shell", "pm", "path", "{package}"),
    "sha256": ("shell", "sha256sum", "{path}"),
}
VALID = {
    "package": lambda v: v in ALLOWED + OWNERS,
    "prop": lambda v: v in PROPS,
    "path": APK_PATH.fullmatch,
    "runner": RUNNER.fullmatch,
    "test": TEST_NAME.fullmatch,
    "apk": lambda v: os.path.isabs(v) and os.path.isfile(v),
}


def run_command(argv, timeout):
    """(exit code, or None on a timeout; output)."""
    env = {k: v for k, v in os.environ.items() if k != "ANDROID_SERIAL"}
    try:
        out = subprocess.run(argv, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True, errors="replace",
                             timeout=timeout, env=env)
    except subprocess.TimeoutExpired as e:
        partial = e.output or ""
        return None, partial.decode("utf-8", "replace") if isinstance(partial, bytes) else partial
    except OSError as e:
        return 127, f"{argv[0]}: {e}"
    return out.returncode, out.stdout


class Adb:
    """adb for one phone, limited to the two fixed tables above. No method takes a raw command."""

    def __init__(self, serial, run=run_command, package_of=None, adb="adb"):
        if type(serial) is not str or not SERIAL.fullmatch(serial):
            raise Refused("give the phone's serial with --serial (see adb devices); it is never guessed")
        self.serial, self._run, self._adb = serial, run, adb
        self._package_of = package_of or aapt2_package

    def _call(self, template, values, timeout):
        for key, value in values.items():
            if type(value) is not str or not VALID[key](value):
                raise Refused(f"{key} {value!r} is not allowed")
        argv = [token.format(**values) for token in template]
        if argv[0] == "shell" and not all(SHELL_TOKEN.fullmatch(t) for t in argv):
            raise Refused(f"unsafe shell text in {argv}")
        return self._run([self._adb, "-s", self.serial, *argv], timeout)

    def _change(self, name, package, timeout=120, **values):
        return self._call(CHANGES[name], {"package": own(package), **values}, timeout)

    def _read(self, name, timeout=60, **values):
        return self._call(READS[name], values, timeout)

    # Changing
    def install(self, apk):
        """Installs [apk] only when the package inside it, read with aapt2, is one of ours."""
        package = own(self._package_of(apk))
        return self._change("install", package, timeout=600, apk=apk)

    def clear(self, package):
        return self._change("clear", package)

    def force_stop(self, package):
        return self._change("force-stop", package)

    def list_tests(self, package, runner):
        return self._change("list-tests", package, timeout=TEST_SECONDS, runner=runner)

    def run_test(self, package, runner, test, timeout=TEST_SECONDS):
        return self._change("run-test", package, timeout=timeout, runner=runner, test=test)

    # Reading
    def devices(self):
        return self._read("devices")

    def prop(self, name):
        return self._read("prop", prop=name)

    def activities(self):
        return self._read("activities", timeout=FRONT_SECONDS)

    def services(self, package):
        return self._read("services", package=package)

    def home(self):
        return self._read("home")

    def instrumentation(self):
        return self._read("instrumentation")

    def path(self, package):
        return self._read("path", package=package)

    def sha256(self, path):
        return self._read("sha256", timeout=120, path=path)


def sdk_dir(root, env=os.environ):
    sdk = env.get("ANDROID_HOME") or env.get("ANDROID_SDK_ROOT")
    props = os.path.join(root, "local.properties")
    if not sdk and os.path.isfile(props):
        with open(props, encoding="utf-8") as f:
            sdk = next((line.split("=", 1)[1].strip() for line in f if line.startswith("sdk.dir=")), None)
    if not sdk:
        raise Stop("no Android SDK: set ANDROID_HOME or sdk.dir in local.properties")
    return sdk


def aapt2_package(apk, root=prerelease.ROOT):
    """The package name inside [apk], from the newest build-tools' aapt2."""
    tools = os.path.join(sdk_dir(root), "build-tools")
    versions = sorted((v for v in os.listdir(tools) if os.path.isfile(os.path.join(tools, v, "aapt2"))) if os.path.isdir(tools) else [],
                      key=lambda v: [int(x) if x.isdigit() else -1 for x in re.split(r"[.-]", v)])
    if not versions:
        raise Stop(f"no aapt2 under {tools}")
    code, out = run_command([os.path.join(tools, versions[-1], "aapt2"), "dump", "packagename", apk], 60)
    if code != 0:
        raise Stop(f"aapt2 can't read {apk}: {out.strip()[:200]}")
    return out.strip()


def parse_instrument(text):
    """(status blocks [(code, {key: value})], INSTRUMENTATION_CODE values, crashed) of `am instrument -r`."""
    blocks, codes, current, result, target, key = [], [], {}, {}, None, None
    for line in text.splitlines():
        head, _, rest = line.partition(": ")
        if head == "INSTRUMENTATION_STATUS":
            key, _, value = rest.partition("=")
            current[key], target = value, current
        elif head == "INSTRUMENTATION_STATUS_CODE":
            blocks.append((_int(rest), current))
            current, target = {}, None
        elif head == "INSTRUMENTATION_RESULT":
            key, _, value = rest.partition("=")
            result[key], target = value, result
        elif head == "INSTRUMENTATION_CODE":
            codes.append(_int(rest))
        elif line.startswith(("INSTRUMENTATION_FAILED", "INSTRUMENTATION_ABORTED")):
            result["failed"], target = line, None
        elif target is not None:
            target[key] += "\n" + line
    crashed = "Process crashed" in text or "shortMsg" in result or "failed" in result
    return blocks, codes, crashed


def _int(text):
    try:
        return int(text.strip())
    except ValueError:
        return None


def judge(test, code, text):
    """("passed" | "skipped" | "failed", detail) of one test's run. Passed only on its own clean status 0."""
    if code is None:
        return "failed", f"timed out after {TEST_SECONDS // 60} minutes"
    blocks, codes, crashed = parse_instrument(text)
    if crashed:
        return "failed", "the app crashed"
    if code != 0 or codes != [-1]:
        return "failed", f"instrumentation ended with {codes or 'no code'} (adb {code})"
    cls, method = test.split("#")
    seen = [(b.get("class"), b.get("test"), c) for c, b in blocks if "class" in b or "test" in b]
    if any((c, m) != (cls, method) for c, m, _ in seen):
        return "failed", "other tests reported: " + ", ".join(sorted({f"{c}#{m}" for c, m, _ in seen}))
    starts = [c for *_, c in seen if c == 1]
    ends = [c for *_, c in seen if c != 1]
    if len(starts) != 1 or len(ends) != 1:
        return "failed", f"no single start and end for the test (saw {len(starts)} and {len(ends)})"
    if ends[0] == 0:
        return "passed", ""
    if ends[0] in (-3, -4):
        return "skipped", "skipped"
    stack = next((b.get("stack", "") for c, b in blocks if c == ends[0]), "")
    return "failed", (stack.strip().splitlines() or [f"status {ends[0]}"])[0]


def listed_tests(code, text):
    """The tests in the order the runner lists them, or Stop."""
    blocks, codes, crashed = parse_instrument(text)
    if code != 0 or codes != [-1] or crashed:
        raise Stop("listing the tests failed: " + (text.strip().splitlines() or ["no output"])[-1][:200])
    tests = []
    for c, b in blocks:
        name = f"{b.get('class')}#{b.get('test')}"
        if c == 1 and name not in tests:
            if not TEST_NAME.fullmatch(name):
                raise Stop(f"a listed test can't be run safely: {name!r}")
            tests.append(name)
    return tests


def in_source(root, test):
    """Whether [test]'s class has a method of that name in app/src/androidTest (a rename stops protecting)."""
    cls, method = test.split("#")
    simple = cls.rsplit(".", 1)[-1]
    for folder, _, files in os.walk(os.path.join(root, "app", "src", "androidTest")):
        for name in files:
            if name.rsplit(".", 1)[0] == simple and name.endswith((".kt", ".java")):
                with open(os.path.join(folder, name), encoding="utf-8") as f:
                    text = f.read()
                package = re.search(r"^package\s+([\w.]+)", text, re.M)
                if package and f"{package.group(1)}.{simple}" == cls and re.search(rf"\b(fun|void)\s+{method}\s*\(", text):
                    return True
    return False


def pick_apk(folder, abi=None):
    """The APK in [folder] for [abi] (None: the only one), through AGP's output-metadata.json."""
    with open(os.path.join(folder, "output-metadata.json"), encoding="utf-8") as f:
        elements = json.load(f).get("elements") or []
    if abi:
        elements = [e for e in elements if {"filterType": "ABI", "value": abi} in (e.get("filters") or [])]
    if len(elements) != 1:
        raise Stop(f"{folder}: {len(elements)} APKs for {abi or 'the test app'}, need exactly 1")
    path = os.path.abspath(os.path.join(folder, elements[0]["outputFile"]))
    if not os.path.isfile(path):
        raise Stop(f"{path} is missing")
    return path


def gradle_build(root, abi):
    """Builds Locus Check and its tests from scratch; returns (app APK for [abi], test APK)."""
    out = os.path.join(root, "app", "build", "outputs", "apk")
    for folder in (os.path.join(out, "debug"), os.path.join(out, "androidTest", "debug")):
        shutil.rmtree(folder, ignore_errors=True)  # an old APK must never be the one installed
    gradle = os.environ.get("LOCUS_GRADLE") or "./gradlew"
    argv = [gradle, ":app:assembleDebug", ":app:assembleDebugAndroidTest", "-Plocus.check=true"]
    code, _ = prerelease.tee(argv, root, prerelease.child_env(None), 3600)
    if code != 0:
        raise Stop(f"{' '.join(argv)} " + ("timed out" if code is None else f"exited with {code}"))
    return pick_apk(os.path.join(out, "debug"), abi), pick_apk(os.path.join(out, "androidTest", "debug"))


class PhoneRun:
    """One run of the phone part. [build](abi) -> (app APK, test APK); injectable for tests."""

    def __init__(self, root, adb, out, run_id, check=None, build=gradle_build, log=print, watch_seconds=1.0):
        self.root, self.adb, self.out, self.run_id, self.log = root, adb, out, run_id, log
        self.check = check or next(c for c in prerelease.load_list()["checks"] if c["id"] == CHECK_ID)
        self.build, self.watch_seconds = build, watch_seconds
        self.stopped, self.verified, self.unreadable, self.allowed_front = None, False, 0, set()
        self._lock, self._done = threading.Lock(), threading.Event()

    # The phone's state
    def front(self):
        """The packages of every resumed activity (split screen, other displays), or None when none can be read."""
        code, out = self.adb.activities()
        if code != 0:
            return None
        found = RESUMED.findall(out)
        return frozenset(found) or None

    def services_running(self, package):
        """Whether [package] may have a foreground service: True unless every one of its services says
        isForeground=false. `dumpsys activity services dev.locus` also lists dev.locus.debug's, so each
        ServiceRecord block is matched by its exact package."""
        code, out = self.adb.services(package)
        if code != 0 or not ("ACTIVITY MANAGER SERVICES" in out or "(nothing)" in out):
            raise Refused(f"can't read {package}'s services")
        blocks = re.split(r"(?m)^(?=[ \t]*\* ServiceRecord\{)", out)[1:]
        for block in blocks:
            m = SERVICE.match(block)
            if m is None:
                return True  # a record that can't be read
            if m.group(1) == package and not re.search(r"\bisForeground=false\b", block):
                return True
        return False

    def preflight(self):
        code, out = self.adb.devices()
        states = dict(line.split("\t")[:2] for line in out.splitlines() if "\t" in line) if code == 0 else {}
        if states.get(self.adb.serial) != "device":
            raise Refused(f"{self.adb.serial} is not a ready device in adb devices ({states.get(self.adb.serial, 'not listed')})")
        front = self.front()
        if front is None:
            raise Refused("can't read which app is in front")
        for package in sorted(front & set(OWNERS)):
            raise Refused(f"{package} is in front: close it first")
        for package in OWNERS:
            if self.services_running(package):
                raise Refused(f"{package} has a foreground service running, or one that can't be read: a run may be active")

    def _launcher(self):
        code, out = self.adb.home()
        lines = [line.strip() for line in out.splitlines() if "/" in line]
        if code != 0 or not lines or not RUNNER.fullmatch(lines[-1].split("/")[0]):
            raise Refused("can't tell which app is the launcher")
        return lines[-1].split("/")[0]

    def _verify(self, app_apk, test_apk):
        """Our test app must instrument our app, and the installed files must be the ones just built."""
        code, out = self.adb.instrumentation()
        found = [m for m in (re.fullmatch(r"instrumentation:([\w.]+)/([\w.]+) \(target=([\w.]+)\)", line.strip())
                             for line in out.splitlines()) if m and m.group(1) == TEST]
        target = found[0].group(3) if len(found) == 1 else None
        if code != 0 or target != APP:
            raise Refused(f"{TEST} instruments {target or 'nothing readable'}, not {APP}: stopping before anything is cleared or started")
        hashes = {}
        for package, apk in ((APP, app_apk), (TEST, test_apk)):
            code, out = self.adb.path(package)
            paths = [line[len("package:"):].strip() for line in out.splitlines() if line.startswith("package:")]
            if code != 0 or len(paths) != 1:
                raise Stop(f"can't find {package}'s installed APK")
            code, out = self.adb.sha256(paths[0])
            built = hashes[os.path.basename(apk)] = prerelease.sha256(apk)
            if code != 0 or out.split()[:1] != [built]:
                raise Stop(f"the installed {package} is not the APK just built")
        return found[0].group(2), hashes

    # Watching the front app
    def _stop(self, reason):
        with self._lock:
            if self.stopped:
                return
            self.stopped = reason
        self.log(f"Stopping: {reason}")
        try:
            self.adb.force_stop(APP)
        except Exception:  # noqa: BLE001 - the run ends as stopped either way
            pass

    def watch_once(self):
        front = self.front()
        with self._lock:
            self.unreadable = 0 if front else self.unreadable + 1
            unreadable = self.unreadable
        if front is None:
            if unreadable >= UNREADABLE_LIMIT:
                self._stop(f"the front app couldn't be read {UNREADABLE_LIMIT} times in a row")
        elif front - self.allowed_front:
            self._stop(f"{', '.join(sorted(front - self.allowed_front))} came to the front")

    def _watch(self):
        while not self._done.wait(self.watch_seconds):
            self.watch_once()

    # The run
    def run(self):
        started, result, completed = time.monotonic(), prerelease.new_result(CHECK_ID, self.run_id), False
        problems = result["problems"]
        try:
            before = result["commit"] = prerelease.head(self.root)
            problems += [f"before the run the tree has changes: {line}" for line in prerelease.dirty(self.root, untracked=True)]
            if not problems:
                self._run(result)
            if self.stopped:
                problems.append(f"stopped: {self.stopped}")
            after = prerelease.head(self.root)
            if after != before:
                problems.append(f"HEAD moved during the run: {before} -> {after}")
            problems += [f"after the run the tree has changes: {line}" for line in prerelease.dirty(self.root)]
            completed = True
        except KeyboardInterrupt:
            self._stop("Ctrl-C")
            problems.append("stopped: Ctrl-C")
        except Refused as e:
            problems.append(f"refused: {e}")
        except Exception as e:  # noqa: BLE001 - any error is a failed check, with its reason
            problems.append(f"{'stopped' if isinstance(e, Stop) else 'error'}: {e}")
        finally:
            self._done.set()
            self._clear()
        if self.stopped and f"stopped: {self.stopped}" not in problems:
            problems.append(f"stopped: {self.stopped}")  # found by the watcher after the last check
        prerelease.finish(result, self.check, completed and not self.stopped, started)
        prerelease.write_atomic(os.path.join(self.out, f"{CHECK_ID}.json"), result)
        return result

    def _clear(self):
        if self.verified:
            try:
                self.adb.clear(APP)
                self.log(f"Cleared {APP}'s data. Locus Check stays installed.")
            except Exception as e:  # noqa: BLE001
                self.log(f"Couldn't clear {APP}'s data: {e}")

    def _run(self, result):
        self.preflight()
        abi, model, release, build_id = (self.adb.prop(p)[1].strip() for p in PROPS)
        result["device"] = f"{model}, Android {release}, {build_id}"
        app_apk, test_apk = self.build(abi)
        self.preflight()  # again: the build took minutes
        self.allowed_front = set(ALLOWED + SYSTEM_FRONT) | {self._launcher()}
        self.adb.install(app_apk)
        self.adb.install(test_apk)
        runner, result["apks"] = self._verify(app_apk, test_apk)
        self.verified = True
        self.adb.clear(APP)
        tests, expected = self._plan(runner, result)
        outcomes = self._run_tests(runner, tests)
        self._count(result, expected, outcomes)

    def _plan(self, runner, result):
        """The tests to start, in the runner's order, and what the source says should run."""
        leave_out = sorted(self.check.get("leave_out", {}))
        result["left_out"] = leave_out
        tests = listed_tests(*self.adb.list_tests(TEST, runner))
        expected = {c: n for c, (n, _) in check_tests_ran.source_tests(os.path.join(self.root, "app"), "androidTest").items()}
        problems = check_tests_ran.compare("listing", expected, Counter(t.split("#")[0] for t in tests), Counter())
        for test in leave_out:
            if test not in tests or not in_source(self.root, test):
                problems.append(f"left out {test}, which is not in the source or the listing (renamed?)")
            else:
                expected[test.split("#")[0]] -= 1  # only these are subtracted from the source
        if problems:
            raise Stop("; ".join(problems))
        return [t for t in tests if t not in leave_out], {c: n for c, n in expected.items() if n}

    def _run_tests(self, runner, tests):
        watcher = threading.Thread(target=self._watch, daemon=True)
        watcher.start()
        outcomes = []
        try:
            for test in tests:
                self.watch_once()
                if self.stopped:
                    break
                self.log(f"{len(outcomes) + 1}/{len(tests)} {test}")
                began = time.monotonic()
                code, text = self.adb.run_test(TEST, runner, test)
                state, detail = judge(test, code, text)
                if code is None:
                    self.adb.force_stop(APP)  # end the hung test on the phone too
                if self.stopped:
                    state, detail = "failed", f"stopped: {self.stopped}"
                outcomes.append((test, state, detail, time.monotonic() - began))
                if state == "failed":
                    self.log(f"  failed: {detail}")
        finally:
            self._done.set()
            # Longer than one read of the front apps, so a stop it finds at the very end still counts.
            watcher.join(FRONT_SECONDS + 10)
            if watcher.is_alive():
                self._stop("the front-app watcher didn't finish")
        return outcomes

    def _count(self, result, expected, outcomes):
        folder = os.path.join(self.out, f"{CHECK_ID}-junit")
        shutil.rmtree(folder, ignore_errors=True)
        os.makedirs(folder)
        write_junit(os.path.join(folder, "TEST-phone-suite.xml"), outcomes)
        ran, skipped = check_tests_ran.reported_tests(folder)
        result["problems"] += check_tests_ran.compare("phone", expected, ran, skipped, check_tests_ran.DEVICE_SKIPS)
        result["problems"] += [f"{t} failed: {d}" for t, s, d, _ in outcomes if s == "failed"]
        result["tests"] = sum(s == "passed" for _, s, _, _ in outcomes)
        result["skipped"] = sum(skipped.values())


def write_junit(path, outcomes):
    suite = ET.Element("testsuite", name=CHECK_ID, tests=str(len(outcomes)))
    for test, state, detail, seconds in outcomes:
        cls, method = test.split("#")
        case = ET.SubElement(suite, "testcase", classname=cls, name=method, time=f"{seconds:.1f}")
        if state == "skipped":
            ET.SubElement(case, "skipped")
        elif state == "failed":
            ET.SubElement(case, "failure", message=detail[:500])
    ET.ElementTree(suite).write(path, encoding="utf-8", xml_declaration=True)


def run_phone(root, serial, out, run_id):
    try:
        adb = Adb(serial, package_of=lambda apk: aapt2_package(apk, root))
    except Refused as e:
        result = prerelease.new_result(CHECK_ID, run_id)
        result["problems"].append(f"refused: {e}")
        prerelease.write_atomic(os.path.join(out, f"{CHECK_ID}.json"), result)
        return result
    result = PhoneRun(root, adb, out, run_id).run()
    print(f"{CHECK_ID}: {result['status']}, {result['tests']} tests.")
    for p in result["problems"]:
        print(f"  {p}")
    return result


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--serial", required=True, help="the phone, as adb devices shows it")
    parser.add_argument("--out", required=True)
    parser.add_argument("--run-id", required=True)
    args = parser.parse_args(argv)
    if not prerelease.RUN_ID.fullmatch(args.run_id):
        parser.error("--run-id: letters, digits, - or _")
    return 0 if run_phone(prerelease.ROOT, args.serial, args.out, args.run_id)["status"] == "passed" else 1


if __name__ == "__main__":
    sys.exit(main())

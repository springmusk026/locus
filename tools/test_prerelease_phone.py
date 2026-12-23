"""Tests for tools/prerelease_phone.py, with a fake adb. Run: python3 -m unittest discover -s tools -p 'test_*.py'"""

import contextlib
import io
import json
import os
import sys
import tempfile
import threading
import time
import unittest

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import prerelease  # noqa: E402
import prerelease_phone as phone  # noqa: E402
from prerelease_phone import ALLOWED, APP, TEST, Adb, Refused  # noqa: E402
from test_prerelease import make_repo, git  # noqa: E402

SERIAL = "R5CT1234"
RUNNER = "dev.locus.testing.LocusTestRunner"
LEFT_OUT = "dev.locus.ApprovalTest#allowFromTheNotification"
TESTS = ["dev.locus.ATest#a", "dev.locus.ATest#b", LEFT_OUT, "dev.locus.ApprovalTest#denies"]
CHECK = {"id": "phone-suite", "title": "Phone", "where": "phone", "protects": "Something.", "count": "device", "min_tests": 3,
         "leave_out": {LEFT_OUT: "it could approve a real request"}}
BAD = ["dev.locus", "dev.locus.debug", "dev.locus.check ", "dev.locus.check;pm clear dev.locus", "DEV.LOCUS.CHECK", "", None]
NOTHING = "ACTIVITY MANAGER SERVICES (dumpsys activity services)\n  (nothing)\n"
HEADER = "ACTIVITY MANAGER SERVICES (dumpsys activity services)\n  User 0 active services:\n"


def record(package, foreground="false"):
    line = f"    isForeground={foreground} foregroundId=7 foregroundNoti=null\n" if foreground is not None else ""
    return f"  * ServiceRecord{{1a2b u0 {package}/dev.locus.AgentService}}\n    packageName={package}\n{line}    startRequested=true\n\n"


FOREGROUND = HEADER + record("dev.locus.debug", "true")
SOURCES = {
    "ATest.kt": "package dev.locus\n\nclass ATest {\n    @Test\n    fun a() = Unit\n\n    @Test\n    fun b() = Unit\n}\n",
    "ApprovalTest.kt": "package dev.locus\n\nclass ApprovalTest {\n    @Test\n    fun allowFromTheNotification() = Unit\n\n"
                       "    @Test\n    fun denies() = Unit\n}\n",
}


def status(test, code):
    cls, method = test.split("#")
    return (f"INSTRUMENTATION_STATUS: class={cls}\nINSTRUMENTATION_STATUS: current=1\nINSTRUMENTATION_STATUS: id=AndroidJUnitRunner\n"
            f"INSTRUMENTATION_STATUS: numtests=1\nINSTRUMENTATION_STATUS: stream=\nINSTRUMENTATION_STATUS: test={method}\n"
            f"INSTRUMENTATION_STATUS_CODE: {code}\n")


def output(test, code=0, end="OK (1 test)", final=-1):
    return status(test, 1) + status(test, code) + f"INSTRUMENTATION_RESULT: stream=\n\nTime: 0.5\n\n{end}\n\n\nINSTRUMENTATION_CODE: {final}\n"


def resumed(*packages):
    """`dumpsys activity activities` with [packages] resumed: the first on top, the others in split screen
    or on another display."""
    top = f"  topResumedActivity=ActivityRecord{{a1b2 u0 {packages[0]}/.Main t12}}\n"
    return top + "".join(f"    ResumedActivity: ActivityRecord{{c3d4 u0 {p}/.Main t{i}}}\n" for i, p in enumerate(packages))


class FakeAdb:
    """The phone: answers the commands of prerelease_phone's tables and records every call."""

    def __init__(self, apks):
        self.calls, self.apks, self.installed = [], apks, {}
        self.devices = f"List of devices attached\n{SERIAL}\tdevice\n"
        self.front, self.fronts = "com.example.launcher", []
        self.services = {"dev.locus": NOTHING, "dev.locus.debug": NOTHING}
        self.target, self.tamper, self.delay = APP, False, 0
        self.results = {t: output(t) for t in TESTS}
        self.on_test = {}  # test -> function run when it starts
        self.stopped = threading.Event()  # set by am force-stop

    def __call__(self, argv, timeout):
        self.calls.append(argv)
        assert argv[:3] == ["adb", "-s", SERIAL], argv
        cmd = argv[3:]
        if cmd == ["devices"]:
            return 0, self.devices
        if cmd[0] == "install":
            package = self.apks[cmd[-1]]
            self.installed[package] = prerelease.sha256(cmd[-1])
            return 0, "Success\n"
        shell = " ".join(cmd[1:])
        if shell.startswith("getprop "):
            return 0, {"ro.product.cpu.abi": "arm64-v8a", "ro.product.model": "Pixel 8", "ro.build.version.release": "16",
                       "ro.build.id": "BP2A.250605"}[cmd[2]] + "\n"
        if shell == "dumpsys activity activities":
            front = self.fronts.pop(0) if self.fronts else self.front
            if self.delay:
                delay, self.delay = self.delay, 0
                time.sleep(delay)
            front = (front,) if isinstance(front, str) else front
            return (0, resumed(*front)) if front else (0, "garbage")
        if shell.startswith("dumpsys activity services "):
            answer = self.services[cmd[-1]]
            return (0, answer) if answer is not None else (1, "error")
        if shell.startswith("cmd package resolve-activity"):
            return 0, "priority=0 preferredOrder=0 match=0x108000\ncom.example.launcher/.Home\n"
        if shell == "pm list instrumentation":
            return 0, f"instrumentation:{TEST}/{RUNNER} (target={self.target})\ninstrumentation:other.test/x.Runner (target=other)\n"
        if shell.startswith("pm path "):
            return 0, f"package:/data/app/~~x1==/{cmd[-1]}-y2==/base.apk\n"
        if shell.startswith("sha256sum "):
            package = cmd[-1].split("/")[4].split("-")[0]
            digest = "0" * 64 if self.tamper else self.installed[package]
            return 0, f"{digest}  {cmd[-1]}\n"
        if shell.startswith("pm clear "):
            return 0, "Success\n"
        if shell.startswith("am force-stop "):
            self.stopped.set()
            return 0, ""
        if shell.startswith("am instrument") and "log" in cmd:
            return 0, "".join(status(t, 1) + status(t, 0) for t in TESTS) + "INSTRUMENTATION_RESULT: stream=\nOK (4 tests)\n\nINSTRUMENTATION_CODE: -1\n"
        if shell.startswith("am instrument"):
            test = cmd[cmd.index("class") + 1]
            if test in self.on_test:
                return self.on_test[test](self)
            return 0, self.results[test]
        raise AssertionError(argv)

    def changes(self):
        """(command, package) of every call that changed the phone."""
        found = []
        for argv in self.calls:
            cmd = argv[3:]
            if cmd[0] == "install":
                found.append(("install", self.apks[cmd[-1]]))
            elif cmd[1:3] in (["pm", "clear"], ["am", "force-stop"]):
                found.append((cmd[2], cmd[3]))
            elif cmd[1:3] == ["am", "instrument"]:
                found.append(("instrument", cmd[-1].split("/")[0]))
        return found


class PhoneTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.root = os.path.join(self.tmp.name, "repo")
        src = os.path.join(self.root, "app", "src", "androidTest", "kotlin", "dev", "locus")
        os.makedirs(src)
        for name, text in SOURCES.items():
            with open(os.path.join(src, name), "w") as f:
                f.write(text)
        make_repo(self.root)
        self.out = os.path.join(self.tmp.name, "out")
        self.app_apk, self.test_apk = (os.path.join(self.tmp.name, n) for n in ("app.apk", "test.apk"))
        for path in (self.app_apk, self.test_apk):
            with open(path, "w") as f:
                f.write(path)
        self.packages = {self.app_apk: APP, self.test_apk: TEST}
        self.fake = FakeAdb(self.packages)
        self.adb = Adb(SERIAL, run=self.fake, package_of=lambda apk: self.packages[apk])

    def tearDown(self):
        self.tmp.cleanup()

    def run_phone(self, check=CHECK, watch=0.01):
        run = phone.PhoneRun(self.root, self.adb, self.out, "r1", check=check, build=lambda abi: (self.app_apk, self.test_apk),
                             log=lambda *a: None, watch_seconds=watch)
        result = run.run()
        with open(os.path.join(self.out, "phone-suite.json")) as f:
            self.assertEqual(result, json.load(f))
        return result

    def assert_nothing_changed(self):
        self.assertEqual([], self.fake.changes())

    def test_own_accepts_only_ours(self):
        self.assertEqual(APP, phone.own(APP))
        self.assertEqual(TEST, phone.own(TEST))
        for bad in BAD:
            with self.assertRaises(Refused, msg=repr(bad)):
                phone.own(bad)

    def test_no_changing_action_reaches_adb_for_another_package(self):
        for bad in BAD:
            for action in (lambda: self.adb.clear(bad), lambda: self.adb.force_stop(bad),
                           lambda: self.adb.list_tests(bad, RUNNER), lambda: self.adb.run_test(bad, RUNNER, TESTS[0])):
                with self.assertRaises(Refused, msg=repr(bad)):
                    action()
            self.packages[self.app_apk] = bad
            with self.assertRaises(Refused):
                self.adb.install(self.app_apk)
        self.assertEqual([], self.fake.calls)

    def test_nothing_can_be_smuggled_into_the_shell(self):
        for test in ("dev.locus.ATest#a; pm clear dev.locus", "dev.locus.ATest#a pm", "dev.locus.A$B#a", "ATest#a", "dev.locus.ATest#$(id)"):
            with self.assertRaises(Refused, msg=test):
                self.adb.run_test(TEST, RUNNER, test)
        for runner in ("x.Y; pm clear dev.locus", "x.Y/../z", ""):
            with self.assertRaises(Refused):
                self.adb.list_tests(TEST, runner)
        for path in ("/data/app/x/base.apk; rm -rf /", "/sdcard/base.apk"):
            with self.assertRaises(Refused):
                self.adb.sha256(path)
        with self.assertRaises(Refused):
            self.adb.services("com.whatsapp")
        with self.assertRaises(Refused):
            self.adb.prop("persist.sys.anything")
        self.assertEqual([], self.fake.calls)
        self.assertFalse(any(hasattr(Adb, name) for name in ("uninstall", "shell", "raw", "command")))

    def test_the_serial_is_never_guessed(self):
        os.environ["ANDROID_SERIAL"] = SERIAL
        try:
            for serial in (None, "", "a b", "-s"):
                with self.assertRaises(Refused):
                    Adb(serial, run=self.fake)
        finally:
            del os.environ["ANDROID_SERIAL"]
        with self.assertRaises(SystemExit), contextlib.redirect_stderr(io.StringIO()):
            phone.main(["--out", self.out, "--run-id", "r1"])
        self.assertEqual([], self.fake.calls)

    def test_full_run(self):
        result = self.run_phone()
        self.assertEqual("passed", result["status"], result["problems"])
        self.assertEqual((3, 0), (result["tests"], result["skipped"]))
        self.assertEqual([LEFT_OUT], result["left_out"])
        self.assertEqual("Pixel 8, Android 16, BP2A.250605", result["device"])
        self.assertEqual({"app.apk", "test.apk"}, set(result["apks"]))
        changes = self.fake.changes()
        self.assertTrue(changes)
        self.assertEqual(set(ALLOWED), {package for _, package in changes})
        self.assertEqual(("clear", APP), changes[-1])  # its data is cleared at the end
        for argv in self.fake.calls:
            self.assertEqual(["adb", "-s", SERIAL], argv[:3])
            self.assertFalse(any("uninstall" in token for token in argv))
            self.assertFalse(any(LEFT_OUT in token for token in argv), argv)  # never started
        ran = [argv[-2] for argv in self.fake.calls if "class" in argv]
        self.assertEqual([TESTS[0], TESTS[1], TESTS[3]], ran)  # in the listed order
        self.assertEqual([], prerelease.result_problems(CHECK, result, prerelease.head(self.root), "r1"))
        self.assertTrue(os.path.isfile(os.path.join(self.out, "phone-suite-junit", "TEST-phone-suite.xml")))

    def test_wrong_serial(self):
        self.fake.devices = "List of devices attached\nOTHER\tdevice\n"
        self.assertIn("not a ready device", self.run_phone()["problems"][0])
        self.fake.devices = f"List of devices attached\n{SERIAL}\tunauthorized\n"
        self.assertIn("unauthorized", self.run_phone()["problems"][0])
        self.assert_nothing_changed()

    def test_wrong_apk_id(self):
        self.packages[self.app_apk] = "dev.locus.debug"  # the build without -Plocus.check
        result = self.run_phone()
        self.assertEqual("failed", result["status"])
        self.assertIn("refusing to touch 'dev.locus.debug'", result["problems"][0])
        self.assert_nothing_changed()

    def test_instrumentation_of_another_app_stops_before_clearing(self):
        self.fake.target = "dev.locus.debug"
        result = self.run_phone()
        self.assertEqual("failed", result["status"])
        self.assertIn("stopping before anything is cleared or started", result["problems"][0])
        self.assertEqual([("install", APP), ("install", TEST)], self.fake.changes())

    def test_installed_apk_must_be_the_built_one(self):
        self.fake.tamper = True
        result = self.run_phone()
        self.assertIn("is not the APK just built", result["problems"][0])
        self.assertEqual([("install", APP), ("install", TEST)], self.fake.changes())

    def test_locus_in_front_or_running_is_refused_before_install(self):
        for front in ("dev.locus", "dev.locus.debug", None):
            self.fake.front = front
            result = self.run_phone()
            self.assertEqual("failed", result["status"])
            self.assertIn("refused", result["problems"][0])
        self.fake.front = "com.example.launcher"
        for services in (FOREGROUND, None):
            self.fake.services["dev.locus.debug"] = services
            result = self.run_phone()
            self.assertIn("refused", result["problems"][0])
        self.assert_nothing_changed()

    def test_foreground_service_message(self):
        self.fake.services["dev.locus"] = HEADER + record("dev.locus", "true")
        self.assertIn("dev.locus has a foreground service running, or one that can't be read", self.run_phone()["problems"][0])

    def test_services_are_matched_by_exact_package_and_fail_closed(self):
        # dumpsys filters by substring: dev.locus's answer also lists Locus Debug's and Locus Check's.
        self.fake.services["dev.locus"] = HEADER + record("dev.locus.check", "true") + record("dev.locus.debug", "false")
        self.fake.services["dev.locus.debug"] = HEADER + record("dev.locus.debug", "false")
        self.assertEqual("passed", self.run_phone()["status"])
        self.fake.services["dev.locus"] = "  (nothing)\n"
        self.assertEqual("passed", self.run_phone()["status"])
        for answer in (HEADER + record("dev.locus.debug", None), HEADER + "  * ServiceRecord{garbage}\n", ""):
            self.fake.calls.clear()
            self.fake.services["dev.locus.debug"] = answer
            result = self.run_phone()
            self.assertIn("refused", result["problems"][0], answer)
            self.assert_nothing_changed()

    def test_any_resumed_activity_counts(self):
        self.fake.front = ("com.example.launcher", "dev.locus.debug")  # Locus Debug on a second display
        self.assertIn("refused: dev.locus.debug is in front", self.run_phone()["problems"][0])
        self.assert_nothing_changed()

    def test_split_screen_app_mid_run(self):
        def split(fake):
            fake.front = (APP, "com.whatsapp")
            return 0, output(TESTS[0])
        self.fake.on_test[TESTS[0]] = split
        result = self.run_phone(watch=3600)
        self.assertIn("stopped: com.whatsapp came to the front", result["problems"])

    def test_a_stop_found_by_a_slow_last_read_still_fails(self):
        def last(fake):
            fake.front, fake.delay = "com.whatsapp", 1.0  # the watcher's next read ends after the last test
            time.sleep(0.3)
            return 0, output(TESTS[3])
        self.fake.on_test[TESTS[3]] = last
        result = self.run_phone(watch=0.01)
        self.assertEqual("failed", result["status"])
        self.assertIn("stopped: com.whatsapp came to the front", result["problems"])

    def test_untracked_file_refuses(self):
        open(os.path.join(self.root, "Extra.kt"), "w").close()
        self.assertEqual("before the run the tree has changes: ?? Extra.kt", self.run_phone()["problems"][0])
        self.assertEqual([], self.fake.calls)

    def test_another_app_in_front_between_tests(self):
        def switch(fake):
            fake.front = "com.whatsapp"
            return 0, output(TESTS[0])
        self.fake.on_test[TESTS[0]] = switch
        result = self.run_phone(watch=3600)
        self.assertEqual("failed", result["status"])
        self.assertIn("stopped: com.whatsapp came to the front", result["problems"])
        self.assertIn(("force-stop", APP), self.fake.changes())
        self.assertEqual(1, sum("class" in argv for argv in self.fake.calls))

    def test_another_app_in_front_during_a_test(self):
        def hang(fake):
            fake.front = "com.whatsapp"
            self.assertTrue(fake.stopped.wait(5), "the watcher should force-stop the app")
            return 0, "INSTRUMENTATION_RESULT: shortMsg=Process crashed.\nINSTRUMENTATION_CODE: 0\n"
        self.fake.on_test[TESTS[1]] = hang
        result = self.run_phone(watch=0.01)
        self.assertEqual("failed", result["status"])
        self.assertIn("stopped: com.whatsapp came to the front", result["problems"])
        self.assertEqual(("clear", APP), self.fake.changes()[-1])

    def test_front_unreadable_ten_times(self):
        def unreadable(fake):
            fake.front = None
            self.assertTrue(fake.stopped.wait(5), "the watcher should force-stop the app")
            return 0, output(TESTS[0])
        self.fake.on_test[TESTS[0]] = unreadable
        result = self.run_phone(watch=0.001)
        self.assertEqual("failed", result["status"])
        self.assertIn("stopped: the front app couldn't be read 10 times in a row", result["problems"])

    def test_ctrl_c(self):
        def interrupt(fake):
            raise KeyboardInterrupt
        self.fake.on_test[TESTS[0]] = interrupt
        result = self.run_phone()
        self.assertEqual("failed", result["status"])
        self.assertIn("stopped: Ctrl-C", result["problems"])
        self.assertIn(("force-stop", APP), self.fake.changes())

    def test_failing_outputs(self):
        cases = {
            "crash": output(TESTS[0]).replace("INSTRUMENTATION_CODE: -1", "INSTRUMENTATION_RESULT: shortMsg=Process crashed.\nINSTRUMENTATION_CODE: 0"),
            "zero tests": "INSTRUMENTATION_RESULT: stream=\n\nOK (0 tests)\n\n\nINSTRUMENTATION_CODE: -1\n",
            "no status": "INSTRUMENTATION_CODE: -1\n",
            "no output": "",
            "start only": status(TESTS[0], 1) + "INSTRUMENTATION_CODE: -1\n",
            "failure": output(TESTS[0], -2).replace("INSTRUMENTATION_STATUS: stream=\n", "INSTRUMENTATION_STATUS: stack=java.lang.AssertionError: boom\n\tat x\n", 1),
            "another test": output(TESTS[1]),
            "code 0": output(TESTS[0], final=0),
            "aborted": "INSTRUMENTATION_ABORTED: System has crashed.\n",
        }
        for name, text in cases.items():
            self.assertEqual("failed", phone.judge(TESTS[0], 0, text)[0], name)
        self.assertEqual("failed", phone.judge(TESTS[0], None, output(TESTS[0]))[0])  # timed out
        self.assertEqual("failed", phone.judge(TESTS[0], 1, output(TESTS[0]))[0])
        self.assertEqual(("passed", ""), phone.judge(TESTS[0], 0, output(TESTS[0])))
        self.assertEqual("skipped", phone.judge(TESTS[0], 0, output(TESTS[0], -4))[0])

    def test_a_failed_or_timed_out_test_fails_the_run(self):
        self.fake.results[TESTS[0]] = "INSTRUMENTATION_RESULT: stream=\n\nOK (0 tests)\n\nINSTRUMENTATION_CODE: -1\n"
        self.fake.on_test[TESTS[1]] = lambda fake: (None, "")
        result = self.run_phone()
        self.assertEqual("failed", result["status"])
        self.assertIn(f"{TESTS[1]} failed: timed out after 5 minutes", result["problems"])
        self.assertEqual(1, result["tests"])

    def test_left_out_test_renamed_is_a_failure(self):
        check = dict(CHECK, leave_out={"dev.locus.ApprovalTest#allowFromTheShade": "it could approve a real request"})
        result = self.run_phone(check)
        self.assertEqual("failed", result["status"])
        self.assertIn("which is not in the source or the listing (renamed?)", result["problems"][0])
        self.assertFalse(any("class" in argv for argv in self.fake.calls))

    def test_only_left_out_tests_are_subtracted(self):
        self.fake.on_test[TESTS[3]] = lambda fake: (0, output(TESTS[3], -3))  # skipped, and not allowed to be
        result = self.run_phone()
        self.assertEqual("failed", result["status"])
        self.assertIn("phone: dev.locus.ApprovalTest skipped 1 of 1 tests", result["problems"])

    def test_dirty_tree(self):
        with open(os.path.join(self.root, "README.md"), "w") as f:
            f.write("changed\n")
        self.assertIn("before the run the tree has changes", self.run_phone()["problems"][0])
        self.assertEqual([], self.fake.calls)
        git(self.root, "checkout", "-q", "README.md")

    def test_pick_apk(self):
        folder = os.path.join(self.tmp.name, "apk")
        os.makedirs(folder)
        meta = {"elements": [{"filters": [{"filterType": "ABI", "value": abi}], "outputFile": f"app-{abi}-debug.apk"}
                             for abi in ("arm64-v8a", "x86_64")]}
        with open(os.path.join(folder, "output-metadata.json"), "w") as f:
            json.dump(meta, f)
        for abi in ("arm64-v8a", "x86_64"):
            open(os.path.join(folder, f"app-{abi}-debug.apk"), "w").close()
        self.assertTrue(phone.pick_apk(folder, "arm64-v8a").endswith("app-arm64-v8a-debug.apk"))
        with self.assertRaises(phone.Stop):
            phone.pick_apk(folder, "armeabi-v7a")
        with self.assertRaises(phone.Stop):
            phone.pick_apk(folder)  # two APKs, none chosen


class ReportShowsLeftOutTest(unittest.TestCase):
    def test_the_real_phone_check_leaves_out_the_notification_test(self):
        check = next(c for c in prerelease.load_list()["checks"] if c["id"] == "phone-suite")
        self.assertEqual([LEFT_OUT], list(check["leave_out"]))
        self.assertTrue(phone.in_source(prerelease.ROOT, LEFT_OUT), "renamed? then update leave_out")


if __name__ == "__main__":
    unittest.main()

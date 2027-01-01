"""Tests for tools/app_driver.py and the scripts on it (update_test.py, release_screens_test.py, stops_test.py), without
an emulator. Run: python3 -m unittest discover -s tools -p 'test_*.py'"""

import argparse
import contextlib
import inspect
import io
import json
import os
import re
import sys
import tempfile
import threading
import time
import unittest
import urllib.request
from unittest import mock

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import app_driver  # noqa: E402
import prerelease  # noqa: E402
import release_screens_test  # noqa: E402
import stops_test  # noqa: E402
import update_test  # noqa: E402

CHECKS = {c["id"]: c for c in prerelease.load_list()["checks"]}


def read(*path):
    with open(os.path.join(prerelease.ROOT, *path), encoding="utf-8") as f:
        return f.read()


class SerialTest(unittest.TestCase):
    def test_only_emulators(self):
        for script, rest in ((update_test, ["--old", "a.apk", "--new", "b.apk"]), (release_screens_test, ["--apk", "a.apk"]), (stops_test, ["--apk", "a.apk"])):
            for serial in ("R5CT1234", "192.168.1.5:5555", "localhost:5555", "emulator-", "emulator-5554 ", "xemulator-5554", "emulator-5554\n"):
                with self.subTest(script=script.__name__, serial=serial), mock.patch.object(sys, "argv", ["x", f"--serial={serial}", *rest]), \
                        mock.patch.object(app_driver.subprocess, "run", side_effect=AssertionError("adb was called")), \
                        mock.patch.object(app_driver.subprocess, "Popen", side_effect=AssertionError("adb was called")), \
                        contextlib.redirect_stderr(io.StringIO()) as err:
                    with self.assertRaises(SystemExit) as end:
                        script.main()
                    self.assertEqual(2, end.exception.code)
                    self.assertIn("must be an emulator", err.getvalue())

    def test_a_phone_with_an_emulators_serial_is_refused_before_anything_changes(self):
        calls = []

        def adb(argv, **_):
            calls.append(argv[3:])
            return mock.Mock(returncode=0, stdout="0\n", stderr="")

        with tempfile.TemporaryDirectory() as out, mock.patch.object(app_driver.subprocess, "run", side_effect=adb), \
                contextlib.redirect_stderr(io.StringIO()), self.assertRaises(SystemExit):
            with app_driver.on_emulator(argparse.ArgumentParser(), "emulator-5554", out, None):
                self.fail("it went on")
        self.assertEqual([["shell", "getprop", "ro.boot.qemu"], ["shell", "getprop", "ro.kernel.qemu"]], calls)


class OfflineTest(unittest.TestCase):
    def tap(self, *answers):
        """How many times a tap was sent, with these (exit code, error) answers."""
        done = [mock.Mock(returncode=code, stdout="", stderr=error) for code, error in answers]
        with mock.patch.object(app_driver.subprocess, "run", side_effect=done) as run, mock.patch.object(app_driver.time, "sleep"), \
                contextlib.redirect_stdout(io.StringIO()):
            try:
                app_driver.Phone("emulator-5554", ".").adb("shell", "input", "tap", "1", "1")
                return run.call_count, "worked"
            except AssertionError as e:
                return run.call_count, str(e)

    def test_a_command_refused_while_offline_is_sent_again(self):
        self.assertEqual((2, "worked"), self.tap((1, "adb: device offline\n"), (0, "")))

    def test_an_emulator_that_stays_offline_fails(self):
        sent, problem = self.tap(*[(1, "adb: device offline\n")] * 5)
        self.assertEqual(5, sent)
        self.assertIn("device offline", problem)

    def test_any_other_failure_is_not_tried_again(self):
        self.assertEqual(1, self.tap((1, "error: closed\n"))[0])
        self.assertEqual(1, self.tap((255, ""))[0])


class FillTest(unittest.TestCase):
    def test_typing_waits_for_the_keyboard(self):
        """It's down, then opening, then up: only then the text goes, and back closes it."""
        calls, states = [], iter(["mInputShown=false", "", "mInputShown=true", "mInputShown=true", "mInputShown=false"])

        def adb(*args, **_):
            calls.append(args[1:3])
            return next(states) if "dumpsys" in args else ""

        phone = app_driver.Phone("emulator-5554", "unused")
        with mock.patch.object(phone, "adb", side_effect=adb), mock.patch.object(phone, "fields", return_value=[{"bounds": "[0,0][10,10]"}]), \
                mock.patch.object(app_driver.time, "sleep"):
            phone.fill(0, "Tide")
        asked = ("dumpsys", "input_method")
        self.assertEqual([("input", "tap"), asked, asked, asked, ("input", "text"), asked, ("input", "keyevent"), asked], calls)


class SavedLogTest(unittest.TestCase):
    def test_it_goes_on_after_the_emulator_dropped_off_adb(self):
        """The first `adb logcat` ends midway; the second starts at the last time saved, and is stopped at the end."""
        calls, real = [], app_driver.subprocess.Popen
        second = threading.Event()

        def logcat(argv, stdout):
            calls.append(argv[argv.index("threadtime") + 1:])
            last = len(calls) > 1
            script = "import sys, time; print(sys.argv[1], flush=True); time.sleep(int(sys.argv[2]))"
            line = "12-27 10:19:51.000  2  2 E AndroidRuntime: after" if last else "12-27 10:11:26.123  1  1 I Tag: before\n12-27 10:1"
            process = real([sys.executable, "-I", "-c", script, line, "60" if last else "0"], stdout=stdout)
            if last:
                second.set()
            return process

        with tempfile.TemporaryDirectory() as out, mock.patch.object(app_driver.subprocess, "Popen", side_effect=logcat):
            path = os.path.join(out, "logcat.txt")
            with app_driver.saved_log("emulator-5554", path):
                self.assertTrue(second.wait(20))
                deadline = time.monotonic() + 20
                while "after" not in self.text(path) and time.monotonic() < deadline:
                    time.sleep(0.05)
            saved = self.text(path)
        self.assertEqual([[], ["-T", "12-27 10:11:26.123"]], calls)
        self.assertIn(": before\n", saved)
        self.assertIn("\n12-27 10:19:51.000  2  2 E AndroidRuntime: after\n", saved)

    @staticmethod
    def text(path):
        with open(path, encoding="utf-8") as f:
            return f.read()

    def test_a_crash_leaves_its_stack_trace(self):
        trace = "E AndroidRuntime: Process: dev.locus, PID: 1\nE AndroidRuntime: \tat a.b.c(SourceFile:1)\n"
        with tempfile.TemporaryDirectory() as out:
            phone = app_driver.Phone("emulator-5554", out)
            with mock.patch.object(phone, "adb", side_effect=[trace, ""]):
                self.assertEqual([trace.splitlines()[0]], app_driver.crashes(phone))
            self.assertEqual(trace, self.text(os.path.join(out, "crashes.txt")))


class FakeModelTest(unittest.TestCase):
    TOOLS = [{"type": "function", "function": {"name": n}} for n in ("memory_save", "write_file", "read_file")]

    def setUp(self):
        self.model = app_driver.FakeModel(update_test.REPLIES, update_test.TOOL_CALLS)
        self.addCleanup(self.model.server.server_close)
        self.addCleanup(self.model.server.shutdown)

    def ask(self, *messages, **more):
        url = self.model.url.replace("10.0.2.2", "127.0.0.1") + "/chat/completions"
        body = json.dumps({"messages": [{"role": r, "content": c} for r, c in messages], **more}).encode()
        with urllib.request.urlopen(urllib.request.Request(url, body, {"Authorization": "Bearer k"}), timeout=10) as answer:
            return answer.read().decode()

    def test_the_newest_message_decides_not_what_the_prompt_quotes(self):
        answer = json.loads(self.ask(("system", update_test.SECOND), ("user", update_test.FIRST)))
        self.assertEqual(update_test.FIRST_REPLY, answer["choices"][0]["message"]["content"])
        answer = json.loads(self.ask(("user", update_test.FIRST), ("assistant", update_test.FIRST_REPLY), ("user", update_test.SECOND)))
        self.assertEqual(update_test.SECOND_REPLY, answer["choices"][0]["message"]["content"])

    def test_tools_are_called_once_and_never_for_a_title(self):
        said = ("user", update_test.SAVE)
        first = self.ask(said, tools=self.TOOLS, stream=True)
        chunk = json.loads(first.split("\n")[0].removeprefix("data: "))
        self.assertEqual(["memory_save", "write_file"], [c["function"]["name"] for c in chunk["choices"][0]["delta"]["tool_calls"]])
        self.assertIn('"finish_reason": "tool_calls"', first)
        after = self.ask(said, ("tool", "saved"), ("tool", "written"), tools=self.TOOLS, stream=True)
        self.assertIn(update_test.SAVE_REPLY, after)
        self.assertNotIn("tool_calls", after)
        self.assertNotIn("tool_calls", self.ask(said))
        self.assertNotIn("tool_calls", self.ask(said, tools=self.TOOLS[:1]))


class HeldModelTest(unittest.TestCase):
    def body(self, *more):
        tools = [{"type": "function", "function": {"name": "write_file"}}]
        return {"messages": [{"role": "user", "content": stops_test.CUT}, *more], "tools": tools}

    def test_only_the_request_after_the_step_waits(self):
        model = stops_test.HeldModel()
        self.addCleanup(model.server.server_close)
        self.addCleanup(model.server.shutdown)
        self.assertEqual("tool_calls", model.answer(self.body())[1])
        self.assertFalse(model.held.is_set())
        answers = []
        asked = threading.Thread(target=lambda: answers.append(model.answer(self.body({"role": "tool", "content": "ok"}))), daemon=True)
        asked.start()
        self.assertTrue(model.held.wait(5))
        self.assertEqual([], answers)
        model.open.set()
        asked.join(5)
        self.assertEqual(stops_test.CUT_REPLY, answers[0][0]["content"])


class EndProcessTest(unittest.TestCase):
    def test_it_waits_until_the_process_is_another_one(self):
        phone = mock.Mock()
        pids = iter(["41\n", "41\n", ""])
        phone.adb.side_effect = lambda *command, **_: next(pids) if "pidof" in command else ""
        with mock.patch.object(stops_test.time, "sleep"):
            stops_test.end_process(phone)
        self.assertIn(mock.call("shell", "su", "0", "kill", "-9", "41"), phone.adb.mock_calls)

    def test_a_process_that_is_already_gone_fails(self):
        phone = mock.Mock()
        phone.adb.return_value = ""
        with self.assertRaises(AssertionError):
            stops_test.end_process(phone)


class AllowTest(unittest.TestCase):
    """A card that has just come in ignores a tap: update_test.py taps again while it's there, and no longer."""

    def taps(self, *shown):
        phone = mock.Mock()
        phone.find.side_effect = ["card" if there else None for there in shown]
        with mock.patch.object(update_test.time, "sleep"):
            update_test.allow(phone)
        phone.tap.assert_called_once_with("^Allow$", 60)
        return phone.tap_node.call_count

    def test_an_answered_card_is_left_alone(self):
        self.assertEqual(0, self.taps(False))

    def test_a_card_that_is_still_there_is_tapped_again(self):
        self.assertEqual(2, self.taps(True, True, False))

    def test_a_card_that_never_goes_fails(self):
        with self.assertRaisesRegex(AssertionError, "didn't answer"):
            self.taps(*[True] * 5)


class HomeLabelsTest(unittest.TestCase):
    """HomeFromOutsideTest finds these labels on the real Home, so its lists have to be the scripts'."""

    def labels(self, name):
        source = read("feature", "chat", "src", "test", "kotlin", "dev", "locus", "feature", "chat", "HomeFromOutsideTest.kt")
        return re.findall(r'^        "(.+)" to "', source.split(f"private val {name} = listOf(")[1].split("\n    )")[0], re.M)

    def test_the_tour_is_the_same(self):
        self.assertEqual([s.tap for s in release_screens_test.SCREENS], self.labels("tour"))

    def test_the_update_check_taps_the_same(self):
        labels = self.labels("updated")
        self.assertEqual(4, len(labels))
        for label in labels:
            self.assertIn(f'phone.tap("{label}")', read("tools", "update_test.py"))


class ScreensTest(unittest.TestCase):
    """A route or a Settings page that's added must be opened, or left out with a reason."""

    def setUp(self):
        self.opened = {s.route for s in release_screens_test.every(release_screens_test.SCREENS)} | release_screens_test.ON_THE_WAY
        self.left_out = release_screens_test.NOT_OPENED
        self.assertEqual(set(), self.opened & set(self.left_out))

    def test_every_route(self):
        routes = set(re.findall(r"@Serializable data (?:class|object) (\w+)", read("app", "src", "main", "kotlin", "dev", "locus", "Routes.kt")))
        self.assertGreater(len(routes), 20)
        self.assertEqual(routes, {r for r in self.opened | set(self.left_out) if " " not in r})

    def test_every_settings_page(self):
        source = read("feature", "settings", "src", "main", "kotlin", "dev", "locus", "feature", "settings", "SettingsPages.kt")
        pages = set(re.findall(r"^    (\w+)\(R\.string\.", source, re.M)) - {"Hub"}
        self.assertGreater(len(pages), 15)
        listed = {r.removeprefix("Settings page ") for r in self.opened | set(self.left_out) if " " in r}
        self.assertEqual(pages | {"Language"}, listed)  # Language is a sheet

    def test_testing_md_names_what_is_not_opened(self):
        section = read("docs", "TESTING.md").split("## The release build's screens")[1].split("\n## ")[0]
        for name in self.left_out:
            self.assertIn(f"`{name.removeprefix('Settings page ')}`", section)

    def test_a_screen_with_screens_inside_has_a_title_to_come_back_to(self):
        for screen in release_screens_test.every(release_screens_test.SCREENS):
            self.assertEqual(bool(screen.inside), bool(screen.title), screen.tap)

    def test_library_and_setup_are_checked_with_the_same_labels_in_the_unit_tests(self):
        """Those find each label on the real screens in the emulator's window, so a changed text fails there first."""
        def unit_test(module, name):
            return read("feature", module, "src", "test", "kotlin", "dev", "locus", "feature", module, f"{name}.kt")

        library, setup = unit_test("library", "LibraryOnTheEmulatorTest"), unit_test("onboarding", "SetupOnTheEmulatorTest")
        kinds = next(s for s in release_screens_test.SCREENS if s.route == "LibraryRoute")
        self.assertIn(f'"{kinds.text}"', library)
        for kind in kinds.inside:
            self.assertIn(f'"{kind.tap}" to "{kind.text}"', library)
        for label in (update_test.NOTE, update_test.NOTE_TEXT):
            self.assertIn(label, library)
        labels = re.findall(r'phone\.(?:tap|wait)\("([^"]+)"', inspect.getsource(app_driver.set_up))
        self.assertGreater(len(labels), 6)
        persona = next(s for s in release_screens_test.every(release_screens_test.SCREENS) if s.route == "PersonaRoute")
        for label in (*labels, persona.text):
            self.assertIn(f'"{label}"', setup)

    def test_the_list_asks_for_every_screen(self):
        screens = len(list(release_screens_test.every(release_screens_test.SCREENS)))
        self.assertEqual(screens, CHECKS["release-opens-every-screen"]["min_tests"])


class TourTest(unittest.TestCase):
    """The tour goes on after a problem, and counts only what opened."""

    class Phone:
        """A stand-in with home > a (> b) and c."""

        SHOWS = {"home": ["Insights: "], "a": ["A", "in a"], "b": ["in b"], "c": ["in c"]}
        DOORS = {("home", "a"), ("a", "b"), ("home", "c")}

        def __init__(self, crash_on=None):
            self.trail, self.crash_on, self.log = ["home"], crash_on, []

        def home(self):
            self.trail = ["home"]

        def tap(self, pattern, *_, **__):
            if (self.trail[-1], pattern) not in self.DOORS:
                raise AssertionError(f"Not on screen: {pattern}")
            self.trail.append(pattern)
            if pattern == self.crash_on:
                self.log.append("Process: dev.locus, PID: 1")
                self.trail = ["launcher"]

        def find(self, pattern):
            return next((t for t in self.SHOWS.get(self.trail[-1], []) if re.search(pattern, t)), None)

        def shows(self, pattern, _):
            return self.find(pattern) is not None

        def wait(self, pattern, *_, **__):
            if self.find(pattern) is None:
                raise AssertionError(f"Not on screen: {pattern}")

        def back(self):
            self.trail.pop()

        def hide_keyboard(self):
            pass

        def save_screen(self, name):
            pass

    def tour(self, phone, b_text="^in b$"):
        screen = release_screens_test.Screen
        with mock.patch.object(release_screens_test, "crashes", lambda p: list(p.log)), contextlib.redirect_stdout(io.StringIO()):
            tour = release_screens_test.Tour(phone)
            for s in (screen("a", "^in a$", "A", title="^A$", inside=[screen("b", b_text, "B")]), screen("c", "^in c$", "C")):
                tour.visit(s)
        return tour

    def test_all_open(self):
        tour = self.tour(self.Phone())
        self.assertEqual((["a", "a > b", "c"], []), (tour.opened, tour.problems))

    def test_a_missing_label_is_named_and_the_rest_still_opens(self):
        tour = self.tour(self.Phone(), b_text="^elsewhere$")
        self.assertEqual(["a", "c"], tour.opened)
        self.assertEqual(1, len(tour.problems))
        self.assertIn("a > b: Not on screen: ^elsewhere$", tour.problems[0])

    def test_a_crash_is_named_and_the_rest_still_opens(self):
        tour = self.tour(self.Phone(crash_on="b"))
        self.assertEqual(["a", "c"], tour.opened)
        self.assertEqual(["a > b: Locus crashed or froze: Process: dev.locus, PID: 1"], tour.problems)


    def test_out_of_time_ends_the_tour(self):
        phone = self.Phone()
        phone.wait = lambda *_, **__: app_driver.stopped()  # as SIGTERM does, in the middle of a step
        with self.assertRaises(app_driver.OutOfTime):
            self.tour(phone)


class ListTest(unittest.TestCase):
    def test_the_counts_are_read_from_what_the_scripts_print(self):
        for check, line in (("update-lane", "The update kept everything: 8 things checked."), ("release-opens-every-screen", "41 screens opened."),
                            ("stops", "Every stop held: 4 things checked.")):
            self.assertEqual(re.findall(r"\d+", line), re.findall(CHECKS[check]["count"]["output"], f"x\n{line}\ny"))
            self.assertEqual([], re.findall(CHECKS[check]["count"]["output"], "7 of 41 screens opened. Problems:"))

    def test_the_real_key_is_never_named(self):
        for path in ("tools/release_apks.sh", ".github/workflows/update-test.yml"):
            for word in ("LOCUS_KEYSTORE", "secrets.", "environment:"):
                self.assertNotIn(word, read(*path.split("/")))


if __name__ == "__main__":
    unittest.main()

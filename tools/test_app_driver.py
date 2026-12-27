"""Tests for tools/app_driver.py and update_test.py, without an
emulator. Run: python3 -m unittest discover -s tools -p 'test_*.py'"""

import argparse
import contextlib
import io
import json
import os
import re
import sys
import tempfile
import unittest
import urllib.request
from unittest import mock

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import app_driver  # noqa: E402
import prerelease  # noqa: E402
import update_test  # noqa: E402

CHECKS = {c["id"]: c for c in prerelease.load_list()["checks"]}


def read(*path):
    with open(os.path.join(prerelease.ROOT, *path), encoding="utf-8") as f:
        return f.read()


class SerialTest(unittest.TestCase):
    def test_only_emulators(self):
        for script, rest in ((update_test, ["--old", "a.apk", "--new", "b.apk"]),):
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


class ListTest(unittest.TestCase):
    def test_the_counts_are_read_from_what_the_scripts_print(self):
        count = CHECKS["update-lane"]["count"]["output"]
        self.assertEqual(["8"], re.findall(count, "x\nThe update kept everything: 8 things checked.\ny"))

    def test_the_real_key_is_never_named(self):
        for path in ("tools/release_apks.sh", ".github/workflows/update-test.yml"):
            for word in ("LOCUS_KEYSTORE", "secrets.", "environment:"):
                self.assertNotIn(word, read(*path.split("/")))


if __name__ == "__main__":
    unittest.main()

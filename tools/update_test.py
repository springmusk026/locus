#!/usr/bin/env python3
"""Updates Locus from an older release to a new build and checks that nothing is lost (docs/TESTING.md).

  tools/update_test.py --serial emulator-5554 --old locus-0.5.0.apk --new locus-new.apk

Both are release builds signed with the same throwaway key (never the real one), so this drives the app
from outside, as a person would: it sets up a model server, chats, adds a scheduled task and picks the dark
theme in the old version, installs the new one over it, and looks for all of it again. The model is a small
server in this script, which the emulator reaches at 10.0.2.2. The saved key counts as kept when the new
version sends the same one.

Emulators only: it removes dev.locus first, so it refuses any serial that isn't emulator-NNNN.
Needs only Python and adb.
"""

import argparse
import hashlib
import json
import os
import re
import signal
import subprocess
import sys
import threading
import time
import xml.etree.ElementTree as ET
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

PACKAGE = "dev.locus"
ACTIVITY = f"{PACKAGE}/.MainActivity"
KEY = "sk-fake-update-test-4821"
MODEL = "update-test-model"
FIRST, FIRST_REPLY = "alpha before the update", "Reply from before the update."
SECOND, SECOND_REPLY = "bravo after the update", "Reply from after the update."
TASK = "Update lane task"


class FakeModel:
    """An OpenAI-compatible server: a model list, and a fixed reply to each of the two messages."""

    def __init__(self):
        self.requests = []  # (authorization, body)
        model = self

        class Handler(BaseHTTPRequestHandler):
            def log_message(self, *args):
                pass

            def send(self, kind, body):
                self.send_response(200)
                self.send_header("Content-Type", kind)
                self.send_header("Content-Length", str(len(body)))
                self.end_headers()
                self.wfile.write(body)

            def do_GET(self):
                self.send("application/json", json.dumps({"object": "list", "data": [{"id": MODEL, "object": "model"}]}).encode())

            def do_POST(self):
                body = json.loads(self.rfile.read(int(self.headers.get("Content-Length", 0))) or "{}")
                model.requests.append((self.headers.get("Authorization"), body))
                said = json.dumps(body.get("messages", []))
                reply = SECOND_REPLY if SECOND in said else FIRST_REPLY if FIRST in said else "OK"
                base = {"id": "r", "object": "chat.completion", "created": 1, "model": MODEL}
                usage = {"prompt_tokens": 5, "completion_tokens": 5, "total_tokens": 10}
                if not body.get("stream"):
                    choice = {"index": 0, "message": {"role": "assistant", "content": reply}, "finish_reason": "stop"}
                    return self.send("application/json", json.dumps({**base, "choices": [choice], "usage": usage}).encode())
                base["object"] = "chat.completion.chunk"
                chunks = [
                    {**base, "choices": [{"index": 0, "delta": {"role": "assistant", "content": reply}, "finish_reason": None}]},
                    {**base, "choices": [{"index": 0, "delta": {}, "finish_reason": "stop"}], "usage": usage},
                ]
                self.send("text/event-stream", ("".join(f"data: {json.dumps(c)}\n\n" for c in chunks) + "data: [DONE]\n\n").encode())

        self.server = ThreadingHTTPServer(("127.0.0.1", 0), Handler)
        self.url = f"http://10.0.2.2:{self.server.server_port}/v1"
        threading.Thread(target=self.server.serve_forever, daemon=True).start()

    def asked(self, text):
        """The requests that held [text]."""
        return [(auth, body) for auth, body in self.requests if text in json.dumps(body)]


class Phone:
    def __init__(self, serial, out):
        self.serial, self.out, self.shots = serial, out, 0

    def adb(self, *args, check=True, timeout=180):
        done = subprocess.run(["adb", "-s", self.serial, *args], capture_output=True, text=True, timeout=timeout)
        if check and done.returncode != 0:
            raise AssertionError(f"adb {' '.join(args)}: {done.stdout}{done.stderr}")
        return done.stdout

    def nodes(self):
        """What's on screen: each node with its text, description, class, checked state and bounds."""
        raw = self.adb("exec-out", "uiautomator", "dump", "/dev/tty", check=False)
        end = raw.rfind("</hierarchy>")
        if end < 0:
            return []
        raw = raw[raw.find("<"):end + len("</hierarchy>")]
        self.last = raw
        return list(ET.fromstring(raw).iter("node"))

    def save_screen(self, name):
        self.shots += 1
        self.nodes()
        with open(os.path.join(self.out, f"{self.shots:02d}-{name}.xml"), "w", encoding="utf-8") as f:
            f.write(getattr(self, "last", ""))

    @staticmethod
    def says(node, pattern):
        return any(re.search(pattern, node.get(a) or "") for a in ("text", "content-desc"))

    def find(self, pattern):
        return next((n for n in self.nodes() if self.says(n, pattern)), None)

    def wait(self, pattern, seconds=30, scroll=False):
        """The first node whose text or description matches; [scroll] looks further down the page too."""
        deadline = time.monotonic() + seconds
        while time.monotonic() < deadline:
            node = self.find(pattern)
            if node is not None:
                return node
            if scroll:
                self.swipe(0.7, 0.4)
        raise AssertionError(f"Not on screen after {seconds} s: {pattern}")

    def swipe(self, start, end):
        width, height = self.size()
        self.adb("shell", "input", "swipe", str(width // 2), str(int(height * start)), str(width // 2), str(int(height * end)), "400")

    def size(self):
        width, height = re.findall(r"(\d+)x(\d+)", self.adb("shell", "wm", "size"))[-1]
        return int(width), int(height)

    def tap_node(self, node):
        left, top, right, bottom = map(int, re.findall(r"\d+", node.get("bounds")))
        self.adb("shell", "input", "tap", str((left + right) // 2), str((top + bottom) // 2))

    def tap(self, pattern, seconds=30, scroll=False):
        self.tap_node(self.wait(pattern, seconds, scroll))

    def fields(self):
        return [n for n in self.nodes() if n.get("class") == "android.widget.EditText"]

    def fill(self, index, text):
        """Types [text] in the [index]th text field on screen."""
        deadline = time.monotonic() + 20
        while len(self.fields()) <= index:
            if time.monotonic() > deadline:
                raise AssertionError(f"No text field {index} on screen")
        self.tap_node(self.fields()[index])
        self.adb("shell", "input", "text", "'" + text.replace(" ", "%s") + "'")
        self.hide_keyboard()

    def hide_keyboard(self):
        """It covers what's below, and takes a scroll for swipe typing. Back closes it, when it's really up."""
        deadline = time.monotonic() + 10
        while True:
            # dumpsys can end with an error although it printed the state, so the line itself is what counts.
            shown = re.search(r"mInputShown=(true|false)", self.adb("shell", "dumpsys", "input_method", check=False))
            if shown and shown.group(1) == "false":
                return
            if time.monotonic() > deadline:
                raise AssertionError("The keyboard stayed up" if shown else "Android doesn't say whether the keyboard is up")
            if shown:
                self.adb("shell", "input", "keyevent", "KEYCODE_BACK")

    def open(self, action="android.intent.action.MAIN"):
        self.adb("shell", "am", "start", "-W", "-a", action, "-n", ACTIVITY)

    def home(self):
        """Home, from a fresh start of the app."""
        self.adb("shell", "am", "force-stop", PACKAGE)
        self.open()
        self.wait("^Insights: ")

    def version(self):
        found = re.search(r"versionCode=(\d+).*?versionName=(\S+)", self.adb("shell", "dumpsys", "package", PACKAGE), re.S)
        return f"{found.group(2)} ({found.group(1)})"


def check_installed(phone, apk):
    """The app on the device is [apk]: main carries the last release's version until the next one, so that can't tell."""
    path = phone.adb("shell", "pm", "path", PACKAGE).strip().removeprefix("package:")
    with open(apk, "rb") as f:
        wanted = hashlib.sha256(f.read()).hexdigest()
    if phone.adb("shell", "sha256sum", path).split()[0] != wanted:
        raise AssertionError(f"The installed app isn't {apk}")


def add_data(phone, model):
    """In the old version: a model with a key, a chat, a scheduled task and the dark theme."""
    phone.open()
    phone.tap("^Get started$", 60)
    phone.tap("^I understand that what I ask", 60, scroll=True)
    phone.tap("^Continue$")
    phone.tap("^Custom$", 60, scroll=True)
    phone.wait("^API key$")
    phone.fill(0, model.url)
    phone.fill(1, KEY)
    phone.fill(2, MODEL)
    phone.save_screen("model-filled-in")
    phone.tap("^Save and use$", 60, scroll=True)
    phone.tap("^Quick start$", 60)
    chat(phone, model, FIRST, FIRST_REPLY)

    phone.home()
    phone.tap("^Tasks, none yet$")
    phone.tap("^New task$")
    phone.wait("^What should Locus do")
    phone.fill(0, TASK)
    phone.fill(1, "Say hello")
    phone.save_screen("task-filled-in")
    phone.tap("^Create$", 60, scroll=True)
    phone.wait(f"^{TASK}$")

    phone.home()
    open_appearance(phone)
    phone.tap("^Dark$")
    check_dark(phone)


def chat(phone, model, message, reply, new=True):
    if new:
        phone.open("dev.locus.action.NEW_CHAT")
    phone.fill(0, message)
    phone.tap("^Send$")
    phone.wait(re.escape(reply), 60)


def open_appearance(phone):
    phone.tap("^Settings$")
    phone.tap("^Appearance$", 60, scroll=True)
    phone.wait("^System default$")


def check_dark(phone):
    deadline = time.monotonic() + 15
    while time.monotonic() < deadline:
        chosen = [n for n in phone.nodes() if n.get("checked") == "true"]
        if any(phone.says(inner, "^Dark$") for n in chosen for inner in n.iter("node")):
            return
    raise AssertionError("Dark isn't the chosen theme")


def check_data(phone, model):
    """In the new version: all of it is still there, and the chat goes on with the same key."""
    phone.home()
    phone.save_screen("home-after-update")
    # Locus asks the model for a title, and this one always gives the same reply; the title drops its full stop.
    phone.tap(f"^{FIRST_REPLY.rstrip('.')}$", scroll=True)
    phone.wait(re.escape(FIRST))
    phone.wait(re.escape(FIRST_REPLY))
    print("kept: the chat and its reply")

    chat(phone, model, SECOND, SECOND_REPLY, new=False)
    sent = model.asked(SECOND)
    if not all(auth == f"Bearer {KEY}" for auth, _ in sent):
        raise AssertionError("The new version didn't send the saved key")
    print("kept: the model and its key")
    if not any(FIRST in json.dumps(body) and FIRST_REPLY in json.dumps(body) for _, body in sent):
        raise AssertionError("The chat went on without its earlier messages")
    print("kept: the chat's history, sent with the next message")

    phone.home()
    phone.tap("^Tasks, 1 scheduled$")
    phone.wait(f"^{TASK}$")
    print("kept: the scheduled task, still on")

    phone.home()
    open_appearance(phone)
    check_dark(phone)
    print("kept: the theme")


def crashes(phone):
    """Locus's crashes (Kotlin and native) and its freezes (ANRs), since the logs were cleared."""
    log = phone.adb("logcat", "-b", "crash", "-d")
    found = [line for line in log.splitlines() if f"Process: {PACKAGE}," in line or f">>> {PACKAGE} <<<" in line]
    return found + [line for line in phone.adb("logcat", "-b", "events", "-d").splitlines() if "am_anr" in line and PACKAGE in line]


def stopped(*_):
    raise AssertionError("Stopped from outside: out of time")


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--serial", required=True)
    parser.add_argument("--old", required=True)
    parser.add_argument("--new", required=True)
    parser.add_argument("--out", default="build/update-test", help="where the logs go")
    parser.add_argument("--lose-data", action="store_true", help="clear the app's data after the update: the run must then fail")
    args = parser.parse_args()
    if not re.fullmatch(r"emulator-\d+", args.serial):
        parser.error("--serial must be an emulator: this test removes Locus and its data first")

    os.makedirs(args.out, exist_ok=True)
    phone, model = Phone(args.serial, args.out), FakeModel()
    # A phone tunnelled to localhost can carry an emulator's serial, so the device itself is asked too.
    if "1" not in [phone.adb("shell", "getprop", name).strip() for name in ("ro.boot.qemu", "ro.kernel.qemu")]:
        parser.error(f"{args.serial} doesn't say it's an emulator")
    signal.signal(signal.SIGTERM, stopped)  # `timeout` in CI: still write down what was on screen
    phone.adb("logcat", "-b", "all", "-c", check=False)
    log = open(os.path.join(args.out, "logcat.txt"), "wb")
    logcat = subprocess.Popen(["adb", "-s", args.serial, "logcat", "-b", "all", "-v", "threadtime"], stdout=log)
    try:
        phone.adb("uninstall", PACKAGE, check=False)
        # The emulator's own apps can freeze while it starts, and Android's "isn't responding" would cover Locus.
        # Locus's own crashes and freezes are read from the log (crashes()), dialog or not.
        phone.adb("shell", "settings", "put", "global", "hide_error_dialogs", "1")
        # One that's already up stays: close it. Locus isn't installed yet, so it can't be Locus's.
        while phone.find("isn't responding$"):
            phone.tap("^Close app$")
        # The default virtual device is 320 x 640; a phone's size leaves room for the screens' content.
        phone.adb("shell", "wm", "size", "720x1520")
        phone.adb("shell", "wm", "density", "280")

        phone.adb("install", args.old)
        phone.adb("shell", "pm", "grant", PACKAGE, "android.permission.POST_NOTIFICATIONS")
        check_installed(phone, args.old)
        print("old version:", phone.version())
        add_data(phone, model)

        phone.adb("install", "-r", args.new)
        check_installed(phone, args.new)
        print("new version:", phone.version())
        if args.lose_data:
            phone.adb("shell", "pm", "clear", PACKAGE)
        check_data(phone, model)
        if crashes(phone):
            raise AssertionError("Locus crashed or froze during the run: " + "; ".join(crashes(phone)))
        print("The update kept everything.")
    except Exception:
        phone.save_screen("failed")
        for node in phone.nodes():
            if node.get("text") or node.get("content-desc"):
                print("on screen:", repr(node.get("text")), repr(node.get("content-desc")), node.get("bounds"))
        print("model requests:", len(model.requests))
        raise
    finally:
        phone.adb("shell", "wm", "size", "reset", check=False)
        phone.adb("shell", "wm", "density", "reset", check=False)
        logcat.terminate()
        logcat.wait()
        log.close()


if __name__ == "__main__":
    sys.exit(main())

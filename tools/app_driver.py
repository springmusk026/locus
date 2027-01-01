"""Drives Locus's release build on an emulator from outside, for tools/update_test.py,
tools/release_screens_test.py and tools/stops_test.py (docs/TESTING.md, "Update test" and what follows it).

A release build can't be instrumented by the debug test APK, so this reads the screen with
`uiautomator dump` and acts with `input`, as a person would. It finds things by their English labels.
The model is a small server in this process, which the emulator reaches at 10.0.2.2.

Emulators only: a run removes dev.locus first, so [check_serial] and [on_emulator] refuse anything else.
Needs only Python and adb.
"""

import contextlib
import hashlib
import json
import os
import re
import signal
import subprocess
import threading
import time
import xml.etree.ElementTree as ET
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

PACKAGE = "dev.locus"
ACTIVITY = f"{PACKAGE}/.MainActivity"
KEY = "sk-fake-update-test-4821"
MODEL = "update-test-model"
HOME = "^Insights: "
CHAT = "^Message Locus$"  # the empty message box
OFFLINE = ("adb: device offline", "error: device offline")


def must_fail():
    """Asked to break something on purpose, to see that the test notices (update-test.yml's must_fail)."""
    return os.environ.get("LOCUS_TEST_MUST_FAIL") == "true"


def last_user_text(body):
    """What the newest user message of a chat request says."""
    said = [m.get("content") for m in body.get("messages", []) if m.get("role") == "user"]
    return json.dumps(said[-1]) if said else ""


class FakeModel:
    """An OpenAI-compatible server: a model list, and a fixed reply to each known message.

    [replies]: message to reply, the first that fits counts. [tool_calls]: message to the calls made before its reply, [(tool, arguments)].
    """

    def __init__(self, replies, tool_calls=None):
        self.requests = []  # (authorization, body)
        self.replies, self.tool_calls = replies, tool_calls or {}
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
                message, finish = model.answer(body)
                base = {"id": "r", "object": "chat.completion", "created": 1, "model": MODEL}
                usage = {"prompt_tokens": 5, "completion_tokens": 5, "total_tokens": 10}
                if not body.get("stream"):
                    choice = {"index": 0, "message": message, "finish_reason": finish}
                    return self.send("application/json", json.dumps({**base, "choices": [choice], "usage": usage}).encode())
                base["object"] = "chat.completion.chunk"
                chunks = [
                    {**base, "choices": [{"index": 0, "delta": message, "finish_reason": None}]},
                    {**base, "choices": [{"index": 0, "delta": {}, "finish_reason": finish}], "usage": usage},
                ]
                self.send("text/event-stream", ("".join(f"data: {json.dumps(c)}\n\n" for c in chunks) + "data: [DONE]\n\n").encode())

        self.server = ThreadingHTTPServer(("127.0.0.1", 0), Handler)
        self.url = f"http://10.0.2.2:{self.server.server_port}/v1"
        threading.Thread(target=self.server.serve_forever, daemon=True).start()

    def answer(self, body):
        """(the assistant message, why it ended) for one chat request.

        By the newest user message only: the system prompt can quote other chats. The calls go out only
        where every tool they need is offered and none has answered yet, so never for a title.
        """
        said = last_user_text(body)
        known = next((text for text in self.replies if text in said), None)
        calls = self.tool_calls.get(known, [])
        offered = {t.get("function", {}).get("name") for t in body.get("tools") or []}
        if calls and {tool for tool, _ in calls} <= offered and not any(m.get("role") == "tool" for m in body["messages"]):
            made = [{"index": i, "id": f"call_{i}", "type": "function", "function": {"name": tool, "arguments": json.dumps(arguments)}}
                    for i, (tool, arguments) in enumerate(calls)]
            return {"role": "assistant", "content": None, "tool_calls": made}, "tool_calls"
        return {"role": "assistant", "content": self.replies.get(known, "OK")}, "stop"

    def asked(self, text):
        """The requests that held [text]."""
        return [(auth, body) for auth, body in self.requests if text in json.dumps(body)]


class Phone:
    def __init__(self, serial, out):
        self.serial, self.out, self.shots = serial, out, 0

    def adb(self, *args, check=True, timeout=180):
        for wait in (2, 5, 10, 20, 0):
            done = subprocess.run(["adb", "-s", self.serial, *args], capture_output=True, text=True, timeout=timeout)
            # An emulator on a busy runner drops off adb for a moment. adb then refuses the command before it runs,
            # so sending it again can't tap or type twice. A connection lost midway says something else, and fails.
            if done.returncode == 0 or done.stderr.strip() not in OFFLINE or not wait:
                break
            print(f"The emulator is offline to adb; trying again in {wait} s.")
            time.sleep(wait)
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

    def shows(self, pattern, seconds):
        """Whether [pattern] comes on screen within [seconds]."""
        deadline = time.monotonic() + seconds
        while self.find(pattern) is None:
            if time.monotonic() > deadline:
                return False
        return True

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
        """Types [text] in the [index]th text field on screen, once the keyboard is up: letters sent while it opens can land in another order."""
        deadline = time.monotonic() + 20
        while len(self.fields()) <= index:
            if time.monotonic() > deadline:
                raise AssertionError(f"No text field {index} on screen")
        self.tap_node(self.fields()[index])
        deadline = time.monotonic() + 10
        while self.keyboard() is not True and time.monotonic() < deadline:
            time.sleep(0.2)
        self.adb("shell", "input", "text", "'" + text.replace(" ", "%s") + "'")
        self.hide_keyboard()

    def keyboard(self):
        """Whether the keyboard is up; None when Android doesn't say."""
        # dumpsys can end with an error although it printed the state, so the line itself is what counts.
        shown = re.search(r"mInputShown=(true|false)", self.adb("shell", "dumpsys", "input_method", check=False))
        return shown and shown.group(1) == "true"

    def hide_keyboard(self):
        """It covers what's below, and takes a scroll for swipe typing. Back closes it, when it's really up."""
        deadline = time.monotonic() + 10
        while True:
            shown = self.keyboard()
            if shown is False:
                return
            if time.monotonic() > deadline:
                raise AssertionError("The keyboard stayed up" if shown else "Android doesn't say whether the keyboard is up")
            if shown:
                self.back()

    def back(self):
        self.adb("shell", "input", "keyevent", "KEYCODE_BACK")

    def open(self, action="android.intent.action.MAIN"):
        self.adb("shell", "am", "start", "-W", "-a", action, "-n", ACTIVITY)

    def home(self):
        """Home, from a fresh start of the app."""
        self.adb("shell", "am", "force-stop", PACKAGE)
        self.open()
        self.wait(HOME)

    def version(self):
        """The installed Locus's (versionName, versionCode)."""
        found = re.search(r"versionCode=(\d+).*?versionName=(\S+)", self.adb("shell", "dumpsys", "package", PACKAGE), re.S)
        return found.group(2), found.group(1)


def check_installed(phone, apk):
    """The app on the device is [apk]: main carries the last release's version until the next one, so that can't tell."""
    path = phone.adb("shell", "pm", "path", PACKAGE).strip().removeprefix("package:")
    with open(apk, "rb") as f:
        wanted = hashlib.sha256(f.read()).hexdigest()
    if phone.adb("shell", "sha256sum", path).split()[0] != wanted:
        raise AssertionError(f"The installed app isn't {apk}")


def crashes(phone):
    """Locus's crashes (Kotlin and native) and its freezes (ANRs), since the logs were cleared."""
    log = phone.adb("logcat", "-b", "crash", "-d")
    with open(os.path.join(phone.out, "crashes.txt"), "w", encoding="utf-8") as f:
        f.write(log)  # the stack traces, whatever logcat.txt missed
    found = [line for line in log.splitlines() if f"Process: {PACKAGE}," in line or f">>> {PACKAGE} <<<" in line]
    return found + [line for line in phone.adb("logcat", "-b", "events", "-d").splitlines() if "am_anr" in line and PACKAGE in line]


def install(phone, apk, update=False):
    phone.adb("install", *(["-r"] if update else []), apk)
    if not update:  # an update keeps it
        phone.adb("shell", "pm", "grant", PACKAGE, "android.permission.POST_NOTIFICATIONS")
    check_installed(phone, apk)


def set_up(phone, model):
    """A first start: through setup's screens, with [model] saved as a provider of its own."""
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
    phone.wait(f"{HOME}|{CHAT}", 60)  # home up to 0.6, a chat since: done, so what comes next doesn't meet setup's end


def send(phone, message, new=True):
    if new:
        phone.open("dev.locus.action.NEW_CHAT")
    phone.fill(0, message)
    phone.tap("^Send$")


def chat(phone, message, reply, new=True):
    send(phone, message, new)
    phone.wait(re.escape(reply), 60)


def check_serial(parser, serial):
    """Ends the script unless [serial] is written as an emulator's."""
    if not re.fullmatch(r"emulator-[0-9]+", serial):
        parser.error("--serial must be an emulator (emulator-NNNN): this test removes Locus and its data first")


class OutOfTime(Exception):
    """Not an AssertionError: the tour notes those and goes on."""


def stopped(*_):
    raise OutOfTime("Stopped from outside: out of time")


@contextlib.contextmanager
def saved_log(serial, path):
    """Saves logcat in [path]. `adb logcat` ends when the emulator drops off adb, so it's started again from the last time saved."""
    over, started = threading.Event(), []

    def follow():
        since = []
        while not over.is_set():
            with open(path, "ab") as log:
                started.append(subprocess.Popen(["adb", "-s", serial, "logcat", "-b", "all", "-v", "threadtime", *since], stdout=log))
                if over.is_set():
                    started[-1].terminate()
                started[-1].wait()
                log.write(b"\n")  # it can end in the middle of a line
            with open(path, "rb") as log:
                log.seek(max(0, os.path.getsize(path) - 65536))
                times = re.findall(rb"^\d\d-\d\d \d\d:\d\d:\d\d\.\d{3}", log.read(), re.M)
            since = ["-T", times[-1].decode()] if times else since
            over.wait(1)

    open(path, "wb").close()
    thread = threading.Thread(target=follow, daemon=True)
    thread.start()
    try:
        yield
    finally:
        over.set()
        if started:
            started[-1].terminate()
        thread.join()


@contextlib.contextmanager
def on_emulator(parser, serial, out, model):
    """A [Phone] without Locus, at a phone's size. Saves logcat, and on a failure what was on screen, in [out]."""
    check_serial(parser, serial)
    os.makedirs(out, exist_ok=True)
    phone = Phone(serial, out)
    # A phone tunnelled to localhost can carry an emulator's serial, so the device itself is asked too.
    if "1" not in [phone.adb("shell", "getprop", name).strip() for name in ("ro.boot.qemu", "ro.kernel.qemu")]:
        parser.error(f"{serial} doesn't say it's an emulator")
    signal.signal(signal.SIGTERM, stopped)  # `timeout` in CI: still write down what was on screen
    phone.adb("logcat", "-b", "all", "-c", check=False)
    with saved_log(serial, os.path.join(out, "logcat.txt")):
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
            yield phone
            if crashes(phone):
                raise AssertionError("Locus crashed or froze during the run: " + "; ".join(crashes(phone)))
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

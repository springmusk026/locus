#!/usr/bin/env python3
"""Ends a release build in the middle of a task, and restores a backup through its own buttons (docs/TESTING.md).

  tools/stops_test.py --serial emulator-5554 --apk locus-new.apk

The device suite can end its process only with the test itself, and restores without the buttons. This drives the
app from outside, as a person would (tools/app_driver.py). Twice it has the agent work with Locus in the background
and ends the process with SIGKILL, as Android does when it needs the memory: once after a step, once while an
approval waits. Then it makes a backup with Android's own file picker, goes on using Locus, and restores the backup:
a wrong password first, then the right one, and Locus restarts itself.

Emulators only: it removes dev.locus first, so it refuses any serial that isn't emulator-NNNN.
Needs only Python and adb.
"""

import argparse
import re
import sys
import threading
import time

from app_driver import PACKAGE, FakeModel, chat, install, last_user_text, must_fail, on_emulator, send, set_up
from update_test import allow, make_backup, pick_backup, unlock_backup

CUT, CUT_REPLY = "echo write the first file", "Finished after the stop."
ASKED, ASKED_REPLY = "foxtrot write the second file", "Went on without an answer."
LATER, LATER_REPLY = "golf after the backup", "Reply from after the backup."
WRITTEN, UNANSWERED = "written-once.txt", "never-allowed.txt"
STOPPED = "^This task stopped when Locus was closed"
REPLIES = {CUT: CUT_REPLY, ASKED: ASKED_REPLY, LATER: LATER_REPLY}
TOOL_CALLS = {
    CUT: [("write_file", {"path": WRITTEN, "content": "one\n"})],
    ASKED: [("write_file", {"path": UNANSWERED, "content": "two\n"})],
}


class HeldModel(FakeModel):
    """Keeps the answer after [CUT]'s first step back until [open] is set, so Locus is ended in the middle of the task."""

    def __init__(self):
        self.held, self.open = threading.Event(), threading.Event()
        super().__init__(REPLIES, TOOL_CALLS)

    def answer(self, body):
        if CUT in last_user_text(body) and results(body) and not self.open.is_set():
            self.held.set()
            self.open.wait()
        return super().answer(body)


def results(body):
    """How many tool results a chat request carries."""
    return sum(m.get("role") == "tool" for m in body.get("messages", []))


def pid(phone):
    return phone.adb("shell", "pidof", PACKAGE, check=False).strip()


def until(what, met, seconds=30):
    deadline = time.monotonic() + seconds
    while not met():
        if time.monotonic() > deadline:
            raise AssertionError(f"Not after {seconds} s: {what}")
        time.sleep(0.5)


def working_in_background(phone):
    """Home, and Locus's service keeps the task going in the foreground state."""
    phone.adb("shell", "input", "keyevent", "KEYCODE_HOME")
    until("the service in the foreground", lambda: "isForeground=true" in phone.adb("shell", "dumpsys", "activity", "services", PACKAGE))


def end_process(phone):
    """SIGKILL, from root: nothing in Locus gets to run. Not force-stop, which also takes its alarms and notifications."""
    old = pid(phone)
    if not old:
        raise AssertionError("Locus wasn't running any more")
    phone.adb("shell", "su", "0", "kill", "-9", *old.split())
    until("the process gone", lambda: pid(phone) != old)


def open_chat(phone, message, reply):
    """From home: a chat is listed under its first message until the model has named it, here after its reply."""
    phone.home()
    phone.tap(f"^({message}|{reply.rstrip('.')})$", scroll=True)
    phone.wait(re.escape(message))


def cut_off_after_a_step(phone, model):
    send(phone, CUT)
    allow(phone)
    if not model.held.wait(60):
        raise AssertionError("The task never got to its second request")
    working_in_background(phone)
    end_process(phone)
    model.open.set()

    asked = len(model.requests)
    open_chat(phone, CUT, CUT_REPLY)
    phone.wait(STOPPED)
    phone.tap("^Continue$")
    phone.wait(re.escape(CUT_REPLY), 60)
    sent = [body for _, body in model.requests[asked:] if CUT in last_user_text(body) and results(body)]
    if not sent:
        raise AssertionError("Continue started over instead of going on after the step")
    made = [call for m in sent[0]["messages"] for call in m.get("tool_calls") or []]
    said = sum(m.get("role") == "user" and CUT in str(m.get("content")) for m in sent[0]["messages"])
    if (len(made), results(sent[0]), said) != (1, 1, 1):
        raise AssertionError(f"After Continue: {len(made)} calls, {results(sent[0])} results, the message {said} times")


def cut_off_while_it_asks(phone):
    send(phone, ASKED)
    phone.wait("^Allow$", 60)
    working_in_background(phone)
    end_process(phone)

    open_chat(phone, ASKED, ASKED_REPLY)
    phone.wait(STOPPED)
    phone.tap("^Continue$")
    phone.wait(re.escape(ASKED_REPLY), 60)
    only_the_allowed_file(phone)


def only_the_allowed_file(phone):
    phone.home()
    phone.tap("^Workspace, files and Linux$")
    phone.wait(f"^{re.escape(WRITTEN)}$", 60, scroll=True)
    if phone.find(f"^{re.escape(UNANSWERED)}$"):
        raise AssertionError("A file nobody allowed was written")


def wrong_password(phone):
    pick_backup(phone)
    phone.fill(0, "Another4821password")
    phone.tap("^Check$")
    phone.wait("^That password doesn't open this backup", 60)
    phone.home()
    phone.wait(f"^{LATER_REPLY.rstrip('.')}$", scroll=True)  # nothing changed


def restore(phone):
    pick_backup(phone)
    unlock_backup(phone)
    old = pid(phone)
    phone.tap("^Restore and restart$", 60, scroll=True)
    until("Locus to restart itself", lambda: pid(phone) not in ("", old), 60)
    phone.home()
    phone.wait(f"^{CUT_REPLY.rstrip('.')}$", scroll=True)
    phone.save_screen("home-after-restore")
    if phone.find(LATER_REPLY.rstrip(".")):
        raise AssertionError("The chat from after the backup is still there")
    only_the_allowed_file(phone)


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--serial", required=True)
    parser.add_argument("--apk", required=True)
    parser.add_argument("--out", default="build/reports/stops", help="where the logs go")
    args = parser.parse_args()

    model = HeldModel()
    done = []
    with on_emulator(parser, args.serial, args.out, model) as phone:
        install(phone, args.apk)
        print("version: {} ({})".format(*phone.version()))
        set_up(phone, model)

        def check(what, step, *rest):
            step(phone, *rest)
            done.append(what)
            print("held:", what)

        check("a task ended after a step goes on, and the step isn't done again", cut_off_after_a_step, model)
        check("a task ended while it asked does nothing without an answer", cut_off_while_it_asks)
        make_backup(phone)
        chat(phone, LATER, LATER_REPLY)
        phone.wait(f"^{LATER_REPLY.rstrip('.')}$")
        check("a wrong password changes nothing", wrong_password)
        if must_fail():
            phone.adb("shell", "pm", "clear", PACKAGE)
        check("the backup is back after Locus restarted itself", restore)
    print(f"Every stop held: {len(done)} things checked.")


if __name__ == "__main__":
    sys.exit(main())

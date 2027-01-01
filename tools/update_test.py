#!/usr/bin/env python3
"""Updates Locus from an older release to a new build and checks that nothing is lost (docs/TESTING.md).

  tools/update_test.py --serial emulator-5554 --old locus-0.6.1.apk --new locus-new.apk

Both are release builds signed with the same throwaway key (never the real one; tools/release_apks.sh), so
this drives the app from outside, as a person would (tools/app_driver.py): in the old version it sets up a
model server, chats, has the agent save a memory note and write a file, adds a scheduled task, picks the dark
theme and makes a backup. It installs the new version over it and looks for all of it again. The saved key
counts as kept when the new version sends the same one, the backup when the new version opens it.

Emulators only: it removes dev.locus first, so it refuses any serial that isn't emulator-NNNN.
Needs only Python and adb.
"""

import argparse
import json
import re
import sys
import time

from app_driver import KEY, PACKAGE, FakeModel, chat, install, must_fail, on_emulator, send, set_up

FIRST, FIRST_REPLY = "alpha before the update", "Reply from before the update."
SECOND, SECOND_REPLY = "bravo after the update", "Reply from after the update."
SAVE, SAVE_REPLY = "charlie save a note and a file", "Saved both of them."
TASK = "Update lane task"
NOTE, NOTE_TEXT = "harbour hours", "The harbour opens at seven."
FILE, FILE_TEXT = "tide-table.txt", "High water at noon."
PASSWORD = "Tide4821harbourQ"  # made up, for a backup that only this run opens
BACKUP = r"^locus-[0-9-]+\.locusbackup"
REPLIES = {SECOND: SECOND_REPLY, SAVE: SAVE_REPLY, FIRST: FIRST_REPLY}
TOOL_CALLS = {SAVE: [
    ("memory_save", {"topic": NOTE, "summary": "When the harbour opens", "content": NOTE_TEXT}),
    ("write_file", {"path": FILE, "content": FILE_TEXT + "\n"}),
]}


def add_data(phone, model):
    """In the old version: a model with a key, a chat, a note, a file, a scheduled task, the dark theme and a backup."""
    set_up(phone, model)
    chat(phone, FIRST, FIRST_REPLY)

    send(phone, SAVE)
    allow(phone)  # Writing a file asks; saving a note doesn't.
    phone.wait(re.escape(SAVE_REPLY), 60)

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

    # Last, and with everything looked at once here: a check that can't find something in the old version
    # would otherwise blame the update.
    check_note_and_file(phone)
    make_backup(phone)


def allow(phone):
    """Allows what's asked. A card that has just come in takes no answer for a moment (docs/design/approvals-waiting.md), so while it's still there it's tapped again."""
    phone.tap("^Allow$", 60)
    for _ in range(5):
        time.sleep(2)  # an answered card is gone by then
        card = phone.find("^Allow$")
        if card is None:
            return
        phone.tap_node(card)
    raise AssertionError("Allow didn't answer the approval")


def check_note_and_file(phone):
    phone.home()
    phone.tap("^Library(,|$)")
    phone.tap(f"(?i)^{NOTE}$", 60, scroll=True)
    phone.wait(re.escape(NOTE_TEXT), scroll=True)
    phone.home()
    phone.tap("^Workspace, files and Linux$")
    phone.tap(f"^{re.escape(FILE)}$", 60, scroll=True)
    phone.wait(re.escape(FILE_TEXT))


def open_backup_page(phone):
    phone.home()
    phone.tap("^Settings$")
    phone.tap("^Backup (&|and) restore$", 60, scroll=True)  # "&" up to 0.6
    phone.wait("^Back up now$")


def make_backup(phone):
    """Settings → Backup & restore, saved with Android's own file picker where it opens (Downloads)."""
    open_backup_page(phone)
    phone.tap("^Include workspace files$")
    phone.tap("^Back up now$")
    phone.wait("^Backup password$")
    phone.fill(0, PASSWORD)
    phone.fill(1, PASSWORD)
    for _ in range(2):
        phone.tap("^Show password$")
    phone.save_screen("backup-password")
    typed = [field.get("text") for field in phone.fields()]
    if typed != [PASSWORD, PASSWORD]:
        raise AssertionError(f"The test typed the backup password wrong: {typed}")
    phone.tap("^Choose where to save$", scroll=True)
    phone.wait(BACKUP)  # the name Locus suggests
    phone.hide_keyboard()
    phone.save_screen("backup-picker")
    phone.tap("(?i)^save$")
    phone.wait("^Backup saved: ", 60, scroll=True)


def pick_backup(phone):
    """Settings → Backup & restore → Restore from a backup, up to where Locus asks for the password."""
    open_backup_page(phone)
    phone.tap("^Restore from a backup$", 60, scroll=True)
    if not phone.shows(BACKUP, 15):  # the picker opened somewhere else
        phone.save_screen("restore-picker")
        phone.tap("^Show roots$")
        phone.tap("^Downloads$")
    phone.tap(BACKUP)
    phone.wait("^Open backup$")


def unlock_backup(phone):
    """The password, and the page that says what's in the backup."""
    phone.fill(0, PASSWORD)
    phone.tap("^Check$")
    phone.wait("^Restore this backup\\?$", 60)
    phone.save_screen("backup-opened")


def check_backup(phone, old_name):
    """The new version opens the old one's backup with its password and reads every part. It isn't restored."""
    pick_backup(phone)
    unlock_backup(phone)
    phone.wait(f"^Locus {re.escape(old_name)}$", scroll=True)
    phone.wait("^Workspace files$", scroll=True)


def open_appearance(phone):
    phone.tap("^Settings$")
    phone.tap("^Appearance( and language)?$", 60, scroll=True)  # the short name up to 0.6
    phone.wait("^Pure black$")


def check_dark(phone):
    deadline = time.monotonic() + 15
    while time.monotonic() < deadline:
        chosen = [n for n in phone.nodes() if n.get("checked") == "true"]
        if any(phone.says(inner, "^Dark$") for n in chosen for inner in n.iter("node")):
            return
    raise AssertionError("Dark isn't the chosen theme")


def check_data(phone, model, old_name):
    """In the new version: all of it is still there, and the chat goes on with the same key. Returns what was kept."""
    kept = []

    def note(what):
        kept.append(what)
        print("kept:", what)

    phone.home()
    phone.save_screen("home-after-update")
    # Locus asks the model for a title, and this one always gives the same reply; the title drops its full stop.
    phone.tap(f"^{FIRST_REPLY.rstrip('.')}$", scroll=True)
    phone.wait(re.escape(FIRST))
    phone.wait(re.escape(FIRST_REPLY))
    note("the chat and its reply")

    chat(phone, SECOND, SECOND_REPLY, new=False)
    sent = model.asked(SECOND)
    if not sent or not all(auth == f"Bearer {KEY}" for auth, _ in sent):
        raise AssertionError("The new version didn't send the saved key")
    note("the model and its key")
    if not any(FIRST in json.dumps(body["messages"]) and FIRST_REPLY in json.dumps(body["messages"]) for _, body in sent):
        raise AssertionError("The chat went on without its earlier messages")
    note("the chat's history, sent with the next message")

    check_note_and_file(phone)
    note("the memory note")
    note("the workspace file")

    phone.home()
    phone.tap("^Tasks, 1 scheduled$")
    phone.wait(f"^{TASK}$")
    note("the scheduled task, still on")

    phone.home()
    open_appearance(phone)
    check_dark(phone)
    note("the theme")

    check_backup(phone, old_name)
    note("the backup, which the new version opens")
    return kept


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--serial", required=True)
    parser.add_argument("--old", required=True)
    parser.add_argument("--new", required=True)
    parser.add_argument("--out", default="build/reports/update-test", help="where the logs go")
    parser.add_argument("--lose-data", action="store_true", help="clear the app's data after the update: the run must then fail")
    args = parser.parse_args()

    model = FakeModel(REPLIES, TOOL_CALLS)
    with on_emulator(parser, args.serial, args.out, model) as phone:
        install(phone, args.old)
        old_name, old_code = phone.version()
        print(f"old version: {old_name} ({old_code})")
        add_data(phone, model)

        install(phone, args.new, update=True)
        print("new version: {} ({})".format(*phone.version()))
        if args.lose_data or must_fail():
            phone.adb("shell", "pm", "clear", PACKAGE)
        kept = check_data(phone, model, old_name)
    print(f"The update kept everything: {len(kept)} things checked.")


if __name__ == "__main__":
    sys.exit(main())

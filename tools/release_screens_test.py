#!/usr/bin/env python3
"""Opens the main screens of a release build and fails on a crash or a missing label (docs/TESTING.md).

  tools/release_screens_test.py --serial emulator-5554 --apk locus-new.apk

R8 only runs for release builds, so a class it removed or renamed by mistake shows up only there. The debug
test APK can't run in a release build, so this drives the app from outside (tools/app_driver.py): it goes
through setup, chats with the script's own model server, then opens what's in SCREENS one after another, by
its English label, as a person would. Each must show a text of its own, and back must return to where it was
opened. What isn't opened is in NOT_OPENED, with why; tools/test_app_driver.py fails when a route or a
Settings page is in neither.

Emulators only: it removes dev.locus first, so it refuses any serial that isn't emulator-NNNN.
Needs only Python and adb.
"""

import argparse
import sys
from dataclasses import dataclass, field

from app_driver import HOME, FakeModel, chat, crashes, install, must_fail, on_emulator, set_up

MESSAGE, REPLY = "delta to the release build", "Reply in the release build."
# Locus asks the model for a title, and this one always gives the same reply; the title drops its full stop.
TITLE = f"^{REPLY.rstrip('.')}$"


@dataclass
class Screen:
    """A screen opened by tapping [tap], where it shows [text], which its parent doesn't."""

    tap: str
    text: str
    route: str  # in Routes.kt, or "Settings page X" for one of the pages inside Settings
    title: str = ""  # what the bar says while its [inside] screens open; empty for one without any
    inside: list = field(default_factory=list)
    low: bool = False  # [text] is further down the page
    tab: bool = False  # a tab: its parent's bar stays, and back leaves both


def page(tap, text, name, **more):
    return Screen(f"^{tap}$", text, f"Settings page {name}", **more)


SETTINGS = [
    page("Models and network", "^Providers$", "Models", title="^Models and network$", inside=[
        page("Helper model and extras", "^Chat extras$", "Extras"),
        page("Network", "^Default proxy$", "Network"),
        Screen("^On-device models$", "^Discover$", "OnDeviceModelsRoute", low=True, title="^On-device models$", inside=[
            Screen("^Search Hugging Face$", "^Model name, e.g. qwen 2b$", "OnDeviceSearchRoute"),
        ]),
    ]),
    page("Agent", "^Custom instructions$", "Agent", title="^Agent$", inside=[
        Screen("^Agent identity$", "^How should it talk[?]$", "PersonaRoute", low=True),
    ]),
    page("Permissions", "^Safety reviewer$", "Permissions"),
    page("Voice", "^Speaking$", "Voice"),
    page("Battery and heat", "^Right now$", "Battery"),
    page("Phone and automation", "^Calendar Locus may change$", "Phone"),
    page("Integrations", "^Connectors$", "Integrations", low=True),
    page("SSH machines", "^Machines$", "Ssh"),
    page("Saved logins", "^Add a login$", "Logins"),
    page("Appearance and language", "^Pure black$", "Appearance", title="^Appearance and language$", inside=[
        page("Language", "^Español$", "Language"),
    ]),
    page("Backup and restore", "^Back up now$", "Backup"),
    page("About and privacy", "^Where your data goes$", "About", title="^About and privacy$", inside=[
        page("Where your data goes", "^AI models$", "Privacy"),
        page("Diagnostics", "^Tools$", "Diagnostics", title="^Diagnostics$", inside=[
            page("Self-test", "^Checks$", "SelfTest"),
            page("Storage", "^What uses space$", "Storage"),
        ]),
    ]),
]

SCREENS = [
    Screen("^Library(,|$)", "^About you$", "LibraryRoute", title="^Library$", inside=[
        # In the bar's order, each with a text near its top that no other kind has. A waiting tab says "Skills, 1 needs you".
        Screen("^Skills(,|$)", "^No skills yet$", "LibraryRoute", tab=True),
        Screen("^Prompts(,|$)", "^Browse starter prompts$", "LibraryRoute", tab=True),
        Screen("^Connectors(,|$)", "^No connectors yet$", "LibraryRoute", tab=True),
        Screen("^Helpers(,|$)", "^Your helpers$", "LibraryRoute", tab=True),
    ]),
    Screen("^Tasks, none yet$", "^No tasks yet$", "TasksRoute", title="^Scheduled tasks$", inside=[
        Screen("^New task$", "^What should Locus do", "TasksRoute"),
    ]),
    Screen("^Workspace, files and Linux$", "^Connected folders$", "WorkspaceRoute", title="^Workspace$", inside=[
        Screen("^Linux$", "^Linux isn't installed$", "LinuxRoute"),
        Screen("^Browser$", "^Browse on your own$", "BrowserRoute"),
        Screen("^Trash$", "^Trash is empty$", "WorkspaceRoute"),
    ]),
    Screen("^Activity, everything it did$", "^(Nothing yet|Search actions and chats)$", "ActivityRoute"),
    Screen(HOME, "^Counted on this phone from your chats$", "AnalyticsRoute", title="^Insights$", inside=[
        Screen("^Usage & limits$", "^(Providers|Coding agents|Nothing to show yet)$", "UsageLimitsRoute"),
    ]),
    Screen("^Coding agents$", "^Claude, Codex, OpenCode and other coding agents", "AgentsRoute"),
    Screen("^New project$", "^Workspace folder$", "ProjectEditRoute"),
    Screen(TITLE, MESSAGE, "ChatRoute"),
    Screen("^All chats$", "^1 chat$", "ConversationsRoute"),
    Screen("^Settings$", "^Models and network$", "SettingsRoute", title="^Settings$", inside=SETTINGS),
]

# Every other route and Settings page, and why it isn't opened here. The debug build's ScreensOpenTest opens them all.
NOT_OPENED = {
    "ExternalChatRoute": "needs a coding agent, which runs in Linux or on another computer",
    "TerminalCommandRoute": "a coding agent's sign-in opens it",
    "TerminalRoute": "Workspace links to it once Linux is installed (a large download)",
    "LinuxHealthRoute": "needs Linux installed (a large download)",
    "LinuxPackagesRoute": "needs Linux installed (a large download)",
    "OnDeviceModelRoute": "its page asks Hugging Face, so the network would decide the result",
    "ProjectsRoute": "home links to it once there is a project",
    "ProjectRoute": "needs a project",
    "ProjectRulesRoute": "needs a project",
    "Settings page ImportChats": "home and setup link to it; Backup and restore has the same import",
}
# Setup and home are on screen before SCREENS starts.
ON_THE_WAY = {"OnboardingRoute", "ConversationsRoute"}


def every(screens):
    for screen in screens:
        yield screen
        yield from every(screen.inside)


def leave(phone, screen, parent):
    """Back, to [parent]'s bar or home. The first press may only end typing (the browser's address)."""
    for _ in range(3):
        phone.hide_keyboard()
        phone.back()
        if phone.shows(parent.title if parent else HOME, 8) and phone.find(screen.text) is None:
            return
    raise AssertionError(f"Back didn't return to {parent.title if parent else 'home'}")


class Tour:
    def __init__(self, phone):
        self.phone, self.opened, self.problems, self.crashed = phone, [], [], 0

    def open(self, screen):
        self.phone.tap(screen.tap, 60, scroll=True)
        self.phone.wait(screen.text, 40, scroll=screen.low)

    def visit(self, screen, trail=()):
        name = " > ".join(s.tap.strip("^$") for s in (*trail, screen))
        if self.attempt(name, trail, lambda: self.open(screen)):
            self.opened.append(name)
            self.phone.save_screen(f"{screen.route.split()[-1]}")
            print("opened:", name)
            for child in screen.inside:
                self.visit(child, (*trail, screen))
            if not screen.tab:
                self.attempt(name + ", back", trail, lambda: leave(self.phone, screen, trail[-1] if trail else None))

    def attempt(self, name, trail, step):
        """Whether [step] went well. If not, it's noted, and the tour goes on from a fresh start at the end of [trail]."""
        problem = None
        try:
            step()
        except AssertionError as e:
            problem = str(e)
        found = crashes(self.phone)
        if len(found) > self.crashed:
            problem = "Locus crashed or froze: " + "; ".join(found[self.crashed:])
            self.crashed = len(found)
        if problem is None:
            return True
        self.problems.append(f"{name}: {problem}")
        print("PROBLEM:", self.problems[-1])
        self.phone.save_screen("problem")
        self.phone.home()
        for screen in trail:
            self.open(screen)
        return False


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--serial", required=True)
    parser.add_argument("--apk", required=True)
    parser.add_argument("--out", default="build/reports/release-screens", help="where the logs go")
    args = parser.parse_args()

    if must_fail():
        next(s for s in SCREENS if s.route == "ActivityRoute").text = "^No screen says this$"
    model = FakeModel({MESSAGE: REPLY})
    with on_emulator(parser, args.serial, args.out, model) as phone:
        install(phone, args.apk)
        print("version: {} ({})".format(*phone.version()))
        set_up(phone, model)
        chat(phone, MESSAGE, REPLY)
        phone.wait(TITLE)  # or home would show the chat under its first message
        phone.home()
        tour = Tour(phone)
        for screen in SCREENS:
            tour.visit(screen)
        wanted = len(list(every(SCREENS)))
        if tour.problems or len(tour.opened) != wanted:
            raise AssertionError(f"{len(tour.opened)} of {wanted} screens opened. Problems:\n" + "\n".join(tour.problems))
    print(f"{wanted} screens opened.")


if __name__ == "__main__":
    sys.exit(main())

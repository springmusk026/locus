"""Tests for tools/prerelease.py. Run: python3 -m unittest discover -s tools -p 'test_*.py'"""

import contextlib
import copy
import io
import json
import os
import re
import subprocess
import sys
import tempfile
import time
import unittest
from types import SimpleNamespace
from unittest import mock

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import prerelease  # noqa: E402

DATA = prerelease.load_list()
COMMIT = "c" * 40
RUN = "p0123456789ab"
CHECKS = {c["id"]: c for c in DATA["checks"]}
PERSON = [c["id"] for c in DATA["checks"] if c["where"] == "person"]
RUNS = [c["id"] for c in DATA["checks"] if c["where"] != "person"]
DONE = [f"{cid}=Looked at it on the Pixel 8 today" for cid in PERSON]
LIST_REASON = "list-changes=The real repository's tags aren't fetched in CI"
WORKFLOWS = os.path.join(prerelease.ROOT, ".github", "workflows")


def good(cid, **changes):
    """A result that proves [cid] passed on COMMIT in RUN."""
    c = CHECKS[cid]
    r = {"id": cid, "status": "passed", "problems": [], "tests": c.get("min_tests"), "skipped": 0, "commit": COMMIT,
         "apks": {os.path.basename(g).replace("*", "x"): "a" * 64 for g in c.get("apks", [])},
         "proof": {g.replace("*", "x"): "b" * 64 for g in c.get("proof", [])}, "expect": list(c.get("expect", [])),
         "left_out": sorted(c.get("leave_out", {})), "device": "Pixel 8, Android 16, BP2A", "seconds": 12.5, "run_id": RUN}
    r.update(changes)
    return r


def git(root, *args):
    subprocess.run(["git", "-C", root, "-c", "user.email=t@example.com", "-c", "user.name=t", *args],
                   check=True, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)


def make_repo(root, tag="v0.0.1"):
    """A repository with one commit, tagged [tag] (a release from before the list existed)."""
    os.makedirs(root, exist_ok=True)
    git(root, "init", "-q")
    with open(os.path.join(root, "README.md"), "w") as f:
        f.write("x\n")
    with open(os.path.join(root, ".gitignore"), "w") as f:
        f.write("build/\n")
    git(root, "add", ".")
    git(root, "commit", "-q", "-m", "first")
    git(root, "tag", tag)
    return root


def tag_list(root, tag, data):
    """Commits [data] as the list and tags it [tag]."""
    path = os.path.join(root, prerelease.LIST_PATH)
    os.makedirs(os.path.dirname(path), exist_ok=True)
    with open(path, "w") as f:
        json.dump(data, f)
    git(root, "add", ".")
    git(root, "commit", "-q", "-m", tag)
    git(root, "tag", tag)


class Results(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.repo_tmp = tempfile.TemporaryDirectory()
        cls.repo = make_repo(cls.repo_tmp.name)

    @classmethod
    def tearDownClass(cls):
        cls.repo_tmp.cleanup()

    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.dir = self.tmp.name

    def tearDown(self):
        self.tmp.cleanup()

    def put(self, cid, result, name=None, sub=""):
        folder = os.path.join(self.dir, sub)
        os.makedirs(folder, exist_ok=True)
        with open(os.path.join(folder, f"{name or cid}.json"), "w") as f:
            f.write(result if isinstance(result, str) else json.dumps(result))

    def all_good(self, skip=()):
        for cid in RUNS:
            if cid not in skip:
                self.put(cid, good(cid))

    def report(self, asked=("ci", "phone"), jobs=None, reasons=(), done=DONE, previous="v0.0.1"):
        return prerelease.report(DATA, self.dir, COMMIT, RUN, list(asked), jobs, list(reasons), list(done), previous, self.repo)

    def failed_with(self, cid, result, words):
        self.all_good(skip=[cid])
        self.put(cid, result)
        text, code = self.report()
        self.assertEqual(1, code, text)
        self.assertRegex(text, rf"\| [^|]*\({cid}\)[^\n]*{words}")
        return text


class ReportTest(Results):
    def test_everything_fine(self):
        self.all_good()
        text, code = self.report()
        self.assertEqual(0, code, text)
        lines = text.strip().splitlines()
        self.assertEqual("READY", lines[0])
        self.assertEqual("READY", lines[-1])
        self.assertIn(f"Commit {COMMIT}", lines[2])

    def test_missing_file(self):
        self.all_good(skip=["unit-tests"])
        text, code = self.report()
        self.assertEqual(1, code)
        self.assertIn("no result", text)
        self.assertTrue(text.startswith("NOT READY: 1 failed, 0 not run, 0 to check by a person"))

    def test_zero_and_too_few_tests(self):
        self.failed_with("unit-tests", good("unit-tests", tests=0), "no test ran")
        self.failed_with("unit-tests", good("unit-tests", tests=8999), "8999 tests ran, the list asks for at least 9000")
        self.failed_with("unit-tests", good("unit-tests", tests=None), "no test count")

    def test_wrong_commit_and_run(self):
        self.failed_with("lint", good("lint", commit="d" * 40), "ran on commit dddddddddddd")
        self.failed_with("lint", good("lint", run_id="other"), "belongs to run other")

    def test_status_must_be_exactly_passed(self):
        for status in ("failed", "Passed", None, True, "passed "):
            self.failed_with("changelog", good("changelog", status=status), "status|wrong type")

    def test_problems_with_passed_status(self):
        self.failed_with("lint", good("lint", problems=["detekt found 3 issues"]), "reported: detekt found 3 issues")

    def test_garbage_json(self):
        for garbage in ("{not json", "", "[]", "null", '"passed"'):
            self.failed_with("translations", garbage, "unreadable|not a JSON object")

    def test_wrong_field_types(self):
        for tests in ("9000", True, 1.5, -1):
            self.failed_with("unit-tests", good("unit-tests", tests=tests), "field tests has the wrong type")
        self.failed_with("release-build", good("release-build", apks={"a.apk": "short"}), "field apks has the wrong type")
        broken = good("lint")
        del broken["commit"]
        self.failed_with("lint", broken, "field commit is missing")

    def test_duplicate_and_unknown_ids(self):
        self.all_good()
        self.put("lint", good("lint"), sub="again")
        text, code = self.report()
        self.assertEqual(1, code)
        self.assertIn("2 results for one check", text)
        self.tearDown(), self.setUp()
        self.all_good()
        self.put("made-up", good("lint", id="made-up"))
        text, code = self.report()
        self.assertEqual(1, code)
        self.assertIn("a result for made-up, which is not in the list", text)

    def test_id_differs_from_file_name(self):
        self.failed_with("lint", good("changelog"), "the file is named lint but says changelog")

    def test_proof_apks_and_expect_must_be_there(self):
        self.failed_with("lint", good("lint", proof={}), "no proof file for app/build/reports/lint")
        self.failed_with("release-build", good("release-build", apks={}), "no APK for")
        self.failed_with("translations", good("translations", expect=[]), "the output didn't show")

    def test_jobs_failed_but_every_check_passed(self):
        for jobs in ("failure", "cancelled", "skipped"):
            self.tearDown(), self.setUp()
            self.all_good()
            text, code = self.report(jobs=jobs)
            self.assertEqual(1, code, jobs)
            self.assertIn(f"the workflow's jobs ended {jobs}, but no check says so", text)
        text, code = self.report(jobs="success")
        self.assertEqual(0, code)

    def test_jobs_failed_is_judged_by_the_ci_rows_only(self):
        self.all_good(skip=["phone-suite"])  # the phone failed: that says nothing about the CI jobs
        text, code = self.report(jobs="failure")
        self.assertIn("the workflow's jobs ended failure, but no check says so", text)
        text, code = self.report(asked=(), jobs="cancelled")
        self.assertEqual(1, code)
        self.assertIn("the workflow's jobs ended cancelled", text)
        self.tearDown(), self.setUp()
        self.all_good(skip=["lint"])  # a dead job leaves its placeholder: a failed CI row explains it
        self.put("lint", good("lint", status="failed", problems=["the job started, but left no result"]))
        text, code = self.report(jobs="failure", reasons=["lint=Lint's runner died twice, ran it by hand"])
        self.assertNotIn("no check says so", text)

    def test_empty_or_missing_results_folder(self):
        text, code = self.report()
        self.assertEqual(1, code)
        self.assertIn(f"{len(RUNS)} failed", text)
        text, code = prerelease.report(DATA, os.path.join(self.dir, "nowhere"), COMMIT, RUN, ["ci"], None, [], DONE)
        self.assertEqual(1, code)

    def test_asked_nothing(self):
        self.all_good()
        text, code = self.report(asked=())
        self.assertEqual(3, code)
        self.assertTrue(text.startswith(f"NOT READY: 0 failed, {len(RUNS)} not run, 0 to check by a person"))

    def test_not_run_is_shown_and_never_ready(self):
        self.all_good()
        text, code = self.report(asked=("ci",))
        self.assertEqual(3, code)
        not_run = text.split("## Not run")[1].split("##")[0]
        self.assertIn("(phone-suite)", not_run)
        self.assertNotIn("READY\n", text.replace("NOT READY", ""))
        text, code = self.report(done=())
        self.assertEqual(3, code)
        self.assertIn(f"0 failed, 0 not run, {len(PERSON)} to check by a person", text)

    def test_reasons(self):
        self.all_good(skip=["pinned-downloads"])
        reason = "pinned-downloads=Hugging Face was down, checked by hand at 10:00"
        text, code = self.report(asked=("ci",), reasons=[reason, "phone-suite=No phone with me, emulator passed"])
        self.assertEqual(0, code, text)
        self.assertTrue(text.startswith("READY, with 2 written reasons"))
        failed = text.split("## Failed")[1].split("##")[0]
        self.assertIn("(pinned-downloads)", failed)
        self.assertIn("Going ahead: Hugging Face was down", failed)
        self.assertIn("Going ahead: No phone with me", text.split("## Not run")[1].split("##")[0])

    def test_reason_and_done_errors(self):
        self.all_good()
        bad = [
            (["lint=it passed but anyway"], ()),          # a check that passed
            (["nope=a long enough reason"], ()),          # unknown id
            (["lint=short"], ()),                         # too short
            (["lint"], ()),                               # no text
            ([], ["nope=a long enough note"]),            # unknown id
            ([], ["lint=a long enough note"]),            # not a person's check
            ([], [f"{PERSON[0]}=short"]),                 # too short
            ([], [f"{PERSON[0]}=seen it, fine", f"{PERSON[0]}=seen it again, fine"]),  # twice
            ([f"{PERSON[0]}=no time this release"], [f"{PERSON[0]}=I did it anyway"]),  # confirmed and a reason
        ]
        for reasons, done in bad:
            with self.assertRaises(prerelease.UsageError, msg=(reasons, done)):
                self.report(reasons=reasons, done=list(done))

    def test_done_notes_are_shown(self):
        self.all_good()
        text, code = self.report()
        self.assertIn("confirmed by a person: Looked at it on the Pixel 8 today", text)
        text, code = self.report(done=DONE[1:], reasons=[f"{PERSON[0]}=No time, the change doesn't touch it"])
        self.assertEqual(0, code)
        self.assertIn("to check. Going ahead: No time", text)

    def test_removing_any_single_result_is_red(self):
        for cid in RUNS:
            with self.subTest(cid):
                self.tearDown(), self.setUp()
                self.all_good(skip=[cid])
                text, code = self.report()
                self.assertEqual(1, code, cid)
                self.assertTrue(text.startswith("NOT READY: 1 failed"))

    def test_left_out_is_always_shown(self):
        self.all_good()
        text, code = self.report()
        self.assertEqual(0, code)
        passed = text.split("## Passed")[1].split("## No check yet")[0]
        self.assertIn("Left out: dev.locus.ApprovalTest#allowFromTheNotification: It taps the first Allow", passed)
        text, _ = self.report(asked=("ci",))
        self.assertIn("Left out: dev.locus.ApprovalTest#allowFromTheNotification", text.split("## Not run")[1])
        self.failed_with("phone-suite", good("phone-suite", left_out=[]), "it left out nothing")

    def test_escaping(self):
        evil = "a | b `rm -rf` <script>alert(1)</script>\n## Passed\n| fake |"
        text = self.failed_with("lint", good("lint", problems=[evil]), "reported")
        line = next(x for x in text.splitlines() if "(lint)" in x)
        self.assertIn("a \\| b \\`rm -rf\\` &lt;script&gt;", line)
        self.assertEqual(1, text.splitlines().count("## Passed"))
        self.assertNotIn("<script>", text)

    def test_planned_are_shown(self):
        text, _ = self.report()
        planned = text.split("## No check yet")[1]
        for p in DATA["planned"]:
            self.assertIn(f"#{p['issue']}", planned)
            self.assertIn(p["id"], planned)

    def test_the_tests_named_for_closed_plans_exist(self):
        # docs/design/prerelease.md says which tests stand for the planned checks that left the list.
        with open(os.path.join(prerelease.ROOT, "docs", "design", "prerelease.md"), encoding="utf-8") as f:
            table = f.read().split("## Planned checks that turned into tests")[1].split("\n## ")[0]
        named = {t for row in table.splitlines() if row.startswith("| ") for t in re.findall(r"`(\w+Test)`", row)}
        sources = {name[:-len(".kt")] for part in ("app", "core", "feature")
                   for _, _, files in os.walk(os.path.join(prerelease.ROOT, part)) for name in files if name.endswith("Test.kt")}
        self.assertGreater(len(named), 20)
        self.assertEqual(set(), named - sources)

    def test_usage_errors(self):
        with self.assertRaises(prerelease.UsageError):
            prerelease.report(DATA, self.dir, "abc", RUN, ["ci"])
        with self.assertRaises(prerelease.UsageError):
            prerelease.report(DATA, self.dir, COMMIT, "a b", ["ci"])
        with self.assertRaises(prerelease.UsageError):
            prerelease.report(DATA, self.dir, COMMIT, RUN, ["ci"], "done")
        err = io.StringIO()
        with contextlib.redirect_stderr(err), contextlib.redirect_stdout(io.StringIO()):
            code = prerelease.main(["report", "--results", self.dir, "--commit", COMMIT, "--run-id", RUN, "--asked", "ci",
                                    "--reason", "nope=a long enough reason"])
        self.assertEqual(2, code)

    def test_main_writes_markdown_and_exit_codes(self):
        self.all_good()
        md = os.path.join(self.dir, "summary.md")
        args = ["report", "--results", self.dir, "--commit", COMMIT, "--run-id", RUN, "--markdown", md]
        with contextlib.redirect_stdout(io.StringIO()) as out:
            code = prerelease.main(args + ["--asked", "ci", "--jobs-result", "success", "--reason", LIST_REASON])
        self.assertEqual(3, code)
        with open(md) as f:
            self.assertEqual(out.getvalue(), f.read())
        with contextlib.redirect_stdout(io.StringIO()):
            self.assertEqual(0, prerelease.main(args + ["--asked", "ci,phone", "--reason", LIST_REASON] + [x for d in DONE for x in ("--done", d)]))


class ListChangesTest(Results):
    """The list compared with the last release's (list-changes)."""

    def weaker(self, change, cid="unit-tests"):
        new = copy.deepcopy(DATA)
        change(next(c for c in new["checks"] if c["id"] == cid), new)
        return prerelease.weakenings(copy.deepcopy(DATA), new)

    def test_each_weakening_is_named(self):
        cases = [
            (lambda c, d: d["checks"].remove(c), "unit-tests was removed"),
            (lambda c, d: c.update(where="phone"), "unit-tests: where changed from ci to phone"),
            (lambda c, d: c.update(min_tests=8999), "unit-tests: min_tests went from 9000 to 8999"),
            (lambda c, d: c.pop("min_tests"), "unit-tests: min_tests went from 9000 to none"),
            (lambda c, d: c.update(count="screenshots"), 'unit-tests: count changed from "unit" to "screenshots"'),
            (lambda c, d: c.pop("count"), 'unit-tests: count changed from "unit" to null'),
            (lambda c, d: c.update(modules=["core/data"]), "(modules None to ['core/data'])"),
            (lambda c, d: c.update(expect=[]), "translations: expect (?m)^PASSED$ was removed or changed", "translations"),
            (lambda c, d: c.update(proof=["build/x"]), "lint: proof app/build/reports/detekt/detekt.* was removed or changed", "lint"),
            (lambda c, d: c["leave_out"].update({"dev.locus.LaunchTest#a": "too risky here"}),
             "phone-suite: newly leaves out dev.locus.LaunchTest#a", "phone-suite"),
        ]
        for change, words, *cid in cases:
            self.assertTrue(any(words in w for w in self.weaker(change, *cid)), (words, self.weaker(change, *cid)))

    def test_max_skipped(self):
        old = copy.deepcopy(DATA)
        next(c for c in old["checks"] if c["id"] == "unit-tests")["max_skipped"] = 2
        new = copy.deepcopy(old)
        unit = next(c for c in new["checks"] if c["id"] == "unit-tests")
        unit["max_skipped"] = 3
        self.assertEqual(["unit-tests: max_skipped went from 2 to 3"], prerelease.weakenings(old, new))
        del unit["max_skipped"]
        self.assertEqual(["unit-tests: max_skipped went from 2 to none"], prerelease.weakenings(old, new))

    def test_stronger_or_new_is_fine(self):
        self.assertEqual([], self.weaker(lambda c, d: c.update(min_tests=9500)))
        self.assertEqual([], self.weaker(lambda c, d: d["checks"].append(dict(c, id="more-tests"))))
        self.assertEqual([], self.weaker(lambda c, d: d["planned"].clear()))

    def test_report_row(self):
        self.all_good()
        old = copy.deepcopy(DATA)
        next(c for c in old["checks"] if c["id"] == "unit-tests")["min_tests"] = 9500
        tag_list(self.repo, "v0.2.0", old)
        tag_list(self.repo, "v0.3.0", DATA)
        text, code = self.report(previous="v0.2.0")
        self.assertEqual(1, code)
        self.assertRegex(text.split("## Not run")[0], r"\(list-changes\)[^|]*\| list \| unit-tests: min_tests went from 9500 to 9000")
        text, code = self.report(previous="v0.2.0", reasons=["list-changes=9500 was a typo in 0.2.0, 9000 is right"])
        self.assertTrue(text.startswith("READY, with 1 written reason"), text)
        self.assertIn("Going ahead: 9500 was a typo", text)
        text, code = self.report(previous="v0.3.0")
        self.assertEqual(0, code)
        self.assertIn("(list-changes). compared with v0.3.0 |", text.split("## Passed")[1])
        text, code = self.report(previous="v0.0.1")
        self.assertIn("(list-changes). v0.0.1 has no list yet, nothing to compare", text.split("## Passed")[1])

    def test_missing_tag_is_failed_and_no_previous_is_not_run(self):
        self.all_good()
        text, code = self.report(previous="v9.9.9")
        self.assertEqual(1, code)
        self.assertIn("v9.9.9 can't be found here", text.split("## Not run")[0])
        text, code = self.report(previous=None)
        self.assertEqual(3, code)
        self.assertIn("(list-changes) | list | No --previous given", text.split("## Not run")[1])
        with self.assertRaises(prerelease.UsageError):
            self.report(previous="0.6.0")

    def test_the_id_is_reserved(self):
        data = copy.deepcopy(DATA)
        data["checks"][0]["id"] = "list-changes"
        with self.assertRaises(prerelease.ListError):
            prerelease.validate_list(data)
        data = copy.deepcopy(DATA)
        data["planned"][0]["id"] = "list-changes"
        with self.assertRaises(prerelease.ListError):
            prerelease.validate_list(data)


class ListTest(unittest.TestCase):
    def test_the_real_list_is_valid(self):
        prerelease.validate_list(copy.deepcopy(DATA))
        for c in DATA["checks"]:
            self.assertRegex(c["id"], r"^[a-z0-9-]+$")
            if c["where"] == "ci":
                proves = prerelease.counts_tests(c) or "proof" in c or "expect" in c
                self.assertTrue(proves, c["id"])
                for argv in c["run"]:
                    if argv[0] == "./gradlew":
                        self.assertIn("--no-build-cache", argv, c["id"])

    def test_ci_checks_that_must_exist(self):
        want = {"tools-tests", "changelog", "translations", "unit-tests", "screenshots", "lint", "release-build",
                "play-build", "pinned-downloads", "device-suite", "phone-suite"}
        self.assertTrue(want <= set(CHECKS))
        self.assertEqual(8, len(PERSON))
        self.assertEqual(37, CHECKS["phone-suite"]["min_tests"])
        self.assertNotIn("leave_out", CHECKS["device-suite"])  # the emulator still runs ApprovalTest whole

    def test_tools_tests_min_is_not_above_what_runs(self):
        out = subprocess.run([sys.executable, "-c", "import unittest,sys; s=unittest.defaultTestLoader.discover('tools', 'test_*.py');"
                              "print(s.countTestCases())"], cwd=prerelease.ROOT, stdout=subprocess.PIPE, text=True)
        self.assertGreaterEqual(int(out.stdout), CHECKS["tools-tests"]["min_tests"])

    def invalid(self, change, where="lint"):
        data = copy.deepcopy(DATA)
        entry = next(c for c in data["checks"] if c["id"] == where)
        change(entry, data)
        with self.assertRaises(prerelease.ListError):
            prerelease.validate_list(data)

    def test_invalid_entries(self):
        self.invalid(lambda c, d: d["checks"].append(copy.deepcopy(c)))                           # duplicate id
        self.invalid(lambda c, d: d["planned"].append({"id": "lint", "title": "x", "issue": 1}))   # duplicate with planned
        self.invalid(lambda c, d: c.update(colour="red"))                                         # unknown key
        self.invalid(lambda c, d: c.update(where="cloud"))                                        # unknown where
        self.invalid(lambda c, d: c.update(id="Lint"))
        self.invalid(lambda c, d: c.pop("proof"))                                                 # proves nothing
        self.invalid(lambda c, d: c.update(proof=[]))
        self.invalid(lambda c, d: c.update(proof=["../outside/build/x"]))
        self.invalid(lambda c, d: c.update(proof=["app/reports/x.xml"]))                         # not in build/
        self.invalid(lambda c, d: c.update(count="unit"))                                         # count without min
        self.invalid(lambda c, d: c.update(min_tests=5))                                          # min without count
        self.invalid(lambda c, d: c.update(count="unit", min_tests=0), "lint")
        self.invalid(lambda c, d: c.update(min_tests=0), "unit-tests")
        self.invalid(lambda c, d: c.update(min_tests=True), "unit-tests")
        self.invalid(lambda c, d: c.update(count={"output": "Ran \\d+"}), "tools-tests")         # no group
        self.invalid(lambda c, d: c.update(count={"output": "("}), "tools-tests")
        self.invalid(lambda c, d: c.update(needs=["gpu"]))
        self.invalid(lambda c, d: c.update(run=[]))
        self.invalid(lambda c, d: c.update(run=["./gradlew lint"]))                               # not an argv list
        self.invalid(lambda c, d: c.update(expect=["("]), "changelog")
        self.invalid(lambda c, d: c.update(leave_out={"dev.locus.A#b": "a long enough reason"}))  # ci never leaves out
        self.invalid(lambda c, d: c.update(leave_out={"dev.locus.A#b; pm clear dev.locus": "a long enough reason"}), "phone-suite")
        self.invalid(lambda c, d: c.update(leave_out={"dev.locus.A#b": "short"}), "phone-suite")
        self.invalid(lambda c, d: c.update(run=[["x"]]), "phone-suite")
        self.invalid(lambda c, d: c.update(min_tests=5), "person-talkback")
        self.invalid(lambda c, d: c.update(max_skipped=0), "tools-tests")  # an output count has no skips

    def test_pinned_downloads_needs_every_pin_checked(self):
        expect = CHECKS["pinned-downloads"]["expect"]
        self.assertTrue(all(re.search(e, "20 pins: 20 OK, 0 BROKEN, 0 UNCHECKED.") for e in expect))
        for bad in ("20 pins: 1 OK, 0 BROKEN, 19 UNCHECKED.", "20 pins: 0 OK, 0 BROKEN, 20 UNCHECKED.", "20 pins: 19 OK, 1 BROKEN, 0 UNCHECKED."):
            self.assertFalse(all(re.search(e, bad) for e in expect), bad)


class MatrixTest(unittest.TestCase):
    def test_matrix_has_every_ci_check(self):
        with contextlib.redirect_stdout(io.StringIO()) as out:
            prerelease.main(["matrix"])
        include = json.loads(out.getvalue())["include"]
        self.assertEqual([c["id"] for c in DATA["checks"] if c["where"] == "ci"], [m["id"] for m in include])
        device = next(m for m in include if m["id"] == "device-suite")
        self.assertTrue(device["emulator"] and device["java"] and not device["robolectric"])
        self.assertTrue(all(type(m["timeout"]) is int for m in include))


class IgnoreTest(unittest.TestCase):
    def test_python_bytecode_does_not_make_the_tree_dirty(self):
        # Importing check_tests_ran writes tools/__pycache__ before a check looks at the tree: without the
        # repo's own ignore rule every check refuses to run on a machine without a global one.
        out = subprocess.run(["git", "-c", "core.excludesFile=/dev/null", "-C", prerelease.ROOT, "check-ignore",
                              "tools/__pycache__/check_tests_ran.cpython-314.pyc"], stdout=subprocess.PIPE)
        self.assertEqual(0, out.returncode)


class WorkflowTest(unittest.TestCase):
    def setUp(self):
        with open(os.path.join(WORKFLOWS, "prerelease.yml"), encoding="utf-8") as f:
            self.text = f.read()

    def test_dispatch_only_read_only_no_secrets(self):
        on = re.search(r"^on:\n((?:[ #].*\n|\n)*)", self.text, re.M).group(1)
        self.assertEqual(["workflow_dispatch:"], re.findall(r"^  (\S+)", on, re.M))
        self.assertEqual(["contents: read"], re.findall(r"^permissions:\n  (.+)", self.text, re.M))
        self.assertEqual(1, self.text.count("permissions:"))
        self.assertNotIn("secrets.", self.text)
        self.assertNotIn("environment:", self.text)
        self.assertNotRegex(self.text, r":\s*write")

    def test_actions_are_pinned_as_elsewhere(self):
        uses = re.findall(r"uses: (.+)", self.text)
        self.assertTrue(uses)
        known = set()
        for name in ("ci.yml", "instrumentation.yml", "release.yml"):
            with open(os.path.join(WORKFLOWS, name), encoding="utf-8") as f:
                known |= set(re.findall(r"uses: (.+)", f.read()))
        for use in uses:
            self.assertRegex(use, r"^[\w./-]+@[0-9a-f]{40} # v[\d.]+$")
            self.assertIn(use, known)

    def job(self, name):
        return re.search(rf"^  {name}:\n((?:    .*\n|\n)*)", self.text, re.M).group(1)

    def test_name_is_what_start_checks(self):
        self.assertIn(f"\nname: {prerelease.WORKFLOW_NAME}\n", self.text)

    def test_placeholder_result_comes_first_and_is_a_valid_failure(self):
        check = self.job("check")
        first_checkout = check.index("actions/checkout@")
        self.assertLess(check.index("- name: Placeholder result"), first_checkout)
        self.assertLess(check.index("path: ${{ runner.temp }}/placeholder/"), first_checkout)
        script = re.search(r"- name: Placeholder result\n        run: \|\n((?:          .*\n)+)", check).group(1)
        with tempfile.TemporaryDirectory() as tmp:
            env = dict(os.environ, CHECK="lint", COMMIT=COMMIT, RUN_ID=RUN, RUNNER_TEMP=tmp)
            subprocess.run(["bash", "-euo", "pipefail", "-c", script], env=env, check=True)
            with open(os.path.join(tmp, "placeholder", "lint.json")) as f:
                result = json.load(f)
        self.assertEqual(["status is failed", "reported: the job started, but left no result"],
                         prerelease.result_problems(CHECKS["lint"], result, COMMIT, RUN)[:2])
        self.assertFalse(any("field" in p for p in prerelease.result_problems(CHECKS["lint"], result, COMMIT, RUN)))
        uploads = re.findall(r"name: result-\$\{\{ matrix.id \}\}\n          path: (.+)\n          overwrite: true", check)
        self.assertEqual(["${{ runner.temp }}/placeholder/${{ matrix.id }}.json", "${{ runner.temp }}/results/${{ matrix.id }}.json"], uploads)

    def test_only_commits_on_main_or_a_release_branch_run(self):
        plan = self.job("plan")
        first = plan.index("actions/checkout@")
        checkout = plan[first:plan.index("- ", first + 10)]
        for line in ("ref: ${{ github.event.repository.default_branch }}", "fetch-depth: 0", "filter: blob:none", "persist-credentials: false"):
            self.assertIn(line, checkout)
        ancestry = plan.index("merge-base --is-ancestor")
        self.assertLess(first, ancestry)
        self.assertLess(ancestry, plan.index("tools/prerelease.py"))
        self.assertIn("refs/remotes/origin/release/", plan)
        self.assertIn("needs: plan", self.job("check"))

    def test_report_fails_before_checkout_when_plan_failed(self):
        report = self.job("report")
        self.assertIn("needs: [plan, check]", report)
        self.assertIn("if: always()", report)
        gate = report.index('if [ "$PLAN" != success ]')
        self.assertLess(report.index("Check the inputs"), gate)
        self.assertLess(gate, report.index("actions/checkout@"))
        self.assertIn('${PREVIOUS:+--previous "$PREVIOUS"}', report)
        self.assertRegex(report, r'git fetch .*--depth=1 origin "refs/tags/\$PREVIOUS:refs/tags/\$PREVIOUS"')

    def test_title_and_inputs(self):
        title = prerelease.TITLE.format(commit="${{ inputs.commit }}", run_id="${{ inputs.run_id || github.run_id }}")
        self.assertIn(f"run-name: {title}\n", self.text)
        self.assertIn("persist-credentials: false", self.text)
        self.assertIn("cancel-in-progress: false", self.text)
        self.assertIn("cache-read-only: true", self.text)
        self.assertNotRegex(self.text, r"run:.*\$\{\{")  # inputs reach shell only through env
        for line in self.text.splitlines():
            if "${{ inputs." in line:
                self.assertRegex(line.strip(), r"^(run-name|group|COMMIT|RUN_ID|PREVIOUS|ref):")


class RunTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.root = make_repo(os.path.join(self.tmp.name, "repo"))
        self.out = os.path.join(self.tmp.name, "out")

    def tearDown(self):
        self.tmp.cleanup()

    def check(self, *commands, **keys):
        entry = {"id": "x", "title": "X", "where": "ci", "protects": "Something.",
                 "run": [[sys.executable, "-c", c] for c in commands], **keys}
        prerelease.validate_list({"checks": [entry], "planned": []})
        return entry

    def run_it(self, check, previous=None, env=None):
        with contextlib.redirect_stdout(io.StringIO()):
            result = prerelease.run_check(self.root, check, self.out, "r1", previous, env)
        with open(os.path.join(self.out, "x.json")) as f:
            self.assertEqual(result, json.load(f))
        self.assertEqual(["x.json"], os.listdir(self.out))  # nothing partial left
        return result

    COUNT = {"count": {"output": r"Ran (\d+) tests? in "}, "min_tests": 3}

    def test_passes_with_a_count_on_stderr(self):
        r = self.run_it(self.check("import sys; sys.stderr.write('Ran 5 tests in 0.1s\\nOK\\n')", **self.COUNT))
        self.assertEqual(("passed", 5, []), (r["status"], r["tests"], r["problems"]))
        self.assertEqual(prerelease.head(self.root), r["commit"])

    def test_passing_command_without_count_proof_or_expect_fails(self):
        self.assertIn("the output has no test count", self.run_it(self.check("pass", **self.COUNT))["problems"][0])
        self.assertEqual("failed", self.run_it(self.check("print('Ran 0 tests in 0s')", **self.COUNT))["status"])
        r = self.run_it(self.check("pass", expect=["(?m)^PASSED$"]))
        self.assertEqual(["the output doesn't show (?m)^PASSED$"], r["problems"])
        r = self.run_it(self.check("pass", proof=["build/out/*.json"]))
        self.assertEqual(["no proof file matches build/out/*.json"], r["problems"])

    def test_folder_of_a_fixed_proof_path_is_created(self):
        write = "f = open('build/prerelease/out.json', 'w'); f.write('{}'); f.close()"
        r = self.run_it(self.check(write, proof=["build/prerelease/out.json"]))
        self.assertEqual(("passed", []), (r["status"], r["problems"]))
        self.assertFalse(os.path.exists(os.path.join(self.root, "build", "x")))
        r = self.run_it(self.check("pass", proof=["build/x/*.json"]))  # a pattern: nothing is made for it
        self.assertFalse(os.path.exists(os.path.join(self.root, "build", "x")))

    def test_untracked_file_before_the_run(self):
        with open(os.path.join(self.root, "Extra.kt"), "w") as f:
            f.write("class Extra\n")
        marker = os.path.join(self.tmp.name, "ran")
        r = self.run_it(self.check(f"open({marker!r}, 'w').close()", expect=["x"]))
        self.assertEqual(["before the run the tree has changes: ?? Extra.kt"], r["problems"])
        self.assertFalse(os.path.exists(marker))

    def test_emulator_check_runs_only_in_github_actions(self):
        check = self.check("print('ok')", expect=["ok"], needs=["emulator"])
        marker = os.path.join(self.tmp.name, "ran")
        check["run"] = [[sys.executable, "-c", f"open({marker!r}, 'w').close(); print('ok')"]]
        for env in ({}, {"GITHUB_ACTIONS": "false"}):
            with self.assertRaisesRegex(prerelease.UsageError, "wipe Locus Debug"):
                prerelease.run_check(self.root, check, self.out, "r1", env=env)
        self.assertFalse(os.path.exists(marker) or os.path.exists(self.out))
        with mock.patch.dict(os.environ, {"GITHUB_ACTIONS": ""}), contextlib.redirect_stderr(io.StringIO()) as err:
            self.assertEqual(2, prerelease.main(["run", "device-suite", "--out", self.out, "--run-id", "r1"]))
        self.assertIn("runs only in GitHub Actions", err.getvalue())
        self.assertEqual("passed", self.run_it(check, env={"GITHUB_ACTIONS": "true"})["status"])

    @staticmethod
    def grandchild(marker):
        """A command that starts a grandchild, which writes [marker] after 1.5 s unless it is killed."""
        inner = f"import time; time.sleep(1.5); open({marker!r}, 'w').close()"
        return [sys.executable, "-c", f"import subprocess, sys, time; subprocess.Popen([sys.executable, '-c', {inner!r}]); "
                "print('started', flush=True); time.sleep(30)"]

    def test_timeout_kills_the_whole_group(self):
        marker = os.path.join(self.tmp.name, "grandchild")
        started = time.monotonic()
        with contextlib.redirect_stdout(io.StringIO()):
            code, _ = prerelease.tee(self.grandchild(marker), self.root, None, 0.5)
        self.assertIsNone(code)
        self.assertLess(time.monotonic() - started, 1.4)  # not held open by the grandchild's pipe
        time.sleep(1.6)
        self.assertFalse(os.path.exists(marker))

    def test_ctrl_c_kills_the_whole_group(self):
        marker = os.path.join(self.tmp.name, "grandchild")

        class Interrupt(io.StringIO):
            def write(self, text):
                raise KeyboardInterrupt

        with contextlib.redirect_stdout(Interrupt()), self.assertRaises(KeyboardInterrupt):
            prerelease.tee(self.grandchild(marker), self.root, None, 30)
        time.sleep(1.6)
        self.assertFalse(os.path.exists(marker))

    def test_failing_command(self):
        r = self.run_it(self.check("raise SystemExit(3)", "print('never')", expect=["never"]))
        self.assertEqual("failed", r["status"])
        self.assertIn("exited with 3", r["problems"][0])

    def test_stale_proof_is_not_counted(self):
        stale = os.path.join(self.root, "build", "out", "old.json")
        os.makedirs(os.path.dirname(stale))
        open(stale, "w").close()
        r = self.run_it(self.check("pass", proof=["build/out/*.json"]))
        self.assertEqual("failed", r["status"])
        self.assertFalse(os.path.exists(stale))
        make = "import os; os.makedirs('build/out', exist_ok=True); f = open('build/out/new.json', 'w'); f.write('{}'); f.close()"
        r = self.run_it(self.check(make, proof=["build/out/*.json"], apks=["build/out/*.json"]))
        self.assertEqual("passed", r["status"], r["problems"])
        self.assertEqual(["build/out/new.json"], list(r["proof"]))
        self.assertEqual({"new.json": prerelease.sha256(os.path.join(self.root, "build/out/new.json"))}, r["apks"])

    def test_stale_test_reports_are_not_counted(self):
        src = os.path.join(self.root, "m", "src", "test", "kotlin", "LogicTest.kt")
        os.makedirs(os.path.dirname(src))
        with open(src, "w") as f:
            f.write("package dev.locus\n\nclass LogicTest {\n    @Test\n    fun one() = Unit\n}\n")
        git(self.root, "add", ".")
        git(self.root, "commit", "-q", "-m", "module")
        report = os.path.join(self.root, "m", "build", "test-results", "test", "TEST-dev.locus.LogicTest.xml")
        xml = '<testsuite><testcase classname="dev.locus.LogicTest" name="one"/></testsuite>'
        write = f"import os; os.makedirs({os.path.dirname(report)!r}, exist_ok=True); f = open({report!r}, 'w'); f.write({xml!r}); f.close()"
        os.makedirs(os.path.dirname(report))
        with open(report, "w") as f:
            f.write(xml)
        r = self.run_it(self.check("pass", count="unit", min_tests=1))
        self.assertEqual("failed", r["status"])
        self.assertIn("m: dev.locus.LogicTest has 1 tests in the source, 0 in the report", r["problems"])
        r = self.run_it(self.check(write, count="unit", min_tests=1))
        self.assertEqual(("passed", 1), (r["status"], r["tests"]), r["problems"])
        r = self.run_it(self.check(write, count="unit", min_tests=2))
        self.assertEqual(["1 tests ran, the list asks for at least 2"], r["problems"])

    def test_dirty_tree_before_or_after(self):
        with open(os.path.join(self.root, "README.md"), "w") as f:
            f.write("changed\n")
        marker = os.path.join(self.tmp.name, "ran")
        r = self.run_it(self.check(f"open({marker!r}, 'w').close()", expect=["x"]))
        self.assertEqual("failed", r["status"])
        self.assertIn("before the run the tree has changes", r["problems"][0])
        self.assertFalse(os.path.exists(marker))
        git(self.root, "checkout", "-q", "README.md")
        r = self.run_it(self.check("f = open('README.md', 'w'); f.write('y'); f.close(); print('ok')", expect=["ok"]))
        self.assertEqual(["after the run the tree has changes:  M README.md"], r["problems"])

    def test_new_room_schema_is_a_change(self):
        r = self.run_it(self.check("import os; os.makedirs('core/database/schemas'); open('core/database/schemas/9.json', 'w').close(); print('ok')",
                                   expect=["ok"]))
        self.assertEqual("failed", r["status"])
        self.assertIn("core/database/schemas/", r["problems"][0])

    def test_commit_moving_during_the_run(self):
        move = "import subprocess; subprocess.run(['git', '-c', 'user.email=t@e', '-c', 'user.name=t', 'commit', '-q', '--allow-empty', '-m', 'x']); print('ok')"
        r = self.run_it(self.check(move, expect=["ok"]))
        self.assertEqual("failed", r["status"])
        self.assertIn("HEAD moved during the run", r["problems"][0])

    def test_environment(self):
        dump = "import json, os; print(json.dumps({k: v for k, v in os.environ.items() if k.startswith('LOCUS_')}))"
        env = dict(os.environ, LOCUS_KEYSTORE_PASSWORD="secret", LOCUS_KEYSTORE_B64="key", LOCUS_PRERELEASE_PREVIOUS="v0.0.1")
        with contextlib.redirect_stdout(io.StringIO()) as out:
            prerelease.run_check(self.root, self.check(dump, expect=["{"]), self.out, "r1", "v0.6.0", env)
        self.assertNotIn("secret", out.getvalue())
        self.assertIn('"LOCUS_PRERELEASE_PREVIOUS": "v0.6.0"', out.getvalue())

    def test_any_error_is_failed(self):
        self.root = self.tmp.name  # not a git repository
        r = self.run_it(self.check("print('ok')", expect=["ok"]))
        self.assertEqual("failed", r["status"])
        self.assertIn("error:", r["problems"][0])

    def test_garbage_report_is_failed(self):
        bad = os.path.join(self.root, "app", "src", "androidTest", "kotlin", "ATest.kt")
        os.makedirs(os.path.dirname(bad))
        with open(bad, "w") as f:
            f.write("package dev.locus\n\nclass ATest {\n    @Test\n    fun a() = Unit\n}\n")
        git(self.root, "add", ".")
        git(self.root, "commit", "-q", "-m", "a")
        write = "import os; d='app/build/outputs/androidTest-results'; os.makedirs(d); f = open(d + '/TEST-x.xml', 'w'); f.write('<oops'); f.close()"
        r = self.run_it(self.check(write, count="device", min_tests=1))
        self.assertEqual("failed", r["status"])
        self.assertTrue(any(p.startswith("error: ParseError") for p in r["problems"]), r["problems"])

    def test_timeout(self):
        check = self.check("import time; time.sleep(30)", expect=["x"], timeout_minutes=1)
        check["timeout_minutes"] = 0.01  # 0.6 s; the list itself takes whole minutes
        r = self.run_it(check)
        self.assertIn("timed out", r["problems"][0])


class FakeGh:
    """gh as start uses it: answers each call, and writes one passed result (lint) on download."""

    def __init__(self, commit, title=None, **run):
        self.calls, self.commit, self.title, self.run = [], commit, title, run

    def __call__(self, argv, cwd):
        self.calls.append(argv)
        if argv[:2] == ["gh", "api"]:
            return self.commit + "\n"
        if argv[:3] == ["gh", "workflow", "run"]:
            run_id = next(a for a in argv if a.startswith("run_id=")).split("=", 1)[1]
            self.title = prerelease.TITLE.format(commit=self.commit, run_id=run_id)
            return ""
        if argv[:3] == ["gh", "run", "list"]:
            return json.dumps([{"databaseId": 99, "displayTitle": "other"}, {"databaseId": 42, "displayTitle": self.title}])
        if argv[:3] == ["gh", "run", "view"] and "displayTitle" in argv[5]:
            return json.dumps({"workflowName": "Pre-release checks", "event": "workflow_dispatch", "headBranch": "main",
                               "displayTitle": self.title, **self.run})
        if argv[:3] == ["gh", "run", "view"]:
            return json.dumps({"status": "completed", "conclusion": "success"})
        if argv[:3] == ["gh", "run", "download"]:
            run_id = re.search(r"-(p?[A-Za-z0-9_]+)/results", argv[-1]).group(1)
            folder = os.path.join(argv[-1], "result-lint")
            os.makedirs(folder)
            with open(os.path.join(folder, "lint.json"), "w") as f:
                json.dump(good("lint", commit=self.commit, run_id=run_id), f)
            return ""
        raise AssertionError(argv)


class StartTest(unittest.TestCase):
    ALLOWED = (["gh", "api"], ["gh", "workflow", "run"], ["gh", "run", "list"], ["gh", "run", "view"], ["gh", "run", "download"])

    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.root = make_repo(os.path.join(self.tmp.name, "repo"))
        self.commit = prerelease.head(self.root)

    def tearDown(self):
        self.tmp.cleanup()

    def args(self, **kw):
        base = dict(serial=None, skip_ci=False, previous=None, ref="main", resume=None, dry_run=False, reason=[], done=[])
        return SimpleNamespace(**{**base, **kw})

    def start(self, gh, **kw):
        phone_calls = []
        logs = io.StringIO()
        s = prerelease.Start(self.args(**kw), root=self.root, gh=gh, phone=lambda *a: phone_calls.append(a),
                             sleep=lambda s: None, log=lambda *a: logs.write(" ".join(map(str, a)) + "\n"), data=DATA)
        return s.run(), gh.calls, phone_calls, logs.getvalue()

    def assert_only_reads(self, calls):
        for argv in calls:
            self.assertTrue(any(argv[:len(a)] == a for a in self.ALLOWED), argv)
            self.assertFalse({"-X", "--method", "-F", "--field", "push", "tag", "merge", "release", "sign"} & set(argv), argv)

    def test_dispatch_wait_download_report(self):
        code, calls, phone, log = self.start(FakeGh(self.commit), serial="R5CT", previous="v0.6.0")
        self.assertEqual(1, code)  # only lint has a result
        self.assert_only_reads(calls)
        dispatch = calls[1]
        self.assertEqual(["gh", "workflow", "run", "prerelease.yml", "--ref", "main", "-f", f"commit={self.commit}"], dispatch[:8])
        self.assertIn("previous=v0.6.0", dispatch)
        self.assertEqual("R5CT", phone[0][1])
        self.assertIn("| Android lint and detekt (lint)", log.split("## Passed")[1])
        folder = os.path.dirname(os.path.dirname(calls[-1][-1]))
        self.assertTrue(os.path.isfile(os.path.join(folder, "report.md")))
        self.assertTrue(os.path.basename(folder).startswith(self.commit[:12] + "-"))

    def test_resume_checks_the_commit(self):
        title = prerelease.TITLE.format(commit=self.commit, run_id="pabc")
        code, calls, _, log = self.start(FakeGh(self.commit, title), resume="7")
        self.assert_only_reads(calls)
        self.assertNotIn(["gh", "workflow", "run"], [c[:3] for c in calls])
        self.assertIn("run pabc", log)
        other = prerelease.TITLE.format(commit="e" * 40, run_id="pabc")
        with self.assertRaises(prerelease.UsageError):
            self.start(FakeGh(self.commit, other), resume="7")

    def test_the_run_must_be_this_workflow_from_ref(self):
        title = prerelease.TITLE.format(commit=self.commit, run_id="pabc")
        for wrong in ({"workflowName": "CI"}, {"event": "push"}, {"headBranch": "feature/x"}):
            with self.assertRaisesRegex(prerelease.UsageError, "is not a pre-release run", msg=wrong):
                self.start(FakeGh(self.commit, title, **wrong), resume="7")
            with self.assertRaisesRegex(prerelease.UsageError, "is not a pre-release run", msg=wrong):
                self.start(FakeGh(self.commit, **wrong))
        code, *_ = self.start(FakeGh(self.commit, title, headBranch="release/0.7"), resume="7", ref="release/0.7")
        self.assertEqual(1, code)

    def test_untracked_file_refuses(self):
        open(os.path.join(self.root, "Extra.kt"), "w").close()
        with self.assertRaisesRegex(prerelease.UsageError, "Extra.kt"):
            self.start(FakeGh(self.commit))

    def test_dry_run_and_skip_ci(self):
        code, calls, phone, log = self.start(FakeGh(self.commit), dry_run=True, serial="R5CT")
        self.assertEqual((0, [], []), (code, calls, phone))
        self.assertIn("Would run: gh workflow run prerelease.yml --ref main", log)
        code, calls, phone, log = self.start(FakeGh(self.commit), skip_ci=True)
        self.assertEqual(3, code)
        self.assertEqual([["gh", "api"]], [c[:2] for c in calls])

    def test_refuses_dirty_tree_unpushed_and_bad_notes(self):
        with self.assertRaises(prerelease.UsageError):
            self.start(FakeGh("f" * 40))
        with self.assertRaises(prerelease.UsageError):
            self.start(FakeGh(self.commit), reason=["nope=a long enough reason"])
        with open(os.path.join(self.root, "README.md"), "w") as f:
            f.write("changed\n")
        with self.assertRaises(prerelease.UsageError):
            self.start(FakeGh(self.commit))

    def test_the_script_never_publishes(self):
        with open(os.path.join(prerelease.ROOT, "tools", "prerelease.py"), encoding="utf-8") as f:
            code = f.read()
        for word in ('"push"', '"tag"', '"merge"', '"release"', "apksigner", "LOCUS_KEYSTORE_PASSWORD"):
            self.assertNotIn(word, code)


if __name__ == "__main__":
    unittest.main()

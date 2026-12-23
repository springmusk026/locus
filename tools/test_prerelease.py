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
import unittest
from types import SimpleNamespace

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import prerelease  # noqa: E402

DATA = prerelease.load_list()
COMMIT = "c" * 40
RUN = "p0123456789ab"
CHECKS = {c["id"]: c for c in DATA["checks"]}
PERSON = [c["id"] for c in DATA["checks"] if c["where"] == "person"]
RUNS = [c["id"] for c in DATA["checks"] if c["where"] != "person"]
DONE = [f"{cid}=Looked at it on the Pixel 8 today" for cid in PERSON]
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


def make_repo(root):
    os.makedirs(root, exist_ok=True)
    git(root, "init", "-q")
    with open(os.path.join(root, "README.md"), "w") as f:
        f.write("x\n")
    with open(os.path.join(root, ".gitignore"), "w") as f:
        f.write("build/\n")
    git(root, "add", ".")
    git(root, "commit", "-q", "-m", "first")
    return root


class Results(unittest.TestCase):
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

    def report(self, asked=("ci", "phone"), jobs=None, reasons=(), done=DONE):
        return prerelease.report(DATA, self.dir, COMMIT, RUN, list(asked), jobs, list(reasons), list(done))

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
            code = prerelease.main(args + ["--asked", "ci", "--jobs-result", "success"])
        self.assertEqual(3, code)
        with open(md) as f:
            self.assertEqual(out.getvalue(), f.read())
        with contextlib.redirect_stdout(io.StringIO()):
            self.assertEqual(0, prerelease.main(args + ["--asked", "ci,phone"] + [x for d in DONE for x in ("--done", d)]))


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


class MatrixTest(unittest.TestCase):
    def test_matrix_has_every_ci_check(self):
        with contextlib.redirect_stdout(io.StringIO()) as out:
            prerelease.main(["matrix"])
        include = json.loads(out.getvalue())["include"]
        self.assertEqual([c["id"] for c in DATA["checks"] if c["where"] == "ci"], [m["id"] for m in include])
        device = next(m for m in include if m["id"] == "device-suite")
        self.assertTrue(device["emulator"] and device["java"] and not device["robolectric"])
        self.assertTrue(all(type(m["timeout"]) is int for m in include))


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

    def __init__(self, commit, title=None):
        self.calls, self.commit, self.title = [], commit, title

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
            return self.title + "\n"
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

#!/usr/bin/env python3
"""Every pre-release check against one commit, ending in one report (docs/design/prerelease.md, #871).

For weeks a device-test job was green while it ran 0 tests (#862). So nothing here can look green
without having run: the report starts from the list (tools/prerelease_checks.json), not from the
results. A check without a result, with 0 or too few tests, without its proof files, from another
commit or another run, counts as failed. A check nobody asked for is "not run", which is never ready.

  tools/prerelease.py list                       the checks, where they run, how they prove it
  tools/prerelease.py matrix                     the CI checks as JSON, for .github/workflows/prerelease.yml
  tools/prerelease.py run ID --out DIR --run-id RUN [--previous vX.Y.Z]
                                                 runs one CI check, writes DIR/ID.json at the end
  tools/prerelease.py report --results DIR --commit SHA --run-id RUN --asked ci[,phone]
         [--jobs-result success|failure|cancelled|skipped] [--reason ID=TEXT]... [--done ID=TEXT]...
         [--markdown FILE]                       exit 0 ready, 1 something failed, 3 nothing failed
                                                 but not ready, 2 usage error
  tools/prerelease.py start [...]                the whole thing from the Mac (tools/prerelease.sh)

It only reports: it never tags, publishes, merges, pushes or signs with the release key.
Python 3.9, standard library only.
"""

import argparse
import fnmatch
import glob
import hashlib
import html
import json
import os
import re
import secrets
import shutil
import signal
import subprocess
import sys
import threading
import time

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import check_tests_ran  # noqa: E402

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
LIST_PATH = "tools/prerelease_checks.json"
LIST = os.path.join(ROOT, LIST_PATH)
WORKFLOW = "prerelease.yml"
WORKFLOW_NAME = "Pre-release checks"  # its name:, which gh reports as workflowName
# The workflow's run-name; start finds its run by this exact title.
TITLE = "Pre-release {commit} run {run_id}"
TITLE_RE = re.compile(r"Pre-release ([0-9a-f]{40}) run ([A-Za-z0-9_-]{1,64})")

ID = re.compile(r"[a-z0-9-]+")
SHA = re.compile(r"[0-9a-f]{40}")
HASH = re.compile(r"[0-9a-f]{64}")
RUN_ID = re.compile(r"[A-Za-z0-9_-]{1,64}")
VERSION = re.compile(r"v\d+\.\d+\.\d+")
MODULE = re.compile(r"[a-z0-9_-]+(/[a-z0-9_-]+)*")
# A device test as class#method. No $, ;, spaces or quotes: these names go into a device shell string.
TEST_NAME = re.compile(r"[A-Za-z_][A-Za-z0-9_]*(?:\.[A-Za-z_][A-Za-z0-9_]*)+#[A-Za-z_][A-Za-z0-9_]*")
WHERE = ("ci", "phone", "person")
NEEDS = ("java", "ndk", "robolectric", "emulator")
COUNTS = ("unit", "screenshots", "device")
KEYS = {"id", "title", "where", "protects", "run", "count", "modules", "min_tests", "proof", "expect", "apks",
        "needs", "timeout_minutes", "max_skipped", "leave_out"}
PERSON_KEYS = {"id", "title", "where", "protects"}
PLANNED_KEYS = {"id", "title", "issue"}
JOBS_RESULTS = ("success", "failure", "cancelled", "skipped")
MIN_NOTE = 10
SCHEMAS = "core/database/schemas"
# A built-in row: the list compared with the last release's, so a check can't be quietly weakened.
LIST_CHECK = {"id": "list-changes", "title": "The list of checks itself", "where": "list",
              "protects": "No check was removed or weakened since the last release."}


class ListError(ValueError):
    """The list of checks is invalid."""


class UsageError(ValueError):
    """Bad arguments: exit 2."""


# ---- The list ----------------------------------------------------------------------------------

def load_list(path=LIST):
    with open(path, encoding="utf-8") as f:
        return validate_list(json.load(f))


def _must(ok, message):
    if not ok:
        raise ListError(message)


def _strings(value, label, check=None):
    _must(isinstance(value, list) and value and all(isinstance(v, str) and v for v in value),
          f"{label} must be a non-empty list of non-empty strings")
    for v in value:
        _must(check is None or check(v), f"{label}: {v!r} is not allowed")


def _regex(pattern, groups=None):
    try:
        compiled = re.compile(pattern)
    except re.error:
        return False
    return groups is None or compiled.groups == groups


def _evidence_glob(pattern):
    """Proof and APK globs are deleted before each run, so they must point into a build/ folder."""
    parts = pattern.split("/")
    return not pattern.startswith(("/", "-")) and "\\" not in pattern and ".." not in parts and "build" in parts[:-1]


def _check_entry(c):
    _must(isinstance(c, dict), "every check must be an object")
    cid = c.get("id")
    _must(isinstance(cid, str) and ID.fullmatch(cid), f"bad id {cid!r}")
    _must(cid != LIST_CHECK["id"], f"{cid} is reserved for the built-in list comparison")
    where = c.get("where")
    _must(where in WHERE, f"{cid}: where must be one of {', '.join(WHERE)}")
    unknown = set(c) - (PERSON_KEYS if where == "person" else KEYS)
    _must(not unknown, f"{cid}: unknown keys {sorted(unknown)}")
    for key in ("title", "protects"):
        _must(isinstance(c.get(key), str) and c[key].strip(), f"{cid}: {key} is missing")
    if where == "person":
        return
    if where == "ci":
        runs = c.get("run")
        _must(isinstance(runs, list) and runs, f"{cid}: run must be a non-empty list of commands")
        for argv in runs:
            _strings(argv, f"{cid}: each command")
    else:
        _must("run" not in c, f"{cid}: a phone check is run by tools/prerelease_phone.py, not by commands")
    count = c.get("count")
    if count is not None:
        _must(count in COUNTS or (isinstance(count, dict) and set(count) == {"output"}
                                  and isinstance(count["output"], str) and _regex(count["output"], 1)),
              f"{cid}: count must be one of {', '.join(COUNTS)} or {{\"output\": regex with one group}}")
        _must("min_tests" in c, f"{cid}: a count needs min_tests")
    if "min_tests" in c:
        _must(type(c["min_tests"]) is int and c["min_tests"] >= 1, f"{cid}: min_tests must be a whole number >= 1")
        _must(count is not None, f"{cid}: min_tests needs a count")
    if "modules" in c:
        _must(count in ("unit", "screenshots"), f"{cid}: modules only go with count unit or screenshots")
        _strings(c["modules"], f"{cid}: modules", MODULE.fullmatch)
    for key in ("proof", "apks"):
        if key in c:
            _strings(c[key], f"{cid}: {key}", _evidence_glob)
    if "expect" in c:
        _strings(c["expect"], f"{cid}: expect", _regex)
    _must(count is not None or "proof" in c or "expect" in c,
          f"{cid}: a {where} check must prove it ran: count with min_tests, proof or expect")
    if "needs" in c:
        _strings(c["needs"], f"{cid}: needs", lambda n: n in NEEDS)
        _must(len(set(c["needs"])) == len(c["needs"]), f"{cid}: needs has duplicates")
    if "timeout_minutes" in c:
        _must(type(c["timeout_minutes"]) is int and 1 <= c["timeout_minutes"] <= 300, f"{cid}: timeout_minutes must be 1 to 300")
    if "max_skipped" in c:
        _must(type(c["max_skipped"]) is int and c["max_skipped"] >= 0, f"{cid}: max_skipped must be >= 0")
        _must(count in COUNTS, f"{cid}: max_skipped needs a count of {', '.join(COUNTS)}")
    if "leave_out" in c:
        _check_leave_out(cid, where, c["leave_out"])


def _check_leave_out(cid, where, leave_out):
    """Tests the phone runner never starts, each with why (a test that could touch the owner's real data)."""
    _must(where == "phone", f"{cid}: only a phone check may leave tests out; CI runs them all")
    _must(isinstance(leave_out, dict) and leave_out, f"{cid}: leave_out must be a non-empty object")
    for test, reason in leave_out.items():
        _must(TEST_NAME.fullmatch(test), f"{cid}: leave_out {test!r} is not class#method")
        _must(isinstance(reason, str) and len(" ".join(reason.split())) >= MIN_NOTE,
              f"{cid}: leave_out {test}: write a reason of at least {MIN_NOTE} characters")


def validate_list(data):
    _must(isinstance(data, dict) and set(data) == {"checks", "planned"}, "the list must have exactly checks and planned")
    _must(isinstance(data["checks"], list) and data["checks"], "checks must be a non-empty list")
    _must(isinstance(data["planned"], list), "planned must be a list")
    seen = set()
    for c in data["checks"]:
        _check_entry(c)
        _must(c["id"] not in seen, f"duplicate id {c['id']}")
        seen.add(c["id"])
    for p in data["planned"]:
        _must(isinstance(p, dict) and set(p) == PLANNED_KEYS, f"a planned check needs exactly {sorted(PLANNED_KEYS)}")
        _must(isinstance(p["id"], str) and ID.fullmatch(p["id"]) and p["id"] not in seen | {LIST_CHECK["id"]},
              f"bad, reserved or duplicate planned id {p['id']!r}")
        _must(isinstance(p["title"], str) and p["title"].strip(), f"{p['id']}: title is missing")
        _must(type(p["issue"]) is int and p["issue"] > 0, f"{p['id']}: issue must be an issue number")
        seen.add(p["id"])
    return data


def counts_tests(check):
    return check.get("count") is not None


# ---- Running one check -------------------------------------------------------------------------

def git(root, *args):
    out = subprocess.run(["git", "-C", root, *args], stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True)
    if out.returncode:
        raise RuntimeError(f"git {' '.join(args)} failed: {out.stderr.strip()}")
    return out.stdout


def head(root):
    sha = git(root, "rev-parse", "HEAD").strip()
    if not SHA.fullmatch(sha):
        raise RuntimeError(f"git rev-parse HEAD gave {sha!r}")
    return sha


def dirty(root, untracked=False):
    """Changed tracked files, plus anything new in the Room schemas (a version bump without its file).

    [untracked]: also every untracked file that isn't ignored. Before a run it would be built and tested
    under this commit's name; after one, build output that isn't ignored is the build's business.
    """
    lines = git(root, "status", "--porcelain", f"--untracked-files={'all' if untracked else 'no'}").splitlines()
    lines += git(root, "status", "--porcelain", "--untracked-files=all", "--", SCHEMAS).splitlines()
    return sorted(set(line for line in lines if line.strip()))


def sha256(path):
    digest = hashlib.sha256()
    with open(path, "rb") as f:
        for block in iter(lambda: f.read(1 << 20), b""):
            digest.update(block)
    return digest.hexdigest()


def new_result(cid, run_id):
    return {"id": cid, "status": "failed", "problems": [], "tests": None, "skipped": None, "commit": "",
            "apks": {}, "proof": {}, "expect": [], "left_out": [], "device": None, "seconds": 0, "run_id": run_id}


def count_problems(check, tests, skipped):
    """What the list asks of a counting check; the report asks it again."""
    if not counts_tests(check):
        return []
    if not tests:
        return ["no test ran"]
    problems = []
    if tests < check["min_tests"]:
        problems.append(f"{tests} tests ran, the list asks for at least {check['min_tests']}")
    if "max_skipped" in check and (skipped or 0) > check["max_skipped"]:
        problems.append(f"{skipped} tests skipped, at most {check['max_skipped']} may be")
    return problems


def finish(result, check, completed, started):
    """Sets the status last: passed only when the run got to its end and nothing went wrong."""
    result["problems"] += count_problems(check, result["tests"], result["skipped"])
    result["seconds"] = round(time.monotonic() - started, 1)
    result["status"] = "passed" if completed is True and not result["problems"] else "failed"
    return result


def write_atomic(path, data):
    """Readers see the whole file or none: a crash half-way leaves no result, never half of one."""
    os.makedirs(os.path.dirname(os.path.abspath(path)), exist_ok=True)
    partial = f"{path}.{os.getpid()}.partial"
    with open(partial, "w", encoding="utf-8") as f:
        json.dump(data, f, indent=1, sort_keys=True)
        f.write("\n")
        f.flush()
        os.fsync(f.fileno())
    os.replace(partial, path)


def child_env(previous, base=None):
    env = dict(os.environ if base is None else base)
    # The release key never reaches a check, even if the caller's shell has it.
    for key in [k for k in env if k.startswith("LOCUS_KEYSTORE_")]:
        del env[key]
    env.pop("LOCUS_PRERELEASE_PREVIOUS", None)
    if previous:
        env["LOCUS_PRERELEASE_PREVIOUS"] = previous
    return env


def tee(argv, cwd, env, timeout):
    """(exit code or None on timeout, output). stderr goes in too: unittest prints its count there."""
    try:
        # Its own session, so a timeout or Ctrl-C ends Gradle's daemons and test processes with it.
        proc = subprocess.Popen(argv, cwd=cwd, env=env, stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
                                text=True, errors="replace", bufsize=1, start_new_session=True)
    except OSError as e:
        return 127, f"{argv[0]}: {e}\n"
    timed_out = []
    timer = threading.Timer(max(timeout, 0), lambda: (timed_out.append(True), kill_group(proc)))
    timer.start()
    chunks = []
    try:
        for line in proc.stdout:
            sys.stdout.write(line)
            chunks.append(line)
        code = proc.wait()
    except KeyboardInterrupt:
        kill_group(proc)
        raise
    finally:
        timer.cancel()
        proc.stdout.close()
    sys.stdout.flush()
    return (None if timed_out else code), "".join(chunks)


def kill_group(proc):
    """Kills the child's own process group, never ours (start_new_session made the child its leader)."""
    try:
        group = os.getpgid(proc.pid)
        if group == proc.pid and group != os.getpgrp():
            os.killpg(group, signal.SIGKILL)
    except (ProcessLookupError, PermissionError):
        pass  # already gone


def evidence(root, check):
    """The files and folders a run of [check] creates, so leftovers from an earlier run never count."""
    paths = []
    for pattern in check.get("proof", []) + check.get("apks", []):
        paths += glob.glob(os.path.join(root, pattern), recursive=True)
    mode = check.get("count")
    if mode in ("unit", "screenshots"):
        paths += [os.path.join(root, m, "build", "test-results") for m in check.get("modules") or check_tests_ran.modules(root)]
    elif mode == "device":
        paths.append(os.path.join(root, "app", "build", "outputs", "androidTest-results"))
    return paths


def _in_build(root, path, what):
    real = os.path.realpath(path)
    rel = os.path.relpath(real, os.path.realpath(root)).split(os.sep)
    if rel[0] == ".." or "build" not in rel[:-1] + (["build"] if rel[-1] == "build" else []):
        raise RuntimeError(f"refusing to {what} {path}: not in a build folder of {root}")
    return real


def prepare_evidence(root, check):
    """Deletes the old evidence, and makes the folder of each fixed proof path: a tool that writes there
    (pinned_downloads.py --json) doesn't create it."""
    for path in evidence(root, check):
        real = _in_build(root, path, "delete")
        if os.path.isdir(real) and not os.path.islink(path):
            shutil.rmtree(real)
        elif os.path.lexists(path):
            os.remove(path)
    for pattern in check.get("proof", []) + check.get("apks", []):
        if not glob.has_magic(pattern):
            os.makedirs(_in_build(root, os.path.join(root, os.path.dirname(pattern)), "create"), exist_ok=True)


def hashes(root, patterns, problems, label):
    found = {}
    for pattern in patterns:
        files = sorted(p for p in glob.glob(os.path.join(root, pattern), recursive=True) if os.path.isfile(p))
        if not files:
            problems.append(f"no {label} file matches {pattern}")
        for path in files:
            found[os.path.relpath(path, root).replace(os.sep, "/")] = sha256(path)
    return found


def _run_commands(root, check, result, previous, env):
    prepare_evidence(root, check)
    child = child_env(previous, env)
    deadline = time.monotonic() + 60 * check.get("timeout_minutes", 60)
    output = []
    for argv in check["run"]:
        code, text = tee(argv, root, child, deadline - time.monotonic())
        output.append(text)
        if code != 0:
            result["problems"].append(f"{' '.join(argv)} " + ("timed out" if code is None else f"exited with {code}"))
            break
    return "".join(output)


def _measure(root, check, result, output):
    problems, mode = result["problems"], check.get("count")
    if isinstance(mode, str):
        found, result["tests"], result["skipped"] = check_tests_ran.check(root, mode, check.get("modules", ()))
        problems += found
    elif isinstance(mode, dict):
        found = re.findall(mode["output"], output)
        if found:
            result["tests"] = int(found[-1])
        else:
            problems.append(f"the output has no test count ({mode['output']})")
    for pattern in check.get("expect", []):
        if re.search(pattern, output):
            result["expect"].append(pattern)
        else:
            problems.append(f"the output doesn't show {pattern}")
    result["proof"] = hashes(root, check.get("proof", []), problems, "proof")
    apks = hashes(root, check.get("apks", []), problems, "APK")
    result["apks"] = {os.path.basename(path): digest for path, digest in apks.items()}


def run_check(root, check, out, run_id, previous=None, env=None):
    """Runs one CI check and writes out/<id>.json once, at the end."""
    if "emulator" in check.get("needs", []) and (os.environ if env is None else env).get("GITHUB_ACTIONS") != "true":
        # connectedDebugAndroidTest installs on, and wipes Locus Debug on, every device adb sees.
        raise UsageError(f"{check['id']} runs only in GitHub Actions: here Gradle would install the tests on every "
                         "attached phone and wipe Locus Debug's data. On a phone, use tools/prerelease.sh --serial.")
    started, result, completed = time.monotonic(), new_result(check["id"], run_id), False
    problems = result["problems"]
    try:
        before = result["commit"] = head(root)
        problems += [f"before the run the tree has changes: {line}" for line in dirty(root, untracked=True)]
        if not problems:
            output = _run_commands(root, check, result, previous, env)
            _measure(root, check, result, output)
        after = head(root)
        if after != before:
            problems.append(f"HEAD moved during the run: {before} -> {after}")
        problems += [f"after the run the tree has changes: {line}" for line in dirty(root)]
        result["device"] = (env or os.environ).get("LOCUS_PRERELEASE_DEVICE") or None
        completed = True
    except Exception as e:  # noqa: BLE001 - any error is a failed check, with its reason
        problems.append(f"error: {type(e).__name__}: {e}")
    finish(result, check, completed, started)
    write_atomic(os.path.join(out, f"{check['id']}.json"), result)
    return result


# ---- The report --------------------------------------------------------------------------------

def _is(value, kind):
    if kind == "int?":
        return value is None or type(value) is int and value >= 0
    if kind == "str?":
        return value is None or isinstance(value, str)
    if kind == "number":
        return type(value) in (int, float) and value >= 0
    if kind == "strs":
        return isinstance(value, list) and all(isinstance(v, str) for v in value)
    if kind == "hashes":
        return isinstance(value, dict) and all(isinstance(k, str) and isinstance(v, str) and HASH.fullmatch(v) for k, v in value.items())
    return isinstance(value, str)


FIELDS = {"id": "str", "status": "str", "problems": "strs", "tests": "int?", "skipped": "int?", "commit": "str",
          "apks": "hashes", "proof": "hashes", "expect": "strs", "left_out": "strs", "device": "str?", "seconds": "number", "run_id": "str"}


def result_problems(check, r, commit, run_id):
    """Why a result doesn't prove that [check] passed on [commit] in [run_id]; empty when it does."""
    if not isinstance(r, dict):
        return ["the result is not a JSON object"]
    wrong = [f"field {k} is missing" if k not in r else f"field {k} has the wrong type" for k, kind in FIELDS.items()
             if k not in r or not _is(r[k], kind)]
    if wrong:
        return wrong
    p = []
    if r["id"] != check["id"]:
        p.append(f"the file is named {check['id']} but says {r['id']}")
    if r["status"] != "passed":
        p.append(f"status is {r['status']}")
    p += [f"reported: {x}" for x in r["problems"][:10]]
    if r["commit"] != commit:
        p.append(f"ran on commit {r['commit'][:12] or 'unknown'}, not {commit[:12]}")
    if r["run_id"] != run_id:
        p.append(f"belongs to run {r['run_id']}, not {run_id}")
    if counts_tests(check) and r["tests"] is None:
        p.append("no test count")
    p += count_problems(check, r["tests"], r["skipped"])
    for key, label in (("proof", "proof file"), ("apks", "APK")):
        names = list(r[key])
        for pattern in check.get(key, []):
            want = pattern if key == "proof" else os.path.basename(pattern)
            if not any(fnmatch.fnmatchcase(n, want) for n in names):
                p.append(f"no {label} for {pattern}")
    p += [f"the output didn't show {e}" for e in check.get("expect", []) if e not in r["expect"]]
    if sorted(r["left_out"]) != sorted(check.get("leave_out", {})):
        p.append("it left out " + (", ".join(r["left_out"]) or "nothing") + ", the list says "
                 + (", ".join(sorted(check.get("leave_out", {}))) or "nothing"))
    return p


def weakenings(old, new):
    """How [new] (a list) asks less than [old]: each removed check and each weaker rule, named."""
    now, out = {c["id"]: c for c in new["checks"]}, []
    for o in old["checks"]:
        cid, n = o["id"], now.get(o["id"])
        if n is None:
            out.append(f"{cid} was removed")
            continue
        if n.get("where") != o.get("where"):
            out.append(f"{cid}: where changed from {o.get('where')} to {n.get('where')}")
        if "min_tests" in o and not n.get("min_tests", 0) >= o["min_tests"]:
            out.append(f"{cid}: min_tests went from {o['min_tests']} to {n.get('min_tests', 'none')}")
        if "max_skipped" in o and not n.get("max_skipped", float("inf")) <= o["max_skipped"]:
            out.append(f"{cid}: max_skipped went from {o['max_skipped']} to {n.get('max_skipped', 'none')}")
        out += [f"{cid}: newly leaves out {t}" for t in sorted(set(n.get("leave_out", {})) - set(o.get("leave_out", {})))]
        if "count" in o and (o["count"], o.get("modules")) != (n.get("count"), n.get("modules")):
            out.append(f"{cid}: count changed from {json.dumps(o['count'])} to {json.dumps(n.get('count'))}"
                       + (f" (modules {o.get('modules')} to {n.get('modules')})" if o.get("modules") != n.get("modules") else ""))
        for key in ("expect", "proof", "apks"):
            out += [f"{cid}: {key} {e} was removed or changed" for e in o.get(key, []) if e not in n.get(key, [])]
    return out


def list_changes(root, previous, data):
    """(problems, what was compared) of today's list against the one at tag [previous]."""
    ref = f"refs/tags/{previous}"
    try:
        git(root, "rev-parse", "--verify", "--quiet", ref + "^{commit}")
    except RuntimeError:
        return [f"{previous} can't be found here: fetch the tag (git fetch origin tag {previous})"], ""
    if not git(root, "ls-tree", "--name-only", ref, "--", LIST_PATH).strip():
        return [], f"{previous} has no list yet, nothing to compare"
    try:
        old = json.loads(git(root, "show", f"{ref}:{LIST_PATH}"))
        return weakenings(old, data), f"compared with {previous}"
    except (ValueError, TypeError, KeyError, AttributeError) as e:  # its list must still be readable
        return [f"{previous}'s list can't be read or compared: {type(e).__name__}"], ""


def _list_row(root, previous, data, row):
    if not previous:
        row.update(state="not run", why="No --previous given: nothing to compare with.")
        return
    row["problems"], row["detail"] = list_changes(root, previous, data)
    row["state"] = "failed" if row["problems"] else "passed"
    row["result"] = {"tests": None, "skipped": None, "seconds": 0, "device": None, "apks": {}}


def read_results(folder):
    """{id from the file name: [(path, data or None, error or None)]}, from every *.json under [folder]."""
    found = {}
    for where, dirs, files in os.walk(folder):
        dirs.sort()
        for name in sorted(files):
            if not name.endswith(".json"):
                continue
            path = os.path.join(where, name)
            try:
                with open(path, encoding="utf-8") as f:
                    entry = (path, json.load(f), None)
            except (OSError, ValueError) as e:
                entry = (path, None, f"unreadable: {type(e).__name__}")
            found.setdefault(name[:-5], []).append(entry)
    return found


def parse_notes(checks, values, kind):
    """{id: text} from ID=TEXT arguments; unknown ids and short notes are usage errors."""
    by_id, notes = {c["id"]: c for c in checks}, {}
    for value in values:
        cid, sep, text = value.partition("=")
        text = " ".join(text.split())
        if not sep or cid not in by_id:
            raise UsageError(f"--{kind} {cid!r}: no check with that id (tools/prerelease.py list)")
        if len(text) < MIN_NOTE:
            raise UsageError(f"--{kind} {cid}: write at least {MIN_NOTE} characters")
        if cid in notes:
            raise UsageError(f"--{kind} {cid} given twice")
        if kind == "done" and by_id[cid]["where"] != "person":
            raise UsageError(f"--done {cid}: only a person's check can be confirmed; a {by_id[cid]['where']} check must pass")
        notes[cid] = text
    return notes


def evaluate(data, results, commit, run_id, asked, jobs_result=None, reasons=(), done=(), previous=None, root=ROOT):
    """(rows, problems outside any check). A row: check, state, problems, reason, note, result."""
    checks = [LIST_CHECK] + data["checks"]
    reasons, done = parse_notes(checks, reasons, "reason"), parse_notes(checks, done, "done")
    found = read_results(results)
    rows, extra = [], [f"a result for {cid}, which is not in the list" for cid in sorted(set(found) - {c["id"] for c in data["checks"]})]
    for c in checks:
        row = {"check": c, "problems": [], "reason": reasons.get(c["id"]), "note": done.get(c["id"]), "result": None}
        if c is LIST_CHECK:
            _list_row(root, previous, data, row)
        elif c["where"] == "person":
            row["state"] = "confirmed" if row["note"] else "to check"
        elif c["where"] not in asked:
            row["state"] = "not run"
        else:
            row["problems"] = list(dict.fromkeys(_row_problems(c, found.get(c["id"], []), commit, run_id, row)))
            row["state"] = "failed" if row["problems"] else "passed"
        if row["reason"] and row["state"] in ("passed", "confirmed"):
            raise UsageError(f"--reason {c['id']}: that check {'passed' if row['state'] == 'passed' else 'is confirmed'}; a reason is only for one that didn't")
        rows.append(row)
    # A job that dies early leaves its placeholder result (failed), so a failed job shows as a failed CI
    # check. When none failed, the failure is unexplained, whatever the phone rows or reasons say.
    if jobs_result not in (None, "success") and not any(r["check"]["where"] == "ci" and r["state"] == "failed" for r in rows):
        extra.append(f"the workflow's jobs ended {jobs_result}, but no check says so")
    return rows, extra


def _row_problems(check, entries, commit, run_id, row):
    if not entries:
        return ["no result: it didn't run, or didn't get to its end"]
    if len(entries) > 1:
        return [f"{len(entries)} results for one check"]
    path, result, error = entries[0]
    if error:
        return [error]
    row["result"] = result
    return result_problems(check, result, commit, run_id)


def verdict(rows, extra):
    """(the verdict line, exit code)."""
    blocking = [r for r in rows if not r["reason"]]
    failed = sum(r["state"] == "failed" for r in blocking) + len(extra)
    not_run = sum(r["state"] == "not run" for r in blocking)
    person = sum(r["state"] == "to check" for r in blocking)
    if failed or not_run or person:
        return f"NOT READY: {failed} failed, {not_run} not run, {person} to check by a person", 1 if failed else 3
    n = sum(bool(r["reason"]) for r in rows)
    return ("READY" + (f", with {n} written reason{'s' if n != 1 else ''}" if n else "")), 0


def esc(value, limit=300):
    """Text from results and reasons, safe in a Markdown table and in the terminal."""
    text = " ".join(str(value).split())
    text = html.escape(text, quote=False).replace("|", "\\|").replace("`", "\\`")
    return text if len(text) <= limit else text[:limit - 1] + "…"


def _name(row):
    """The check, and the tests it leaves out: shown in every state, so leaving one out is never silent."""
    c = row["check"]
    left = "".join(f". Left out: {esc(t)}: {esc(why.rstrip('.'))}" for t, why in sorted(c.get("leave_out", {}).items()))
    detail = f". {esc(row['detail'])}" if row.get("detail") else ""
    return f"{esc(c['title'])} ({c['id']}){left}{detail}"


def _ahead(row):
    return f" Going ahead: {esc(row['reason'])}" if row["reason"] else ""


def _passed_cells(row):
    r = row["result"]
    apks = ", ".join(f"{esc(n, 80)} {h[:12]}" for n, h in sorted(r["apks"].items())) or "-"
    dash = lambda v: "-" if v is None else esc(v, 120)  # noqa: E731
    return f"| {_name(row)} | {row['check']['where']} | {dash(r['tests'])} | {dash(r['skipped'])} | {r['seconds']} | {dash(r['device'])} | {apks} |"


def _table(lines, title, header, body):
    lines += ["", f"## {title}", ""]
    lines += ([header, "|" + "---|" * header.count(" | ") + "---|"] + body) if body else ["None."]


def render(data, rows, extra, commit, run_id):
    line, code = verdict(rows, extra)
    by = lambda *states: [r for r in rows if r["state"] in states]  # noqa: E731
    out = [line, "", f"Commit {commit}, run {esc(run_id)}."]
    failed = [f"| {_name(r)} | {r['check']['where']} | {'; '.join(esc(p) for p in r['problems'][:10])}.{_ahead(r)} |" for r in by("failed")]
    failed += [f"| (the run) | - | {esc(p)}. |" for p in extra]
    _table(out, "Failed", "| Check | Where | What went wrong |", failed)
    _table(out, "Not run", "| Check | Where | Why |",
           [f"| {_name(r)} | {r['check']['where']} | {r.get('why', 'Not asked in this run.')}{_ahead(r)} |" for r in by("not run")])
    _table(out, "To check by a person", "| Check | What to look at | State |",
           [f"| {_name(r)} | {esc(r['check']['protects'])} | "
            + (f"confirmed by a person: {esc(r['note'])}" if r["state"] == "confirmed" else "to check." + _ahead(r)) + " |"
            for r in by("to check", "confirmed")])
    _table(out, "Passed", "| Check | Where | Tests | Skipped | Seconds | Device | APK |", [_passed_cells(r) for r in by("passed")])
    _table(out, "No check yet", "| Check | Issue |", [f"| {esc(p['title'])} ({p['id']}) | #{p['issue']} |" for p in data["planned"]])
    out += ["", line]
    return "\n".join(out) + "\n", code


def report(data, results, commit, run_id, asked, jobs_result=None, reasons=(), done=(), previous=None, root=ROOT):
    """(report text, exit code)."""
    if previous is not None and not VERSION.fullmatch(previous):
        raise UsageError("--previous must look like v1.2.3")
    if not SHA.fullmatch(commit or ""):
        raise UsageError("--commit must be a full 40-character sha")
    if not RUN_ID.fullmatch(run_id or ""):
        raise UsageError("--run-id: 1 to 64 letters, digits, - or _")
    if not set(asked) <= {"ci", "phone"}:
        raise UsageError("--asked: ci, phone, or both")
    if jobs_result is not None and jobs_result not in JOBS_RESULTS:
        raise UsageError(f"--jobs-result: one of {', '.join(JOBS_RESULTS)}")
    rows, extra = evaluate(data, results, commit, run_id, asked, jobs_result, reasons, done, previous, root)
    return render(data, rows, extra, commit, run_id)


# ---- start: the whole thing from the Mac -------------------------------------------------------

def capture(argv, cwd=ROOT):
    out = subprocess.run(argv, cwd=cwd, stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True)
    if out.returncode:
        raise RuntimeError(f"{' '.join(argv)} failed: {out.stderr.strip()[:500]}")
    return out.stdout


class Start:
    """Dispatches the workflow, runs the phone part meanwhile, waits, downloads and reports.

    It only reads from GitHub and starts the one workflow: gh api (GET), gh workflow run, gh run list,
    view and download. Nothing else.
    """

    def __init__(self, args, root=ROOT, gh=capture, phone=None, sleep=time.sleep, log=print, data=None):
        self.args, self.root, self.gh, self.sleep, self.log = args, root, gh, sleep, log
        self.phone = phone
        self.data = data or load_list()

    def run(self):
        a = self.args
        reasons, done = list(a.reason), list(a.done)
        parse_notes([LIST_CHECK] + self.data["checks"], reasons, "reason")
        parse_notes([LIST_CHECK] + self.data["checks"], done, "done")
        if a.previous and not VERSION.fullmatch(a.previous):
            raise UsageError("--previous must look like v1.2.3")
        if a.resume and not re.fullmatch(r"\d{1,20}", a.resume):
            raise UsageError("--resume takes the number of a workflow run")
        if a.serial is not None and not re.fullmatch(r"[A-Za-z0-9][A-Za-z0-9._:-]{0,63}", a.serial):
            raise UsageError("--serial: the serial adb devices shows")
        commit = head(self.root)
        changes = dirty(self.root, untracked=True)
        if changes:
            raise UsageError("the tree has changes; the report must be about one commit:\n  " + "\n  ".join(changes[:10]))
        run_id = "p" + secrets.token_hex(6)
        if a.dry_run:
            return self._dry_run(commit, run_id)
        if self.gh(["gh", "api", f"repos/{{owner}}/{{repo}}/commits/{commit}", "--jq", ".sha"], self.root).strip() != commit:
            raise UsageError(f"{commit} is not on GitHub: push it first")
        gh_run = None
        if a.resume:
            gh_run, run_id = a.resume, self._check_run(a.resume, commit)
        elif not a.skip_ci:
            gh_run = self._dispatch(commit, run_id)
        folder = os.path.join(self.root, "build", "prerelease", f"{commit[:12]}-{run_id}")
        results = os.path.join(folder, "results")
        os.makedirs(results)  # fresh: an earlier run's files never mix in
        if a.serial:
            self.log(f"Phone part on {a.serial}, while CI runs.")
            (self.phone or _phone)(self.root, a.serial, os.path.join(results, "phone"), run_id)
        jobs = None
        if gh_run:
            jobs = self._wait(gh_run)
            self.gh(["gh", "run", "download", gh_run, "--pattern", "result-*", "--dir", os.path.join(results, "ci")], self.root)
        asked = (["ci"] if gh_run else []) + (["phone"] if a.serial else [])
        text, code = report(self.data, results, commit, run_id, asked, jobs, reasons, done, a.previous, self.root)
        with open(os.path.join(folder, "report.md"), "w", encoding="utf-8") as f:
            f.write(text)
        self.log(text + f"\nSaved in {os.path.relpath(folder, self.root)}/report.md")
        return code

    def _dry_run(self, commit, run_id):
        a = self.args
        self.log(f"Would check that {commit} is on GitHub (gh api repos/{{owner}}/{{repo}}/commits/{commit}).")
        if a.resume:
            self.log(f"Would read run {a.resume}'s title, check it names {commit}, and wait for it.")
        elif not a.skip_ci:
            prev = f" -f previous={a.previous}" if a.previous else ""
            self.log(f"Would run: gh workflow run {WORKFLOW} --ref {a.ref} -f commit={commit} -f run_id={run_id}{prev}")
            self.log(f"Would wait for the run titled {TITLE.format(commit=commit, run_id=run_id)!r}.")
        self.log(f"Would run the phone part on {a.serial}." if a.serial else "No --serial: the phone part would be not run.")
        self.log(f"Would download result-* into build/prerelease/{commit[:12]}-{run_id}/results and print the report.")
        return 0

    def _dispatch(self, commit, run_id):
        argv = ["gh", "workflow", "run", WORKFLOW, "--ref", self.args.ref, "-f", f"commit={commit}", "-f", f"run_id={run_id}"]
        if self.args.previous:
            argv += ["-f", f"previous={self.args.previous}"]
        self.gh(argv, self.root)
        title = TITLE.format(commit=commit, run_id=run_id)
        for _ in range(60):
            listed = json.loads(self.gh(["gh", "run", "list", "--workflow", WORKFLOW, "--event", "workflow_dispatch",
                                         "--limit", "50", "--json", "databaseId,displayTitle"], self.root))
            ids = [str(r["databaseId"]) for r in listed if r.get("displayTitle") == title]
            if len(ids) == 1:
                if self._check_run(ids[0], commit) != run_id:
                    raise RuntimeError(f"run {ids[0]} is not the one just started")
                self.log(f"CI run {ids[0]}: {title}")
                return ids[0]
            if len(ids) > 1:
                raise RuntimeError(f"{len(ids)} runs are titled {title!r}")
            self.sleep(5)
        raise RuntimeError(f"no run titled {title!r} appeared within 5 minutes")

    def _check_run(self, gh_run, commit):
        """The run id in [gh_run]'s title, once it is this workflow, dispatched from --ref, about [commit]."""
        run = json.loads(self.gh(["gh", "run", "view", gh_run, "--json", "workflowName,headBranch,event,displayTitle"], self.root))
        m = TITLE_RE.fullmatch(str(run.get("displayTitle")))
        wrong = [f"{k} is {run.get(k)!r}, not {v!r}" for k, v in (("workflowName", WORKFLOW_NAME), ("event", "workflow_dispatch"),
                                                                    ("headBranch", self.args.ref)) if run.get(k) != v]
        if not m or m.group(1) != commit:
            wrong.append(f"its title {run.get('displayTitle')!r} doesn't name {commit}")
        if wrong:
            raise UsageError(f"run {gh_run} is not a pre-release run of {commit}: " + "; ".join(wrong))
        return m.group(2)

    def _wait(self, gh_run):
        for _ in range(4 * 60 * 6):  # 6 hours at 15 s
            state = json.loads(self.gh(["gh", "run", "view", gh_run, "--json", "status,conclusion"], self.root))
            if state.get("status") == "completed":
                conclusion = state.get("conclusion") or "failure"
                return conclusion if conclusion in JOBS_RESULTS else "failure"
            self.sleep(15)
        raise RuntimeError(f"run {gh_run} did not finish within 6 hours")


def _phone(root, serial, out, run_id):
    import prerelease_phone  # only on the Mac, when a phone is asked for
    return prerelease_phone.run_phone(root, serial, out, run_id)


# ---- Command line ------------------------------------------------------------------------------

def _list(data):
    for c in data["checks"]:
        how = []
        if counts_tests(c):
            how.append(f"at least {c['min_tests']} tests")
        how += ["proof files"] * ("proof" in c) + ["expected output"] * ("expect" in c)
        print(f"{c['id']:<28} {c['where']:<7} {c['title']}" + (f"  [{', '.join(how)}]" if how else ""))
    for p in data["planned"]:
        print(f"{p['id']:<28} {'none':<7} {p['title']}  [No check yet, #{p['issue']}]")


def _matrix(data):
    include = [{"id": c["id"], "timeout": c.get("timeout_minutes", 60) + 20, **{n: n in c.get("needs", []) for n in NEEDS}}
               for c in data["checks"] if c["where"] == "ci"]
    print(json.dumps({"include": include}, separators=(",", ":")))


def _parser():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    sub = parser.add_subparsers(dest="command", required=True)
    sub.add_parser("list")
    sub.add_parser("matrix")
    run = sub.add_parser("run")
    run.add_argument("id")
    run.add_argument("--out", required=True)
    run.add_argument("--run-id", required=True)
    run.add_argument("--previous")
    rep = sub.add_parser("report")
    rep.add_argument("--results", required=True)
    rep.add_argument("--commit", required=True)
    rep.add_argument("--run-id", required=True)
    rep.add_argument("--asked", required=True, help="ci, phone or ci,phone (empty: nothing)")
    rep.add_argument("--jobs-result")
    rep.add_argument("--markdown")
    rep.add_argument("--previous", help="the last release, vX.Y.Z: its list is compared with this one")
    st = sub.add_parser("start")
    st.add_argument("--serial", help="the phone for the phone part (adb devices); without it, that part is not run")
    st.add_argument("--skip-ci", action="store_true")
    st.add_argument("--previous", help="the last release, vX.Y.Z: passed to the checks, and its list is compared with this one")
    st.add_argument("--ref", default="main", help="the branch holding the workflow (default main)")
    st.add_argument("--resume", metavar="RUN", help="report on an earlier workflow run instead of starting one")
    st.add_argument("--dry-run", action="store_true")
    for p in (rep, st):
        p.add_argument("--reason", action="append", default=[], metavar="ID=TEXT", help="go ahead without this check, and why")
        p.add_argument("--done", action="append", default=[], metavar="ID=TEXT", help="a person checked this, and what they saw")
    return parser


def main(argv=None):
    args = _parser().parse_args(argv)
    try:
        data = load_list()
        if args.command == "list":
            _list(data)
        elif args.command == "matrix":
            _matrix(data)
        elif args.command == "run":
            return _run_main(data, args)
        elif args.command == "report":
            return _report_main(data, args)
        else:
            return Start(args, data=data).run()
        return 0
    except (UsageError, ListError) as e:
        print(f"error: {e}", file=sys.stderr)
        return 2
    except RuntimeError as e:  # gh or git failed while starting or waiting: nothing is ready
        print(f"error: {e}", file=sys.stderr)
        return 1


def _run_main(data, args):
    check = next((c for c in data["checks"] if c["id"] == args.id), None)
    if check is None or check["where"] != "ci":
        raise UsageError(f"{args.id} is not a CI check (tools/prerelease.py list)")
    if not RUN_ID.fullmatch(args.run_id) or (args.previous and not VERSION.fullmatch(args.previous)):
        raise UsageError("--run-id: letters, digits, - or _; --previous: vX.Y.Z")
    result = run_check(ROOT, check, args.out, args.run_id, args.previous)
    print(f"{check['id']}: {result['status']}, {result['tests']} tests, {len(result['problems'])} problems.")
    for p in result["problems"]:
        print(f"::error::{check['id']}: {p}")
    return 0 if result["status"] == "passed" else 1


def _report_main(data, args):
    asked = [a for a in args.asked.split(",") if a]
    text, code = report(data, args.results, args.commit, args.run_id, asked, args.jobs_result, args.reason, args.done, args.previous)
    sys.stdout.write(text)
    if args.markdown:
        with open(args.markdown, "a", encoding="utf-8") as f:
            f.write(text)
    return code


if __name__ == "__main__":
    sys.exit(main())

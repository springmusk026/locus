# Pre-release checks

One command runs every check before a release against one commit and ends in one report (#871). For weeks a device-test job was green while it ran 0 tests (#862). So nothing in this report can look green without having run.

## How to start it

On the Mac, on the release commit, with a clean tree and the commit pushed:

```sh
tools/prerelease.sh --serial R5CT1234 --previous v0.6.0
```

- It starts the workflow `.github/workflows/prerelease.yml` (`gh workflow run`) for this commit.
- Meanwhile it runs the phone part on the phone with that serial (`adb devices`). Without `--serial` the phone part is "not run".
- It waits for the workflow, downloads its results into `build/prerelease/<commit>-<run id>/results`, and prints the report. The report is also saved there as `report.md`.
- `--resume RUN` reports on an earlier workflow run instead of starting one. `--skip-ci` runs only the phone part. `--dry-run` prints what it would do.

The workflow can also be started by hand: Actions, Pre-release checks, Run workflow, with the full commit. That runs the CI part only, so its report says NOT READY. The job then ends green with a warning when nothing failed, and red when something failed.

It only reports. It never tags, publishes, merges, pushes or signs with the release key. The workflow reads no secrets.

## What the words mean

The report starts from the list of checks, `tools/prerelease_checks.json`, not from the results.

- **Passed**: the check ran on this commit in this run, reached its end, ran at least its least number of tests, and left its proof.
- **Failed**: anything else for a check that was asked for. No result, a result that can't be read, 0 tests, too few tests, another commit, another run, a missing proof file or APK, a test skipped that may not be. Also a run where a job failed but every check says it passed.
- **Not run**: nobody asked for it in this run, such as the phone part without `--serial`. It never counts as passed.
- **To check by a person**: section 6 of the plan. It stays this way until `--done ID=what you saw`.
- **No check yet**: planned checks with their issue. They don't change the verdict.

The first and last line is the verdict. `READY` needs every check passed, confirmed by a person, or going ahead with a written reason. Otherwise it is `NOT READY: n failed, n not run, n to check by a person`. The exit code is 0 for ready, 1 when something failed, 3 when nothing failed but it is not ready, and 2 for a usage error.

## Reasons

`--reason ID=TEXT` lets a release go ahead without a check that failed or did not run. The text needs at least 10 characters. The check is still shown as failed or not run, with "Going ahead: TEXT", but no longer blocks. A reason for a check that passed, or for an id that isn't in the list, is an error. Copy each reason into the release issue.

## How to add a check

Add one entry to `checks` in `tools/prerelease_checks.json`. The workflow needs no edit. For example:

```json
{
  "id": "monkey",
  "title": "Seeded monkey on the emulator",
  "where": "ci",
  "protects": "Random taps for five minutes don't crash the app.",
  "run": [["tools/monkey.sh", "--seed", "862"]],
  "count": {"output": "Events injected: (\\d+)"},
  "min_tests": 5000,
  "proof": ["app/build/outputs/monkey/log.txt"],
  "needs": ["java", "ndk", "emulator"],
  "timeout_minutes": 30
}
```

- `where`: `ci`, `phone` or `person`.
- `run`: commands as argument lists, no shell. Each runs from the repository root.
- How it proves it ran, at least one of:
  - `count` with `min_tests`: `unit`, `screenshots` or `device` count the JUnit reports against the source (`tools/check_tests_ran.py`; `modules` limits `unit` to some modules), and `{"output": "regex"}` reads a number from the output.
  - `proof`: files the run must create. They must be under a `build/` folder, because they are deleted before each run.
  - `expect`: regexes the output must match.
- Optional: `apks` (their SHA-256 go into the result), `needs` (`java`, `ndk`, `robolectric`, `emulator`), `timeout_minutes`, `max_skipped`.

An entry that proves nothing, an unknown key, a duplicate id or `min_tests` below 1 makes the list invalid, and then nothing runs. Gradle commands use `--no-build-cache`, so the tests really run in this run.

`tools/prerelease.py run ID` runs one check. Before it starts, it deletes the check's old proof files and test reports, so leftovers never count. It fails when the tree has changes before or after (including a new Room schema), or when HEAD moves during the run. It writes its result file once, at the end.

## The phone part

`tools/prerelease_phone.py` runs the device suite on the owner's phone, which also holds the real Locus and Locus Debug with real data. So:

- It uses its own app, Locus Check (`dev.locus.check`, tests in `dev.locus.check.test`), built with `-Plocus.check=true`. Without that build flag the build stays `dev.locus.debug`, and the phone part refuses to install it.
- Every command that changes the phone goes through one function, `own()`, which accepts only those two packages by exact match. The commands are a small fixed table: install, clear, force-stop, start the tests. There is no uninstall. Nothing else is ever installed, cleared or stopped.
- The serial must be given. Every adb call has `-s SERIAL`.
- It refuses to start while Locus or Locus Debug is in front or has a foreground service running.
- After installing, it checks that the test app instruments Locus Check and that the installed APKs are the ones just built, before it clears or starts anything.
- Each test runs in its own process, as the orchestrator does. The orchestrator itself isn't used, because it installs other packages.
- While tests run it watches the front app. If anything other than Locus Check, the launcher or the system comes to the front, it stops Locus Check and the run fails. Ctrl-C does the same.
- At the end it clears Locus Check's data. The app stays installed.
- Tests in `leave_out` are never started on the phone, and the report always names them. `ApprovalTest.allowFromTheNotification` is left out because it taps the first "Allow" in the notification shade, which could approve a real request in the real Locus. The emulator check still runs it. A left-out test that is no longer in the source fails the run, so a rename can't silently stop it protecting.

## What isn't covered yet

The "No check yet" section of every report lists them: the update lane, the release build opening every screen, a reply streaming over time, stopping at every step, provider faults, seeded random text and actions, every route, Linux isolation and Doze on a phone, and scheduled tasks stopped at each step. The device check needs `tools/device_tests.sh` from #862, and the phone part needs the `-Plocus.check=true` build flag from the first PR of #871. Until both are merged, those checks fail.

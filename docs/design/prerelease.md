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
- `--previous` names the last release. The checks get it, and the report compares the list with that release's list (see below).
- `--resume RUN` reports on an earlier workflow run instead of starting one. The run must be this workflow, started by hand from `--ref`, about this commit. `--skip-ci` runs only the phone part. `--dry-run` prints what it would do.
- The tree must be clean: no changed files and no untracked files that aren't ignored. An untracked file would be built and tested under this commit's name.

The workflow can also be started by hand: Actions, Pre-release checks, Run workflow, with the full commit. That runs the CI part only, so its report says NOT READY. Only commits on `main` or a `release/*` branch run: the workflow reads `main`'s caches, so the first job checks where the commit is before any of its code runs. The job then ends green with a warning when nothing failed, and red when something failed.

It only reports. It never tags, publishes, merges, pushes or signs with the release key. The workflow reads no secrets.

## What the words mean

The report starts from the list of checks, `tools/prerelease_checks.json`, not from the results.

- **Passed**: the check ran on this commit in this run, reached its end, ran at least its least number of tests, and left its proof.
- **Failed**: anything else for a check that was asked for. No result, a result that can't be read, 0 tests, too few tests, another commit, another run, a missing proof file or APK, a test skipped that may not be. Also a run where a job failed but every check says it passed.
- **Not run**: nobody asked for it in this run, such as the phone part without `--serial`. It never counts as passed.
- **To check by a person**: section 6 of the plan. It stays this way until `--done ID=what you saw`.
- **No check yet**: planned checks with their issue. They don't change the verdict.

## The list compared with the last release

A check could be weakened quietly by editing the list itself. So with `--previous vX.Y.Z` the report compares today's list with the list at that tag (`git show vX.Y.Z:tools/prerelease_checks.json`). The result is one built-in row, `list-changes` ("The list of checks itself"), shown like any other check:

- **failed**, naming each weakening: a removed check, a changed `where`, a lower `min_tests`, a higher or removed `max_skipped`, a new `leave_out` entry, or a removed or changed `count`, `modules`, `expect`, `proof` or `apks` entry. A tag that can't be found is failed too.
- **passed**, "compared with vX.Y.Z", or "vX.Y.Z has no list yet, nothing to compare" when the tag exists without the list.
- **not run** without `--previous`.

A weakening on purpose goes ahead like any failed check: `--reason list-changes=why`, copied into the release issue. New checks and stricter rules are never a weakening. The id `list-changes` is reserved.

The first and last line is the verdict. `READY` needs every check passed, confirmed by a person, or going ahead with a written reason. Otherwise it is `NOT READY: n failed, n not run, n to check by a person`. The exit code is 0 for ready, 1 when something failed, 3 when nothing failed but it is not ready, and 2 for a usage error.

## Reasons

`--reason ID=TEXT` lets a release go ahead without a check that failed or did not run. The text needs at least 10 characters. The check is still shown as failed or not run, with "Going ahead: TEXT", but no longer blocks. A reason for a check that passed, or for an id that isn't in the list, is an error. Copy each reason into the release issue.

## How to add a check

Add one entry to `checks` in `tools/prerelease_checks.json`. The workflow needs no edit. A work package that brings a planned check moves its entry from `planned` to `checks` under the same id, in the same PR as the check's code. For example:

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

`tools/prerelease.py run ID` runs one check. Before it starts, it deletes the check's old proof files and test reports, so leftovers never count, and makes the folder of each proof path that has no wildcard. It fails when the tree has changes or untracked files before, or changes after (including a new Room schema), or when HEAD moves during the run. A timeout or Ctrl-C ends the command's whole process group. It writes its result file once, at the end. A check that needs the emulator runs only in GitHub Actions: on a Mac, Gradle would install the tests on every attached phone and wipe Locus Debug.

Each CI job first uploads a placeholder result that says failed ("the job started, but left no result"). The real result overwrites it at the end. So a job that dies early, or a re-run that dies after an earlier attempt passed, still shows as failed.

## 16 KB pages

`release-build` and `play-build` also run `tools/check_page_size.py` on the APK and the bundle they just built: from 2027-02-01 Google Play refuses updates that don't support 16 KB memory pages. It names every native library with its result, and fails when it finds none. What it checks is in [RELEASING.md](../RELEASING.md#16-kb-pages). It adds no build and isn't part of pull request CI. The release APK here is arm64-v8a only; the bundle holds both ABIs, and the release workflow checks both APKs.

## The phone part

`tools/prerelease_phone.py` runs the device suite on the owner's phone, which also holds the real Locus and Locus Debug with real data. So:

- It uses its own app, Locus Check (`dev.locus.check`, tests in `dev.locus.check.test`), built with `-Plocus.check=true`. Without that build flag the build stays `dev.locus.debug`, and the phone part refuses to install it.
- Every command that changes the phone goes through one function, `own()`, which accepts only those two packages by exact match. The commands are a small fixed table: install, clear, force-stop, start the tests. There is no uninstall. Nothing else is ever installed, cleared or stopped.
- The serial must be given. Every adb call has `-s SERIAL`.
- It refuses to start while Locus or Locus Debug is in front (on any display or in split screen) or has a foreground service. Each service record is matched by its exact package, and a record that doesn't say `isForeground=false` counts as running.
- After installing, it checks that the test app instruments Locus Check and that the installed APKs are the ones just built, before it clears or starts anything.
- It builds with `$LOCUS_GRADLE`, or `./gradlew` when that isn't set. `LOCUS_GRADLE` is one program, run without arguments of its own. A lock script there must run the build on this Mac, in this worktree: the APKs are read from `app/build`.
- Each test runs in its own process, as the orchestrator does. The orchestrator itself isn't used, because it installs other packages.
- While tests run it watches the front app. If anything other than Locus Check, the launcher or the system comes to the front, on any display, it stops Locus Check and the run fails. Ctrl-C does the same.
- At the end it clears Locus Check's data. The app stays installed.
- Tests in `leave_out` are never started on the phone, and the report always names them. `ApprovalTest.allowFromTheNotification` is left out because it taps the first "Allow" in the notification shade, which could approve a real request in the real Locus. The emulator check still runs it. A left-out test that is no longer in the source fails the run, so a rename can't silently stop it protecting.

## Planned checks that turned into tests

These were planned as checks of their own. Their issues are closed, and their tests run inside other checks, which compare the tests that ran with the source (`tools/check_tests_ran.py`), so a class that didn't run fails there. `tools/test_prerelease.py` fails when a class named here is gone.

| Planned | Tests | Runs in |
|---|---|---|
| A reply streaming over time (#872) | `StreamSteadyTest`, `StreamSteadyEndTest`, `StreamStartTest`, `StreamThinkingTest`, `StreamReadingBackTest`, `AgentStreamStartTest` | `unit-tests` |
| Stop at every step: runs, queue, deletes (#873) | `RunStoppedAtEveryStepTest`, `QueuedMessageStoppedAtEveryStepTest`, `DeleteStoppedAtEveryStepTest`, `StagedDeleteStoppedAtEveryStepTest` | `unit-tests` |
| Stop at every step: backup, restore, sync (#874) | `BackupStoppedAtEveryStepTest`, `RestoreStoppedAtEveryStepTest`, `BackupRoundTripTest`, `InterruptedSyncTest` | `unit-tests` |
| Providers with faults (#875) | `MisbehavingServerTest`, `WireRulesTest` | `unit-tests` |
| Scheduled tasks stopped at each step (#853) | `RunEndDeathTest`, `RunOccurrenceTest`, `StaleTakeoverRetryTest`, `TaskLockTest`, `ScheduleRepairTest` | `unit-tests` |
| Every route and settings page opens (#878) | `ScreensOpenTest` (debug build), `RoutesListedTest` | `device-suite`, `phone-suite`, `unit-tests` |

`tools/smoothness/check_recording.py` is not run by any CI check: it needs a recording from a real phone. A person runs it for `person-streaming`. Its own tests run in `tools-tests`.

## The release build on an emulator

`update-lane` and `release-opens-every-screen` build this commit's x86_64 release APK with R8 and drive it from outside ([TESTING.md](../TESTING.md#update-test)). `tools/release_apks.sh` signs it, and the last release's APK, with a key made for the run, never the release key. The last release is `--previous`; without it, the script's own `FROM_TAG`. Each builds its own APK, so the two jobs don't depend on each other. The screens they save are text (uiautomator's XML), uploaded only when a check fails.

`.github/workflows/update-test.yml` runs both through the same `tools/prerelease.py run`, so they are tried every week and not only on release day.

## What isn't covered yet

The "No check yet" section of every report lists them: random actions, and Linux isolation and Doze on a phone. The release build's screens that aren't opened are in [TESTING.md](../TESTING.md#the-release-builds-screens).

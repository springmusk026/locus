# CI

`.github/workflows/ci.yml` checks every pull request. It used to be one job that ran unit tests,
lint, a debug build and a release build one after another (18–20 minutes). It is now four Gradle jobs
that run side by side, plus two small jobs around them. Instrumentation tests
(`instrumentation.yml`) and releases (`release.yml`) are separate workflows and are unchanged.

## Jobs

| Job | What it runs | NDK |
|---|---|---|
| `changes` | The Python checks (below), then lists the PR's files and says whether anything besides docs changed | – |
| `unit-tests` | `unitTests` (every module's JVM unit tests), then the Kover reports (artifact `coverage`) and `:koverVerifyUnit` (the coverage bound), then the committed Room schemas must match the build ([below](#room-schemas)) | no |
| `screenshots` | `recordRoborazziDebug`: only the screenshot tests (the `ScreenshotCategory` JUnit category), drawn and checked by the render guard ([below](#screenshots-run-only-screenshot-tests)) | no |
| `lint` | `lintDebug detekt --continue` (Android lint, then detekt in every module) | no |
| `debug-apk` | `:app:assembleDebug` (artifact `locus-debug-apk`) | yes |
| `release-r8` | `:app:assembleRelease -Plocus.abi=arm64-v8a`: R8 plus `verifyReleaseR8KeptNames`, then `tools/check_no_play_services.py` on the APK (no Google Play or Play services classes) | yes |
| `play` | `-Plocus.store=play :store:play:testDebugUnitTest :app:bundleRelease`, then the bundle must hold Play's update library (`--expect-present`); on PRs only when the Play code, a manifest or the build changes, and in every nightly and manual run ([updates](updates.md#play-build)) | yes |
| `build` | Needs all of the above; the one required check | – |

The four Gradle jobs are a [matrix](https://docs.github.com/en/actions/using-jobs/using-a-matrix-for-your-jobs)
with `fail-fast: false`, so one failure doesn't hide another. `build`
[needs](https://docs.github.com/en/actions/using-jobs/using-jobs-in-a-workflow#defining-prerequisite-jobs)
every job and runs with `if: always()`, so branch protection, `gh pr checks` and the merge tooling see
one check called `build`, as before. It fails unless every Gradle job passed, or all of them were skipped
because the PR changes only docs.

The release R8 build runs on every PR and is part of `build`. A missing keep rule once broke SSH in
release builds only. R8 is the slowest step (about 5 minutes), so `release-r8` is the job that decides
how long CI takes.

Only `debug-apk`, `release-r8` and `play` install the NDK: `core:terminal` runs ndk-build (libtermux.so) only
when an APK is packaged. Unit tests and lint never run `buildNdkBuild*`. `sdkmanager` installs the NDK
in about 10 seconds, which is faster than restoring a 1–2 GB cache entry, so the NDK is not cached.

## One task for the unit tests

`unit-tests` and the release workflow run `./gradlew unitTests`. They used to list
`testDebugUnitTest :core:agent:test :core:llm:test :core:model:test` by hand, so a new plain Kotlin
module's tests would never have run while CI stayed green. The convention plugins in `build-logic`
(`UnitTests.kt`) register `unitTests` in every module: `locus.android.library` and
`locus.android.application` point it at `testDebugUnitTest`, `locus.jvm.library` at `test`. Gradle
runs the task of that name in every module, so a module that applies a `locus.*` plugin is covered
as soon as it exists. Every module does: the root's Kover aggregation already needs each one to
apply Kover through those plugins. The Kover report tasks (`:koverHtmlReportUnit`,
`:koverXmlReportUnit`) are unchanged and read the same test runs.

## The tests really ran

A test task that finds nothing can pass: the device tests were green in December 2026 with
0 tests run (#862). After Gradle, `unit-tests`, `screenshots` and `play` run
`tools/check_tests_ran.py`, which counts the `@Test` methods of every class in the source and fails
when a class's JUnit report is missing or short, or a module ran nothing but skipped tests. The release
workflow and `instrumentation.yml` run it too; device tests may not be skipped at all, except the
classes listed with a reason in the script. `:bench:bench` already fails when no task matches.

## Screenshots run only screenshot tests

`recordRoborazziDebug` is Roborazzi's wrapper around the module's whole `testDebugUnitTest`, with
recording on. The screenshots plugin (`AndroidScreenshotsConventionPlugin`) applies to every feature
module and to `core/ui`, `core/designsystem` and `core/markdown`, so every view-model and logic test in
those modules ran a second time on every UI PR, and the record property made that run miss the build
cache. Now `ScreenshotTest` carries the JUnit category `ScreenshotCategory` (inherited by every
subclass), and when a record run is asked for (every task asked for is a `recordRoborazzi…` task, or
`-Proborazzi.test.record=true`) the plugin limits the module's test task to that category. Nothing is
lost: the other tests run in `unit-tests`, and the screenshot tests themselves run there too (without
drawing). Measured on `feature:settings`: see the PR (#581).

## Room schemas

Room writes the current version's schema into `core/database/schemas` while compiling, over the
committed file. An entity change without a version bump used to rewrite the newest file in CI's
working copy, the migration tests read that rewritten file and passed, and the committed file never
changed: users on that version would then fail Room's integrity check. Two checks now catch it:
`SchemaIdentityTest` pins each committed version's identity hash (locally too), and after the unit
tests CI fails when `git status` shows any change or untracked file under `core/database/schemas`
(docs/TESTING.md, "Database schema").

## Where the unit tests' time goes

Measured on 2027-01-01, from the JUnit reports of a full run on a Mac and the job times of three pull requests.
`unit-tests` is the longest job (20 to 27 minutes; `lint` 4 to 14, `screenshots` 7 to 19). Gradle runs the modules
side by side, but a module's own tests run one after another in one process, so `:core:data` ends alone, about 220
seconds after the last other module. What makes `:core:data` faster makes the job faster; elsewhere it hardly shows.
So `:core:data` alone runs its tests in two processes at once (`maxParallelForks`): 116 seconds instead of 202 for the
same 3,213 tests on a Mac. Three took 105, not worth the memory of another process.

Its time was mostly waiting: real scripts that sleep, commands with a `sleep 2` in them, and limits of seconds that a
test sat through. Those now wait for a fifth of the time, or for a file (`BriskSleep`, docs/TESTING.md, "How the tests are built"); every test still checks what it did. Seconds, before in the full run and after in a run of these classes alone,
so a part of the difference is the quieter machine:

| Test class | Before | After |
|---|---|---|
| `KeptScriptsTest` | 56.2 | 25.7 |
| `DeleteStoppedAtEveryStepTest` | 41.5 | 19.6 |
| `KeptSessionTest` | 37.1 | 10.2 |
| `MachineAgentsTest` | 25.2 | 7.9 |
| `CodingPathTest` | 16.2 | 4.2 |
| `RemoteExecutionTest` | 15.7 | 7.4 |
| `RemoteCommandLogTest` | 13.2 | 1.1 |
| `RemoteExecutionConflictTest` | 5.4 | 2.4 |
| `ScrubGuardTest` (`:core:agent`) | 17.7 | 6.7 |

These eight of `:core:data` took 210 of its 369 seconds, and take 79 now. In the modules with pictures, the first
screen drawn in each process costs 20 to 35 seconds, whatever it shows: fewer modules with pictures would help there,
faster tests wouldn't.

## Test timeout

Every unit-test task (`test…`; not `:bench:bench`, whose real runs take longer by design) has a 20-minute timeout (`TEST_TIMEOUT_MINUTES` in `build-logic/.../UnitTests.kt`;
`-Plocus.testTimeoutMinutes=N` overrides it). The slowest module's tests take a few minutes on a
runner; a deadlocked test (a latch, a socket, a process that never exits) used to hold the runner to
the job's 45-minute limit, and a killed job uploads no report. Gradle now stops the task and the job
uploads its reports.

## Python checks

The `changes` job checks the repository out and runs, in a few seconds on a runner that is already up:
the tools' unit tests (`python3 -m unittest discover -s tools -p 'test_*.py'`: the release guard,
the dependency-scan gate and the pinned-downloads check, whose tests also read the real pins, so a PR
adding a pin the script can't read fails here), `tools/changelog.py --check` (a malformed fragment used to show up only when
a release folded them) and `tools/i18n_check.py --strict` (CONTRIBUTING.md). They ran in no workflow
before.

## Coverage bound

`:koverVerifyUnit` fails the unit-tests job when the merged line coverage (the `unit` report the
job already builds, every module's tests on every module's code, generated code left out) is under
`KOVER_MIN_LINE_COVERAGE` in `build-logic/.../Kover.kt`. That constant is the one place the bound
lives. Six modules also have floors of their own, on their own tests' coverage of their own code
(`KOVER_MODULE_MIN_LINE_COVERAGE` beside it), so the merged number can't hide one of them losing
tests: core/agent 93% (93.8%, 15,434 of 16,447 lines), core/data 76% (77.2%, 16,018 of 20,760) and
core/linux 53% (54.1%, 1,118 of 2,067; 48.6% before `SystemReplaceTest` and `AlpineFetchTest`),
measured on 2026-12-18; core/remote 75% (76.3%, 1,387 of 1,818 lines), measured on
2026-12-31, when it left core/data; core/integrations 92% (93.0%, 4,312 of 4,637 lines) and core/backup 91%
(92.1%, 2,566 of 2,786 lines), measured on 2027-01-01, when they left core/agent and core/data. `:koverVerifyUnit` runs those modules' own `koverVerifyUnit` too. Other
modules have no rule, so a module without tests doesn't fail on its own.
It was set at 59%, just under the 59.6% (45,629 of 76,590 lines) measured on main on 2026-11-27
(`unitTests :koverXmlReportUnit`), so a change that drops coverage by more than about 0.6 points
(some 450 lines) fails. Raise it when coverage grows; don't lower it to make a change pass. It
reads the test run the job has just done, so it adds a second or two, not a job.

## Static analysis

[detekt](https://detekt.dev) runs in the lint job, in every module: the convention plugins
(`build-logic/.../Detekt.kt`) apply it wherever they apply Kover, so a new module has it too. Locally:

```sh
./gradlew detekt                      # every module; report in <module>/build/reports/detekt/
./gradlew :core:agent:detekt          # one module
./gradlew :core:agent:detektBaseline  # rewrite that module's baseline (detektBaseline: all modules)
```

- **Which detekt.** detekt 1.23.8, the newest stable release, is built against Kotlin 2.0.21 and
  refuses to run when its Kotlin is resolved to a newer one ("detekt was compiled with Kotlin 2.0.21
  but is currently running with …", [detekt#8582](https://github.com/detekt/detekt/issues/8582)); it
  also predates Gradle 9. The 2.0.0 line is still in alpha, and 2.0.0-alpha.6 (2026-08-04) is built
  against Kotlin 2.4.10, Gradle 9.6.1 and AGP 9.3.1
  ([release](https://github.com/detekt/detekt/releases/tag/v2.0.0-alpha.6),
  [compatibility table](https://detekt.dev/docs/introduction/compatibility/)). It runs its own
  Kotlin compiler (2.4.10) in a separate classpath, so the project's Kotlin 2.4.21 doesn't have to
  match. Plugin id `dev.detekt` (2.x moved from `io.gitlab.arturbosch.detekt`). The
  [Compose rules](https://mrmans0n.github.io/compose-rules/) 0.6.8 (`io.nlopez.compose.rules:detekt`,
  2026-10-09) target exactly that detekt
  ([release](https://github.com/mrmans0n/compose-rules/releases/tag/v0.6.8)). Move to 2.0.0 stable
  when it ships.
- **Rules.** detekt's defaults (`buildUponDefaultConfig`), the Compose rules' own defaults, and
  `config/detekt/detekt.yml` for the differences: the complexity rules #359 relies on stay at
  detekt's limits (cyclomatic complexity 14, 60-line functions, 600-line classes, nesting depth 4)
  and skip test sources; composables and top-level constants may be PascalCase
  ([detekt's Compose page](https://detekt.dev/docs/introduction/compose/)); `MaxLineLength` is off,
  since the code has no line limit to match (14,000 lines over 120 characters). No formatting rules
  run: detekt's ktlint wrapper is a separate plugin and isn't added.
- **No type resolution.** The plain `detekt` task parses source without compiling, so it needs no
  build of the module and analyses only `src/` (generated code under `build/` is never read). Rules
  that need types are skipped; `detektMain`/`detektDebug` would run them, at the cost of compiling.
- **Baselines.** Each module has `detekt-baseline.xml` with the findings on main when detekt was
  added (3,097 in all; the largest groups are magic numbers, return counts and 331 overly complex
  functions). A finding is matched by rule, file and signature, not line number, so edits elsewhere in
  the file don't resurface it, but a new function, a changed signature or a move to another file
  has to pass. Regenerate a module's baseline after
  fixing baselined code so stale entries drop out (CONTRIBUTING.md, "Static analysis and coverage"),
  never to let new findings in.
- **Cost.** All 26 modules take about 9 seconds locally when every one reruns (about 110
  CPU-seconds spread over the cores, Gradle configuration aside), and detekt's tasks are cacheable,
  so modules a PR doesn't touch come from the build cache. It runs in the lint job because a job of
  its own would bill another runner start, checkout and Gradle configuration for well under a
  minute of work; `--continue` lets lint and detekt both report.

## One NDK version

The NDK version is defined once, as `ndk` in `gradle/libs.versions.toml`. `core:terminal` reads it
(`ndkVersion = libs.versions.ndk.get()`), and every workflow that installs the NDK (CI's APK jobs,
the release build, the instrumentation tests and the native-libs rebuild) reads the same line with
`sed` and fails if it's missing. Native output depends on the NDK, so copies that drifted apart would
break the reproducible builds F-Droid checks (docs/FDROID.md). F-Droid's recipe
(`docs/fdroid/metadata/dev.locus.yml`) can't read the file and still repeats the version. The
native-libs workflow isn't triggered by `libs.versions.toml` (every dependency bump would rebuild
llama.cpp), so after changing the NDK, run it by hand.

## Workflow hygiene

- `actions/checkout` runs with `persist-credentials: false` in every job that doesn't push (CI,
  benchmarks, instrumentation, native libs, dependency scan, release), so the token isn't left in
  `.git/config` for the build and its plugins to read.
- The native-libs workflow refreshes the runner's package lists (`apt-get update`) before installing
  gawk, CMake and Ninja, and has a concurrency group: a new push to the PR cancels the old rebuild.
  Its `changes` job rebuilds only the library whose files changed (proot: `tools/build-proot.sh`,
  `core/linux/src/main/jniLibs`; llama.cpp: `tools/build-llama.sh`, `core/ondevice`'s `cpp` and
  `jniLibs`, `GgufArchitectures.kt`; the workflow itself: both), and nothing runs while the PR is a
  draft; marking it ready starts the check. A run by hand rebuilds both.
- The instrumentation workflow's AVD snapshot cache key includes the system image's revision, read
  from `sdkmanager --list`. A new image revision makes a new snapshot instead of restoring one taken
  on an older image.

## Gradle caching

- `gradle.properties` already turns on the Gradle build cache (`org.gradle.caching`), the configuration
  cache and parallel execution. KSP tasks still run one at a time, on purpose (`Ksp.kt`,
  google/ksp#3286).
- [`gradle/actions/setup-gradle`](https://github.com/gradle/actions/blob/v6.5.0/docs/setup-gradle.md)
  saves Gradle User Home after each job, including `caches/build-cache-1`, the local build cache.
  Cache keys include the job id and a hash of the matrix values, so each Gradle job gets its own
  entry. By default only the default branch writes to the cache; PRs only read from it
  ([cache-read-only](https://github.com/gradle/actions/blob/v6.5.0/docs/setup-gradle.md#using-the-cache-read-only)).
  Every merge refreshes these entries, and so does the nightly run ([below](#each-merge-runs-on-main)).
- `ci.yml` and `instrumentation.yml` turn off the action's own clean-up (`cache-cleanup: never`) and use
  `tools/ci_gradle.py cache-start` and `cache-trim` instead. The action's clean-up removes every file a run
  didn't open, small dependency descriptions (POMs) included. A run that finds what it needs in Gradle's
  index doesn't open them, so they were dropped, and the next run had to download them again. The logs of
  2026-12-23 and 24 show each job going back and forth between two sets of dependencies: `unit-tests` restored
  `...914549b9`, removed about 1,500 files and saved `...4ebddf21`; the next run restored that, removed 200 to
  440 and saved `...914549b9` again. After the smaller set, `unit-tests` took 60 to 94 s from starting Gradle to
  the first task of a module, after the larger one 28 to 39 s. Those needless downloads are where Maven Central
  refused (#909). The trim uses Gradle's own
  [clean-up settings](https://docs.gradle.org/current/userguide/directory_layout.html#dir:gradle_user_home:configure_cache_cleanup):
  build outputs and transforms this run didn't use go, downloads stay. Downloads of old versions therefore
  pile up slowly; "After:" in the "Trim the Gradle cache" step shows the size of `modules-2`.
  Reproduced on 2026-12-24 with Gradle 9.8.2, an empty Gradle home and `help` on this project: with the
  action's rule three runs downloaded 0, 311 and 0 files, `kotlin-gradle-plugins-bom` among them; with the
  trim 0, 0 and 0, and `--offline` works after it.
- The matrix holds only the jobs' names; what each one runs comes from the `changes` job's `specs`
  output. The hash in the cache key covers the matrix values, so when the tasks sat in the matrix, any
  edit to them gave the job a new key. It then restored whichever job had saved last. On 2026-12-23
  adding a field for `check_tests_ran.py` (#881) did that to `unit-tests` and `screenshots`: both read
  the `play` job's cache, and cached tasks in `unit-tests` fell from 276-280 of 860 to 98.
- Lint analysis tasks are incremental and cacheable
  ([AGP 7.0: lint tasks can be UP-TO-DATE](https://developer.android.com/build/releases/past-releases/agp-7-0-0-release-notes#lint-behavior-changes)).
  Their results come from the build cache for modules a PR doesn't touch.
- The configuration cache works locally and inside each CI job. setup-gradle has a
  [`cache-encryption-key`](https://github.com/gradle/actions/blob/v6.5.0/docs/setup-gradle.md#cache-encryption-key)
  input for configuration-cache data it stores in the Actions cache; it isn't set here. Configuring
  the build takes about 15 seconds per job, so carrying the configuration cache between jobs would
  save little.

## Refused downloads

Maven Central sometimes answers GitHub's runners with 429 (Too Many Requests). In order:

1. A normal run downloads nothing it had before (see above).
2. Gradle tries a download 6 times over about a minute (`GRADLE_OPTS` in each workflow).
3. `tools/ci_gradle.py run` then reads why Gradle failed. If refused downloads are all that failed, it asks the
   server once, prints the answer, waits 60, 120 and then 240 s, or as long as the server's `Retry-After` says,
   and runs Gradle again. Past 10 minutes of waiting in all it stops: a block can last much longer
   ([Maven Central on 429](https://central.sonatype.org/faq/429-error/), read 2026-12-24, which also asks
   people not to retry harder), and a job run again later gets another machine.

A failing test, lint or compile error next to the refused download ends the job as before: running again could
turn a real failure green. A plugin the server says doesn't exist (404) also fails at once. The benchmark
(it costs money) and the checks before a release have only step 2.

## Draft pull requests

The workflow runs on `pull_request` types `opened`, `synchronize`, `reopened` and
`ready_for_review`. Every job has `if: github.event.pull_request.draft != true`. While a PR is a
draft, the run shows as skipped and nothing is built. Marking it ready for review starts a full run,
and that run reports `build`.

## Docs-only changes

A PR that changes only files under `docs/` or Markdown files at the top level (`README.md`,
`CHANGELOG.md`…) skips the four Gradle jobs. `build` still runs and passes.

This doesn't use `paths-ignore` on the workflow. GitHub's
[Handling skipped but required checks](https://docs.github.com/en/pull-requests/collaborating-with-pull-requests/collaborating-on-repositories-with-code-quality-features/troubleshooting-required-status-checks#handling-skipped-but-required-checks)
says a workflow skipped by path filtering leaves its checks "Pending", which blocks merging, while a
job skipped by a conditional "reports Success". So the `changes` job lists the PR's files with the REST
API (`gh api …/pulls/N/files`). It needs no third-party action. The Gradle jobs then have
`if: needs.changes.outputs.code == 'true'`. A Markdown file anywhere else, such as a `NOTICE.md` or a
skill, counts as code.

## Each merge runs on main

A push to main (docs-only ones aside) runs the four usual PR jobs: `unit-tests`, `screenshots`, `lint` and
`debug-apk`. The reason is the cache. A PR can read Gradle caches only from its own runs and from main
([restrictions](https://docs.github.com/en/actions/reference/workflows-and-actions/dependency-caching#restrictions-for-accessing-a-cache)),
and setup-gradle writes them only on main. From #146 to 2026-12-23 only the nightly run did, so every PR
compiled and tested again whatever had merged since. On the morning of 2026-12-23 a PR for the update test
(#882) and one for the app's backups (#885) each took the same 280 of 860 `unit-tests` tasks from the cache.

Measured on the 373 successful PR runs from 2026-11-28 to 2026-12-23 that ran both jobs and whose cached commit
is on main, by how many code commits main had gained since that commit:

| Code commits since the cache | Runs | `unit-tests`, median | `lint`, median | The slower of the two, median |
|---|---|---|---|---|
| 0 | 16 | 563 s | 522 s | 590 s |
| 1-2 | 26 | 642 s | 601 s | 717 s |
| 3-5 | 44 | 696 s | 656 s | 774 s |
| 6-10 | 84 | 720 s | 674 s | 795 s |
| 11-20 | 115 | 763 s | 721 s | 833 s |
| 21 or more | 88 | 835 s | 725 s | 850 s |

These are different PRs on shared runners, not the same PR twice, and single runs vary by minutes. More than
half the runs were 11 or more commits behind; a run per merge should keep most within 5, so expect one to two
minutes off a typical PR, and more off one that touches few modules (a workflow-only PR on the cached commit:
114 s and 99 s). A PR that changes a core module still tests everything that depends on it.

Splitting `unit-tests` in two was considered and not done: `lint` takes nearly as long, both halves would
compile the same modules, and the merged coverage bound needs a third job after them.

- A merge doesn't cancel the run before it. GitHub keeps one run going and only the newest waiting one, so
  a burst of merges makes two runs, not ten. The event is part of the concurrency group's name, so a merge
  can't push out a waiting nightly run.
- It is also a check of the merged tree. A PR is merged on its own green run without being brought up to
  date first ([below](#only-the-jobs-a-change-needs)), so main can hold a combination no PR run saw.
- Runner time is free: standard runners cost nothing in a public repository
  ([billing](https://docs.github.com/en/billing/concepts/product-billing/github-actions)). The rule was set
  when the repository had run out of minutes.
- Caches share 10 GB per repository, and GitHub removes the entries unused for longest first. A run
  writes new build-cache and transform entries (about 0.3 to 0.6 GB a job) and reuses the dependency ones.

Two more runs on main:

- **Nightly** (`schedule`, 02:00 UTC): the full suite on main, the Play build included, but only when
  main's head differs from the commit the last successful nightly run checked (the
  `changes` job asks the workflow-runs API); a night without a merge would repeat that run on the same
  tree. It used to ask whether any commit was newer than 25 hours, and scheduled runs are often
  delayed, so a merge landing just after one night's run could fall outside the next night's window
  and never get a nightly run. Only a successful night counts, so a failed one (or one that never
  reached Gradle) is tried again the next night. The emulator workflow counts any finished night except
  cancelled runs and startup failures, since its minutes cost the most. It also refreshes the Gradle caches that PRs read. The emulator workflow
  (`instrumentation.yml`, 03:30 UTC) has the same gate, since its minutes cost the most, and so has its
  weekly run on API 34 and 36 (`instrumentation-weekly.yml`, Sundays 05:30 UTC), which asks about the last
  weekly run. GitHub turns off scheduled workflows in a public repository after 60 days without
  activity.
- **On demand**: Actions → CI → Run workflow (`workflow_dispatch`), on main or any branch.

Nothing depends on a CI artifact from main. Releases build their own APKs from the tag
(`release.yml`, a full `assembleRelease` with R8 and the kept-names check). The README badge shows
the latest run on main, a merge's or the nightly one.

## Only the jobs a change needs

Actions minutes are limited (the repository ran out in October 2026), so a pull request runs only the
Gradle jobs its files can affect. The `changes` job lists the PR's files and builds the matrix the
`gradle` job runs:

| Job | Runs on a PR when it touches |
|---|---|
| unit-tests, lint, debug-apk | any code (everything but docs) |
| screenshots | feature screens, the design system, shared UI, markdown, the app module, any `src/main/res`, a screenshot test, or build setup |
| release-r8 | the app module, keep rules (`*.pro`, `r8`), or build setup |
| play | `store/`, `core/data`'s `updates` package, `tools/check_no_play_services.py`, `app/src/play/`, any `AndroidManifest.xml`, or build setup |

Build setup is `gradle/`, any `*.gradle.kts`, `build-logic/`, `gradle.properties` and `ci.yml`; it
runs everything. Logic in core modules can't change what a screen draws, and a missing keep rule in
other modules is still caught by R8 in the nightly run and in every release build (`release.yml`).
Nightly and manual runs run all six; a merge to main runs unit-tests, screenshots, lint and debug-apk. A matrix job skipped with `if:` would still start a runner and
bill a minute, which is why the matrix itself is filtered.

Robolectric (unit-tests and screenshots) fetches its `android-all` jars from Maven Central into
`~/.m2` on first use; a failed fetch failed whole test classes and cost a full re-run. They are
cached (`actions/cache`, keyed by `gradle/libs.versions.toml`), so a run downloads them only after
a Robolectric or SDK version change.

Merging: a green PR that doesn't conflict with main and doesn't touch what merged since its run is
merged on that run; it isn't re-run just to be "up to date". The nightly run on main checks the
combined tree.

## Cancellation

Pushing again to a PR cancels that PR's run that is still going (`cancel-in-progress` for
`pull_request` events). Nightly and manual runs are not cancelled.

## Dependency scanning

Checked 2026-11-05. Two things watch the dependencies for known vulnerabilities, and neither blocks a
merge.

**`.github/workflows/dependency-scan.yml`** runs on PRs that touch the Gradle build (`gradle/**`,
`*.gradle.kts`, `build-logic/**`, `gradle.properties`), every Monday at 05:00 UTC, and on demand. It
isn't part of CI's `build` check. On a PR, `tools/dependency_scan_gate.py` reads the changed lines first
and skips the Gradle run and the scan only when every changed `*.gradle.kts` line is plainly test-only (a
test configuration's call, a blank line or a comment); anything else scans, and so does unreadable input
or a 3000-file PR. Any new artifact is also a change to
`gradle/verification-metadata.xml`, which always scans, and the weekly run reads everything.

| Job | What it does |
|---|---|
| `lockfile` | `./gradlew -I gradle/osv/runtime-lockfile.init.gradle :app:writeOsvLockfile` writes `:app`'s `releaseRuntimeClasspath` (what the APK ships, every module resolved) as a Gradle lockfile |
| `osv-scanner` | Google's reusable workflow scans that lockfile and `gradle/verification-metadata.xml`; the log has the table, the run has a SARIF artifact, and runs on main upload it to Security → Code scanning |
| `dependency-graph` | Scheduled and manual runs submit the shipped runtime dependencies to GitHub's dependency graph (`gradle/actions/dependency-submission`) |
| `dependency-graph-check` | PRs only, and only when the gate scans: generates that graph without submitting it, to check that it still works |

(Generating the graph inside the `lockfile` job's own Gradle run was tried: setup-gradle's
dependency-graph mode puts its plugin on the build classpath, and dependency verification rejects it.)

Choices:

- **Which files.** OSV-Scanner reads `gradle.lockfile`, `buildscript-gradle.lockfile` and
  `gradle/verification-metadata.xml` for Gradle; it doesn't read `libs.versions.toml`, and it resolves
  transitive dependencies only for Maven `pom.xml`
  ([supported lockfiles](https://google.github.io/osv-scanner/supported-languages-and-lockfiles/)).
  Locus has a version catalog and verification metadata but no dependency locking. The verification
  metadata lists every artifact Gradle downloads: build plugins, lint, test libraries and versions
  that lost conflict resolution (980 components). It shows build-tool exposure but not what ships.
  So the `lockfile` job writes the resolved runtime classpath in lockfile format (301 modules)
  without turning on locking, which would mean committing and refreshing lockfiles in every module.
- **The reusable workflow, pinned by SHA.** The action's README recommends its reusable workflows
  over the scanner action itself, whose "behavior might change in a minor patch update"
  ([osv-scanner-action](https://github.com/google/osv-scanner-action),
  [GitHub Action docs](https://google.github.io/osv-scanner/github-action/)). It's pinned to the
  commit of tag v2.7.0 (`b1d267ae…`), like every other action here, and the workflow pins its own
  actions by SHA. Its `download-artifact` input is for "preprocessed lockfiles", which is what the
  `lockfile` job uploads.
- **Report only.** `fail-on-vuln: false`, because the first scan wasn't clean (below). The scanner
  has no severity threshold, so failing on new HIGH or CRITICAL findings would need a filter over its
  JSON; add one once the runtime findings are fixed or triaged. SARIF goes to code scanning only from
  main: uploaded from a PR, every existing finding would show as new in the PR's code-scanning check.
- **The dependency graph.** GitHub can't read Gradle builds statically: its table of ecosystems lists
  Gradle with no static or transitive support, only "automatic dependency submission"
  ([dependency graph ecosystems](https://docs.github.com/en/code-security/supply-chain-security/understanding-your-software-supply-chain/dependency-graph-supported-package-ecosystems)).
  Before this, Dependabot had 0 alerts for a Gradle build that ships a Guava with a HIGH advisory. The
  weekly submission is limited to `:app`'s `releaseRuntimeClasspath`, so alerts are about what ships.

First results (osv-scanner 2.7.0, 2026-11-05):

- **Runtime (the APK):** one HIGH. Guava 32.0.1-android, pulled in by
  `androidx.javascriptengine:javascriptengine` 1.1.1: GHSA-xxph-c9ww-hj94 (CVE-2026-102554), memory
  exhaustion when `ObjectInputStream` deserializes a crafted `CompactHashMap`, `CompactHashSet` or
  `MapMakerInternalMap`; fixed in 33.7.2. Locus never deserializes Java objects (no `ObjectInputStream`
  or `readObject` in the code), so it isn't reachable. A Guava constraint, or a javascriptengine
  release with a newer Guava, would clear it.
- **Build tools** (verification metadata only, not shipped): 12 advisories in 11 packages (2 critical,
  6 high, 4 medium) in Guava (jre), Bouncy Castle 1.80.2, FreeMarker 2.3.32, jose4j 0.9.5, JDOM 2.0.6,
  commons-lang3 3.16.0, HttpClient 4.5.6 and kotlin-gradle-plugin 2.4.10 (a build-cache deserialization
  issue). They come with AGP, lint and the Kotlin plugin and run only on the build machine.

**Dependabot** (`.github/dependabot.yml`):

- Security updates are on in the repository settings. They're opened when an alert appears, not on a
  schedule, and "there is no interaction between the settings specified in the `dependabot.yml` file
  and Dependabot security alerts", apart from options such as grouping
  ([about security updates](https://docs.github.com/en/code-security/dependabot/dependabot-security-updates/about-dependabot-security-updates)).
  A `security` group with `applies-to: security-updates` per ecosystem puts its fixes in one PR. The
  weekly part is the dependency-graph submission, which is what lets Gradle alerts happen at all.
- Version updates stay monthly and grouped, to keep the noise low: every Gradle one needs its
  checksums added by hand (CONTRIBUTING.md, "Dependency verification"). A `cooldown` holds back new
  releases (7 days; 30 for a Gradle major) and applies only to version updates, never to security
  updates. Gradle has `open-pull-requests-limit: 3`; that limit doesn't touch security updates, which
  have "a separate, fixed limit of 10 open pull requests"
  ([options reference](https://docs.github.com/en/code-security/dependabot/working-with-dependabot/dependabot-options-reference)).

## Pinned downloads

Locus downloads its on-device models, the Alpine image and the coding agents from fixed addresses and
checks each file against a size or hash written in the code. Twice an upstream file was replaced or
removed (#779, #780) and users found out first. `.github/workflows/pinned-downloads.yml` runs
`tools/pinned_downloads.py` every Tuesday at 06:41 UTC and on demand.

The script reads the pins from the code (`OnDeviceModels.kt`, the GGUF `catalog.json`,
`AlpineImage.kt`, `AgentCatalog.kt`), not from a list of its own, and sweeps every `src/main` Kotlin
and JSON file for strings that look like a pinned hash or download address. A string no rule reads
fails the tools' unit tests in CI, so a new pin can't be added unchecked. It never downloads a pinned
file: it sends HEAD and follows each redirect by hand. Each pin gets one result:

| Result | Means |
|---|---|
| OK | The file answers. Hugging Face: its own record of the file (`x-linked-etag`, the SHA-256 it computed, `x-linked-size` and `x-repo-commit`) equals the pin. Elsewhere the pin equals the publisher's record: the GitHub release asset's digest and size, npm's `dist.integrity`, or the `.sha256` beside the file (Alpine, Kiro). With no record, only that the file answers. |
| BROKEN | Gone (400, 401, 403, 404, 410, 451; Hugging Face answers 401 for a deleted repo, Kiro's CDN 403 for a missing file), changed (a hash, size or integrity differs), or moved (a 301 or 308, or a redirect to another path on the same host, even when the file still answers there). Confirmed by a second try after a pause. |
| UNCHECKED | Couldn't tell: a timeout, a connection error, 408, 429, 5xx, a rate limit, a record that can't be read, or the 90-second budget running out. Tried 3 times (a 4th only to confirm a broken answer); it never fails the run. |

A broken pin fails the run and opens one issue (or updates the open one; it comments only when the
set of broken pins changes, and leaves closing to a person). Newer upstream versions (Hugging Face's
`main`, npm's `latest`, GitHub's latest release, Kiro's manifest, Alpine's latest-stable) are notices
in the run's summary, marked "far behind" for a new major version or a pinned file over 60 days old.

What it can't prove: outside Hugging Face, no file's bytes are read, so an OK says the publisher still
lists the pinned hash, not that the file still has it; the app's own check after download still
decides. The pins in `tools/build-*.sh` (the native builds) aren't read.

By hand: `python3 -I tools/pinned_downloads.py` (about 20 seconds; `--list` only reads the pins).
Exit 0 means nothing is broken, 1 that something is, 2 that a pin couldn't be read.

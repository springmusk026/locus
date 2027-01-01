# Testing

Three suites, plus a build check:

- **JVM unit tests** (most of them): no emulator and no network; Robolectric only where a test needs
  Android itself (screenshots, resources, the app module). `./gradlew unitTests` runs them all, on every PR.
- **Instrumentation tests** (`app/src/androidTest`): the real app on a phone or emulator, for what
  only shows up there (startup, Hilt at runtime, the foreground service, process death, WorkManager,
  notifications). See [Instrumentation tests](#instrumentation-tests).
- **Agent benchmarks** (`:bench`): how often the agent finishes real tasks with a real model. See
  [Benchmarks](#benchmarks).
- **The R8 kept-names check**: a release build fails when a class found by name at run time was
  renamed or removed by R8. See [Release builds and R8](#release-builds-and-r8).
- **Two tests of the release build, from outside**: an [update from the last release](#update-test) and a
  [tour of the main screens](#the-release-builds-screens), on an emulator, weekly and before a release.

A run that finds no tests can still end green, so each test job then compares the reports with the
source: `python3 tools/check_tests_ran.py unit` (or `screenshots`, or `device`) counts every class's
`@Test` methods and fails when a report is missing or short (#862). It's in CI's `unit-tests`,
`screenshots` and `play` jobs, the release workflow and the device-test workflow.

`tools/stats.sh` counts them. On 2026-11-26 (commit `2f5cd0c9`) it found 4,576 `@Test` methods:
4,490 JVM unit and screenshot tests, 48 in the benchmark harness and 38 instrumentation tests, in
88k lines of test code. The script's header says how it counts.

## Running

```sh
./gradlew unitTests
```

`unitTests` runs every module's JVM unit tests. The convention plugins (`build-logic`) register it in
each module: an Android module's `testDebugUnitTest` (never the release unit tests), a plain Kotlin
module's `test` (`:core:agent`, `:core:integrations`, `:core:llm`, `:core:model`, `:core:remote`). A new module that applies a `locus.*`
convention plugin is covered without a list to update; CI, the release workflow and
`tools/update-verification-metadata.sh` all run this name. One module: `./gradlew :app:unitTests`. One test class: `./gradlew :core:data:testDebugUnitTest --tests '*VaultIsolationTest*'`.

### On a Linux host

Two things depend on the machine, not the code:

- **System `sqlite3`.** The migration tests (`:core:database`, e.g. `SearchMigrationTest`) and
  `SearchTextTest` (`:core:data`) run the host's `sqlite3` binary. Their SQL uses
  `group_concat(... ORDER BY ...)`, which needs SQLite 3.44 or newer. On an older host (Debian 12 and
  Amazon Linux 2023 ship 3.40) they are skipped with "sqlite3 3.44 or newer is needed … found 3.40.1"
  instead of failing with `near "ORDER": syntax error`. On CI (`CI=true`) they fail instead, so they can't
  stop running unnoticed. The app itself uses the bundled SQLite (3.50) and isn't affected; install a newer
  `sqlite3` to run these tests locally.
- **Robolectric** (the screenshot tests) downloads its Android jars and takes a lock file under
  `user.home` (`~/.robolectric-download-lock`). Where that folder is read-only it fails with "Couldn't
  create lock file". The tests run in forked JVMs that don't inherit Gradle's own `-D` options, so pass
  the properties through the environment, which every JVM reads:
  `JAVA_TOOL_OPTIONS="-Duser.home=/tmp/robolectric-home" ./gradlew …`. Offline, point
  `-Drobolectric.dependency.dir=<folder with the android-all jars>` the same way. (Not tried on a
  read-only host; the property names are Robolectric's and the JDK's.)

### Database schema

Room writes the current version's schema into `core/database/schemas` while compiling. After an entity
change: bump `version` in `LocusDatabase`, add the migration, commit the new `<version>.json` and add its
identity hash to `SchemaIdentityTest`. Without a bump, Room rewrites the newest committed file and
`SchemaIdentityTest` fails (its pinned hash no longer matches); CI's unit-tests job also fails when
`core/database/schemas` differs from the commit. Never edit an existing file or pin.

## Is a streaming reply steady

Replies once jumped and flickered while they streamed, on a real phone, with every check green. Two checks look
for that. Both watch a chat that follows the end of a reply, except where noted:

- **`StreamSteadyTest`, `StreamSteadyEndTest`, `StreamStartTest`, `StreamThinkingTest`** and, for coding agents'
  chats, **`AgentStreamStartTest`** (`:feature:chat`, Robolectric, part of `unitTests`, so on every PR) stream a
  scripted reply into the real chat screens and step Compose's clock frame by frame, checking text positions,
  sizes and code colours, not pictures: a long reply, how a reply starts and ends, and one with thinking.
  **`StreamReadingBackTest`** drags back up while the reply streams and checks that the text being read stays put. Run them
  by themselves after a change to the transcript's scrolling, the Markdown rendering, the live thought or code
  highlighting: `./gradlew :feature:chat:testDebugUnitTest --tests '*Stream*'`.
- **`tools/smoothness/check_recording.py`** checks a screen recording from a phone, for what only shows up
  there: real frame times, the keyboard, a real model's pace. Run it before each release, and after a change to
  the parts above. Record a chat, at the phone's highest frame rate, while a long reply with headings, a list, a
  table and a code block streams, once without thinking and once with it; don't scroll by hand. Then run
  `python3 tools/smoothness/check_recording.py recording.mp4` (needs `ffmpeg` 5.1 or newer). It lists backward
  jumps and blinks with their times and exits with 0 (pass), 1 (fail) or 2 (couldn't check). A pass can name
  times it couldn't judge. Look at the recording at every time it lists: two lines drawn over each other for a
  frame can be reported as a blink, and a recolouring of only a word or two can be missed.
  - The open thinking panel scrolls its own text, which is reported as blinks. Check the two parts separately
    rather than ignoring the panel's place for the whole recording: the thinking with that band left out
    (`--to 13 --ignore 0.4:0.55`, in seconds and fractions of the screen's height), then the answer in full
    (`--from 13`).
  - Never commit a recording. The tool's own tests are in `tools/test_smoothness.py`.

## Coverage

Coverage comes from [Kover](https://kotlin.github.io/kotlinx-kover/gradle-plugin/) 0.9.11, applied
by the convention plugins in `build-logic/`. Every module adds its unit tests to a report variant
called `unit` (Android modules their `debug` build type, Kotlin modules their `jvm` target), and the
root project merges them:

```sh
./gradlew :koverHtmlReportUnit        # build/reports/kover/htmlUnit/index.html
./gradlew koverXmlReportUnit          # every module's XML, plus the merged one
python3 tools/coverage/summary.py     # the tables below, from those XML files
```

Use the `Unit` tasks: plain `koverHtmlReport` also runs the release unit tests. Generated Hilt, Room
and Compose classes are left out (`build-logic/.../Kover.kt`). The HTML report shows lines; branch
coverage is in the XML and the summary. CI builds the report from its test run and uploads it as
the `coverage` artifact, then runs `./gradlew :koverVerifyUnit`, which fails when the merged line
coverage is under `KOVER_MIN_LINE_COVERAGE` in `Kover.kt` (59%; it was 59.6% on 2026-11-27), or
when core/agent, core/backup, core/data, core/integrations, core/linux or core/remote falls under its own floor
(`KOVER_MODULE_MIN_LINE_COVERAGE`: 93%, 91%, 76%, 92%, 53% and 75%). Raise the bounds as coverage grows; docs/design/ci.md, "Coverage bound".

### Numbers

Line and branch coverage, own tests only (each module's tests on that module's code). "Before" is
the suite as of a909e35, "after" is this branch.

| Module | Lines before | Lines after | Branches before | Branches after |
|---|---:|---:|---:|---:|
| :app | 0.0% | 0.0% | 0.0% | 0.0% |
| :core:agent | 85.8% | 86.1% | 47.6% | 48.5% |
| :core:browser | 26.2% | 26.2% | 26.2% | 26.2% |
| :core:data | 15.6% | 40.7% | 15.1% | 23.1% |
| :core:database | 0.0% | 0.0% | n/a | n/a |
| :core:datastore | 0.0% | 0.0% | 0.0% | 0.0% |
| :core:designsystem | 26.3% | 26.3% | 14.5% | 14.5% |
| :core:linux | 0.0% | 0.0% | 0.0% | 0.0% |
| :core:llm | 88.0% | 91.2% | 58.3% | 65.0% |
| :core:model | 32.6% | 56.4% | 21.0% | 36.0% |
| :core:ondevice | 22.4% | 22.4% | 28.3% | 28.3% |
| :feature:activity | 6.5% | 6.5% | 4.3% | 4.3% |
| :feature:analytics | 0.0% | 0.0% | 0.0% | 0.0% |
| :feature:browser | 0.0% | 0.0% | 0.0% | 0.0% |
| :feature:chat | 7.8% | 17.2% | 7.2% | 14.4% |
| :feature:library | 0.0% | 0.0% | 0.0% | 0.0% |
| :feature:onboarding | 15.2% | 31.4% | 9.1% | 19.1% |
| :feature:settings | 0.0% | 8.1% | 0.0% | 1.3% |
| :feature:tasks | 0.0% | 0.0% | 0.0% | 0.0% |
| :feature:workspace | 6.6% | 6.6% | 10.4% | 10.4% |
| **All (merged)** | **33.4%** | **43.0%** | **24.1%** | **28.4%** |

The merged report also counts code run by another module's tests, which matters now that feature
and data tests run the real repositories: with it, `:core:database` is at 60.5% of lines,
`:core:datastore` 28.3%, `:core:browser` 42.1% and `:core:model` 79.5% (run the summary script for
the full table). Compose UI is most of what's uncovered in the feature modules.

## What's covered

- **Agent loop and policy** (`core:agent`): the order calls are let through or stopped (chat
  limits, Deny, read-only runs, forced confirmations, Ask/Allow), the safety reviewer and its
  fail-closed paths, plan mode, recovery of dangling calls, sub-agents, tool argument validation.
- **Secrets**: the vault's namespaces (connectors only ever reach `connector:` names, never
  provider keys, SSH credentials or `mcp-oauth:`/`chatgpt-oauth:` sessions), one provider's key never
  going to another provider, connector secrets scrubbed from replies and errors, integrations never
  echoing tokens.
- **Untrusted content**: every wrapper (browser, search, mail, GitHub, deploy logs) ends where Locus
  ended it, whatever the text contains.
- **Adapters** (`core:llm`): Anthropic, Responses and Chat Completions, including stream edge cases.
- **Repositories** (`core:data`): conversations and their branch tree, forks, search, workspace
  trash and path checks, the Library's connectors, settings and provider credentials.
- **ViewModels**: chat, home, settings and onboarding, end to end over the real data layer.
- **Database**: the v7→v8 migration and the full-text search SQL, on a real SQLite.
- **The app module** (`app/src/test`, Robolectric): where each way in lands according to the merged
  manifest (shares, the text-selection sheet and its on/off switch, the assist gesture, the four automation actions,
  the quick settings tile) and the static shortcuts' actions (`WaysInTest`); the tile's tap, locked
  and unlocked (`AskTileServiceTest`: Android 14's PendingIntent form, kept by a small shadow since
  Robolectric's TileService doesn't take one; every Robolectric test stays on SDK 36, so CI caches one
  android-all jar); shares becoming a draft, Direct Share only into a current share target, a refused file
  named (`ShareViewModelTest`); every route through the back stack's saved state, as after process
  death (`RoutesSavedStateTest`); the back-stack moves in `AppNavigation` (`AppNavigationTest`); and
  the app's Hilt graph (`AppGraphTest`, `@HiltAndroidTest` on `HiltTestApplication`: Hilt checks
  every binding the app's entry points need when it builds the test, and an automation request that
  doesn't parse is refused by the real activity). The Robolectric app has no native library folder,
  so `AppGraphTest` gives it an empty one, as `TestContext` does elsewhere.

## How the tests are built

- **`:core:testing`** (test classpath only) holds the doubles: `FakeDatabase` (the DAOs in memory,
  following the SQL in `Daos.kt`), `InMemoryDataStore`, `TestContext` (a Context that only answers
  for directories), and `TestGraph`, which wires the real repositories, runner and tool catalog as
  Hilt does, over those doubles and a Ktor `MockEngine`. `ScriptedProvider` answers chat requests
  with canned streams, so a test can run a whole agent turn. `Steps`, `everyStep` and `TestProcess` stop
  work at each of its writes and start the app again (see [below](#stopped-at-every-step)).
- **View models**: a test with `MainDispatcherRule` hands every view model it builds to `main.own(...)`
  (or to a `ViewModelHost` it clears itself). A view model's `viewModelScope` runs on Main, and work
  it sent to a real thread (a `withContext(io)`, a `flowOn`) resumes on Main when it ends; if that
  happens while the rule resets Main, a test fails at random with "Dispatchers.Main is used
  concurrently with setting it" (#800). When the test ends, the rule clears the view models it owns,
  waits until their scopes have finished (running its dispatcher's scheduler if it is a
  `StandardTestDispatcher`), and only then resets Main; a view model still running after 20 seconds
  fails the test by name. Wrap the construction itself, usually in the file's `vm()` factory:
  `OwnedViewModelsGuardTest` (in `:core:designsystem`) fails for a `FooViewModel(` in such a file
  that isn't inside `own(...)` or a host's `add(...)`. A view model kept in a field is built
  `by lazy`, after the rule has set Main.
- **Time**: use virtual time (`runTest`, `runCurrent`, `advanceTimeBy`). Pass `backgroundScope` as
  TestGraph's scope and drive it with `runCurrent()`; `advanceUntilIdle()` doesn't wait for
  background work. Where real time can't be avoided, wait on the event itself, not on the clock:
  a process's end with `ProcessHandle.onExit()` (`RemoteJobsTest`), a service's exit watcher with
  `Service.awaitExitNoted` (`LinuxKillReasonTest`), background deletion with
  `BrowserPages.awaitForgetting`, a view model's state with `StateFlow.first { … }`. A timeout there
  only bounds a broken run. A test that runs the real scripts on this machine gives them a `sleep` that takes a fifth
  of the time (`BriskSleep`), and a command that must still run while the test looks waits for a file, not for
  seconds. There's no `Thread.sleep` in `src/test`; keep it that way.
- **Ordering by timestamp**: a list sorted by `createdAt` or `updatedAt` can't rely on rows made a
  few milliseconds apart (a fast run makes them in the same millisecond). Stamp the times the test
  needs through the DAO, and compare wall-clock values against a time read before the action
  (`until >= switchedOn + duration`), never against the clock afterwards.
- **sqlite3**: `SearchMigrationTest` runs SQL through the system `sqlite3` (with FTS5 and JSON).
  It skips where that's missing, except on CI (`CI=true`), where it fails so it can't silently stop
  running. GitHub's `ubuntu-latest` image ships sqlite3 3.45.1.
- HTTP is a `MockEngine`, except where the connection itself is the test
  ([Providers that misbehave](#providers-that-misbehave)); no test reaches the network. (`:bench` is another exception, whose
  tests use a real HTTP client against loopback fixture servers and a scripted fake model; see
  [benchmarks](benchmarks/README.md). It also runs SSH end to end against an in-process server.)

## Seeded random inputs

Text rules and clocks break on inputs nobody thought to write down, so these tests make thousands up and check a
rule on each (#876):

| Test | Rule |
|---|---|
| `SecretScrubberSeededTest` (`:core:data`) | a planted fake secret never comes out of the scrubber, whole or split by invisible characters, in text or JSON, or under a name inside another name; a planted vault value doesn't come out of raw JSON with its escapes either; text without one stays the same |
| `HiddenTextSeededTest` (`:core:data`) | hidden characters go in one pass, halves of a character that come together included, a second changes nothing, and nothing a person sees is lost |
| `TaskTimingSeededTest` (`:core:data`) | the next run is ahead, on its day, at its time and never twice, across time zones, clock changes, clock jumps, late runs and edits |
| `VoiceApprovalsSeededTest` (`:feature:chat`) | an answer with a word for no, without one for yes, or longer than six words never approves, and a yes alone never confirms, in every language |
| `MarkdownSeededTest` (`:feature:chat`) | formulas are taken out of a reply without losing text, twice is the same as once, and any reply can be read aloud |
| `OutboundLinkPropertyTest` (`:core:data`) | no address is left in text sent to a chat app (it came first and has settings of its own) |

**How it works.** `SeededRule` (`:core:testing`) makes each input from a seed of its own. The seeds are fixed, so every run
tries the same inputs. When the rule is broken it leaves out parts of the input for as long as it still fails, then prints
the seed, the smallest input it found, and the command that tries that seed again:

```sh
LOCUS_SEED=876025 ./gradlew :core:data:testDebugUnitTest --rerun --tests "<class>.<test>"
```

An input that throws, or isn't done after a minute, breaks the rule too. `LOCUS_SEEDED_TIMES=50` tries fifty times as many
inputs; the pre-release check `seeded-random` does that. A bug found this way also gets a named test with its smallest input:
the seeds give other inputs once a generator changes. On another JDK, new characters or time-zone rules can change them too.

## Random actions

Most bugs around tasks came from two things that each worked alone. These tests do things in random order and check
the rules after every single one (#877):

| Test | What happens in it |
|---|---|
| `RandomActionsTest` (`:core:data`, over a real SQLite file) | tasks are made, edited, paused, resumed and deleted; they run on their schedule and by Run now, with news, no news, an error or a proposal; a run is held while other things happen; proposals are approved, declined and dismissed; chats are written in, renamed, pinned, drafted in, locked and deleted; an approval card waits and is answered; the clock moves up to a month; Locus restarts |
| `RandomChatDeletesTest` (`:feature:chat`) | chats are deleted from the chat list in ones to threes, with Undo, the message going away, the chat opened or changed meanwhile, time passing and restarts |

| Rule | From |
|---|---|
| each approval that waits is in Needs you once, nothing else is, and an unread result is there until it's read | [needs-you.md](design/needs-you.md), [approvals-waiting.md](design/approvals-waiting.md) |
| a paused or deleted task isn't scheduled and never starts (but a paused one by Run now), and its run stops | [scheduled-runs.md](design/scheduled-runs.md) |
| a run that was cut off by a restart doesn't send its prompt again | [scheduled-runs.md](design/scheduled-runs.md) |
| the clean-up deletes exactly the run chats it should: never one the user wrote in, renamed, pinned, locked or left a draft in, one that waits for them, a task's last result or a running one | [scheduled-runs.md](design/scheduled-runs.md), "Run chats" |
| a run is recorded as it ended (done, no news, failed, stopped), and what it proposed waits, the same call once | [scheduled-runs.md](design/scheduled-runs.md), [needs-you.md](design/needs-you.md) |
| no notification has the text of a locked chat, also one posted before it was locked | [app-lock.md](design/app-lock.md) |
| Undo brings a chat back as it was; a delete that wasn't undone takes it whole | [chat-selection.md](design/chat-selection.md), "The undo window" |

`RandomModel` works out what must be there from those pages, the actions and the prepared answers, not from the app; only
the id of a new proposal is read from the database. A rule no page states isn't checked.

Now and then `RandomActionsTest` picks a short group of actions that belong together, such as a run that proposes something,
eight days, dismiss. A rule can't fail where its case never comes up, so the test also fails when the lists of a pull request
no longer get to every case in `Reached`: an approval that expires, a run cut off by a restart, a run that ends in a locked
chat and so on.

The actions come from `SeededRule` (above), so a failure prints the seed and the shortest list of actions that still breaks
the rule, such as `CREATE(29, 50) PAUSE(43, 49) START(newest, 7)`: the first number picks the task or chat (`newest`: the one
made last), the second the kind of action. The clock is the test's own. A pull request tries 20 and 100 lists; the pre-release
check `random-actions` tries fifty times as many.

## Providers that misbehave

`MisbehavingServerTest` (`:core:data`, on every PR) sends a chat through the app's own OkHttp client, timeouts
included, to a server on this machine that does what real ones do on a bad day (#875). Each test runs the same script
for Chat Completions, Responses, Anthropic Messages and Gemini.

- **The chat:** a message with a picture, thinking, a tool call and its result, Stop in the middle of a reply, and a
  next message.
- **The faults:** a slow first byte, no answer at all, one byte at a time, a character split between two chunks, a
  connection reset or closed in the middle of a tool call, an error after the 200, 429 with a wait, 500, and a reply
  without its end marker. Also a rate-limited key with a backup key, a switch of networks in the middle of a reply,
  and an idle connection the server closed.
- **After each fault:** one clear message, no text twice, no half tool call run, and the next message works.

**Where it looks.** At `AgentRunner`, whose state is what the chat shows. Below it everything is real: the agent loop's
retries, `ProviderAccess` with the backup keys and the network switch, the adapter and the HTTP client. Only the
provider's address is swapped, for the local port.

**The server's rules.** `WireFormat.problems` reads each request and refuses what the provider's own docs say it
refuses, with the page next to each rule. `WireRulesTest` checks that each rule does refuse. Add a rule only with its
page and the date it was read.

**Time.** The waits between retries run on virtual time. The server never waits for a time either: a fault in the
middle of a reply comes once the test has seen the first half on the screen.

**What it can't show:** HTTP/2 and TLS (the local server speaks plain HTTP/1.1), and Android's own network stack.

## Stopped at every step

Android can kill Locus, the user can press Stop, and the disk can fill up between any two writes. Tests
that pick one moment by hand miss the others, so these stop the work at every one (#873):

| Test | Work stopped |
|---|---|
| `RunStoppedAtEveryStepTest` (`:core:data`) | an agent run with three tool calls, and the repair at the next start |
| `QueuedMessageStoppedAtEveryStepTest` (`:core:data`) | a message sent while the run works, and while its last reply comes in |
| `DeleteStoppedAtEveryStepTest` (`:core:data`) | the delete of a chat with a helper and something of every kind kept beside it, idle and running; of a temporary chat; of a coding agent's chat; and the clean-up at the next start |
| `StagedDeleteStoppedAtEveryStepTest` (`:feature:chat`) | a delete from the chat list with its undo window, with and without Undo |
| `BackupStoppedAtEveryStepTest` (`:core:backup`) | a manual backup over an earlier one and into a new file, and an automatic one (#874) |
| `RestoreStoppedAtEveryStepTest` (`:core:backup`) | a restore while it is checked and confirmed, and while it is swapped in at the next start (#874) |

After every stop the first four check that no tool call ran twice, no message is lost or doubled, each call has one
true answer, the chat isn't shown running, nothing is half deleted, and Continue finishes the task. After a delete
and a restart no setting or file names the deleted chat, and another chat has all it had.

Two things are allowed, because nothing could keep them: a message is lost when the process dies before it
was first written, and a task's record stays open when writing its end fails, until the next start closes it.

**How it works.** `everyStep` (`:core:testing`) runs the work with a `Steps` that stops at write 1, then 2,
and so on until the work ends undisturbed, once for each `Stop`: `KILLED` (the process dies before the
write; not even a `finally` runs), `CANCELLED` and `CANCELLED_AFTER` (the user stops it just before or just
after the write), and `FAILED` (the write fails, the ones after it work). `TestProcess` is one process of
the app over a folder. When it dies, the folder is copied at that moment, and the next `TestProcess`
starts on the copy with the app's own start-up repair; the tests repair nothing themselves.

**What a step is.** One call of a DAO method that writes, one changed DataStore value, or one file: a
workspace file a tool writes, the queued messages, a half-written reply, the staged deletes,
a draft.

- `Steps.watch` wraps each DAO's interface. Calls a DAO's own `@Transaction` method makes don't come
  through the wrapper, so such a method is one step. That matches SQLite, which keeps all of a transaction
  or none. `RoomFile` watches the SQL below Room and fails the test when a write wasn't counted, or when
  one DAO call wrote in more than one transaction.
- `:core:data` uses the real Room database in a file. `:feature:chat` has no desktop SQLite on its test
  classpath, so its test keeps `FakeDatabase` across the restart in place of the disk; the delete's SQL is
  stopped in `:core:data`.
- Killing a process here doesn't cut a write in half or lose what the system hadn't flushed yet. SQLite's
  journal and the write-then-rename of the files are trusted for that.

**When one fails**, the message names the way, the number and the write:

    - CANCELLED at step 4, MessageDao.insertAsLeafIfChat (after ...). Again: everyStep(only = Stop.CANCELLED to 4)

Pass that `only` to the test's `everyStep` call to run just that stop, under a debugger if needed. Take it
out afterwards: a test with `only` left in fails even when the stop passes. A test also fails when there was
nothing to stop, or when a write named in `expected` never came.

**Adding one.** Build the work on a `TestProcess`, call `steps.arm()` when the part to stop begins, then
`end()` and a new `TestProcess` on the result, and check. A write that isn't a DAO's or a DataStore's goes
through `steps.file` (or `steps.background` when the app hands it to another thread).

**Backup and restore.** `BackupPhone` is one process with the app's own `BackupManager`, Room, settings, vault
and agent-home in real files; only the Keystore and WorkManager are stand-ins. Its two tests compare
everything the phone holds, by kind, and a mix of two phones names what was mixed. `UsedPhone` fills every
table and changes every setting from what the code declares, so a new table or setting is covered without an
edit. Between two writes that no wrapper reaches, the test stops at the nearest moment it can see: the
progress of a backup, a seal being made. Of the many alike, all in the cache or the stage,
every third (a manual backup) or fortieth (unpacking) is a stop. The three clean-ups of the staged database (proposals, triggers,
outbox) count as one, and SQLite's own writes of the snapshot aren't cut. Passwords take one round in place
of 600,000 in the stopped tests; `BackupRoundTripTest`, which moves everything from one phone to another,
uses the real number. A cut SSH sync is covered by `InterruptedSyncTest`, at every request and every change
on the phone.

## Benchmarks

Unit tests check behaviour; the benchmark in `:bench` measures how often the agent finishes real
tasks with a real model. It has 57 tasks (counted by `tools/stats.sh` on 2026-12-27): 53 in five suites
(coding, web, SSH, multi-step work and prompt-injection robustness), 38 of them in the standard tier and
15 in a [hard tier](benchmarks/README.md#the-hard-tier), and 4 that check that a reply stays
[in the user's language](benchmarks/README.md#replies-in-the-users-language). They
are graded only by deterministic checks, and a run reports pass@1, pass^k and pass@k with tokens,
cost and time per trial. Published runs are in
[docs/benchmarks/README.md#results](benchmarks/README.md#results).

```sh
LOCUS_BENCH_API_KEY=... ./gradlew :bench:bench
```

Nothing runs with a real key on its own: run it locally, or from the manual "Benchmarks" workflow
with a repository secret. Every task's reference solution is replayed by a scripted fake model in
the normal unit tests, so the graders are checked on every PR. See
[docs/benchmarks/README.md](benchmarks/README.md).

## Release builds and R8

R8 only runs for release builds, so a class that a library or Locus finds by name at run time (a JCA
provider, a `ServiceLoader` entry, a JNI class, Room's `_Impl`) can be renamed or removed without any
JVM test noticing. That broke SSH in release builds once (#90). `app/r8-kept-names.txt` lists those
classes; after every minified build, `verify<Variant>R8KeptNames` checks that each one keeps its own
name in the R8 mapping and fails the build otherwise. CI builds the release APK for one ABI on every
PR to run it:

```sh
./gradlew :app:assembleRelease -Plocus.abi=arm64-v8a
```

Add a line to the file whenever Locus starts relying on a new by-name lookup.

## Instrumentation tests

They run the debug app, `dev.locus.debug`, on a connected phone or emulator, with a scripted model
instead of a real provider: no network, no API key, nothing of yours needed.

### Running on a phone

1. Turn on USB debugging and connect the phone (`adb devices` lists it). Android 13 or newer
   covers everything; older versions skip nothing but have no notification permission to grant.
2. Unlock it and leave it alone while the suite runs (about 10–20 minutes): the tests press Home,
   rotate the screen and open the notification shade. Keep the screen awake
   (Developer options → Stay awake) and turn off any lock that comes on by itself.
3. Run:

   ```sh
   ./gradlew :app:connectedDebugAndroidTest
   ```

   One class: `./gradlew :app:connectedDebugAndroidTest -Pandroid.testInstrumentationRunnerArguments.class=dev.locus.UndoTest`.
   The report is `app/build/reports/androidTests/connected/debug/index.html`.

**What it does to the phone.** It installs Locus Debug and the test APK, and Gradle uninstalls both
when it's done, so **any Locus Debug data on the phone is deleted** (the tests also wipe it before
each test). The release app, `dev.locus`, is a different app and is never touched. Set
`android.injected.androidTest.leaveApksInstalledAfterRun=true` to keep the APKs installed.

With several devices connected, every one runs the suite; set `ANDROID_SERIAL` to pick one.

### The check app

The check app, "Locus Check" (`dev.locus.check`), is a third app for running the suite on your own
phone. It shares nothing with Locus or Locus Debug, so the tests can wipe its data and leave your
Locus Debug chats alone. Build it with:

```sh
./gradlew :app:assembleDebug :app:assembleDebugAndroidTest -Plocus.check=true
```

`./gradlew :app:connectedDebugAndroidTest -Plocus.check=true` runs the suite in it and doesn't
touch Locus Debug. The test APK is `dev.locus.check.test`. The APKs land in the same folder as
normal debug builds, so check the package name before you install one by hand. With the flag there
is no release variant.

One test reaches outside the check app: `ApprovalTest.allowFromTheNotification` taps the first "Allow" in
the notification shade, which could be another app's, also a real approval in Locus. On a phone you use, leave
it out: `-Pandroid.testInstrumentationRunnerArguments.notClass=dev.locus.ApprovalTest#allowFromTheNotification`.

No workflow uses the flag, on a pull request or a release
(`tools/test_check_app.py` checks this).

### What's covered

| Test | What it checks |
|---|---|
| `ScreensOpenTest` | Every route in `Routes.kt` (listed in `OpenedRoutes.kt`) and every page a `SettingsDestination` names opens over home through the app's own navigation entries, with its real Hilt view model (a missing generated Hilt module crashes here, not at build time). Each shows its title (the browser: its name for TalkBack) and something besides, and back returns to home. All of them again in dark, with 200% text, in the right-to-left pseudolocale. A route that isn't listed fails it, and fails `RoutesListedTest` (JVM) on the pull request that adds it. Not opened: Appearance and the privacy map, two Settings pages no link names. |
| `LaunchTest` | MainActivity starts on setup on a first run, and at home otherwise; home's doors open and come back through the real navigation. |
| `LongTaskTest` | 64 tool steps (real file writes) run to the end with no step cap; during the run Compose keeps reaching idle and the main thread answers in under a second. |
| `ApprovalTest` | A tool set to Ask shows the approval card; Allow runs it, Deny is recorded (audit and an error result). In the background the request is a notification with Deny/Allow, and tapping Allow in the shade runs it. With two chats waiting, Allow on one notification and Deny on the other each reach their own chat. |
| `LifecycleTest` | Home mid-task: the run goes on in the foreground service with its notification and finishes in the background. Rotation and an activity recreation mid-task: it carries on and nothing runs twice. A run that starts as the last one ends keeps the service (#534). |
| `ProcessDeathTest` | The process dies mid-task; on the next start the chat offers Continue, and continuing finishes without repeating a step or the user's message. |
| `MidTaskTest` | A note sent while the agent works (#55) joins the same task once, after a step; `/btw` (#52) is answered apart and never enters the chat or the task. |
| `RestoreTest` | A confirmed restore is applied at the next start; a swap that fails part-way (forced with file modes) is rolled back and the "Restore didn't finish" notice shows once. |
| `ScheduledRunTest` | A scheduled task through WorkManager's test driver: the real worker runs and its result is recorded; a worker Android stops is recorded as stopped. |
| `RealSchedulerTest` | A daily task on Android's own job scheduler: Locus is ended and started again before its time, then it runs once by itself and the next day's run waits. Takes up to a minute and a half. |
| `UndoTest` | Change tracking (#68): a scripted turn edits files, the card shows them, and Undo all puts them back (the agent's version goes to the trash). |
| `DropdownsTest` | The browser's page helper and `browser_select` in a real WebView, on hand-written fixture pages (`androidTest/assets/dropdowns`): native and multi selects, a portal listbox outside a modal, an async autocomplete, a virtualised list, Bootstrap-style and hover menus, shadow DOM, a same-origin frame, overlays, re-rendered options, a date field. One class: `./gradlew :app:connectedDebugAndroidTest -Pandroid.testInstrumentationRunnerArguments.class=dev.locus.browser.DropdownsTest`. |
| `ArtifactNetworkTest` | An HTML preview in the chat reaches no local TCP socket (images, `fetch`, WebSocket, link hints) and sends no STUN packet, from the page or from frames it makes. The same page in an ordinary WebView must reach every one. See [artifacts.md](design/artifacts.md#checked-on-the-emulator). |
| `EarlyBroadcastTest` | A broadcast to a Hilt receiver before any test has built the graph is dropped instead of ending the run (#862; see [How it's built](#how-its-built)). |
| `StoreScreenshotsTest` | Not a check: takes the README and store screenshots from demo content, and only with `-Pandroid.testInstrumentationRunnerArguments.storeScreenshots=true` (skipped otherwise). See [docs/screenshots/README.md](screenshots/README.md). |

**Where it has run.** Only on the CI emulator (API 35, x86_64): all 42 tests passed there on
2026-12-24. `RealSchedulerTest` and the two cases named last above for `ApprovalTest` and `LifecycleTest`
were written on 2027-01-01 and **have only been compiled so far**. Between 7 November and 23 December it ran in full once, on 2026-12-04; the other nightly runs
that got as far as the emulator were too short to have run it, and the reports that still exist say 0
tests (#862). `StoreScreenshotsTest` has also run on a phone; nothing records the other classes running on one.
Most likely to need adjusting on a given phone: `ApprovalTest.allowFromTheNotification`
(it drives SystemUI's shade, whose layout differs by manufacturer), `LifecycleTest`'s rotation
(phones that ignore a forced orientation), and `RestoreTest.c_`/`d_` (they rely on Android enforcing
file modes for the app's own files, and fail early with a clear message if it doesn't).

### How it's built

- **Runner and application** (`testing/LocusTestRunner.kt`): `LocusTestRunner` runs every test in a
  Hilt test application (`@CustomTestApplication`) that starts like `LocusApplication`: a confirmed
  restore is applied in `attachBaseContext`, through the same `LocusStartup` code. The rest of
  startup runs once the test's Hilt graph exists. Until then a system broadcast to a Hilt receiver
  (`BOOT_COMPLETED` to `ReminderReceiver` on an emulator that has just booted) would crash the process,
  which the app itself can't do: its graph is always there. The runner drops such a broadcast
  (`onException`); every other exception still ends the run.
- **Orchestrator**: each test runs in its own process (`testOptions.execution` in
  `app/build.gradle.kts`). Hilt builds a new graph per test, and two DataStores on one file in one
  process fail; it also gives the two-phase tests their real restart. There's no `clearPackageData`:
  `LocusTest` wipes Locus's data itself before each test (database, settings, workspace, agent home,
  queued messages, restore stage; not the vault or its Keystore key) and cleans up after.
- **Two-phase tests** (`ProcessDeathTest`, `RestoreTest`, `RealSchedulerTest`): the first test is `@KeepDataAfter`, the
  second `@KeepDataBefore`, and `@FixMethodOrder(NAME_ASCENDING)` keeps them in order. The
  orchestrator ends the first test's process with the task still running (or the restore staged),
  so the second test is a genuine next start. Run such a class whole, never one of its methods.
- **The model** (`testing/FakeModel.kt`): `FakeNetworkModule` replaces the app's `NetworkModule`
  (`@TestInstallIn`) with a Ktor `MockEngine`. Requests to `llm.test` are answered by the test's
  `FakeModel.Script`; anything else gets a 404. `FakeModel.steps(n)` is an n-step task that picks up
  from the tool results already in the chat; a `Gate` holds a reply until the test opens it, which is
  how tests act "mid-task" without timing. Settings (`LocusTest.seed`) turn off titles, suggestions
  and reflection, so nothing else calls the model.
- **WorkManager** gets `WorkManagerTestInitHelper` with Hilt's worker factory; `getTestDriver` runs work. A
  test with `realScheduler = true` gets the real WorkManager instead, whose jobs Android starts.
- **UI**: Compose's `v2` test rules; `testing/ChatUi.kt` types into the composer (tagged
  `COMPOSER_TAG`) and taps buttons by their labels. UiAutomator presses Home, rotates and drives the
  shade. `HiltTestActivity` (debug builds only) hosts single screens.

### Adding a test

1. A class in `app/src/androidTest/kotlin/dev/locus`, `@HiltAndroidTest`, extending `LocusTest`;
   add `@get:Rule(order = 3) val compose = createEmptyComposeRule()` (from `...junit4.v2`) if it
   uses the UI.
2. Script the model with `FakeModel.script { request -> ... }` (or `FakeModel.steps`), create a chat
   with `newChat()`, open it with `launchChat(id)`, then `compose.send(...)`, `compose.awaitText(...)`,
   `awaitRunEnd(id)`.
3. Assert on what's stored too (`conversations.history`, `workspace`, the audit), not only the screen.
4. Never sleep for a fixed time: wait for a condition (`waitUntil`, `compose.waitUntil`) or a `Gate`.
5. A new route goes in `OpenedRoutes.kt`, with its title and any data it needs; a new `SettingsDestination` is opened by itself.
6. Override `toolPolicies` for tools that should ask; `seedProvider = false` to start unconfigured.

### CI

`.github/workflows/instrumentation.yml` runs the suite on an API 35 `google_apis` x86_64 emulator
with [reactivecircus/android-emulator-runner](https://github.com/ReactiveCircus/android-emulator-runner)
(v2.38.0), with KVM enabled on the Linux runner and a cached AVD snapshot. It runs **nightly and on
demand** (Actions → Instrumentation tests → Run workflow), not on PRs: booting an emulator and a
process per test takes far longer than the JVM suite, and emulators on shared runners are slower and
less predictable. It doesn't block PRs until it has been reliably green. Gradle Managed Devices was
the alternative; it needs the same KVM setup on GitHub's runners and adds AVD management to the build.

The job runs `tools/device_tests.sh`: the suite, with logcat kept beside it, then
`tools/check_tests_ran.py device`. That fails the job when any test in the source didn't run or was
skipped, except `StoreScreenshotsTest`. Android's test orchestrator reports "OK (0 tests)" when the app
crashes while it lists the tests ([android-test #1834](https://github.com/android/android-test/issues/1834)),
and Gradle passes; so check the count, not just the tick. The `instrumentation-reports` artifact holds the
reports, `logcat.txt` and `crashes.txt` (the crash lines from it) for 14 days, whether or not the run passed.

`.github/workflows/instrumentation-weekly.yml` runs the same job on API 34 and API 36 every Sunday and on
demand, when main moved since the last weekly run. It keeps no caches. In both workflows `device_tests.sh`
first checks that the emulator really runs the API level asked for.

API 37 isn't in it. Its image exists (`system-images;android-37.0;google_apis;x86_64`), but GitHub's Ubuntu
image has [command-line tools 12.0](https://github.com/actions/runner-images/blob/main/images/ubuntu/Ubuntu2404-Readme.md),
which create it as `android-0`, and its screen process then keeps crashing
([emulator action #482](https://github.com/ReactiveCircus/android-emulator-runner/issues/482)). A newer
pin of the action isn't enough: it installs its own command-line tools only when the runner has none
([`sdk-installer.ts`](https://github.com/ReactiveCircus/android-emulator-runner/blob/v2.38.0/src/sdk-installer.ts)).
It needs version 22.0 or newer installed first. Sources read 2026-12-25.

### Sources

- Hilt testing: https://developer.android.com/training/dependency-injection/hilt-testing, https://dagger.dev/hilt/testing
- Compose testing: https://developer.android.com/develop/ui/compose/testing (v2 rules: .../testing/migrate-v2)
- Orchestrator: https://developer.android.com/training/testing/instrumented-tests/androidx-test-libraries/runner
- WorkManager: https://developer.android.com/develop/background-work/background-tasks/testing/persistent/integration-testing
- UiAutomator: https://developer.android.com/training/testing/other-components/ui-automator
- Versions in `gradle/libs.versions.toml`, checked against Google Maven on 2026-11-01.

## Update test

Checks that updating Locus keeps people's data. On an API 35 x86_64 emulator it installs the last published
release, sets it up through its own screens, installs this tree's release build (with R8) over it, and looks
again:

- the chat and its reply are there, and a new message carries the earlier ones;
- the model still works, with the saved key (the script's own model server sees the same one);
- the memory note is in Library and the file in Workspace, each with its text (the agent made both in the old
  version, through tool calls from the script's model);
- the scheduled task is there and on, and the theme is the one picked;
- the backup made by hand in the old version, with workspace files, opens in the new one with its password: every
  part is decrypted and checked, and Locus names the version that made it. It isn't restored;
- Locus didn't crash or freeze (Android's crash and ANR logs).

It's the pre-release check `update-lane` ([design/prerelease.md](design/prerelease.md)).
`.github/workflows/update-test.yml` runs the same command weekly, on demand (Actions → Update test → Run workflow),
and on PRs that change `core/database/schemas` or the test itself. After a release, move `FROM_TAG` in
`tools/release_apks.sh` on; the pre-release checks take the release from `--previous`.

`tools/update_test.py` drives the app from outside with `uiautomator dump` and `input` (`tools/app_driver.py`),
because a release build can't be instrumented by the debug test APK. It finds things by their English labels, in
the old version and the new one, so a renamed label on a screen it uses needs a change there. It accepts only an
`emulator-NNNN` serial, and asks the device itself too: it removes Locus first. To see both tests of this workflow
fail, tick `must_fail`: this one then clears the app's data after the update (`--lose-data` does the same), and the
other looks for a label no screen has.

`tools/release_apks.sh` signs both APKs with a key made for the run, since Android only updates an app when the
signatures match. So the real release signature isn't tested, nor the in-app updater, arm64, or what the script
doesn't create: connectors, SSH machines, projects, an installed Linux (a large download).

## The release build's screens

`tools/release_screens_test.py` opens the main screens of this tree's release build, for what R8 breaks only there:
setup, a chat with a reply, home's doors and what they link to, the browser, and the pages inside Settings. Each must
show a text of its own, and back must return to where it was opened. A crash, a freeze or a missing label is noted with
the screen's name, the tour goes on, and the run fails at the end. It's the pre-release check
`release-opens-every-screen`, and runs in the same workflow as the update test, on the same emulator, with the same
rules: English labels, `emulator-NNNN` only, a key made for the run.

Both save `logcat.txt`, `crashes.txt` (Android's crash log, with the stack traces) and the screens as text; the
workflow keeps them for 14 days.

It only opens screens, in the light theme and English: it changes nothing on them and opens no web page. These it
doesn't open; `ScreensOpenTest` opens them in the debug build:

| Not opened | Why |
|---|---|
| `ExternalChatRoute`, `TerminalCommandRoute` | need a coding agent, which runs in Linux or on another computer |
| `TerminalRoute`, `LinuxHealthRoute`, `LinuxPackagesRoute` | need Linux installed (a large download); the page to install it is opened |
| `OnDeviceModelRoute` | its page asks Hugging Face, so the network would decide the result |
| `ProjectsRoute`, `ProjectRoute`, `ProjectRulesRoute` | need a project; the editor for a new one is opened |
| `ImportChats` in Settings | home and setup link to it; Backup and restore, which has the same import, is opened |

`tools/test_app_driver.py`, on every PR, fails when a route in `Routes.kt` or a page in `SettingsPage` is neither
opened nor in this list, so a new screen can't be forgotten.

Both checks start on Home. `HomeFromOutsideTest` (feature/chat) finds the labels they tap there on the real Home, at the
emulator's size and in their order, so moving or renaming a door fails on the PR and not first on the emulator;
`tools/test_app_driver.py` fails when its lists and the scripts differ.

## Ended mid-task, and a backup restored

`tools/stops_test.py` does to this tree's release build what the device suite can't: that one's process ends only
with the test, and it restores a backup without the buttons.

- The agent has done one step, Locus is in the background and its service keeps the task going. The process is ended
  with SIGKILL, from root. Opened again, the chat offers Continue, and the next request carries the step once, with
  its result.
- The same while an approval waits: nothing it asked for was done, before or after Continue.
- A backup is saved with Android's own file picker, Locus is used further, and the backup is restored. A wrong
  password changes nothing. With the right one Locus restarts itself; the chat from before is there, the later one is
  gone.

It's the pre-release check `stops`, and runs in the same workflow as the update test, with the same rules and the same
`must_fail`. **It hasn't run yet** (written 2027-01-01): only its parts that need no emulator are tested, in
`tools/test_app_driver.py`.

## A very long chat on a small heap

`LongChatHeapTest` (`:feature:chat`) opens a long chat in the real chat view model and has its last reply read aloud by
a voice of the user's own (#984). On a pull request the chat has 40 messages. The pre-release check `small-heap` sets
`LOCUS_SMALL_HEAP=256`: then the test starts a Java process of its own with 256 MB, where the chat has 6,000 messages of
3,000 characters, and fails if that one ends with an error, OutOfMemoryError above all (as it does with 96 MB). The stored chat and Robolectric
are in those 256 MB too, so it is stricter than a phone in that, but it isn't a phone: pictures, the drawn screen, the
microphone and an on-device model aren't in it.

## Known gaps

- **UI on the JVM**: Compose screens have no JVM tests; the instrumentation suite opens every
  screen and drives the chat, but most feature-module UI lines still aren't counted by Kover.
- **Android glue** not covered yet, on the JVM or a device: `WorkspaceRepository` import/export
  (ContentResolver), `DeviceTools` (intents), `AgentBrowser`'s WebView, `LinuxEnvironment` (proot),
  SSH (`SshService` against a server), the JavaScript sandbox and the on-device engine.
  `AgentService`, WorkManager scheduling, restore at startup and process death are covered by the
  instrumentation tests.
- **Not yet tested** though testable with TestGraph: `ActivityRepository`, `AnalyticsRepository`'s
  flows, `ModelDirectory`, `McpClients`, `SubagentRunner` end to end, the Library, Tasks, Activity,
  Workspace and Analytics ViewModels.
- **Trash ids** in `Workspace.restore`/`purgeTrash` aren't validated; they only ever come from the
  trash listing (the UI), never from the agent.
- The coverage bounds (59% of lines merged, plus floors for core/agent, core/data and core/linux)
  only stop coverage falling; they say nothing about which code is covered.

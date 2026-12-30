# Task receipt

A task is one message from you and everything it sets off: the agent's steps, its helpers, its requests to the safety reviewer and its summaries. Before this, how a task went was spread over several places: the changes card (#68), verification cards (#74), Activity's approvals, Insights' tokens, the fallback note under a reply (#67) and the taint state (#72). A failure or a Stop was only a banner, gone after a restart. The task receipt puts all of that in one place under the task.

## What it shows

**A run that changed files or ran checks has a result** (chosen by the owner from pictures, 2026-12-30; it replaces the "Changed 3 files" header, the status line and the coding agents' own line). It's one part, `RunResult`, in Locus's chats and the coding agents': a title with the state, one line with the rest, then the files and **Undo all** and **Review changes** ([change tracking](change-tracking.md#the-changes-card)).

| How it ended | Title | Line under it | Colour |
|---|---|---|---|
| Tests passed | 44 tests passed (or "Tests passed" when the runner gave no count) | Done in 5m 12s · 3 files changed | green |
| A check failed | 2 tests failed · Build failed | the same | red, as in the steps above it |
| A check timed out, is unclear, or files changed after it | Tests timed out · Tests finished · Tests passed, then files changed | the same | amber |
| Tests passed, but a later command may have changed files where Locus doesn't see it | 44 tests passed | the same; the details say why | none |
| Changed code, nothing tested | 3 files changed | Done in 5m 12s · no tests run | none |
| Something ran that may have tested it, and Locus can't tell how that went | 3 files changed | Done in 5m 12s | none |
| Changed only notes or pictures | 3 files changed | Done in 5m 12s | green |
| Only checks | Tests passed | Done in 5m 12s | as above, with no files under it |
| Stopped, paused, interrupted | Stopped by you | 5m 12s · 3 files changed · tests passed | none |
| Failed | Failed | 5m 12s · 3 files changed | none, its icon red: the error itself is above the composer |
| Undone, all or some | Undid the changes to 3 files · 1 of 3 files undone | Done in 5m 12s · tests passed before the undo | none |

- **Colour is state, as in the whole app.** Red has failed, amber needs a look, green is done. Green only where all of it is true: `RunResultTableTest` holds every combination of files, tests, place and end.
- **Each kind of check counts by its last run** (`checkEnds`, core/model): a failure fixed and run again is a pass, but only if the later run is in the same place (the machine, and the folder with every `cd` before the check: `CheckFolder`) and checks at least the same (`Verification.covers`); after a narrower one it is "finished", in amber. The worst kind is the title, the others are in the line. It says "passed", never "verified". The result, the details' first line, Home, notifications and the export all read this one source; the details' Checks field also counts every run.
- **Checks count wherever a command ran** (`TaskChecks`, core/agent): here, over SSH (`ssh_exec`), by a helper or a project rule (from Activity, which keeps the start of the output, so they have no number), and in a coding agent's steps (`agentChecks`: its exit code, or the runner's own count). A call the agent marks as failed without either was perhaps refused or stopped: it isn't a failed test, but after a pass it leaves the tests unclear. When an earlier run of the turn ran checks, the last one doesn't say "no tests run".
- **Locus says only what it knows.** "No tests run" needs every command to be one Locus knows: reads, git, installs, file work. A project's own script, a job started on a machine, a run that never answered or a connector that runs things leaves the claim out, and the colour (`TaskReceipt.checksUnknown`). A coding agent may do things it doesn't show, so without a test in its steps nothing is claimed there either.
- **The number is the sum of the runner's tallies** (`TestTallies`): cargo's unit and doc tests, npm's workspaces. A failure in any of them counts. When they may count the same tests twice, or the output was cut, there's no number.
- **A run's checks and files belong together, whatever parts it has.** A message sent while it runs splits the chat, not the run: the files under the first part and the tests in the second give one result, and undoing the files changes it.
- **Colour is for now.** Only the chat's latest result is filled, and only while nothing runs, failed above the composer or asks for the user. An earlier one is a plain card with its icon in the state's colour.
- **Nothing jumps when a run ends.** While it runs the same part stands there as "Changed 3 files" with their line counts; the end changes its words and its colour comes in. An open diff, "Show all" and a question about undoing stay as they are, and the buttons keep their height at every font size.
- A run that paused and went on has a quiet line for each pause, above the result.
- A tap opens the details. The reply's own fact (below) isn't said again. A coding agent's result has no details to open.

A card after every message would be clutter, so any other run is quieter:

- **A task that finished with a plain reply** puts one fact under the reply, beside its actions: the task's cost when its price is known ("≈$0.04"), otherwise how long it took ("4m 12s"). "Cost unknown" is never that fact; the details say it. Tap the fact, or Run details in the reply's ⋯ menu, for the details, which hold the time, tokens and cost (and an on-device reply's speed). A reply that finished no task shows what its turn used ("8.7k tokens", or an on-device reply's speed), and the tap opens that reply's own figures: tokens in with the share from cache, tokens out, speed (`replyFact`, `replyDetails` in feature/chat). The line used to be "5m 12s · cost unknown · 52.3k in · 640 out · 84% cached", three mono lines on a phone.
- **Anything else that changed and checked nothing** (failed, stopped, paused at the budget, cut short, or no reply) keeps a one-line status under the task's last turn, without a card, and a tap opens the details:

> Failed · 12s · ≈$0.03

The details sheet:

| Field | From |
| --- | --- |
| Outcome: done, stopped by you, paused at budget, failed (and why), model declined, step limit, interrupted, waiting for your approval (the run [parked](approvals-waiting.md#parked-approvals); answering starts a new receipt) while that approval can still be answered, in caution, and "Paused for your approval", neutral, ever after | The task record (below); whether it still waits, the chat's parked call now (`RunState.waitingCall`, `TaskReceipts.markWaiting`), never stored |
| Time and steps | The record's start and end; the chat's assistant turns in that time |
| Models, backups marked with the model they stood in for, helpers', the reviewer's and the summariser's | `ReplyInfo` on messages (#67), helper chats' messages, usage events |
| Tokens in and out, and the share read from cache | `usage` on the same messages and events |
| Estimated cost | models.dev prices, as the task budget uses them (#37). "Cost unknown" when no price is known; "≈$0.04+" when some requests went to a model without one |
| Files changed, linking to the changes card | Tracked changes (#68) of the task's turns, undone ones left out |
| Checks passed and failed, and passed then out of date (below), linking to the first card that isn't a clean pass | Commands recognised as builds and tests (#74), here, over SSH, by helpers and project rules, and tracked changes after them |
| Approvals: asked, you approved, you declined, blocked by a policy or the reviewer; each opens those Activity entries | The audit log of the chat and its helpers in the task's time. A budget pause's Continue isn't an approval |
| Outside content read, when the run was tainted, and whether earlier messages had already tainted it | `Taint.sourcesIn` over the task's messages and the context it started with (#72) |
| Helpers it started | Helper chats whose parent call is in the task |
| "Locus asked it to finish N open items", when the completion check fired | The check's hidden note in the task's messages (`CompletionCheck`, core/agent) |

Under the fields, **Usage & limits** opens that page at the chat's provider ([ways in](usage-limits.md#ways-in)).

"Share chat" adds a short block after each task, and a scheduled run's notification gets the line under its answer.

## When a result is out of date

A test, build or lint run that passed vouches for the code it ran on. Once the code changes again, it no longer does, and the receipt says so instead of "tests passed" (#849). One rule decides which changes count, `StaleChecks` (core/agent), for the receipt, the workflow checks and the agent's completion check. The workflow checks read the receipt's own runs. The completion check picks its runs differently (see **The agent** below), so it can ask about a run the receipt doesn't judge.

**Which run.** For each kind (tests, build, check) the task's last run of that kind. If it passed and a change that matters came after it, it's out of date. A run that failed, timed out or was unclear keeps that status; earlier runs of the kind are superseded, as before.

**After.** A change one of the chat's own calls made is after the run when its call comes later in the transcript (a test and an edit can share a reply and a millisecond, so never by the clock). Anyone else's change (a helper's, a background helper's, one found between two edits, the user's undo) is after when it's later than the run's start: its Activity entry's start, else its result's time less the duration on its status line, else when the reply that asked for it was stored. A helper's edit while the tests ran counts.

| Change | Counts? |
| --- | --- |
| The run's own command's changes | No, unless the command does something after its check that isn't a check or harmless (`npm test && sed -i …`) |
| A file put back as the last edit before the run left it (same SHA-256), or created after it and deleted again | No |
| Undone after the run and before the task ended, when the file had changed before the run too | Yes: the tested code is gone |
| Made only after the run, then undone | No |
| Undone after the task ended | As if it weren't undone: the receipt is about the task |
| Outside the project's folder, in a project chat | No |
| Outside the top-level folder the run ran in (`cwd`, or a leading `cd X &&`), in a chat with no project; a run at the workspace root covers every folder | No |
| In a connected folder, unless the run ran there (a run in `folders/<name>` covers that folder only, in a project chat too) | No |
| By a command whose steps are all builds, tests and checks (plus `cd`, `echo`, `export`, `set`, `true`, reads), with no `--fix`, `--write` or `--fix-*`, and no task, goal, target or script that formats: a word that is or ends with `Apply`, `Format` or `Fix` (`spotlessApply`, `ktlintFormat`), or `apply`, `format`, `fmt`, `fix` alone or after `:` or `-` (`spotless:apply`, `make fmt`, `lint:fix`); `fmt` and `format` with `--check` still only look | No: it's build output |
| By any command under `build`, `dist`, `out`, `target`, `coverage`, `htmlcov`, `.nyc_output`, `test-results`, `surefire-reports`, `.next`, `.nuxt`, `.svelte-kit`, `.turbo`, `.parcel-cache`, `.cache`, `__pycache__`, `.pytest_cache`, `.mypy_cache`, `.ruff_cache`, `.tox`, `node_modules`, `.venv`, `venv`, `.gradle`; or to `*.log`, `*.pyc`, `*.pyo`, `.coverage*`, `coverage.xml`, `lcov.info`, `.eslintcache`, `*.tsbuildinfo`, `junit*.xml`, `TEST-*.xml`, `test-results*.xml`, `test-report*.xml` | No. A file tool's write there counts: the agent meant it |
| A document: `md`, `markdown`, `rst`, `adoc`, `txt`, `pdf`, `docx`, `log` | No, except `requirements*.txt`, `constraints*.txt`, `CMakeLists.txt` |
| `html`, `csv`, `json`, `xml`, `svg`, `png` under a `report/` or `reports/` folder | No |
| Either of the two above under a folder named `src`, `app`, `lib`, `test`, `tests`, `spec`, `__tests__`, `testdata`, `fixtures`, `__fixtures__`, `resources`, `res`, `assets`, `content`, `posts`, `pages`, `templates` or `prompts` (inside the project or run folder) | Yes: it's program input |
| The path a workflow's `research_report` check names | No |
| A folder with no file change | No |
| Anything else: code, config, lockfiles, `.mdx` | Yes |

Folder names are read inside the project's (or the run's) folder, so a project at `projects/app` doesn't make its notes program input.

**What it reads.** The tracked changes of the turns the task's messages belong to, up to the task's end (a task that goes on after a parked approval or Continue starts in the middle of a turn, so turns are read from the whole chat), one per edit in their history (`CodeChanges`, core/data), or the row itself (its last time, call and tool) after a restored backup, which keeps no history. A turn of the task with no tracked row at all (its rows were pruned with the chat's oldest turns) counts its successful file tool calls from the transcript instead (`TranscriptEdits`), so an old receipt doesn't turn back into "passed"; a path the turn first made (`copy_path`, or a `write_file` that didn't replace a file) and last deleted was made and removed within it and isn't a change. Calls are named by their reply and their id, since ids repeat in chats saved before they were unique; a tracked change knows only its call id, so when that id repeats it's ordered by time. A run's start comes from this chat's Activity entry within the task's time, else from the result that follows its reply. When a project chat's project can't be read, nothing is judged out of date rather than the whole workspace. Commands' changes are only there in projects with "Snapshot before shell commands" ([shell snapshots](shell-snapshots.md)) or a linked machine's sync ([remote execution](remote-execution.md)); `ssh_exec` and connectors' are never tracked.

**What Locus can't see.** When a kind's last run passed and isn't known to be out of date, but a later `run_command`, `ssh_exec`, `ssh_job_start`, `linux_service_start` or `sftp_download` ran that does more than read, check or commit (`git add`, `commit`, `push`, `status` and reads are fine) and whose changes aren't tracked in this chat, the result stays "passed", without the green, and the details and export add one quiet line: "A later command may have changed files. Locus doesn't track that in this chat." In a project that tracks commands it's left out, unless that command's snapshot was skipped (its `ShellNote`). "Tracked" follows the project's setting as it is now, not as it was when the command ran.

**What it says.** `ReceiptCheck.outdatedBy` holds the first five paths (as the chat names them) and `outdatedCount` all of them; such a run isn't `confirmed`.

- The line: "tests passed, then files changed" (the build's and checks' alike). How each kind ended (above), the worst first: failed, timed out, unclear, out of date, passed.
- The Checks field: "1 passed · 1 out of date", then "Changed after the tests: src/a.kt, src/b.kt, src/c.kt and 2 more", in caution, and it opens the first run that isn't a clean pass. The export and TalkBack read the same lines. A finished task with an out-of-date run gets the caution tone on its result.
- A workflow's `tests_pass` (and `build_pass`, `check_pass`) is "not checked": "The last test run passed, but files changed after it: src/a.kt". With only the quiet line it stays passed, and its note says the same. A drafted workflow doesn't take an out-of-date pass as a success criterion.
- A scheduled run's notification line is the summary, so it says the same.
- Not changed: the build and test row in the turn's work section (`CheckGroupRow`) still shows each run's own result. It gets the turn's steps only, not the task's tracked changes or whether the task has finished, so it can't apply the rule without new inputs.

**The agent.** The completion check ([`CompletionCheck`](change-tracking.md#verification-cards)) uses the same rule, per kind: tests, an edit, then a passing build still asks for the tests ("Files changed after the last test run, not checked since: src/a.kt"), and a lint or type check that passed in this task counts too. Beside the transcript's own file tool calls it reads the task's tracked changes through `AgentConfig.trackedChanges` (the runner supplies them from `ChangeRepository`; a failure there is ignored), so a helper's edit or a snapshotted command's counts. Where it differs from the receipt: it also takes tests and builds from an earlier task (a test in an earlier task followed by this task's edits still counts, whatever it gave), and it reads a run's exit code alone, so a run whose status was piped or chained (unclear on the receipt) counts as passed for it. Because it reads tracked changes too, a tracked command's or a helper's changes after an earlier task's tests now also make Locus ask once for the tests. It shares the transcript fallback above: a turn with tracked rows goes by them, a turn without counts its file tool calls. The mechanism is unchanged: one hidden note appended at the end, at most once per task, off for helpers, read-only runs and plan mode; the system prompt and tools stay as they are.

## What's stored

Only what can't be worked out afterwards: when the task started, when it ended and how. That is a new table, `task_runs` (database v14, an automatic migration with `TaskRunsMigrationTest`): `id`, `conversationId`, `startedAt`, `endedAt`, `outcome`, `detail`. The runner opens a row when a task starts and closes it in the same `finally` that ends the task: the loop's own outcome, Stop (a cancelled job), the error that escaped, or for a scheduled run the time limit or Android. A row still open at startup was cut off with the app and is closed as interrupted. Rows go with their chat.

Everything else is computed by `TaskReceipts.build` (core/agent), a pure function over the chat's shown branch, the audit log, tracked changes, helpers' requests and usage events, so each field is tested from fixtures. A task's messages are those on the shown branch between its start and end; the receipt sits after the turn holding the last of them. A regenerated reply on another branch has its own task and its own receipt; tasks whose messages aren't on the shown branch have none. Replies written during a task on another branch count in its tokens, cost and models too (`otherBranches`, from `ReceiptDao.observeReplyUsage`): Compare models writes two answers in one task, and its receipt lists both ([compare models](compare-models.md)). A task that starts with the approval of a plan also carries the task before it, the one that proposed the plan, as `TaskReceipt.plan`: the sheet shows its models and cost as **Plan** and both together as **Plan and run** ([plan run](plan-run.md)).

## Never sent to a model

Receipts live outside the transcript: the table isn't read when a request is built, and the chat item is UI only. The system prompt, tool list and history don't change, so the prompt cache isn't affected. `TaskRecordTest` checks that a later request carries none of it.

## Limits

- Chats from before this change have no receipts: their outcomes weren't kept.
- A background helper that keeps working after its task ended counts toward that task only up to the end.
- Prices are estimates from models.dev, like the budget's; providers' bills can differ (batch, regional or negotiated prices). OpenRouter says what it charged, and then that amount counts ([cost.md](cost.md#what-openrouter-charged)).
- A summary you ask for from the token sheet isn't a task and has no receipt.

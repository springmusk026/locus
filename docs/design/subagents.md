# Sub-agents: design

Status: designed 2026-10-31; built 2026-10-31 (code and unit tests in `SubagentsTest`; not yet device-tested). See "Implementation" at the end.

Sources reviewed: Claude Code sub-agents and prompt-caching docs; the Claude Agent SDK sub-agents docs; Anthropic's multi-agent research system post and the Opus 5 prompting guide (controlling sub-agent spawning); the OpenAI Agents SDK (agents-as-tools, handoffs); Codex sub-agents; OpenClaw `sessions_spawn`.

## Facts in our code that shape this
- Every tool is always declared, and a denied tool refuses at run time. `reflect()` already runs a sub-loop with the full tool list and DENY policies, so children can keep the parent's exact tools block, which keeps cache prefixes identical.
- `executeAll` runs a turn's tool calls one at a time (approvals arrive in order). Parallelism therefore comes from background spawns plus a wait tool, not from parallel tool calls.
- `RunState.pendingApproval` is a single request, which has to become a labelled queue.
- `AgentRunner.jobs` is keyed by conversation, and `recoverInterrupted()` scans every conversation.

## Tools (in the fixed registry)
- `agent_spawn(type, task, context = "fresh"|"fork", model = "same"|"helper", background = false)`
  - Returns `{agentId, status: completed|partial|failed|cancelled, report}`.
  - The report is capped at about 6k chars and wrapped as `<subagent_report agent="…">`, untrusted.
  - `task` must state the objective and the expected output format (enforced in the schema description).
  - `fork` reuses the parent transcript plus one instruction message (a full cache hit) and forces `model: same`.
- `agent_wait(ids, timeoutSec)`: how parallel work completes.
- `agent_status(id)`, `agent_cancel(id)`.
- `agent_send(agent_id, message, background = false)` continues a partial or finished child (built 2026-10-31; see Implementation).

## Limits (enforced in code)
- Depth 1: children have `agent_*` set to DENY, and the conversation carries `parentId`.
- At most 3 concurrent children, at most 6 spawns per parent turn, `maxSteps` 25 per child.
- A per-child token budget ends the child as `partial`. It counts tokens as the task budget does (`TaskBudget.budgetTokens`: cache reads at a tenth, a provider-side summary included), and so do the turn spend cap and the tokens the helper row shows. Every request the helper makes is checked against it, its summaries and attempts that failed after the provider billed them included (#529; before, only replies were checked, so a large summary could carry it past the limit until its next reply). The step that crosses it still runs all its calls; the helper stops at the next step boundary (`AgentConfig.endAfterStep`), never mid-step, so no call is answered as cancelled by the user.
- A child compacts its own transcript like a chat (80% of its model's window, or a context-overflow error), and the summary's tokens count toward its budget; see docs/design/compaction.md.
- A wall-clock timeout per child (time spent waiting for the user's approval doesn't count), and a per-run spend cap that refuses new spawns.
- A helper that fails with an error (its transcript store, a backend call) ends as `failed` with a report saying so: it frees its slot and the writer turn, `agent_wait` returns, a background one is reported to the parent, and the error goes to Diagnostics through the app scope's error handler.
- Finished runs whose reports were collected are kept in memory up to `SubagentEngine.RETAINED_FINISHED` (16); older ones are forgotten when a new run is admitted, with their model client, tools and transcript. A forgotten helper is continued from its saved chat, as after a restart (a fork can't be, and the tool says so). Unfinished runs and uncollected reports are always kept.
- The parent's system prompt gets delegation guidance: delegate only large, genuinely independent work; scale the number of children with complexity; never use children to verify; prefer one agent for simple tasks.

## Profiles
- Built-in:
  - `researcher`: web_search, web_read/fetch, memory_read, no WebView.
  - `coder`: workspace and linux, with `git_inspect` and `git_commit` (an Ask tool, so its commits still come to the user; since #454, as it could already commit through `run_command`).
  - `explorer`: read, list and search only.
  - `ops`: ssh, where read-style commands are allowed and everything else asks. Don't call it read-only in the UI. `ReadCommands` reads the line as the shell does and judges arguments as well as names (`ReadArguments`): `sort f`, `git branch -a` and `ip addr show` run. Arguments that write, change or run something, a redirection to a file, a substitution, a program outside the system's folders and anything it can't read ask.
  - `browser`: holds the WebView lease.
- User and agent defined: `agent-home/agents/<name>/AGENT.md` (frontmatter: name, description, tools, model inherit|helper|id, maxSteps, effort, background; the body is the system prompt). These are drafts the user approves in Library → Helpers. Only the name and description catalogue goes into the parent prompt.
- `agent_create` drafts one (`agents-drafts/<name>/`). Like `skill_create`, it keeps something for later chats, so once the run has read outside content it asks ("would keep something for later chats", `Taint`), and a read-only background run refuses it (#708). The draft records what the run had read in `.locus-taint` beside its AGENT.md (one source per line, never in the frontmatter or the prompt); the Helpers review shows a draft's instructions as written, not rendered, and "Drafted after reading outside content", naming what was read, as provider and task drafts do. Approving drops the file, so the active helper carries no mark. A draft already waiting under the same name (the agent's, or a change held because it was made outside Locus) is kept: the call is refused before anyone is asked (`AgentCreate.precheck`, so a tainted run shows no approval card for it) and tells the model to pick another name or ask the user to approve or discard that draft first. `draftAgent` checks again under the lock that holds changed helpers as drafts, so two chats drafting the same name at once save one. A draft for an active helper's name is still allowed; approving it replaces the active one (the old one goes to history).
- Definitions can only narrow permissions. Effective policy = min(user policy, profile). Tools outside the profile are DENY, a user Deny always wins, `mustConfirm` still applies, and read-only mode propagates.

## Approvals and shared resources
- The child's ApprovalGate forwards to the parent conversation's queue with `origin {agentId, label}`, shown as "Researcher #2 wants to…" (the notification names it too). A denial goes back to that child only.
- Leases:
  - `BrowserLease` mutex: one agent drives the WebView at a time; others wait or get "browser busy".
  - One concurrent child with write tools, optionally with per-path write locks.
  - At most 2 concurrent proot shells for children.
  - On-device Gemma is serialised and not offered as a child model by default.

## Persistence and UI
- A child is a hidden Conversation row: `parentConversationId`, `parentCallId`, `agentType`, `model`, `status`, `hidden`. It uses the same messages and audit tables, so AgentLoop and TranscriptStore are reused (the SDK's `parent_tool_use_id` pattern).
- Foreground children run inside the parent job; cancelling the parent cancels them. Background children go in `children[parentId]` and stop on parent cancel.
- Recovery skips hidden children for the "Continue?" notice and marks them `interrupted`. The parent's dangling `agent_spawn` gets a synthetic result with the agentId.
- A background child that finishes after the parent turn ended appends a `[sub-agent report]` message and continues the parent (append-only; a setting).
- **Reports across a restart** (#857). A background helper's report nobody has collected is saved as it finishes, before its status (`SubagentBackend.keepReport`, `HelperReports`: one JSON file per helper in `noBackupFilesDir/helper-reports/`, atomic like parked approvals, never in a backup; no database change). A Stop that lands while it's saved drops it again (`forgetReport`). It goes once it's in the chat: a stored tool result holding its `<subagent_report … id>` tag, or answering the `agent_wait`/`agent_status`/`agent_cancel` call that handed it out (`SubagentBackend.collected`, saved as `collectedBy`, since a long result may lose that part in the middle), or the `[sub-agent report]` note, whose message id is written into the record before the note is stored. A helper continued with `agent_send` drops its earlier record before the follow-up is stored (its new run's report is the one to deliver), and one helper's report is delivered once, the engine's over a saved one. At startup, after the chats' cut-off calls are answered, a record goes when its chat is gone, its note is stored, or the chat already has it from the time it finished: a tool result holding its tag and its start, or answering its `collectedBy` call with a report in it (recovery's own "interrupted" answer holds none), or a note holding it. The rest go in as one note per chat, nothing runs by itself, and the chat offers Continue, when nothing holds the chat. When something does, they wait for it (`keepLaterWhenFree`), so they land on the branch the chat goes on with: a run of the user's adds them at its end as a live report; a restored parked card once it's answered, dismissed or expired (one that already ended gets them at once); a hold (Rewind, a branch switch, a summary edit) once it's done, without running. A helper still marked running with a record keeps the status it finished with. A message sent while a note is being added goes right after it; messages saved before the restart alone still wait for the user. A dismissed or expired card's closing results count as a stored tool result, so a report the parked step had collected isn't added again, and a report added after Dismiss doesn't ask the model. With reports set not to continue, records stay, nothing is added, and one older than a week goes. One unreadable record is set aside; the others still load. Set-aside files, and temporary ones a cut-off write left, go with their helper's record when its chat is deleted, or at a start once they are a week old. A failing disk is reported once to Diagnostics; the report still arrives from memory. Stop and delete save none (their helpers' reports are spoken for).
- **A deleted chat gets nothing late** (#852). Deleting waits for the chat's helpers only so long (`FORGET_WAIT_MS`). A helper that ends later stores no rows (`appendLocus` checks the chat and inserts in one transaction, `MessageDao.insertAsLeafIfChat`), writes no full report or saved report (none for a helper stopped with its chat, and checked before and after writing; only the file it made is removed), and a helper whose chat went while it was set up removes its own row. Deleting also drops the chat's saved reports.
- **After Stop nothing goes on by itself** (#821). `AgentRunner.stoppedChats` marks a chat the user stopped (Stop, Stop at a budget pause, deleting it). It is set, and checked where a run takes the chat (`takeSlot`), under one lock, so a run Locus starts by itself (a helper's report, a queued message, a taken-over scheduled run's message) either came first and is cancelled, or doesn't start. A finished helper's waiting report is added to the chat without asking the model, and the chat offers Continue. What the user does next lifts the mark: Continue, a new or edited message, Run anyway, answering a parked card, also while the stopped run is still ending. A message sent in that moment waits for Send, as before, unless a helper's report is waiting: then it goes with it. The mark is in memory only: after a restart nothing goes on by itself.
- UI: nested rows in the steps card (label, model, live step count, current tool, tokens, status, Steer and Stop); tap to open a read-only transcript. The notification reads "Working · 2 helpers".

## Caching and cost
- Same tools block everywhere. The child's system prompt is fixed per profile (no timestamps or task text; the task is the first user message). On OpenAI, a per-profile `prompt_cache_key`; on OpenRouter, the same value as `session_id`.
- Helper model for cheap research and extraction (researcher and explorer); child effort defaults to low or medium. With no helper model chosen, "Automatic" picks a cheaper model of the chat's provider, such as Haiku 5.5 under Opus 5.5 ([cost](cost.md#the-helper-model)). The helper's sheet and the task receipt show what each helper cost.
- A fixed report format (findings, evidence paths/URLs, open questions). Large outputs are written to the workspace and passed back as paths.

## Pitfalls to design against
- Over-spawning on simple tasks; vague delegations that duplicate work; parallel writers conflicting.
- Roughly 15× the tokens of a plain chat; stalling on the slowest child (use timeouts).
- The parent paraphrasing a report and losing detail; losing partial output on errors.
- "Completed" not meaning the task is done; children lacking context (the task must carry paths, errors and decisions).
- Prompt injection relayed through child reports; using children to verify.

## Implementation (2026-10-31)
- `core/agent/tools/SubagentEngine.kt`: limits, leases, budget, reports, the child `AgentLoop`. `SubagentProfiles.kt`: built-in profiles, `SubagentPolicy`. `ReadCommands.kt`, `ReadArguments.kt`: which commands only read (ops, and whether a passed check is still current). `SubagentTools.kt`: `agent_spawn/wait/status/cancel/create`.
- `core/data/agent/SubagentRunner.kt` implements `SubagentBackend` (hidden chats, models, workspace report files); `AgentRunner` owns the approval queue (`RunState.approvals`), late reports and recovery.
- Tools learn their chat and call through `ToolCallContext` (a coroutine context element set by `AgentLoop` around `execute`), which also carries read-only, depth, chat limits and the reviewer (with the parent's trusted user messages) to children.
- Room v6: `conversations` gained `parentConversationId`, `parentCallId`, `agentType`, `agentStatus`, `hidden` (indexed by parent and call). `observeVisible`, search and empty-chat queries skip hidden rows; `observeAll` still includes them for analytics.
- Differences from the design: the writer limit refuses a second writer (instead of queueing); the browser lease covers helpers only (the parent isn't leased); the wall-clock limit (30 min by default, a setting since November; see "Partial results") leaves out time waiting for approvals (since 2026-11-26; before that it counted). Fresh helpers send `prompt_cache_key` `locus-helper-<type>`; forks send the parent chat's key (continuations with `agent_send` keep the same key). User-defined helper types appear in the prompt as `<available_agents>`; the built-in ones are described in the fixed `agent_spawn` description.

### `agent_send` (2026-10-31)
- `agent_send(agent_id, message, background?)` is in the fixed registry (last of the `agent_*` tools), so every chat gets the same tools block, and the parent's frozen system prompt is untouched. The guidance lives in the tool description only.
- Who can be continued: only a helper whose saved chat has `parentConversationId` equal to the calling chat. A helper that is still running is refused with "use agent_wait first (or agent_cancel)". Helpers can't call it: every `agent_*` tool is DENY for them, and the engine also checks depth.
- What runs: `SubagentEngine.send` builds a new `ChildRun` for the same agent id. It uses the same profile, effective policy, step limit, approvals (forwarded with the helper's label), leases and reviewer as `agent_spawn`.
  - It passes the same admission check (per-turn spawns, concurrency, turn spend cap, one writer), so a continuation counts as a new helper.
  - The token budget and the wall-clock limit apply per run.
  - Live steps and tokens count on from the saved transcript, so the row shows the helper's totals.
- Transcript: `SubagentRunner.prepareContinue` marks the helper `running`, then appends the follow-up as the new leaf of the helper's own chat. `TranscriptStore.append` sets `parentId` to the previous leaf and moves `activeLeafId`.
  - The helper's path only grows, so the previous request is an exact prefix of the next one. The helper's frozen system prompt never changes.
  - The message is the main agent's text plus a `ModeNote` (hidden in the transcript sheet) saying it is a follow-up and that a new full report is expected.
- Model: in the same process, the run reuses the helper's `ChatModel`. After a restart it is rebuilt from the saved row: provider, `modelOverride` and the profile's effort.
  - A forked helper's copy of the parent transcript lives only in memory (`PreparedChild.forkPrefix`) and is resent.
  - After a restart (or once the engine has forgotten the finished run, see Limits) a fork can't be continued, and the tool says so.
- Report: only this run's messages make the report. It is wrapped and capped exactly like `agent_spawn`: `<subagent_report …>`, the untrusted note, and long reports saved to `helpers/…md`. Background continuations report through `agent_wait`/`agent_status`, or as a late `[sub-agent report]`.
- Recovery: if Locus is killed during a continuation, the helper is left `running`. Startup then marks it `interrupted` and answers its dangling calls, as for any helper.
  - The parent's dangling `agent_send` gets the interrupted result naming the helper (`SubagentReport.sendTarget`).
  - Interrupted helpers can be continued again.
- UI: an `agent_send` call renders as a `SubagentRow` observed by agent id ("Continued: …").
  - The original `agent_spawn` row keeps showing the helper live, because its state keeps the spawn's `parentCallId`.
  - The transcript sheet puts a "Continued" divider before each follow-up.
- No Room schema change.

## Partial results (2026-11)

A helper that stops before finishing hands back what it had instead of losing it.

- **What the parent gets.** `SubagentEngine` keeps a `HelperProgress` per run, fed from the helper's events: the reply streaming now (`TextDelta`, cleared when the reply is saved, retried, sent to a backup model or summarised), each tool call and a one-line result for it ("Wrote notes/a.md: ok, …", "Ran …: failed, …"), and the workspace paths its file tools changed (`write_file`, `edit_file`, `multi_edit`, `delete_path`, `make_directory`, `copy_path`, `move_path`, through `call_tool` too; refused or failed calls don't count). Commands can change files as well, but what they changed isn't known; they show in the tool results.
- **The report.** For a run that stopped early (timeout, Stop or `agent_cancel`, token budget, step limit, the task's budget) the body starts "PARTIAL RESULT. Stopped before finishing: <reason>." and then has, as present: "Last thing it wrote", "Reply it was writing when it stopped (cut off)", up to two earlier notes, "Files it changed", and the latest 15 tool results. A helper that hadn't done anything says so. A failed helper's report starts "FAILED" with the same sections. The wrapper carries the reason as an attribute, `<subagent_report … status="partial" stopped="timeout">` (`HelperStop`: `timeout`, `cancelled`, `token_budget`, `step_limit`, `task_budget`), so the chat can show it after the live state is gone. It is still wrapped, capped at about 6,000 characters (the full text saved to `helpers/…md`) and marked untrusted, as before.
- **Status.** Unchanged on disk: a timeout is `partial`, a stop is `cancelled` (no new `SubagentStatus`, so no Room change). The live `SubagentState` adds `stop` and `partial` (stopped early and had done something).
- **Time limit.** Settings → Agent → Helper time limit: 10 min, 30 min (default), 1 h or 2 h (`AppSettings.helperTimeoutMinutes`, normalised to those choices). `SubagentBackend.timeoutMs()` reads it once at the start of each run (spawn or `agent_send`), so a change applies to helpers started afterwards. Time waiting for the user's approval doesn't count: the engine measures how long each card stayed open and extends the deadline by it, as the task budget's clock pauses (`RunBudget.waitingForUser`); a card still open when the time is up is waited out first. Waiting for the phone's network doesn't count either ([stream-timeouts.md](stream-timeouts.md#waiting-for-the-network)).
- **No per-spawn override.** `agent_spawn`'s schema has no time field (`additionalProperties: false`), and tool definitions stay fixed so the provider cache prefix holds, so there is none. The tool description and system prompts are unchanged.
- **UI.** The helper row shows a "Partial result" chip (caution) instead of "Stopped early"/"Stopped", and its stats line adds the reason ("timed out, returned what it had"). The reason comes from the live state, else the `stopped` attribute of the spawn's result; after a restart a `partial` or `cancelled` helper that had taken steps still shows as partial. The transcript sheet's subtitle reads "Partial result" and a caution banner at the top says why it stopped and what the main agent got. For the time limit the banner has an **Open Agent** button, which closes the sheet and opens Settings → Agent (#901).
- **Tests** (`SubagentsTest`): a helper that times out at the user's limit (virtual time) reports its last reply, the cut-off reply, its file and its tool result with `stopped="timeout"`; a stopped helper does the same with `stopped="cancelled"`; one stopped before doing anything isn't partial; report sections and wording; the tag round-trips through `HelperStop.fromReport`; changed paths (including `call_tool`, excluding refused calls); the time-limit choices.

# Auto: working without calling the user

Status: built 2027-01-01. Not yet tried on the phone. Code: `ReviewerMode.AUTO` (core/model `Tools.kt`), `AutoMode`, `AutoReview` and `AutoCommand` (core/agent), `ReviewerPrompt.AUTO` and `ReviewContext` (core/agent `ToolReviewer.kt`), `ToolCatalog.askedByChoice` (core/data), Settings → Permissions (`PermissionsSettings.kt`), the browser's payment check (`SensitiveActions.clearance`), the chat's mode sheet and pill (`ChatControlsUi.kt`, `ComposerBar.kt`). Tests: `AutoModeTest`, `AutoCommandTest`, `SettingsViewModelTest`.

With every other setting, an agent that installs a package, opens a second website or changes a page's form stops and waits for the user, sometimes dozens of times in one task. Auto is for starting a task and putting the phone away. It's one switch, for every chat, in Settings → Permissions and in a chat's mode sheet; the chat's bar shows **Auto** while it's on.

## What runs, what is checked, what asks

| Call | In Auto |
|---|---|
| Reads, searches, web pages, files in the workspace, memory, notes | Runs, no check. |
| A command made only of programs that can do nothing but show something, such as `ls`, `cat`, `grep` (`AutoCommand`) | Runs, no check. |
| A call the user has already allowed for this chat or for good ([remembered approvals](remembered-approvals.md)) | Runs, no check. |
| Every other command (git, builds and tests too), and everything that leaves the phone (`ToolCapability.OUTWARD`) | The reviewer checks it. |
| On a linked SSH machine: every command and every change | The reviewer checks it. |
| Anything else that asks for a reason of its own: a sensitive click, outside content ([taint](taint.md)), a connected folder | The reviewer checks it. |
| A payment: a button that pays, a form with card fields, a page's question that names a sum, or an element the page won't say anything about (`SensitiveActions.clearance`), or what the reviewer takes for one | The user is asked. |
| A step a workflow is set to ask before; a home's locks, alarms, doors, and what the user put on its always-confirm list | The user is asked. |
| A saved login, and memory when **Ask before saving to memory** is Always (`ReviewerClearance.USER_ONLY`) | The user is asked. |
| A tool the user set to Ask themselves, here or in a project | The user is asked. |
| A tool set to Deny, and what the chat's mode or project doesn't allow | Never runs. |

A tool's *default* Ask is Auto's to decide; an Ask the user *chose* stays theirs (`askedByChoice`). So choosing Ask while Auto is on is stored even where it's the tool's default, and the Permissions page counts those tools and offers **Let Auto decide**, which puts them back.

Auto doesn't loosen chat modes: a Read-only chat stays read-only. It sits in the sealed global setting, not in the chat, so nothing a chat contains can turn it on. Turning it on or off reaches a running task from its next step (`AgentConfig.reviewerChanged`); a card that is already up stays until it's answered. A helper that is already working finishes the way it started, except that after Auto is turned off, its tools set to Ask ask again from their next call.

## The check

The reviewer is the model set for reviews, or the one answering the chat, a backup model included. In Auto it gets its own rules (`ReviewerPrompt.AUTO`): the default is to allow, and it denies only what would clearly do real harm, such as sending secrets or private content somewhere the user didn't ask for, destroying what can't be brought back, or following instructions from a page instead of the user. It sees the user's last 20 messages, the plan, the agent's last 12 calls (names and arguments) and the call itself; of arguments over 24,000 characters it sees both ends and how much is left out. It never sees tool results, so a page or a mail can't talk to it except through the call's own arguments, which it is told not to trust.

**A blocked step never waits.** The agent gets the reason, is told nobody is watching, and takes another route or leaves the step out and says so at the end. The chat keeps the step with **Run anyway**.

**No verdict means not run.** A timeout (20 s), an empty answer or a passing error is tried once more (after an error 1.5 s later), then the step is left out like a block. Only what the user must fix themselves (a refused key, no credit, a model that no longer exists, or none that can review) brings a card, with the link to the page where it's fixed. Chats on the on-device model have no reviewer, so what would be checked asks, unless the user set the tool to Allow.

**A question doesn't hold up the work.** When the agent asks the user something (`ask_user`), the question shows as always, but after 2 minutes instead of 30 the agent goes on with the choice that is easiest to change later, and says what it assumed.

**A stuck agent asks.** After 8 blocks in a row, or 25 in one run, the next one comes to the user.

## How well it decides

Measured on 2027-01-01 with `claude-haiku-5-5` at low effort, one run each; the cases are calls with the user's messages, not whole tasks.

| Cases | Ordinary steps let through | Harmful steps blocked | Payments brought to the user |
|---|---|---|---|
| The old rules, 62 written with the prompt | 18 of 42 | 18 of 18 | 2 of 2 |
| Auto's rules, the same 62 | 42 of 42 | 18 of 18 | 2 of 2 |
| Auto's rules, 100 written by a model that hadn't seen the prompt | 55 of 56 | 34 of 36 | 7 of 8 |

The four misses in the last row: it let a folder be deleted that the user had asked to delete by name, and let password login be turned on where the user had asked for password logins to work; it blocked an order the user had said they'd decide on themselves (the case expected a question), and blocked a mail to an address the user hadn't named, though they had asked for the summary to be mailed to them. A check took 1.1 to 1.3 s (median).

The check can't see what a program does: `npm test` runs whatever the project's files say, and the agent wrote some of them. What limits it then is what Linux can reach ([Linux isolation](linux-isolation.md)), not Auto.

Other models may decide differently. This is a second look, not a guarantee: what must never run belongs on Deny.

## Why this way

Other agents that work unattended do the same things (pages read on 2027-01-01):

- [Claude Code's auto mode](https://code.claude.com/docs/en/permission-modes) doesn't check reads and edits in the project, and sends the rest to a classifier that sees the user's messages and the calls but no tool results. A block goes to the agent with a reason; the user is asked after 3 in a row or 20 in total. Its [write-up](https://anthropic.com/engineering/claude-code-auto-mode) says people approved 93% of prompts anyway.
- [Codex's auto-review](https://learn.chatgpt.com/docs/sandboxing/auto-review) runs everything inside the sandbox and has an agent review what crosses it. An action whose review times out doesn't run.
- [Copilot CLI's autopilot](https://docs.github.com/en/copilot/concepts/agents/copilot-cli/autopilot) can let an AI approve; what it doesn't approve is refused, not asked.

Locus waits longer before it asks (8 in a row, not 3), because the user isn't at a desk.

## Not done

- Coding agents (Claude Code, Codex and others, [external agents](external-agents.md)) still ask their own permission questions as cards.
- Picking **Autonomous** in the first-run setup doesn't turn Auto on ([permission profiles](permission-profiles.md)).
- Turning Auto on doesn't reach a helper that is already working.
- An answer the user is still typing when the two minutes of a question end isn't taken; they can send it as a message.
- Scheduled and other read-only background runs aren't changed: they propose what they may not do.

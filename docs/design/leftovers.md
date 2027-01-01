# What a chat left behind

Status: built 2027-01-01 (#984). Code: `ChatLeftovers` (core/data, `repository/`), `LeftoversUi.kt` (feature/chat). Tests: `ChatLeftoversTest`, `LeftoversScreenshots`.

## The problem

A chat can make things that outlive it: a memory note, a scheduled task, a follow-up, a skill, a connector, a helper type, a service in Linux. Each is in its own place (Library → Memory, Tasks, Library → Skills…). After a chat read something hostile, or just went wrong, the user would have to look in all of them and guess which came from it. Rewind puts files back, not these.

## The sheet

"What this chat left behind" in the chat's ⋮ menu lists what the chat made that is still there, each with its kind, what it says or does, whether it waits for review, and whether the chat had read outside content before it made it. Remove (Stop for a service) asks first, then uses the same delete as the thing's own screen.

Files aren't listed: the chat's changes and Rewind are for those. Nor is what the chat sent out, which can't be taken back.

## Where it comes from

Nothing new is recorded, so it works for old chats too:

| Thing | How it is known to be this chat's |
|---|---|
| Memory note | its provenance names the chat ([taint](taint.md#memory-notes-from-outside-content)) |
| Line in About you, lesson waiting for review | they name the chat ([learning](learning.md)) |
| Task | the mark the task sheet leaves on the chat's draft card when it's saved ([scheduled runs](scheduled-runs.md)) |
| Follow-up still to come | it is kept with its chat ([scheduled runs](scheduled-runs.md#follow-ups)); Remove cancels it |
| Skill, helper type | a `skill_create` or `agent_create` call in the chat, and the one there now still has those instructions |
| Connector | a `connector_create` call, and the one there now still has that address, command and operations |
| Service | a `linux_service_start` call in the chat's folder, and the service there now still runs that command |

The chat's helpers count as the chat, and so do calls on other branches and blocked calls the user ran with "Run anyway". Comparing with what is there now matters in both directions: a skill another chat or the user rewrote since is no longer this chat's to remove, and one that was only approved still is.

**Removing a note** goes back through the chat's own saves, newest first, with the undo behind the "Noted" row ([learning](learning.md)), only in the memory the note is in: general memory and a project's can each have one of the same name. A note the chat only overwrote then says again what it said before. Where that text isn't kept any more, or the note was new, it is deleted (agent-home's history keeps a copy, as for every forgotten note).

## Limits

- A service started on a linked machine over SSH, and anything a command made by itself (a cron job, a file), isn't listed.
- Provider drafts aren't either; they wait in Settings → Providers with their own warning.
- "Had read outside content" looks at everything before the call in that chat. It doesn't say the content caused it.

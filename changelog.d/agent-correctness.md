### Fixed
- **A run no longer stops after one batch of failing calls.** The loop breaker counted each identical failing call separately, so a model that sent five of them side by side was stopped in a single step. It now counts steps: five steps in a row of the same failing call.
- **Chats aren't mixed up by recovery after a restart.** A message sent, a scheduled run, a branch switch, Rewind or a summary started while Locus was still answering calls cut off by the restart now waits for that first, so the answers never land after the new message.
- **A bad summary never replaces history.** A summary cut off at the length limit, or one that calls a tool, is rejected on every path (automatic, early, Compact now, Summarise from here) and the chat keeps its history.
- **A scheduled run isn't blocked for 15 minutes after a failure.** An event-triggered run that failed before its prompt went out now says so and frees the task at once, instead of the next run being skipped as busy.
- **Each tool call gets one audit entry.** When writing a parallel call's audit entry failed, the cleanup could write it a second time. No database change. *Not yet tried on the phone.*

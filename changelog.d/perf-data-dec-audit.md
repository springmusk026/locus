### Changed
- **Starting Locus reads far less of your chat history.** Every start (including the short ones Android makes for a scheduled task, an alarm or a widget) read every chat in full to check whether a run had been cut off, and the first message waited for it. Chats that ended on a finished reply are now skipped; only chats whose last turn may not have finished are read and recovered as before. (#557)
- **Less work on every message while the agent runs.** The usage widget and Insights read only recent messages through a new index instead of every message, and chat lists (home, Needs you, launcher shortcuts) no longer load each chat's system prompt. (#558)
- **Fewer reads and wake-ups during runs.** A turn reads its chat's history once instead of two or three times; the streaming display no longer wakes 15 times a second while a tool runs or an approval waits; Linux commands are waited for without checking ten times a second; and home's recent files are looked up again only when a chat changes, not on every rename or pin. (#560)

Not tried on a phone yet.

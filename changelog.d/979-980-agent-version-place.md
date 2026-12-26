### Added
- **Locus says when a coding agent is too old to keep working.** From 16 February 2027 Claude's auto mode needs a newer version. An older one, on the phone or on a computer, now shows by when to update on its row, in its sheet and in its chats, with an Update button. Nothing is said when the version isn't known. Not yet tried on a phone. (#979)
- **Coding agents know where they run.** Claude and Codex are told they're in Alpine Linux on a phone, or on a computer over SSH, so they needn't find out by failing. "What Claude is told" in the chat's menu shows the exact text, and can add the project's instructions you wrote in Locus. That's off until you turn it on, because they then go to that agent's vendor; saved keys are taken out. Not yet tried on a phone. (#980)

### Fixed
- **"Continue on…" waits until your saved keys can be read** before it writes the note for the next agent. Not yet tried on a phone.

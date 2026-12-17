### Changed
- **Coding agents install their newest versions.** Claude's adapter 0.118.1, Codex 2.16.1, OpenCode 2.5.1, Kiro CLI 3.11.1, GitHub Copilot CLI 1.0.128 and Antigravity 1.5.32 (Gemini CLI, kept for old chats, 0.74.0), each checked against its published checksum as before. Among their fixes: Claude no longer reports a refused request as a sign-out, Codex starts again on a Node without zstd and shows its speed as one choice, and Copilot keeps running `ls` and `git status` without asking each time.

### Added
- **Coding agents say whether they're signed in.** Claude and Codex tell Locus before the session opens, so a chat that needs a sign-in shows it at once, also on a computer over SSH; a sign-out while the chat is open shows the sign-in right away.
- **Delete an agent's earlier sessions.** In a coding-agent chat, Earlier sessions has a delete button for agents that support it (Claude, Codex, Kiro), asked first.

### Fixed
- **Kiro's credits per turn count again with Kiro CLI 3.x**, whose new engine reports them in a different message.
- **Leaving a coding-agent chat closes its session properly** for agents that support it, so they save it before they stop.

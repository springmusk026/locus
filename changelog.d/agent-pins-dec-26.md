### Changed
- **Newer coding agents.** Claude's adapter 0.119.2 (what it says between steps is part of the reply, and a chat opened again keeps its model), OpenCode 2.6.7, Kiro CLI 3.14.0 and GitHub Copilot CLI 1.0.129. Codex stays at 2.17.0 for now. Update an agent under Agents. Not yet started on a phone. (#786)

### Fixed
- **A coding agent's chat opened again is never in a looser mode than it last showed.** Claude could come back in Bypass permissions after you had switched to Manual, if your last message was sent in Bypass. Locus now remembers the mode with the chat and sets it before anything is sent; an agent that comes back in a stricter mode is left there. Not yet tried on a phone. (#786)
- **A chat given back to Locus gets its own name back.** If you picked a coding agent by mistake and it had already named the chat, "Use Locus instead" kept that name.

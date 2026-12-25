### Changed
- **A chat's limits are checked before a call's arguments are prepared.** A call to a tool or connector that is switched off for the chat, or that its project doesn't use, is refused from the settings alone, without asking the connector about it. (#971)

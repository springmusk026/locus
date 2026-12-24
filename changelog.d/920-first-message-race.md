### Fixed
- **A message to a coding agent no longer gets stuck.** A message sent in the moment the agent's start was refused, a reconnect gave up, Stop was pressed or a turn ended could wait forever without going or saying so. It now goes once, or the chat says it wasn't sent. Stop while an agent is still starting also no longer leaves the chat showing that it starts. (#920)

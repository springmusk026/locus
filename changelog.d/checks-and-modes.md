### Changed
- **Read-only and Workspace mode say more exactly what they do.** Both turn off the tools that send, post or deploy. Workspace mode now also says that Linux commands can still use the network.
- **Python's web server asks when other devices could open it.** After the agent has read outside content, `python3 -m http.server` asks first unless it's bound to the phone. The previews Locus suggests are.
- **The ops helper looks at a command's arguments, not only its name.** Listing and status commands still run by themselves; one whose arguments change something, or that Locus can't read, asks.
- **Drafts are shown as written.** Library shows a drafted skill's or helper's text exactly as it will be used, before you approve it.
- **Requests from other apps show everything they sent.** The sheet starts with the beginning of a long text, says how long it is and opens the rest with "Show all". Not yet tried on a phone.
- **Locked chats with coding agents are unnamed on the Agents screen**, as on home, also in the agent's list of earlier sessions. Not yet tried on a phone.
- **Sign-in and key files aren't shown as files in a coding agent's chat.** A reply that names one says it wasn't found.
- **A port in a variable counts as the phone itself** (`localhost:$PORT`) only when the command can't set it to anything but a number.

### Fixed
- **A request from another app stays when you turn the phone.** Leaving the sheet without an answer now tells the app that asked that it was refused, so it doesn't wait. Not yet tried on a phone.
- **A skill update's new permissions are listed in your language**, and typing a new name for an imported skill no longer reads every skill at each letter.

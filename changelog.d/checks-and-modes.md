### Changed
- **Read-only and Workspace mode describe themselves in clearer words.** Both turn off the tools that send, post or deploy. Linux commands in Workspace mode can use the network.
- **Python's web server asks when other devices could open it.** After the agent has read outside content, `python3 -m http.server` asks first unless it's bound to the phone. The previews Locus suggests are.
- **The ops helper runs listing and status commands by itself and asks for the rest.**
- **Drafts are shown as written.** Library shows a drafted skill's or helper's text exactly as it will be used, before you approve it.
- **Requests from other apps show everything they sent.** The sheet starts with the beginning of a long text, says how long it is and opens the rest with "Show all". Not yet tried on a phone.
- **Locked chats with coding agents are unnamed on the Agents screen**, as on home, also in the agent's list of earlier sessions. Not yet tried on a phone.
- **Sign-in and key files aren't shown as files in a coding agent's chat.** A reply that names one says it wasn't found.
- **A port in a variable (`localhost:$PORT`) counts as the phone itself** when every value the command gives it is a number.

### Fixed
- **A request from another app stays when you turn the phone.** Leaving the sheet without an answer now tells the app that asked that it was refused, so it doesn't wait. Not yet tried on a phone.
- **A skill update's new permissions are listed in your language**, and typing a new name for an imported skill no longer reads every skill at each letter. The name is looked up once more when you save.

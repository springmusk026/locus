### Changed
- **Paste text of any length into the terminal.** Locus keeps it until the program reads it. Not yet tried on a phone.

### Fixed
- **A chat opens again when a server reported no input tokens for a reply.** Its details leave out the share read from the cache. Not yet tried on a phone.
- **Undo, Undo all and Rewind here cope with a file that can't be read or whose path became a link.** That file stays as it is, the others go back, and Locus says how many didn't. The agent is told only about the files that did go back. The reasons an undo can't run are now in your language. Not yet tried on a phone.
- **Copy text in the workspace no longer closes Locus on a big file.** A file that is too big for the clipboard, or only partly loaded, isn't copied; the message offers Share instead. Before Android 13 a copy is now confirmed. Not yet tried on a phone.
- **Search finds words in coding agents' chats with or without accents and in any case**, as it does in Locus's chats. Not yet tried on a phone.
- **Exporting a workspace file works when Android closed Locus while you picked where to save it.** Not yet tried on a phone.
- **The terminal's message about a program setting the clipboard is in your language.**

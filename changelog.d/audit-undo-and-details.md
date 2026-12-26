### Changed
- **Paste text of any length into the terminal.** Locus keeps it until the program reads it. Not yet tried on a phone.

### Fixed
- **A chat opens again when a server reported no input tokens for a reply.** Its details leave out the share read from the cache. Not yet tried on a phone.
- **Undo, Undo all and Rewind here cope with a file that can't be read or whose path became a link.** That file stays as it is, the others go back, and Locus says how many didn't. The agent is told which files went back, also after you left the chat. If a file in a connected folder can't be written, the version that was there is put back; if that isn't possible, Locus says the file may be missing or cut short and that its versions are in the workspace trash. While a connected folder can't be reached, or isn't connected any more, its files stay as they are and Locus says they weren't put back. A new folder stays when a file in it does. The reasons an undo can't run are now in your language. Not yet tried on a phone.
- **Copy text in the workspace no longer closes Locus on a big file.** A file that is too big for the clipboard, or only partly loaded, isn't copied; the message offers Share instead. Before Android 13 a copy is now confirmed. Not yet tried on a phone.
- **Search finds words in coding agents' chats with or without accents and in any case**, as it does in Locus's chats. Hits in Locus's own chats show first. Not yet tried on a phone.
- **Exporting a workspace file works when Android closed Locus while you picked where to save it.** Not yet tried on a phone.
- **The terminal's message about a program setting the clipboard is in your language.**
- **Locus keeps its copy of a file or folder in a connected folder when deleting it stops halfway**, and says it is in the workspace trash. Not yet tried on a phone.
- **Two items moved to the trash in the same moment never share a place there.**

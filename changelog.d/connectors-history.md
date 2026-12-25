### Fixed
- **Connector calls work with spaces in a name.** A value that goes into the address, such as "Living Room", is now encoded the way addresses need it.
- **Tapping Approve twice on a connector keeps it.** The second tap only says the draft is gone.
- **Long messages in earlier chats can be read to the end.** When Locus reads an old chat and a message doesn't fit, it's told how much is missing and how to read on.
- **Stopping a task also stops a connector's script.** A script that takes too long is still reported as failed.

### Changed
- **An earlier chat counts for what it had read.** When Locus reads one of your chats that had read a web page, an email or other outside content, that text counts as outside content here too, so Locus asks before it sends or saves something because of it. Task receipts and memory notes name the source as "an earlier chat".
- **Connector and skill files are checked on every use.** That covers a connector's id, a local server's settings and where a skill's files go.
- **Memory is careful when it can't read its own files.** If the record of where your notes came from is damaged, the notes count as outside content until you edit and save them. While Locus can't read its settings, it saves nothing to memory.

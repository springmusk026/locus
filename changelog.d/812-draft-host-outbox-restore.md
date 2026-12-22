### Fixed
- **The provider approval names the right server.** When the agent drafts a model provider, the approval and the chat's card now name the server the draft is saved for, and no server at all when the draft would be refused, instead of the API type's usual one. (#812)
- **Results waiting from an older version are sent safely.** Task results that an older version of Locus queued for a retry now go out with their web addresses as plain text, like other background results. (#812)
- **A restore is kept when its database opens a little late.** If the restored data couldn't be opened right after the restart, Locus keeps trying in the background while it runs, and the restore is kept if one of those tries works, instead of being undone at the next start. Not yet tried on a phone. (#812)
- **File references stay readable in messages to your channels.** `src/Main.kt:42`, `src/Main.kt:42:7`, `../src/Main.kt` and `./app.config.json` are sent as written. Not yet tried on a phone. (#812)

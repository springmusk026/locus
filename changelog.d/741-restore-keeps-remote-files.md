### Fixed
- **Restoring a backup with the workspace no longer overwrites newer files on your linked SSH machine.** The restore now forgets what was last synced with the machine, and a sync never uploads over a file on the machine that it doesn't know: the machine's copy is brought to the phone, and the phone's own copy goes to the workspace trash. Not yet tried against a real machine. (#741)

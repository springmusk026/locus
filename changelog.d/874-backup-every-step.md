### Fixed

- **A restore that fails or is left at its last moment no longer happens by halves.** If the phone ran out of space, or you left the screen, just as a restore was confirmed, the next start could restore the chats and settings without the saved keys. Now it either happens whole or not at all. Not tried on a phone. (#874)
- **Your earlier backup survives Locus being closed mid-save.** If Android ended Locus while a new backup was being copied over an earlier one, both could be lost. Locus now keeps the earlier one, and Settings → Backup & restore offers it at the next start. Not tried on a phone. (#874)
- **A full phone is no longer called a damaged backup.** When space ran out while a backup was unpacked, Locus said the backup was damaged; now it says how much room is needed. Not tried on a phone. (#874)
- **Scheduled tasks come back when you leave a restore as it is confirmed.** They stayed off until Locus was next started. Not tried on a phone. (#874)

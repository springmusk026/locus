### Changed
- **Coding agents take files up to 100 MB.** A video, an archive or any other large file is now copied into the session's folder, on the phone or on the computer, where the agent reads it. The limit was 25 MB, and it still is for pictures and recordings sent inside the message: a larger one goes as a copy too. A file that takes a while shows "Sending…" with its name above the box, and Stop gives the message back. If the phone hasn't enough free space for the copy, the note says so. Not yet tried on a phone. (#970)

### Fixed
- **A long command on a linked computer gives its result after the cache was cleared.** Clearing Locus's caches while the command ran could make it end with an error although it had finished. Its output is now kept while it runs, and if it is gone anyway, you still get the start and end of it. Not yet tried on a phone.

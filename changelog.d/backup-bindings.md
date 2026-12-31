### Changed
- **Restored addresses may need a check.** After a restore, Settings → Models can say "Check address" and SSH machines "Check host key". Check it and save to go on. Addresses this phone already uses go on working. An event task can ask you to check its ntfy access token, and a local server can ask for its key again. Not tried on a phone yet.
- **The restore preview also lists providers' own proxies and certificates.** They come back only with "Also restore these permissions". Without it, this phone's proxies stay in use. A connector with the same command as on this phone goes on when the backup leaves the workspace out. With a backup that brings the workspace, a connector that uses a key saved on this phone waits for your review, whatever you choose. Not tried on a phone yet.
- **The notice after a restore names the connectors that wait for your review.** It says why they are off: they run a command on this phone, and the command, or the files or keys it uses, came from the backup. Names stand in quotes, on one line. Not tried on a phone yet.

### Fixed
- **Drafts of connectors survive a restore.** A connector that waits for your review no longer takes the place of a draft with the same name, and the notice after a restore also names waiting connectors with missing details. Such a draft goes away once you add the server again. Not tried on a phone yet.

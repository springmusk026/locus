### Security
- **Locus's own file tools no longer follow a folder swapped for a link while they read.** `read_file`, `view_image`, the edit tools' originals and previews, search, outline, `project_info`, the repository's `AGENTS.md`/`CLAUDE.md`, the files a deploy or `sftp_upload` sends and the files a message to a coding agent embeds now read the way coding agents' reads already did: the opened file must really be the one inside the workspace, so a program in Linux that swaps a folder for a link to Locus's private data at the right moment gets the call refused instead of the file shown to the model. `project_info` also no longer reads a project file that is a link leading out of the workspace. (#592)

### Changed
- **A call the on-device model's adapter rebuilt, in a read-only background run, becomes a proposal.** It still never runs on its own: Needs you shows it with the "Rebuilt call" reason, and you decide. The design notes said it was refused; they now say what it does. (#441)

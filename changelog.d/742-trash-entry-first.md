### Fixed
- **Deleted files always show up in Trash.** A file deleted while the disk was full, or while Locus was killed mid-delete, could vanish from Trash and couldn't be restored. The Trash entry is now saved before the file is moved, and an interrupted delete is recovered into Trash (#742).

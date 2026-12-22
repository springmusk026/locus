### Fixed
- **A backup is whole or it fails.** A file moved while a backup ran could end up empty in it, and the files of a folder Locus couldn't read were left out, without a word. Locus now tries again when files change under it, and otherwise the backup fails and names the file or folder. Not yet tried on a phone. (#855)
- **Automatic backups never delete a good one by mistake.** After a backup that couldn't start, or after you changed the backup folder, Locus could take an earlier backup of the same name for its own unfinished file and delete it. (#855)
- **A scheduled run's chat you renamed in part is kept.** In a database from 0.4.0 or older, a run chat whose date you had replaced with your own words could be deleted with the task's old runs. (#856)

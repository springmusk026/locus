### Fixed
- **A connector restored from a backup without keys starts again in more cases.** The backup also took out harmless parts, such as `--` in a command or a long repository name, so the restored connector didn't start. Now those stay, and keys still go. Not yet tried on a phone. (#866)
- **A scheduled run that finished is no longer shown as failed because of an error after it.** If Locus couldn't release the task once the result was saved, it recorded the run a second time as failed and told you so. Now the result stays. Not yet tried on a phone. (#647)

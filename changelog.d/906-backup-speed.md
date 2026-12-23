### Changed
- **Backups without keys are much faster.** On a computer, one of 1,000 made-up chats took about 6 seconds instead of 23. Locus now looks for each kind of key only in text that has the words or signs such a key needs. What it finds, in backups and everywhere else, is the same. Not yet timed on a phone. (#906)

### Fixed
- **An automatic backup that Android stops for taking too long says so.** Android gives background work about 10 minutes. With a very large history a backup could be cut off every night without a word. Backup & restore now says what happened, and a notification does too, at most once a day. Your earlier backups are kept, and Locus tries again later. In English, Spanish, Portuguese and Chinese. (#906)

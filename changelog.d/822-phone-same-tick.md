### Fixed
- **A quick second edit on the phone is no longer missed by the project sync.** A file changed again within milliseconds of the edit that was just copied to your SSH machine, without changing its size, looked unchanged and stayed behind. Locus now compares the content of files edited right around a sync. (#822)

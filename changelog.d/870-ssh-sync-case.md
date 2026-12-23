### Fixed
- **SSH sync: a new file in `src/` is no longer moved to `Src/`** when a Mac or Windows machine already has a folder of that name in another case. It stays where it is on the phone, isn't copied, and is named so you can rename one of the two. Not yet tried against a real machine. (#870)
- **SSH sync: a file you replace with a folder of the same name in another case** (`Config` with `config/`), or the other way round, is copied in one sync instead of being held back once. (#867)

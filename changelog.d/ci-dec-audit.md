### Fixed
- **A release can no longer publish one commit's build under another commit's tag.** Re-running the Release workflow by hand for a tag that already exists now fails unless the run builds the tag's own commit, and release APKs are built without other workflows' build cache, as F-Droid's reproducible-build check expects. (#582)
- **An entity change without a database version bump now fails the build** instead of shipping a schema no migration was checked against. (#583)

### Changed
- **CI spends fewer minutes and checks more.** The screenshot job runs only the screenshot tests, the native library rebuilds run only for the library that changed and not on drafts, and the dependency scan skips test-only build changes and no longer needs a third runner. The Play build now runs nightly and for manifest changes, the Python checks (release guard, changelog fragments, translations) run on every PR, test tasks time out after 20 minutes, and the nightly runs compare commits instead of a 25-hour window. (#581, #584)

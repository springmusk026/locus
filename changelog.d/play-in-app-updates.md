### Added
- **Google Play updates Locus from inside the app (Play build only).** Installed from Google Play, Settings → About & privacy → Updates shows what Play has: Update opens Play's own screen, Play downloads in the background, and Restart to update installs it. Locus never restarts in the middle of an agent task: Restart waits until the task finishes, with a moment to say Not now. Play's prompt opens by itself at most once per version, only for an update that's been out a few days or is marked important, and never during setup. The GitHub and F-Droid builds don't include Play's library; CI checks the GitHub APK has none of its classes. Not yet tried through Play.

### Fixed
- **Coming back from a screen opened for a result through an IntentSender no longer locks Locus** with Lock after set to immediately, as for the pickers.

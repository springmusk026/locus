### Added
- **A Google Play build.** `./gradlew :app:bundleRelease -Plocus.store=play` makes the app bundle for Play: one bundle for arm64-v8a and x86_64, no GitHub update check, and no permission to install packages, which Play allows only for the uses it lists. GitHub and F-Droid builds are unchanged. See [Google Play](docs/research/google-play.md).

### Fixed
- **A model download goes on by itself when Wi-Fi comes back while Locus is in the background.** Android can refuse to show it as a foreground download then, and Locus gave up. It now goes on as an ordinary background job, which Android may pause and start again. (#888)

### Fixed
- **A scheduled task's result stays hidden for a chat you just locked.** The task read the app lock as the lock screen last saw it, which could lag a moment behind a chat locked just before the run, so its result notification could show the chat's text. It now reads the lock as stored. Not yet tried on a phone. (#721)

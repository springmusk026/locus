### Fixed
- **Voice mode goes on when the phone's speech engine stops in the middle of a sentence.** If the engine crashed or was closed while speaking, voice mode waited for ever. It now notices within about five seconds, starts the engine again and says the text once more, or says that it couldn't. Read aloud no longer stays on "Reading…" either: it stops and says so. Not yet tried on a phone.

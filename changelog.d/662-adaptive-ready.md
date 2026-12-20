### Fixed
- **Voice mode lets go of the microphone when another app is in front.** In split screen or a desktop window, tapping the other app pauses voice mode ("Paused while another app is in front"): the microphone and the voice stop, and it goes on by itself when you come back to Locus. A reply that was cut off is read again. When it was waiting for a tap (after a silence, a failure or an approval), it stays waiting. (#662)
- **A chat keeps your place through rotation, folding and window resizing.** Scrolled up in a chat, turning or unfolding the phone no longer jumps to the newest message. A mouse wheel or trackpad scrolling the transcript up while a reply streams is no longer pulled back to the end. (#662)
- **Typed text survives rotation and folding in more sheets.** The saved-prompt editor, the workflow editor (its text, inputs, checks and tools), Settings' backup model and helper model sheets, a task's test event, a skill import's name and a project's model sheet keep what you typed, and the helper model sheets stay open. (#662)

### Changed
- **Plugging in a keyboard doesn't restart Locus.** Connecting or disconnecting a hardware keyboard keeps the open screen and what's typed. Foldable layout renders (1:1 and 4:3 inner displays, 10:16 outer display) join the adaptive screenshot checks. (#662) Not yet tried on a phone.

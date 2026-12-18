### Fixed
- **A page that hangs no longer freezes the agent's browser in every chat.** When a page stops responding (a script stuck in a loop), Locus stops it after a few seconds, closes the browser's tabs and tells the agent, instead of every browser call in every chat failing until Locus restarts. Artifacts that hang are stopped the same way and show Tap to run, and a stuck diagram no longer stops every other Mermaid diagram from drawing.
- **Page dialogs say who is asking.** A `confirm()` or `prompt()` from another site embedded in the page is titled "An embedded page at … says", and one from a background tab carries that tab's site, not the active page's.
- **Clear browsing data also clears the cached pages**, even when no tab is open, and no longer closes a tab under a chat's running browser step: those tabs close as soon as the step ends.
- **A page can no longer forge a "Save this login?" offer**, and upload bytes are kept out of the page's reach until they are handed to the file input.
- **Downloads Locus doesn't save now say so.** A refused download shows a message naming the file and why. Your own browsing (Workspace → Browser) now saves what you download.
- **A full-screen artifact left open while rotating** no longer stops new artifact cards from drawing themselves.
- **Fewer resends of the page helper:** each browser step no longer re-sends the 80 KB helper script with every call.

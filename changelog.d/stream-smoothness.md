### Fixed
- **The chat no longer drops for a frame when a reply starts.** The "Thinking" line stays until the reply has something to show, and the reply takes its place in the same frame, also after a retry and in coding agents' chats. Found and checked by new frame-by-frame tests; not yet tried on a phone.
- **Nor when a reply with thinking ends.** "Thought for 5s" stays where it is until the saved reply takes over; before, it went first and the chat dropped for a frame. Not yet tried on a phone.

### Changed
- **Send waits for files that are still being attached.** The files go with the message they were picked for. A message to a running task, which takes no files, still goes right away.
- **A page being published is listed as soon as its site exists.** It reads "not finished" until the publish ends, and trying again finishes it on the same site. Closing the screen doesn't stop a publish, and a deploy that Netlify gives up on is reported with its reason.
- **On a published chat, a memory step only says that memory was used.**

### Fixed
- **What you type or pick stays.** A message to a coding agent goes even when you leave the chat while its files upload, and a file that couldn't go is named when you're back. While you edit a queued message, the text you had in the box stays the chat's draft. A share into a chat is added after what's already in its box. The forms of workflows, research and saved prompts keep their values when the phone turns, and so does the calendar explanation.
- **Shares and new chats that can't be opened say so.** Styled text from other apps is read too, and a long share that waits for setup keeps its whole text.
- **Workflow inputs take what you type.** The options of a choice can be typed with commas, Arabic ones too, a new input gets a name that's free, and Run is on once every required input is filled in.
- **Camera photos leave no copy behind.** The camera's file is deleted once the photo is attached or cancelled.

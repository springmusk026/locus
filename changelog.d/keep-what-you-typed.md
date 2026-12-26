### Changed
- **Send waits for files that are still being attached.** The files go with the message they were picked for. A message to a running task, which takes no files, still goes right away. A file that takes too long can be cancelled with the ✕ on "Adding a file…".
- **A page being published is listed as soon as its site exists.** It reads "not finished" until the publish ends, and trying again finishes it on the same site. Leaving Locus doesn't stop a publish. A page Netlify is still processing stays "not finished" until it's online, and one it gives up on is reported with its reason.
- **On a published chat, a memory step only says that memory was used.**

### Fixed
- **What you type or pick stays.** A message to a coding agent goes even when you leave the chat while its files upload, and a file that couldn't go is named when you're back. While you edit a queued message, the text you had in the box stays the chat's draft. A share into a chat is added after what's already in its box, also when that chat is open. The forms of workflows, research and saved prompts keep their values when the phone turns, how often a workflow is to run included, and so does the calendar explanation.
- **"Continue on…" and a message still being sent don't get in each other's way.** While a message and its files are on their way, "Continue on…" says so and moves nothing; a message sent while it moves is kept as "Not sent".
- **Shares and new chats that can't be opened say so.** Styled text from other apps is read too, and a long share that waits for setup keeps its whole text.
- **Workflow inputs take what you type.** The options of a choice can be typed with commas, Arabic ones too, a new input gets a name that's free, and Run is on once every required input is filled in.
- **Camera photos leave no copy behind.** The camera's file is deleted once the photo is attached or cancelled.

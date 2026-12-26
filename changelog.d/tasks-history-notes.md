### Fixed
- **Locking a chat also takes down its task's result notice.** The result stays unread. A chat locked while its task is still running gets a notice without the answer. Not yet tried on a phone.
- **A task can be deleted while saved keys can't be opened.** Its results still waiting to be sent go with it, and its saved access token is removed at a later start.
- **One damaged chat no longer makes the agent's search of earlier chats fail.** The other chats are found, and the damaged one is treated as outside content.
- **When the agent reads the end of a long chat and a message is cut, it's told which one and how to read its start.** The cut never splits an emoji.
- **Deleting a chat also deletes the leftover files of its helpers' reports.** Leftovers that belong to no report go after a week.
- **Library → Memory says when it isn't known who saved a note**, instead of "Saved by Locus". Not yet tried on a phone.

### Changed
- **Finished notifications name the chat.** The chat's title is beside the app's name, except for a locked chat or with Lock Locus on. (#975)

### Fixed
- **A reply from a notification that couldn't be sent isn't lost.** Its text waits in the chat's message box, after anything you had typed there, and the message you answered stays in the notification. If the chat was deleted, the notification says so. (#975)
- **Coding agents hear what you undid also from a notification's reply.** The reply didn't tell them, and the note was lost when a message failed. Now it goes with the next message that reaches the agent, and only once. It's kept until Locus closes. (#975)
- **Finished notifications show the whole beginning of a reply.** Long thinking, long links, code between three backticks and text like `List<Foo>` could cut or empty them. A scheduled task whose result has no words says to tap. (#975)
- **Question cards keep what you picked and typed when you turn the phone.** (#976)
- **Locking a chat takes down its finished notification**, which showed the reply. (#975)

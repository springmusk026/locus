### Added
- **Coding agents can ask you questions.** Claude's questions (and any agent's ACP elicitation) show in the chat as a card with choices, text, numbers and switches, or a link to open with its full address shown first. *Not yet tried on the phone.*

### Fixed
- **A coding agent that needs you now tells you.** Permission requests, Claude's plan approval, questions and a sign-in with a message waiting each get their own notification (Allow once and Deny, or the choices and Reply), wait in Needs you and in the waiting banner (now also in agent chats and on the other screens), and are offered on Telegram. A notification goes as soon as its request is answered anywhere. *Not yet tried on the phone.*
- **Finished and failed say so.** A chat you started, a coding agent's turn (also when your message couldn't be sent), an agent install, the Linux install and model downloads that end while Locus is in the background now notify you; opening the chat clears it, and reading a task's result clears its notification.
- **Two approvals at once no longer replace each other**: each gets its own notification, and the budget pause now alerts with Stop and Continue. When notifications are off, Needs you and the approval cards say so, with Turn on.
- **A gateway refusing oversized headers (HTTP 494 or 431) says what to check**: the provider's API key and custom headers.
- Two model downloads at once each keep their own progress notification.

### Security
- **Answers from the lock screen need the unlock.** A coding agent's question answered from its notification, like Allow, now asks for the phone's unlock; a notification or Telegram never sends an agent's "always reject"; a locked chat's "finished" notification says only that it has news.
- **An agent's question can't freeze Locus or open another app.** Its patterns are bounded in time, only web links open (and the agent hears yes only once the browser opened), and a field asking for a password, token or key is masked with a warning.

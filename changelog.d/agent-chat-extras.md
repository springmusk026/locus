### Added
- **Coding-agent chats get proper titles.** A chat takes the agent's own name for its session (live, or from its list of earlier sessions); otherwise it's named after your first real request, skipping "hi" and other small talk, or by your helper model from your own messages only when you chose one and automatic titles are on. A name you gave a chat is never replaced, and agents that support it get your rename too (ACP `session/set_title`). Not yet tried on a phone.
- **A receipt under each coding-agent turn:** how it ended, how long it took, the files it changed and what the agent said it cost. Not yet tried on a phone.
- **Insights shows what coding agents reported they cost**, by agent, apart from Locus's own spend. Not yet tried on a phone.
- **Search shows the matching words from coding-agent chats** and opens the chat at that message. Not yet tried on a phone.

### Fixed
- **A project sorts as recent when a coding-agent chat starts or is written in it.**

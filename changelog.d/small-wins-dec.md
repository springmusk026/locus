### Added
- **Move a draft to another chat.** Typed in the wrong chat? + → Move draft to… sends the text and attached files to another chat or a new one, unsent, and opens it there. A chat that already has a draft keeps it, with the moved one after it; this chat's draft is cleared only once the other chat holds it. Locked chats are listed as "Locked chat" and ask for the phone's lock when they open.

### Changed
- **Recent in the model picker lists the models you sent with.** It used to list models you picked, even if you never sent anything with them. Now it's the last five models messages actually went to, across providers and on-device models, without your favourites or the chat's own model. Deleting a provider or an on-device model's file takes it out of Recent.

### Fixed
- **Skills, workflows and MCP servers named in other scripts get their own ids.** A skill named in Chinese, Thai or Arabic (valid Agent Skills) was refused on import; it's now kept under a latin id made from its name, and the review says so. Workflows and MCP servers named that way all got the same id, so a second MCP server replaced the first and its token overwrote the first's; each now gets its own.
- **The backup password is kept for as short a time as possible.** The backup and restore password fields are no longer kept in Android's saved state, are emptied as soon as the password is used or the sheet is closed, and aren't offered to password managers or the keyboard's suggestions.

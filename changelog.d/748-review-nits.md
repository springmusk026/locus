### Fixed
- **File names in task results and notifications stay readable.** Text sent to your other devices no longer turns `README.md` into `README[.]md` or `build.gradle.kts` into `build[.]gradle[.]kts`. A file-name-shaped word that could still be used as a web address (with a path, a port, `www.` or more than one dot on a real top-level domain) is still shown as plain text. Not yet tried on a phone. (#748)
- **"Run anyway" on a blocked notification follows the chat's link rules.** In a chat that has read web pages, mail or other outside content, or your private data, a notification you run anyway while the chat is idle now goes as link-safe plain text, and its tap link only to a site you named or set up, as the chat's own notifications would. Not yet tried on a phone. (#748)
- **Deleting a coding agent's chat from its own screen finishes, or says it couldn't.** Leaving the screen while the agent stops no longer leaves the chat's draft, lock entry or share copies behind, and a delete that fails shows "Couldn't delete 1 chat" instead of failing silently. Not yet tried on a phone. (#748)
- **A signed-in OpenCode shows "Signed in" while a chat with it runs.** Its sheet no longer offers "Sign in (optional)" during a running chat. Not yet tried on a phone. (#748)
- **Voice mode keeps a tap to talk made while another app was in front.** When a reply was also cut off, the reply is read again and then voice mode listens, instead of waiting for a second tap. Not yet tried on a phone. (#748)

### Security
- **Addresses with a malformed port are no longer trusted.** Such an address is now treated as one the agent chose: it is shown as plain text in link-safe messages, held by the address rules, and never kept as a notification's tap target. Not yet tried on a phone. (#749)

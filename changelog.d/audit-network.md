### Changed
- **GitHub Copilot on the phone stays at the version Locus checked.** It no longer updates itself; new versions come with Locus. Install it again to go back to that version if it had already updated. Not yet tried on a phone. (#PR)

### Fixed
- **A connector asks you to sign in again only when its server refuses the sign-in.** Offline, or when the server has a problem, Locus says so and to try again later, and it uses the current sign-in for as long as that lasts. (#PR)
- **A connector that doesn't answer no longer holds up the others**, such as a home server while you're away. (#PR)
- **Stopping a chat while a connector connects no longer marks the connector as failing**, and cancelling a sign-in no longer shows an error. (#PR)
- **Cancel stops a coding agent's install at once**, also in the middle of a download. (#PR)
- **Closed coding agent chats free their memory** two minutes after their agent stops. (#PR)
- **A coding agent's earlier sessions load, or say why not, when its last start failed or was stopped.** (#PR)
- **A command on an SSH machine ends at its timeout however much it prints**, and Locus no longer downloads the whole of a very long log. (#PR)
- **Letters and emoji in a machine's command output are no longer broken up**, vault values are removed before long output is shortened, and "Running on…" in the chat goes away when the last command ends. (#PR)

### Security
- **Shared text stays marked as another app's after Android stops Locus.** If Android stopped Locus after a share or a text selection had made its chat but before the chat was on screen, the chat opened again with the shared draft as if you had written it. It's now marked as another app's text again, as on the first open. (#745)
- **Shared text sent as the answer to the agent's question counts as another app's.** Sending a shared draft as the answer to a question the agent asked now treats the answer as outside text, as a sent message is. Before, the answer counted as your own words and your next message was marked instead. (#751)

### Fixed
- **A deleted chat's shared copies don't linger.** Copies younger than two minutes, kept because the app they went to may still be reading them, are now deleted a few seconds after they turn two minutes old. Before, they could stay until they were an hour old and you shared, deleted a chat or restarted Locus. (#747)
- **Shares and shortcuts no longer read or write their small progress files on the main thread.** (#748)

### Fixed
- **Imported ChatGPT chats count every image that wasn't imported.** An image without a file name could be left out of the "not imported" note when the message also had a named image. (#640)
- **Empty code output no longer shows as an empty code block** in imported ChatGPT chats. (#640)
- **Imported ChatGPT messages with odd content now say so.** Numbers, true/false values and lists inside a message are counted as parts that couldn't be read, the same way as other unknown content, and empty values are ignored. (#640)
- **Documents without a name in imported Claude chats are now noted as a file that wasn't imported,** instead of being counted as unreadable content. (#640)
- **Claude chats without an id import under the same identity whether or not their name has extra spaces,** so importing the same export again finds the chat it already added. (#640)

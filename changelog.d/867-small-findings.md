### Fixed
- **Backslashes in code stay in messages Locus sends to your channels.** `split("\\.")`, `\d+\.\d+` and `..\..\build` lost some of theirs, because Locus read them as a disguised web address. (#867)
- **The flags of England, Scotland and Wales no longer turn into a black flag** in those messages. (#867)
- **A connector's file keeps the emoji in its name** when the name also holds an encoded character such as `%20`. (#867)
- **"Keep the last 10 runs" also clears older run chats after you switch the phone between 12- and 24-hour time.** Not yet tried on a phone. (#867)

### Security
- **A tainted task draft's approval says what it's for.** When a chat that had read outside content drafted a scheduled task, the approval gave memory's reason, "This would keep something for later chats". It now says the draft proposes a scheduled task whose prompt, once saved, runs again and again on its own. (#687)

### Fixed
- **Very long approval arguments open without a stutter.** Show all in an approval's Details laid out the whole arguments as one block of text, which could stall on a call with hundreds of kilobytes of them. The sheet now draws them as a list of small pieces, laid out only as they scroll into view; each piece can be selected, and a new Copy button copies all of it. Not yet tried on a phone. (#687)

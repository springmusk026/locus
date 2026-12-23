### Changed
- **Picking a thinking level now turns thinking on for Claude Opus 4.8, 4.7 and 4.6 and Sonnet 4.6.** These models think only when asked, and Locus never asked, so a level changed only how much work went into the answer. In a new chat where you picked a level, they now think and show a summary. That can cost more and take longer. "Off", chats with no level and chats you already have stay as they were. On Amazon Bedrock this covers Opus 4.8 and 4.7. Not yet tried against the live services. (#895)

### Fixed
- **Claude's thinking shows on Amazon Bedrock and Google Vertex AI too.** The models that think by default now send a summary of it there, as they do on Anthropic's own API. Not yet tried against the live services. (#895)
- **A long think shows how long it has taken.** Claude Opus 5.6 and Sonnet 5.6 send their summary only when the thinking is over, so a long one said just "Thinking". The time now runs beside it from the start, and "Thought for" counts all of it. Not yet tried on a phone. (#895)

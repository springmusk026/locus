### Added
- **Choose how a custom MCP server gets its key.** Library → Connectors → Add an MCP server → Custom server now sends the key as a bearer token (as before), in a header you name, or in the address as a parameter you name. A key in the address comes with a warning, because servers often log addresses. Not yet tried on a phone. (#901)
- **Search your notes in Library → Memory.** Type a word, or part of one, to see the notes that match, in general memory and in each project, with who saved them and any warning. Not yet tried on a phone. (#901)

### Fixed
- **A connector's card says how its key is sent in your language.** "header X-Api-Key" and "query api_key" were always English. (#901)
- **Removing a connector deletes its key.** The key or sign-in stayed in the phone's encrypted storage after Remove, although the app said it was deleted. Rejecting a draft now deletes a key you added to it, too. A key another connector uses stays. (#901)

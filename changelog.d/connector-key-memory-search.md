### Added
- **Choose how a custom MCP server gets its key.** Library → Connectors → Add an MCP server → Custom server now sends the key as a bearer token (as before), in a header you name, or in the address as a parameter you name. A key in the address comes with a warning, because servers often log addresses. Not yet tried on a phone. (#901)

### Fixed
- **A connector's card says how its key is sent in your language.** "header X-Api-Key" and "query api_key" were always English. (#901)

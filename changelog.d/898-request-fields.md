### Added
- **Add your own fields to a provider's requests.** Settings → Models → a provider → Extra request fields takes a JSON object, such as `metadata`, OpenRouter's `provider` routing or a service tier, and adds it to every request to that provider, helpers included. It's checked as you type. Fields Locus sets itself can't be replaced, and the page says why. Values are kept like keys: encrypted, never shown again, and in a backup only with your keys. If the provider refuses one, the error names it. Not yet tried on a phone. (#898)
- **Longest reply per provider.** Next to the context window you can set the most tokens a reply may use, for a model or gateway that refuses requests asking for too many. Left empty, nothing changes. Not yet tried on a phone. (#901)

### Fixed
- **"What was sent" shows cloud requests again.** For models over the internet it showed only the system prompt and the tools, without the messages and settings. (#898)
- **You can remove an extra header that has no value at a large font size.** The "No value" label pushed the button off the row. (#898)

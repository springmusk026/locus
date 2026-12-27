### Changed
- **HTML previews carry one more rule against the network.** The preview now also names no address it may connect to, a rule that WebView knows from version 152, and link tags that only prepare a connection do nothing in it. A new emulator test listens for connections from a preview. Not tried on a phone yet. (#370)

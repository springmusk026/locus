### Added
- **Report a reply.** A reply's ⋯ menu, in Locus chats and coding-agent chats, has Report: a reason, an optional note, your message only if you turn it on, and a preview of exactly what's sent. Builds made with `-Plocus.reportUrl` (the Google Play build) send it to the developer and list it in Activity; other builds send nothing and offer a GitHub issue. Hide this reply works in every build, on the phone only, and Show brings it back. `tools/report-endpoint` is a one-file receiving end. Not yet tried on a phone.
- **Privacy policy in About & privacy**, in builds made with `-Plocus.privacyUrl`.

### Changed
- **Linux asks before it's first downloaded.** A notice says what's downloaded and from where, that neither Google Play, F-Droid nor Locus reviews it, that it runs with Locus's permissions, and how big it is; nothing is downloaded until I understand, install. Every way to install or reinstall Linux goes through it, and so does installing a coding agent (its npm package), so people who set Linux up earlier read it once before their first agent install. Not yet tried on a phone.
- **The Google Play build doesn't offer the ChatGPT-plan sign-in** for new providers; one saved before keeps working, with a note. Signed out (after Sign out, or from a restored backup), it offers no way to sign in again, only a pointer to an OpenAI API key.

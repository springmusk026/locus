### Added
- **Arabic, right to left.** Settings → Language offers العربية, and the whole app turns around for it: lists, sheets, charts, page motion and chevrons. Code, commands, paths, web addresses, diffs, maths and the terminal stay left to right. Voice approvals understand yes and no in Arabic however they are spelled, and a no inside a longer answer never approves. Translated by AI, not yet reviewed by native speakers or tried on a phone. (#974)

### Fixed
- **Messages in Arabic and other right-to-left languages read the right way in every app language.** Each paragraph, list, quote and table takes its direction from its own text, with markers, bars and columns on that side, and code inside a sentence keeps its order. The same goes for the message box, published pages and PDF exports. (#974)
- **Numbers typed in Arabic digits work.** Ports, limits, amounts and times accept ٠١٢ as well as 012. (#974)
- **Commands, file names and stored times keep 0-9 in every language.** With the phone in Arabic, Linux commands ran in the wrong time zone, because the zone's offset was written in Arabic digits. (#974)
- **The Install Linux button is in the app's language.** It read "Install Linux" in every language, in setup and in Workspace. (#974)
- **A question isn't a yes in voice mode.** "Allow this?" asks again instead of allowing, in every language, when the phone's speech recognition writes the question mark. (#974)
- **Approvals write out invisible characters that change the direction of text**, in every language. (#974)

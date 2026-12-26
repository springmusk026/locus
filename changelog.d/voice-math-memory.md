### Added
- **Choose the language voice mode and dictation listen for.** Settings → Voice → Language to listen for: the phone's, as before, or the same as Locus. If the phone says it can't recognize that language, Locus listens in the phone's and voice mode says so. Not yet tried on a phone. (#901)

### Fixed
- **Formulas right after Chinese, Japanese or Arabic text show as formulas**, also with a unit right after them; prices and variable names there stay text. Formulas also show in a reply that contains special characters from the private-use range, and the text around an empty formula block no longer shows twice. Not yet tried on a phone.
- **Interrupt a reply by speaking Chinese or Japanese.** Voice mode counted words between spaces, which these languages don't have. Numbers and Traditional characters that the recognizer writes differently don't count as yours, and approvals and questions take answers as before. Not yet tried on a phone.
- **Voice mode opened during a call waits for the call to end**, then listens, and asks an open question again. If you left Locus and come back long after the call, it waits for a tap. Not yet tried on a phone.
- **Voice mode speaks again once a text-to-speech engine works.** An engine that couldn't start, or that stopped working later, used to stay silent until voice mode was reopened. Read aloud says so too. The message now has a button to Android's text-to-speech settings. Not yet tried on a phone.
- **Voice mode no longer keeps asking a busy speech recognizer while it talks.** It tries once more after a moment, also when it opens the microphone; a tap still interrupts. Not yet tried on a phone.
- **Tidy up and Suggest memories say when something couldn't be read or saved.** Your ticks stay, and trying again finishes what was half done. Closing the sheet while it saves no longer loses the result, and the result also shows when the last note was forgotten. Changes in About you that couldn't be saved say so too. Not yet tried on a phone.
- **TalkBack says whether a suggested memory change is ticked.** Not yet tried on a phone.

# Settings: the hub and its search

Built 2026-12-30, in the joined look chosen by the owner from pictures, 2026-12-30. Not yet tried on a phone.
Code: feature/settings: `SettingsHub.kt`, `DefaultModel.kt`, `Setting.kt`, `SettingsSearch.kt`, `SettingTarget.kt`,
`SettingsPages.kt`.

## The hub

From the top: search, the model new chats use, the theme, and three joined lists.

- **The model** is the page's one filled surface. It names the model and its provider, and **Change model** picks another
  for new chats and scheduled tasks. When that provider can't answer (no key, signed out, an address to check) the surface
  turns amber, says so, and its button opens that provider's form. A provider whose address was changed outside Locus can't
  be picked here: saving it would confirm an address nobody has looked at ([linux-isolation.md](linux-isolation.md)).
- **The theme** is chosen in place, and on its own page too.
- **A row says what is set**, in plain text. It takes a state's colour only when it needs the user ("Google Gemini has no
  key") or runs right now (Telegram's remote mode).

Where pages went:

| Before | Now |
|---|---|
| Models | **Models and network** |
| Helper model & extras, Network | Rows on Models and network |
| Appearance, Language | **Appearance and language**; the language is a row on it |
| Phone, Automation | **Phone and automation** |
| Everything else | The same page, under one of three headings |

`SettingsDestination` keeps its pages, so links from chat, Home, Tasks and notifications work as before: Automation opens Phone
and automation at its switch, on-device models opens Models and network at its row. Back returns to where the link was. A link
is written with the pages' titles ("Settings → Models and network → Network"), which `SettingsIndexTest` compares in the five
languages; the names from before 2026-12-30 ("Settings → Network"), which saved chats still say, open the same pages.

## What search knows

`Setting` lists every setting with its page. A setting's title and description are the same string resources its row shows, so
the two can't differ. Each also has a line of everyday words in the five languages (`settings_find_…`): "dark mode" for
Theme, "fingerprint" for Lock Locus. A setting this copy doesn't have isn't found (`settingsNotHere`): beta versions where a store
or F-Droid updates Locus, the language before Android 13. Added to those, from what's on the phone: the pages, the integrations, the tool groups,
the helper prompts, and the user's own providers and machines by name. Never a key, a password or a login.

**It can't go stale.** `SettingsIndexTest` reads the pages' source and fails when

- a row, a switch, a choice, a text field or a heading has a title that isn't in `Setting` (or in the test's list of what isn't
  a setting, with why). `RowTitles` finds the title wherever it stands in the call, each text of one that depends on something,
  on every page including the on-device models' own,
- a `Setting` is on no page, or its row has another title,
- a language has no everyday words for it, or its own title doesn't find it among the first five.

A new setting takes a line in `Setting`, its words in five languages, and `Modifier.setting(Setting.X)` on its row.

## How it finds

`SettingsSearch` compares in memory, on the phone. Nothing is sent and nothing about a search is stored; the text is kept only
while Settings is open, so back from a hit returns to what was found.

- Case, accents and Arabic's spelling variants (ة and ه, ى and ي, the article) don't matter. Chinese matches by characters.
- Every word has to fit: the title counts most, then the everyday words, the page, the description. A word most settings have
  counts less. When nothing has every word, the closest are shown.
- A word that fits nothing may have a slip: one letter from four letters on, two from eight.

A hit shows its title and its page. Where the name alone could be taken for something else it says what it is too
(`explained`): "Telegram" under Integrations is the user's own bot, "Telegram channel" on About is Locus's news.

## Where a hit leads

The page opens, scrolls to the row and marks it for two seconds; TalkBack reads the row. With Remove animations the mark is
there at once and goes at once. That happens once: turning the phone afterwards doesn't repeat it, and turning it before
doesn't lose it. A page that still loads (Storage measures first) is waited for however long it takes, a row that comes after
its page up to five seconds, and a finger on the list ends it.
A setting inside a form (an API key) leads to the row that opens the form.

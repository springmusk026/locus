# Localisation

Status: shipped in main 2026-11-10. Every module's own UI text is in resources and translated into es, pt (Brazilian), zh-Hans and ar; `MissingTranslation` and `ExtraTranslation` are lint errors. Not yet tried on the phone or by native speakers. What is still English is listed under [Still English](#still-english). Code: `AppLocale` and `UiText` (core/designsystem), `LanguageSettings.kt` (feature/settings), `HardcodedTextGuardTest` (core/designsystem), `tools/i18n_check.py`, `androidResources` in `app/build.gradle.kts`, `lint.xml`.

Locus ships in English, Spanish, Portuguese (Brazil), Simplified Chinese and Arabic. The user picks a language for Locus alone in Settings → Appearance and language, or in App info → Language on Android 13 and later.

## Languages and folders

| Language | Tag | Folder |
|---|---|---|
| English (default) | `en-US` | `values` |
| Spanish | `es` | `values-es` |
| Portuguese (Brazil) | `pt` | `values-pt` |
| Simplified Chinese | `zh-Hans` | `values-b+zh+Hans` |
| Arabic | `ar` | `values-ar` |

- `values-pt` holds Brazilian Portuguese. Most Portuguese speakers are Brazilian, and a phone set to `pt-PT` falls back to `values-pt` too, so one folder serves both. If European Portuguese ever gets its own text, it goes in `values-pt-rPT`, and `values-pt` stays Brazilian.
- `values-b+zh+Hans` is the BCP 47 form. It matches a phone set to Chinese (China), Singapore or any other Simplified Chinese locale, because Android works out the script from the region. Traditional Chinese (`zh-TW`, `zh-HK`) isn't offered and gets English.
- `app/src/main/res/resources.properties` says `values` is `en-US`. AGP builds the LocaleConfig Android 13+ shows in App info from the folders (`generateLocaleConfig = true`), and `localeFilters` keeps it, and the APK, to these five. Libraries ship dozens of languages, and Android would otherwise offer a language whose screens are English.
- Debug builds turn on the pseudo-locales (`isPseudoLocalesEnabled`): English (XA) stretches and accents every resource string, and Arabic (XB) mirrors the layout. Text that stays plain English in en-XA is still hardcoded.

## The per-app language

Android's own per-app language, through `AppLocale` (core/designsystem), which calls `LocaleManager.applicationLocales` ([official guide](https://developer.android.com/guide/topics/resources/app-languages)). It needs Android 13 (API 33):

- Android stores the choice, keeps it in sync with App info → Language, backs it up, and recreates the activities in it. Compose recomposes and `stringResource` resolves in the new language.
- Below API 33 Locus follows the phone's language and Settings doesn't show the Language row. The guide's only way to choose a language there is AppCompat (`AppCompatDelegate` with an `AppCompatActivity` and an AppCompat theme); Locus stays a Compose `ComponentActivity` app with its platform theme, so it doesn't use it.
- With `generateLocaleConfig`, Android 13+ also lists Locus under Settings → System → Languages → App languages, picker or not.

Changing the language recreates the open screens. Settings → Appearance and language → Language lists "Same as phone" (an empty locale list) and the five languages, each named in its own language and never translated, so someone who picked the wrong one can find theirs.

## Strings

- **One `strings.xml` per module**, in that module's `src/main/res/values`, beside the code that shows it. A key is `<module>_<screen>_<element>`: `settings_language_title`, `chat_composer_send`. Text two or more modules share is `common_*` in core/designsystem (`common_cancel`, `common_retry`).
- **Composables** read `stringResource(R.string.…)` and `pluralStringResource(R.plurals.…, count, count)`.
- **Text made outside a composable** (a view model's message, a use case's error) is a `UiText`: `UiText.Res(R.string.backup_saved, size)`, `UiText.Plural(R.plurals.tasks_scheduled, n)`, or `UiText.Plain(serverMessage)` for text that isn't ours. The screen calls `asString()`; a `UiText` argument resolves first. A `UiText.Plural` with no arguments passes its count.
- **Plurals** have every CLDR category the language uses: `one` and `other` in English; `one`, `many` and `other` in Spanish and Portuguese (`many` is for large round numbers such as 1 000 000); `other` only in Chinese; `zero`, `one`, `two`, `few`, `many` and `other` in Arabic. Never build a plural from `if (n == 1)`.
- **Arguments are positional**: `%1$s`, `%2$d`. Translators reorder them; a bare `%s` can't move.
- **Escaping**: `\'` or a string in double quotes for an apostrophe, `\"` for a quote, `\n` for a line break, `%%` for a percent sign in a formatted string, `&lt;` and `&amp;` for XML. `…` is one character (`&#8230;` or the character itself), not three dots.
- **`translatable="false"`** for anything that isn't words: the brand (Locus), product and provider names, URLs, commands, file names, model ids, units Locus doesn't translate.
- **Language names** in the picker are written in their own language, not translated.
- **Text that names a Settings page** ("… in Settings → Battery & heat") passes that page to the link or button shown with it: `SettingsLinkIn(text, destination = SettingsDestination.Battery)`, `SettingsActionFor(text, destination = …)`, `hasSettingsAction(text, destination = …)`, `TaskBudgetEditor(…, costNoteDestination = …)`. Without one they find the page by reading the English "Settings → …" in the text; only English messages from `core/agent`, `core/data` and other untranslated sources still rely on that. Translators don't need to keep the English wording, the word "Settings" or the arrow: the link opens the right page whatever the sentence says.

## What stays English

Anything the model reads or that is stored stays English, in every language:

- tool specs, tool results, system prompts and helper prompts: `core/agent`, `core/llm` and `core/model` text;
- logs, diagnostics and crash reports;
- persisted values: enum names, settings keys, file names Locus writes, workspace paths.

The model answers in the user's language when the user writes in it; the scaffolding around it doesn't change. If the prompts followed the app's language, switching it would also change every chat's cached prefix.

## Guardrails

- `HardcodedTextGuardTest` (core/designsystem) counts string literals handed to Compose text APIs (`Text("…")`, `text =`, `title =`, `subtitle =`, `label =`, `summary =`, `contentDescription =`, `placeholder =`, `LocusChip("…")`, `SectionLabel("…")`, `feedback.show("…")`, `showSnackbar("…")`) per module in app, every feature and core/designsystem, ui, browser, markdown and terminal. A module may not go above its line in `core/designsystem/hardcoded-text-baseline.properties`. When it goes down, the test says so; lower the line with `LOCUS_HARDCODED_TEXT_UPDATE=1 ./gradlew :core:designsystem:testDebugUnitTest --tests '*HardcodedTextGuardTest*'`. The heuristic is a line-level pattern: it misses literals in an `if`, and counts a few that are fine. It only has to be stable. core/designsystem's 57 are all in its catalogue previews and sample data (`*Preview` composables, `Arrangements.kt`, `Previews.kt`) or Compose animation labels (`label = "press"`), which no one reads.
- Lint: `MissingTranslation` and `ExtraTranslation` are errors (`lint.xml`): a new English string needs its es, pt, zh-Hans and ar translations (or `translatable="false"`) in the same PR, and a removed one goes from every language.
- `python3 tools/i18n_check.py` (`--strict` also fails on a module with English strings and no translations) compares every translation with English: keys, placeholders, plural categories, escaping. Run it with every strings change.

## Migration order

1. **Groundwork** (this): the per-app language, the picker, `UiText`, the guard, lint and this note.
2. **English extraction**, one module per PR: the module's literals move to its `strings.xml` with the keys above, and its baseline line goes down. The English text doesn't change, so the module's screenshots render the same.
3. **Translations**, one module per PR: `values-es`, `values-pt` and `values-b+zh+Hans` for that module, reviewed with the checklist below.
4. **Final PR** (2026-11-10): `MissingTranslation` and `ExtraTranslation` became errors and core/terminal got its three strings. The guard's baseline isn't zero: what is left is preview and sample data, animation labels and number formats, plus the text listed under [Still English](#still-english); each later move lowers it.

## Review checklist

- Every key has the same placeholders, by number and type, in every language.
- Every plural has all the categories its language uses (es and pt: `one`, `many`, `other`; zh: `other`; ar: all six).
- Nothing is cut off or squeezed in es and pt, which often run longer than English: render the module's screens in each language, at 200% font too. The language goes in front of the density qualifier: `tools/render-screens.sh` or `-Plocus.screenshots.dir=<dir> -Plocus.screenshots.density=es-xhdpi` (`pt-xhdpi`, `b+zh+Hans-xhdpi`, and `ar-ldrtl-xhdpi`, which also turns the layout around, sheets included) with `-Proborazzi.test.record=true`. The render guard writes cut-off titles to `build/reports/render-guard/findings.txt`. Screenshots that tap a button by its English label before capturing only render in English.
- Chinese wraps at any character, and buttons and chips with Chinese text keep their line breaks sensible: check the renders.
- `translatable="false"` is on brand names, URLs, commands and ids, and on nothing a person reads as a sentence.

## Right to left and digits

Arabic turns the layout around. Compose mirrors rows, `start`/`end` padding and `Modifier.offset` by itself; what follows is what it can't know. The one place for it is `TextDirections.kt` (core/designsystem), and `ContentDirection.kt` for Markdown (core/markdown).

**Text has one of three directions.**

- **Locus's own sentences** follow the layout. Nothing to do. Never give them `TextDirection.Content`: an Arabic sentence that starts with "Locus" would turn left to right.
- **What people and models write** follows its own first letter (#974): `LocusType.body` (messages, the message box, prose), `LocusType.source` (prompts and Markdown shown as source), and the Markdown styles (`byContent()`). In a row, `TextStyle.directedBy(text)` reads a title in its own direction and keeps it on the row's side; `ListRow`, `ExpandableRow`, `KeyValueRow`, `SupportingText`, `LocusChip` and `Banner` do that themselves; a plain `Text` with someone's words (a question's choice, a plan's step, a quote) has to. A note or a task shown in full is `NoteText` (core/ui), each paragraph on its own side.
- **Code, commands, paths, addresses, keys, the terminal and maths** read left to right everywhere: `LocusType.code` and `LocusType.path`, and `LeftToRight { … }` around a block that scrolls sideways or has columns (a code card, a diff line, the file, table and PDF viewers, the terminal and its key row). `InLayout(direction)` puts Locus's own words inside such a block back.

**Markdown** (`directed()`): a list, a quote, an alert and a table are each one block, laid out by their first letter outside code and links, so markers, the quote's bar and the first column are on the side the text starts. What is nested keeps the outer block's side. Inline code and bare addresses in a text with right-to-left letters are wrapped in Unicode isolates (`isolatingCode()`, U+2066 and U+2069), as the [W3C advises](https://www.w3.org/International/questions/qa-bidi-unicode-controls) for text without markup; quoting a selection drops them. A published page has `dir="auto"` on the same blocks and `dir="ltr"` on code; the PDF export aligns each paragraph by its first letter.

**A value inside one of Locus's sentences** needs isolating, or its signs and slashes jump to the other side: `Resources.leftToRight(text)` for a path or line counts ("+12 −3"), `Resources.isolated(text)` for words someone else wrote. Approval lines and tool steps do it for every value (`ApprovalLineText.asString`, `ToolLabelText.asString`). Money is "$0.25" and stays left to right (`moneyAmount`). All of them change nothing in the other languages. On approvals, a path, command or address is always left to right, an address made of several values (`name.workers.dev`, `host:/path`) is isolated as a whole in the Arabic string, and `directionShown` writes out invisible direction characters in every language.

**Fields for words** are `ProseField` (Fields.kt), or `TextArea` where a card is the field: a name, a prompt, a note, a rule for the agent. Each paragraph typed reads by its own first letter and starts at its own side, the cursor and the selection handles with it; an empty field, and one with only digits, keeps the screen's direction. The label, the placeholder, the icon and the line under it are Locus's and follow the screen. A key is a `PasswordField` and a browser address an `AddressField`, both left to right. Other fields for an address, a path, a command, a model's id or a number are Material's `OutlinedTextField`: with `textStyle = LocusType.code` they read left to right, with none they follow the screen, so give one that can hold signs or slashes `TextDirection.Ltr` and `directedBy`, as a workflow's address and path inputs do. The `raw-text-field` rule of the design guard counts them, so a new field for words can't be one by accident.

**Drawing and motion** don't mirror by themselves: `PageMotion` takes the layout direction, `BarChart` puts its first bar at the start, the working mark travels from start to end, and a chevron that opens something under it uses `disclosureTurn(open)`. In a custom `Layout`, use `placeRelative`, not `place`. Arrow characters don't turn either: `destinationPath` writes ← between Arabic names, and translations do the same ("الإعدادات ← النماذج"), except for the English menus of other products.

**Digits.** `"%d".format(n)`, `String.format` and `DateFormat` without a locale write ٠١٢ in Arabic. That is right for what is only shown. For everything else (a command, a file name, an address, JSON, a stored value, text the model reads, anything parsed again) pass `Locale.ROOT`, or `Locale.ENGLISH` for a date in words. A number people type can be in either digits: `asciiDigits()`, `withAsciiDigits()` and `withAsciiNumber()` (core/model `Digits.kt`) make it 0-9 where it comes in.

**To look at a screen right to left** before its words are translated, use the `ar-XB` pseudolocale in a debug build, or `CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl)` in a screenshot test (`ArabicScreenshots`).

## Text from the engine

The engine's modules make text the screens show: Linux's health checks, setup steps and Android's kill notice (core/linux, core/data), the self-test and Storage (core/data), the start-up notices, and the catalogues behind Settings → Integrations and Library (integrations, MCP and service templates, provider and email presets, connection checks). The model must keep reading exactly the English it always read, so the split is:

- **Text only the user reads moves into resources** of the module that makes it: `linux_*` in core/linux, `data_*` in core/data. Those modules can't use `UiText` (core/designsystem), so they return an `EngineText` (core/linux): the same idea, a resource id and its arguments, resolved when shown. Screens call `asString()` on it, or `toUiText()` for a view model's state (core/ui, and feature/workspace, which doesn't use core/ui). Enums carry a `@StringRes` (`LinuxFix.labelRes`, `SelfTestFix.labelRes`, `StorageArea.titleRes`, `LinuxPackage.noteRes`).
- **Text the model also reads keeps its English** where it is, and gets a display twin: `LinuxStatus.Installing.stepText` beside `step`, `LinuxStatus.Unavailable.reasonText` beside `reason`, `LinuxHealth.exitText` beside `exitDescription`, `AndroidKill.reasonText`/`fixText`/`fixLeadText` beside `REASON`/`FIX`/`FIX_LEAD`, and `LinuxHeatAdvice.messageText` beside `message`.
- **Catalogues keep their English fields** (a template's description is saved into the connector the model reads; a preset's name is saved as the provider's name), and core/ui maps each entry, by id or by its English label, to resources (`CatalogText.kt`, `ui_catalog_*`): `descriptionText`, `authSummaryText`, `labelText`, `noteText` and the like. Product names stay as they are.
- **Names that are words** are saved in English too, and shown translated: a provider preset's (`ProviderPreset.displayName`; a saved provider's name through `providerName`, keyed by the preset's English name, "On this phone" included) and an MCP template's ("Files", "Fetch", "Knowledge graph": `McpTemplate.displayName`, keyed by id). Insights (feature/analytics, which doesn't use core/ui) gets `providerName` from the app through `AnalyticsRoute(providerName = …)`; the chat's lines that name a provider (Home's ready line, the model sheet's rows, the plan-run question, the sent and failure sheets' titles, a provider's error) use it too. A connector added from a template shows its template's name (`Connector.displayName`) and a description Locus wrote ("MCP server at …", "Local MCP server: …", Home Assistant's two, a template's) in the app's language (`Connector.descriptionText`). A name or description the user or the agent wrote, or a provider the user renamed, shows as it is.
- **Errors the engine throws for the user** implement `EngineTextError` (core/linux): `text` is the `EngineText` the screen shows, and the exception's message stays the English, for logs and for the model when the same error reaches it. `EngineInputException` stands for a `require`, `EngineStateException` for a `check`; `ServiceSetupException`, `LinuxNotInstalledException`, `ChecksumException` and `ProbeException` carry their own. A screen shows `Throwable.userText(fallback)` (core/ui; feature/workspace uses `engineText()`): the error's words when it has them, else its message as it is (a server's or a library's), else the fallback. `LinuxStatus.Failed.text` keeps the words of the error that failed the install. core/agent can't use Android resources, so its errors the user reads (skill import from GitHub or a zip, MCP and ChatGPT sign-in with the browser redirect both share, the email setting `EmailConfig.parse` reads) carry an `AgentErrorText` instead: an `AgentErrorPhrase` (the English template, exactly the message as it was) and the error's own values. `SkillImportException`, `McpAuthException`, `ChatGptAuthException` and `EmailConfigException` implement `AgentTextError`, whose `text` is null for words that aren't Locus's own (the server's reason inside "Token request failed (400): …" stays a value, as it came); the message stays the English, which the model reads when the same error reaches a tool (`email_*` quotes the setting's problem, an MCP refresh failing mid-call). `Throwable.userText` words `AgentTextError` too, from core/ui's `ui_agent_error_*` (`AgentErrorTexts.kt`); a value that is itself an `AgentErrorText` ("corrupt archive") is worded first. Settings → Integrations → Email's "saved value can't be read" banner gets the same words through `SavedEmail.problemText`. A Library error that names a Settings page in English keeps its button in every language: `LibraryError.settings` reads the page from the English message. A refused server address (`ServiceAddress.check`, core/model, which the agent's provider draft reads in English) says why as data (`Checked.problem`, `Checked.scheme`); `errorText` and `warningText` (core/data) word it. Why a provider can't answer (`ProviderAccess.problem`) is a `ProviderProblem`: `english` for the run, the model and Diagnostics, `text` for the chat (`RunNote.ProviderNotReady`), onboarding's model test and the self-test; the saved-keys messages it can be are worded by `VaultTexts`.
- **Tasks** (feature/tasks `TriggerWords.kt`): a task's run conditions are `TaskConditions.parts` (`TaskCondition`), what its trigger waits for is `TaskTrigger.summaryData` (`TriggerSummary`: how it starts and its filters, each with its values), the rate limit is the minutes, and why a test event didn't match is a `TriggerMismatch` (core/data, `TriggerRules.mismatchOf`, carried by `TriggerEngine.Outcome.mismatches` to `TaskEvent.TestSent.mismatch`). `TaskConditions.summary`, `TaskTrigger.summary`, `TriggerRules.gapLabel` and `TriggerRules.mismatch` stay the English for the model, the logs and another app's reply. A history row's title that Locus writes (`TriggerTitle`, core/model: "3 calendar entries", "Backup failed (+2 more)") is stored in English and worded with plurals when shown; a row an earlier version stored ("3 calendar entrys") reads the same way, and an event's own title shows as it is. `TaskWordsTest` checks every English string against the core's English.
- **The skill review** (feature/library `SkillReviewWords.kt`): `SkillReview` carries the manifest's capability ids, hosts and packages (`capabilityIds`, `hosts`, `dependencyIds`, `unpinned`) and its warnings as `SkillNote`s; `SkillManifestDiff.changes()` is what an update changes as `SkillChange`s. Library words them from `library_skill_*`; `SkillScope.describe`, `describeHost`, `SkillReview`'s English lists and `SkillManifestDiff.lines()` are unchanged. `SkillReviewWordsTest` compares every tool group, host form, package manager, note and change with the English.
- **On-device models**: a catalogue model's description is worded by id (`OnDeviceModel.descriptionText`, core/ui `OnDeviceTexts.kt`, `ui_ondevice_*`), the memory warning is `MemoryGate.warningOf` (`RamWarning`), worded with the number the language's way (7,5 GB); `MemoryGate.warning` stays the English for logs and load errors. Hugging Face's own errors (`HfError` rate limit, gated, not found, HTTP, unreadable answer) are worded by type in Settings → Models (`Problem.of`).
- **Stored chat titles**: "New chat", "Untitled chat" and a scheduled or event run's "Scheduled: " / "Event: " prefix stay stored in English, since code matches on them (`StoredChatTitles`, core/designsystem); `chatTitleText` / `shownChatTitle` word them when shown (chats list, the chat's title, projects, coding agents, Library's and Learning's "From the chat …", Needs you, Activity, Insights). The task's title and the run's date after the prefix stay as stored.
- **Sharing into Locus and the address bar**: a shared file that isn't imported says why through `SharedImportException.text` (`data_share_*`), and the draft's "Shared files (in the workspace): …" is the app's string. The browser's address bar refuses another scheme as data (`AddressRefusal`, `AddressRefusedException`); its message stays `AddressInput.ONLY_WEB`.
- **Provider names**: `providerName` also words a saved provider's name in Settings' hub summaries, the privacy map's model and helper rows, onboarding's last step and the chat's send warning.
- **Stored English notices** ("Locus couldn't unlock your saved keys…") stay stored in English; `StorageNotices.text` shows the known ones in the app's language, and an unknown one (from an older version) as stored.
- **Sizes** (`LinuxHealth.bytesText`) keep their units and write the number the language's way (1,5 KB); `LinuxHealth.bytes` stays the English form for logs and tests.

Tests: `AgentErrorTextsTest` (core/ui) renders every `AgentErrorPhrase` in English and compares it with the phrase's English, word for word, checks each language keeps the values, and that the exceptions' messages are what core/agent wrote before; core/linux and core/data check which resource and arguments each case gets; `LinuxEngineTextTest` and `TerminalTextTest` (feature/workspace), `EngineTextTest` (feature/settings), `CatalogTextTest` and `CatalogNamesTest` (core/ui) and core/data's `EngineEnglishTest` and `EngineErrorsEnglishTest` render them in English and compare with the English the code wrote before, word for word, and fail when a catalogue entry has no resource.

## Approval lines

A tool that asks before it acts says what the call would do in one English line, `Tool.describe`, which the audit log, the safety reviewer, notifications and Telegram keep. Those tools define it from data, `Tool.describeText` (`ApprovalLineText`: an `ApprovalPhrase` and the call's own values, core/model), so `describe` is that line's English by construction. `ApprovalRequest.summaryText` (and `ReviewerBlock.summaryText`) carries it to the screen, and `localizedApprovalSummary` (core/designsystem `ApprovalLines.kt`) words it from `designsystem_approval_*`: the approval card, its Details sheet and Deny-with-a-reason sheet, the reviewer's blocked chips and voice mode. The values (paths, commands, hosts, addresses, subjects) are put in as they are; a line Locus writes inside a line ("(no subject)", "all changes") is a line too. The card words only a summary that starts with the line's English, and keeps what follows it (why it asks), so it never shows something other than what was asked. A plural whose English says the plural for one too ("Edit a.kt (1 changes)") keeps the audit log's English, and is translated properly. Tests: each tool module's describe tests (`ApprovalLinesTest` in core/agent, core/data's device tools, core/model's `ApprovalLineTest` for core/browser and core/linux, whose tools can't be built in a unit test) pin the English the tools said before; `ApprovalLinesResourcesTest` checks every phrase's English string against it and that every language keeps the values.

Why a card asks, the lines after the call's own, are data too where Locus writes them: taint's reasons (`Taint.reasonText`, `typingText`, with "a, b, c and 2 more" as a phrase of its own) and a tool's own reason (`Tool.mustConfirmText`, whose English is `mustConfirm`'s: the connector operations, connected folders, email, deploys, DNS, Supabase, the calendar's guests and deletes, the browser's long address and uploads). `ApprovalRequest.reasonTexts` carries them, and `localizedApprovalSummary(…, reasons)` words each line of the summary that is one of them; any other line (the disclosure check, a skill's or workflow's scope, a held-back rule, the browser's sensitive-action checks) shows as it is. The calendar tools' field rows (`Tool.preview`) carry their label, and the words Locus writes as a value ("(no title)", "(cleared)", "Every occurrence (…)", "10 min before"), as `ApprovalPreview.Row.labelText` / `valueText`; the call's own values, the event's time and its repeat rule stay as the tool wrote them. These are `REASON_*` and `ROW_*` phrases, so `ApprovalLinesResourcesTest` checks them with the rest.

Settings → Permissions → Remembered names a rule with the tool step's words in the app's language (`localizedToolLabel`), and the words Locus puts into them ("files in", "any machine") from resources; the rule's own value stays as it is.

## Voice mode

Voice mode's own words, what it says and shows (prompts, pauses, errors, the recognizer's name and notes, "Code block." for read-aloud), are `VoiceWords` and `SpeechWords` (feature/chat): the defaults are the English the session tests compare, and `voiceWords` / `speechWords` build them from the module's strings (`VoiceWordsTest` checks the English strings say exactly the defaults). The model's own words (replies, `ask_user` questions, provider errors) are said as they came. Approvals by voice are answered in the app's language and in English: `chat_voice_answer_*` lists the words, which match without accents (si, nao), in Arabic without vowel marks, hamzas or the difference between ة and ه or ى and ي, and in Chinese wherever they are in what was heard; a negation still wins over a yes ("no permitir", "不允许", "غير موافق"), and the confirm step still needs a confirm word. The voice speaks the app's language when the phone's text-to-speech engine has it. The recognizer listens in its own language unless Settings → Voice → Language to listen for says the same as Locus ([voice mode](voice-mode.md#the-language-it-listens-in)).

## Notifications

Every notification Locus posts is worded when it is posted, from the strings of the module that posts it: `data_notif_*` in core/data (the agent's status and its Live Update chip, approvals, questions, Deny / Allow / Stop / Continue / Reply, tap to continue, finished research, scheduled task results, reminders, Telegram remote mode, app updates), `ondevice_*` in core/ondevice (model downloads), and the `data_linux_notification_*`, `data_needs_you_*`, `data_lock_*` and `data_reminder_*` strings that were there before.

- **Which language**: the posting `Service`, `Worker` or receiver resolves its strings through its own `Context`. On Android 13+ the per-app language is a configuration change for the whole app ([`LocaleManager.setApplicationLocales`](https://developer.android.com/reference/android/app/LocaleManager#setApplicationLocales(android.os.LocaleList)): "Changes to app locales will result in a configuration change … being applied to the calling application"), so the application context and every service's resources follow it, not only the activities. Below 13 they follow the phone, like the rest of Locus.
- **Channels**: names and descriptions are strings too, and each channel is created again before Locus posts to it, which renames an existing channel in Android's settings (its id, importance and the user's settings for it stay). A channel shows its new name after the next notification on it once the language changes. Channel ids never change.
- **As data**: what the agent's status says is typed (`AgentStatus`: `StatusSays`, helpers, the chip's step) and becomes `EngineText`; titles that core/data hands to a poster (`TaskWorker`, `postTapToContinue`, `postRunFinished`) are `EngineText` too. Tests render them in English with `EnglishResources` and compare with the English the code wrote before, word for word (`AgentStatusTest`, `NotificationEnglishTest`).
- **Phrases the chat owns**: a tool's activity ("Running a command"), what a call would do ("Run `ls`") and the budget sentence live in core/designsystem and feature/chat, which core/data doesn't depend on. The app hands them over as `NotificationPhrases` (`AppNotificationPhrases`), so the notification says exactly what the chat says. `NotificationWordsTest` (app, Robolectric) checks that in English they are the core's words and that Spanish follows the language.
- **Live Update chips** are 7 characters at most in every language, or Android cuts them off; "Step N" falls back to the Working chip where it would be longer (`data_notif_chip_*`, checked per language in `NotificationWordsTest`).
- **Times** in notifications (a reminder's due time) come from a skeleton in the app's language and the phone's 12/24-hour setting, as in [Formats](#formats).
- **Stays as it is**: what isn't Locus's own words. The model's answer and the question it asks, the task's and helper's names, a scheduled run's summary as recorded (Tasks shows the same, and it is a persisted run detail) with its receipt line, an approval's summary (the tool's `describe()` text, which the audit log keeps in English), and Needs you's lines, which are made of those. Privacy doesn't change with the language: the same lines are hidden with Lock Locus on and for locked chats.
- **Reach-me channels** (ntfy, Telegram, Gotify, Matrix, a webhook) get the scheduled task's title and summary in English: they are messages to other services, not Android notifications.

## Formats

Dates, times and money follow the app's language, never a fixed pattern (core/designsystem `LocaleFormats.kt`):

- **Dates and times** come from a skeleton (`DateSkeleton`: `TIME`, `WEEKDAY_DAY_MONTH_TIME`, `DAY_MONTH`, `MONTH_YEAR`…) through `formatDateTime`, which asks Android for the language's best pattern (`DateFormat.getBestDateTimePattern`): "Tue 10 Nov, 09:00", "mar, 10 nov, 9:00", "11月10日周二 09:00". The `Context` and composable forms follow the phone's 12/24-hour setting (`DateFormat.is24HourFormat`); a `Resources`-only caller (a provider's reset time) gets the language's own hour.
- **Money** is US dollars (models.dev prices) written the language's way: `usdAmount` ("$1.24", "1,24 US$", "US$ 1,24"), `usdText` (the core's `RunBudget.usd`) and `usdEstimate` (the core's `HelperSpend.costLabel`: "≈$0.04", "<$0.01", "+" for a floor). Only the shown text changes: stored costs and what the model reads stay in the core's English.
- **Download progress**: a GGUF download's amount, speed and time left ("0,8 / 1,9 GB", "quedan 4 min") in Settings → Models and in its notification both come from `GgufDownloadText`'s resources forms (`amount(resources, …)`, `rate(resources, …)`, `progress(resources, …)`); the English forms are what both wrote before.
- **Exports**: Share chat (Markdown and PDF) is written in the app's language (`ExportWords`, built by `exportWords` in `ShareChat.kt` from the same strings the chat, the receipt sheet and the published page use); its file name keeps an ISO date. `ExportWords()` is the English the tests compare.
- **Clipboard labels** are string resources too.

- **Times inside a sentence** ("checked 5 minutes ago") use `relativeTimeInSentence`: only the first letter of a relative phrase is lowercased, the language's way (`lowercaseFirst`), and a date from a week away keeps its capitals ("checked Nov 3").
- **Sentences one after the other** go through `joinSentences` (core/designsystem, `common_sentence_join`): a space in every language but Chinese, which has none. Only for translated sentences; English for the model is joined where core writes it.
- **Words in a list** (days, checks, sources) go through `Resources.wordList` (core/designsystem): "، " in Arabic, "、" in Chinese, ", " elsewhere. File and package names keep ", ".
- **Lists on screen** sorted by name (Workspace's files, saved logins, the privacy map's services, Automation's apps, workflows) use `displayOrder` / `sortedForDisplay` (`java.text.Collator` for the locale): "Árbol.md" sorts with the A's. Orders the model reads or that are stored keep their own.
- **Decimal numbers typed in** accept a decimal comma ("0,7") as well as a point: a coding agent's question form (`numberValue`), like the service templates.
- **Right to left**: icons that point along the reading direction (`LocusIcons.Back`, `ChevronRight`, `ChevronLeft`, `Restore`, `Skip`, `OpenExternal`, `Speaker`) are `autoMirror`; a chevron turned to point up or down is `LocusIcons.Disclosure`, which never mirrors. Scroll-edge fades follow `LayoutDirection`, and the browser's element-pick outline is placed with `absoluteOffset`, since the WebView's page doesn't mirror.

The design guard's `fixed-format` rule counts `ofPattern(`, `SimpleDateFormat("…` and `"$%` in feature modules and core/ui. A machine format there (a file name) says so with `// design-exception: <reason>`. Still fixed on purpose: the core's text for the model and logs (`Reminders`, `CalendarWriteTools`, `DeviceIntegrationTools`, `ChatGptErrors`, `Email`), file-name stamps (`SavedOutput`, `BrowserTools`) and compact token counts (`RunBudget.compactTokens`).

## Still English

- **Engine errors not yet worded** show their English message as they are: the connected-folder layer's messages (written for the agent; Workspace only swaps its advice for the Reconnect button), SSH, site logins, imported certificates and backups (shown by Settings), side questions (shown by the chat), and two Library guards the forms already prevent ("… needs a personal access token", "Paste the API key": the key's label is the catalogue's English). A server's or library's own words inside a worded error (an OAuth server's `error_description`, a zip library's reason, GitHub's message) stay as they came.
- **Tasks' history details**: why a stored event was skipped or didn't match ("It doesn't mention “…”.", "At most one run every 15 minutes; …", "The task is paused.") is stored with the row in English and shows as stored.
- **On-device downloads**: `DownloadException`'s messages (a stopped download, storage, checksums, a refused address, "No connection to …", which also reaches Hugging Face's offline error), GGUF catalogue descriptions and the GGUF memory warning (`GgufMemory.warning`) are core/ondevice's English. Onboarding's key check names a saved provider as saved ("… rejected the key").
- **Provider names in the project list**: a project's row ("Custom · gpt-5") is made in its view model as plain text, so a preset name there shows as saved.
- **What the chat shows while the agent works has that split**: core keeps writing the English (for the model, logs and Diagnostics) and hands the same text over as data, which the app words from its strings. Tool steps and activity lines: `toolLabelText` / `toolActivityOf` (core/model, `ToolPhrase`, `ToolActivity`), worded by `localizedToolLabel` / `localizedToolActivity` (core/designsystem `ToolLabels.kt`). Provider errors: `LlmException.text` (`LlmErrorText`, core/llm); the run's overflow error, budget notices, progress lines and notices: `ContextOverflowText`, `BudgetReached` (core/agent), `RunNote` and `RunState.*Note` (core/data); receipts, budget figures, `RunFailure.advice` and on-device speeds from their data. All worded in feature/chat `RunTextUi.kt`, including the backups a failed run passed over ("Backup models skipped: …", `AgentLoop.BACKUPS_SKIPPED`), whose reasons are worded from the same `Need` strings as the model picker, and why an approved plan can't start on its model (`RunNote.PlanRunUnavailable.reasonText`). Tests check that every English string says exactly the core's English. What stays English there: the provider's own words inside a message, persisted run details (a receipt's stored reason), what the agent adds after a message, and a scheduled run's stored summary in its notification (see [Notifications](#notifications)).
- **Approval cards, partly**: a tool that doesn't define its line as data (the ones that don't ask by default: reads, connectors' and MCP tools' own names, `fetch_url`'s method and address) shows its `describe()` as it is. Of why a card asks, these stay English: the disclosure check, a loaded skill's or a workflow's scope, a remembered rule held back, a call rebuilt from text, the browser's sensitive-action checks (button labels, sign-ins, payments, dialogs) and MCP tools' and Home Assistant's reasons. A calendar row's event time and repeat rule are the tool's English. A proposal in Needs you keeps the line, reasons and rows stored with it (in the database, in English), and a reviewer's blocked chip shows only the call's line.

## Native-speaker review

Translated by AI with a second review pass, not yet by native speakers. Worth a native look first:

- The approval buttons Allow, Deny, Always and Never in each language: they must be unambiguous.
- Spanish "Equipos" for SSH machines (it can read as "teams"); maybe "Máquinas" or "Servidores".
- Sentences that insert another string: a policy word into the project editor text, "helper"/"skill" into Library's changed-outside banners, verb phrases into workflow text. Gender and word order may not always agree in es and pt.
- Short chips at 200% font in es and pt ("Predeterminado", "Por revisar").
- Brazilian wording: "Saúde do Linux", "Status do Locus".
- Arabic, all of it: no native speaker has read it. First the voice words that answer an approval (`chat_voice_answer_*`: any word of refusal wins, and an unknown word is asked about again), then the warnings about outside content ("تشغيل غير موثوق"), the names of Android's own settings pages (written from general knowledge, not read off a phone in Arabic), and the plurals for two, which keep the number in brackets ("ملفان (2)").

## Glossary

One term per concept, reused across modules. New translations follow this table; change a row only together with every string that uses it.

| English | Español | Português | 简体中文 | العربية |
|---|---|---|---|---|
| workspace | espacio de trabajo | espaço de trabalho | 工作区 | مساحة العمل |
| task (scheduled) | tarea | tarefa | 任务 | مهمة |
| scheduled task | tarea programada | tarefa agendada | 定时任务 | مهمة مجدولة |
| schedule (verb) | programar | agendar | 设置定时 | جدولة |
| skill | habilidad | habilidade | 技能 | مهارة |
| memory | memoria | memória | 记忆 | الذاكرة |
| connector | conector | conector | 连接器 | موصل |
| helper (sub-agent) | ayudante | ajudante | 助手 | مساعد فرعي |
| agent | agente | agente | 智能体 | الوكيل |
| workflow | flujo de trabajo | fluxo de trabalho | 工作流 | سير عمل |
| provider | proveedor | provedor | 提供商 | مزوّد |
| model | modelo | modelo | 模型 | نموذج |
| chat | chat | chat | 对话 | محادثة |
| run (noun) / run (verb) | ejecución / ejecutar | execução / executar | 运行 | تشغيل / تشغيل |
| action (a tool call) | acción | ação | 操作 | إجراء |
| tool | herramienta | ferramenta | 工具 | أداة |
| approval / approve | aprobación / aprobar | aprovação / aprovar | 批准 | موافقة / الموافقة |
| allow | permitir | permitir | 允许 | سماح |
| deny | rechazar | negar | 拒绝 | رفض |
| reject (a draft) | rechazar | rejeitar | 驳回 | رفض |
| dismiss | descartar | dispensar | 忽略 | إغلاق / تجاهل |
| reviewer (safety) | revisor | revisor | 审查器 | مراجع السلامة |
| trash | papelera | lixeira | 回收站 | سلة المهملات |
| delete | eliminar | excluir | 删除 | حذف |
| remove | quitar | remover | 移除 | إزالة |
| save | guardar | salvar | 保存 | حفظ |
| settings | ajustes | configurações | 设置 | الإعدادات |
| sign in / login (saved) | iniciar sesión / inicio de sesión | entrar / login | 登录 | تسجيل الدخول / بيانات الدخول المحفوظة |
| password | contraseña | senha | 密码 | كلمة المرور |
| key (API key) | clave | chave | 密钥 | مفتاح |
| token | token | token | 令牌 | رمز |
| phone | teléfono | telefone | 手机 | هاتف |
| file / folder | archivo / carpeta | arquivo / pasta | 文件 / 文件夹 | ملف / مجلد |
| tab (browser) | pestaña | aba | 标签页 | علامة تبويب |
| terminal | terminal | terminal | 终端 | الطرفية |
| package (apk) | paquete | pacote | 软件包 | حزمة |
| digest | resumen | resumo | 摘要 | الموجز |
| event (task trigger) | evento | evento | 事件 | حدث |
| quiet hours | horas de silencio | horário silencioso | 免打扰时段 | ساعات الهدوء |
| reminder | recordatorio | lembrete | 提醒 | تذكير |
| receipt (of a run) | recibo | recibo | 回执 | إيصال |
| command (shell) | comando | comando | 命令 | أمر |
| snapshot (of files) | instantánea | snapshot | 快照 | لقطة |
| failed | con error | com falha | 失败 | فشل |
| preview | vista previa | prévia | 预览 | معاينة |
| library | biblioteca | biblioteca | 资料库 | المكتبة |
| insights | estadísticas | estatísticas | 统计 | الإحصاءات |
| take over / hand back (browser) | tomar control / devolver | assumir / devolver | 接管 / 交还 | تولّي التحكم / إعادة التحكم |
| knowledge graph | grafo de conocimiento | grafo de conhecimento | 知识图谱 | الرسم المعرفي |
| custom (provider) | personalizado | personalizado | 自定义 | مخصّص |
| backup model | modelo de respaldo | modelo de reserva | 备用模型 | نموذج بديل |
| retire / switched off (a model) | retirar / desactivado | desativar / desativado | 停用 / 已停用 | إيقاف / متوقف |
| voice mode | modo de voz | modo de voz | 语音模式 | الوضع الصوتي |

Notes:

- Plurals in Spanish and Portuguese copy `other` into `many` where the noun needs no change ("1 000 000 acciones"); fix any `many` that needs "de" ("1 000 000 de acciones") when a string is next reviewed.
- Arabic: Modern Standard Arabic, short and plain. Buttons are verbal nouns (حفظ، حذف), not commands to a man or a woman. Names, commands, paths and units stay in Latin letters, without the article ال joined to them ("تطبيق Locus"). `commit` and `shell` stay in Latin letters. A path that starts with "/" inside a sentence sits between `\u2066` and `\u2069`, or its slash moves to the other side.
- Stepper chips and other tight spots may use a shorter word than the table (onboarding: "Espacio" / "Espaço" for the Workspace step).
- Phrases where English builds a sentence around another string (see the fragments listed in the translation PR) keep the English word order only where the target language allows it.

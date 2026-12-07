# UI audit, December 2026

A second pass over every screen, sheet and component after the [November audit](ui-audit-2026-11.md), whose 322 items are all closed. It checks the same things against [design-system.md](design-system.md): one primary action a screen, spacing and type from tokens, colour for meaning, the same component for the same job, every state (empty, loading, error, disabled), 48dp touch targets and content descriptions, WCAG AA text contrast, nothing cut or squeezed at 200% font on a 360dp phone, copy tone, one icon family, dark-mode balance and motion.

**How it was made.** `tools/render-screens.sh` ran every module's screenshot tests: 726 screens in five variants (360 and 411dp, light and dark, and 360dp light at 200% font), 3,656 images. They went to `renders-audit/before/<module>/<name>_<variant>.png` in the session scratchpad, never into git. The paths below are relative to `renders-audit/`; the after-images sit beside them under `after/`. Every 200%-font render was looked at on contact sheets; the dark and 411dp variants were spot-checked. The source was also grepped: hard-coded dp, sp, colours and alphas (none outside the documented design exceptions; the design guard holds them), icon buttons without a content description (none), clickables smaller than 48dp (three, below), and copy tone (no "Oops", "Please" or exclamation marks).

**What held up.** Tokens, colour and icons are consistent; the render guard's contrast and raw-identifier checks are clean apart from their baselined, documented entries; every list has its empty, loading and error state; dark mode is balanced (no pure-black surfaces, tones keep their meaning). What remains is almost all about the 200% font on a narrow phone: rows that put two things side by side with no way to wrap, so one of them is squeezed to a letter or a word a line.

**Format.** As in November: severity, what's wrong and the fix, the source file:line (on `fix/design-audit`), and the image. `[x]` marks a fixed issue.

- **High**: broken or unreadable. Text overlapping, a label broken a letter a line.
- **Medium**: clearly off the system. A touch target under 48dp, text squeezed or cut where it needn't be, prose in the wrong style, an exception shown as copy.
- **Low**: polish.

## High

- [x] High · Context and tokens sheet at 200%: "Tokens in" broke a letter a line and the cache note ("75% from cache") ran into the figure. The note sat between label and figure, and only the label could shrink. The note now goes under the label · `feature/chat/.../ChatScreen.kt:2597` (`TokenStat`) · before/feature-chat/sheet-tokens_360-light-font200.png → after/…
- [x] High · Activity, a run's footer at 200%: "View all" and "Open chat" in a plain `Row`, "Open chat" a letter a line. Now an `ActionRow`, which wraps · `feature/activity/.../ActivityScreen.kt:336` · before/feature-activity/activity-*_360-light-font200.png
- [x] High · Voice mode failures at 200%: "Speech settings" / "Allow in settings" beside "Try again" in a `Row`, "Try again" broken to "Try / agai / n". Now a centred `FlowRow` that wraps · `feature/chat/.../voice/VoiceModeScreen.kt:336` (`FailureActions`) · before/feature-chat/voice-*_360-light-font200.png

## Medium

Shared components (fixed once, in `core/designsystem`):

- [x] Medium · `LocusSheet` kept the header action beside a short subtitle at a large font, squeezing the subtitle to a word a line (Edit prompt, Telegram, Temporary chat, Research run, Undo the file, Add an MCP server, GitHub, Home Assistant). design-system.md already said the action moves under the title from 150%; the code only did so for a long subtitle. Now it also does at `isLargeFont()` · `core/designsystem/.../Components.kt:688` · before/feature-library/library-sheet-mcp-github_360-light-font200.png
- [x] Medium · `Banner` actions under the text sat in a `Row` that doesn't wrap: two buttons at 200% squeezed one ("Try / again" in chat-error-no-key). Now a `FlowRow` · `Components.kt:417` · before/feature-chat/chat-error-no-key_360-light-font200.png
- [x] Medium · `SectionLabel`'s action ("Edit", "See all") was a padded text about 28dp tall, under the 48dp touch target. It is now a 48dp box; the label's own top and bottom gaps shrink so the label stays put · `Components.kt:323` · every screen with a section action (home, Library, Settings → Models)

Screens:

- [x] Medium · Chat header, the context meter ("4%") was about 32dp tall to tap. Now at least 48dp · `feature/chat/.../ChatScreen.kt:2514` (`ContextMeter`)
- [x] Medium · Library → Memory, "From chat …" under a topic was a text link about 28dp tall. Now a 48dp target with the text centred · `feature/library/.../LibraryScreen.kt:329` (`MemoryOrigin`)
- [x] Medium · Activity timeline at 200%: the fixed 64dp time column cut "7:14" to "7:1…". The time and duration columns now grow with the font scale (to 2×) · `ActivityScreen.kt:396`
- [x] Medium · Home, a task result card at 200%: the title one line beside "4 hours ago", cut to "Morning …". It now uses `SideOrBelow` (time under the title when it doesn't fit beside) and the title may take two lines · `feature/chat/.../ConversationsScreen.kt:1049` (`TaskResultCard`) · before/feature-chat/home-*_360-light-font200.png
- [x] Medium · Chat after a rewind, "The later messages are on another branch" squeezed to a word a line beside "Show them" at 200%. Now `SideOrBelow`; the pending-summary card's Discard / Review are an `ActionRow` · `feature/chat/.../RewindUi.kt:284`, `:365` · before/feature-chat/rewind-summary-rows_360-light-font200.png
- [x] Medium · Analytics, the cost note under the spend figures (a sentence) was set in `LocusType.mono`. Mono is for figures and identifiers; the note now uses `LocusType.supporting` · `feature/analytics/.../AnalyticsScreen.kt:341`
- [x] Medium · Model browser offline: the banner title showed the exception, "Couldn't load the model list: Unable to resolve host "openrouter.ai"". A failure that never reached the provider (unknown host, refused, timed out, also when wrapped) now says "Couldn't reach the provider to load the model list."; other failures keep the provider's own reason · `core/data/.../repository/ModelDirectory.kt` (`isUnreachable`), `core/ui/.../ModelBrowser.kt:172` · before/core-ui/model-browser-failed_360-light.png, new render model-browser-failed-offline

## Low (not fixed here)

- Low · Onboarding's "Step 3 of 9" is set in mono; it is a count, not an identifier. `LocusType.supporting` would read calmer · `feature/onboarding`
- Low · `Segmented` at 200% falls back to scrolling with no hint that more options exist ("Memory · Skills · Connect…", "Check in · Balanced · In…"). A fade at the clipped edge would show it · `core/designsystem/.../Segmented`
- Low · Search placeholders are cut at 200% ("Search actions and chats", "Search this chat's actions"). A shorter placeholder ("Search") at a large font, or the hint as a label above · `feature/activity`
- Low · Onboarding → Connectors at 200%: the "Connected" chip beside each row is cut to "•Con…" · `feature/onboarding`
- Low · Workspace top bar at 200%: four actions leave the title as "Wor…". The actions could go into an overflow menu at a large font (a top-bar change, so a proposal) · `feature/workspace`
- Low · Scheduled tasks, the load error shows the database's own words ("database disk image is malformed") under "Couldn't load your tasks". Rare (a damaged local database) and there is a retry, but plain words would be better · `feature/tasks/.../TasksScreen.kt:207`
- Low · The changes card's mono meta line ("+42 −5 · 1 new file") wraps mid-figure at 200%.
- Low · Preview-only: the controls preview window is too short at 200% for `ContinueWithChatGptButton`, and the cards preview puts a dense `KeyValueRow` (no padding by design) straight in a card. The real screens are fine.

## For later (other branches in flight)

Found, but in files another branch is changing, so not touched here:

- Chat composer bar at 200%: the model chip and send area are clipped ("cla…", "(") · `ComposerBar.kt`
- Composer "More" sheet at 200%: one-line row titles cut ("Chat mode: F…", "Compare mo…"); `titleMaxLines = 2` would fix it · `LocusComposer.kt:407` (composer area)
- Text actions sheet: a provider failure shows raw text ("429: rate limit reached…") · `TextActionSheet.kt`
- `StatusLine` / `WrappingStatusLine`: when the line wraps to two lines the dot stays centred on the block instead of on the first line · StatusDot/StatusLine ("AI is working" indicators)

## Proposals (bigger than a fix)

- **A render-guard rule for squeezed text.** Every high finding here is one shape: at 200% font a word broken across lines with no hyphen, because a sibling took the width. The render guard already reads each text's layout for `cut-title`; a `split-word` rule (a line that ends and the next begins inside a word, at the 200% variant) would catch the next one automatically. It needs a pass to fix or baseline the identifiers that legitimately break (URLs, file paths in mono), so it isn't part of this change.
- **Top bars at a large font.** Screens with three or more top-bar actions (Workspace, a folder) should move all but the first into an overflow menu from 150%, as the chat header already moves its meters under the title.

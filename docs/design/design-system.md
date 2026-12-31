# Design system

Status: tokens and shared components built 2026-11-02 (WP-4a). Screens move over in the PRs listed under [Migration](#migration). Code: `core/designsystem`. Previews of every component, light and dark: `core/designsystem/.../Previews.kt` (open it in Android Studio's split view).

Locus should look like one deliberate thing: paper and ink neutrals, one moss accent, and colour only where it means a state. Everything a screen needs to look like that is in `core/designsystem`. A feature screen arranges these pieces. It doesn't invent sizes, colours or alphas.

## Rules for feature code

Do:

- Use the tokens: `Spacing`, `Radius`, `IconSize`, `Stroke`, `Emphasis`, `Motion`, `Sizes`.
- Take colours from `MaterialTheme.colorScheme`, `Locus.colors` or a `Tone` (`tone.color()`, `tone.container()`, `tone.onContainer()`).
- Ask `Locus.isDark` whether the theme is dark.
- Use the type roles in `LocusType`, and `SupportingText` for muted text.
- Use the shared component when one exists (the table below), even if a hand-made one looks a little closer to the mock-up. Change the shared one instead.
- Give every tappable thing a 48dp touch target (`Sizes.touchTarget`). Give every icon that isn't next to a label a content description.
- Handle each state: loading (`LoadingState`, `InlineSpinner`, `busy`), empty (`EmptyState`), error (`ErrorState` or a critical `Banner`), and disabled (`enabled = false`).

Don't:

- Write raw dp (`16.dp`) other than `0.dp`. If no token fits, the value is probably wrong. If it really is new, add a token here with a reason.
- Write colour literals (`Color(0xFF…)`) or named colours (`Color.White`) outside `core/designsystem`. The exceptions are content that isn't UI (PDF paper is white) and the composer's shadow.
- Write `copy(alpha = 0.N)`. Use an `Emphasis` level.
- Call `isSystemInDarkTheme()` or test `background.luminance() < 0.5f`. Both disagree with `LocusTheme(darkTheme = …)` as soon as there's an in-app theme setting.
- Use `AlertDialog`. Use `ConfirmSheet`, or `LocusSheet` for anything bigger.
- Put a sheet under a bare `if` or `?.let`. Use `SheetFor`, `SheetWhen` or `SheetPages` ([How a sheet comes and goes](#how-a-sheet-comes-and-goes)).
- Use `Toast` or a screen's own `SnackbarHost`. Use `Locus.feedback`.
- Write "go to Settings → X" as plain text. Use `SettingsLink` (or `DestinationLink` for somewhere else). A message from a lower layer may say "Settings → X" (`SettingsDestination` lists the pages); the screen that shows it adds `SettingsLinkIn` or `SettingsActionFor`.

## Rules

The design guard (`DesignGuardTest`, see [Guardrail](#guardrail)) enforces these in CI. Each is a count per file: a file may not go above its line in `core/designsystem/design-guard-baseline.txt`, and a new file must have none. The baseline only ever goes down.

| Rule | Flags | Use instead |
|---|---|---|
| `raw-dp` | `16.dp`, `12.sp` (anything but `0.dp`) | `Spacing`, `IconSize`, `Stroke`, `Sizes`, `Radius`; a `LocusType` role for text sizes |
| `alpha-literal` | `alpha = 0.6f` | an `Emphasis` level |
| `raw-colour`, `named-colour` | `Color(0xFF…)`, `Color.White` | `MaterialTheme.colorScheme`, `Locus.colors`, a `Tone`; `onPrimary` for an icon on the accent |
| `system-dark-check` | `isSystemInDarkTheme()`, `luminance() < 0.5` | `Locus.isDark` |
| `raw-shape` | `RoundedCornerShape(…)` | `MaterialTheme.shapes` (`small` chip, `medium` control, `large` card, `extraLarge` sheet) or `Radius.pill` |
| `material-dialog` | `AlertDialog` | `ConfirmSheet`, or `LocusSheet` for anything bigger |
| `material-switch` | a bare `Switch(` | `SwitchRow` |
| `control-own-handler` | `RadioButton(onClick = …)` or `Checkbox(onCheckedChange = …)` with a handler of its own | `RadioRow` / `CheckRow`, or `Modifier.radioChoice` / `checkChoice` on the row with `RowRadio` / `RowCheckbox` in it |
| `material-top-bar` | `TopAppBar`, `CenterAlignedTopAppBar` | `LocusTopBar` (with `subtitle` and `status`) |
| `material-feedback` | `Snackbar`, `SnackbarHost`, `Toast.makeText` | `Locus.feedback.show(…)` for transient messages, `Banner` for persistent ones |
| `material-progress` | `LinearProgressIndicator`, `CircularProgressIndicator` | `Meter` for progress; `InlineSpinner`, `LoadingState` or a `busy` flag for waiting |
| `material-chip` | `AssistChip`, `FilterChip`, `SuggestionChip`, `InputChip` | `LocusChip` (Status, Filter or Count) |
| `material-type` | every `MaterialTheme.typography` slot: title, body, label (`labelSmall` included, a size the scale doesn't have), headline and display | the `LocusType` role that says what the text is: `figure` or `heroFigure` for a number, `screenTitle` for a step's or card's big title, `chip` or `supporting` for a small label |
| `raw-secret-field` | `PasswordVisualTransformation()` | `PasswordField` (`compact = true` in a row) |
| `raw-text-field` | `OutlinedTextField`, `TextField`, `BasicTextField` | `ProseField` for words, `PasswordField` for a secret. A field for an address, a path, a command, an id or a number stays Material's and says so: `// design-exception: a server's address` on the line above. The baseline holds the ones that were there when the rule came |
| `state-colour-text` | `Text(…, color = Locus.colors.critical)` (or `caution`, `live`, `info`) | the on-container shade, `Locus.colors.onCriticalContainer` or `tone.onContainer()`: the raw state colours are under 4.5:1 as text in the light theme |
| `muted-text` | `color = …onSurfaceVariant` on a `Text`, `onSurfaceVariant.copy(alpha…)` | `SupportingText`; `Emphasis.muted` on `onSurface` for a faded icon |
| `system-monospace` | `FontFamily.Monospace`, `Typeface.MONOSPACE` | a mono `LocusType` role, or `CodeFont` ([Code](#code-codefont-codecolors)) |
| `markdown-default-type` | `markdownTypography()` with nothing given: its code is the system's monospace | `documentTypography()`, or `code` and `inlineCode` from `LocusType` |
| `fixed-format` (feature modules and core/ui) | `ofPattern(…)`, `SimpleDateFormat("…")`, `"$%.2f"` | `formatDateTime` with a `DateSkeleton`; `usdText`, `usdEstimate`, `usdAmount` (docs/design/localization.md, "Formats") |

A line that really needs the literal says why, on the line or the comment line above it:

```kotlin
val paper = Color.White // design-exception: PDF paper is white in both themes
```

A marker without a reason excuses nothing. Exceptions are for content that isn't UI (paper, a terminal's palette, a Glance widget that can't read the theme), not for a size the tokens don't have. If a size or component is missing, add it to `core/designsystem` with a preview and a row in this document, then use it.

Before opening a PR that touches UI: run `./gradlew :core:designsystem:testDebugUnitTest`. If it fails, fix the code, not the baseline. If your PR removes violations, lower the baseline (the test prints the entries that can go down) with:

```sh
LOCUS_DESIGN_GUARD_UPDATE=1 ./gradlew :core:designsystem:testDebugUnitTest --tests '*DesignGuardTest*'
```

## Tokens

The values come from what the code already used most (counts from the design audit, main code outside `core/designsystem`).

### Spacing (`Spacing`)

| Token | dp | Use |
|---|---|---|
| `xxs` | 2 | Between a title and the line under it. 2.dp was written out 21 times. |
| `xs` | 4 | Related lines in a group, icon to label in a chip |
| `sm` | 8 | Items in a row, a section label to its card |
| `md` | 12 | Inside a card, between cards, a row's vertical padding |
| `lg` | 16 | Screen edges, a row's horizontal padding |
| `xl` | 24 | Between sections, sheet edges |
| `xxl` | 32 | Around an empty or error state |

There is no 6, although it was used 19 times. Use `xs` or `sm`. `Insets.iconRow` is where a divider starts in a list of rows with a leading tile.

### Radius (`Radius`)

| Token | Value | Use |
|---|---|---|
| `chip` | 8dp | Small controls, a link's press shape |
| `control` | 12dp | Tiles, fields, a feedback message |
| `card` | 16dp | Cards (`LocusCard`, `CardGroup`) |
| `sheet` | 28dp | Sheets, the composer |
| `pill` | 50% (a `Shape`) | Chips, the segmented control, meters. It replaces the 13 copies of `RoundedCornerShape(50)`. |

### Icon sizes (`IconSize`)

| Token | dp | Use | Replaces |
|---|---|---|---|
| `small` | 16 | Inline with text, a chip's icon, a dense chevron | 16 (23 uses), 14 (8), 15 |
| `medium` | 20 | A row's trailing icon, `InlineSpinner` | 20 (13), 18 (22), 22 |
| `large` | 24 | Default `Icon` size, every `IconButton` | 24 |
| `tileSmall` | 28 | `AccentTile` in step and tool rows | 28, 32 (7) |
| `tile` | 36 | A list row's leading `IconTile`, a `ShapedIcon` at this size | 36 (8) |
| `hero` | 56 | The tile above an empty or error state | 44, 48, 56 |
| `dot` | 8 | A state dot (`StatusDot`) or a chart legend's dot | 8 |

### Stroke (`Stroke`)

| Token | dp | Use |
|---|---|---|
| `hairline` | 0.5 | Card edges, dividers, an unselected filter chip. 0.5.dp was written out 12 times. |
| `regular` | 1 | An outline that means something: selection, attention |
| `bold` | 2 | Spinners and progress rings |

### Emphasis (alpha) (`Emphasis`)

These replace the 20 ad hoc alphas, which ranged from 0.035 to 0.85.

| Token | Alpha | Use |
|---|---|---|
| `subtleFill` | 0.06 | A neutral fill behind an icon or a track (`onSurface` at this alpha). 0.035 to 0.06 all become this. |
| `hairline` | 0.08 | A divider drawn in a tone's colour |
| `neutralContainer` | 0.10 | The neutral tone's chip fill |
| `toneContainer` | 0.14 | A tone's container (`Tone.container()`) |
| `toneOutline` | 0.35 | A tone's outline on a card that needs attention |
| `series` | 0.4 | A chart's quieter series in the same hue as the main one (tokens in beside out), or neutral bars on `onSurface` |
| `disabled` | 0.38 | Content of a control that can't be used (Material's own value) |
| `muted` | 0.6 | De-emphasised content that must stay readable |

### Tones (`Tone`, `Locus.colors`)

| Tone | Means | Colour | Container | On container (text) |
|---|---|---|---|---|
| `Neutral` | Nothing in particular | `onSurfaceVariant` | at 0.10 | `onSurfaceVariant` |
| `Brand` | The accent: "Locus" or "your choice" | `primary` (moss) | at 0.14 | `primary` |
| `Live` | Running now, or done well (success) | `Locus.colors.live` | at 0.14 | `onLiveContainer` |
| `Caution` | Needs the user | `Locus.colors.caution` | at 0.14 | `onCautionContainer` |
| `Critical` | Went wrong | `Locus.colors.critical` | at 0.14 | `onCriticalContainer` |
| `Info` | Worth knowing, needs nothing | `Locus.colors.info` (the Files accent's blue, so it adds no new hue) | at 0.14 | `onInfoContainer` |

Text on a tone's container uses `tone.onContainer()`, never `tone.color()`. In the light theme the state colours fall under 4.5:1 on their own tint: live 3.3, caution 3.4, info 3.7 and critical 4.1. The on-container shades are a step deeper and reach 4.7 to 5.2. In the dark theme the state colours already pass (5.6 and up), so they're used as they are. `StatusPill` gets this fix for free, because it is now `LocusChip`.

### Dark mode

`LocusTheme(darkTheme)` decides, and everything reads it back as `Locus.isDark`. `Accent`, `LocusCard`'s glow, the file-type tile and the ChatGPT button now do this too, so the design system has no `isSystemInDarkTheme()` left apart from the theme's default argument. Six feature files still compute it themselves (the baseline lists them). They move over in their screens' migration PRs.

### Appearance (Settings → Appearance and language)

`LocusTheme(appearance)` takes the user's `AppearanceSettings` (core/model, stored in `AppSettings.appearance`, not sealed: it grants nothing; its "Start in the last chat" is in [app-start.md](app-start.md)). With no arguments it is Locus's own look, following the phone, which is what previews, screenshot tests and the Glance widget (`LocusLightColors`/`LocusDarkColors`, unchanged) use. The colour rules are plain functions in `LocusSchemes` (Appearance.kt), tested without a device.

- **Theme**: System (the default) follows the phone; Light and Dark override it. `ThemeMode.isDark(systemDark)` resolves it into `darkTheme`, so `Locus.isDark` is the in-app choice. MainActivity, ProcessTextActivity and AutomationActivity draw in `AppTheme` (app module), which collects the setting with the lifecycle and applies changes at once. Until the setting is read, a cold start draws a small copy of the theme from the last run, so it doesn't flash the wrong one ([app-start.md](app-start.md), "The theme"). MainActivity also re-runs `enableEdgeToEdge` and sets the window background whenever the theme turns light or dark, so the system bar icons follow Locus, not the phone. `LocusSheet` sets its own window's bar icons the same way.
- **Pure black** (off by default, dark theme only): background, surface, surfaceDim and surfaceContainerLowest become #000000, and the rest of the surfaceContainer ladder moves halfway to black, keeping its order and hue. Text, accent and state colours stay. Cards and hairlines are lifted a little (`PureBlackStatus`: 8% and 14% white) so they still show. ContrastTest runs every text check on pure black too.
- **Dynamic colour** (Material You, off by default, Android 12+; below that the switch shows disabled and says why): only the neutral surfaces (background, surface, surfaceVariant, surfaceDim/Bright, the surfaceContainer ladder), their on-colours, outline/outlineVariant and the primary family (primary, onPrimary, primaryContainer, onPrimaryContainer, inversePrimary, surfaceTint) come from the wallpaper. Error, tertiary (the "needs approval" amber), secondary and every `StatusColors` value (live, caution, critical, info and their on-container colours, cards, hairlines) stay Locus's, so a state never changes colour. Pure black applies on top.
- **Chat text size**: Small, Default, Large, Larger (0.9, 1, 1.15, 1.3; Default is today's size). `LocusTheme` provides it as `LocalTranscriptTextScale`; message text reads it with `style.inTranscript()`, on top of the phone's font scale. Only the transcript's messages use it: user bubbles (sent and queued) and replies' Markdown, including headings, lists and code blocks (inline code is in em, so it follows). Reasoning, tool rows, the composer and every other screen keep their sizes.

### Type roles (`LocusType`)

| Role | Style | Use |
|---|---|---|
| `barTitle` | titleLarge, bold | The title in a top bar, and a large page title once it folded into it |
| `screenTitle` | titleLarge | A sheet's title, a `StateHeader`'s, a large `SectionLabel`'s |
| `stateTitle` | titleMedium | An empty or error state's title |
| `cardTitle` | titleSmall | A card's or banner's title, a section label |
| `rowTitle` | bodyLarge | A list row's title |
| `body` | bodyLarge | Prose: the paragraphs of a message or a rendered document. `core/markdown`'s `documentTypography()` builds the Markdown renderer's whole scale from these roles (`compact = true` inside a card). |
| `rowSupporting` | bodyMedium | The line under a row's title, body text in cards |
| `supporting` | bodySmall | Notes, captions, help under a control |
| `label` | labelLarge | Buttons, links, a status line |
| `chip` | labelMedium | Chips |
| `mono` | `MonoCaption` | Times, sizes, ids |
| `path` | `MonoCaption`, left to right | Paths, addresses, one-line commands |
| `code` | `CodeTextStyle`, left to right | Code and command output |
| `source` | `CodeTextStyle`, by its own first letter | Prompts, templates and Markdown shown or typed as source |
| `figure` | titleLarge, mono | A figure in a row of figures on a card ("Requests 1.2k") |
| `heroFigure` | 40sp mono semibold | The one big number a screen is about (Insights' spend, or its tokens without prices) |

`SupportingText(text, style = LocusType.supporting)` is the muted pair, a supporting role in `onSurfaceVariant`. It replaces the 98 hand-written pairs: 42 bodySmall, 21 bodyMedium and 35 MonoCaption, each with onSurfaceVariant.

Which way text reads, and what mirrors in Arabic (`directedBy(text)`, `LeftToRight`, `layoutEnd()`, `disclosureTurn()`): [Right to left and digits](localization.md#right-to-left-and-digits).

### Code (`CodeFont`, `CodeColors`)

- **One fixed-width font, `CodeFont`.** Every mono role uses it, and so do the terminal, its keys and a chat's PDF. It is Android's own font read from its file (`/system/fonts/DroidSansMono.ttf`), not the system's `monospace`: on a Samsung phone whose user picked another font in the phone's settings, code asked for as `monospace` was seen in a proportional font (the phone most likely replaces `monospace` too; not confirmed). On other phones the two are the same font. A missing, damaged or proportional file leaves `monospace`. Letters the font lacks (Arabic, Chinese, emoji) come from the system's fonts, and bold is drawn from the regular weight, both as before. `CodeFont.family` is for Compose, `CodeFont.typeface` for a `Paint` or a `View`. Tests: `CodeFontTest`.
- **One set of code colours, `CodeColors`.** The Atom One colours, light and dark, with those that were too faint made darker (light) or lighter (dark) in the same hue: in the light theme all of them, comments the most, and in the dark theme keywords, comments and punctuation. Each reaches 4.5:1 on the page, a card, a sheet, a code block and a diff's tints (`ContrastTest`). What each piece of code is comes from core/markdown's scanner ([Architecture](../ARCHITECTURE.md), "Rich replies").

### Motion (`Motion`)

| Token | Value | Use |
|---|---|---|
| `spring()` | damping 0.86, stiffness 420 | Things that move: sliding selections, reordering |
| `quick()` / `QUICK_MS` | 220ms | Presses, toggles, small state changes |
| `standard()` / `STANDARD_MS` | 320ms | Content appearing: entrances, expanding rows |
| `slow()` / `SLOW_MS` | 600ms | A value filling: meters, rings |
| `STAGGER_MS` | 40ms | Between items that enter one after another |
| `PULSE_MS` | 1400ms | The live dot's halo, for something that is up (a service, a remote mode). It loops only while that lasts. |
| `sweep()` / `SWEEP_MS` | 1800ms, linear, restarts | One pass of the working sweep ([Working](#working-locus-is-doing-something)): the mark's core crossing its track and the light crossing the label. Linear, so the light reads as travelling. It loops only while the work runs. |

All but `sweep()` use `FastOutSlowInEasing`. Compose scales them by the system's animation speed, so "Remove animations" turns them off. A wait before an animation belongs in its spec (`delayMillis`), not in a `delay()`: the system's speed doesn't scale a `delay()`.

**An entrance plays once per visit.** `Modifier.entrance(order)` fades and lifts the first nine items of a screen in, one after another. That it has played is saved with the screen, so Back from a chat, a card scrolled out of a list and in again, and a rotation find the content simply there. With "Remove animations" it is there from the first frame, with no wait between items. Tests: `ReducedMotionTest`.

### Page motion (`PageMotion`)

Every spec takes the layout direction, so in Arabic pages come in from the left. Moving between pages uses `PageMotion.forward()` (the new page comes in from the end, a fifth of the width, over `Motion.standard()`) and `PageMotion.back()` (the page underneath comes in from the start while the one being left slides towards the edge, shrinks to `PEEK_SCALE` 0.9 and fades). The app's screens use them through Nav3's `transitionSpec`, `popTransitionSpec` and `predictivePopTransitionSpec` (`MainActivity`), so Android's predictive back gesture peeks at the screen underneath.

Pages inside one screen use the same two, and their back is predictive too: a `SeekableTransitionState` drives the `AnimatedContent`, and `PredictiveBackHandler` seeks it towards the page underneath as the finger moves, goes there on release and animates back on cancel (Settings' pages, Onboarding's steps, Workspace's files, trash and folders, Activity's view of one chat; [Nav3: animate destinations](https://developer.android.com/guide/navigation/navigation-3/animate-destinations)). `rememberPredictivePages(page, previous, onBack)` (PredictivePages.kt) is that handler and state for any page key, and `PredictivePages` the `AnimatedContent`, moving by each page's depth (`PageMotion.byDepth`). Settings, Workspace, Activity and Home (All chats is a page over it) use both, Onboarding the first. A page under others keeps its saved state (where its list was scrolled to, what was open), so back finds it as it was left; a page that was gone back from starts at its top when it's opened again (`PagesUnder`). A page shows the screen's live state only while it's the current one: the page underneath shows what back will show and a page animating out keeps what it last showed (`PageSnapshots`), so it never shows the next page's state (Workspace keeps three such snapshots, without a PDF's password; only the file on screen has it). In Workspace a file peeks at its folder and the trash at its folder; a folder peeks at its parent with the listing it had earlier in the session (the last 16 folders are kept), and back shows that listing at once while it's read again. A disconnected or reconnected connected folder's listings are dropped, and a restore from Trash drops them all. A parent not listed yet peeks a `LoadingState`, as does Activity's everything when the screen hasn't shown it (after a rotation). Activity's back is the screen's from the moment "View all in this chat" is tapped, though the page moves only once that chat's entries arrive (`enabled` without a page to peek at). If the page changes mid-gesture, the gesture stops seeking and a cancel leaves the new page. With Remove animations (`rememberReduceMotion()`) the gesture doesn't peek: letting go still goes back, cancelling leaves the page as it was. A screen whose back would leave it turns its handler off rather than calling `onBack` itself, so the app's predictive pop takes the gesture (Home without All chats, Settings at the hub or on a linked page, Onboarding's first step, Workspace at its top or on a file opened from elsewhere, Activity on the scope it opened on, the agent identity screen). `android:enableOnBackInvokedCallback="true"` in the manifest turns the system animations on for Android 13 to 15; from Android 16 they're on for apps targeting it.

### Sizes (`Sizes`)

`touchTarget` 48dp is the minimum for anything tappable. `row` 56dp is a `ListRow`'s minimum height. `readable` 320dp is the widest a paragraph gets in a centred state or info card (`EmptyState`, `ErrorState`, the file info card). `inlineScroll` 240dp is the tallest a list or preview gets inside a card or sheet before it scrolls on its own (the model suggestions under a field). `reportPreview` 320dp is the tallest the report sheet's preview of what's sent gets before it scrolls. `timelineTime` 64dp and `timelineDuration` 44dp are the time and duration columns of Activity's timeline rows, widened with the font scale up to 2×, so times and durations line up from row to row. `policySegmented` 156dp is the width of the compact Allow / Ask / Deny `Segmented` beside a tool's name. `contentMax` 840dp (Material's expanded breakpoint) is the widest a screen alone gets on a tablet or in landscape, centred beyond that, and the widest a chat's transcript and composer get in a wide chat pane; `mediumWidth` 600dp is Material's medium breakpoint, `twoPaneMinHeight` 480dp the shortest window that gets two panes (so a landscape phone doesn't), and `listPane` 360dp is home's list beside an open chat. `WidthClass` and `windowWidthClass()` sort a window by width, `twoPaneOf` and `windowTwoPane()` add the height; [adaptive-layout.md](adaptive-layout.md) has the layout for each.

`TerminalSizes` (beside `TerminalColors`) holds the interactive terminal's denser sizes: a tab name's maximum width, the extra keys' 40×44dp minimum, their 6dp `keyShape` and 14sp label. The extra-keys row is a keyboard, so its keys are smaller than the 48dp rule, as in Termux. `TerminalColors.keyLatched` is a latched Ctrl or Alt.

`WidgetSizes` holds the home-screen widgets' corner, padding, mark, text sizes and line heights. Glance draws with RemoteViews and can't read `LocusType` or `MaterialTheme.shapes`, so the widgets take their sizes from here and their colours from `LocusLightColors`/`LocusDarkColors`. `WidgetFill` is a `StateSurface`'s colour for them (`Waiting`, `Stopped`); the app's `WidgetParts.kt` has the surface, title and text all three share ([the look](android-bridge.md#the-look)).

## Look C parts

The joined look, chosen by the owner from pictures, 2026-12-30. Screens move to it one at a time; the parts in the third column stay until the last screen that uses them has moved. New and moved screens use these.

| Part | For | Replaces | Call |
|---|---|---|---|
| `StateSurface` + `StateHeader` | What the screen is about, filled with its state: a request, a failure, a result, the user's own choice | `LocusCard` with a glow or an outline, a coloured `Banner` | `StateSurface(Tone.Critical) { StateHeader(title, Tone.Critical, label = "Failed 20 min ago", icon = …) … }`. Several of one state join: `index`, `count` |
| `StateTile` | What runs or just finished, two side by side | `ShelfCard` on home | `StateTile(title, below, Tone.Live, onClick) { ShapedIcon(…) }`, with `height(IntrinsicSize.Max)` on the row and `fillMaxHeight()` on both: `below` may take two lines |
| `ShapedIcon` | An icon in one of Material's shapes | `IconTile` | `ShapedIcon(icon, tone = …, shape = IconShape.Clover, size = IconSize.shaped)` |
| `JoinedList`, `joinedItems`, `JoinedPiece` | Rows that belong together, 2dp apart | `CardGroup` with `GroupDivider`, `cardSegment` | `JoinedList { piece { ListRow(…, strong = true) } }`; in a lazy list `joinedItems(items, key) { … }` |
| `resultHeader` | How a finished job went, above its files | The run's summary card | `JoinedList { resultHeader("44 tests passed", "Done in 5m 12s"); piece { … } }` |
| `JoinedButtons` | Two answers to one question | An outlined and a filled button side by side, `LocusSplitButton` | `JoinedButtons(quiet = ButtonSpec("Deny", …), main = ButtonSpec("Allow", …))`; `stack = false` keeps both in one row at 200%; `ButtonSpec(tone = Tone.Critical)` makes the main one red for what deletes or can't be undone |
| `MainButton` | The main action, 56dp | A stretched `Button` | `MainButton(label, onClick, Modifier.fillMaxWidth())`; `tonal = true` when it's always there |
| `ChoiceRow` | One of two to four short choices | `Segmented` | `ChoiceRow("Theme", choices, selected, onSelect)`; `tone = Tone.Caution` on a request |
| `JoinedBar` | Home's doors; with `selected`, the tabs of one page (Library's kinds) | Home's five tiles, a row of tabs | `JoinedBar(listOf(JoinedDoor(label, icon, description, attention) { … }))`; tabs add `selected = 1, label = "Show"` |
| Large page title | An app page's name, which folds into the bar on scroll | `LocusTopBar` on the app's own pages | `LocusScreen(…, largeTitle = true)`, `LocusListScreen(…, largeTitle = true)` |
| `rememberSteadyListState` | A list whose rows change places by themselves (a task that starts to run) stays at its top, or keeps the other rows where they are | `rememberLazyListState` there, which follows the first row | `LocusListScreen(…, listState = rememberSteadyListState(keys))`, `keys` being the items' keys from the top |
| Large heading | The name of a joined list | The small `SectionLabel` | `SectionLabel(text, large = true)`, `LocusSection(…, large = true)`, `locusSection(…, large = true)` |

- **Colour is state.** Amber, red and green fill a surface only while that state is true, one filled surface per state and screen, and the surface says the state in words too. Everything else is a card, `secondaryContainer` (offers) or `primaryContainer` (the doors, the user's own choice).
- **Fills come from the theme** through `Tone.fill()`, never a literal. The state's colour is moved away from its text until that reads at 4.5:1, which only a wallpaper's colours can need. Text on a fill is `onSurface`, `onSurfaceVariant` or `Tone.onContainer()`; links and text buttons on amber, red and green are `primary`. `ContrastTest` checks every fill in light, dark and pure black, with Locus's own colours and four wallpapers'.
- **No card in a card.** What stands on a state surface is text, a `ChoiceRow` or buttons.
- **From 150% font** the header's icon goes, buttons stack with the main one first, a `ChoiceRow` becomes one row that opens and the doors become a list. The parts do this themselves. The page title keeps the bar's size there, and a window under 480dp tall keeps the small bar.
- **Material's shapes are experimental**, so only `ShapedIcon.kt` opts in to them (`DesignGuardTest`).
- Draw a screen in this look with `Variant.look`: the usual five and blue on pure black.
- **A module that has moved stays moved.** `DesignGuardTest`'s `old-look` rule finds a `CardGroup`, `GroupDivider`, `Segmented` or `ShelfCard` in the modules it lists. Moved so far: feature/tasks ([the task list](scheduled-runs.md#the-list)).

## Components

| Need | Use | Notes |
|---|---|---|
| A surface | `LocusCard` | A glow for the one card a screen is about, an outline for attention |
| A list in a card | `CardGroup` + `ListRow` + `GroupDivider` | `ListRow(enabled = false)` fades, can't be tapped, and TalkBack says it's disabled. `subtitleTone` colours a subtitle that is a state of its own ("has no key"). A `SectionLabel` above it starts its text `Spacing.lg` in, where the rows' content starts (it was 20dp, 4dp off). Leading icons: one per kind of thing, the same on every screen; on-device models use `LocusIcons.Chip` (LiteRT) and `LocusIcons.Layers` (a GGUF file, llama.cpp). A row that reports how something went leads with the outcome, not its kind: `Check` (done, `Tone.Live`), `Skip` (skipped on purpose, neutral), `Error` (failed, `Tone.Critical`) or an `InlineSpinner` in an `IconSize.tile` box (running), as in a task's trigger history. `Calendar` and `Sunrise` mark calendar entries and the morning digest. |
| A switch beside a row that does something else when tapped | `InlineSwitch` | A scheduled task's on/off next to a row that expands. `contentDescription` is required ("Run “Backup” on its schedule"). Use `SwitchRow` whenever the whole row can be the switch. |
| A setting that's on or off | `SwitchRow` | The whole row toggles (TalkBack: a switch). `busy` shows a spinner, `error` shows a red line under it, `enabled` |
| One option of a choice, or a yes/no tick | `RadioRow`, `CheckRow` | The whole row is the control: TalkBack reads it once, with its name, its role and whether it's selected or ticked. A custom row uses `Modifier.radioChoice(selected)` / `checkChoice(checked)` with `RowRadio` / `RowCheckbox` in it, which only draw the state (in the 48dp a tappable one takes, so text doesn't shift). Never give the radio button or checkbox a handler of its own: it becomes a second, unnamed stop (`control-own-handler`). `controlAtStart` puts the radio button where a leading tile goes. |
| A label and a value | `KeyValueRow` | Full row, or `dense` for receipts and details. `tone`, `mono`, `onClick` (with a chevron and a 48dp target). From 150% font a dense row puts its label over its value, so the label column never cuts a word. |
| A state or fact | `LocusChip` (Status) | Tone container with on-container text, an optional `dot` and `icon`. With `onClick` it's a small action. `StatusPill` is now this. |
| A filter option | `LocusChip(variant = Filter)` | Outlined when off, tinted with a check when on. TalkBack: a checkbox. An option that must be read whole passes `maxLines` and wraps, with card corners. `dotColor` puts a dot in what the chip is about (a tool `Accent`); the check replaces it when selected. |
| A row of filter options | `ChipRow` | One line that scrolls sideways when the chips don't fit, `Spacing.sm` apart, so a chip is never orphaned on a line of its own (at 200% font too). Under a `SectionLabel`, above the list it filters. |
| Chips under a row's title, or a sheet's facts | `ChipFlow` | Wraps onto more lines instead of overlapping or clipping, `Spacing.xs` apart both ways. Use it as a `ListRow`'s `meta`. |
| A main action with variations of it (`Allow \| ▾`) | `LocusSplitButton` + `SplitButtonItem` | Material 3's split button, built from its `Button` and `DropdownMenu`: a filled label button and a chevron 2dp apart, outer corners round, inner ones 4dp. The menu's items are `AnnotatedString`s (a command in `InlineCode`); picking one closes the menu, then runs it. With no items it's a plain filled button. Each half is a 48dp button; the chevron's `menuLabel` names it ("More ways to allow"), and TalkBack hears it collapsed or expanded with the expand or collapse action; Enter or Space on the chevron opens the menu, whose items are focusable; Escape or Back closes it. `enabled = false` greys both and the menu can't open; `expanded` hoists the menu's state. Stretched, the label takes the width. The approval card's answer. |
| A card's actions | `ActionRow` | End-aligned text buttons that wrap to a second line at large font sizes. Its padding lines the buttons' text up under a `ListRow`'s inside a `CardGroup`. |
| A download or copy in progress | `TransferProgress` | Under the `ListRow` that names it, in a `CardGroup`: a `Meter`, the status in mono and an `ActionRow` (Pause, Resume, Cancel). The status is two lines, amount over speed ("0.8 / 1.9 GB" over "4.2 MB/s · 3 min left"), in one unit (`GgufDownloadText.amount`), with no-break spaces so a figure never splits from its unit at 200% font. `start = Insets.iconRow` lines the meter and status up with the text of a row that has a tile. `announcement` goes to TalkBack through a polite live region; change it in steps (every 10 %), not every byte. |
| Code, a diagram or an embedded preview | `CodeSurface` | Soft fill, hairline edge, control radius. Quieter than a card: it's content, not a thing to act on. Chat code blocks, Mermaid, artifact previews and Workspace's Markdown fences share it. |
| Inline code in a chat reply | `InlineCodeChip` + core/markdown's `inlineCodeChips()` | A rounded chip (4dp corners) around the code's own glyphs, from the mono font's ascent to its descent plus 1dp, 2dp past each end, in `CodeSurface`'s fill; mono at 0.9× the sentence. The renderer's own background filled the whole line height, so a paragraph with several spans read as grey bars. A span that wraps gets a chip per line. |
| A name, a prompt, a note: words in a box | `ProseField` | An outlined field whose text reads in its own direction, each paragraph by its first letter, in every language of the app ([Right to left](localization.md#right-to-left-and-digits)). `label`, `placeholder` and `supportingText` are Locus's words and follow the screen. Fills the width; `textStyle = LocusType.source` for a prompt. A keyboard's Tab moves on instead of typing a tab (`Modifier.tabMovesFocus()`, for any other field of several lines that holds prose; the message box has it). Not for a key, an address, a path, a command, an id or a number. |
| Several lines of text to edit | `TextArea` in a `LocusCard` | Borderless, so a Save or Reset row can share the card. `TextAreaSize.Regular` (96dp) for instructions, `Tall` (160dp) for a whole prompt; `mono` for prompts and templates; `placeholder` shows muted while it's empty. A keyboard's Tab moves on, in a prompt too; `keepsTab` for a command or code, where it types one. |
| Something floating over content | `Modifier.floatingSurface()` | Card colour, hairline edge, soft shadow; the composer. Its bar's sizes are `ComposerSizes`. |
| A count on an icon button's corner | `CountBadge` | "9+" past nine. Say what it counts in the button's description. |
| Voice mode's tap target | `VoiceOrb` | A halo and a solid core in the phase's colour, scaled with the voice. Sizes in `VoiceSizes`. |
| A browser's top chrome | `BrowserToolbar` + `AddressField` | One row: close, the address pill, then actions (tab count, overflow). The pill takes the row while editing; the bottom edge is a hairline that becomes the load progress, so the page never moves. Pass it as `LocusScreen(topBar = …)`, which then uses `title` as the TalkBack pane title. `AddressField(security = SiteSecurity.Secure/NotSecure/Unknown)` leads with a padlock, a caution triangle or a globe and says so to TalkBack; `trailing` puts reload inside the pill; a long host is cut from its start. |
| A few things to go back to, in one row | `Shelf` + `ShelfCard` (+ `ShelfAddCard`) | A row of small cards that scrolls sideways, every card as tall as the tallest; `bleed` runs it to the screen edges past a list's padding. A card is a title and one line: a muted `meta`, or a `status` in its tone with the state dot (caution also outlines it; live is work in progress and draws the `WorkingStatusLine`). `ShelfSizes.card` 148 dp, widening with the font up to 1.5×; `ShelfAddCard` (at least 72 dp) goes first. Give each card a `contentDescription` that says the name, the meta and the state. `shortRelativeTime` ("2h ago") fits the meta line; TalkBack gets `relativeTime`. Home's projects. |
| A secret: a password, an API key, a token, a header value | `PasswordField` | Masked with a show/hide button (to check a paste), a password keyboard with autocorrect and learning off, the password autofill hint, and a secure window (`SecretContent`). `placeholder` for "Leave blank to keep the saved one"; `compact = true` beside another field in a row (an environment variable's name and value): it doesn't fill the width and its show/hide is the small button. The `raw-secret-field` rule flags any other masked field. |
| A time of day | `TimeSheet` | Material's clock dial (`TimePicker`) on a `LocusSheet`, in the phone's 12- or 24-hour format; Done picks, swiping away keeps the old time. `clearLabel` + `onClear` for a choice that isn't a time ("Right after saving"). Tasks' "Starting at" and an edited task's "Time of day" (no clear choice there). |
| Search in a list | `SearchField` | The pill with a search icon, the query and Clear. Search IME action; `requestFocus` for a screen opened to search. |
| A count | `LocusChip(variant = Count)` | `chipCount(n)` caps it at "99+". Always give it a `contentDescription` ("3 tabs"). |
| A passage quoted from a reply | `LocusIcons.Quote` | Two quotation marks, primary-tinted at `IconSize.small`: the composer's quote cards, their sheet, a sent message's quotes and Quote reply in a reply's menu (docs/design/quote-reply.md). |
| A quiet action under a message | `CompactIconButton` | A 16dp icon in a 32dp button with the full 48dp touch target: copy, regenerate, a branch arrow, copy code. |
| A button floating over content | `FloatingIconButton` | Round, raised, hairline edge; "Jump to latest". `rotation` turns the icon. |
| The kinds of tools a run used | `AccentTileStack` | Small (20dp) `AccentTile`s side by side, 2dp apart, so each icon reads on its own. Decorative; the text beside it says what it means. |
| How each run of a repeated check went | `RunDots` | One 6dp dot per run, oldest first, in its result's tone (live passed, critical failed, caution unclear or timed out, brand running); past 8 the oldest fold into "+N". Decorative: the row's text says the result. |
| The band under the chat's composer | `BottomDock` | Solid background with a `DockFade` (16dp) fade above it, so the transcript fades out instead of showing between docked cards. Goes in the bottom bar. It owns the window insets: its content sits above the navigation bar and the keyboard while the band reaches under them, so a caller adds no `navigationBarsPadding`/`imePadding` of its own (every chat's composer, the coding agents' included, rises with the keyboard). |
| Suggested follow-ups after a reply | `SuggestionRow` | One row of Brand `LocusChip`s that scrolls sideways, at most a touch target tall; a long one ellipsizes at 280dp so the next peeks in. TalkBack hears a list of "Suggested: …" buttons with the full text. No padding of its own above or below. |
| Pictures sent with a message | `ImageGrid` | One compact block, at most `ImageGridSize` (240dp) wide: one keeps its shape, two side by side, three as one large and two small, four or more as 2×2 with "+N" on the last. One `Radius.control` outline with a hairline edge, 2dp between tiles. Quiet fill while decoding, the image icon when the file is gone. TalkBack: "Photo 1 of 2, name". |
| Pictures inside a row (a tool's images) | `ImageGrid(size = ImageGridCompactSize)` | The same grid at 120dp, so a step row stays a row. Tap opens `ImageGallery`. TalkBack: "Image 1 of 2, name". |
| Opening those pictures | `ImageGallery` | Full screen and black in both themes; swipe between pictures, pinch or double-tap to zoom, drag when zoomed; a counter and Close. |
| A non-picture file sent with a message | `FileChip` | Type icon, name (middle-ellipsized) and size in one compact chip; never a card per file. |
| The user's message | `UserBubbleShape` | The bubble with the corner nearest the edge tucked in. `ChatSizes` holds the chat's few fixed sizes (compact and floating buttons, the media card's width, an attachment thumbnail, the wide-layout breakpoint, the follow slack). |
| Values over time | `BarChart` | Stacked bars per day or week, `colors` bottom to top; tap a bar to select it. TalkBack steps through the bars with the chart's Previous bar / Next bar / Clear selection actions and hears "Bar 3 of 14"; the caller's caption for the selected bar is a polite live region, so its value is read out. `ChartSize.Regular` 96dp, `Compact` 72dp. `ChartLegend` names a colour; `SplitBar` is one bar split by count (approvals). |
| Progress or usage | `Meter` | `fraction` 0..1, or null for indeterminate. The tone comes from the level by default (brand, then caution from 80%, critical from 95%). Sizes: `Hairline` 2, `Small` 4, `Medium` 6, `Large` 8. TalkBack reads it as a progress bar with a percentage. |
| Something working in place | `InlineSpinner` | 20dp in the content colour. Add a description if nothing beside it says what's loading. |
| A screen that's loading | `LoadingState` | Shows nothing for 300ms, then a spinner |
| Locus or a chat is locked | `LockScreen` (core/ui) | The app's mark in its moss tile, a page title, a wide Unlock, and a caution `StateSurface` after a failed attempt; nothing behind it is composed and the window is secure while it shows. `AppLockGate` and `ChatLockGate` put it in front of content ([app lock](app-lock.md)). |
| A screen with nothing in it | `EmptyState` | Title, one sentence, an optional action |
| A screen that couldn't load | `ErrorState` | What went wrong and Try again. `retrying` shows a spinner. The message is announced. `tone = Caution` and an `action` for a wall the user can work around rather than a failure (a gated model: "Search for …"). |
| A problem that persists, inline | `Banner(tone = Critical/Caution)` | A small surface filled with its state, like a `StateSurface` for one sentence. With actions. Actions under the text wrap onto a second line when they don't fit (200% font), never squeezing a label to a letter a line. |
| A step the user put off (Quick start's skipped setup) | `SetupCard` | Plain card, no tone: a tinted tile, an eyebrow ("Finish setting up · 3 left"), title, body, one `TextButton` and a dismiss button in the header. The card itself isn't tappable. One at a time on Home (docs/design/onboarding-quick-start.md); the backup reminder shares that place and goes first (docs/design/backup.md). |
| A yes or no question | `ConfirmSheet` | Instead of `AlertDialog`. Its answers are `JoinedButtons`. `tone = Critical` for destructive actions; `busy`, `error`, and `content` for a field. Swiping it away means Cancel. |
| A sheet that opens and closes | `SheetFor(value) { }`, `SheetWhen(open) { }` | Around every sheet that a state shows: it slides away when that state is cleared. See [How a sheet comes and goes](#how-a-sheet-comes-and-goes). |
| Sheets that lead to one another | `SheetPages(value) { }` | One sheet whose content crossfades (the + sheet to Mode, Model to Effort, a flow's steps). |
| A form or a picker | `LocusSheet` | From 150% font the header action moves under the title and subtitle (`isLargeFont()`), so they keep the sheet's width; so it does under a subtitle of more than two short lines. Content that scrolls (its own column, or a `LazyColumn` with `scrollable = false`) and the sheet's drag share one gesture through Material's nested scroll: the content scrolls while the sheet stays still, a drag past the content's top moves the sheet, and on release it settles open or closed in one move. Drag-to-close stays on for scrolling sheets; see "Scrolling sheets keep their drag" below. |
| "Saved", "Couldn't save", "Undo" | `Locus.feedback.show(message, tone, action, onAction)` | One snackbar channel. Long when there's an action or a problem. `MainActivity` hosts it app-wide; a screen with a bottom bar hosts its own above the bar. |
| "Go to Settings → Models" | `SettingsLink(SettingsDestination.Models, hint = …)` | A `DestinationLink` that opens the page. TalkBack reads "Settings, Models". `hint` is the sentence before it. Works anywhere under the app root, which provides the navigation (`ProvideSettingsLinks`); back returns to the link's screen. |
| An error or notice that may name a page | `SettingsLinkIn(message)`, or `SettingsActionFor(message)` in a `Banner`'s actions | Finds "Settings → X" in text from elsewhere (`SettingsDestination.inText`) and links it; nothing when it names none. The banner button says "Open X"; use `actionsBelow = hasSettingsAction(message)`. |
| Somewhere that isn't Settings | `DestinationLink(destinationPath("Library", "Connectors"), onNavigate)` | A button with a 48dp target. `openAppDetails(context)` for Android's App info page. |
| "On until 14:30" | `rememberBefore(deadline)` | True until the time passes, then false at that moment, so the text doesn't go stale. |
| A screen | `LocusScreen` | `LocusTopBar`, the background (a Surface, so text takes `onBackground`), and the status- and navigation-bar insets. `screenContentPadding(padding)` gives the standard inset: 16 at the sides, 8 under the bar, 32 above the navigation bar. Full-bleed content (a transcript, a terminal, a web page) uses the padding as it is. TalkBack says the title as the screen opens (its pane title); `opensAs` is what it says instead when the title can change on its own: a chat is said by the name it opened with, not again at each automatic rename. |
| A screen that is one list | `LocusListScreen` | `LocusScreen` with a `LazyColumn` at the standard inset: Settings pages, Insights, Tasks. |
| A titled group of rows or facts | `LocusSection` (or `locusSection` in a lazy list) | `SectionLabel`, an optional `note` and `action`, then the card. The label's text starts where the card rows' content does (16dp in), so header and card read as one block. The label (like a `LocusSheet`'s title) is a heading, so TalkBack can jump between sections; don't add `heading()` at the call site. The action is a full 48dp touch target; the label's own gaps shrink to make room, so a label with an action sits where one without does. |
| A screen's top bar | `LocusTopBar` | Drawn by `LocusScreen`; use it directly only inside the design system. `subtitle` for one muted line, `status` for a custom one. The title is a heading for TalkBack. |
| Tabs or a 2 to 3 way choice | `Segmented` | |
| A row that opens in place | `ExpandableRow` | Only the header toggles, with a chevron that turns when open; TalkBack reads it as "Expanded"/"Collapsed" with an Expand/Collapse action, and the opened content (its buttons, selectable text) stays apart from the header. The title wraps from 150% font. |
| Locus doing something now ("Thinking…", "Running tests") | `WorkingStatusLine`, `WorkingMark`, `ShimmerText` | See [Working](#working-locus-is-doing-something). Not for a service that is merely up: that keeps `StatusDot(Tone.Live)`. |
| A list and the item open from it, side by side | `ListDetailPanes` | Only where `windowTwoPane()` (expanded width, 480dp tall): the list at `Sizes.listPane`, a hairline, the item in the rest. Sets `LocalDetailPane`, so the item's header drops its back arrow. MainActivity's two-pane scene uses it for home and a chat ([adaptive-layout.md](adaptive-layout.md)). |

### How a sheet comes and goes

A sheet is a window of its own, and Material slides it out only for a swipe, Back or a tap outside. Under `if (open) RenameSheet(…)` a tap on Save dropped it in one frame. The host around it keeps it:

```kotlin
SheetFor(renaming) { chat -> RenameSheet(chat, onSave = { save(it); renaming = null }, onDismiss = { renaming = null }) }
SheetWhen(confirming) { ConfirmSheet(…) }
```

- The button's action and the state change happen at the tap. Only the sheet's window stays, with the last value, until it has slid out; meanwhile it takes no tap, and the keyboard and Back already belong to the screen.
- **Take what goes away from the parameter, not from the state.** `SheetFor(renaming) { RenameSheet(renaming!!) }` crashes as the sheet leaves. A sheet that needs two values takes a pair, or a second `SheetFor` inside.
- **What the sheet's own action changes goes in the value too.** Deleting a machine makes it look new, and a sign-in is cleared once it worked: read from the state, the sheet turns into another one on its way out. `SheetFor(editing?.let { it to state }) { (host, state) -> … }` keeps both as they were, and `SheetFor(state.takeIf { confirming }) { state -> … }` does for a plain question. The host can't do it alone: Compose hands the content its new captures in place. In `SheetPages` the page that fades out keeps its value the same way.
- A value set again while the sheet leaves opens a new one: nothing typed in the last one is in it. A value that changes while the sheet is open changes what it shows.
- A sheet opened from a sheet leaves with it. Back, a swipe, a tap outside and "Discard your changes?" work as in `LocusSheet` alone. With "Remove animations" the sheet is gone at once.
- **A sheet under a finger** (`SheetUpkeep.kt`, `SheetDragTest`). "Discard your changes?" waits until the finger lets go, a sheet caught on its way out can be pulled back, and `onDismiss` runs once the sheet rests hidden, as the caller means it by then. Material's own `onDismissRequest` can't be relied on for that since 1.5, so `LocusSheet` doesn't use it.
- `SheetPages(value)` is for sheets that lead to one another. Every value must show a `LocusSheet`, or a sheet built on it. Each enum entry, text and class of a sealed type is a page; pass `page` when that isn't right (Agents and Model are one).

A bare `if` stays right in three places: where a sheet function only picks which sheet to show (`if (matrix) { MatrixSheet(…); return }`; its caller hosts them), where the activity finishes with the answer, and in a card or row that goes away with the answer, since the host goes with it. `SheetGuardTest` fails on a sheet under a bare `if`, `else` or `?.let`, or after an early return in a function no host shows; a line that has to stay says why (`// design-exception: …`). Tests: `SheetHostTest`, `ReducedMotionTest`.

**Scrolling sheets keep their drag.** Turning off the sheet's drag (`sheetGesturesEnabled = false`) for every scrolling sheet was proposed, on a report that full-height sheets juddered. Checked first (December 2026): `SheetScrollTest` drives a full-height `LocusSheet` frame by frame, with a scrolling column and with a lazy list, scrolling up, back and forth, down past the content's top and back up in one gesture, flinging, and dragging the header. In every case the sheet stays still while the content scrolls and, once moving, never turns back before it rests. No judder showed up, so the drag stays: turning it off would also take away drag-to-close from the handle and header, because Material's sheet has one switch for both. Back, a tap outside and the sheet's own buttons close it as before. Two things are Material's normal behaviour, not bugs: a fling down that reaches the content's top carries on into the sheet and can close it, and a sheet let go while still moving down closes: from 56dp on in a slow swipe, from anywhere in a quick one. Let go at rest, it goes to the nearer end: closed from the middle on, open again above it (Material 3 1.5; before, 56dp was enough at rest too). If a judder is seen on a phone, record which sheet and how it was dragged, and add that case to `SheetScrollTest` first.

**A tall sheet stays below the status bar (#600).** Material pads a sheet's content by as much of the status bar as the sheet's top covers, and puts the sheet's open position at the window's height less the sheet's. A sheet within a status bar's height of full height therefore changed height as it moved, its open position moved with it, and after a fling up it bounced in a loop (seen on an OPPO A3x, Settings → Models → "Add a model provider"). `LocusSheet` keeps the whole sheet below the status bar with a fixed inset instead, so its height no longer depends on where it is; the content keeps Material's bottom inset (navigation bar, keyboard), and the scrim still covers the whole window. A full-height sheet now stops at the status bar rather than drawing its surface under it. A guard that swallowed the content's leftover upward scroll was considered and left out: once the height is fixed it changes nothing for the sheet, and it would cost the stretch at the content's end and keep a fling running unseen after the content stops. Swipe down from the content's top still closes the sheet. Tests: `SheetScrollTest` (with a status bar, a nearly full-height sheet flung up its content and its header; swipe down from the top of a column and of a lazy list).

### Working: Locus is doing something

While the agent works, the line that says what it's doing moves, left to right: a small mark, then a light passing over the words. It replaces the pulsing green dot (`StatusDot(Tone.Live)`), which said "something is on" as much as "something is happening" and moved in place rather than along the line.

**What others do (checked December 2026).**

- *Claude.* Claude Code puts a coral asterisk glyph that cycles beside a rotating status word ("Sketching…") and a highlight that slides across the status text, a narrow sharp band rather than a soft wash, with the sweep scaled to the message's length ([spinner, reverse-engineered](https://medium.com/@kyletmartinez/reverse-engineering-claudes-ascii-spinner-animation-eec2804626e0); [a shimmer that copies it, with its timing](https://cdn.jsdelivr.net/npm/@kubex/zinc@1.1.54/docs/pages/getting-started/shimmer-text.md)). Users asked for a way to turn the shimmer off ([claude-code#6038](https://github.com/anthropics/claude-code/issues/6038)); the desktop app's glyph is the same asterisk ([report](https://claudeissues.com/issue/72341-gui-app-thinking-indicator-animation-can-freeze-while-the-session-is-still-activ)).
- *Gemini.* Google's design team built Gemini's thinking state from gradients with "sharp, almost opaque leading edges that diffuse at the tail" and motion with "a defined start and end point, creating a sense of directional flow" ([Google Design](https://design.google/library/gemini-ai-visual-design)). AI Overviews' loading state badges "Searching…"/"Generating…" with the sparkle ([9to5Google](https://9to5google.com/2024/12/28/google-ai-overviews-new-gemini-loading/)).
- *ChatGPT.* No official write-up; recreations describe a monochrome label where a light sweep passes across the status text ([Framer component](https://www.framer.com/marketplace/components/chatgpt-busy-state/), [SwiftUI write-up](https://mdo91.github.io/personal-blog/posts/building-ai-loading-animations-swiftui/)).
- *Material 3 Expressive* adds `LoadingIndicator` (morphing shapes) and `LinearWavyProgressIndicator`, both experimental in Compose ([progress indicators](https://developer.android.com/develop/ui/compose/components/progress)). They are indicators on their own, not a mark beside a sentence, so Locus doesn't use them here (and adds no dependency).
- *Reduced motion.* Shimmer libraries stop the light and fall back to solid text when reduced motion is asked for, and say the label must carry the meaning on its own ([Kubex](https://cdn.jsdelivr.net/npm/@kubex/zinc@1.1.54/docs/pages/getting-started/shimmer-text.md), [Tabler](https://docs.tabler.io/ui/components/text-shimmer.md)).

**Locus's version** (`core/designsystem/Working.kt`). The common pattern is a brand mark beside the status and a light sweeping across the words. Locus's mark is its own: the core of the app icon travelling along a thin horizontal track (`WorkingMark`, 20×8 dp, `compact` 14×6 dp for a dense row where a state dot was; a full-height pill was tried first and read as a switch). The core, in the accent, crosses the track with a sharp leading edge and a soft tail (Gemini's leading-edge idea, in Locus's colour), and `ShimmerText` passes the same light over the label: muted text, `onSurface` at the light's head, drawn only on the glyphs. Both use one `Motion.sweep()` loop. `WorkingStatusLine` is the two in one line.

- **Moves only while the work runs.** A caller shows it only then; nothing animates when it's gone.
- **Still** with "Remove animations" (animator duration scale 0, followed while on screen) and in previews and screenshots (`rememberReduceMotion()`): no transition runs, the mark's core rests past the middle heading right, and the text is plain muted text, which reaches 4.5:1 on its own.
- **Light and dark** come from the theme: the accent for the mark, `onSurfaceVariant` and `onSurface` for the text. No raw colours.
- **TalkBack** reads the text as before; the mark is decorative unless the caller gives it a description (a checklist item's "In progress").

**Where it's used, and where the dot stays.**

| Place | Now |
|---|---|
| The chat's live line under the turn ("Thinking…", "Running a command", the agent's progress) | `WorkingStatusLine`; a wait on the user ("Waiting for your answer") keeps the caution dot |
| Thinking that shows nothing yet (Claude Opus 5.6 and Sonnet 5.6 send their summary at the end): the live line in its place, with the time from where the thinking began, "Thinking · 12s". TalkBack hears "Thinking", not the seconds | `WorkingStatusLine` |
| The thinking block's header once some of it shows, with the same time | `WorkingMark` + `ShimmerText` |
| A side question being answered, a helper's transcript while it runs | `WorkingMark` + `ShimmerText` |
| A running tool call, a step group still running, a helper or a helper's call running, a verification check running, the checklist's current step and its in-progress item, the remote chip while it syncs or runs | `WorkingMark(compact = true)` |
| Home's status ("2 working"), a chat row's "Working", the featured card, a project card's working status, a running proposal in Needs you | `WorkingStatusLine` |
| The composer's Terminal and Browser buttons while a tool uses them | `StatusDot(Tone.Live)` kept: a corner badge on a 36 dp button, too small for a track |
| Connected/ready/on chips and lines (a connected folder, a service running in Linux, Telegram remote on, a key connected) | `StatusDot`/`LocusChip(dot = true)` kept: something up, not work |
| Onboarding and Linux setup jobs (installing, checking, signing in) | `StatusLine(Tone.Live)` kept: the app's own setup, not the agent working |

### Feedback: one channel

- **Transient** ("Saved", "Copied", "Scheduled", "Couldn't save"): `Locus.feedback`. The message queues in the root snackbar host. An action ("Undo", "Retry") runs in the host's scope, so it still runs after the screen has gone.
- **Persistent** (the user must do something): a `Banner` on the screen it concerns.
- **The screen itself failed**: `ErrorState`.

A ViewModel never holds `LocusFeedback`. It exposes an event or a result, and the screen calls `show`. `MainActivity` wraps the app in `ProvideLocusFeedback` with `LocusFeedbackHost` at the root, above the navigation bar and keyboard. A screen with a bottom bar (chat, workspace, terminal, tasks, browser) hosts its own inside its frame, so its messages sit above the bar. Code that runs outside composition (an Intent helper, a menu callback) takes a `LocusFeedback` parameter and the composable passes `Locus.feedback`; a callback from a long-lived object (a terminal session) sends an event the screen collects. A Toast (`toastFeedback(context)`) is only for a message that fires as Locus goes to the background, such as right after handing off to another app, where a snackbar would never be seen; the call says why with `// toast: <reason>`. `ToastGuardTest` fails on any other Toast.

### Haptics

A haptic says what just happened, the same everywhere (`Haptics.kt`: `rememberLocusHaptics()`, `Haptic`). Only Android's standard feedback constants, through Compose's `LocalHapticFeedback`, which calls `View.performHapticFeedback` with no flags: the phone's touch-feedback setting turns them off, and no permission or dependency is needed. No one-shot vibrations, and nothing on frequent events (streamed text, scrolling) ([Android's haptics principles](https://developer.android.com/develop/ui/views/haptics/haptics-principles): "less is more", prefer the constants, stay consistent).

| Meaning | Constant | Where |
|---|---|---|
| Confirm | `CONFIRM` | The composer's Send (button and keyboard), an approval's Allow and the choices in its menu (in this chat, always, the site for the task), answering a question, Continue at a task budget |
| Reject | `REJECT` | Deny (and Deny with a reason), the composer's Stop, Stop at a task budget |
| ToggleOn / ToggleOff | `TOGGLE_ON` / `TOGGLE_OFF` | `SwitchRow`, `InlineSwitch` |
| Tick | `SEGMENT_TICK` | `Segmented`, when the choice moves; picking a model or a coding agent in the model sheet |

Sheets get none: `LocusSheet` has one stop (`skipPartiallyExpanded`), so there's no snap to mark. Long-press keeps Compose's own `LongPress` (Home's chat rows).

### Secrets on screen

A field that shows a secret (an API key, a password, a token) makes its window secure while it is on screen: FLAG_SECURE (no screenshots or recordings, a blank preview in Recents, nothing for Content Capture) and, on Android 15+, a sensitive view that screen sharing hides. Use `PasswordField`, or call `SecretContent()` beside a field that masks its text. The window owner counts them: a `LocusSheet` is its own window and sets `ModalBottomSheetProperties(securePolicy = SecureOn)` while it holds one; elsewhere `ProvideSecureWindow` in `MainActivity` sets the flag on the activity's window. Closing one of two secret fields leaves the window secure. The lock screen calls it too, and with Lock Locus on below Android 13 `MainActivity` holds one for the whole window, so Recents stays blank ([app lock](app-lock.md)). `SecretContentGuardTest` fails when a file has more masked fields than `SecretContent()` calls.

**Secrets in a form stay in memory (#554).** A key, token or password typed into a form survives a rotation, a fold or a theme change, but isn't put in `rememberSaveable`: `rememberTypedSecret(key)` keeps it in the activity's view-model store (`TypedSecrets`) and drops it when the form leaves for good, not on a configuration change. The saved-state Bundle is handed to the system and kept across process death, so a secret there outlives the screen that asked for it; in memory it doesn't, and after the process dies the form asks again. The name, address and every other field of the same form use `rememberSaveable` as before. Used by the provider editor, drafts and extra headers, saved logins, SSH machines, the default proxy, integration keys (setup, Settings → Integrations, Telegram, Matrix, Reach me), Library's MCP tokens and connector keys, and (#595) the MCP template and service-template forms' keys and variables, a local MCP server's variables (their names stay in saved state) and a task's ntfy token. A draft object that holds secrets among other values (the provider editor's network settings and request fields) is kept the same way, whole, by `rememberTypedDraft(key)`. A PDF's password is kept by the Workspace's view model with the open file instead (`WorkspaceViewModel.pdfPassword`), so another screen on top and back doesn't ask again; it goes when the file is closed or another opens, and it is never in saved state. What's typed is never put anywhere else (a file, a log). The backup password, which opens everything in a backup, lives in a view model-held `BackupPasswordFields` and is emptied once used ([backup](backup.md), "The password in memory"). `PasswordField(autofill = false)` keeps password managers off a field like that one. A sheet's open state is saved (by id or with a `Saver`), so the form comes back open, with its secret: `SheetTargetSaver` for Tasks, a topic's key for a memory edit, `SshHostSaver` for an SSH machine, `EditingSaver` for Settings → Models. A form whose open state isn't saved would leave its secret behind for the next one, so a form that uses `rememberTypedSecret` has to be opened by saved state. `recreateAfter` (core/screenshot) checks this in a JVM test: it types into a screen, recreates the activity as a rotation does, and reads the screen back.

**Unsaved text isn't thrown away (#554).** `LocusSheet(unsavedChanges = true)` turns Back, a swipe and a tap outside into "Discard your changes?" (`DiscardChangesSheet`: Discard, or Keep editing with everything still there); the sheet's own buttons are unaffected. Forms pass a real comparison with what they opened with (the provider editor, the task editor, Library's custom MCP server). A screen with a Save button whose other settings save as they change uses `rememberUnsavedChangesGuard(dirty, onBack)`: system Back and the returned top-bar action ask the same question while there are edits Save hasn't stored (the project editor, Settings → Agent's instructions). Tests: `SheetDismissTest`, `ProjectsViewModelTest`.

### Forms that take a key and an address

- **One warning for plain http to a public address:** `CleartextNote(url)` (core/ui) under the address field. Shown by the provider editor, setup's provider and MCP server forms, and the Library's custom MCP server. It warns and doesn't block; `http://` to this phone or the local network shows nothing. The self-hosted forms refuse such an address instead ([server addresses](integrations.md#server-addresses-serviceaddress)).
- **A form contacts an address only once the user has finished it.** Settings → Models loads the model list by itself while the address stays on the server the provider was opened with (scheme, host and port; `loadsModelsByItself`). For any other address, or plain http to a public one, **Load models** loads it, and a line under the button says so (it mentions the key only for a provider that has one). An address changed outside Locus has no Load models: the line under its field says a save comes first.
- **A form closes when its save has worked.** Saves report back (`SaveResult`): null closes the editor, a reason is shown and what's typed stays. The reason goes in `LocusSheet(problem = …)`, between the header and the scrolling content, so it is on screen wherever the form is scrolled. The task sheet does the same through `TasksViewModel.saving`, which outlives a rotation. A save that writes both settings and a saved key opens the vault first (`SecretStore.requireOpen`), so with the vault closed nothing is written.
- **SSH:** the host key that Trust and save would trust is always on screen, and it belongs to the host and port in the fields; editing either clears it.

### Approval cards

Whoever is asked for a yes sees what will happen, every reason and every warning first. One set of parts (core/ui `ApprovalFrame.kt`, `ApprovalParts.kt`) draws every approval, a coding agent's and voice mode's included. Don't build a second card. From the top (look C, chosen by the owner from pictures, 2026-12-30):

| Part | What it holds |
|---|---|
| `ApprovalFrame` | The amber `StateSurface`, and what scrolls in a place of limited height (`pinned`): what is asked and Details do, the answers don't |
| `ApprovalHeader` | The tool's icon in its shape, who asks, and the action as title |
| `ApprovalBody`, `ApprovalCommand`, `ApprovalReasons` | The rest of the action, the command, and a caution line for each reason |
| `AllowFor` | How long to allow it, as a `ChoiceRow`, with a line that says what the chosen one allows |
| `ApprovalButtons` | Deny and Allow as `JoinedButtons`, side by side at every size. Until all of what is asked has been in view (`AskedInView`), Allow is **Show the rest** |

The rules behind it are in [what the card says](approvals-waiting.md#what-the-card-says).

- No `maxLines`, no ellipsis, no reasons joined into one line. The container scrolls.
- The title names the action, not "Allow this?"; that is only for a line too long to be a title.
- A surface that can't show all of it offers no Allow, says so and opens the card ([rules](approvals-waiting.md#where-an-approval-can-be-answered)).
- The call's texts go through `directionShown`, which writes out what can't be seen, and into `ApprovalReasons(shown = …)`, which warns of it.
- Words from a web page or an agent are quoted or set as its own text, never as Locus's.

### TalkBack actions

Anything a menu, a long-press or an expanded row offers is also in TalkBack's Actions menu, as `customActions` on the node TalkBack focuses (a row, a message's text, a reply's options button). One function per surface builds the list and mirrors its menu: same labels (the menu's own strings), same handlers, and an action only where the menu item shows and is enabled: `chatRowCustomActions` (home and All chats, none while selecting), `userMessageCustomActions`, `replyCustomActions` and `taskRowCustomActions`. A reply's actions sit on its options button because the reply itself isn't one focusable node (its Markdown blocks, links and code controls each are), and merging it would hide those. Each user turn's text is a `heading()`, so heading navigation jumps from turn to turn; a note sent mid-task isn't. Put custom actions on a node TalkBack can focus (tappable, or with text or a content description): elsewhere it never offers them, and `A11yHost` in the chat tests checks this. A new menu item goes in its surface's list too.

The approval card's answers are actions on its title (`approvalCardCustomActions`): Allow, the Allow menu's choices in its words, Deny, Deny with a reason (where the long press offers it) and Details or Hide details, with the buttons' handlers and haptics; a card that can't be answered offers Details only. A task row with a delivery that waits or was given up offers Retry delivery first, as the opened row's delivery box does (not while it sends).

### Status announcements

`View.announceForAccessibility` is deprecated (API 36) and services may ignore it, so news TalkBack should hear without moving focus goes through a polite live region (`liveRegion = LiveRegionMode.Polite`), never Assertive. The open chat has one (`ChatStatusRegion`, #664): Reply ready, Locus needs your approval: <summary>, Question from Locus, Run failed: <reason>, Paused at the task budget, Stopped. `ChatStatusAnnouncer` picks them from the run's discrete events only: never streamed text, never the state a chat opens in, an approval or question key once. The line takes turns between two 1dp nodes, so the same words twice (a second reply) are read twice; a node without a size leaves the accessibility tree. Each line is emptied 5 s after it's set (`STATUS_CLEAR_MS`), so swiping doesn't land on an invisible node with old news. A run that failed, was stopped (the composer, Esc or the budget card's Stop) or ended waiting on an approval, a question or a budget pause never says Reply ready. Other chats keep the Waiting banner.

## Guardrail

`core/designsystem/src/test/.../DesignGuardTest.kt` runs with the module's unit tests (`testDebugUnitTest`), and so in CI. It scans every module's `src/main` Kotlin outside `core/designsystem`, counts each [rule](#rules) per file, and fails when any file is above its line in `core/designsystem/design-guard-baseline.txt` or a file that isn't listed has anything at all. Comment lines and lines with a `design-exception: <reason>` don't count.

The failure names the file, the rule, the count and the fix. The full picture (every rule by module, and the baseline entries that can now be lowered) is printed and written to `core/designsystem/build/reports/design-guard/report.txt`.

When it became enforced (2026-11-02) the baseline held 1,102 entries in 72 files: 396 Material type slots, 305 raw dp, 240 muted-text pairs, 53 corner shapes, 52 alphas, 14 progress indicators, 12 Toasts and snackbars, 10 switches, 6 dark checks, 5 named colours, 4 Material chips, 3 dialogs and 2 top bars. `feature/chat` holds a little over half of it.

Regenerate the baseline only to lower it, after removing violations:

```sh
LOCUS_DESIGN_GUARD_UPDATE=1 ./gradlew :core:designsystem:testDebugUnitTest --tests '*DesignGuardTest*'
```

Never regenerate it to let a new violation in. The other modules' sources are declared inputs of the test task, so a cached result can't hide one.

## Review gate

The design guard checks raw values. It can't see a screen. So a UI change also has to be looked at, as pictures, before it ships.

**There are no committed screenshots.** No golden images live in the repository, and CI uploads none: screenshots are never stored on GitHub. The checks that need no stored image run in CI; a person looks at the renders locally.

- Screenshot tests render every screen, sheet and design-system component in five variants: 360 and 411dp wide, light and dark, plus 360dp at 200% font.
- CI's `screenshots` job runs `recordRoborazziDebug`, beside the unit tests. Each render goes to the module's `build/screenshots` and is checked by the render guard (contrast, raw ids and cut row titles, against `src/test/render-guard-baseline.txt`), then thrown away with the runner. Its failure reports leave out Roborazzi's image folders. In the `unit-tests` job the screenshot tests run without drawing.
- `ContrastTest`, `ComponentCoverageTest` and the design guard need no images and run as ordinary unit tests.
- `.gitignore` covers `src/test/screenshots/`, `build/screenshots/`, Roborazzi's outputs and local render folders, so an image can't be committed by accident.
- A new screen, sheet or state gets a screenshot test in the same PR. A new design-system component gets one in `ComponentScreenshots`, and `ComponentCoverageTest` fails until it has.
- Before asking for review, render everything at 2x locally and look through it, in both themes and at 200% font. Describe what you checked in the PR; don't attach or commit the images. Check for:
  - one focus per screen;
  - one left edge;
  - spacing on the scale;
  - contrast;
  - truncation, wrapping and overlap;
  - raw ids;
  - decoration without meaning;
  - the loading, empty and error states.

```sh
./gradlew :feature:chat:recordRoborazziDebug     # draw one module's screens into its build/ and run the render guard
./gradlew recordRoborazziDebug                   # what CI checks
tools/render-screens.sh build/screens xhdpi      # every screen at 2x, for a person (stays local)
```

How it works:

- [Roborazzi](https://github.com/takahirom/roborazzi) draws the composables with Robolectric's native graphics inside the ordinary `testDebugUnitTest` task, so there is no emulator and no extra CI job.
- Tests extend `ScreenshotTest` (`core/screenshot`) and call `snap(name) { … }` with fake state, `snapPreview(…)` for an existing `@Preview`, or `snapAfter(name, steps) { … }` for a state only a tap reaches: the steps (`Step.Tap`, `Step.Type`, `Step.Act`) run on the rendered screen before each capture, so a sheet a row opens is in the picture. `PrivateComposable` calls a private sheet, `HiltHostActivity` hosts a route that calls `hiltViewModel()`, and `UtcRule` pins the time zone so clock times read the same everywhere.
- The harness gives the content `LocusTheme` and nothing else, no Surface. A screen that doesn't paint its own background shows as such.
- It renders with system animations off, so entrances have landed and spinners stand still.
- Without `recordRoborazziDebug` (or `-Proborazzi.test.record=true`), the tests run without drawing, so a local unit-test run stays fast.

Choice of tool (2026-11):

- **Roborazzi 1.76** works with AGP 9.5, Kotlin 2.4 and Robolectric 4.17, the first Robolectric with SDK 37. It runs inside the unit-test task, takes fake state and per-test qualifiers, and draws sheets and dialogs. Google's Now in Android uses it on AGP 9.3.
- **Google's Compose Preview Screenshot Testing** was rejected. Its AGP test-suite form (AGP 9.5+) is marked experimental, with "APIs and DSL syntax subject to change". It needs `@PreviewTest` functions in a separate source set and adds its own Gradle tasks.
- **Paparazzi** was rejected. Its AGP 9 support is only in 2.0.0-alpha05.1.

Sources: [Roborazzi releases](https://github.com/takahirom/roborazzi/releases), [Robolectric releases](https://github.com/robolectric/robolectric/releases), [Compose Preview Screenshot Testing with AGP test suites](https://developer.android.com/studio/preview/compose-screenshot-testing-with-testsuites), [Paparazzi releases](https://github.com/cashapp/paparazzi/releases), and [Now in Android's version catalogue](https://github.com/android/nowinandroid/blob/main/gradle/libs.versions.toml).

**JVM renders are close, not exact.**

- Robolectric draws with the host's Skia and Robolectric's fonts. The phone may differ slightly in font metrics, ripple and shadow, and the system bars aren't drawn.
- A render on macOS can differ from Linux CI by a few anti-aliased pixels, so a contrast finding near the threshold can differ between them; CI's result is the one that counts.
- Checking the screen on a real phone stays the last step before a UI change is called done.

**Screen and section rules** (enforced by the design guard, see [Rules](#rules)):

| Rule | Flags | Use instead |
|---|---|---|
| `screen-scaffold` | `Scaffold(` or `LocusTopBar(` in feature code | `LocusScreen` / `LocusListScreen`: one top bar, one set of insets, one content inset |
| `adhoc-insets` | `systemBarsPadding()`, `statusBarsPadding()`, `navigationBarsPadding()`, `safeDrawingPadding()` | `LocusScreen`, which handles the bars |
| `background-not-surface` | `.background(MaterialTheme.colorScheme.background)` or `.surface` | `Surface(color = …)` or `LocusScreen`. A painted background doesn't set the content colour, so `Text` falls back to black, which is invisible in the dark theme. |
| `adhoc-section-header` | a muted `cardTitle`/`titleSmall` text drawn by hand | `LocusSection` / `SectionLabel` |
| `raw-identifier` | a `gguf:`/`sha256:` key, or `${x.id}`, `.key`, `.hash`, `.digest` interpolated into a title, body or chip | Say what the thing is in words. An id belongs in a labelled, mono details row. |
| `named-colour` | `Color.White`, `Color.Black` and the other named colours, in feature code **and** in `core/designsystem` | A theme role. A vector mask, a shadow or a brand-mandated button says why with `// design-exception:` |
| `text-colour` | `Text(…, color = x)` where `x` isn't `MaterialTheme.colorScheme.*`, `Locus.*` or `LocalContentColor` | `SupportingText`, a `LocusType` role in the default content colour, or a theme role |

The guard can't tell every raw id from a word, so this one is also a review rule: no hashes, file keys, repo slugs or internal ids in titles or body text.

**The render guard checks the pictures.** Every `snap` that draws (record or verify) also inspects what it drew, through the semantics tree and the pixels (`core/screenshot/RenderGuard.kt`):

| Rule | Flags |
|---|---|
| `text-contrast` | text whose drawn colour, against the colour most of its box is painted, is below WCAG AA: 4.5:1, or 3:1 from 18sp (14sp bold). Disabled text is exempt. This catches text that fell back to black outside a Surface in the dark theme. |
| `raw-identifier` | text that shows a hash (16+ hex digits), a UUID, a provider call id (`call_…`, `toolu_…`) or a `gguf:`/`sha256:` key |
| `cut-title` | at 200 % font, a row title (`ListRow`, `SwitchRow`, `KeyValueRow`'s label, marked with the `RowTitle` semantics key) allowed onto two or more lines that still ends in "…". Rows let such titles wrap above 130 % (`rowTitleLines`), so a title capped at two lines for 100 % no longer cuts off while its subtitle wraps. One-line titles are exempt: cutting a file name to one line is a choice. |
| `touch-target` | a control (a click, a long-click or a toggle state, in the merged semantics tree TalkBack reads) whose touch area is under 48×48dp, with 0.5dp of rounding slack. The area is where taps land: the bounds of the control's `clickable` (or `toggleable`, `selectable`), so `Modifier.padding(8.dp).clickable {}` counts the clickable's size, not the padding around it. When larger, it is the 48dp that Material's `minimumInteractiveComponentSize()` reserves around the control on its own or an enclosing layout, which takes taps too, as `IconButton`, `Button`, `Checkbox`, `LocusSplitButton` and `Segmented` do. One side of a control is left unmeasured when the render's window squeezed it there. That means the control was laid out smaller on that side than its minimum intrinsic size, and it reaches the window's bottom or right edge, either itself or through layouts around it that are squeezed on the same side (the card a cut-off row sits in). A control that is small by its own layout (`size(32.dp)`) is flagged at the edge too, and so is one whose text is cut off by its own fixed size. Text cut off anywhere else is no excuse. Give a short render more height instead. Only a link inside a paragraph (its text holds more than links) is left out of the three control rules: Compose keeps its tap box out of the accessibility tree, TalkBack reads and opens it through the paragraph, and WCAG 2.5.8 exempts inline targets. A text that is one link and nothing else is a control, and it is checked. |
| `unlabeled-control` | a control with nothing to read out: no text, editable text, content description or state description, its merged children's included. A text field counts its label and placeholder. An icon-only button needs a `contentDescription`; a spinner that stands in for a button's label says the label. |
| `duplicate-click-bounds` | two controls with the same bounds: a clickable inside a clickable that TalkBack reads twice (#544). Keep one: drop the inner `clickable`, or `clearAndSetSemantics {}` on the one that only draws. One finding per set of bounds. |

Findings are counted per screenshot and variant against `<module>/src/test/render-guard-baseline.txt`, the same ratchet as the source guard: a count may go down, never up, and a screenshot that isn't listed must be clean. Every finding, with its text, colours and ratio, is written to `<module>/build/reports/render-guard/findings.txt` (one test run's, started fresh each run). Lower the baseline when recording: `LOCUS_RENDER_GUARD_UPDATE=1 ./gradlew <module>:testDebugUnitTest -Proborazzi.test.record=true`. The three control rules have no baseline lines: a new finding is fixed, not recorded.

A finding that is right as it is goes in the allowlist, `core/screenshot/src/main/resources/render-guard-allowlist.txt`, never in a baseline. Each line is `rule<TAB>screenshot glob<TAB>control glob<TAB>reason`: the screenshot glob matches the shot and variant (`time-sheet*`), the control glob its text, content description or test tag as the report names it (an unnamed control is named by what it holds, `around Close`), and `*` and `?` are the only wildcards. A line without a reason fails every screenshot test. An allowed finding is still written to `findings.txt`, marked `allowed`, and never counted. Keep the list short and for what isn't ours to change or what WCAG 2.5.8 exempts, such as Material's picker internals.

`LocusSheet` draws its own drag handle (`SheetHandle.kt`) instead of Material's. Material's handle is 32dp wide and sits in two nodes with the same bounds, which TalkBack read twice. Ours is a 32×4dp bar in `onSurfaceVariant`, the size Material uses (`Sizes.sheetHandleWidth`, `Sizes.sheetHandleThickness`), centred in a 48×48dp touch area. It is one TalkBack stop, "Drag handle", with a tap and the Close action, and it closes the sheet the same way Back does (`SheetClosing`): a form with `unsavedChanges` asks first. While a sheet isn't `dismissible`, the handle only draws, with no stop at all.

Two tests in `core/designsystem` back the rest:

- `ContrastTest` checks every text role (`onBackground`, `onSurface`, `onSurfaceVariant`, `primary`, each tone's on-container colour, the button fills) against every surface (background, surface, card) in both themes, at WCAG AA, 4.5:1. Text that keeps to these roles, inside a Surface, can't be unreadable.
- `ComponentCoverageTest` makes sure every public composable here has a screenshot test.

## Migration

The order runs from least to most churn and conflict. This PR (WP-4a) added the tokens and components above, deleted the unused `SectionHeader`, `ThinkingDots` and `FactsLine`, and moved **Browser** over completely as the worked example:

- `AlertDialog` → `ConfirmSheet`
- clear confirmation → `ConfirmSheet` with busy, error and feedback
- the progress line → `Meter`
- the URL → `SupportingText(mono)`
- raw dp → tokens

Each remaining step below is one PR. It moves the screen completely, then lowers the guard baseline or report counts.

1. **App root**: `ProvideLocusFeedback` and `LocusFeedbackHost` in `MainActivity`. The browser's own host goes. *Needs MainActivity, so it lands after the open PRs that edit it.*
2. **Tasks**:
   - `ConditionRow` → `SwitchRow`
   - `TaskRow` → `ListRow`
   - Run-now feedback → `Locus.feedback`
   - `ErrorState` for a load failure

   *Done in WP-1 ("Scheduled tasks you can follow"), which also moved the delete confirmation to `ConfirmSheet`. Tasks hosts its own feedback until step 1. Alpha literals 53 → 52; feature/tasks has no raw dp, alphas or colours left.*
3. **Settings**:
   - `SettingsCommon.SwitchRow` → the shared `SwitchRow`
   - `PrivacyRow`/`DiagnosticRow` → `KeyValueRow` where they're key-value
   - `ModelStatePill` → `LocusChip`
   - `ModelsSettings` `Surface` → `LocusCard`
   - the shared `IntegrationKeySheet` into `core/ui`
   - the "Clear …?" sheets → `ConfirmSheet`

   *After WP-3.*

   *Done: every page and sheet is on the system, and feature/settings has no baseline entries left. The local `SwitchRow` is gone (every switch, including the certificate's "Trust for every provider", the proxy sign-in and the key-header override, is the shared one in a `CardGroup`); "Delete?", "Remove?", "Sign out?" and "Clear?" are `ConfirmSheet`s; download, backup and restore progress are `Meter`s; the model suggestions sit in a `CardGroup`; the MCP cards are `LocusCard`s; the instruction and helper-prompt editors are the new `TextArea`. `SshAuthFields` and `TelegramSheet` in core/ui went with it. Two things are left: the shared `IntegrationKeySheet` (onboarding's has key validation, so merging them changes behaviour; it waits for the Onboarding PR. Both now confirm Remove key), and the "Settings → Models and network → Network" hints inside the provider's network sheet, which stay text because a link would leave an unsaved form.*
4. **Library**:
   - `LoadingState` and `ErrorState` per tab
   - `ImportBanner` → `Banner`
   - `ConfirmRemove` → `ConfirmSheet`
   - Toasts → `Locus.feedback`

   *After #114.*

   *The tabs are done (Skills, Agents, Connectors, local servers, Workflows): type roles and `SupportingText` throughout, `shapes.medium` for the code box, and the "Scheduled" Toast → `Locus.feedback`. `LibraryScreen.kt` itself waits for #121 and #127, which edit it.*
5. **Projects and project editor**: `ToolPolicyRow` shared with Settings and `ProjectChip` → `LocusChip`. (Its "Settings → SSH machines" and "Settings → Permissions" links landed with WP-3.)

   *Done: the projects list, a project's page, the editor and the chat's project sheet have no baseline entries left. Connector switches are `SwitchRow`s, "Allow … without asking?" and "Delete …?" are `ConfirmSheet`s, dividers use `Insets.iconRow`, and the list, the page and the editor show `LoadingState` instead of a blank screen while they load. Two items stay as they are, on purpose: `ToolPolicyRow` isn't shared, because the project's has a fourth option (Same) and a stacked layout, so one row would change one screen or the other; and `ProjectChip` keeps its plain look under the chat's title (now on tokens), because a `LocusChip` with its 48dp target doesn't fit the top bar's title slot. It moves with `RemoteChip` in the Chat PR.*
6. **Workspace and previews**:
   - `NoticeBanner` → `Banner`
   - its `SnackbarHost` and Toasts → `Locus.feedback` (Undo keeps working through `onAction`)
   - `isDark` → `Locus.isDark`, which takes CodeViewer and DocViewers out of the baseline

   *The previews are done: Info banners, `Locus.isDark`, `Emphasis`, `SupportingText`, `documentTypography()` for rendered Markdown, and `IconSize.hero` and `Sizes.readable` for the info card. The PDF page's white paper is the one `design-exception`. `WorkspaceScreen` and the terminal follow once the Linux-in-Workspace PRs land.*
7. **Insights**: `ShareBar` and the tool bar → `Meter`, `Figure` → `KeyValueRow`, and 19 raw dp → tokens.

   *Done: feature/analytics has no baseline entries left. The bar chart, its legend and the approvals bar moved into the design system as `BarChart`, `ChartLegend` and `SplitBar`; `ShareBar` is a `Meter`; the token total uses the new `LocusType.heroFigure` and the figures `LocusType.figure`; the chart's quieter series use `Emphasis.series`; loading and empty fill 60% of the list instead of a fixed 360dp. `Figure` stays three figures across, with label and value read as one item, rather than becoming a `KeyValueRow`: three stacked rows would change the cards' layout.*
8. **Activity**: `FilterPill`/`ChipRow` → `LocusChip(Filter)` and 17 raw dp → tokens.

   *Done: filter chips are `LocusChip(Filter, dotColor)`, the search pill is the shared `SearchField` (Home's copy follows in its PR), rows are 48dp, decision pills are `LocusChip`, and every caption is `SupportingText`. The timeline's fixed time and duration columns are the two `design-exception`s.*
9. **Onboarding**: spinners → `InlineSpinner`, the progress bar → `Meter`, and `IntegrationKeySheet` → the shared one.

   *Done: feature/onboarding has no baseline entries left. Install spinners are `InlineSpinner`s, the step bar and the model download are `Meter`s, the persona choices are `LocusChip(Filter)`, command output sits on `CodeSurface`, and the dividers in the radio and checkbox lists start where the text does (after the 48dp control). `IntegrationKeySheet` stays separate from Settings': onboarding's checks the key as you type and removes without asking, Settings' asks first and offers the vendor's MCP server, so one sheet would change one of them.*
10. **`core/ui` sheets** (`WorkflowSheets`, `TelegramSheet`): spinners → `InlineSpinner`, and switches → `SwitchRow`. `TelegramSheet`'s remote switches, duration chips and spinner moved with WP-3.
11. **Home (`ConversationsScreen`)**: `Pill` → `LocusChip`, 22 raw dp, and the raw `TopAppBar` → `LocusTopBar(subtitle)` if the greeting fits.

    *Done: `ConversationsScreen.kt` has no baseline entries left. The greeting fits: Home's top bar is `LocusTopBar("Locus", status = HomeStatus)`. `Pill` is gone (projects strip → `LocusChip`, the All chats project filter → `LocusChip(Filter)`), the All chats search is the shared `SearchField`, "Delete this chat?" is a `ConfirmSheet`, the launcher's attention mark is a `StatusDot`, the chat menu button has its full 48dp target, and every caption is `SupportingText`.*
12. **Chat, composer, voice and `core/markdown` cards: last.**

    *The composer and voice mode are done: `LocusComposer.kt` and `voice/` have no baseline entries left. The composer sits on `floatingSurface()` (its shadow is the design system's one allowed black, kept in `Composer.kt`), its bar uses `ComposerSizes` (36dp controls in 48dp targets) and the shared `CountBadge`, an active pill is `Tone.Brand.container()`, and disabled controls use `Emphasis.disabled`. The + sheet's rows are `ListRow`s in `CardGroup`s, and Plan mode is a `SwitchRow`. Voice mode's circle is the new `VoiceOrb` (sizes in `VoiceSizes`), "Microphone on" is a critical `LocusChip`, and the approval card's outline uses `Emphasis.toneOutline`. `BarPill` stays its own control rather than a `LocusChip`: it's a 36dp control that holds a provider logo, and a chip's 24dp height would shrink the bar.*
    - `SheetRow` → `ListRow`, and `SwitchRow` → the shared one
    - the chat chips (`RemoteChip`, `PausedChip`, `ReadingChip`, `BudgetMeterChip`, `LinkChip`, `BarPill`) → `LocusChip`
    - `SendWarningDialog`/`SteerDialog`/`ArtifactCard` dialogs → `ConfirmSheet`
    - about 190 raw dp → tokens
    - the raw `TopAppBar` → `LocusTopBar(subtitle)`
    - `Color.White` → `onPrimary`
    - the terminal's and Mermaid's dark checks → `Locus.isDark`

    *Chat's sheets and small parts are done (ChatControlsUi, ModelSheet, RemoteUi, SentSheet, SideQuestionUi, SendWarningUi, HeatUi, MemoryReadUi, ReviewerBlocks, ReadAloud, ShareChat): the tools sheet uses the shared `SwitchRow` in `CardGroup`s, `SendWarningDialog` is a `ConfirmSheet` with the same three ways out, "Forget …?" and "Run on this phone again?" are `ConfirmSheet`s, the model sheet's search is `SearchField`, remote progress is a `Meter`, the checklist ring is `ContextRing(color = live)`, `ReadingChip` is a `LocusChip`, and Toasts go through `Locus.feedback` (or `toastFeedback` outside composition). `ContextRing` takes an optional `color` for a ring that shows progress rather than a level.*

    *After the chat perf and reliability PRs. `core/markdown` is done ahead of it: Mermaid and the artifact card sit on `CodeSurface`, read `Locus.isDark`, use `SupportingText` and `LocusType`, the artifact's "Open in browser?" is a `ConfirmSheet`, and its Toasts go through `Locus.feedback`. The two fixed heights (a diagram's placeholder, the inline preview) and LaTeX's absolute fallback size are its `design-exception`s.*

    *Rows done: `ChatScreen`, the tool, helper, change, verification, receipt, question and file cards, `ChatCode`, `ChatMarkdown` and `TranscriptScroll` have no baseline entries left. The chat's top bar is `LocusTopBar(status = …)` with the project and remote chips under the title; follow-ups, answer options, the task budget and Activity links are `LocusChip`s (Other… is a filter chip); the context bar is a `Meter`; code blocks, tool input and command output sit on `CodeSurface`; the receipt's fields are dense `KeyValueRow`s; Steer is a `LocusSheet`; the file card's and Steer's Toasts go through `Locus.feedback`; the terminal panel and code highlighting read `Locus.isDark`. New in core/designsystem (`ChatParts.kt`): `CompactIconButton`, `FloatingIconButton`, `AccentTileStack`, `UserBubbleShape` and `ChatSizes`. The diff in a change's sheet now fills the sheet instead of stopping at 560dp.*

13. **The rest** (`WorkflowSheets`, Workspace, the terminal, Library, Tasks' switch, `MainActivity`, `AutomationActivity`, the widget).

    *Done: the baseline is empty. `WorkflowSheets`' spinner is an `InlineSpinner`, a yes/no input is a `SwitchRow`, and its captions are `SupportingText`. Workspace and the terminal host their own feedback (until step 1) and show "Moved to Trash … Undo" through `Locus.feedback`; Trash's "Delete permanently?" and the Library's `ConfirmRemove` are `ConfirmSheet`s; the close buttons on terminal tabs and Trash rows are `CompactIconButton`s. Tasks' on/off switch sits beside a row that expands, so it's the new `InlineSwitch` rather than a `SwitchRow`. The terminal's and the widget's fixed sizes are `TerminalSizes` and `WidgetSizes`, and `MainActivity`'s content width is `Sizes.contentMax`. One `design-exception` was added: the browser's tab-count glyph, whose corner scales with the icon. Step 1 (the app-root feedback host) is still open; Tasks, Browser, Workspace and the terminal host their own until it lands.*

Strings (`stringResource`) are extracted module by module after this migration, so each file is touched once.

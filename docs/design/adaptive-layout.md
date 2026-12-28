# Adaptive layout: tablets, foldables and Chromebooks

Status: built 2026-12-18 (#322). Not yet tried on a tablet, a foldable or a Chromebook. Code: `WidthClass.kt` and `Sizes` in `Tokens.kt` (core/designsystem), `ListDetailScenes.kt`, `PaneKeys.kt`, `AppNavigation.openFromHome`, `closeDeleted` and `closeChat`, and `MainActivity` (app), `ChatLockGate` (core/ui), `ChatPane.kt`, `ChatShortcut.kt` and `ChatFrame.kt` (feature/chat).

Google Play's Tier 3 "Adaptive ready" requirements (state through rotation and folding, multi-window, keyboard, mouse) and where Locus meets each are in [adaptive-ready-tier3.md](adaptive-ready-tier3.md).

Before this, every screen was a phone column at most 840dp wide in the middle of the window, and home and a chat were never on screen together.

## Width classes

`windowWidthClass()` reads the window's width (`LocalWindowInfo.containerSize`) and `widthClassOf` sorts it by Material's breakpoints:

| Class | Width | Layout |
|---|---|---|
| `Compact` | under 600dp (`Sizes.mediumWidth`) | one screen at a time, edge to edge, as on every phone |
| `Medium` | 600 to 839dp | one screen at a time, as on a phone, with more room |
| `Expanded` | 840dp (`Sizes.contentMax`) and wider | home's list and its chat side by side, if the window is tall enough |

Two panes need height too: `twoPaneOf(width, height)` (and `windowTwoPane()` for the window now) is true only at expanded width **and** at least 480dp tall (`Sizes.twoPaneMinHeight`, Material's medium height). A phone in landscape is about 915 × 411dp: expanded by width, but two columns of headers and composers in 411dp leave no room to read, so it stays one screen at a time, as before. A 1280 × 800 tablet or Chromebook window gets two panes.

The class and the two-pane check follow a resize (a Chromebook window, split screen), a fold and a rotation.

## Two panes

The layout is Nav3's own scene API, with no extra library: `ListDetailSceneStrategy` and `CappedSceneStrategy` are `MainActivity`'s `NavDisplay` scene strategies. Home's entry is tagged as the list (`ListDetail.list`) and the chat's as the detail (`ListDetail.detail`) in their metadata.

- **Back stack ends with home and a chat** (`[…, Home, Chat]`): one scene, `ListDetailPanes`. Home on the start side at `Sizes.listPane` (360dp, a phone's width, so home reads as on a phone), a hairline, the chat in the rest. Each keeps its own view model and saved state, since each entry draws its own content.
- **Back stack ends with home**: the same scene with `NoChatOpen` in the chat pane ("Pick a chat, or start a new one"). The scene's key is the same with or without a chat, so picking or closing one doesn't move the list.
- **Anything else** is one screen, at most 840dp wide and centred, as every screen was before. That covers a chat opened from somewhere else (`[Home, Tasks, Chat]`), a chat opened over another chat (a fork, a notification) and every other screen, including screens opened from home while a chat is beside it (`[Home, Chat, Settings]`; back returns to both panes).
- **Compact, medium, and expanded but short** (a phone in landscape) take the third rule for every stack, so they look and move exactly as before.

**Picking a chat on home** (a row, a search result, a Needs-you card, Start) goes through `AppNavigation.openFromHome`. Beside home at expanded width it replaces the chat that's open there, so picking chat after chat doesn't pile them up behind back. Picking the chat that's already open changes nothing; a search result in it jumps to the message on the same screen, with what is typed there kept (voice mode closes, since it would cover the message), and picking the same result again jumps again. Everywhere else it opens on top. Every other way into a chat (a notification, a shortcut, "Fix with …", Tasks, Library, Projects, a moved draft) opens on top too. A chat that is open already comes up instead of opening twice ([one screen per chat](unified-agent-chats.md)).

**The open chat's row** on home, in All chats and in search results shows as selected: `ListRow(selected = true)`, on the scheme's secondary container inside its card, and TalkBack says "selected". `ListDetail.openChatId` picks it from the back stack: the top chat while it sits right above home and the two panes show. One screen at a time no row is marked and no row has a selected state, as before. While All chats is selecting chats, the checks show instead.

**The soft keyboard lifts only the pane being typed in.** `ListDetailPanes` follows which pane holds focus and consumes the IME inset in the other (`consumeWindowInsets`), so typing in the chat lifts its composer while home's ask bar stays at the bottom, and the other way round. With focus in neither pane, neither is lifted. The dock's cards take a share of the height their own pane has left (`ChatDockFrame`), so they follow the same rule.

**Deleting on home the chat open beside it** (its row menu, or a selection in All chats) closes it too (`AppNavigation.closeDeleted`), so the chat pane goes back to "Pick a chat" rather than saying the chat is gone. Home has no archive.

**Rotation, folding and process death** keep the open chat: it's the top of the saved back stack. Going from two panes to one with `[Home, Chat]` on the stack shows the chat full screen; going back shows both again. Only the layout changes there, not the screen, so no page slides in (`sameScreen`, `pageMotionUnlessRelayout` in `MainActivity`'s transitions): the new layout shows at once.

## Back

- **System back and the predictive back gesture** leave the pair for the screen under home. The two-pane scene's previous entries are those under home, so the gesture previews that screen, and `NavDisplay` pops once for each of the two entries. With home at the bottom of the stack there's nothing to preview, and back leaves the app as it does from home alone. Back never leaves home with an empty chat pane.
- **The chat pane has no back arrow** (`LocalDetailPane`, read by `ChatHeader`): the list it would return to is already on screen.
- **What closes a chat from inside it** (a deleted agent chat, the Back button of a chat that's gone, declining a locked chat's unlock beside home) goes through `AppNavigation.closeChat`: it pops that chat only while it's the top entry, and the empty pane shows beside home. An agent chat's delete ends after the delete itself, so by then another chat may have taken its place beside home, or the chat closed already (deleted on home too); then nothing moves, and the app never closes. One screen at a time, with the chat on top, it is back as before, which leaves the app when the chat is the only screen.
- **A chat that's gone** (deleted before it opened) has no back arrow beside home, as a chat's header has none; its Back button closes it.
- **A locked chat beside home** asks to unlock as anywhere else. The user cancelling the prompt (its cancel button, or back) closes the chat, so the pane goes back to "Pick a chat"; a failed attempt or a lockout keeps the lock screen with its Unlock button, home beside it. Its lock screen has no back arrow there. One screen at a time, a cancel keeps the lock screen and its back arrow, as before. Only the user's own cancel does (`DeviceAuthOutcome.DECLINED`); a prompt that times out or that Android dismisses (Locus going to the background) leaves the lock screen.
- Back inside either pane goes first to what that pane has open: All chats on home, an edit or the Aside switch in a chat.

## Width caps

- One screen alone: at most `Sizes.contentMax` (840dp), centred (`CappedScene`).
- The two panes use the whole window.
- In a chat, the transcript's rows and the dock (cards and composer) keep to 840dp in the middle of the chat pane (`centringInset` in `ChatTranscriptList`, `ChatDockFrame`). The list still scrolls from anywhere across the pane. This only shows when the chat pane is wider than 840dp (a chat pane on a wide Chromebook window); on phones and in a single 840dp screen nothing changes.
- The header spans the pane.

## Keyboard

With a hardware keyboard, in Locus's chats and coding agents' chats alike (`ChatShortcut.kt`, mapping in `chatShortcutFor`):

| Keys | Does | Where |
|---|---|---|
| Ctrl+Enter, Ctrl+numpad Enter | What the send button does, only while it's enabled; it never types a new line | the composer and home's ask bar |
| Esc | What the stop button does, while a turn runs. Otherwise: beside home, nothing (it never leaves the app); one screen at a time, what it did before (closes the keyboard, goes back) | anywhere in the chat |
| Ctrl+K | Search chats (All chats with the search field focused), when there are chats | anywhere on home; beside home, in either pane |

Plain Enter is unchanged: a new line in a chat, Send in home's ask bar. Shortcuts with Shift, Alt or Meta held aren't shortcuts, and a key held down acts once: its autorepeats (`repeatCount` above 0) are no shortcut, so holding Ctrl+Enter sends one message. Chats have no search of their own, so Ctrl+K is home's.

Beside home the two panes are one window (`PaneKeys`). The two-pane scene sees Ctrl+K before either pane does and passes it to home as its `searchKey`, so it works with the cursor in the chat's composer. Esc that nothing took would become Android's back, which from there leaves the app; `MainActivity.onKeyDown` takes it while the two panes show. The chat sees Esc first, so Esc while a turn runs still stops it. Back inside a pane (All chats, an edit) is then the back gesture or button, not Esc.

Plugging in or unplugging a hardware keyboard doesn't recreate the activity (`android:configChanges="keyboard|keyboardHidden|navigation"` on `MainActivity`), so what's typed and the open screen stay as they are; Compose reads the new configuration.

Compose delivers keys to what has focus. With nothing focused (a row was just tapped), the composer's Ctrl+Enter and the chat's Esc-to-stop don't arrive until something has focus; beside home, Ctrl+K and Esc still go to `MainActivity.onKeyDown`, so they work and Esc stays in the app.

## Screenshots

`AdaptiveScreenshots` (feature/chat) renders the two panes with a chat, with the chat's row marked on home and with the empty pane at 1280×800 (light and dark), the two panes with the keyboard open in the chat (`FakeKeyboard` in core/screenshot hands the window an IME inset; `ListDetailPanes(typingIn = …)` stands in for focus), a chat and home at 700dp, a chat pane at 1280dp showing the centred transcript, and the chat at 360dp. `ComponentScreenshots` renders `ListDetailPanes` and a selected `ListRow` (`list-row-selected`). `ListDetailPanesTest` (core/designsystem) checks that the keyboard lifts only the focused pane and that only the open row is selected for TalkBack. The wide sizes are `Variant.wide` in core/screenshot; `snap` still renders `Variant.phone` by default. `Variant.foldable` adds a foldable's 1:1 and 4:3 inner displays and its 10:16 outer display, each with its own height; `AdaptiveScreenshots` renders home and a chat at those sizes as the app lays them out (`adaptive-fold-home-chat`, `adaptive-fold-home`).

## Not done

- The navigation rail, and two panes for other lists (Projects, Tasks, Library, Settings).

## Try it on a tablet or Chromebook

- [ ] Phone in landscape: one screen at a time, as before.
- [ ] Landscape tablet: home and a chat side by side; picking other chats swaps the right pane; back leaves the app (or returns to the screen under home).
- [ ] Rotate to portrait with a chat open: the chat full screen; back to home; rotate back: both panes.
- [ ] Chromebook: resize the window across 840dp; the layout follows.
- [ ] Ctrl+Enter sends once even when held, Enter makes a new line, Esc stops a running turn; beside home, Esc otherwise does nothing and Ctrl+K in the composer opens home's search.
- [ ] Delete the open chat from home's row menu and from a selection: the empty pane shows.
- [ ] Delete an agent chat from its menu while it's beside home: the empty pane shows, the app stays open. Pick another chat before the delete ends: that chat stays open.
- [ ] The open chat's row on home and in All chats is highlighted, and TalkBack says "selected"; on a phone no row is.
- [ ] Type in the chat: its composer rises with the keyboard, home's ask bar stays at the bottom; type in home's ask bar: only it rises.
- [ ] Open a locked chat beside home and cancel the prompt: "Pick a chat" shows. On a phone, cancelling keeps the lock screen.
- [ ] Open a deleted chat's link beside home: no back arrow, and Back shows "Pick a chat".
- [ ] Split screen with voice mode listening: tap the other app; voice mode pauses and the mic indicator goes off. Tap Locus: it listens again.
- [ ] Connect or disconnect a hardware keyboard with text in the composer: no restart, the text stays.
- [ ] Type in a chat's composer and scroll the transcript up, then fold or unfold: the text and the place in the transcript stay.
- [ ] Scroll a chat's transcript up with a mouse wheel while a reply streams: it stays where you scrolled.

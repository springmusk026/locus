# Adaptive ready (Tier 3) for Google Play

Status: code done 2026-12-20 (#662). Not yet tested on a foldable, a tablet or a desktop window. The layouts themselves are in [adaptive-layout.md](adaptive-layout.md).

## Sources

- Google Play blog, "Elevating apps: New adaptive quality standards on Google Play", 18 Nov 2026 (https://developer.android.com/blog/posts/google-play-adaptive-quality-standards). From April 2027, new apps and updates must meet Tier 3 of the adaptive app quality guidelines for foldables and include 3 foldable screenshots. From August 2027, new apps and updates must target API level 37 (Android 17). Games get their own large-screen rules (the blog's companion post for games; Tier 3 for games from August 2027).
- Tier 3 checklist, "Adaptive ready" (https://developer.android.com/docs/quality-guidelines/adaptive-app-quality/tier-3), read 2026-12-20.
- Android 17 behaviour changes for apps targeting 37: on large screens (smallest width 600dp and up) Android ignores orientation, resizability and aspect-ratio limits, and apps can no longer opt out of that.
- Foldable screenshots: 1:1 and 4:3 unfolded inner displays and a 10:16 portrait folded outer display, optionally 16:10 landscape (https://developer.android.com/google/play/requirements/screenshots-android-cli, read 2026-12-20).

## Tier 3 tests

| Test | Status | What Locus does | Where |
|---|---|---|---|
| T-Config_Orientation | Done, needs owner test on device | No activity sets `screenOrientation`, `resizeableActivity="false"`, `maxAspectRatio` or a `PROPERTY_COMPAT_ALLOW_*` opt-out, and no code sets `requestedOrientation`, so Android 17's rule changes nothing. Every screen draws edge to edge and follows the window's width class; at expanded width and 480dp tall, home and a chat show side by side. The foldable renders (below) show no letterbox, overflow or cut content. | `app/src/main/AndroidManifest.xml`, `WidthClass.kt`, `ListDetailScenes.kt` |
| T-Config_State | Done, needs owner test on device | Typed text: the chat composer, home's ask bar, the browser's address bar, settings, the task editor and the voice screen keep theirs in `rememberSaveable` or a view model. Fixed in #662: the saved-prompt editor's text, the workflow editor's fields, inputs, checks, tools and where it's kept, Settings' backup-model picker and helper-model sheet (now kept open too), a task's test event, a skill import's name and a project's model sheet were in plain `remember`. Since 2026-12-25 the forms that ask for values keep them too: a workflow's, research's (with its budget) and a saved prompt's (`rememberFormValues`), and how often a workflow is to run, each kept for that workflow or prompt only, so another one's form opened after Android closed Locus starts empty, and Locus's explanation before Android's calendar prompt (`PhoneRequestHost.kt`). Scroll: lists use `rememberLazyListState`/`rememberScrollState`, which are saved. Fixed in #662: a chat's transcript snapped back to the newest message after recreation, because its follower (`TranscriptFollower`) started over; it's saved now, through process death too, and what the restored transcript already showed doesn't count as new (no "jump to latest" for it). The browser's pages and their back and forward history live in the app-wide `AgentBrowser`, outside the activity, so they survive recreation as they are. The terminal's sessions are app-wide too. No media playback beyond voice mode's speech. | `TranscriptScroll.kt`, `PromptSheets.kt`, `WorkflowSheets.kt`, `ModelsSettings.kt`, `ExtrasSettings.kt`, `TriggerUi.kt`, `SkillsTab.kt`, `ProjectEditorScreen.kt` |
| T-Config_Combinations | Done, needs owner test on device | The above has no order dependence: everything is restored from saved state or a view model on every recreation. | |
| T-Multi-Window_Functionality | Done, needs owner test on device | No minimum size, no orientation lock, layouts down to 360dp wide and the 10:16 outer display. | |
| T-Multi-Window_Focus | Done, needs owner test on device | Nothing stops at `ON_PAUSE`; Compose keeps drawing while Locus is resumed but not in front, and streaming replies keep updating. | |
| T-Multi-Window_Resources | Done in code, needs owner test on device | Voice mode lets go of the microphone (and stops speaking) when another app becomes the top resumed activity and goes on by itself when Locus is in front again. Waiting for a tap (after a silence, a failure, an approval only a tap answers), it stays waiting: coming back doesn't turn the microphone on or read the approval again, and nothing it would say or hear meanwhile starts while another app is in front ([voice-mode.md](voice-mode.md)). `MainActivity.onTopResumedActivityChanged` sets `AppInFront`; below Android 10 resume and pause do. Composer dictation uses the system recognizer's own activity, so Locus never holds the microphone for it. | `AppInFront.kt`, `MainActivity.kt`, `VoiceSession.inFront`, `VoiceModeScreen.kt` |
| T-Camera_Preview | Not applicable | Locus has no camera preview and no CAMERA permission: "Take photo" hands off to the camera app (`TakePicture`). | |
| T-Media_Projection | Not applicable | No `MediaProjection`. | |
| T-Keyboard_Input | Done, needs owner test on device | `MainActivity` handles `keyboard|keyboardHidden|navigation` itself, so connecting or disconnecting a hardware keyboard doesn't recreate it; Compose reads the new configuration, and no resources or code depend on the keyboard type. Ctrl+Enter, Esc and Ctrl+K are in [adaptive-layout.md](adaptive-layout.md#keyboard). | `AndroidManifest.xml` |
| T-Mouse_Trackpad_Basic | Done, needs owner test on device | Every clickable is a Compose clickable, which a mouse click reaches. Replies are in a `SelectionContainer` (drag or double-click to select). Fixed in #662: a mouse wheel scrolling a chat's transcript up while it followed the newest message was pulled back to the end, because only a drag counted as the user's scroll; a vertical wheel over the transcript list now counts too (`followsWheel` on `ChatTranscriptList`). A wheel over the composer or the dock, and a sideways scroll of a code block or table, leave following alone. Horizontal rows (chips, code blocks, tables) use `horizontalScroll`, which takes a horizontal wheel or a trackpad swipe. | `TranscriptScroll.kt`, `ChatMarkdown.kt` |
| T-Stylus_Basic | Done, needs owner test on device | A stylus acts as touch in Compose. | |
| T-Stylus_Text_Input | Done, needs owner test on device | Text fields are Compose text fields, which accept stylus handwriting on Android 14+ by default; nothing turns it off. | |

Not done: an agent's question form in a coding agent's chat (`ExternalQuestionCard`) keeps its typed values in plain `remember`. Its values are typed per field and don't fit a Bundle as they are.

## Screenshots

`Variant.foldable` in core/screenshot renders a foldable's 1:1 inner display (800 × 800dp), its 4:3 inner display in landscape (960 × 720dp) and its 10:16 outer display (400 × 640dp). `AdaptiveScreenshots` (feature/chat) renders home with a chat at each, laid out as the app lays them out (`adaptive-fold-home-chat`, `adaptive-fold-home`). These are layout checks only, in gitignored build folders. They aren't Play store screenshots.

## Owner to do

- [ ] Run the Tier 3 tests on a real foldable and a tablet, or on Android Device Streaming: rotate, fold and unfold, resize in split screen and in a desktop window, minimise and restore, with text typed in a chat and in Settings, and a chat scrolled up.
- [ ] Split screen with voice mode listening: tap the other app, check Android's microphone indicator goes off; tap Locus, it listens again.
- [ ] Connect and disconnect a hardware keyboard with text typed: the app doesn't restart and the text stays.
- [ ] Mouse and trackpad: click through home, a chat and Settings, select a reply's text, scroll the transcript and a wide table.
- [ ] Capture the foldable store screenshots on a real foldable or on Android Device Streaming: 1:1 inner, 4:3 inner, 10:16 folded outer, and optionally 16:10.

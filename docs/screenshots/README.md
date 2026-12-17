# Screenshots

The pictures in the README and the store listings (`fastlane/.../phoneScreenshots`, numbered in store
order). They are taken on a real phone by an instrumentation test, `StoreScreenshotsTest`
(`app/src/androidTest/kotlin/dev/locus/screenshots`), from demo content only: a scripted model at
`llm.test` (no key, no network for the model), demo chats and files, and an in-process coding agent.
Nothing personal and no key is on any of them.

| File | What it shows |
|---|---|
| `chat-code.png` | A reply with highlighted code, and the files the agent sent in the compact Files list |
| `coding-agent.png` | Claude as a coding agent: its plan, collapsed steps and a permission card with the diff |
| `needs-you.png` | Home: Needs you with an approval, a question, a scheduled task's proposal and its result |
| `terminal.png` | The Linux terminal with tabs and the extra-keys row |
| `browser-panel.png` | The agent's browser above the chat, with the answer under it |
| `workspace.png` | The workspace: the Linux card, connected folders and files |
| `model-picker.png` | The model sheet: providers, models, coding agents and the on-device model |
| `connectors.png` | Library → Connectors with remote MCP servers |
| `insights.png` | Insights: a week of tokens, speed and use by model |

## Taking them again

1. Connect a phone with USB debugging on and the screen unlocked. Its Locus Debug data is wiped, as by
   every instrumentation test; the release app (`dev.locus`) isn't touched. The phone's language and
   theme are used (the test asks for dark).
2. Run:

   ```sh
   ANDROID_SERIAL=<serial> tools/store-screenshots.sh [play-dir]
   ```

   It runs the test (about 10 minutes; one screen: add `#<method>` to the class, e.g. `#terminal`), pulls the shots from `/data/local/tmp/locus-shots`, crops the
   status and navigation bars and writes `docs/screenshots/*.png` and the numbered F-Droid copies. With
   `play-dir` it also writes Play Store JPEGs there (no alpha, padded to 1:2, 1080×2160).
   `SKIP_RUN=1` only pulls and crops the last run's shots. It needs adb and ffmpeg.

   The test alone: `./gradlew :app:connectedDebugAndroidTest -Pandroid.testInstrumentationRunnerArguments.class=dev.locus.screenshots.StoreScreenshotsTest -Pandroid.testInstrumentationRunnerArguments.storeScreenshots=true`.
   Without `storeScreenshots=true` the class is skipped, so the nightly instrumentation run never takes them.
3. Look at every picture before committing: the browser shot loads a real page
   (docs.python.org), and the terminal and workspace install Linux (Alpine, about 4 MB) on first use.

The test also saves `activity.png`, `tasks.png` and `subagents.png`, which aren't in the set. `subagents` isn't ready: in its shot the turn's steps (the two helpers) stay folded.

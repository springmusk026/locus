# Voice mode: design

Status: v1 shipped in 0.1.5, *not yet tried on the phone*. Roadmap: "Voice mode" under Product and platform; research: [product C2](../research/product-platform-2026.md#c-competitor-features).

v1 is a hands-free loop on Android's own speech services: the system speech recognizer, the normal agent in the current chat, and the system text-to-speech engine. It adds no network service and no library. Since then the voice (not the listening) can be [the user's own](#your-own-voice), from a provider they choose; off by default.

Code:
- `feature/chat/.../voice/VoiceSession.kt`: the loop as a pure, single-threaded state machine (listening, sending, working, speaking, approvals, barge-in, pauses, errors), with `BargeIn` and `hearError`.
- `feature/chat/.../voice/VoiceTurn.kt`: one message joined across recognition sessions, and when it goes ([Pausing to think](#pausing-to-think)).
- `feature/chat/.../voice/VoiceAwake.kt`: the screen staying on, the timer, and the vibration when the microphone goes off by itself.
- `feature/chat/.../voice/VoiceApprovals.kt` and `VoiceApprovalFlow.kt`: which approvals voice may answer, what is said, and how answers are parsed.
- `feature/chat/.../voice/AndroidVoice.kt`: the Android adapters `SystemEars` (SpeechRecognizer), `SystemMouth` (TextToSpeech) and voice mode's use of `VoiceFocus` (audio focus, `core/data/.../speech/VoiceFocus.kt`); `EarsRoute.kt`: which recognizer is asked, for which language, and what is tried next; `EchoText.kt` and `VoiceAway.kt`: comparing with its own voice, and leaving during a call.
- `feature/chat/.../voice/SpeechWatchdog.kt`: notices a speech engine that died in the middle of a text; also used by read aloud.
- `feature/chat/.../ReadAloud.kt`, `ReadAloudSystemVoice.kt`, `SpokenText.kt`, `ReadAloudViewModel.kt`, `ReadAloudBar.kt`, `ReadFrom.kt` and `ReadAloudControls.kt`: [read aloud](#read-aloud).
- `feature/chat/.../Dictation.kt`, `ComposerDictation.kt` and `DictationStrip.kt`: [dictation in the message box](#dictation-in-the-message-box), on the same `SystemEars` (its words go to an `EarsListener`); `voice/MicTurn.kt`: who has the microphone.
- `feature/chat/.../voice/VoiceModeScreen.kt`: the full-screen UI, the microphone permission, and `voiceView` (chat state to loop input).
- `SpeechText.forVoice` (feature/chat): the reply as voice mode says it.
- `ApprovalFlag` and `ApprovalRequest.flags` (core/agent `AgentLoop.kt`): why a call asks, set where approvals are made.
- `VoiceSettings` (core/model), Settings → Voice (`feature/settings/.../VoiceSettingsPage.kt`).
- Ways in: the mic's long-press and "Voice mode" in the composer's + sheet (`LocusComposer.kt`); the Voice launcher shortcut and the **Talk to Locus** quick settings tile (`VoiceTileService`, the same `LaunchActions.VOICE`) open a new chat with `ChatRoute(voice = true)` (`MainActivity.kt`; [ways in](android-bridge.md#ways-in)).

Tests: `VoiceSessionTest`, `VoiceApprovalsTest`, `VoiceViewTest`, `SpeechTextTest` (feature/chat); `VoiceTileServiceTest`, `VoiceTileLockTest` (app); `AgentLoopTest` and `TaintTest` check the flags (core/agent).

## Research (read 2026-11-02)

Each item says what the source says and what Locus does with it. Quotes are from the linked pages.

### SpeechRecognizer

- [`SpeechRecognizer`](https://developer.android.com/reference/android/speech/SpeechRecognizer): "This class's methods must be invoked only from the main application thread." "The caller MUST invoke destroy() … when it is no longer needed." "The implementation of this API is likely to stream audio to remote servers to perform speech recognition. As such this API is not intended to be used for continuous recognition, which would consume a significant amount of battery and bandwidth." "The application must have Manifest.permission.RECORD_AUDIO permission to use this class."
- `createOnDeviceSpeechRecognizer(Context)` and `isOnDeviceRecognitionAvailable(Context)` were added in API 31. "If this method returns false, SpeechRecognizer.createOnDeviceSpeechRecognizer(Context) will fail." `checkRecognitionSupport` and `triggerModelDownload` (API 33) can ask about and fetch on-device language models.
- Error codes: `ERROR_SPEECH_TIMEOUT` ("No speech input"), `ERROR_NO_MATCH`, `ERROR_RECOGNIZER_BUSY`, `ERROR_INSUFFICIENT_PERMISSIONS`, the network errors, and on API 31+ `ERROR_LANGUAGE_NOT_SUPPORTED` ("not available to be used with the current recognizer"), `ERROR_LANGUAGE_UNAVAILABLE` ("supported, but not available currently (e.g. not downloaded yet)") and `ERROR_SERVER_DISCONNECTED`.
- [`RecognizerIntent.EXTRA_PREFER_OFFLINE`](https://developer.android.com/reference/android/speech/RecognizerIntent) (API 23): "indicate whether to only use an offline speech recognition engine … Depending on the recognizer implementation, these values may have no effect." `EXTRA_PARTIAL_RESULTS`: "The server may ignore a request for partial results in some or all cases." `EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS`: "it is extremely rare you'd want to specify this value", generally only with `EXTRA_SEGMENTED_SESSION` (API 33).
- [`RecognitionListener`](https://developer.android.com/reference/android/speech/RecognitionListener): `onPartialResults` "may be called zero, one or multiple times"; `onRmsChanged`: "There is no guarantee that this method will be called."

Locus: one recognition session after another while someone is talking, never a stream left open. It uses the on-device recognizer on API 31+ when `isOnDeviceRecognitionAvailable` says there is one. Otherwise it uses the system recognizer with `EXTRA_PREFER_OFFLINE`. If the on-device one reports a language error, Locus falls back to the system recognizer. If offline-only fails with a language or network error, Locus drops the offline request. A language chosen in Settings is given up last ([The language it listens in](#the-language-it-listens-in)). Each fallback changes the engine line on screen. Partial results and the level are shown when the recognizer sends them; the screen works without either. For a message it asks for a longer silence and for parts, as hints only ([Pausing to think](#pausing-to-think)); for approval answers it sets neither and the recognizer ends the turn. `triggerModelDownload` is left for later (see below).

### TextToSpeech

- [`UtteranceProgressListener`](https://developer.android.com/reference/android/speech/tts/UtteranceProgressListener): "The callbacks specified in this method can be called from multiple threads." `onDone`: "All audio will have been played back by this point for audible output … guaranteed to be called after onStart". `onStop(utteranceId, interrupted)` (API 23) is "called when an utterance has been stopped while in progress or flushed from the synthesis queue … if a client calls TextToSpeech.stop() or uses TextToSpeech.QUEUE_FLUSH". `onError(String, int)` replaces the deprecated one-argument form.
- [`TextToSpeech`](https://developer.android.com/reference/android/speech/tts/TextToSpeech): `setAudioAttributes` (API 21), `setSpeechRate` ("1.0 is the normal speech rate"), and `getVoices` / `setVoice` (API 21).

Locus: `SystemMouth` posts every callback to the main thread. It splits long text into chunks under `getMaxSpeechInputLength` and treats the last chunk's `onDone` as "finished speaking". A stop (`onStop`) ends nothing by itself, because the loop already knows it stopped the voice. Speech uses `USAGE_ASSISTANT` and `CONTENT_TYPE_SPEECH`. The speed comes from Settings → Voice and also applies to read-aloud. The voice and engine are Android's own Text-to-speech settings, which Settings → Voice opens. Locus doesn't keep its own voice list.

### Audio focus

- [Manage audio focus](https://developer.android.com/media/optimize/audio-focus): "Call requestAudioFocus() immediately before starting to play". `AUDIOFOCUS_GAIN_TRANSIENT` is for when "you expect to play audio for only a short time and you expect the previous holder to pause". On a transient loss "your app should duck … or pause playing but otherwise maintain the same state … be prepared to resume". On a permanent `AUDIOFOCUS_LOSS`, "To restart playback, the user must take an explicit action". Delayed focus gain: "a request made when the focus is locked returns AUDIOFOCUS_REQUEST_DELAYED. When the condition … no longer exists, such as when a phone call ends, the system grants the pending focus request". Automatic ducking "isn't useful when playing spoken content … the app should pause instead". Android 15: an app "cannot request audio focus unless it's the top app or running a foreground service".
- [Android 17 background audio hardening](https://developer.android.com/about/versions/17/changes/bg-audio): playback, focus requests and volume changes from the background "must have a visible activity or must be running a foreground service". Apps targeting 37 also need a foreground service with while-in-use capabilities. Restricted focus requests return `AUDIOFOCUS_REQUEST_FAILED`.

Locus: one `AUDIOFOCUS_GAIN_TRANSIENT` request for the whole session, with delayed gain. Other apps' music pauses while you talk with Locus. A call (transient loss, or a delayed grant) pauses voice mode, which goes on by itself when the call ends; an interrupted reply is read again from the start. A permanent loss waits for a tap. "Can duck" losses (notification sounds) are ignored. A recognizer may take focus itself as it starts listening, so a transient loss within two seconds of starting to listen is ignored. A call later in the turn ends recognition with an error, and the loop stops until a tap. Voice mode runs only while its screen is visible, so the Android 15 and 17 rules are met without a service.

### Android 17 assistant audio

- [Android 17 features](https://developer.android.com/about/versions/17/features), "Dedicated Assistant volume stream": "Android 17 introduces a dedicated Assistant volume stream for Assistant apps, for playback with USAGE_ASSISTANT … Assistant apps with access to the new MODE_ASSISTANT_CONVERSATION audio mode can further improve the volume control consistency."
- [`AudioAttributes.USAGE_ASSISTANT`](https://developer.android.com/reference/android/media/AudioAttributes) has been in the platform since API 26: "for audio responses to user queries, audio instructions or help utterances".
- [`AudioManager.MODE_ASSISTANT_CONVERSATION`](https://developer.android.com/reference/android/media/AudioManager) (added in 36.1): "should only be used by applications that introduce an interactive assistant communication … the calling app must be allowed to manage assistant audio (see canManageAssistantAudio())". `canManageAssistantAudio()` (37.2) says: "To request access, use Settings.ACTION_MANAGE_ASSISTANT_AUDIO."

Locus: TTS and the focus request use `USAGE_ASSISTANT` on every version. On Android 17 voice mode is on the Assistant volume, so you can mute media and still hear Locus. Locus doesn't set `MODE_ASSISTANT_CONVERSATION` in v1. It needs a special access the user grants in Settings, `canManageAssistantAudio` is newer than Locus's compile SDK, and the mode changes routing for the whole phone. Revisit it with the assistant role ([product P5](../research/product-platform-2026.md#p-android-platform)).

### Microphone and foreground services

- [Foreground service types](https://developer.android.com/develop/background-work/services/fgs/service-types): `microphone` needs `FOREGROUND_SERVICE_MICROPHONE` and the `RECORD_AUDIO` runtime permission. "The RECORD_AUDIO runtime permission is subject to while-in-use restrictions. For this reason, you cannot create a microphone foreground service while your app is in the background".
- [While-in-use restrictions](https://developer.android.com/develop/background-work/services/fgs/restrictions-bg-start) (Android 14+): "if your foreground service needs a while-in-use permission, you must call Context.startForegroundService() or Context.bindService() while your app has a visible activity". The exemptions include a service started by "an app which provides the VoiceInteractionService".

Locus: v1 adds **no microphone foreground service**. It listens only while the voice screen is in front. Leaving it (ON_STOP) pauses voice mode and the microphone, and a tap goes on. The agent keeps running in the existing `specialUse` AgentService as usual. `RECORD_AUDIO` is declared in feature/chat's manifest and asked for the first time voice mode opens, with an explanation and an App info link if it was refused. Dictation in the message box listens the same way, only while its composer is on screen and Locus is in front ([below](#dictation-in-the-message-box)). Hands-free listening with the screen off would need a `microphone` service started from the visible screen. That waits for the assistant role, whose `VoiceInteractionService` is the documented exemption.

### Barge-in

- [Pipecat interruptions](https://docs.pipecat.ai/pipecat/fundamentals/interruptions): when the user speaks over the bot, "Each processor cancels its processing task", TTS "stops, and the service clears its text buffers", and the transport drains unplayed audio. "Only the words actually spoken are committed to the assistant context." It suggests `MinWordsUserTurnStartStrategy(min_words=3)` "so brief utterances like 'okay' or 'yeah' don't interrupt the bot" ([interruption strategies](https://docs.pipecat.ai/server/utilities/turn-management/interruption-strategies)). The interruption-strategy API itself is deprecated in favour of user-turn strategies.
- [OpenAI Realtime VAD](https://developers.openai.com/api/docs/guides/realtime-vad): server VAD "automatically chunks the audio based on periods of silence"; semantic VAD "uses a semantic classifier to detect when the user has finished speaking"; `interrupt_response` and `create_response` are "only used in speech-to-speech conversations".

Locus: barge-in by tap always works: tapping the circle while Locus talks stops the voice and listens. Barge-in by voice (Settings → Voice, on by default) keeps one recognition session open while Locus talks. It interrupts only when the recognizer hears at least two words that are not in what Locus is saying (`BargeIn`). This min-words rule doubles as an echo guard: on a speaker the recognizer hears Locus's own voice, and those words are ignored. Chinese and Japanese have no spaces, so over a reply or a status their characters count instead: at least four that Locus isn't saying, three of them in a row, so a character or two of its own voice misheard interrupts nothing. A recognizer writes the same words its own way, so both texts are made alike first (`EchoText`): numbers count for nothing ("3月15日" comes back as "三月十五日"), and Traditional characters become Simplified (Android 10 and later, which have the converter). Over any prompt (an approval, a permission, a question) both rules must hold, so Chinese or Japanese can't answer by barge-in more easily than before; a question is answered after it is read, or by a tap. A side effect matters for safety: the "allow" in the approval prompt can never be picked up as an answer. The chat transcript already holds the full reply, so nothing is truncated. Only the speech stops.

## The loop

`VoiceSession` is pure. `SystemEars`, `SystemMouth` and `VoiceFocus` call it on the main thread, and tests drive it with fakes and a fake clock.

1. **Listen.** The microphone is on only in the Listening phase, and only then does the screen show "Microphone on". The live level (from `onRmsChanged`) scales the circle, and the partial transcript shows under it, with when it goes and **Send now**. When the message is whole is [below](#pausing-to-think).
2. **Send.** What was heard goes through the chat's own `send`, the same call the composer makes. It uses the same model, tools, approvals, budget, taint and prompt cache, and the message appears in the chat. Send warnings (the model can't take it) and heat holds stop voice mode with "Check the chat"; Android 17's local-network prompt runs as for typing. If no run starts within 10 s, voice mode says so.
3. **Work.** The circle breathes and the title says what the agent is doing (`toolActivity`). With spoken status on, the first tool is said ("Working on it. Running a command.") and later changes at most every 15 s. The mic stays off while the agent works. `SpeechRecognizer` isn't meant for continuous listening, and an open mic during a long task costs battery and privacy. Tapping the circle opens it for one turn.
4. **Mid-task notes.** Anything said while the agent works goes through the same `send`. The runner queues it for the next step boundary, like typing in the composer (#55). Voice mode says "Got it. Locus will read that after this step." An open `ask_user` question is read aloud, with its options, and the next thing said answers it.
5. **Speak.** When the run ends, the chat's latest reply is spoken by `SpeechText.forVoice`. It uses read-aloud's filter (no Markdown, thinking, links spelled out, code or tables), drops the "Code block." and "Table." markers, and stops near 900 characters at a sentence end with "The rest is on the screen." Narration between steps and tool calls are separate chat items and are never spoken. A run that ends with an error says the error. If the reply doesn't reach the chat within 4 s of the run ending, voice mode says so.
6. **Again.** With "Listen after each reply" on (the default), it listens again. Otherwise it waits for a tap.

## The language it listens in

Read 2026-12-26: [`RecognizerIntent.EXTRA_LANGUAGE`](https://developer.android.com/reference/android/speech/RecognizerIntent#EXTRA_LANGUAGE) is optional, a BCP 47 tag such as "en-US", for recognizing "in a language different than the one set in the `Locale.getDefault()`". Since Android 12 a recognizer answers `ERROR_LANGUAGE_NOT_SUPPORTED` ("not available to be used with the current recognizer") or `ERROR_LANGUAGE_UNAVAILABLE` ("supported, but not available currently (e.g. not downloaded yet)"). The language-switch extras (API 34) may have no effect, and may report an error when a model isn't downloaded, so Locus doesn't use them.

By default Locus names no language, and the recognizer listens in its own. Many people read an app in one language and speak another, so taking Locus's language for theirs would break voice for them. Settings → Voice → **Language to listen for** → *The same as Locus* names it, for voice mode and dictation. It is named with a region: the phone's own for that language ("es-MX") or else the likely one (`recognizerLanguage`).

When the language can't be recognized, `EarsRoute` goes on: the on-device recognizer, the system's kept offline, the system's (these two only on a phone that has one), each with the language, then the same three without it, where voice mode is as if no language had been chosen. The engine line then says that it listens in its own language. Before Android 12 there is no language error, so a recognizer that fails before it starts is asked again without the language. A network error doesn't give the language up. Dictation in the message box goes through the same steps. Where it falls back to the phone's own dictation screen, that can only say that it failed: Locus opens it once more without the language and leaves it out until the chat is reopened.

The recognizer's language changes nothing about what counts as an approval: the answer words, the confirm step and the word rule over prompts stay the same.

## The app that listens

Status: built 2027-01-01 (#984, the recognizer part), tested with Robolectric's recognizer; *not tried on a phone*. Settings → Voice → **Speech app** lists the phone's recognition services (`RecognizerApps`, core/data) after **Automatic**, which is the default and works as before.

- [`createSpeechRecognizer(Context, ComponentName)`](https://developer.android.com/reference/android/speech/SpeechRecognizer) (read 2027-01-01) wants the caller to check with `PackageManager.queryIntentServices` first that the service exists, so `SystemEars` looks it up each time it makes a recognizer.
- **Nothing else listens in its place.** A chosen app is asked to stay offline, then without that, then without the language (`EarsRoute`), and no other app after it. When it is gone, or Android doesn't let it use the microphone, voice mode and dictation say so and point to the setting, and dictation doesn't open the phone's own dictation screen instead, which may be another app's. The screen names the app.
- The choice is kept in `VoiceSettings.recognizer` and goes into backups with the other voice settings. On a phone without that app the setting shows it as gone.
- **The on-device recognizer's calls** (`createOnDeviceSpeechRecognizer`, `isOnDeviceRecognitionAvailable`) are marked as deprecated in an Android that isn't released yet, in favour of `createSpeechRecognizer` with `EXTRA_PREFER_OFFLINE` (read 2027-01-01). Automatic still asks for them first, because only they promise that the audio stays on the phone. Where they are missing or fail, the system's recognizer asked to stay offline is next already, so nothing has to change when they go.

## Pausing to think

Status: built 2026-12-23 (#838), tested on virtual time; *not tried on a phone*.

A recognizer ends its session at the first pause, after a second or two, and voice mode used to send whatever it had. Now `VoiceTurn` joins the sessions, and Settings → Voice → **When to send** says when the message is whole:

| Setting | The message goes |
|---|---|
| When I pause | When the recognizer ends its session, as before |
| After a longer pause (default) | 4 s after the last new word |
| When I tap | Only at a tap |

With any of them **Send now** or a tap on the circle sends at once, and holding the circle sends when it is let go, however long the pauses. Approval answers, a coding agent's permissions and questions, and the short session for a stop word are outside this: they end with the recognizer's session, so a "no" can't be joined to later words. A stop word said alone acts at once.

### What the recognizer honours (read 2026-12-23)

- [`RecognizerIntent`](https://developer.android.com/reference/android/speech/RecognizerIntent) has three lengths: `EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS`, `…POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS` and `…MINIMUM_LENGTH_MILLIS`. All say "depending on the recognizer implementation, these values may have no effect" and "certain values may cause undesired or unexpected results". Developers report them ignored ([a plugin's issue](https://www.github.com/pbakondy/cordova-plugin-speechrecognition/issues/113): 10 s asked, 2 to 3 s given); those reports are old, and nothing current was found either way.
- `EXTRA_SEGMENTED_SESSION` (API 33) gives results in parts through [`onSegmentResults`](https://developer.android.com/reference/android/speech/RecognitionListener) in one open session, ended by `onEndOfSegmentedSession`. It too "may have no effect".
- `onPartialResults` "may be called zero, one or multiple times".

So Locus asks for both with a message, because a recognizer that listens keeps the microphone open through the pause, and works the same without: every session's end is only the end of a part.

### Rules

- **The pause counts from the last new word** (partial results), not from the session's end, so a slow or a patient recognizer doesn't add to it. 4 s leaves room for a 3 s pause.
- **Between two sessions** the next one starts in the same callback, but the microphone is closed for a moment and a word said right then can be lost. Only a recognizer with segmented sessions avoids that.
- **Someone who starts again just before the time is up** isn't cut off: the recognizer's words come first. A sound that is no word holds the message for at most 10 s. A recognizer that reports neither sounds nor partials is asked for its last words before the message goes.
- **No words lost**: a session that ends with "no match" after showing words keeps the shown ones. "Busy" between sessions is tried again after 250 ms.
- **Never twice**: once a message goes the recognizer is cancelled and what it still says is dropped, also when a new session has started meanwhile (`SystemEars.stale`). A recognizer that repeats its earlier parts in the final result isn't added again.
- **No endless listening**: in "When I tap", 30 s without a word turns the microphone off. So does one message of 5 minutes (a television). A session with no new words for 60 s is ended. The words are kept on screen, nothing is sent, and a tap goes on. The phone vibrates when the microphone goes off by itself (Android's touch feedback setting turns that off).

### The screen stays on

Voice mode listens only while it is visible, so the screen going off ended the conversation. `KeepScreenOn` uses Compose's [`Modifier.keepScreenOn`](https://developer.android.com/develop/background-work/background-tasks/awake/screen-on) (read 2026-12-23), which "keeps the screen on only while your app's window is visible" and needs no permission. It is there while voice mode listens or talks, and for up to 10 minutes while the agent only works. It is gone when voice mode waits for a tap, is paused, failed or ended, and the phone's own timeout applies again. In a pocket nothing is said, so the microphone and then the screen go off after 30 s. Reading aloud with the phone locked is #839.

## Dictation in the message box

Status: built 2026-12-27 (#977), tested with Robolectric's recognizer; *not tried on a phone*. The mic in the box of a Locus chat, of home and of a coding agent's chat listens in place. It used to open the phone's own dictation screen (`ACTION_RECOGNIZE_SPEECH`), which ends at the first pause.

### What Android says (read 2026-12-27)

- [`SpeechRecognizer.stopListening`](https://developer.android.com/reference/android/speech/SpeechRecognizer#stopListening()): "Speech captured so far will be recognized as if the user had stopped speaking at this point", and a client must wait for the results or an error before it starts again. So Stop waits for the last words (2 s at most).
- [`onResults`](https://developer.android.com/reference/android/speech/RecognitionListener#onResults(android.os.Bundle)) has "the results for the full speech since `onReadyForSpeech`"; `onSegmentResults` has one part of a segmented session, "any number of times" until `onEndOfSegmentedSession`. [`EXTRA_SEGMENTED_SESSION`](https://developer.android.com/reference/android/speech/RecognizerIntent#EXTRA_SEGMENTED_SESSION) (Android 13) "may have no effect", so dictation works with or without it, as voice mode does.
- [Sharing audio input](https://developer.android.com/media/platform/sharing-audio-input): since Android 10 an app that loses the microphone "continues to run, but receives silence", with no error. The app that records can ask whether it is silenced, but here that is the recognizer, not Locus. "Two ordinary apps can never capture audio at the same time", the one "with a UI on top receives audio", and "the call always receives audio" while `AudioManager.getMode()` is `MODE_IN_CALL` or `MODE_IN_COMMUNICATION`.
- The reference marks `createOnDeviceSpeechRecognizer` and `isOnDeviceRecognitionAvailable` as deprecated in a coming version, in favour of `EXTRA_PREFER_OFFLINE`. They work in every released one. Voice mode uses the same path, so both change together.

### How it works

- **A tap on the mic** listens. A strip over the box shows "Microphone on", Stop and the words being said. The words are not in the box yet, because they can still change, so typing never meets them.
- **Each final part goes into the box at once, at the cursor**, with the spaces it needs. Nothing selected is replaced. The box saves its draft as with typing, so a closed app loses at most the words still in the strip; leaving the chat puts those in the draft too. A message given back to the box meanwhile stays, and the words go after it.
- **A pause only ends a part.** `Dictation` starts the next session, or goes on in a segmented one. Words shown and then given up on are kept. A recognizer that repeats its earlier parts adds only what is new: one whose first partial after a part already has all of them. Words the user says twice grow up to that instead, and stay. The result of a whole session (`onResults`) is taken as Android documents it, with everything since the session began.
- **Stop** waits for the last words; a second tap doesn't. **Send** puts the words being said in the box and sends the message with them. What the recognizer still says after that is dropped.
- **It stops, with the words kept**, when Locus is left, another app is in front (split screen), another app takes the audio focus, a call goes on, voice mode opens, a reply is read aloud or another text comes into the box (Edit on a message, or the end of an edit; the words go into the text they were said for) (`MicTurn`), after 60 s without a word, and after 30 minutes. When it stops by itself the strip says why and the phone vibrates. A rotation listens on, unless Stop was tapped. It never starts by itself when the user comes back.
- **Another app that records without audio focus and without coming to the front can't be noticed**: the recognizer hears silence, and the 60 s end it.
- **The microphone is asked for at the first tap.** Refused, the strip says what it is for, with Allow microphone (Android's question, or Locus's settings once Android asks no more) and the phone's own dictation, which needs no permission.
- **The phone's own dictation screen** also stays for a phone with no recognizer that works in place: it opens instead, and from then on until the chat is reopened.
- **With text in the box the mic stands beside Send**, to go on dictating; not while a task runs in a Locus chat, where the row is full. While the agent waits for an answer typed there, the mic stands beside Stop, then Send.
- **TalkBack** reads "Stop dictation" and "Microphone on" on the mic. The words being said aren't announced, as the recognizer would hear them.

**On question cards** (built 2027-01-01) the same mic stands in the answer field: of a Locus question with "Other…" or in the full-screen browser, and of a coding agent's text fields. `CardDictation` gives the cards the message box's dictation through `LocalAnswerDictation` (core/ui), set by `ReadAloudHost`. Words go after what the field holds, and Send takes along what is being said, then checks the form. There is no mic for a question that surely asks for a password or key (`SecretAsk`), in a form with such a field, in a field for an address, and on the card voice mode shows, which voice mode fills in itself.

## Approvals by voice

The approval card stays on the voice screen with Allow and Deny buttons, so a tap always works. It is made of the chat card's parts ([what the card says](approvals-waiting.md#what-the-card-says)); it comes first, right under the microphone's sign, and the circle shrinks and stands under it. Nothing that is heard or said meanwhile stands above the card or changes how far the screen scrolls, so its buttons stay where they are while it waits; a coding agent's permission or question does the same where the screen scrolls. When only a tap may answer, the circle shows a hand and isn't a button, so a tap on it can't be taken for the answer.

Voice may answer only a **plain Ask-level request**: one whose tool is set to Ask, with no other reason to ask. `AgentLoop` now records why a call asks, as `ApprovalRequest.flags`:

| Flag | Set when | Voice |
|---|---|---|
| (none) | The tool's policy is Ask | Allowed |
| `TAINTED` | The run read outside content and the call could carry data out or persist it ([taint](taint.md)) | Tap only |
| `MUST_CONFIRM` | The tool demands confirmation for these arguments: payment-like clicks, form submits, large uploads | Tap only |
| `SKILL_SCOPE` | Outside a loaded skill's manifest ([skill manifests](skill-manifests.md)) | Tap only |
| `ESCALATED` | A workflow approval point, or a helper's parent limits | Tap only |
| `reviewerNote` set | The safety reviewer looked and didn't clear it | Tap only |
| flags `null` | A request not built by `AgentLoop` (unknown) | Tap only |
| The spoken line isn't all of it | It has more lines, an address (spoken as "link"), a command with anything but words in it (`ls > notes`, `ls -la`: a voice doesn't say the signs), a sign outside a sentence's own punctuation, a character that can't be seen, or a message, note, change or other value only the card shows | Tap only |
| `memory_save` / `memory_forget` | Any memory change, whatever made it ask (with "Ask before saving to memory = Always" it's a plain Ask) | Tap only |

A memory change is tap-only because voice reads only the one-line summary ("Remember “coffee”"), while what gets saved is the whole note ([memory approval](memory-approval.md)). Voice says "This changes what Locus remembers, and the note is on the screen, so it needs a look and a tap. Tap Allow or Deny on the screen." and leaves the card pending; the voice screen's card shows the memory, summary and the whole note, as the chat's card does.

For a request voice may answer, it says "Locus wants to: Run: npm test. Say allow, or deny." Saying "allow" (or yes, okay, go ahead) doesn't approve. Locus asks "To allow it, say confirm. Or say no.", and only "confirm" approves. "Deny", "no", "don't allow" or "cancel" deny at once, with no confirmation, because denying is safe. A negation always wins ("don't allow" denies), and "yes no" is unclear. An approval may hold only words for yes or confirm and a few that add nothing ("please", "it"): with any other word Locus asks again. Answers over six words are conversation, not answers. Two unclear answers in a row hand the approval to the screen.

Voice mode speaks in Locus's language and understands answers in it (docs/design/localization.md, "Voice mode"; for the recognizer's own language see [The language it listens in](#the-language-it-listens-in)): in Spanish it says "Locus quiere: Ejecutar: npm test. Di permitir o rechazar.", and "permitir" then "confirmar" approves. The English words are always understood too. Words match without accents ("si", "nao"); Chinese has no spaces, so its words count wherever they are in what was heard (an approval still may hold nothing else), and a negation before an allow or confirm word ("no permitir", "不允许") still denies. The tool's line is the approval card's, in the same language. The voice uses the language when the phone's text-to-speech engine has it, else the engine's default.

A tap-only request is read with its reason ("Locus read outside content during this task, so this needs a tap. Tap Allow or Deny on the screen."). Nothing said changes it, and the card shows the reason in caution colour. An approval answered on screen while voice mode asks about it cancels the spoken prompt.

## Coding-agent chats (#787)

Voice mode over a chat with Claude Code, Codex, OpenCode, Kiro or any other [external agent](external-agents.md). It is the same `VoiceSession`, recognizer, voice, screen and settings; only what feeds it differs. `agentVoiceView` (feature/chat `agents/AgentVoice.kt`) maps `ExternalChatState` to `VoiceAgentView`, as `voiceView` does for a Locus chat, and `VoiceMode` takes that view instead of a chat's state.

**Ways in.** The composer's mic (long-press), "Voice mode" in the + sheet (also while the agent works, when the bar shows Stop instead of the mic), and arriving by the Voice shortcut or the Talk to Locus tile in a chat that is then given to an agent. The tile and shortcut themselves still open a new Locus chat: they can't know which agent, project or machine is meant.

**What is read aloud.**
- The agent's last message of the turn, through `SpeechText.forVoice`. Thoughts, tool output and narration between steps are never read.
- Code blocks, diffs and tables are left out. When some were, or the turn changed files, one short sentence after the reply says so: "There's code on the screen." or "It changed 3 files; they're on the screen."
- A path is said as its file name: `feature/chat/src/Foo.kt:12` is "Foo.kt".
- When queued messages go straight on as the next turn, the finished turn's answer is still read; it is not lost because the agent never looked idle.
- Opened (or recreated by a rotation) while the agent writes its answer, voice mode waits for that answer: what it waits after is the reply before the running turn's own message (`VoiceAgentView.turnBaseline`), not the half-written one.
- Any address (`ssh://…`, `git@host:path`, `www.…`, not only web links) is said as "link".
- Credentials aren't said: replies, permission titles, questions and their choices, the choice or text voice filled in and says back, and the agent's errors are cleaned as described in [What is never said](#what-is-never-said), a match said as "a secret" in the app's language. The cards still show everything as it is, and the card gets the real value of a choice voice picked (#828).
- A turn that ends another way says how: stopped, refused, hit its limit, or failed with the agent's error.
- A turn the SSH connection dropped in ([When the SSH connection drops](external-agents.md#when-the-ssh-connection-drops)) still counts as running while Locus reconnects ("Reconnecting to Claude Code" as its status), so voice doesn't say it finished or start listening. When reconnecting ends, back or given up, it says "The connection dropped during this turn. Check it in the chat before you send it again." Voice never sends it again; Send again is on the chat's banner. An idle reconnect only shows its status.

**Long turns.** Status comes from the running tool's kind ("Running a command", "Editing 3 files"), never its title or arguments. The first is said at once, later ones only when it changed and at least 45 s after the last, and "Still working" after 2 minutes of the same. "Say what it's doing" turns all of it off; the screen always shows it.

**Stopping and interrupting.** A **Stop** button is on the voice screen while the agent works. By voice, while a turn runs, a whole utterance that is a stop word ("stop", "stop it", "cancel", and the app language's) stops the turn; "please", "now", "ok", "okay" and "just" around an English one are allowed ("please stop", "stop now"), and the app language's list has its own polite forms. To an agent that isn't working, "stop" is a message like any other ("Go on or stop here?" "Stop."). The microphone stays off during a long turn, as in a Locus chat, but it opens for one short session after each spoken status, and there only a stop word counts: a television in the room can't put words in the queue. A tap on the circle opens it for a message. A stop word over a reply (also the finished turn's answer read while the queue's next turn runs) only ends the reading, never the turn; over a spoken status it stops the turn.

**Speaking while the agent works.** It goes through the chat's own send, so it joins the [queue](external-agents.md#queued-messages): "Got it. Claude Code gets that when it's done." The voice screen shows the oldest waiting message and how many wait, with **Send now** (or **Stop & send**), the same action as on its bubble. Sending from voice mode leaves the composer's own text and attachments alone.

**Permissions: allowing always takes a tap.** A misheard word or a voice in the room must not run a command. A coding agent's request carries none of `AgentLoop`'s flags, so Locus can't tell a harmless one. It is therefore not an `ApprovalRequest` in the view at all, but a `VoiceGate`, for which `VoiceAgent` has `deny` and `fill` and no way to allow: the guarantee is in the type, not in a check. Voice says what is asked ("Claude Code asks to run: npm test. To refuse, say no. Allowing needs a tap on the screen.") and listens once; the refusing word isn't the prompt's last, so its own echo isn't taken for a no. A clear no picks the agent's "reject once" option (`denyOption`), and Locus's own Deny only for Locus's own question (`ExternalPermission.fromLocus`); an option whose id another option of a different kind shares is never picked, so "no" can't answer "reject always" or an allow even when an agent gives two options one id (#833). When there is no such option, the request is cancelled. Anything else, "yes" included, leaves the card waiting. A stop word said there, in English or the app's language ("stop", "cancel", "detente"), is a no too. "Denied." is said only when a request was still waiting; one answered on its card meanwhile just lets voice mode go on. The card is the chat's own `PermissionCard`, with the agent's options. The same goes for Locus's own question before a write to the agent's settings.

**Questions: spoken answer, tapped Send.** The question and its choices are read out. When the form is one choice or one short text, what is said is filled into the card (the chat's own `ExternalQuestionCard`), Locus repeats it, and **Send is a tap**. A choice is matched by its words, a unique part of them, or its number ("two", "the second", "la segunda", "第二个": numbers, ordinals and words said around them are resources in each language, English always too); an answer with a negation ("not now") never matches by containing a choice's words. Anything else goes into the form's own text field when it has one (Claude's "Other"). Each fill sets only that field and empties the other one voice could fill, and reaches the card even when it is the same as the last (fills are numbered), so the same answer said again after a tap changed it goes back in; fields voice doesn't fill keep what the user set. An agent can phrase an approval as a question ("Delete the branch? Yes / No"), and Locus can't tell those apart, so no answer leaves by speech alone. Longer forms and links are only announced, and a link's address isn't read. A question that asks for a password, token or key takes no spoken answer at all: it is announced without its words ("Claude Code asks for a password, token or key. Enter it on the screen; voice doesn't take it."), the microphone stays off, `voiceFill` refuses it too, and it is typed on the card. Which questions those are is `SecretAsk` (core/data), in two levels:
- **Certain** (`SecretLevel.CERTAIN`, `AcpElicitation.secret`, `AcpElicitField.Text.secret`): password, passphrase, passcode, pwd, token, secret, credential, PIN, OTP, API, access, private or secret key, 2FA, verification, one-time, recovery or backup code, CVV, seed phrase; contraseña, clave de acceso, secreta, privada or API, credencial, código de verificación or acceso; senha, palavra-passe, chave de acesso, API, privada or secreta, credencial, credenciais, código de verificação or acesso; 密码, 口令, 令牌, 密钥, 私钥, 秘钥, 凭据, 凭证, 验证码, 访问码, 助记词, 通行码, 授权码, 安全码, 动态码. In the request's message, title or description, or a text field's name, title or description, in any of these languages whatever the app's own is, and in mixed text ("Ingresa tu API key", "请输入 GitHub token"). The text is normalised first: case, accents ("contrasena"), full-width forms, zero-width and other format characters, separators, and camelCase or snake_case names ("dbPassword", "api_key", "claveAcceso"). Everything the earlier English pattern matched still matches (it is still checked, so "max_tokens" stays a secret's name). Words that make a name only together ("access code") count within one sentence, so "Need access? Code is in the repo." isn't certain; a colon, a comma, "…" and a new line don't end one ("2FA: code" is certain). "Pass code", "pass word" and "pass phrase" in two words also end at those and at a dash, and don't count when "pass" is a verb ("Should I pass code to the parser?", "Does this pass code review?") or the second word goes on ("pass word_count"). Such a question is still maybe, so voice takes a choice but no free text (#864). A certain field is also masked on the card, with its warning, and so is the only text field of a request whose own words are certain (`AcpElicitation.masks`); a certain question stays refused by voice even when it is a pure choice.
- **Maybe** (`SecretLevel.MAYBE`, voice only): a bare key, clave, llave, chave, code or código, any 密 outside the words above, a few password words of other languages (mot de passe, Passwort, Kennwort, wachtwoord, hasło, şifre, пароль, パスワード, 暗証番号, 비밀번호, 암호), or words mostly in a script other than Latin and Han. Codes, keys and strings that also name a part of a program are maybe too: authentication, auth, login or security code, SSH, signing or encryption key, 2FA or MFA alone, and connection string (cadena de conexión, string de conexão, 连接字符串). Voice never takes a spoken text for such a question. When it has a choice (also Claude's choice plus "Other"), the question is read with its choices and a choice can be said; words that name no option are missed, never typed into "Other". With only a text answer it is announced, not read ("Claude Code asks something that may be a password or key. Answer it on the screen; voice doesn't take it."). The card isn't masked, so "Which key binding?" stays an ordinary field.
Ordinary questions stay voice-fillable: "Which database?", "¿Qué nombre le pongo al proyecto?", "Qual é o nome do projeto?", "项目叫什么名字？". A notification's quick reply (`QuestionReplies`) doesn't look at either level: it is typed, not spoken, and offered as before.

**When the agent can't take a message.** `VoiceAgentView.blocked` stops the loop with the reason and what helps: not signed in, not installed, Linux missing or another protocol version (Back to the chat), or ended, timed out or disconnected (Reconnect, in place). The loop goes on by itself when the state clears. An agent that is still starting is not blocked: the message waits for it, as from the composer.

**The screen.** At a large font, or on a short screen (under 480 dp high, a phone on its side) with a card or Stop to show, the whole voice screen scrolls, so the orb, Stop, the card and End voice mode are all in reach. Voice mode starts only once Settings → Voice has been read, never on defaults the user may have changed.

**Microphone and privacy.** Everything above is inside the same `VoiceSession`, so split screen, background, calls, rotation and the lock behave as in "Exiting and pausing". Only the text of what was said goes to the agent.

**Limits.** In conversation, "yes" said to an agent that asked something in its reply is a message like any other. What the agent may then do is still decided by its own permission mode; one set to skip permissions doesn't ask, by voice or by keyboard.

## Read aloud

Status: built 2026-12-28, Read from here and the buttons outside Locus 2027-01-01 (#839), unit-tested; *not tried on a phone*. Left out until the owner says yes: a foreground service, and the permission it needs, to read on for certain while the phone is locked.

**One reader for the app.** `ReadAloudViewModel` belongs to the activity, so a reading goes on when another chat or screen opens and when the phone is turned, and ends when Locus is closed. Another reply takes the place of the one before. It follows Settings → Voice for the chat it came from while it reads, whichever chat is open. When the own voice is switched off or changed, or the chat moves to a model on this phone, the request and the piece fetched ahead are cancelled, nothing more goes to that provider, and it reads on from the sentence with the voice that applies now. Another own voice is asked after 1.5 seconds, because Settings saves the model's name as it is typed. Under the reply, "Reading…" (or "Paused") and Stop stay as they were.

**The bar** (`ReadAloudBar`, put there by `ReadAloudHost` in `MainActivity`) is at the top, under the status bar, and takes its own room: the screen starts below it. So it lies over nothing, and the bottom, where the composer, the keyboard and the waiting banner are, stays as it is. It shows the chat's title (a tap opens it), "3 of 12" paragraphs or "Paused", back, pause, forward, speed and close. Below 360dp or at a large font the title has a row of its own, which goes while the keyboard is open. On a low screen (under 432dp left over the keyboard, as on a phone 640dp high) the whole bar makes way for the chat until the keyboard closes; the reading goes on. The three player buttons keep their order in right-to-left languages, as Material asks for media controls ([its bidirectionality page](https://m1.material.io/usability/bidirectionality.html), as quoted by [GTK #2469](https://gitlab.gnome.org/GNOME/gtk/-/issues/2469); found by search on 2026-12-28, the page itself couldn't be read).

- **Pause** keeps the place. `TextToSpeech` can't pause, so Locus stops it and later queues the text again from the sentence that `onRangeStart` named last. An engine that doesn't tell ("only called if the engine supplies timing information", [reference](https://developer.android.com/reference/android/speech/tts/UtteranceProgressListener), read 2026-12-28) goes on from the paragraph's start; the own voice from its last piece, whose clip is kept.
- **Back** goes to the start of the paragraph, and from its first sentence to the paragraph before. A heading, a list item and "Code block." each count as one. The own voice waits 300 ms after a skip before it asks for speech, so several in a row pay for one piece, and keeps its last three clips in memory (the one before, the one playing, the one after), so going on or stepping back to them costs nothing. They go when the reading ends.
- **Speed** is the one in Settings → Voice, with the same stops (`VoiceSettings.RATES`), and is kept for the next reply and voice mode. The phone's voice says the sentence again with it; the own voice's next piece has it.

**Who has the sound.** Whichever voice reads, Locus holds transient audio focus (`VoiceFocus`, core/data, one class for everything in Locus that is heard or listens). Another app that needs the sound for a moment pauses the reading, and it goes on by itself. So do the own voice's sample in Settings and a sound or video played in the workspace's viewer, which hold the focus only while they play. A call does too with the phone's voice; the own voice stops once the call's screen covers Locus (below), and goes on only after a call that left Locus on screen. Another app's music or video pauses it until the user goes on, as Android [asks](https://developer.android.com/media/optimize/audio-focus) (read 2026-12-28). A pause by the user gives the focus back, except off screen ([below](#from-the-lock-screen-and-a-headset)). Started during a call, it waits for the end of it. Focus isn't asked for again when it comes back: off screen Android refuses that to apps for Android 15 and later. Unplugged headphones pause it until the user goes on (`ACTION_AUDIO_BECOMING_NOISY`, as Android [asks](https://developer.android.com/media/platform/output), read 2026-12-28; no permission needed), and the sample and the workspace's players too; voice mode doesn't listen for it.

**Leaving Locus.** The phone's voice goes on: the engine has the whole text queued and plays it in its own app. This is as before; only reading the code says so, and Android 17 may still mute it (see the checks). The own voice stops, also while it waits for a call to end; paused by the user it stays, silent.

### Read from here

Select text in a reply, then **Read from here** in the selection's toolbar, beside Quote: it reads on from the sentence the selection begins in. Saved replies of a Locus chat and of a coding agent's chat have it, not one still being written. `ReadFrom.annotator` tags each block's text with its place in the Markdown as it is drawn. The paragraphs before that place are counted in the words the reader says, and the selection's first words are looked for around there (`SpokenText.find`), because the reader drops syntax and the screen doesn't. In a table it begins at "Table."; for a selection in code alone it isn't offered. With TalkBack, Read aloud and the bar's Forward do the same.

### From the lock screen and a headset

While a reply is read, `ReadAloudControls` has Android's own `MediaSession` and a media notification with back, pause or play, and forward; Android shows them on the lock screen, and a headset's buttons go to the session. Both end with the reading; swiping the notification away ends it too. They say only "Locus is reading", never the chat or the text. No service, permission or library is added. What Android says (read 2027-01-01):

- Notifications of a media session [need no notification permission](https://developer.android.com/develop/ui/views/notifications/notification-permission) on Android 13+. From there on the buttons come from the session's `PlaybackState`; before, from the notification's actions.
- A headset's buttons go to [the app with a session that last played sound itself](https://developer.android.com/media/legacy/media-buttons) (Android 8+). The phone's voice plays in its engine's app, so Locus plays a tenth of a second of silence when a reading begins. That this is enough is unproven: it needs a phone.
- Android 15+ gives audio focus off screen only to an app with a foreground service. So a pause from the lock screen keeps the focus, and other apps' music stays quiet until the reading goes on, ends, or Locus is opened again. A call in between changes nothing: the focus comes back after it, and Play pressed during the call waits for its end. After another app took the sound, going on from the lock screen may read without it.
- The own voice doesn't play off screen (above). Paused there and continued from the lock screen, the reply goes on in the phone's voice.
- **Lock Locus and locked chats**: a reply paused off screen then goes on only from Locus, after its lock; the lock screen and a headset can only stop it. Otherwise whoever holds the phone could have a private chat read to them.
- **No promise behind a locked screen.** Without a foreground service Android may freeze or end Locus at any time. The phone's voice then stops at the latest after what it has queued, and the notification stays until it is swiped away or Locus is opened. Reading on for certain needs `FOREGROUND_SERVICE_MEDIA_PLAYBACK`, its declaration in Play and the owner's yes.

### When it ends

**What ends it:** Close or Stop, voice mode, dictation (also the phone's own dictation screen), a run that starts in the reply's chat while that chat is open, the chat's deletion (at once, not after the Undo; a temporary chat is deleted when it is left, so its reading ends there), locking the chat, and Locus's lock screen. With Lock Locus on, reading goes on while Locus is away and ends when it comes back locked, as before. A locked chat that is open can be read; the bar says "A locked chat", and it ends when the session locks.

An engine that dies is noticed as in voice mode ([Exiting and pausing](#exiting-and-pausing)), said once, and the next tap starts a new one. Messages show in the message host of the screen in front (`LocusFeedback.front`), above its composer. The engine is let go when nothing is read.

TalkBack hears "Reading…" or "Paused" as the bar's state. The paragraph is part of its name, because a state that changes is announced at once, over the voice.

Tests: `ReadAloudTest`, `ReadAloudControlsTest`, `ReadAloudEngineTest`, in `QuoteUiTest` Read from here, `ReadAloudViewModelTest`, `ReadAloudBarTest`, `SpokenTextTest`, `FileSoundTest` (feature/workspace), `FeedbackFrontTest` (core/designsystem), `ReadAloudScreenshots`, in `DockInsetsTest` the bar with the keyboard, and in `ComposerDictationTest` voice mode, dictation and runs.

## Your own voice

Status: built 2026-12-23 (#897, step 1), unit-tested against fake servers; *not tried on a phone or against a real service*. Settings → Voice → **Your own voice** lets Read aloud and voice mode speak with a speech model at one of the user's providers. The owner decided on one generic voice in OpenAI's format and no code or preset for any provider. Mistral's format differs (`voice_id`, base64 audio in JSON), so it isn't supported directly. Cloud listening and realtime are later steps.

Code: `OwnVoice` in `VoiceSettings` (core/model), `SpeechClient` (core/llm, the request and its answer), `OwnVoiceSpeech` and `AndroidSpeechPlayer` (core/data `speech/`), `OwnSpeech` (feature/chat: pieces, fetching ahead, handing over), used by `OwnMouth` (voice mode) and `ReadAloud`; `OwnVoiceSection` (feature/settings).

### What servers accept (read 2026-12-23)

| Server | Formats | Input limit | Notes |
|---|---|---|---|
| [OpenAI](https://developers.openai.com/api/reference/resources/audio/subresources/speech/methods/create) | mp3 (default), opus, aac, flac, wav, pcm | 4,096 characters | `model`, `input`, `voice` required; `speed` 0.25 to 4; answers `application/octet-stream`. [Deprecations](https://developers.openai.com/api/docs/deprecations): `tts-1`, `tts-1-hd` and `gpt-4o-mini-tts` shut down **2027-01-06**, and the replacement "can't run on /v1/audio/speech" |
| [OpenRouter](https://openrouter.ai/docs/api/api-reference/tts/create-speech) | pcm (default), mp3, wav, opus, flac; some models refuse mp3 | by model, e.g. 3,000 | some models refuse `voice`, or a `speed` other than 1 ([guide](https://openrouter.ai/docs/guides/overview/multimodal/tts.md)); JSON errors, 402 for no credit |
| [Groq (Orpheus)](https://console.groq.com/docs/text-to-speech/orpheus) | wav only | **200 characters** | its general [API reference](https://console.groq.com/docs/api-reference) says mp3 is the default; the model's page is stricter |
| [AssemblyAI](https://www.assemblyai.com/docs/tts/api-reference/http-api/create-speech-openai.md) | mp3 (default), wav, pcm | 5,000 | accepts `speed` only as 1 |
| [Kokoro-FastAPI](https://github.com/remsky/Kokoro-FastAPI) (self-hosted) | mp3, wav, opus, flac, aac, pcm | splits long text itself | no key by default; a WAV's sizes are placeholders |
| [speaches](https://raw.githubusercontent.com/speaches-ai/speaches/master/src/speaches/routers/speech.py) (self-hosted) | pcm, mp3, wav, flac, opus, aac | none stated | 422 for a speed out of range |

So OpenAI itself is about to leave this format, while others offer it. Settings suggests no model and says that not every provider has speech. These are the servers' documents; none was called.

### The request

- `model`, `input`, `voice` (left out when blank, for models with one voice) and `response_format`, always, because the default differs. Mp3 first; when a 400, 415 or 422 names the format, once more as wav, and that address and model is asked for wav from then on (until Locus restarts). Models that only give raw `pcm` don't work: nothing in the answer says its rate.
- `speed` isn't sent: the player applies the Settings speed (`PlaybackParams`), so it works everywhere.
- At most 200 characters a request, cut between sentences (`SpeechText.chunks`, now also after 。！？); only a longer sentence is cut between words.
- An answer is audio when its first bytes are (MP3 or AAC, WAV, FLAC, Ogg), whatever its content type. It's read into memory, at most 8 MB, played from there with `MediaPlayer`, and never written to disk. A WAV whose size is 0 or a placeholder gets the real one.
- The address, key, extra headers, proxy and certificates are the provider's own ([network](network.md)), so cleartext and private addresses follow the same rules. A redirect isn't followed, so neither key nor text goes elsewhere. The first key only, not the backup keys. A provider whose address was changed outside Locus gets nothing until it's confirmed.
- Only providers in OpenAI's formats are offered. A speech server that isn't a chat provider is added as a Custom provider, with its speech model as the model. A separate address and key just for speech would need its own seal, network settings and vault entries for the same thing.

### Speaking

One piece plays while the next is fetched, never more than one ahead, so little is paid for speech nobody hears. Stopping (a tap, barge-in, a pause, leaving, a call) cancels the request and releases the player in the same call. Audio is `USAGE_ASSISTANT`; voice mode's focus and barge-in are unchanged. In [Read aloud](#read-aloud) the own voice stops when Locus leaves the screen: Android 17 lets an app start no sound from there without a service (above).

When a piece fails, the phone's voice says it and the rest. One message says why and "Using the phone's voice", once per screen until the voice's settings change. After a refused key, no credit, a timeout (20 s for one piece), an answer that isn't audio or any other refusal, the phone's voice is used until the chat is opened again or the setting changes. After no network or a busy service, the next reply tries again.

#### When the speech model is switched off

OpenAI's three speech models go on 2027-01-06, and it has no other for this format ([model retirements](model-retirements.md)). Settings → Voice says so under the voice choice, before and after the day, and offers the phone's voice; the other providers are listed below it. The model's own field says the short form too, because the banner is usually out of view while an ID is typed; the banner coming or going never takes the focus from the field. Only OpenAI's own address counts, so a server of the user's own that serves a `tts-1` has no warning.

From that day a request that answers "no such model" is `SpeechProblem.RETIRED`: the phone's voice says that piece and the rest, one message says the provider switched the model off and where to change it, and the model isn't asked for again until Locus restarts, in any chat. The message is shown once while Locus runs, not once per chat. While OpenAI still answers after the day, the voice goes on.

### What leaves the phone

The text said, after `SpeechText` and `SpeechSecrets` ([What is never said](#what-is-never-said)): replies, and in voice mode also spoken status, questions and approval prompts. `OwnSpeech.say` cleans the whole text before cutting it. The choice in Settings says that replies are sent and may cost money, before it's turned on. The [privacy map](privacy-map.md) shows the provider while it's on. Neither text nor key is logged, and a failure carries no cause.

- **Chats on a model on this phone** always use the phone's voice (`VoiceSettings.forChat`), since those promise that nothing leaves.
- **Temporary chats** use it: their messages already go to a provider, and nothing about the speech is kept.
- **Coding-agent chats** use it too; the setting says so.
- **Lock Locus** takes the chat off the screen, which ends the speech.
- **Backups** hold the setting (provider id, model, voice name); the key follows the vault toggle, as for any provider. Deleting the provider turns the own voice off.

### Cost

The answer is only audio: no tokens and no price, and services charge by character, by second or by token. Locus shows no made-up price, so speech isn't in Insights and doesn't count towards a task budget. Settings says that and points to the provider's own usage page.

## Exiting and pausing

- **End voice mode**: the big button at the bottom, the close icon or Back. The agent's task goes on in the chat.
- **Silence**: after 30 s of listening with nothing heard, counted from the last thing said or the last reply, the microphone goes off and voice mode shows "Didn't hear anything. Tap to talk" until a tap. It never stops listening this way while the agent works. When the recognizer gives up without a reason (`ERROR_CLIENT`), voice mode shows the same message.
- **Audio focus**: see above. A call pauses, and voice mode goes on when the call ends. Opened during a call, it waits the same way: Android delays the grant, and that is never taken for the recognizer's own focus. A question that was being asked, or not answered yet, is asked again afterwards. When Locus leaves the screen during the call (often for the call's own screen), voice mode still goes on by itself if Locus is back in front before the call ends or within 10 s after; opened later than that, it waits for a tap (`VoiceAway`).
- **Half-said messages**: a call, another app in front, leaving, a failure or a rotation keeps what was said and not sent. It shows again when listening goes on, and goes only with more words or a tap.
- **Background**: leaving the screen pauses; a tap goes on. The exceptions are a call (above) and Clock (below).
- **Clock**: a timer or alarm is started without Clock's screen, but some clock apps show it anyway ([timers and alarms](phone-integrations.md#timers-and-alarms)). When Locus leaves the screen within 5 s of asking Clock, it is a pause for another app in front (below), so voice mode goes on by itself when Locus is back. The chat isn't read off screen, so a request that only turns up within 2 s of coming back counts too (`VoiceClock`). Leaving at any other time still waits for a tap.
- **Another app in front** (split screen, a desktop window, another app's activity over Locus): Locus stays on screen and resumed, but it isn't the top resumed activity, so voice mode pauses ("Paused while another app is in front"): the microphone and the voice both stop. It goes on by itself when Locus is in front again, and a reply that was cut off is read again from the start. A tap to talk made meanwhile is kept: once Locus is in front the reply that was cut off is read first, as it would be without the tap, and then the microphone opens (a tap during that reading cuts it short, as any barge-in does). Pausing the voice too, rather than letting it finish, keeps one rule (nothing of voice mode runs while another app is in front) and needs no second kind of half-paused state. The signal is `Activity.onTopResumedActivityChanged` (`AppInFront` in core/designsystem, set by `MainActivity`), not window focus, which Locus's own sheets and dialogs also take. Below Android 10 only the app in front is resumed, so it follows resume and pause there. Waiting for a tap already (after a silence, a failure, an approval only a tap answers), voice mode doesn't pause: it stays as it was, the microphone stays off when Locus is in front again, and the approval isn't read again; a reply or question that arrives meanwhile waits behind a pause and is said once Locus is in front. A pause that needs a tap (another app's music, the background) stays one when Locus comes back to the front (docs/design/adaptive-ready-tier3.md, T-Multi-Window_Resources).
- **Errors**: "busy" retries once, after 250 ms; while Locus talks, a recognizer that is busy again is left alone until the next thing said, and a tap still interrupts. A text-to-speech engine that failed to start is asked again for the next text, so one installed or repaired meanwhile works without reopening voice mode. One that stops working later (its process ended, or it was updated) takes no text and calls no listener: `speak` returns `ERROR` (SDK sources for API 36.1, read 2026-12-26: `TextToSpeech.Connection.runAction`), so Locus starts a new one and says the text once more, or says that it couldn't. One that dies after it took a text calls no listener either (`Connection.onServiceDisconnected` only lets the service go), so `SpeechWatchdog` asks it every 1.25 s whether it is speaking (`isSpeaking`). Four times "no" in a row without a callback in between (3.75 to 5 s of silence), or twelve (15 s) before its first word, and it counts as dead: voice mode goes on as when it refuses a text, a new engine saying the whole text again, once; Read aloud says that it couldn't, and the next tap starts a new engine. A stop, a pause or a call ends the watch with the speech. An engine that hangs while it still says it is speaking isn't noticed. For a missing engine the message has a button to Android's text-to-speech settings. Missing permission, network-only recognizers, missing languages and a TTS engine that can't speak stop the loop with the reason. A tap tries again.

## What is never said

With the phone's voice, Locus says nothing aloud but through one function, `SpeechOut.say` (feature/chat); the own voice has `OwnSpeech.say`, which cleans the same way. Voice mode's `SystemMouth` and Read aloud's `ReadAloudSystemVoice` both call `SpeechOut.say`; the latter gives it pieces of a `SpokenText`, which cleans the whole reply before it cuts it, and is the only thing that makes pieces. A test (`SpeechOutOnlyTest`) fails when any other main source of any module mentions `synthesizeToFile`, or mentions `TextToSpeech` and has a `.speak`, `?.speak` or `::speak`; a bare `speak(…)` inside `with(tts) { … }` would pass it. It cleans the whole text first, then cuts it into the chunks the engine takes and queues them, so a password whose name ends one chunk, or a key a cut would split, is gone before the cut. Voice mode also cleans in `VoiceDevices.speak`, before the text becomes the caption (`VoicePhase.Speaking`), a reply kept to be said again after a pause, what the microphone's words are compared with for barge-in, and what the voice gets. Cleaning again changes nothing, so every layer may.

The cleaner is `SpeechSecrets.clean`, built on `SecretScrubber` (core/agent): its patterns first (values after a credential's name, `Bearer …`, the shapes of well-known keys, private key blocks), then what only matters for speech:
- A URL's user and password after any scheme (`postgresql://admin:pw@host`, `mongodb+srv://…`, `redis://:pw@…`), up to 256 characters, and `user:password@host` with no scheme. They are dropped, so the address stays one word and is said as "link". A password holding an unencoded `/`, `?` or `#`, or a longer user and password, is missed.
- The value of a query name with a credential word (`?token=`, `&api_key=`, `X-Amz-Signature=`): the name's words are split at `-`, `_`, `.` and camel case, so `?author=` and `?keyboard=` are said, but `&sort_key=` counts as a key; a name written as one word counts by its ending (`accesstoken`, `jsessionid`).
- Opaque tokens (`SpeechTokens`): a word of letters and digits that switches between them at least four times (`Tr0ub4dor9`, `a8f3k2m9x1`), unless it is a short hex string (a commit), a duration (`1h30m`), a size (`1920x1080`) or an API version (`v1beta1`); a word with `!@#$%^&*~` inside, letters and digits too, no dot, and shaped like a password: `!`, `$` or `#` between letters and digits (`Summer!2024`), a word, `@` and three digits or more (`Admin@123`), or a piece around the symbol with a third run or a camel hump (`P@ssw0rd!`; `HEAD~1`, `react@18`, `PR#4521`, `user@host01` and `4K@60Hz` are said); each piece of a word between `:`, `/`, `=` and `_`, and after a one-letter flag (`admin:Tr0ub4dor9`, `-pTr0ub4dor9`), checked the same way; and inside any word a run of 16 or more base64 characters that switches at least six times, or 20 or more whose letters are rarely vowels. Names, versions and files stay: `PostgreSQL16`, `python3`, `GPT-4o`, `Qwen3-Coder`, `Llama-3.1-8B-Instruct`, `iPhone15`, `utf8mb4`, `SHA-256`, `ISO-8601`, `UTF-8`, `H.264`, `v2.10.3`, `2026-12-22`, `MainActivity.kt`, `dev.locus.feature.chat`, times and prices. A price without separators has a `$` inside, so it is known by its currency: a whole word made of a known prefix or code, `$` and a number (`US$450`, `R$1500/mês`, `NT$3000`, `450$US`, `US$450~500`) is said (#863). An unknown prefix (`XY$1234`), a price after a name and a colon or equals sign (`admin:US$4500`) or after a flag isn't. A word is a run between spaces, Han, kana, Hangul and full-width punctuation, so a key inside Chinese text is found too. Zero-width characters are removed and full-width letters and digits read as ASCII first, so neither hides a key.
- A value after a credential's name in prose, in English, Spanish, Portuguese and Chinese, mixed text included: "the password is hunter2", "la contraseña es hunter2", "a senha é hunter2", "密码是 hunter2", "contraseña: abc123", "La clave del wifi es casa2024", "你的PIN码是482913", "the PIN is 4096", "your code is 482913", up to five words between the name and its verb ("la contraseña de la base de datos es …"). The value must look like one: letters and digits both, a symbol inside, something quoted, or a number of four digits or more after a password's name; after PIN or PIN码 a number of four digits or more, or letters and digits that switch twice ("A1B2C3"); after a bare "code" only a number of 4 to 10 digits, and not after zip, postal, error, exit, status and the like. An amount with a known unit ("200k", "4096MB") isn't a value, nor is anything after budget, usage, window, cost, length, limit and the like (and their Spanish and Portuguese words). So "the password is wrong", "the token is expired", "la contraseña es incorrecta", "a senha é obrigatória", "密码是必填的", "max tokens is 4096", "the password length is 1024", "the token budget is 200k", "the exit code is 1" and "the reset pin is GPIO0" are said as they are.

A match is said as the app's word for "a secret" (`agent_voice_secret`, also in `SpeechWords.secret` for Read aloud). What voice says it filled in is cleaned and its addresses and paths shortened, but not read as Markdown, so "> 1 GB" stays. Every pattern is linear in the text (possessive or bounded, starting only where its first word does), words are checked one pass each, and one `SecretScrubber` is built per label, so long replies and Read aloud stay cheap.

**Limits.** These are patterns, not a guarantee.
- A password that is a plain word, or plain words ("swordfish", "correct horse battery staple"), is said unless it is quoted or follows `password=`/`password:` as `SecretScrubber` reads it.
- A word with few switches between letters and digits (`hunter2`, `Passw0rd1`, `Summer2024`) is said when nothing names it a password; a short hex password looks like a commit and is said; an all-lowercase random run without digits is said. A commit's full hash is said as "a secret", though it isn't one.
- A password shaped exactly like a price (`US$482913`) is said when nothing names it a password.
- A name that switches often without separators (`Qwen2VL72B`, `IPv4v6`, `A1B2C3`, `C6H12O6`) is said as "a secret". So are a word, `#` and a number (`Order#12345`), a price joined to its name (`Total:US$450`), and a price right after a credential's name ("the token is US$450").
- A credential word in another language, or a value after more than five words, isn't caught by the prose rule.
- A password joined to other text by `-` (`Tr0ub-4dor-9x`), or made of plain words and numbers (`correct_horse_42`), is said.
- The cards, notifications and TalkBack show and read everything as it is; only what Locus speaks is cleaned. What the user says goes through the speech recognizer as said.
- Which questions ask for a secret is a word list too (above): a question that asks for one in other words ("What do you log in with?") is filled by voice like any other.

## Privacy

- On-device recognition is preferred: the on-device recognizer when the phone has one, otherwise the system recognizer asked to stay offline. The screen always names the engine. "On-device recognition" says speech becomes text on the phone. For the system recognizer it gives the recognizer app's name and says it may use its own service.
- A speech app the user chose hears them instead, and no other when it can't ([The app that listens](#the-app-that-listens)).
- No audio from the microphone is stored. Locus never records. The recognizer holds the microphone and Locus receives only text, which goes into the chat like typed text.
- The microphone is on only in the Listening phase, shown by "Microphone on" (and by Android's own privacy indicator). Nothing listens in the background.
- `RECORD_AUDIO` is asked for the first time voice mode opens.

## Settings → Voice

- **Speed** (0.5×–2×), for read-aloud and voice mode.
- **Voice and speech engine** opens Android's Text-to-speech settings.
- **Voice**: the phone's (default) or [your own](#your-own-voice), with its provider, speech model, voice name and **Play a sample**, which says what went wrong when it fails and never falls back.
- **Language to listen for**: the phone's (default), or the same as Locus ([The language it listens in](#the-language-it-listens-in)). Also for the microphone in the message box.
- **Speech app**: Automatic (the default), or one of the phone's recognition services ([The app that listens](#the-app-that-listens)). Also for the microphone in the message box and on question cards.
- **Listen after each reply** (on).
- **Say what it's doing** (on): spoken status.
- **Interrupt by speaking** (on). Turn it off if a speaker setup keeps hearing itself.
- **When to send**: when I pause, after a longer pause (the default), or when I tap ([Pausing to think](#pausing-to-think)).

## Later (out of scope for v1)

### v2: OpenAI Realtime and Gemini Live with your own key

- [OpenAI Realtime](https://developers.openai.com/api/docs/guides/realtime): "The session connects over WebRTC in the browser or WebSocket on the server." The model named is `gpt-realtime-2.1`. "Use POST /v1/realtime/client_secrets to create ephemeral credentials for browser or mobile clients." Sessions take function tools and MCP servers and handle "audio turns, tools, interruptions, and handoffs inside that session"; turn detection is server or semantic VAD (above).
- [Gemini Live API](https://ai.google.dev/gemini-api/docs/live-api): "a stateful WebSocket connection (WSS)". Input is 16-bit PCM at 16 kHz, output is 24 kHz. It supports function calling, and "users can interrupt the model at any time". For client-side connections it recommends ephemeral tokens over API keys.

Plan: a `RealtimeVoice` adapter per provider behind the same `VoiceSession` shape, with the provider's VAD replacing `SystemEars` and its audio replacing `SystemMouth`. Locus is the "server" and holds the BYOK key on the phone. It mints an ephemeral client secret per session where the provider offers one, so the long-lived key never sits in a socket URL. The hard part is the tools. Each realtime function call must go through Locus's own `AgentLoop` authorisation (policy, taint, reviewer, approvals, budgets, the audit log), not a parallel path. Realtime sessions also bill audio tokens at a separate rate, which the budget meter must count. That is the L in "M, then L".

### On-device speech: sherpa-onnx

- [sherpa-onnx](https://github.com/k2-fsa/sherpa-onnx) (Apache-2.0) runs "without Internet connection". It does streaming and non-streaming ASR, Silero VAD and TTS on Android, with Kotlin and Java APIs.

Plan (roadmap "On-device speech"): swap `SystemEars` for sherpa-onnx streaming ASR with Silero VAD, which also gives true echo-aware barge-in from a local VAD instead of recognizer partials. Swap `SystemMouth` for a local TTS model (Kokoro or Piper). The loop, approvals and tests don't change. Models are downloads of tens to hundreds of MB, handled like on-device LLMs (Wi-Fi only by default, `ModelDownloadWorker`).

### Cloud listening (#897, step 2; not built)

Read 2026-12-27; nothing was called. Don't build it against OpenAI's older transcription models. Its [deprecations](https://developers.openai.com/api/docs/deprecations) shut down `whisper-1`, `gpt-4o-transcribe`, `gpt-4o-mini-transcribe` and `gpt-4o-transcribe-diarize` on **2027-02-26** (announced 2026-08-26), and name `gpt-transcribe` or `gpt-live-transcribe` instead. `/v1/audio/translations` goes the same day.

- **Files**: the address stays. The [speech-to-text guide](https://developers.openai.com/api/docs/guides/speech-to-text) sends the file to `/v1/audio/transcriptions` with `gpt-transcribe`, at most 25 MB, as flac, mp3, mp4, mpeg, mpga, m4a, ogg, wav or webm.
- **Fields**: `languages` (a list) replaces `language` ("Don't send both fields"). `prompt` is context about the recording and `keywords` the words to expect.
- **Live audio**: `gpt-live-transcribe`, in a realtime session ([transcription guide](https://developers.openai.com/api/docs/guides/transcription)).
- **Not the same**: "changing only the model ID doesn't preserve every capability". That guide lists word timestamps, `srt` and `vtt` output and speaker labels only under the older models. Voice mode needs none of them.

Other servers in OpenAI's format may keep the older models and the single `language`. Check what they take before choosing the fields.

### Also later

- Hands-free with the screen off: a `microphone` foreground service started from the visible voice screen, or the assistant role's `VoiceInteractionService` exemption. It comes with "Default assistant" (product P5).
- `checkRecognitionSupport` and `triggerModelDownload` (API 33), to offer downloading the on-device language model instead of falling back.
- `MODE_ASSISTANT_CONVERSATION` once Locus can ask for assistant-audio access.

## Phone checklist

- [ ] Long-press the mic in a chat and use + → Voice mode: both open voice mode. The Voice launcher shortcut and the Talk to Locus tile open a new chat in voice mode.
- [ ] First open asks for the microphone; "Not now" closes; refusing then shows "Allow in settings".
- [ ] The engine line names on-device recognition on the S25 (Android 17).
- [ ] Ask a question: partial text appears, the circle follows your voice, the reply is spoken without code or tables, and it listens again.
- [ ] Interrupt a long reply by tapping, then by speaking two or more words. Locus's own voice on the speaker doesn't interrupt it.
- [ ] Start a task with commands: spoken status. Tap and add a note mid-task: "Got it…", and the chat shows it as "Told while working".
- [ ] With Locus in Spanish (Settings → Appearance and language) and Settings → Voice → Language to listen for on "The same as Locus", a command set to Ask: voice says the line in Spanish, "permitir" then "confirmar" approves, and "rechazar" denies.
- [ ] Language to listen for on "The same as Locus", in a language the phone has no speech model for: voice mode still listens, and the engine line says it listens in its own. The mic in the message box works too.
- [ ] A long reply in Chinese or Japanese on the speaker: Locus's own voice doesn't interrupt it, saying a short sentence does.
- [ ] Open voice mode during a call: it is paused, and listens when the call ends.
- [ ] A command set to Ask: "allow" then "confirm" approves, and "deny" denies. In a task that read a web page, a sending call says it needs a tap and voice can't approve it.
- [ ] With "Ask before saving to memory = Always", ask Locus to remember something: voice says the card needs a look, shows the whole note, and "allow" or "confirm" said aloud changes nothing until a tap.
- [ ] Force-stop the speech engine (Android Settings → Apps) in the middle of a long sentence: within about 5 seconds voice mode says the text again from the start. The same during Read aloud: "Reading…" goes and a message says it couldn't.
- [ ] A long reply on a slow or just installed voice: nothing is said twice.
- [ ] Call the phone during a reply: voice mode pauses and goes on after the call.
- [ ] Split screen with another app: tap the other app while voice mode listens. It pauses and Android's mic indicator goes off; tap Locus and it listens again.
- [ ] "Set a timer for ten minutes": it starts without a tap, the reply is spoken and voice mode listens again; also when Clock showed its own screen and you came back.
- [ ] Press Home: it pauses, and the mic indicator goes off. Stay silent for 30 s: the microphone goes off and it says "Didn't hear anything. Tap to talk".
- [ ] In a coding-agent chat, long-press the mic: talk through two turns; replies are read without code or full paths.
- [ ] Ask the agent for something that needs permission: "yes" and "allow" said aloud change nothing, "no" denies it, and Allow works by tap.
- [ ] Have the agent ask a question with choices: say one, it is selected on the card, and it goes only when Send is tapped.
- [ ] During a long agent turn: tap and add a message, see it waiting, tap Send now. Say "stop" after a spoken status: the turn stops. The Stop button does the same.
- [ ] Voice mode with the agent signed out, and with its program ended: it says why, and goes on after signing in or Reconnect.
- [ ] Settings → Voice: speed changes read-aloud and voice mode. On Android 17 the volume keys during a reply change the Assistant volume.
- [ ] Settings → Voice → Your own voice, with a speech server you use: Play a sample. Then a wrong model name, a wrong key and airplane mode: each says what's wrong.
- [ ] Read a long reply aloud with it: no long gaps, the speed applies, Stop and a phone call silence it at once. In voice mode, interrupt it by a tap and by speaking.
- [ ] With a 30 s screen timeout, talk for two minutes with several 3 s pauses: the screen stays on and one message goes, about 4 s after the last word. Note any word lost right after a pause.
- [ ] Say half a sentence and tap Send now: it goes at once, and only once.
- [ ] Hold the circle, talk with long pauses, let go: it goes then. Try it also with "When I tap".
- [ ] With "When I tap", say something and wait 30 s: the phone vibrates and shows the words; tap, add more, tap.
- [ ] Leave voice mode at "Tap to talk", and on a pause: the screen goes off by the phone's own timeout.
- [ ] Say "no" to an approval: it is answered as quickly as before.
- [ ] Turn on airplane mode in the middle of a reply: the phone's voice goes on with the next piece, and one message says why.
- [ ] Read a long reply aloud and open another chat, Settings and home: it goes on, and the bar stays on top. Pause, back, forward and speed work from each.
- [ ] While it reads with the phone's voice: play music (the reading pauses), take a call (the phone's voice pauses, then goes on), unplug headphones (it pauses), and lock the phone or press Home for a few minutes: is the rest heard, and does music that was paused come back at the end?
- [ ] Select words in the middle of a long reply, Read from here: it begins with that sentence; also in a list and after code.
- [ ] While it reads, lock the phone: pause, go on, back and forward from the lock screen. Then with a headset's button, also after another app played music. Close Locus from the recent apps while it reads: does the notification go?
- [ ] Settings → Voice → Speech app: choose each one listed and dictate; uninstall the chosen one: dictation says it's gone.
- [ ] Dictate an answer into a question card with "Other…", in the full-screen browser and on a coding agent's form, and tap Send while still talking.
- [ ] With the keyboard open, at 200% font and in Arabic: the bar covers neither the message box nor the title bar.

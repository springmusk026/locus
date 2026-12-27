# An on-device model that stays silent

A model on the phone can take minutes before its first word, and until 2026-12 the chat only said
"Thinking" for as long as that took. Now, once a loaded model has written nothing for **90 seconds**,
the chat shows "No reply from the model yet" above the composer, with Stop and Switch model. It is part of #984.

Code: `FirstTokenWatch` and `EngineStatusTracker.reply` (core/ondevice), `ModelSilentBanner` and
`ChatViewModel.modelSilent` (feature/chat).

## Rules

- **Nothing stops by itself.** The model may be reading a long chat, and only the user knows whether waiting is worth it.
- **Loading doesn't count.** The wait starts when the engine is loaded, for LiteRT-LM and GGUF models
  alike (`reply` runs the load first). A queue behind another chat's reply doesn't count either.
- **The first output of any kind ends it**, reasoning and tool calls included, as do the reply's end, an error and Stop.
  Each step of a task waits afresh.
- **Only the chat's own replies are watched** (`ChatRequest.chatId`): not summaries, helpers or scheduled runs.
- The wait is timed off the engine's own thread, which a silent native call may be blocking.
- **Switch model** opens the model sheet. Picking another model stops the silent reply, since a run
  keeps the model it started with; picking the same one, or closing the sheet, changes nothing. The new
  model isn't started by itself: it may be a cloud model, and the chat then offers Run again where it
  ends on the user's message.
- TalkBack reads the title once through the chat's status line, wherever focus is.

## Why 90 seconds

Before the first token the phone reads the prompt, so the wait is about the prompt's tokens divided by the
prefill speed. Both engines measure that (`firstTokenMs`, `TurnSpeed.prefillPerSecond`), but keep it in memory only, so
the limit rests on Google's published figures
([Gemma 4 on LiteRT-LM](https://developers.google.com/edge/litert-lm/models/gemma-4), read 2026-12-27):

| Model, CPU | Prefill (tokens/s) | A full 16,384-token window |
|---|---|---|
| Gemma 4 E2B, S26 Ultra | 557 | 29 s |
| Gemma 4 E4B, S26 Ultra | 195 | 84 s |
| Gemma 4 E4B, iPhone 17 Pro | 159 | 103 s |
| Gemma 4 E4B, Raspberry Pi 5 | 51 | 321 s |

The last column is our arithmetic, not a measurement. 90 seconds is just over the slowest Android row with the window
full. The page has no slower Android phone, and the Raspberry Pi row shows how far a weak CPU can be from that: there, 90
seconds is about 4,600 tokens. So on a slow phone a healthy model can pass the limit, and the notice says so.

## Not covered

- Not tried on a phone yet, neither the limit nor a really hung engine. Stop asks the engine to end; whether a native
  call that hangs lets go is unknown, and the notice doesn't promise it.
- Voice mode keeps saying it is thinking; the notice is in the chat under it.

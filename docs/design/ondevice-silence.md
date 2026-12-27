# An on-device model that stays silent

A model on the phone can take minutes before its first word, and until 2026-12 the chat only said
"Thinking" for as long as that took. Now, once a loaded model has shown nothing for **90 seconds**,
the chat shows "No reply from the model yet" above the composer, with Stop and Switch model. It is part of #984.

Code: `FirstTokenWatch` and `EngineStatusTracker.reply` (core/ondevice), `ModelSilentBanner` and
`ChatViewModel.modelSilent` (feature/chat).

## Rules

- **Nothing stops by itself.** The model may be reading a long chat, and only the user knows whether waiting is worth it.
- **Loading doesn't count.** The wait starts when the engine is loaded, for LiteRT-LM and GGUF models
  alike (`reply` runs the load first). A queue behind another chat's reply doesn't count either.
- **The first thing the engine hands over ends it** (text, reasoning or a tool call), as do the reply's end, an error and
  Stop. Each step of a task waits afresh.
- **A long tool call counts as silence.** Neither engine hands over a call while it is being written. Our llama.cpp bridge
  announces a call when the next one starts or the reply ends (`Streamer` in `locus_llama.cpp`). LiteRT-LM 0.19.0 holds
  the text back until the call's end mark
  ([source](https://github.com/google-ai-edge/LiteRT-LM/blob/v0.19.0/runtime/conversation/internal_callback_util.cc), read
  2026-12-27) unless `stream_tool_calls` is on, which is off by default and which its Kotlin bridge doesn't set. So a
  healthy model that starts with a long `write_file` can get the notice, and the notice says "shown" and names a long step.
- **Only the chat's own replies are watched** (`ChatRequest.chatId`): not summaries, helpers or scheduled runs.
- The wait is timed off the engine's own thread, which a silent native call may be blocking.
- **Switch model** opens the model sheet. Picking any model but the one serving the reply stops it, since a run
  keeps the model it started with; picking that one, or closing the sheet, stops nothing. The serving model
  (`ServedReply`) decides, not the chat's saved one: that may have been changed since the message was sent, or an
  approved plan may run on another model. The new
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

- Telling a model that is writing a long call from one that does nothing. For GGUF models the bridge could report the first
  token; that means rebuilding the native library (`tools/build-llama.sh`) and trying it on a phone.
- Not tried on a phone yet, neither the limit nor a really hung engine. Stop asks the engine to end; whether a native
  call that hangs lets go is unknown, and the notice doesn't promise it.
- Voice mode keeps saying it is thinking; the notice is in the chat under it.

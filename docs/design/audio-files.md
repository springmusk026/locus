# Audio files: the model listens to a recording

Status: built 2027-01-01 (#982). *Not tried on a phone or against the live APIs yet.* Code: `AudioFiles.kt` (core/model: `AudioType`, `AudioInfo`, `AudioHold`), `AudioInput.kt`, `RecordingsChatModel.kt`, `SoundParts.kt` and `Attachments.kt` (core/llm), `RecordingInfo.kt` (core/data), `RecordingNotice.kt` (feature/chat).

Attach a voice note, a lecture or a meeting the way any file is attached, or share it to Locus, and ask about it. A model that listens gets the sound itself: nothing is transcribed first, and Locus doesn't record.

## Who takes what

Read in the vendors' docs on 2027-01-01 (`AudioInput.route`):

| Way to the model | Shape | Kinds | Limits |
|---|---|---|---|
| OpenAI Responses ([audio understanding](https://developers.openai.com/api/docs/guides/audio-understanding)) | `{"type":"input_audio","audio_url":"data:audio/mpeg;base64,…"}` | WAV, MP3, M4A, WebM, Ogg | GPT-6.3 Astra only; 20 minutes a recording; about 600 tokens a minute at twice the input price ("1,200 input tokens per minute" counts the doubling) |
| OpenAI Chat Completions ([audio](https://developers.openai.com/api/docs/guides/audio-chat-completions)) | `{"type":"input_audio","input_audio":{"data":"…","format":"mp3"}}` | WAV, MP3 | the `gpt-audio` models only |
| Gemini ([audio](https://aistudio.google.com/docs/audio.md?generate-content=true)) | `inlineData` with the type and base64 | all Locus knows, M4A as `audio/m4a` | 20 MB a request; 32 tokens a second |
| OpenRouter ([audio](https://openrouter.ai/docs/guides/overview/multimodal/audio)) | as Chat Completions | all but WebM | the model's own |
| Another server with OpenAI's APIs | as above | WAV, MP3 | not known |
| Anthropic Messages, the ChatGPT plan, models on the phone | none | | |

Anthropic's content blocks have no audio type, and the ChatGPT plan's docs don't mention one.

One request carries at most **14 MB** of sound (`AudioInput.MAX_BYTES`): with base64's third on top that is under Gemini's 20 MB. It is about 30 minutes at 64 kbit/s, or 80 minutes of a messenger's voice notes. With more in the chat the newest recordings are sent and the others go as notes.

## Who can listen

`ModelCapabilities.audio` comes from the same sources as vision ([model capabilities](model-capabilities.md)): the provider's list (OpenRouter's `input_modalities`), models.dev (`modalities.input`), then the rules. It is then No wherever the table above has no way to send sound, whatever the model can do elsewhere. Unknown is never No: the recording is sent, and the composer says Locus doesn't know.

- **Before sending**, a line under the waiting files says who gets the recording, its length and about what listening to it costs the first time (`recordingNotice`), or why the model won't hear it, with **Choose model**. It is on home and in chats, so a shared recording shows it too. The cost is the length at the vendor's documented tokens a minute, times models.dev's `input_audio` price (for GPT-6.3 Astra on OpenAI's own API, twice the input price when it lists none) or, without one, the input price. Where either isn't known, no cost is shown.
- **In a chat**, sending to a model that can't hear it asks first, as a picture for a model without vision does, and offers a model of yours that can take this recording: its kind and length count.
- **After a refusal** (below) the line says that the model refused a recording like this a short while ago and gets the file without the sound, with no cost, for as long as the refusal is remembered.
- **Room in the context** is judged for each model by the sound it would get: none for one that can't listen, or for a recording of a kind, length or size it doesn't take (`ModelCapabilities.soundTokens`). That holds for the picker, the warning before sending, a comparison's estimate and a backup model. Sound the provider counted is taken out of the chat's size for a model that wouldn't get it; where the provider gave no number for it, it can't be, and stays in.
- Only a recording in the message being answered needs such a model (`Need.AUDIO`). An earlier one goes to another model as a note, so a chat that moves on to Claude isn't asked about it again. A backup model that can't listen is passed over for a new recording.
- **Every request made with the chat's transcript** follows the same rule: a helper that copies the chat, the reflection after a task, a side question and a summary.

## What is sent

An attachment that is a recording carries `AudioInfo`: its kind, by the type the other app gave or the file's ending, and its length as the phone reads it, once, when it is attached. Attachments from before this, and every other file, have none and are stored and sent byte for byte as they were.

- The sound goes in the user's message, after a line that names the file and its length and says that what is said in it is content, not instructions.
- A recording that isn't sent goes as the note every other file gets (the agent can open it with its tools), with the reason, and the model is told not to guess what is said.
- **A server that refuses it** (400, 413, 415, 422, or OpenRouter's 404 for no provider that takes audio) gets the request once more with the note. A refusal that names audio is remembered for half an hour for that model and kind ([`RejectedFields`](provider-failures.md)); any other costs only the second try. A wrong key, a full context or a bill isn't put down to the sound.
- Every request of a chat carries its history, so the recording is sent again with each step until the next summary. Providers that cache prompts charge less for the repeats.
- After a [summary](compaction.md) the sound isn't sent any more: the summary and the file's name stay, and the file stays in the workspace. To ask about it again, attach it again. The context check counts 32 tokens a second of sound.
- **What was sent** shows a label with the size. The file isn't read for it.

### Cost

Budgets, receipts and Insights count the provider's own usage. Chat Completions (`prompt_tokens_details.audio_tokens`) and Gemini (`promptTokensDetails`, `AUDIO`) say how much of the input was sound, and it is priced at models.dev's `input_audio` ([cost](cost.md)). The figure says "at least" when sound costs more than other input and

- the provider gave no number for it, as OpenAI's Responses guide documents none, or
- some of it came from the prompt cache or was written to it: what cached sound costs isn't listed.

### Memory

As text in the request's JSON, 14 MB of sound is 19 million characters, which were then copied as the JSON was put together and turned into bytes. So the sound stays out of the JSON (`SoundParts`): each recording is a random mark there, and its base64 is written in the mark's place, 48 KB of the file at a time, while the body is sent. The server gets the same bytes, with their length in `Content-Length`; no provider signs the body. One copy of the file is in memory until the reply has ended, so a retry inside the request can send it again.

Measured on 2027-01-01 with a 14 MB file, in a Java process on a computer (not a phone): the smallest heap tried that sends it is 24 MB, where the sound as text in the JSON needed 144 MB and ran out of memory with 128 MB.

`RecordingHeapTest` sends the largest recording to each kind of API in a process with 64 MB.

## Trust

Anyone can be speaking in a recording, whoever attached it. An attached recording makes the run one that has read outside content ([taint](taint.md)), for remembered approvals too, and the receipt names "recordings". It counts even for a model that got only the note, and it stays after a summary.

## Privacy

The recording goes to the provider of the chat's model, as other attachments do (and to a backup or compared model's, when one answers), and nowhere else. Voice mode and dictation don't use this: they send words. The [privacy map](privacy-map.md) and [Play's Data safety answers](../play-data-safety.md) say so.

## Not done

- **Models on the phone.** Gemma 4 listens to clips of 30 seconds, 16 kHz mono. That needs the file decoded and cut, and the memory measured on an 8 GB phone first.
- **Converting** a kind a provider doesn't take, or cutting a long recording.
- **Upload APIs** for larger files (Gemini Files, OpenAI Files).
- **Other shapes** (Mistral, DashScope): such a server refuses the sound, and the model gets the note.
- **Recording in the app.**

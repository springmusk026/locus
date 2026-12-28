# Pictures in a model's reply

Status: unreleased (part of #984), tested with fake streams. *Not tried against a live account or on the phone.*

An image-capable chat model answers with pictures. Locus now shows them under the reply's text. Before, they were paid for and never seen.

Code: `ReplyPictureData.kt`, `GeminiStream`, `OpenAiChatModel`, `OpenAiResponsesModel` (core/llm); `ReplyPictureKeeper.kt`, `AgentLoop`, `publish/AiPictureMark.kt` (core/agent); `ReplyPictureStore.kt`, `PictureIntake.kt`, `ConnectorImages.kt` (core/data, mcp); `Part.ReplyPictures`, `ReplyPictures` (core/model); `ReplyPicturesView.kt` (feature/chat).

## What is read

Only what a provider documents, all read 2026-12-28. Nothing else is guessed.

| Format | Where the picture is | Documented by |
|---|---|---|
| Gemini | A part with `inlineData` whose `mimeType` starts with `image/`. Drafts in thinking (`thought: true`) are left out: "The last image within Thinking is also the final rendered image" | [Image generation](https://aistudio.google.com/docs/image-generation.md?generate-content=true) |
| Chat Completions | `choices[0].delta.images[].image_url.url`, a `data:` URL | [Vercel AI Gateway](https://vercel.com/docs/ai-gateway/sdks-and-apis/openai-chat-completions/image-generation); [OpenRouter's schema](https://openrouter.ai/openapi.json) has the same `images` on the message, not on its stream's delta. [OpenAI](https://developers.openai.com/api/reference/resources/chat) and [Gemini's compatible endpoint](https://aistudio.google.com/docs/openai) document none |
| Responses | An `image_generation_call` output item's `result` (base64) | [OpenAI, image generation tool](https://developers.openai.com/api/docs/guides/tools-image-generation) |

- **Locus asks for nothing extra.** Gemini's image models draw without a field. Vercel's page has `modalities: ["text", "image"]` in the request; it is a field of some gateways, so Locus doesn't add it. OpenAI's own models draw only with its `image_generation` tool, which Locus doesn't send, so on OpenAI's API nothing changes today; a gateway may return the item.
- **Partial previews** in the Responses API come only when asked for, and aren't read.
- Sounds and other `inlineData` from Gemini are still kept for replay and not shown.

## Checked and kept

A picture is content from outside. It goes through the same checks as a connector's ([mcp-connectors.md](mcp-connectors.md), "Pictures in replies"), in one place, `PictureIntake`: at most 10 MB, counted on the base64 before it is decoded; its type from its bytes, never the label (PNG, JPEG, GIF, WebP; no SVG or HTML); at most 50 million pixels, from the header; it must decode. An address is never opened: the picture is "not shown", with the reason.

- **At most 10 per reply** (a tool result has 4): each was asked for and paid for. The same picture twice is one.
- **Kept at full size.** A PNG or JPEG is kept as it came; a WebP or GIF as the scaled copy a connector's picture gets (at most 1568 px). A picture whose EXIF data says to turn it is kept as that copy too, which is upright, because not every viewer turns it. Each gets the AI mark ([ai-marks.md](ai-marks.md)).
- **When the chat's 100 MB is nearly used**, a picture that doesn't fit any more is kept as the scaled copy; one whose copy doesn't fit either isn't shown: "this chat's space for pictures is full". Nothing older is removed. The space is shared with the chat's connector pictures, and only deleting the chat frees it.
- **Whatever is thrown** while a picture is decoded, marked or copied costs that picture only.
- **Where**: `files/connector-images/<chat id>/<sha256>.png|jpg`, 100 MB per chat, together with connectors' pictures. So deleting the chat deletes them, a fork keeps them until it goes, and they aren't in backups. A rewind leaves the file until the chat is deleted.
- **In the message**: `Part.ReplyPictures` in the parts JSON, so no database change. Its names and paths are Locus's. The data is in no column.
- **One picture at a time**, as it arrives, so its data isn't held until the reply ends. One of an attempt that failed and was started over isn't shown; its file stays until the chat is deleted.

## What the model sees later

A fixed line in the picture's place: "[You returned a picture here. Locus doesn't send pictures from replies back to you.]" It is the same for every picture, so the cached prefix doesn't change, and it is true for one that wasn't shown. The chat says so under the picture too, because "make it blue" can't work without attaching it.

- **Gemini**: the picture part becomes a text part, without the picture's thought signature. The guide asks for signatures back "exactly as received", and also says that outside function calls "The API does **not** strictly enforce validation. You won't receive a blocking error if you omit them, though performance may degrade" ([thought signatures](https://aistudio.google.com/docs/thought-signatures.md?generate-content=true)). The image guide is stricter: "All `inline_data` parts with image `mime_type` which are part of the response should have signature" and "Failure to circulate thought signatures may cause the response to fail" ([image generation](https://aistudio.google.com/docs/image-generation.md?generate-content=true), read 2026-12-28). Neither page says what to send for a picture that isn't sent back, and a signature without its picture would be a guess, so both are left out. *A second turn with a real key hasn't been tried.* The other parts and their signatures don't change.
- **Responses**: the item becomes an assistant message, so a reasoning item before it still has an item after it.
- **Chats from before this** still hold the data in the stored turn. It is left out as the request is built. Those pictures aren't shown.

## A reply with only a picture

It is a reply (`Message.hasReply`), also when no picture could be shown: no second paid request, no "empty reply". Copy, Read aloud, Quote and Share as text aren't offered. The finished notification says that the task is done, voice mode says that the reply is a picture, a scheduled task's result and the Telegram bot say to open the chat, a helper's report says so to the agent, and search finds nothing in it.

Cut off by the output limit, a reply of only a picture ends the run, which says so. It isn't continued by itself, as cut-off words are: there is no sentence to go on with, and the model would draw, and be paid, again.

When Locus kept none of its pictures, voice mode, the task's result, the bot and the helper's report say that a picture came but couldn't be shown.

## A reply that doesn't end

- **Stopped, or failed for good, after a picture came**: the reply is stored with the picture and the words so far, since it was paid for. A failure still shows its error. Before one came, the words stay a [half-written reply](half-replies.md).
- **An attempt that is tried again** leaves nothing in the chat; only the last one counts.
- **Over a size limit** ([stream-timeouts.md](stream-timeouts.md#size-limits)): once a picture came, the reply isn't asked for again, also not from a backup model.
- **Responses** repeats the whole reply, its pictures' data included, in the finished event. When that event is too long to read, a picture came and every item that had started is done, those items are the reply. The provider's token count was in the event, so Locus estimates it. With an item still open, the reply fails and is stored as above.
- If Android kills Locus in between, the picture isn't in the chat.

## Save, share, export

**Save to device** goes through the system's picker, **Share** through a copy in `cache/exports/<chat id>/<the kept file's hash>/`, so another reply's "image-1" never replaces one an app is still reading. A Markdown export and a PDF name the picture. A published page holds it, in a part marked as AI's: over the page's 3 MB per picture it is the scaled copy, marked again, and when that is too large as well, or the file is gone, the page names it.

## Cost

Google prices image output apart from text: Nano Banana 3 is $7.50 for text and $30 for images, per million ([pricing](https://aistudio.google.com/docs/pricing), read 2026-12-28). `usageMetadata.candidatesTokensDetails` has the split. Locus counts all of the output at the model's one output price, so **its cost for a picture is too low**, by about 4 to 20 times for the picture's tokens. Budgets see the same figure. The same holds for Chat Completions, except on OpenRouter, whose own charge is used ([cost.md](cost.md#what-openrouter-charged)). A fix needs a second output price in the price data and is not part of this.

A picture whose line is over 16 MB fails the stream and isn't asked for again ([stream-timeouts.md](stream-timeouts.md#size-limits)).

## Tests

`ReplyPicturesTest` (core/llm, each format's shape and the next request), `AiPictureMarkTest` and `ReplyPictureLoopTest` (core/agent: replies that fail, are tried again or cut off), `ReplyPicturesRunTest` (core/data: the real adapters, loop, runner and database for each format), `ReplyPictureStoreTest`, `ReplyPicturesBackupTest`, `ReplyPicturesChatTest`, `AndroidImagePreparerTest` and `ReplyPictureScreenshots` (feature/chat).

## Not done

- Sending a picture back so the model can change it. The user saves and attaches it.
- The price of image output (above).
- Pictures in side questions, summaries and quick text actions: they use the reply's text only.

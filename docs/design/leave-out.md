# Leaving something out of the context

A wrong message or a huge log is sent again with every later request, and paid for each time. The user can leave one out (#984): "Leave out of the context" in a message's or a reply's menu, and "Leave this result out of the context" under an open step's result (a command's output in a check's runs too). It stays in the chat, faded, with "Left out of the context" and "Include again"; a folded turn's line says how many results are out.

It counts from the next message on. What the run already did with it stays done, and the model may have repeated it in a later reply: that reply can be left out as well.

## What is sent

`LeftOut.view` (core/agent) is a view of the transcript, applied where a request's messages are built, like [cold-cache clearing](cold-cache-clearing.md). The store never changes. Each piece keeps its place with one fixed line, so the roles still alternate and the same transcript always sends the same bytes:

| Left out | Sent instead |
|---|---|
| A user message | One line that it was taken out. Its files, quotes, picked element and mode notes go too; what Locus said in it about files it put back (undo, rewind) stays, since that is still true |
| A reply | Its tool calls alone, or one line when it had none. Its thinking goes |
| A step's result | The same call id, tool name and error mark with one line, and no pictures. So every call still has its result, which every provider asks for |

**Sealed reasoning.** Providers sign or encrypt a reply's reasoning, and some check it against the messages before it. A reply written before the latest change, after something that was changed, is sent without it where that matters: OpenAI Responses and ChatGPT (encrypted), Gemini (signed), and OpenRouter's signed `reasoning_details`. Replies written since then were made with what is sent now and keep theirs. Anthropic keeps its blocks: the adapter asks the API to drop those that don't match (core/llm `ThinkingBinding`).

Everything that sends the chat uses the view: a turn, backup models, both kinds of summary, questions on the side, a forked helper, a helper's own chat when it goes on, the pass that saves lessons, and `chat_history_read`. "What was sent" shows the result.

Jobs that only read the chat get it without the left-out pieces and without the lines (`LeftOut.without`): a title, follow-up suggestions, a workflow drafted from a task. `chat_history_search` doesn't look at left-out messages, so it finds such a chat only by something else it says or its title. The user's own search still finds them.

## What doesn't change

- **Outside content.** What the chat read is always worked out from the whole transcript ([taint](taint.md)), so leaving a web page's text out loosens nothing.
- **Approvals.** A message the user took back names no trusted host, and the safety reviewer isn't shown it as the user's request.
- A summary keeps the user's latest messages word for word, without the left-out ones.

## Where it isn't offered

While the agent works or a step waits for an answer; for anything already in a summary, or before what Anthropic compacted on its server (the menu says why); in imported chats and coding agents' chats, whose context isn't Locus's. A helper's report and narration between steps can't be left out on their own.

## Cost

The provider's prompt cache holds the chat as it was, so the next request reads it again from the changed place on and can cost more once; the message after a change says so. The size the last reply reported isn't the next request's either, so no summary is started before that turn from it: the run's own check has the new size after one step.

## Storage

`AppSettings.leftOut`: per chat, the ids left out, every id ever changed, and the time of the chat's last message at the latest change. No text, and no database change. It is in a backup with the other settings, goes when the chat is deleted for good, and a branch into a new chat gets its own copy with the new ids.

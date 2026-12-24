# Saying an AI wrote it

Status: unreleased (#663, parts 1 to 3), unit-tested, *not yet tried on the phone*. Exports (part 4) aren't marked yet; see [Not done](#not-done).

What Locus writes for other people to read says, to them and to machines, that an AI wrote it. These are marks, not proof: a reader can remove them, and Locus doesn't claim that they meet any law.

Code: `integrations/AgentDisclosure.kt`, `Email.kt`, `GitHub.kt`, `SystemPrompt.OTHER_PEOPLE`, `publish/AiMarks.kt`, `publish/PublishPage.kt` (core/agent); `AiDisclosure.kt` (core/model); `integrations/DisclosureText.kt`, `ToolCatalog` (core/data); `AgentSettings.kt` (feature/settings); `ChatPage.kt`, `PublishFlow.kt` (feature/chat).

Tests: `EmailToolsTest`, `GitHubPullRequestTest`, `PromptBudgetTest`, `AiMarksTest` (core/agent), `DisclosureTextTest` (core/data), `SettingsViewModelTest` (feature/settings), `ChatPageTest`, `PublishFlowTest` (feature/chat). Renders: `settings-agent-disclosure`, `settings-agent-disclosure-off`, `approval-card-email`.

## Messages to other people

| Tool | What is added |
| --- | --- |
| `email_send` | First line "Sent by an AI agent", or "Sent by an AI agent for Ana" when the user typed a name for it |
| `github_create_issue`, `github_comment`, `github_create_pr` | First line, in italics: "Posted by an AI agent on behalf of this account's owner" |
| `notify_me` (ntfy, Telegram, Gotify, Matrix, webhook), task results, answers in the owner's Telegram chat | Nothing: they go to the user, on channels the user set up |
| `device_*` email and SMS drafts | Nothing: the user reads the draft in their own app and sends it as theirs |
| Calendar events with guests | Nothing: the calendar's server writes the invitation, in the user's name, and the card names the guests |
| `connector_call`, `mcp_call`, the browser | Nothing from Locus: it can't tell which argument or field is prose. The system prompt covers them |
| `git_commit` and files | Nothing: code and the user's own files |

- **On by default, one setting**: Settings → Agent → Writing to other people → "Say an AI agent wrote it" (`AppSettings.aiDisclosure`, not sealed: it grants the agent nothing). The page quotes both lines as they read now.
- **The name** is only what the user typed there, on one line, at most 80 characters. The mailbox's display name isn't used: the email form asks for the agent's own mailbox and suggests "Locus Agent", so the line would say "for Locus Agent". GitHub posts never carry the name, since they're often public, and the account they're posted under already says whose they are.
- **First, not last.** It can't be missed under a long text, and an unclosed code fence or HTML comment in the model's Markdown can't swallow it. A text that already starts with the same line doesn't get it twice.
- **The approval card shows the text as it's sent**: `Tool.preview` and `execute` build it with the same function. The card has To, Cc, Subject and Message (at most 2,000 characters; Details has the arguments). The line is worked out again when the call runs, so changing the setting while a card or a proposal waits changes what is sent.
- **Language**: the app's. The recipient's isn't known.
- The model neither sees nor sets the line, and tool definitions are unchanged, so existing chats keep their cached prefix.

## The system prompt line

`SystemPrompt.OTHER_PEOPLE`, one fixed paragraph under 80 estimated tokens: when writing to someone other than the user, say you're an AI agent and on whose behalf, and never deny being one; the email and GitHub tools add the line themselves. New chats and new helpers get it. A chat's prompt is stored when it starts and never rebuilt, so chats already begun keep theirs.

## Published pages

A chat page ([publish](publish.md)) gets:

- `<meta name="generator" content="Locus">`.
- **Each part a model wrote** (a reply, a plan, narration between steps) has `id="ai-N"`, `data-ai-generated="true"`, `data-ai-model` when the model is known and public, and `data-digital-source-type` with IPTC's identifier. What the user wrote, Locus's own step lines and tool results have none.
- **JSON-LD** in the head: a `Conversation` whose `hasPart` lists those parts by id, each with `digitalSourceType` `https://schema.org/TrainedAlgorithmicMediaDigitalSource` and `creditText` "Locus (gpt-5.2)". The conversation itself has no source type, because the user wrote part of it.
- **For readers**: "AI wrote the parts marked Locus." under the title.

A page without a part a model wrote gets only the generator tag. An artifact page gets the generator tag and page-level JSON-LD in its head, nothing visible (it could break the layout), and only when a reply in the chat on screen holds that artifact as a fence. An `.html` file the agent sent may be the user's own, so it isn't marked.

**Model ids.** `AiMarks.publicModel` lets through a plain id (`gpt-5.2`, `google/gemma-3`) and leaves out anything that could hold something private: paths, addresses, AWS ARNs, account, project and deployment paths, and fine-tunes (`ft:…` holds the organisation's name). The provider's name and address are never on the page.

**Safety.** The JSON is made by the serializer, then `<`, `>` and `&` become `\u003c`, `\u003e` and `\u0026`, so no value can close the script element. Text a model wrote isn't in it, only ids and checked model ids. The CSP is unchanged: a script element of another type is a data block, and HTML's "prepare the script element" returns at step 15, before the CSP check at step 23.

## Sources (read 2026-12-24)

- [IPTC NewsCodes, trainedAlgorithmicMedia](https://cv.iptc.org/newscodes/digitalsourcetype/trainedAlgorithmicMedia): "Digital media created algorithmically using an Artificial Intelligence model trained on captured content". The identifier is an `http` URI. The [IPTC user guide](https://www.iptc.org/std/photometadata/documentation/userguide/) says the definitions "can equally apply to video, audio or text", with "A GPT-3 generated news story" as an example.
- [schema.org digitalSourceType](https://schema.org/digitalSourceType): on CreativeWork, takes an IPTCDigitalSourceEnumeration; [TrainedAlgorithmicMediaDigitalSource](https://schema.org/TrainedAlgorithmicMediaDigitalSource); [Conversation](https://schema.org/Conversation) is a CreativeWork with `hasPart`.
- [HTML, meta generator](https://html.spec.whatwg.org/multipage/semantics.html#meta-generator): "a free-form string that identifies one of the software packages used to generate the document".
- [HTML, prepare the script element](https://html.spec.whatwg.org/multipage/scripting.html#prepare-the-script-element) and [restrictions for contents of script elements](https://html.spec.whatwg.org/multipage/scripting.html#restrictions-for-contents-of-script-elements).
- The Commission's guidelines on agents that write to other people are quoted in #663 (read 2026-12-22; the page didn't load again on 2026-12-24).

`data-ai-generated` and `data-ai-model` are Locus's own names; no standard attribute was looked for.

## Not done

- **Exports**: HTML and PDF metadata, Markdown, and the PNG's XMP (#663, part 4). The formats haven't been checked against their standards yet.
- Signed marks (C2PA), generated images and read-aloud audio are out of scope here.
- Connectors and MCP tools rely on the prompt.

## Phone checklist

1. Settings → Agent → Writing to other people: type a name; the note under it quotes the line with it.
2. Ask the agent to email you at another address: the card's Message starts with the line, and the mail that arrives has the same text.
3. Turn the switch off and send again: no line.
4. Ask for a comment on a test GitHub issue: the card and the comment start with the italic line, without your name.
5. Publish a chat: "AI wrote the parts marked Locus." is under the title; the page's source has the marks on the replies and none on your messages.

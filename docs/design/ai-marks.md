# Saying an AI wrote it

Status: unreleased (#663), unit-tested, *not yet tried on the phone*. What isn't marked is under [Not done](#not-done).

What Locus writes for other people to read says, to them and to machines, that an AI wrote it. These are marks, not proof: a reader can remove them, and Locus doesn't claim that they meet any law.

Code: `AgentDisclosure.kt`, `Email.kt`, `GitHub.kt`, `publish/AiMarks.kt`, `publish/PublishPage.kt`, `publish/AiXmp.kt`, `publish/AiPictureMark.kt` (core/integrations); `SystemPrompt.OTHER_PEOPLE` (core/agent); `AiDisclosure.kt` (core/model); `integrations/DisclosureText.kt`, `ToolCatalog` (core/data); `AgentSettings.kt` (feature/settings); `ChatPage.kt`, `PublishFlow.kt`, `ChatExport.kt`, `ChatPdf.kt`, `ShareChat.kt`, `ReplyShare.kt`, `ReplyShareSheet.kt` (feature/chat).

Tests: `EmailToolsTest`, `GitHubPullRequestTest`, `AiMarksTest`, `AiXmpTest`, `AiPictureMarkTest` (core/integrations), `PromptBudgetTest` (core/agent), `DisclosureTextTest` (core/data), `SettingsViewModelTest` (feature/settings), `ChatPageTest`, `PublishFlowTest`, `ChatExportTest`, `PdfLayoutTest`, `ReplyShareTest` (feature/chat). Renders: `chat-export-pdf`, `reply-share-card`, `settings-agent-disclosure`, `settings-agent-disclosure-off`, `approval-card-email`.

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

## Exports

A file the user makes from a chat. There is no HTML export; a chat as HTML is a published page, above.

| File | For readers | For machines |
| --- | --- | --- |
| Chat as Markdown (Share, Export chats) | "AI wrote the parts marked Locus." under the date; every turn has its speaker's name. An agent's chat says its name ("Claude Code") | Nothing, see below |
| Chat as PDF | The same line and names | XMP `Iptc4xmpExt:DigitalSourceType` = `compositeSynthetic`, "Composite including generative AI elements": the user wrote part of it |
| One reply as Markdown | First line, in italics: "Written by AI, shared from Locus" | Nothing |
| One reply as a picture | The same words in the footer | XMP `Iptc4xmpExt:DigitalSourceType` = `trainedAlgorithmicMedia` |
| Picture of an artifact | Nothing: it would cover the artifact's own layout | The same as a reply's picture, when a reply in the chat on screen holds the artifact |

- **Not marked**: a chat in which no model wrote anything (`ChatExport.hasAiText`). Within a chat, the user's turns carry the user's name and the PDF's value says "at least one" part, never the whole.
- **No setting.** Like a published page, and unlike mail and GitHub posts, an export is always marked. The switch in Settings is about what the agent itself sends to other people.
- **What the XMP holds**: the source type and `xmp:CreatorTool` "Locus". No model, name, title or date.
- **PNG**: Android's encoder writes no metadata, so `AiXmp.png` puts one uncompressed `iTXt` chunk with the keyword `XML:com.adobe.xmp` after the header chunk. The pixels are untouched.
- **PDF**: Android's `PdfDocument` can't write metadata. `AiXmp.pdf` appends an incremental update: the metadata stream, the catalog again with `/Metadata`, and a cross-reference section with `/Prev`. It reads only what Android's writer makes (Skia: one plain cross-reference table). Anything else comes back unchanged, so the worst case is a PDF with the readers' line alone. Marking single turns for machines would take a tagged PDF, which `PdfDocument` can't make.
- **Markdown** has no place for metadata: neither CommonMark nor the `text/markdown` registration defines one. YAML front matter is a convention of particular tools, none of which was found to define a field for this, and CommonMark shows it as a rule and a heading. So Locus doesn't make a field up.

## Pictures a model made

A picture in a model's own reply ([reply-pictures.md](reply-pictures.md)) gets XMP `Iptc4xmpExt:DigitalSourceType` = `trainedAlgorithmicMedia` as Locus keeps it (`AiPictureMark`), so a saved or shared copy has it too.

- **PNG**: the same `iTXt` chunk as an exported reply's. **JPEG**: an APP1 segment right after the JFIF or Exif header. A WebP or GIF is kept as a PNG or JPEG, and marked as one. The pixels are untouched.
- **A file that says so itself stays as it came**: one with a C2PA manifest (PNG's `caBX` chunk, JPEG's APP11), whose signature covers the file, or with a `DigitalSourceType` in its XMP. Whether the manifest is valid isn't checked.
- **Other XMP is replaced**: a file has one packet, and Locus doesn't merge RDF.
- A file whose chunks or segments don't add up, or that has more than 5,000 of them, is left as it is.
- Not marked: pictures a connector returned. Locus can't tell a generated one from a photo or a chart.

## Sources (read 2026-12-24)

- [IPTC NewsCodes, trainedAlgorithmicMedia](https://cv.iptc.org/newscodes/digitalsourcetype/trainedAlgorithmicMedia): "Digital media created algorithmically using an Artificial Intelligence model trained on captured content". The identifier is an `http` URI. The [IPTC user guide](https://www.iptc.org/std/photometadata/documentation/userguide/) says the definitions "can equally apply to video, audio or text", with "A GPT-3 generated news story" as an example.
- [schema.org digitalSourceType](https://schema.org/digitalSourceType): on CreativeWork, takes an IPTCDigitalSourceEnumeration; [TrainedAlgorithmicMediaDigitalSource](https://schema.org/TrainedAlgorithmicMediaDigitalSource); [Conversation](https://schema.org/Conversation) is a CreativeWork with `hasPart`.
- [HTML, meta generator](https://html.spec.whatwg.org/multipage/semantics.html#meta-generator): "a free-form string that identifies one of the software packages used to generate the document".
- [HTML, prepare the script element](https://html.spec.whatwg.org/multipage/scripting.html#prepare-the-script-element) and [restrictions for contents of script elements](https://html.spec.whatwg.org/multipage/scripting.html#restrictions-for-contents-of-script-elements).
- The Commission's guidelines on agents that write to other people are quoted in #663 (read 2026-12-22; the page didn't load again on 2026-12-24).

- [IPTC Photo Metadata Standard 2025.1](https://www.iptc.org/std/photometadata/specification/IPTC-PhotoMetadata): Digital Source Type is `Iptc4xmpExt:DigitalSourceType`, one URI from the NewsCodes, in the namespace `http://iptc.org/std/Iptc4xmpExt/2008-02-29/`. The [user guide](https://www.iptc.org/std/photometadata/documentation/userguide/) suggests `trainedAlgorithmicMedia` or `compositeSynthetic` for AI-generated images. [compositeSynthetic](https://cv.iptc.org/newscodes/digitalsourcetype/compositeSynthetic): "Mix or composite of several elements, at least one of which is Generative AI".
- The IPTC property is defined for images. Using it in a PDF's XMP is Locus's reading: PDF takes any XMP, and IPTC says its terms apply to text too. No source was found that names a field for AI text in a PDF.
- [PNG, third edition](https://www.w3.org/TR/png-3/#11keywords): the keyword `XML:com.adobe.xmp`, in `iTXt`, not compressed, with an empty language tag and translated keyword.
- [ISO 32000-1:2008](https://opensource.adobe.com/dc-acrobat-sdk-docs/pdfstandards/PDF32000_2008.pdf): 14.3.2 metadata streams (`/Type /Metadata /Subtype /XML`, named by the catalog), 7.5.6 incremental updates.
- [Skia's SkPDFDocument](https://android.googlesource.com/platform/external/skia/+/refs/heads/android16-release/src/pdf/SkPDFDocument.cpp), which Android's `PdfDocument` writes with: the cross-reference table, trailer and catalog, and that it writes XMP only for PDF/A.
- [CommonMark 0.31.2](https://spec.commonmark.org/0.31.2/) and [RFC 7763](https://www.rfc-editor.org/rfc/rfc7763) (`text/markdown`): neither mentions metadata or front matter.

`data-ai-generated` and `data-ai-model` are Locus's own names. HTML has no standard attribute for this; an `ai-disclosure` attribute is [proposed](https://lists.w3.org/Archives/Public/public-webai/2026Jan/0006.html).

## Not done

- Nothing for machines in Markdown, and in a PDF only for the file as a whole (above).
- Copied text, an artifact's source saved to the workspace, and files the agent wrote there aren't marked: they may be code or the user's own.
- Signed marks (C2PA) and read-aloud audio are out of scope here.
- Connectors and MCP tools rely on the prompt.

## Phone checklist

1. Settings → Agent → Writing to other people: type a name; the note under it quotes the line with it.
2. Ask the agent to email you at another address: the card's Message starts with the line, and the mail that arrives has the same text.
3. Turn the switch off and send again: no line.
4. Ask for a comment on a test GitHub issue: the card and the comment start with the italic line, without your name.
5. Publish a chat: "AI wrote the parts marked Locus." is under the title; the page's source has the marks on the replies and none on your messages.
6. Share a chat as PDF: it opens in a PDF viewer, with the line under the date, on every Android version you can try.
7. Share a reply as image and as Markdown: the footer and the first line say "Written by AI, shared from Locus".

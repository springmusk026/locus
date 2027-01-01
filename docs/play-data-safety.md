# Play Data safety answers

Owner reference for the Play Console **Data safety** form of the Play build (#661). The answers are in the form's order. The facts are read from the code on branch `data-safety-661`, 2026-12-20. **Re-check against `main` before production**, and again whenever a tool, provider option or the report endpoint changes.

Sources (quotes re-read 2026-12-20):

- [Data safety](https://support.google.com/googleplay/android-developer/answer/10787469): "Collect" means "transmitting data from your app off a user's device". "Sharing" is "transferring user data collected from your app to a third party", and is exempt when "based on a specific user-initiated action, where the user reasonably expects the data to be shared" or based on prominent in-app disclosure and consent. Ephemeral means "accessing and using it while the data is only stored in memory" and "retained for no longer than necessary to service the specific request in real-time".
- [User Data requirements also apply to third-party AI integrations](https://support.google.com/googleplay/android-developer/answer/17134731) (2026-07-15).
- [Prominent disclosure and privacy policy](https://support.google.com/googleplay/android-developer/answer/10144311).
- Background: [docs/research/google-play.md](research/google-play.md) §6, [privacy map](design/privacy-map.md).

## What leaves the phone

Locus has no server. The user's own model provider receives the conversation, as chosen in Settings → Models. A model on the phone receives nothing off the phone. The same holds for the helper, reviewer and backup models: they are providers the user set up, and they get the parts of a chat their jobs need. The privacy map (Settings → About & privacy → Where your data goes) states this in the app.

## 1. Data collection and security

| Question | Answer | Why |
|---|---|---|
| Does the app collect or share any required user data types? | **Collects: Yes. Shares: No.** | Chats and what the agent reads go off the phone to the user's provider, which is "collect". The transfer is user-initiated, goes to the provider the user chose, and is disclosed in the app (privacy map, calendar sheet), so it is not "sharing". |
| Is all of the user data collected by your app encrypted in transit? | **No** | The user can enter an `http://` provider address (a model server on their own network, e.g. Ollama), and `app/src/main/res/xml/network_security_config.xml` allows cleartext app-wide. The provider editor warns for `http://` to a public address (`LocalNetwork.cleartextWarning`) but doesn't block it. Answer Yes only if this changes. |
| Do you provide a way for users to request that their data be deleted? | **No** | Locus runs no server and holds none of this data off the phone. Chats are deleted in the app. What a provider keeps is under that provider's policy. The privacy policy says this. |

## 2. Data types collected

Every row below is: **collected** Yes, **shared** No, **processed ephemerally** No (the provider's retention is outside Locus's control), **required or optional** Optional (Locus works without it, for example with an on-device model), **purpose** App functionality only.

| Category → type | What is sent, and by what | Code |
|---|---|---|
| Messages → Other in-app messages | The user's chat messages and the replies in the conversation | every model request |
| Messages → Emails | `email_list` and `email_read` results (subject, sender, recipients, body) | `core/agent/.../integrations/Email.kt` |
| Photos and videos → Photos | Photos attached to a message, and photos picked with `photos_pick` | `core/data` `AndroidPhone.pickPhotos`, attachments |
| Files and docs → Files and docs | Files attached to a message, and files the agent reads in the workspace | attachments, `FileReads` |
| Audio → Voice or sound recordings, and Other audio files | A recording attached to a message, when the chat's model can listen; sent only to that model's provider, or to the backup or compared model's the user set up. Music can be attached as well, but Locus doesn't look for it or tell it apart, so Music files isn't declared | `AudioInput`, [audio files](design/audio-files.md) |
| Calendar → Calendar events | `calendar_read` results (title, time, location, notes, attendees), after READ_CALENDAR, which Locus asks for behind its own disclosure sheet ("Let Locus read your calendar?"); and a calendar-triggered task's event (title, location, description) | `DeviceIntegrations.CALENDAR_READ`, `AndroidPhone.calendar`, `EventSources` (core/data tasks/triggers) |
| Web browsing → Web browsing history | Pages the agent reads: `fetch_url`, `web_read`, the agent browser | `WebTools`, `browser_*` |
| App activity → Other user-generated content | Memory notes, skills and saved prompts when the agent loads them into a chat | `memory_*`, `skill_use` |
| Contacts → Contacts | A contact the user picks with `contacts_pick` (name, phone, email) | `AndroidPhone.pickContact` |

**Contacts is an addition to the decided list.** The code sends a picked contact to the model as a tool result, so it is declared. The user picks it in the system picker and Locus holds no READ_CONTACTS.

**Your own voice** (Settings → Voice, off by default, #897) sends the text Locus reads aloud to a provider the user chooses, to be spoken: replies, and in voice mode status lines, questions and approval prompts, without the credentials Locus recognizes. It adds no data type: the text is *Messages → Other in-app messages*, already declared above, but the provider can be a different one from the chat's. A reply can quote anything the agent read, as every model request can. No audio is recorded or sent; audio only comes back.

### Not collected

| Type | Why |
|---|---|
| The user's voice from the microphone | Locus never receives it, and never records. Voice mode and dictation use Android's `SpeechRecognizer`; dictation opens the phone's speech app where that doesn't work (`feature/chat/.../voice/AndroidVoice.kt`, `ComposerDictation.kt`), and a speech app the user chose in Settings → Voice takes the phone's place (#984); only the transcript text reaches the model, as a chat message. Whether the phone's speech service sends audio to its own provider is the phone's service, and the privacy map says so. Audio files the user attaches are declared above; those in a coding agent's chat go to the agent, when it accepts them (`AttachPlanner`), which talks to its own vendor. |
| Location, SMS, call log, installed apps | Not read: no permission declared; no tool returns them (`device_open_app` matches an app by name and returns only that app's label). |
| Analytics, crash logs, diagnostics, device or other IDs | None. Diagnostics is a local log that leaves only if the user taps Share. |
| Financial, health, personal info (name, email address, user IDs) | No Locus account. |

### Report a reply (the Play build only)

The report sheet sends a reply to the developer's report address only when the user taps Send, after a preview of the exact body ([report-reply.md](design/report-reply.md)). This **is** collection by the developer.

| Item | Answer |
|---|---|
| Type | Messages → Other in-app messages (the reply, the optional note, and the user's message only if switched on) |
| Collected / shared | Yes / No |
| Ephemeral | No: the endpoint stores reports in dated files and deletes the oldest beyond 200 MB (`tools/report-endpoint`) |
| Required or optional | Optional |
| Purpose | **Fraud prevention, security, and compliance**, added to the Other in-app messages entry above (the form has one entry per data type, so that entry ends up with both App functionality and this purpose). The report exists to meet Play's AI-Generated Content policy and to find harmful output, not to make a feature work. |
| Other fields | The model id and app version aren't a Play data type; no IP address or device ID is stored. |

Because this is the one developer-side collection, the privacy policy has to say how long reports are kept (`tools/report-endpoint/README.md`).

## Owner decisions left open

- **Other channels the user sets up.** Telegram remote, SSH hosts, MCP connectors and coding agents receive chat content the user sends through them (a coding agent also a project's instructions, where the user turned that on for it). These are services the user configured and starts, listed in the privacy map, so the same user-initiated reasoning (collected, not shared) applies; no extra data types beyond the ones above.

- **Search queries and place names.** `web_search` sends the query to the search service the user set up (Firecrawl, Tavily, Brave or Exa), and weather and Wikipedia lookups send place names and queries to Open-Meteo and Wikipedia. Play's "App activity → In-app search history" may apply. These go to services the user configured or that the agent uses within the user's approvals, so the same user-initiated reasoning applies. Decide whether to add the row.
- **Phone speech service.** Treated as the phone's service, not Locus's SDK. Revisit if Play asks.
- **Play's in-app updates** are Play's own service; Locus sends nothing for them.

## In-app and policy text that must match

The calendar sheets (the read and write sheets in `core/data`, `data_calendar_rationale_*`, shown before Android's prompt; and Settings → Phone and automation, `settings_phone_rationale_text`) and the privacy map's "Phone data the agent reads" row say that read events go to the chat's model provider. The privacy map's "AI models" note names attached recordings, and the composer says who gets one before it is sent. The privacy policy page (locus.basanta.app, not in this repo) must list the same data types, say Locus has no server, and say how long reports are kept.

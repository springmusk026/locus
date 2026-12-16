# Report a reply

Status: built, not yet tried on a phone. Google Play's AI-Generated Content policy (docs/research/google-play.md §5).

Code:

- `core/data/.../report/ReplyReport.kt`: `ReportReason`, `ReportTarget`, `ReplyReport` and `ReplyReports` (the body).
- `ReplyReporter.kt`: sending, Activity's entry (`REPLY_REPORT_ENTRY`) and hidden replies; `ReportModule.kt` wires the app's HTTP client and Android's network state.
- `core/data/.../store/StoreBuild.kt`: the build's report address (`-Plocus.reportUrl`), from the app module's BuildConfig.
- `feature/chat/.../ReplyReportViewModel.kt` and `ReportSheet.kt`: the sheet, `ReplyReportHost` and the hidden reply's row.
- `tools/report-endpoint/`: the receiving end the owner hosts.

## Problem

Play requires "in-app user reporting or flagging features that allow users to report or flag offensive content to developers" for apps whose AI chat is central, without leaving the app. Locus has no server, keeps chats on the phone, and must never send anything the user didn't choose to.

## Design

**Where.** Report is in the ⋯ menu under each assistant reply, in Locus chats and coding-agent chats (`AssistantText` reads `LocalReplyReporting`, which `ReplyReportHost` provides around each chat). Imported archives don't offer it: those replies weren't written through Locus.

**The sheet.**

- A reason: Offensive or hateful, Sexual, Violent or dangerous, Harassment, Misinformation, Other; and an optional note.
- **Include my message**, off by default: the user's message before the reply.
- **What's sent**: the exact JSON body, built by the same function that builds the request (`ReplyReports.json`), so the preview can't differ from what goes out.
- **Send report**, then Sending (locked), Sent, Failed (with the HTTP status, and Try again) or Offline (nothing tried; Try again).
- **Hide this reply**, there and after sending.

**What's sent**, and nothing else: `v`, `reason`, `note` (when given), `reply`, `prompt` (when turned on), `model` (the reply's saved model id, or `unknown` when the reply has none; for a coding agent, the agent and its model option), `app_version`. Never keys, other messages, files, memory, chat or message ids, or anything that identifies the phone. Values are cut to the endpoint's limits (16,000 characters of reply, 4,000 of prompt, 1,000 of note).

**Builds without a report address** (GitHub and F-Droid): the sheet says reports aren't sent from this build, offers Hide, and links to a new GitHub issue, the only path that leaves the app.

**Activity.** Each sent report is an Activity entry under its chat ("Reported a reply to the developer"), with the body as sent. It's left out of Insights and task receipts. Failed attempts aren't recorded, since nothing was sent.

**Hide.** `AppSettings.hiddenReplies` keeps "chatId/replyId" (at most 500, the oldest dropped). A hidden reply shows as "You hid this reply" with **Show**; the model still has it in the chat. It's a local preference, kept in backups with the settings.

**Privacy map.** With a report address, About & privacy → Where your data goes lists "Reports you send" and the host, opening Activity.

**Endpoint.** `tools/report-endpoint/report.php`: one PHP file that checks the fields and sizes, rate-limits per client (an IPv4 address or an IPv6 /64, under a file lock) and globally, stores no IP address, and appends to dated JSONL files outside the web root that roll off by total size. It refuses to run until its storage directory is set, and refuses one inside the web root. The app posts without following redirects; any 3xx counts as failed. Its README explains hosting and the build command.

## Tests

`ReplyReportsTest` (exact fields, the prompt toggle, no ids, limits), `ReplyReporterTest` (each outcome over a fake HTTP layer, Activity, hiding), `ReplyReportViewModelTest` (the sheet's states, the preview, hide and show), `ReportScreenshots` (every state, and a hidden reply), and `StoreBuildSettingsTest` (the privacy map row).

## Not done

- Reports aren't queued while offline; the sheet says so and Try again sends once connected.
- Moderation itself: reports inform the owner's defaults and documentation; Locus doesn't filter replies.

# Coding on the phone, and everyday use, December 2026

Two questions, researched 2026-12-05: what would make coding in Locus feel like a desktop coding agent (Claude Code, Codex, Cursor, Aider, Cline), and which everyday utilities and use cases people in other fields want from an assistant. It builds on [feature opportunities](feature-opportunities-2026-11.md) and [comparable apps](comparable-apps.md), and doesn't repeat them. Ideas only; no code was copied. The ranking for coding features rests on vendor docs, practitioner write-ups and what the vendors put in their own phone clients: no survey ranks those features. The everyday-use part rests on usage studies and surveys, cited inline. Where a small utility has no survey numbers, this says so.

Checked against the code before writing (a read-only audit of the coding path, the same day): Locus already has file, search, git, shell and service tools; a syntax check after each edit; `todo_write` and plan mode; a Changes card with Undo and Rewind here; shell snapshots; Project Rules (hooks); verification cards; a PTY terminal; a code viewer; a browser that opens `localhost` dev servers; SSH projects; reminders, calendar writes and phone hand-offs.

## What changed in 2026

- **Every vendor's phone client is a remote control, not an IDE.** Claude Code in the Claude app ([mobile](https://code.claude.com/docs/en/mobile), [Remote Control](https://code.claude.com/docs/en/remote-control)), Codex in the ChatGPT app ([OpenAI, 2026-05-14](https://openai.com/index/work-with-codex-from-anywhere/), [Android Authority](https://www.androidauthority.com/openai-unveils-codex-on-chatgpt-mobile-3667443/)) and Copilot's mobile agent show approvals, diffs, test results, screenshots and notifications; the code runs elsewhere. Replit's app is the exception and runs in Replit's cloud ([docs](https://docs.replit.com/platforms/mobile-app)).
- **They need an account, not a key.** Remote Control and cloud sessions need a claude.ai sign-in. Someone with only an API key has no first-party way to code from a phone. Locus runs the agent and the code on the phone with the user's own key, which nobody else offers.
- **Desktop CLIs break on Android.** Claude Code's native binary needs glibc and stopped working in Termux ([issue](https://claudeissues.com/issue/50270-v2-1-113-broken-on-termux-android-native-binary-requires-glibc-no-js-fallback)); write-ups on coding from a phone ([Flavio Copes](https://flaviocopes.com/coding-agents-from-phone/), [Builder.io](https://www.builder.io/blog/claude-code-mobile-phone), [a dev.to build log](https://dev.to/k9i/i-built-a-mobile-app-to-control-claude-code-and-codex-from-my-phone-4d84)) all fall back to SSH or a remote session.

## Coding: what matters most on a phone

Ranked. Each line: what it is, then where Locus stands.

1. **Approvals you can see and answer in one tap**, with a mode per session (ask, accept edits, plan). Locus: per-tool Allow/Ask/Deny, remembered approvals, notification actions. Gap: an edit's approval card shows a summary and raw arguments, not the diff ([#455](https://github.com/springmusk026/locus/issues/455)).
2. **Notifications when a run finishes or needs you.** Locus: present (foreground service, "needs you" feed, approvals waiting banner).
3. **Plan before edits.** Locus: present (plan mode, Run with another model).
4. **A progress checklist.** Locus: present (`todo_write`).
5. **Reviewable diffs.** Phone write-ups agree a short diff is reviewable on a phone and a seven-file refactor isn't: unified diffs, a file list with +/− counts, wrapped lines. Locus: the Changes sheet (unified, per file, Undo). Per-hunk accept was rejected on purpose ([change tracking](../design/change-tracking.md)). Gaps: no syntax colours or line numbers in the sheet; diff body lines that start with `--` or `++` are dropped ([#454](https://github.com/springmusk026/locus/issues/454)).
6. **Checkpoints and rewind.** Locus: present (Undo, Rewind here, shell snapshots).
7. **Visual proof**: a dev-server preview, screenshots, test results. Locus: the browser opens `localhost`, verification cards parse test runs. Gap: none big; a one-tap "Preview" on a running service would help.
8. **The repo's own AGENTS.md or CLAUDE.md**, read automatically. Locus: the project's own instructions file is in the prompt, but a repo's AGENTS.md is only named by `project_info` ([#455](https://github.com/springmusk026/locus/issues/455)).
9. **@-mentions for files.** Exact context without typing paths on a phone keyboard. Locus: missing.
10. **Slash commands.** Locus: `/` opens saved prompts and `/btw`. Missing: built-ins such as compact, rewind, diff, review, init and test.
11. **Git flow**: commit, branch, PR, watch a PR. Locus: `git_inspect`, `git_commit` (Ask, no push), GitHub issues and comments. Missing: a PR tool, and undoing one file to its committed state.
12. **Several threads at once and helpers.** Locus: present (background helpers, chats run in parallel).
13. **Test, then fix, with a cap.** Locus: present (completion check, before-finishing rules that send the agent back at most twice).
14. **Diagnostics after edits.** Locus: syntax checks for seven languages; Rules can run a linter. Missing: Kotlin and Java (no SDK in Locus's Linux).
15. **Hooks.** Locus: Project Rules with three triggers.

Also: voice input for prompts, image paste from the keyboard (Locus: photo picker and camera only, no paste), editing a file by hand (Locus: the viewer is read-only; the terminal's editors are the workaround).

## Everyday use: what people do with assistants

- **ChatGPT** ([OpenAI](https://openai.com/index/how-people-are-using-chatgpt/), [NBER paper](https://cdn.openai.com/pdf/a253471f-8260-40c6-a2cc-aa93fe9f142e/economic-research-chatgpt-usage-paper.pdf), 1.5 million messages): practical guidance is about 29%; most writing requests edit text the user supplied; coding is about 4%; over 70% of use isn't work.
- **Claude** (Anthropic Economic Index, [January](https://www.anthropic.com/research/anthropic-economic-index-january-2026-report) and [March 2026](https://www.anthropic.com/research/economic-index-march-2026-report)): coding about 35%; personal use up from 35% to 42%; coursework down from 19% to 12%.
- **US adults** ([Pew, 2026-06-17](https://www.pewresearch.org/internet/2026/06/17/americans-and-ai-2026/)): looking up information is the top use (42%), work tasks 38%; image or video creation and health questions are minority uses.
- **Students** ([HEPI 2025](https://www.hepi.ac.uk/reports/student-generative-ai-survey-2025/), [2026](https://www.hepi.ac.uk/reports/student-generative-ai-survey-2026/)): explaining concepts (58%) and summarising articles lead.
- **Small business** ([Intuit](https://quickbooks.intuit.com/r/small-business-data/april-2025-survey/), [Network Solutions](https://www.networksolutions.com/blog/small-business-ai-usage-survey/)): marketing copy, emails (66%), brainstorming, images, customer replies, data processing (32%), bookkeeping.
- **Physicians** ([Doximity 2026](https://www.doximity.com/reports/state-of-ai-medicine-report/2026)): literature search (35%) and documentation or dictation (29%).
- **Lawyers** ([Thomson Reuters](https://thomsonreuters.com/en/insights/articles/how-professionals-are-using-ai-for-work), [Bloomberg Law](https://news.bloomberglaw.com/legal-ops-and-tech/analysis-generative-ai-in-legal-practice-whos-using-it-and-how)): legal research, document review and summaries, drafting memos (59%) and correspondence.
- **Reminders and scheduled tasks** shipped as paid features in ChatGPT ([TechCrunch, 2025-01-14](https://techcrunch.com/2025/01/14/chatgpt-now-lets-you-schedule-reminders-and-recurring-tasks)) and Gemini ([TechRadar](https://www.techradar.com/computing/artificial-intelligence/geminis-new-scheduled-actions-feature-puts-catching-up-with-chatgpt-on-its-dayplanner)). Locus has both.

Most of these are things the model already does in a chat. What Locus can add is the part the model does badly or can't reach:

- **Exact arithmetic, units, dates and percentages.** No survey numbers, but models still slip on arithmetic and date sums; a small offline tool makes the answer exact. Everyone needs it: shoppers, students, tradespeople, small-business owners.
- **Editing text where it's written.** Most writing requests are edits of the user's own text. Android's text-selection menu (`ACTION_PROCESS_TEXT`) lets "Rewrite with Locus" appear in any app; Locus doesn't offer it yet.
- **Receipts and expenses.** A photo, read with a vision model, becomes rows in a CSV in the workspace, with a monthly summary. A skill on what Locus already has.
- **Study aids.** Flashcards or a quiz from notes or a PDF, as an artifact.
- **Starter prompts by role.** Students, writers, small business, researchers: saved prompts the user can install in one tap, so a new user sees what Locus is for.
- **Repeating reminders** ([phone integrations](../design/phone-integrations.md#not-done) lists them as not done).
- **QR codes and on-device OCR** would need a new library (ZXing, Tesseract) or Play services (ML Kit, not wanted for F-Droid); vision models already read text in photos. Left for a decision.

## What users dislike, to avoid

1. **"Almost right" output.** It's the top frustration of developers using AI (66%, [Stack Overflow 2025](https://stackoverflow.blog/2025/12/29/developers-remain-willing-but-reluctant-to-use-ai-the-2025-developer-survey-results-are-here/)). Check with tests, a preview or a screenshot before calling a task done (Locus's completion check does this).
2. **Runs stalled on an approval nobody saw, and the opposite, blanket auto-approve.**
3. **Huge diffs and raw terminal dumps on a small screen.** Summarise first, collapse long output (Locus saves long output to a file).
4. **Long prompts on a phone keyboard.** Voice, `/`, @-mentions and saved prompts cut the typing.
5. **Runs killed in the background, and surprise bills.** A reliable foreground service, sessions that resume, a cost meter (Locus has all three).

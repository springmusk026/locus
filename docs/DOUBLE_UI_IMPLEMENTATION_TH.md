# Double UI implementation guardrails (Thai)

Status: initial engineering contract for the Double fork. This document does not claim that the UI has been changed or tested.

## Repository and working branch

- Upstream: `springmusk026/locus`
- User-owned fork: `Sans762/locus`
- Working branch: `double/ux-agent-safe`
- Baseline commit: `f7ad2232023c76a2fc94b2cbfa589d6cd41f8f2d`

## Product rule

The chat is the primary surface. A person should be able to type or dictate a request without first choosing a mode, tool, agent, or Linux command. Advanced controls must remain discoverable but secondary.

## First-screen information hierarchy

1. Conversation and current task status.
2. One clear message composer with send, voice, and attachment actions.
3. A single secondary-controls entry point for model, effort, plan, tools, and temporary-chat options.
4. Separate destinations for Workspace, Browser, Tasks, Activity, and Settings.

Do not put every capability on the first screen. Do not hide a running task's stop/pause action.

## Task status language

Use explicit, user-facing states:
- Ready
- Planning
- Working
- Waiting for approval
- Waiting for your answer
- Checking the result
- Completed
- Failed (with a short reason and a retry/recovery action)

Never show a fake progress state. Status must be derived from the real agent/run state and tool events.

## Agent non-regression boundary

UI-only work must not change:
- `core/agent/AgentLoop.kt`
- agent policy, tool authorization, approval, or safety-review code
- `core/linux` runtime and PRoot lifecycle
- model/provider request construction or streaming
- chat persistence and task recovery

The UI may observe existing state and invoke existing ViewModel actions. It must not implement a second agent loop or simulate tool execution.

## Required verification for every UI change

1. Build the affected module.
2. Run its unit and screenshot tests.
3. Run the app's scripted-model instrumentation test for a complete send → tool call → tool result → final answer cycle.
4. Verify stop/cancel, approval, app background/foreground, and process restoration still work.
5. Inspect screenshots at normal and 200% font scale; no clipped controls or unreadable status.
6. Only then mark the change complete. A successful compile alone is not acceptance.

## Language requirement

The current app locale list and resource tree do not include Thai. Thai must be added consistently across app and feature modules, with placeholders and plurals preserved. Until that work and screenshot review are complete, do not claim the app is fully Thai-localized. English remains available as the fallback.

## Known repository verification facilities

- `docs/TESTING.md`: unit, screenshot, instrumentation, and agent benchmark commands.
- `app/src/androidTest/kotlin/dev/locus/LongTaskTest.kt`: long-running scripted agent task coverage.
- `app/src/androidTest/kotlin/dev/locus/ApprovalTest.kt`: approval flow coverage.
- `feature/chat/src/test/kotlin/dev/locus/feature/chat/HomeScreenshots.kt`: chat/home screenshot coverage.

## First implementation slice

Change only the presentation of the chat composer and its secondary controls. Preserve the existing send callback and ViewModel wiring. The first slice is not complete until the scripted-agent instrumentation test proves that the same request still reaches the real AgentLoop and returns its final result.

## CI trigger and acceptance

- The pull request must run the active `.github/workflows/ci.yml` workflow after every branch update.
- This UI change must at minimum pass unit tests, lint/detekt, debug APK assembly, and chat screenshot recording.
- A zero-run Actions page is not a pass. Do not merge or distribute an APK until the relevant checks have completed successfully.
- The separate instrumentation workflow is not a PR gate; run it explicitly before claiming agent-runtime non-regression.

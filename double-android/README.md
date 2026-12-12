# Double Android

A new Android application project, independent of the Locus app source tree.

## Product constraints
- Local-first inference. No paid hosted AI API, API key, or silent cloud fallback.
- Internet access is reserved for public research and model downloads.
- No AccessibilityService or full-device control.
- Linux is opt-in and must not auto-install, auto-repair, or auto-start.
- Do not claim agent execution until a local inference runtime and tool execution are implemented and verified.

## Current implementation
- Fresh Android application ID: `ai.doubleassistant`
- Kotlin + Jetpack Compose shell and Thai-first command-center UI.
- Explicitly reports that local inference, durable memory, and agent execution are not yet connected.

## Next engineering milestones
1. Integrate and benchmark an Android ARM64 local inference runtime.
2. Add a resumable model manager with verified model provenance and checksums.
3. Implement local conversation storage and portable memory backup/restore.
4. Add a plan/act/verify agent loop with permission-gated tools.
5. Add voice I/O and on-demand Linux workspace.

### Fixed
- **Controls are easier to hit and say what they are.** Segmented switchers (Day / Week / Month, Allow / Ask / Deny, the theme and security choices) keep a 48dp touch row around their track, the browser's address field takes taps across its whole 48dp pill while you type, a backup model's Move up and Remove buttons each get their full 48dp at phone width, the Unlock button says "Unlock" to TalkBack while the fingerprint prompt is up, and a workflow input's Type picker is read once instead of twice. (#665)

### Added
- **The render guard checks touch targets, labels and double stops.** Every screenshot now also fails on a control under 48×48dp, a control with nothing for TalkBack to read, or two controls with the same bounds; exceptions that are right as they are (Material's own sheet drag handle and picker parts) are listed with their reasons in `core/screenshot`'s allowlist (docs/design/design-system.md). Not yet tried on a phone. (#665)

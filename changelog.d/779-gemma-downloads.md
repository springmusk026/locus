### Fixed
- **Downloading Gemma 4 E2B and E4B works again.** New downloads of these two on-device models failed because the files at the download address were replaced on 2026-12-14, so they no longer matched the size and checksum Locus checks. Locus now downloads the exact version it checks against. Models already on the phone are unaffected. Not yet tried on a phone. (#779)

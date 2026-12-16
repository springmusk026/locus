### Fixed
- **The GGUF download list is written safely.** Each save of the download list now goes through a temporary file of its own and a lock shared by everything that reads or writes it, so two saves at once can no longer leave an empty or mixed-up list that drops a paused download. A temporary file left by a crash is cleared at start. Found through a flaky test; not seen on a phone.

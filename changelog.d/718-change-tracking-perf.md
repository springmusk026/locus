### Fixed
- **Agent file edits stay quick as tracked changes pile up.** Recording each edit added up every stored diff in every chat, and an edit in one chat made every open chat read its edit history from storage again. Each edit now only updates a running total, and an open chat reloads its history only when its own changes do. (#718)

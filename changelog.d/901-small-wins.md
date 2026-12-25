### Added
- **See which model OpenRouter chose.** With `openrouter/auto`, another `openrouter/…` router or `typesafe/jev-router`, the reply says which model answered. Its cost and Insights go by that model instead of showing no price. Not yet tried on a phone. (#901)
- **Thinking tokens for Claude in Insights.** The tokens card says how much of the output was thinking, as it already did for other providers. Earlier replies aren't counted. (#901)
- **A Cost row in "What was sent".** It estimates what that one request cost at models.dev's prices, or says why there's no estimate. (#901)

### Fixed
- **Switch model is offered when the error says to pick another model.** The button used to appear only after the same error came back. That includes a chat whose backup models are limited, and an on-device model that was deleted or is too large for the phone; those on-device messages are now translated too. (#901)
- **Three notes now link to the settings page they name:** reminders without exact timing, a result whose channel was removed, and a helper that reached its time limit. (#901)

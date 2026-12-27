### Fixed
- **Costs follow the model that really answered.** When a provider answers with another model than the one you asked for, the reply says "Answered by … instead of …", and budgets, receipts and Insights use that model's price. A dated version or an alias of the same model changes nothing. Tested with recorded replies, not with a live key. (#981)
- **Costs that can't be exact say so.** A request that ran on another service tier, or on a model without a listed price, is counted at the closest known price and marked as rough. (#981)

### Changed
- **OpenRouter's own charge counts instead of an estimate.** Its replies say what each request cost, so budgets, receipts, Insights and "What was sent" use that amount and say it was charged. With your own provider key added at OpenRouter, the estimate stays, because that provider bills you separately. Not yet tried on a phone. (#981, #901)

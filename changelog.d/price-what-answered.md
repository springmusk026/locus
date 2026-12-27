### Fixed
- **Costs follow the model that really answered.** When a provider answers with another model than the one you asked for, the reply says "Answered by … instead of …", and budgets, receipts and Insights use that model's price. A dated version or an alias of the same model changes nothing. Tested with recorded replies, not with a live key.
- **Costs that can't be exact say so.** A request that ran on another service tier, or on a model without a listed price, is counted at the closest known price and marked as rough.

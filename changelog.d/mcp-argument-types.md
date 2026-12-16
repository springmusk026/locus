### Fixed
- **Tools get numbers, not quoted numbers.** When a model sends `"5"` where a tool wants a number (or `"true"` for a yes/no), Locus now sends the right value and tells the model, instead of refusing the call. This works for MCP servers and built-in tools, including Python servers' optional numbers. Values that can't be converted exactly, such as `"5.5"` for a whole number, are still refused, and the refusal now shows the value sent and what to send instead.
- **A repeated mistake gets a clearer nudge.** When the same argument of the same tool is refused a second time in one task, the refusal starts with a short, specific hint.
- **Built-in tools accept large ids.** Whole numbers above about two billion (calendar event ids among them), whole numbers written as `5.0`, and decimals where a tool takes any number are no longer refused.
- **MCP tools in Gemini and llama.cpp chats.** Tool schemas that use references or optional types are rewritten into a form those providers accept, so the arguments stay typed.

### Changed
- **New chats use strict tool mode where the provider has it.** On Anthropic's and OpenAI's own APIs, tools whose arguments fit are sent in strict mode, so the model can't send the wrong type. If the provider refuses a tool's strict form, the chat carries on without strict mode, with nothing to fix. Existing chats keep their tool definitions. *Checked against Anthropic's API; OpenAI not yet tried with a live key.*
- **MCP tools are ready sooner.** Remote MCP servers are listed when a chat starts, so models with built-in tool search see their tools, with typed arguments, from the first message.

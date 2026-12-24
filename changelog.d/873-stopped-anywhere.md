### Fixed

- **A task stopped between two writes keeps its place.** Pressing Stop just as a message was stored could lose it, or send a queued one twice, and a reply cut off at that moment could leave its tool calls unanswered. When storing a tool's result failed, the chat said the tool never ran, so the agent did the work again. (#873)

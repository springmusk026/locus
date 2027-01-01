package dev.locus.core.data.agent

import dev.locus.core.data.repository.ModelDirectory
import dev.locus.core.llm.Support
import dev.locus.core.llm.sendable
import dev.locus.core.model.ApiFormat
import dev.locus.core.model.Message
import dev.locus.core.model.ProviderConfig

/**
 * [messages] as [provider]'s model may get them in a request made outside a run (a side question, Compact now,
 * Summarise from here): an MCP server's pictures only when the model is known to see images, else a note in their
 * place, and a recording's sound unless it is known not to listen, as the run's own requests do
 * (docs/design/mcp-connectors.md, "Pictures in replies"; docs/design/audio-files.md).
 */
internal suspend fun ModelDirectory.picturesFor(provider: ProviderConfig, messages: List<Message>): List<Message> {
    val known = capabilities(provider, provider.model)
    return sendable(messages, if (provider.format == ApiFormat.ON_DEVICE) Support.NO else known.vision, known.audio)
}

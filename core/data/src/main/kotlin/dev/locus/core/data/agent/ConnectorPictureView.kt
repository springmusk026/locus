package dev.locus.core.data.agent

import dev.locus.core.data.repository.ModelDirectory
import dev.locus.core.llm.Support
import dev.locus.core.llm.withoutConnectorPictures
import dev.locus.core.model.ApiFormat
import dev.locus.core.model.Message
import dev.locus.core.model.ProviderConfig

/**
 * [messages] as [provider]'s model may get them in a request made outside a run (a side question, Compact now,
 * Summarise from here): an MCP server's pictures only when the model is known to see images, else a note in their
 * place, as the run's own requests do (docs/design/mcp-connectors.md, "Pictures in replies").
 */
internal suspend fun ModelDirectory.picturesFor(provider: ProviderConfig, messages: List<Message>): List<Message> {
    val sees = provider.format != ApiFormat.ON_DEVICE && capabilities(provider, provider.model).vision == Support.YES
    return if (sees) messages else withoutConnectorPictures(messages)
}

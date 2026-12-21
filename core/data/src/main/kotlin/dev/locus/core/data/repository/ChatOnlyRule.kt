package dev.locus.core.data.repository

import dev.locus.core.data.agent.chatModelWindow
import dev.locus.core.llm.Support
import dev.locus.core.model.effectiveModel
import javax.inject.Inject

/**
 * Whether a chat that starts on a model declares no tools ([dev.locus.core.model.Conversation.chatOnly]).
 *
 * A chat's tool list is part of its cached prompt prefix, so it's fixed once the first message is sent.
 * Before that it can still follow the model: a chat about to start on a model known not to call tools
 * (an on-device model too small to use them, [dev.locus.core.model.SmallModels], or one whose template
 * has none, or a cloud model its provider lists without tool calling) starts chat only, rather than
 * declaring tools it would call and be refused (docs/design/model-capabilities.md, "Small models and tools").
 * Unknown never counts as no.
 */
fun interface ChatOnlyRule {
    /** For [model] of [providerId] (null: the provider's default). */
    suspend fun startsChatOnly(providerId: String?, model: String?): Boolean

    companion object {
        /** Every chat declares its tools (tests that don't look at this). */
        val Never = ChatOnlyRule { _, _ -> false }
    }
}

/** [ChatOnlyRule] from what [ModelDirectory] knows of the model, without waiting on the network. */
class ModelChatOnlyRule @Inject constructor(
    private val settings: SettingsRepository,
    private val directory: ModelDirectory,
) : ChatOnlyRule {
    override suspend fun startsChatOnly(providerId: String?, model: String?): Boolean {
        val provider = settings.current().provider(providerId) ?: return false
        val id = provider.effectiveModel(model).ifBlank { return false }
        return directory.capabilities(provider, id).tools == Support.NO
    }
}

/**
 * The context window a new chat's prompt is sized for, from the model it starts on (#586): an on-device
 * provider's saved window is its default model's, and a chat may run another one (an imported 4K GGUF model
 * beside a 16K default). Null when unknown: the provider's saved window is used only on its default model (#717).
 */
fun interface ChatWindowRule {
    /** For [model] of [providerId] (null: the provider's default). */
    suspend fun contextWindow(providerId: String?, model: String?): Int?

    companion object {
        /** The provider's saved window (tests that don't look at this). */
        val Saved = ChatWindowRule { _, _ -> null }
    }
}

/**
 * [ChatWindowRule] from what [ModelDirectory] knows of an on-device model; on any other provider the window of the
 * model the chat starts on, as the meter and compaction measure it ([chatModelWindow]): the saved window on the
 * provider's default model, else the model's own, null when unknown (#717).
 */
class ModelChatWindowRule @Inject constructor(
    private val settings: SettingsRepository,
    private val directory: ModelDirectory,
) : ChatWindowRule {
    override suspend fun contextWindow(providerId: String?, model: String?): Int? {
        val current = settings.current()
        val provider = current.provider(providerId) ?: return null
        val id = provider.effectiveModel(model)
        return when {
            id.isBlank() -> null
            provider.format != dev.locus.core.model.ApiFormat.ON_DEVICE -> directory.chatModelWindow(provider.copy(model = id), current)
            else -> directory.capabilities(provider, id).contextWindow?.takeIf { w -> w > 0 }
        }
    }
}

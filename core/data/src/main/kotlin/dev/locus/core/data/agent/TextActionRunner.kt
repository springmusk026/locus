package dev.locus.core.data.agent

import dev.locus.core.agent.TextAction
import dev.locus.core.agent.TextActionPrompts
import dev.locus.core.data.auth.ProviderAccess
import dev.locus.core.data.repository.SettingsRepository
import dev.locus.core.data.repository.UsageLog
import dev.locus.core.linux.EngineText
import dev.locus.core.llm.ChatEvent
import dev.locus.core.llm.ChatModel
import dev.locus.core.llm.ChatRequest
import dev.locus.core.model.ApiFormat
import dev.locus.core.model.Message
import dev.locus.core.model.Part
import dev.locus.core.model.ProviderConfig
import dev.locus.core.model.Role
import dev.locus.core.model.UsageSource
import dev.locus.core.ondevice.OnDeviceEngines
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

/** How a text action ended. */
sealed interface TextActionOutcome {
    /** The new text, from [model]. */
    data class Done(val text: String, val model: String) : TextActionOutcome

    /** No model to ask: none set up, or the default one can't answer yet ([problem]: no key, not signed in). Settings fixes it. */
    data class NoModel(val problem: EngineText? = null) : TextActionOutcome

    /** The request failed (the network, the provider, an empty answer); trying again may work. [message] is the provider's or Locus's words. */
    data class Failed(val message: String?) : TextActionOutcome
}

/** Runs one text action. An interface so the sheet's view model can be tested without a provider. */
fun interface TextActionEngine {
    suspend fun run(action: TextAction, text: String, language: String?): TextActionOutcome
}

/**
 * Locus in another app's text-selection menu (docs/design/everyday-tools.md): one request on the user's
 * default model, without tools, a chat or memory, through the same provider layer as chats (keys, key
 * pools, proxies, on-device models). Its tokens are recorded under [UsageSource.TEXT_ACTION], so
 * Insights counts what it cost. Nothing is stored but that usage row.
 */
@Singleton
class TextActionRunner @Inject constructor(
    private val settings: SettingsRepository,
    private val access: ProviderAccess,
    private val onDevice: OnDeviceEngines,
    private val usage: UsageLog,
) : TextActionEngine {
    override suspend fun run(action: TextAction, text: String, language: String?): TextActionOutcome {
        val current = settings.current()
        val provider = current.provider(current.defaultProviderId)
        val problem = provider?.let { access.problem(it) }
        return when {
            provider == null -> TextActionOutcome.NoModel()
            problem != null -> TextActionOutcome.NoModel(problem.text)
            else -> ask(provider, action, text, language) { p -> if (p.format == ApiFormat.ON_DEVICE) onDevice.chatModel(p.model) else access.chatModel(p) }
        }
    }

    private suspend fun ask(provider: ProviderConfig, action: TextAction, text: String, language: String?, open: suspend (ProviderConfig) -> ChatModel): TextActionOutcome {
        val sized = provider.copy(maxOutputTokens = TextActionPrompts.maxOutputTokens(text))
        val startedAt = System.currentTimeMillis()
        val message = Message(UUID.randomUUID().toString(), "text-action", Role.USER, listOf(Part.Text(TextActionPrompts.user(text))), startedAt)
        // Never repeated, so a cache write would only add cost.
        val request = ChatRequest(system = TextActionPrompts.system(action, language), messages = listOf(message), tools = emptyList(), cache = false)
        // Any failure (network, provider, an on-device engine that won't load) ends as Failed; only cancellation goes up.
        val attempt = runCatching {
            withTimeoutOrNull(TIMEOUT_MS) { open(sized).stream(request).filterIsInstance<ChatEvent.Completed>().first().turn }
        }
        val error = attempt.exceptionOrNull()
        if (error is CancellationException) throw error
        val turn = attempt.getOrNull()
        return when {
            error != null -> TextActionOutcome.Failed(access.scrubForDisplay(error.message.orEmpty()).takeIf { it.isNotBlank() })
            turn == null -> TextActionOutcome.Failed(null)
            else -> {
                val model = turn.servedModel ?: provider.model
                usage.record(UsageSource.TEXT_ACTION, null, provider.id, model, turn.usage, System.currentTimeMillis() - startedAt)
                TextActionPrompts.clean(turn.text).takeIf { it.isNotEmpty() }?.let { TextActionOutcome.Done(it, model) }
                    ?: TextActionOutcome.Failed(null)
            }
        }
    }

    private companion object {
        /** A long translation on a slow model still fits; a stalled connection doesn't hold the sheet forever. */
        const val TIMEOUT_MS = 120_000L
    }
}

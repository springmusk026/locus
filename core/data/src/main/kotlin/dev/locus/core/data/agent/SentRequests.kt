package dev.locus.core.data.agent

import dev.locus.core.agent.ColdClearing
import dev.locus.core.agent.ContextBreakdown
import dev.locus.core.agent.SecretScrubber
import dev.locus.core.agent.SentRequest
import dev.locus.core.agent.SentRequestLog
import dev.locus.core.agent.SentView
import dev.locus.core.data.repository.ConversationRepository
import dev.locus.core.data.repository.ModelDirectory
import dev.locus.core.data.repository.SettingsRepository
import dev.locus.core.data.repository.priceLookup
import dev.locus.core.datastore.SecretStore
import dev.locus.core.llm.ChatModel
import dev.locus.core.llm.ChatRequest
import dev.locus.core.llm.ModelCatalogIndex
import dev.locus.core.llm.wireBody
import dev.locus.core.model.ApiFormat
import dev.locus.core.model.AppSettings
import dev.locus.core.model.ProviderConfig
import dev.locus.core.model.ReplyInfo
import dev.locus.core.model.RequestCost
import dev.locus.core.model.TokenUsage
import dev.locus.core.ondevice.OnDeviceText
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import javax.inject.Inject
import javax.inject.Singleton

/**
 * "What was sent": the chat's recent model requests, kept in memory only ([SentRequestLog]) as the
 * exact inputs the adapter got, and turned into a scrubbed [SentView] only when the user opens one.
 * The body is rebuilt with the adapter's own `buildBody` ([wireBody]), so the run pays nothing for it.
 */
@Singleton
class SentRequests @Inject constructor(
    private val secrets: SecretStore,
    private val conversations: ConversationRepository,
    private val settings: SettingsRepository,
    private val directory: ModelDirectory,
) {
    private val log = SentRequestLog()

    /** Called by the agent loop for each request of a chat's own run. */
    fun record(conversationId: String, model: ChatModel, provider: ProviderConfig, request: ChatRequest, replyId: String?) =
        log.record(conversationId, SentRequest(model, provider, request, replyId, System.currentTimeMillis()))

    /** Whether the request behind reply [replyId] is still kept. */
    fun hasReply(conversationId: String, replyId: String): Boolean = log.forReply(conversationId, replyId) != null

    /** The request that produced [replyId], or the chat's latest when [replyId] is null; null when none is kept. */
    suspend fun view(conversationId: String, replyId: String?): SentView? {
        val sent = (if (replyId == null) log.latest(conversationId) else log.forReply(conversationId, replyId)) ?: return null
        return build(conversationId, sent)
    }

    /**
     * What filled the context in the chat's latest request (`/context`), from the exact request kept in the log and
     * the usage its reply reported; null when no request is kept (none sent yet, or the app restarted since).
     * [window] is the chat model's context window, when known. Worked out off the main thread.
     * While the chat [running] the newest request may be one whose reply isn't saved yet, which would show as an
     * estimate and then change: the latest request that has a reply stands in (the latest, when none has).
     */
    suspend fun breakdown(conversationId: String, window: Int?, running: Boolean = false): ContextBreakdown? {
        val sent = (if (running) log.latestReplied(conversationId) else null) ?: log.latest(conversationId) ?: return null
        return withContext(Dispatchers.IO) {
            val reported = sent.replyId?.let { id -> conversations.history(conversationId).firstOrNull { it.id == id }?.usage }
            val onDevice = sent.provider.format == ApiFormat.ON_DEVICE
            // On device the engine is given only the tools the model can take (OnDeviceText), as "What was sent" shows.
            val tools = if (onDevice) OnDeviceText.declaredTools(sent.model, sent.request) else sent.request.tools
            // A summary written on the server inside the request is billed beside it, not part of its prompt.
            ContextBreakdown.of(sent.request, reported?.withoutCompaction, window, tools, onDevice)
        }
    }

    private suspend fun build(conversationId: String, sent: SentRequest): SentView = withContext(Dispatchers.IO) {
        // Read from the request's own messages, so it holds for every format (on-device too).
        val cleared = ColdClearing.clearedIn(sent.request.messages)
        buildBody(conversationId, sent).copy(cleared = cleared)
    }

    private suspend fun buildBody(conversationId: String, sent: SentRequest): SentView {
        val scrubber = SecretScrubber(secrets.valuesForScrubbing())
        val provider = sent.provider
        return if (provider.format == ApiFormat.ON_DEVICE) {
            SentView.fromOnDevice(provider.name, provider.model, sent.request.system, OnDeviceText.declaredTools(sent.model, sent.request), OnDeviceText.turns(sent.request), scrubber)
        } else {
            val reply = sent.replyId?.let { id -> conversations.history(conversationId).firstOrNull { it.id == id } }
            val reported = reply?.usage
            val body = sent.model.wireBody(sent.request)
            if (body == null) {
                SentView.fromOnDevice(provider.name, provider.model, sent.request.system, sent.request.tools, emptyList(), scrubber)
            } else {
                SentView.fromBody(provider.format, provider.name, provider.model, provider.baseUrl, body, scrubber, reportedUsage = reported)
                    .copy(cost = reported?.let { sentCost(settings.current(), directory.index(), provider, reply.reply, it, RequestCost.sentAt(reply.createdAt, reply.reply?.totalMs)) })
            }
        }
    }
}

/** [usage] at the price of the model that answered ([reply]; a backup or a router's choice too), else of the one [asked], for a request sent [at]. */
internal fun sentCost(settings: AppSettings, catalog: ModelCatalogIndex?, asked: ProviderConfig, reply: ReplyInfo?, usage: TokenUsage, at: Long): SentView.Cost {
    val model = reply?.model?.ifBlank { null } ?: asked.model
    val lookup = priceLookup(settings, catalog)
    val cost = RequestCost.of(usage, model) { lookup(reply?.providerId ?: asked.id, it, at) }
    return when {
        // A charge needs no price list.
        cost?.charged == true -> SentView.Cost.Known(cost.usd, charged = true)
        !settings.modelCatalog -> SentView.Cost.PricesOff
        catalog == null -> SentView.Cost.NotLoaded
        cost == null -> SentView.Cost.NoPrice(model)
        else -> SentView.Cost.Known(cost.usd, cost.rough, atLeast = cost.atLeast)
    }
}

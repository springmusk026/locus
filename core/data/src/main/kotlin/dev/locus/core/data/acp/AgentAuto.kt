package dev.locus.core.data.acp

import dev.locus.core.agent.SecretScrubber
import dev.locus.core.agent.ToolReviewer
import dev.locus.core.data.agent.HelperModel
import dev.locus.core.data.agent.ReviewerModel
import dev.locus.core.data.agent.pricedBudget
import dev.locus.core.data.repository.ModelDirectory
import dev.locus.core.data.repository.SettingsRepository
import dev.locus.core.datastore.SecretStore
import dev.locus.core.datastore.valuesOrThrow
import dev.locus.core.model.ApiFormat
import dev.locus.core.model.ProviderConfig
import dev.locus.core.model.ReviewerMode
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Auto in the coding agents' chats ([ExternalAuto]): whether it's on, and the model that reviews. An agent's chat has no
 * provider of its own in Locus, so that is the helper model the user chose, or their default one.
 */
@Singleton
class AgentAuto @Inject constructor(
    private val settings: SettingsRepository,
    private val reviewers: ReviewerModel,
    private val helper: HelperModel,
    private val directory: ModelDirectory,
    private val vault: SecretStore,
) {
    /** Whether Auto is on; one switch for every chat. */
    val on: Flow<Boolean> = settings.settings.map { it.reviewerMode == ReviewerMode.AUTO }.distinctUntilChanged()

    suspend fun set(on: Boolean) = settings.setAuto(on)

    /** Auto for chat [chatId] with [agent]; its reviews count as the chat's usage. */
    fun of(chatId: String, agent: String, where: ExternalWhere) = ExternalAuto(
        agent, where,
        on = { settings.current().reviewerMode == ReviewerMode.AUTO },
        reviews = { ExternalAuto.Reviews(reviewer(chatId), budget(chatId)) },
        scrubber = { SecretScrubber(vault.valuesOrThrow())::scrub },
    )

    /** Chosen anew for each review: a model or key the user changes meanwhile counts from the next one. */
    private fun reviewer(chatId: String) = ToolReviewer { ctx -> reviewers.reviewerOrAsk(default(), chatId).review(ctx) }

    /** The user's task budget for a turn's reviews, which are all Locus spends on it. Its time limit isn't for the agent's own work. */
    private suspend fun budget(chatId: String) = settings.current().let { s ->
        s.taskBudget.copy(minutes = null).takeUnless { it.isOff }?.let { pricedBudget(directory, s, it, helper.providerFor(default(), chatId, automatic = false)) }
    }

    /** The on-device model doesn't review; the agent's chat isn't one of its own, so a helper the user chose still may. */
    private suspend fun default(): ProviderConfig? = settings.current().provider(null)?.takeIf { it.format != ApiFormat.ON_DEVICE }
}

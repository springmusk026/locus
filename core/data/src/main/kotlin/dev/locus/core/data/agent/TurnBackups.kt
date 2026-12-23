package dev.locus.core.data.agent

import dev.locus.core.agent.AgentLoop
import dev.locus.core.agent.Outcome
import dev.locus.core.llm.Failover
import dev.locus.core.llm.LlmException
import dev.locus.core.model.AppSettings
import dev.locus.core.model.BackupLimit
import dev.locus.core.model.BackupRules
import dev.locus.core.model.BackupUse
import dev.locus.core.model.Conversation
import dev.locus.core.model.FallbackChain
import dev.locus.core.model.ModelRef
import dev.locus.core.model.ProviderConfig

/** The settings and the chat's project as they are now, for a choice narrowed while the turn runs ([TurnBackups.now]). */
internal class BackupsNow(val settings: AppSettings, val projectId: String?)

/**
 * The backup models one turn may move to (docs/design/fallbacks.md, "Per project and chat"): the user's list as the
 * chat and its project allowed it when the turn started, and [limit], the setting that left some of the list out. So
 * a scheduled run, a workflow, a plan run, a resumed approval, Telegram and voice mode follow their chat and project
 * like a message typed in the chat. A choice narrowed while the turn runs (a message typed mid-run joins it) applies
 * at once: [allowsNow] reads it again before each switch, and [limitFor] names the stricter of the two. Widening
 * waits for the next turn, since [chain] was built from the start's.
 */
internal class TurnBackups(
    val chain: List<Pair<ProviderConfig, String>>,
    private val limit: BackupLimit?,
    private val conversationId: String? = null,
    /** The chat's own provider, with the model the turn runs on. */
    private val base: ProviderConfig? = null,
    /** The settings and the chat's project now; null for a turn with nothing to re-read (no backups). */
    private val now: (suspend () -> BackupsNow)? = null,
) {
    /** Whether a switch to [backup] is still allowed: false once the chat or its project narrowed the choice past it. */
    suspend fun allowsNow(backup: ProviderConfig): Boolean {
        val current = now?.invoke()
        val primary = base
        return current == null || primary == null || BackupRules.allows(BackupRules.effective(current.settings, current.projectId, conversationId), primary, backup)
    }

    /**
     * What a failure with [error] says of the setting: only for an error a backup would have been tried for. The
     * stricter of the turn's start and now, so a run that failed after the choice was narrowed says why.
     */
    suspend fun limitFor(error: LlmException?): BackupLimit? {
        if (error == null || !wouldSwitch(error)) return null
        val current = now?.invoke()
        val primary = base
        val later = if (current != null && primary != null) BackupRules.leftOut(current.settings, primary, primary.model, current.projectId, conversationId) else null
        return if (later != null && later.use.ordinal > (limit?.use ?: BackupUse.LIST).ordinal) later else limit
    }

    companion object {
        /**
         * [outcome] with [limit]'s sentence after its message, when it failed for want of a backup the setting left out:
         * the run's error, the task's receipt and a scheduled run's notice say it in English. Any other outcome as it is.
         */
        fun explain(outcome: Outcome, limit: BackupLimit?): Outcome {
            val failed = outcome as? Outcome.Failed ?: return outcome
            return limit?.let { failed.copy(message = failed.message + BackupLimit.SEPARATOR + it.english) } ?: outcome
        }

        /**
         * The backups for a turn of [conversation] on [provider] (its model as the turn uses it), from [settings] as the
         * turn read them, with [now] to read the choice again as the turn runs. A comparison's second answer is that
         * model or nothing ([compare]): no backups, and nothing to explain.
         */
        fun of(settings: AppSettings, provider: ProviderConfig, conversation: Conversation, compare: ModelRef?, now: (suspend () -> BackupsNow)? = null): TurnBackups {
            if (compare != null) return TurnBackups(emptyList(), null)
            val use = BackupRules.effective(settings, conversation.projectId, conversation.id)
            return TurnBackups(
                FallbackChain.resolve(settings, provider, provider.model, use),
                BackupRules.leftOut(settings, provider, provider.model, conversation.projectId, conversation.id),
                conversation.id, provider, now,
            )
        }

        /** Whether the loop moves to a backup on [e] ([Failover]); never for a dropped connection or a bad request. */
        fun wouldSwitch(e: LlmException): Boolean =
            (Failover.switchesNow(e) || Failover.switchesAfterRetries(e)) && e.message?.startsWith(AgentLoop.CONNECTION_DROPPED) != true
    }
}

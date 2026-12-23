package dev.locus.core.data.agent

import dev.locus.core.agent.AgentLoop
import dev.locus.core.agent.Outcome
import dev.locus.core.llm.Failover
import dev.locus.core.llm.LlmException
import dev.locus.core.model.AppSettings
import dev.locus.core.model.BackupLimit
import dev.locus.core.model.BackupRules
import dev.locus.core.model.Conversation
import dev.locus.core.model.FallbackChain
import dev.locus.core.model.ModelRef
import dev.locus.core.model.ProviderConfig

/**
 * The backup models one turn may move to, read with the rest of the turn's settings as it starts
 * (docs/design/fallbacks.md, "Per project and chat"): the user's list as the chat and its project allow it, and
 * [limit], the setting that left some of the list out. So a scheduled run, a workflow, a plan run, a resumed
 * approval, Telegram and voice mode follow their chat and project like a message typed in the chat.
 */
internal class TurnBackups(val chain: List<Pair<ProviderConfig, String>>, private val limit: BackupLimit?) {
    /** What a failure with [error] says of [limit]: only for an error a backup would have been tried for. */
    fun limitFor(error: LlmException?): BackupLimit? = limit?.takeIf { error != null && wouldSwitch(error) }

    /**
     * [outcome] with [limit]'s sentence after its message, when it failed for want of a backup the setting left out:
     * the run's error, the task's receipt and a scheduled run's notice say it in English. Any other outcome as it is.
     */
    fun explain(outcome: Outcome): Outcome {
        val failed = outcome as? Outcome.Failed ?: return outcome
        return limitFor(failed.error)?.let { failed.copy(message = failed.message + BackupLimit.SEPARATOR + it.english) } ?: outcome
    }

    companion object {
        /**
         * The backups for a turn of [conversation] on [model] of [base], from [settings] as the turn read them. A
         * comparison's second answer is that model or nothing ([compare]): no backups, and nothing to explain.
         */
        fun of(settings: AppSettings, base: ProviderConfig, model: String, conversation: Conversation, compare: ModelRef?): TurnBackups {
            if (compare != null) return TurnBackups(emptyList(), null)
            val use = BackupRules.effective(settings, conversation.projectId, conversation.id)
            return TurnBackups(
                FallbackChain.resolve(settings, base, model, use),
                BackupRules.leftOut(settings, base, model, conversation.projectId, conversation.id),
            )
        }

        /** Whether the loop moves to a backup on [e] ([Failover]); never for a dropped connection or a bad request. */
        fun wouldSwitch(e: LlmException): Boolean =
            (Failover.switchesNow(e) || Failover.switchesAfterRetries(e)) && e.message?.startsWith(AgentLoop.CONNECTION_DROPPED) != true
    }
}

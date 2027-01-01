package dev.locus.core.data.tasks

import android.content.Context
import androidx.hilt.work.HiltWorker
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import dagger.hilt.android.qualifiers.ApplicationContext
import dev.locus.core.data.R
import dev.locus.core.data.agent.AgentRunner
import dev.locus.core.data.agent.WakeLockBudget
import dev.locus.core.data.agent.counted
import dev.locus.core.data.attention.ChatPresence
import dev.locus.core.data.lock.AppLock
import dev.locus.core.data.needsyou.NeedsYouNotifier
import dev.locus.core.data.repository.ConversationRepository
import dev.locus.core.data.repository.SettingsRepository
import dev.locus.core.llm.DeviceConditions
import javax.inject.Inject

/**
 * The Android side of a follow-up ([FollowUpRun]), as [TaskWorker] is a scheduled task's: the hot-phone hold, the
 * notification, and the reach-me channels. It always succeeds: a follow-up that has to wait enqueues its next try itself.
 */
@HiltWorker
class FollowUpWorker @AssistedInject constructor(
    @Assisted context: Context,
    @Assisted params: WorkerParameters,
    private val followUps: FollowUpRun,
    private val tell: FollowUpTeller,
    private val conditions: DeviceConditions,
    private val settings: SettingsRepository,
    private val wakeBudget: WakeLockBudget,
) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result = wakeBudget.counted {
        val id = inputData.getString(KEY_ID) ?: return@counted Result.success()
        val hot = conditions.state.value.hot && settings.current().power.deferWhenHot
        followUps.run(id, hot)?.let { tell.tell(id, it) }
        Result.success()
    }

    companion object {
        const val KEY_ID = "follow_up_id"
    }
}

/** Tells the user what a follow-up found, where a scheduled run's result would be told. */
class FollowUpTeller @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val appLock: AppLock,
    private val needsYou: NeedsYouNotifier,
    private val tasks: TaskRepository,
    private val runner: AgentRunner,
    private val conversations: ConversationRepository,
    private val settings: SettingsRepository,
) {
    suspend fun tell(id: String, result: FollowUpResult) {
        // What it proposed waits in Needs you, whose one summary notification stands for the result too.
        if (result.proposed) return needsYou.refresh(newSince = System.currentTimeMillis() - ScheduledRun.RUN_BUDGET.inWholeMilliseconds)
        val notices = ResultNotifications(context, appLock)
        val lock = notices.lockNow(listOf(result.conversationId))
        val locked = result.conversationId in lock.lockedChats
        // Read after the lock: deleting a chat also drops its lock, and a deleted chat is never named.
        val chatTitle = conversations.get(result.conversationId)?.title ?: return
        // The chat's name is its content: a locked one isn't named.
        val title = if (locked) context.getString(R.string.data_notif_follow_up_locked) else context.getString(R.string.data_notif_follow_up, chatTitle)
        // On screen, the chat itself shows it.
        if (!ChatPresence.onScreen(result.conversationId)) {
            val quiet = result.conversationId in settings.current().mutedChats
            notices.post(TaskResultLink("follow-up:$id", result.conversationId), titleText(title, result.outcome), result.text, lock, quiet)
        }
        if (!locked) tasks.deliver(result.conversationId, channelTitle("Follow-up: $chatTitle", result.outcome), runner.forChannels(result.conversationId, result.text))
    }
}

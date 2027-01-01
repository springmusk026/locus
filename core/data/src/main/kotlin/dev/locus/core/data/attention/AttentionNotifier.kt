package dev.locus.core.data.attention

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ProcessLifecycleOwner
import dagger.hilt.android.qualifiers.ApplicationContext
import dev.locus.core.data.acp.asked
import dev.locus.core.data.acp.title
import dev.locus.core.data.R
import dev.locus.core.data.acp.AcpElicitation
import dev.locus.core.data.agent.NotificationPhrases
import dev.locus.core.data.agent.approvalTitle
import dev.locus.core.data.agent.questionBody
import dev.locus.core.data.agent.questionTitle
import dev.locus.core.data.agent.ScreenOffNotice
import dev.locus.core.data.di.ApplicationScope
import dev.locus.core.data.lock.AppLock
import dev.locus.core.data.lock.LockedNotifications
import dev.locus.core.data.lock.LockedNotifications.privateWhenLocked
import dev.locus.core.linux.EngineText
import dev.locus.core.model.AppLockSettings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Posts the "needs you" notifications (docs/design/needs-you.md): one per item on [AttentionList], on the high-importance
 * approvals or questions channel, in one group with a summary, each cancelled as soon as its item leaves the list. Runs
 * for the app's life from [start] (the Application), whether or not a turn keeps [dev.locus.core.data.agent.AgentService]
 * up: a coding agent asking for a sign-in has no turn running.
 */
@Singleton
class AttentionNotifier @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val list: AttentionList,
    private val appLock: AppLock,
    private val phrases: NotificationPhrases,
    @param:ApplicationScope private val scope: CoroutineScope,
) {
    internal val actions = AttentionActions(context)
    private val sink = Sink()
    private val poster = AttentionPoster(sink)
    private val started = AtomicBoolean(false)
    private val again = MutableStateFlow(0)
    private val _covered = MutableStateFlow<String?>(null)

    /** Items whose answer from the notification waited for the unlock ([remind]): their notification says so. */
    private val unlockAsked: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()

    /** The item the Live Update offers buttons for now ([cover]); it gets no notification of its own. */
    val covered: StateFlow<String?> = _covered.asStateFlow()

    /** Until the lock's settings are read, every chat counts as locked ([AskLock]). */
    private val lock: AskLock get() = AskLock.of(appLock.status.value?.settings)

    /** Once per process, from the Application. */
    fun start() {
        if (!started.compareAndSet(false, true)) return
        sink.ensureChannels()
        // What the last process posted is stale: whatever still waits is posted again from the list.
        sink.cancelStale()
        scope.launch {
            var lastLock: AskLock? = null
            combine(
                list.items,
                ProcessLifecycleOwner.get().lifecycle.currentStateFlow.map { it.isAtLeast(Lifecycle.State.STARTED) }.distinctUntilChanged(),
                _covered,
                appLock.status.map { AskLock.of(it?.settings) }.distinctUntilChanged(),
                again,
            ) { items, visible, covered, lock, _ -> Triple(items, visible to covered, lock) }
                .collect { (items, view, lockNow) ->
                    val force = lastLock != null && lastLock != lockNow
                    lastLock = lockNow
                    // "Open Locus to answer" lasts while the item waits and Locus stays off screen.
                    unlockAsked.retainAll(if (view.first) emptySet() else items.mapTo(HashSet()) { it.key })
                    poster.update(items, appVisible = view.first, covered = view.second, force = force)
                }
        }
    }

    /** The Live Update shows [key]'s buttons now (null: none); [dev.locus.core.data.agent.AgentService] says so. */
    fun cover(key: String?) {
        _covered.value = key
    }

    /** [key]'s button answered nothing: its notification goes, and comes back if the item still waits. */
    fun dismiss(key: String) {
        sink.cancel(key)
        poster.forget(key)
        again.update { it + 1 }
    }

    /**
     * [key]'s answer from its notification needs the unlock first ([NotificationAnswerGate]) and was left waiting: its
     * notification is posted again with "Open Locus to answer", and its tap opens the chat, where Locus's own lock
     * applies and the card answers it. Only the first refusal alerts; later ones repost it quietly (which also ends a
     * Reply's spinner). Nothing is posted while Locus is on screen.
     */
    fun remind(key: String) {
        unlockAsked += key
        // Taken down first so it alerts again (it's posted with setOnlyAlertOnce); updated in place otherwise.
        if (poster.remind(key)) sink.cancel(key)
        again.update { it + 1 }
    }

    /** [remind] for the first waiting item [match] picks; none: nothing waits, so there's nothing to answer. */
    fun remindWhere(match: (Attention) -> Boolean) {
        find(match)?.let { remind(it.key) }
    }

    /** The first waiting item [match] picks. */
    fun find(match: (Attention) -> Boolean): AttentionItem? = list.items.value.firstOrNull { match(it.attention) }

    private fun words(text: EngineText): String = text.asString(context.resources)

    private inner class Sink : AttentionSink {
        private val manager get() = NotificationManagerCompat.from(context)

        override fun enabled(): Boolean = manager.areNotificationsEnabled()

        override fun show(item: AttentionItem, alert: Boolean, brief: Boolean) {
            val a = item.attention
            val channel = if (a.kind == dev.locus.core.data.agent.WaitingKind.QUESTION) QUESTION_CHANNEL else APPROVAL_CHANNEL
            val lock = lock
            val builder = if (lock.locked(a.chatId)) lockedChat(channel, a.chatId) else describe(a, channel, lock.privacy)
            // Only to alert: the Live Update has the buttons, so this goes once it has peeked.
            if (brief) builder.setTimeoutAfter(BRIEF_MILLIS)
            if (item.key in unlockAsked) builder.setSubText(context.getString(R.string.data_notif_open_to_answer))
            val notification = builder
                .look(context, NoticeLook.WAITING)
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setOnlyAlertOnce(true)
                .setSilent(!alert)
                .setGroup(GROUP)
                .setSortKey(item.since.toString().padStart(SORT_DIGITS, '0'))
                .setWhen(item.since)
                .setContentIntent(actions.open(a.chatId))
                .privateWhenLocked(context, lock.privacy, channel)
                .build()
            @Suppress("MissingPermission")
            manager.notify(TAG, idOf(item.key), notification)
        }

        override fun cancel(key: String) = manager.cancel(TAG, idOf(key))

        override fun summary(items: List<AttentionItem>) {
            if (items.isEmpty()) {
                manager.cancel(TAG, SUMMARY_ID)
                return
            }
            val lock = lock
            val style = NotificationCompat.InboxStyle()
            items.take(SUMMARY_LINES).forEach { style.addLine(if (lock.locked(it.chatId)) LockedNotifications.lockedChatText(context) else words(lineOf(it.attention))) }
            val title = context.resources.getQuantityString(R.plurals.data_needs_you_title, items.size, items.size)
            @Suppress("MissingPermission")
            manager.notify(
                TAG, SUMMARY_ID,
                NotificationCompat.Builder(context, APPROVAL_CHANNEL)
                    .look(context, NoticeLook.WAITING)
                    .setContentTitle(title)
                    .setStyle(style.setSummaryText(title))
                    .setGroup(GROUP)
                    .setGroupSummary(true)
                    .setGroupAlertBehavior(NotificationCompat.GROUP_ALERT_CHILDREN)
                    .setSilent(true)
                    .setNumber(items.size)
                    .setContentIntent(actions.open(null))
                    .privateWhenLocked(context, lock.privacy, APPROVAL_CHANNEL)
                    .build(),
            )
        }

        /** Removes what an earlier process posted, and the single approval and question notifications Locus posted before. */
        fun cancelStale() {
            runCatching {
                context.getSystemService(NotificationManager::class.java).activeNotifications.filter { it.tag == TAG }.forEach { manager.cancel(TAG, it.id) }
            }
            ScreenOffNotice.cancelLeftOver(context)
            manager.cancel(LEGACY_APPROVAL_ID)
            manager.cancel(LEGACY_QUESTION_ID)
        }

        fun ensureChannels() {
            val m = context.getSystemService(NotificationManager::class.java)
            m.createNotificationChannel(
                NotificationChannel(APPROVAL_CHANNEL, context.getString(R.string.data_notif_channel_approvals), NotificationManager.IMPORTANCE_HIGH).apply {
                    description = context.getString(R.string.data_notif_channel_approvals_description)
                },
            )
            m.createNotificationChannel(
                NotificationChannel(QUESTION_CHANNEL, context.getString(R.string.data_notif_channel_questions), NotificationManager.IMPORTANCE_HIGH).apply {
                    description = context.getString(R.string.data_notif_channel_questions_description)
                },
            )
        }

        /** A locked chat's ask (docs/design/app-lock.md): only that it waits, with no actions. The tap opens the chat, which asks first. */
        private fun lockedChat(channel: String, chatId: String): NotificationCompat.Builder =
            NotificationCompat.Builder(context, channel)
                .setContentTitle(context.getString(R.string.data_lock_public_title))
                .setContentText(LockedNotifications.lockedChatText(context))
                .setCategory(NotificationCompat.CATEGORY_REMINDER)
                .setContentIntent(actions.open(chatId))

        /** What the item says and the buttons that answer it. */
        private fun describe(a: Attention, channel: String, lock: AppLockSettings): NotificationCompat.Builder {
            val text = words(textOf(a, lock))
            val builder = NotificationCompat.Builder(context, channel)
                .setContentTitle(words(titleOf(a)))
                .setContentText(text.lineSequence().firstOrNull().orEmpty())
                .setStyle(NotificationCompat.BigTextStyle().bigText(text))
                .setCategory(if (a.kind == dev.locus.core.data.agent.WaitingKind.QUESTION) NotificationCompat.CATEGORY_MESSAGE else NotificationCompat.CATEGORY_REMINDER)
            if (!LockedNotifications.actionsAllowed(lock, android.os.Build.VERSION.SDK_INT)) return builder
            val buttons = when (a) {
                is Attention.Approval -> actions.approval(a.request.key, lock, actions.mayAllow(a.request))
                is Attention.Question -> actions.question(a.question, lock)
                is Attention.Budget -> actions.budget(a.chatId, lock)
                is Attention.AgentPermission -> actions.agentPermission(a, lock)
                is Attention.AgentQuestion -> actions.agentQuestion(a, QuestionReplies.of(a.question.request), lock)
                // Never a reply: what the page waits for may be a sign-in code, which is typed in Locus only.
                is Attention.AgentSignIn, is Attention.HandOver -> emptyList()
            }
            buttons.forEach { builder.addAction(it) }
            // There is more to it than is shown here, or it takes a look in Locus: it says so, and the tap opens the card.
            if (actions.asksInLocus(a)) builder.setSubText(context.getString(R.string.data_notif_open_to_answer))
            return builder
        }

        private fun titleOf(a: Attention): EngineText = when (a) {
            is Attention.Approval -> approvalTitle(a.request) { r -> phrases.toolLabel(context.resources, r.toolName, r.argumentsJson) }
            is Attention.Question -> questionTitle(a.question)
            is Attention.Budget -> EngineText.Res(R.string.data_notif_status_paused)
            is Attention.AgentPermission -> EngineText.Res(if (a.plan) R.string.data_notif_agent_plan_title else a.permission.title, a.agent)
            is Attention.AgentQuestion -> EngineText.Res(
                if (a.question.request.mode == AcpElicitation.Mode.URL) R.string.data_notif_agent_link_title else R.string.data_notif_question_title,
                a.agent,
            )
            is Attention.AgentSignIn -> EngineText.Res(R.string.data_notif_agent_sign_in_title, a.agent)
            is Attention.HandOver -> EngineText.Res(R.string.data_notif_browser_title)
        }

        private fun textOf(a: Attention, lock: AppLockSettings): EngineText = when (a) {
            // The summary is the tool's own description, also the audit log's, so it stays English.
            is Attention.Approval -> EngineText.Plain(listOfNotNull(a.request.summary, a.request.reviewerNote).joinToString("\n"))
            is Attention.Question -> questionBody(a.question)
            is Attention.Budget -> EngineText.Plain(a.pause.reached?.let { phrases.budgetReached(context.resources, it) } ?: a.pause.message)
            is Attention.AgentPermission -> EngineText.Plain(listOfNotNull(a.permission.call.asked(), a.permission.note).joinToString("\n"))
            is Attention.AgentQuestion -> agentQuestionText(a.question.request, AskButton.AGENT_ANSWER.offered(lock, android.os.Build.VERSION.SDK_INT))
            is Attention.AgentSignIn -> EngineText.Res(R.string.data_notif_agent_sign_in_text)
            is Attention.HandOver -> EngineText.Res(R.string.data_notif_browser_text)
        }

        /** One line for the summary: the item's title. */
        private fun lineOf(a: Attention): EngineText = titleOf(a)
    }

    companion object {
        private const val APPROVAL_CHANNEL = "agent_approvals"
        private const val QUESTION_CHANNEL = "agent_questions"

        /** Every "needs you" notification carries this tag, so a new process can find and clear the old ones. */
        private const val TAG = "attention"
        private const val GROUP = "needs_you_asks"
        private val SUMMARY_ID = "attention-summary".hashCode()
        private const val SUMMARY_LINES = 5

        /** How long a covered item's alert stays before the Live Update alone carries it: about a heads-up's time. */
        private const val BRIEF_MILLIS = 10_000L
        private const val SORT_DIGITS = 20

        /** The fixed ids the single approval and question notifications had before. */
        private const val LEGACY_APPROVAL_ID = 2
        private const val LEGACY_QUESTION_ID = 3

        /** An item's notification id: from its key, so each request has its own and a second never replaces the first. */
        internal fun idOf(key: String): Int = "attention:$key".hashCode()

        /**
         * A coding agent's question in a notification: its message, with the choices listed, or the link's host.
         * [buttons]: whether its answers are offered (not below Android 12 or with Lock Locus on); without them it
         * lists every choice and says to open the chat.
         */
        internal fun agentQuestionText(request: AcpElicitation, buttons: Boolean = true): EngineText {
            if (request.mode == AcpElicitation.Mode.URL) {
                return EngineText.Res(R.string.data_notif_two_lines, request.message, EngineText.Res(R.string.data_notif_agent_link_text, request.host ?: request.url.orEmpty()))
            }
            val replies = if (buttons) QuestionReplies.of(request) else QuestionReplies()
            val choice = replies.choice ?: request.fields.filterIsInstance<dev.locus.core.data.acp.AcpElicitField.Choice>().singleOrNull()
            val body = buildString {
                append(request.message.ifBlank { request.title.orEmpty() })
                if (choice != null && !replies.allButtons) choice.options.forEachIndexed { i, o -> append("\n${i + 1}. ${o.title}") }
            }
            return if (replies.choice == null && replies.reply == null) {
                EngineText.Res(R.string.data_notif_two_lines, body, EngineText.Res(R.string.data_notif_agent_question_open))
            } else {
                EngineText.Plain(body)
            }
        }
    }
}

/** Whether [a] is a request that its notification doesn't offer to allow. */
private fun AttentionActions.asksInLocus(a: Attention): Boolean = when (a) {
    is Attention.Approval -> !mayAllow(a.request)
    is Attention.AgentPermission -> !mayAllow(a)
    else -> false
}

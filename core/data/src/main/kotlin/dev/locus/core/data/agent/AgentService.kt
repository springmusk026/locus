package dev.locus.core.data.agent

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.RemoteInput
import androidx.core.app.ServiceCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleService
import androidx.lifecycle.ProcessLifecycleOwner
import androidx.lifecycle.lifecycleScope
import dagger.hilt.android.AndroidEntryPoint
import dev.locus.core.agent.ApprovalRequest
import dev.locus.core.agent.tools.QuestionAnswer
import dev.locus.core.data.R
import dev.locus.core.data.attention.Attention
import dev.locus.core.data.attention.AttentionNotifier
import dev.locus.core.data.attention.AskButton
import dev.locus.core.data.attention.ReceiverAnswerCheck
import dev.locus.core.data.attention.approvalChat
import dev.locus.core.data.attention.gateNotificationAnswer
import dev.locus.core.data.attention.AskLock
import dev.locus.core.data.attention.NoticeLook
import dev.locus.core.data.attention.look
import dev.locus.core.data.lock.AppLock
import dev.locus.core.data.lock.LockedNotifications
import dev.locus.core.data.lock.LockedNotifications.privateWhenLocked
import dev.locus.core.data.repository.SettingsRepository
import dev.locus.core.linux.EngineText
import dev.locus.core.llm.DeviceConditions
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import javax.inject.Inject

/**
 * Keeps the process alive while an agent task runs, and lets the user approve or deny tool calls,
 * and answer the agent's questions (`ask_user`), from notifications while the app is in the background.
 *
 * While a run works it also holds a partial wake lock ([RunWakeLock]): the foreground service keeps the
 * process alive, not the CPU awake with the screen off.
 *
 * Uses the `specialUse` foreground service type: the agent work is user-initiated and open-ended,
 * which no predefined type describes, and `dataSync` is capped at 6 hours a day on Android 15+.
 */
@AndroidEntryPoint
class AgentService : LifecycleService() {

    @Inject lateinit var runner: AgentRunner

    /** External-agent turns (docs/design/external-agents.md): they keep the service up like Locus's own runs. */
    @Inject lateinit var external: ExternalRuns

    @Inject lateinit var appLock: AppLock

    /** The tool and budget phrases the chat uses, in the app's language. */
    @Inject lateinit var phrases: NotificationPhrases

    /** The "needs you" notifications, and the buttons the Live Update shares with them. */
    @Inject lateinit var attention: AttentionNotifier

    /** The day's wake-lock time ([WakeLockBudget]). */
    @Inject lateinit var wakeBudget: WakeLockBudget

    /** The phone's heat, battery and screen, and Settings' "Keep long runs going": how long the lock may be held. */
    @Inject lateinit var conditions: DeviceConditions

    @Inject lateinit var settings: SettingsRepository

    /** Why a run that needs the CPU gets no more of it with the screen off, or null; the status line says so. */
    private val stopped: WakeStop? get() = runner.wakeNotices.stop.value

    /** Set when the service is going away, so the wake lock's last callback doesn't post the notification again. */
    @Volatile private var destroyed = false

    /** The lock as last read; until its settings load, every chat counts as locked and the lock as on ([AskLock]). */
    private val lock: AskLock get() = AskLock.of(appLock.status.value?.settings)

    override fun onCreate() {
        super.onCreate()
        ensureChannels(this)
        // One tapped on the notice a process that died left was for that one's run.
        runner.wakeNotices.endKeepGoing()
        goForeground()
        lifecycleScope.launch {
            // Redraw only when what the notifications show changes (not on every streamed token: each
            // notify() is a binder call on the main thread, and the system drops bursts anyway), and when
            // the app moves between foreground and background.
            combine(runner.states, ProcessLifecycleOwner.get().lifecycle.currentStateFlow, appLock.status, external.active, runner.helpersActive) { states, process, lockStatus, externalActive, _ ->
                val lock = AskLock.of(lockStatus?.settings)
                NotificationModel(
                    active = runner.activeCount + externalActive.size,
                    status = agentStatus(states, runner.pendingQuestions, lock),
                    agentChat = externalActive.firstOrNull(::isChat),
                    appVisible = process.isAtLeast(Lifecycle.State.STARTED),
                    lock = lock,
                )
            }.distinctUntilChanged().collectLatest { model -> refreshNotifications(model.appVisible) }
        }
        // A chat that starts running while the day's budget is spent gets the notice too, and one whose run ended
        // loses it. Idempotent: it only touches running chats that have no notice, and the notice itself; one the
        // user closed stays closed.
        lifecycleScope.launch {
            runner.states.collect { stopped?.let(runner::noteWakeBudgetSpent) }
        }
        // Closed in a chat, it's known: the notification that says the same goes too.
        lifecycleScope.launch {
            runner.wakeNotices.closed.collect { if (it.any { (_, why) -> why == stopped }) ScreenOffNotice.cancel(this@AgentService) }
        }
        // The CPU stays awake with the screen off while a run works (docs/design/stay-awake.md). Cancelled with
        // the service, which releases the lock; a process that dies takes its wake locks with it.
        lifecycleScope.launch {
            // The day's ledger is read from SharedPreferences on first use: read it here, off the main thread (#717).
            withContext(Dispatchers.IO) { runCatching { wakeBudget.remainingMs() } }
            RunWakeLock(
                AndroidWakeLock(this@AgentService),
                budget = wakeBudget,
                terms = wakeTerms(),
                onBudgetRoom = runner.wakeNotices::offerAgain,
                onStop = { why ->
                    runner.wakeNotices.stop.value = why
                    if (why != null) runner.noteWakeBudgetSpent(why) else runner.clearWakeBudgetNotice()
                    if (ScreenOffNotice.cancel(this@AgentService)) runner.wakeNotices.withdrawn()
                    if (!destroyed) refreshNotifications(appVisible())
                },
            ).holdWhile(
                combine(runner.states, external.working, runner.helpersActive) { states, working, _ -> runNeedsCpu(runner.activeCount, working.size, states.values, runner.scheduledHelpersActive) },
                // Worked out again before each re-arm: activeCount isn't a flow, and the flow may go quiet.
                stillNeeded = { runNeedsCpu(runner.activeCount, external.working.value.size, runner.states.value.values, runner.scheduledHelpersActive) },
            )
        }
    }

    /**
     * How long runs may keep the CPU awake now: the phone's state, and whether the user allowed more (always, or for what runs
     * now). Waits for the settings: without them a run that may go on would be said to stand still first.
     */
    private suspend fun wakeTerms(): StateFlow<WakeTerms> {
        val allowed = combine(settings.settings.map { it.power.longRuns }, runner.wakeNotices.keepGoing) { always, now -> always || now }
        return combine(conditions.state, allowed, ::WakeTerms).stateIn(lifecycleScope)
    }

    /** The newest start request this service has seen; it stops only if no newer one came in since ([stopIfIdle]). */
    private var lastStartId = 0

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        lastStartId = startId
        // Every startForegroundService call needs its startForeground, also when this service was already running and
        // had left the foreground (#534): Android otherwise ends the app ("did not then call startForeground()").
        goForeground()
        refreshNotifications(appVisible())
        return START_NOT_STICKY
    }

    private fun goForeground() {
        ServiceCompat.startForeground(
            this,
            NOTIFICATION_ID,
            statusNotification(appVisible()),
            if (Build.VERSION.SDK_INT >= 34) ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE else 0,
        )
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        // specialUse has no system time limit; this only fires if that changes. Stop cleanly.
        stopSelf()
    }

    private fun appVisible() = ProcessLifecycleOwner.get().lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)

    /**
     * The status notification. The approvals, questions, budget pauses and coding agents' asks have their own
     * notifications, one each ([AttentionNotifier]); this only tells it which one the Live Update already offers
     * buttons for, so that one isn't posted twice.
     */
    private fun refreshNotifications(appVisible: Boolean) {
        if (runner.activeCount == 0 && external.active.value.isEmpty()) {
            stopIfIdle()
            return
        }
        val manager = NotificationManagerCompat.from(this)
        if (!manager.areNotificationsEnabled()) return
        @Suppress("MissingPermission")
        manager.notify(NOTIFICATION_ID, statusNotification(appVisible))
        tellStopped(appVisible)
    }

    /** The screen-off time is used up and Locus isn't on screen, where the chat says it: one notification does ([WakeNotices]). */
    private fun tellStopped(appVisible: Boolean) {
        val why = stopped?.takeUnless { appVisible } ?: return
        val alert = runner.wakeNotices.tell(why) ?: return
        val chat = runner.states.value.entries.firstOrNull { it.value.noticeNote is RunNote.WakeBudgetSpent }?.key
        ScreenOffNotice.post(this, why, lock.privacy, attention.actions.open(chat ?: external.working.value.firstOrNull(::isChat)), alert)
    }

    /**
     * Nothing runs: the service stops, unless a run started since the last start request this service saw (#534). Such a
     * run asked Android to start it again (its start id is newer), so [stopSelfResult] refuses and the service stays in
     * the foreground for it; the notification goes only once the stop is certain.
     */
    private fun stopIfIdle() {
        if (!stopSelfResult(lastStartId)) return
        attention.cover(null)
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
    }

    override fun onDestroy() {
        destroyed = true
        attention.cover(null)
        runner.wakeNotices.endKeepGoing()
        super.onDestroy()
    }

    /**
     * On Android 17+, a Live Update's status line ("Waiting for your approval") is styled CAUTION while it
     * waits for the user ([Notification.createSemanticStyleAnnotation]; the system picks the colour, and
     * only for eligible, promoted notifications). Stripped of its style, [text] says the same.
     */
    private fun waitingStyled(status: AgentStatus, line: String, text: String): CharSequence {
        if (Build.VERSION.SDK_INT < 37 || !status.needsUser) return text
        return android.text.SpannableString(text).apply {
            setSpan(
                Notification.createSemanticStyleAnnotation(Notification.SEMANTIC_STYLE_CAUTION),
                0, line.length.coerceAtMost(length), android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
            )
        }
    }

    /**
     * The foreground notification. On Android 16+, while a run the user started is working, it asks to be
     * a Live Update: promoted to the top of the shade and the lock screen, with a short chip in the status
     * bar ("Working", "Step 4", "Asks"). It then also carries the waiting approval's Deny / Allow, or the
     * waiting question's answers, so the user can act without opening the app. Below Android 16, for a
     * scheduled task, or when the user turned Live Updates off for Locus, it stays the plain notification.
     */
    private fun statusNotification(appVisible: Boolean): Notification {
        val status = agentStatus(runner.states.value, runner.pendingQuestions, lock)
        // Worded when posted, in the app's language: Android applies the per-app language to this service's
        // resources too (LocaleManager.setApplicationLocales is a configuration change for the whole app).
        val line = words(status.text { phrases.toolActivity(resources, it) })
        // The status line, with the day's wake-lock budget when it is spent (docs/design/stay-awake.md).
        val shown = if (stopped != null) "$line · ${getString(R.string.data_notif_wake_budget_spent)}" else line
        val builder = NotificationCompat.Builder(this, STATUS_CHANNEL)
            .look(this, if (status.needsUser) NoticeLook.WAITING else NoticeLook.LOCUS)
            .setContentTitle(words(status.title))
            .setContentText(waitingStyled(status, line, shown))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            // Separate groups stop launchers (Samsung's One UI in testing) from bundling the status and
            // the approval request, which hides the approval's Allow/Deny buttons behind two expansions.
            // Not a group summary, which a Live Update must not be.
            .setGroup(STATUS_CHANNEL)
            // A coding agent's chat when only an agent works: the tap opens it, not home.
            .setContentIntent(attention.actions.open(status.chatId ?: external.active.value.firstOrNull(::isChat)))
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
        val promoted = canPromote(status)
        var detail: String? = null
        if (promoted) {
            // Eligible: ongoing, a title, standard, BigTextStyle or ProgressStyle, no custom views, not
            // colorized, not a group summary, and a channel above IMPORTANCE_MIN.
            builder.setRequestPromotedOngoing(true).setShortCriticalText(status.chip(::words))
            detail = status.detail(::label) { phrases.budgetReached(resources, it) }?.let(::words)
                ?: LockedNotifications.lockedChatText(this).takeIf { status.lockedChat }
            detail?.let { builder.setStyle(NotificationCompat.BigTextStyle().bigText(waitingStyled(status, line, shown + "\n" + it))) }
        }
        builder.privateWhenLocked(this, lock.privacy, STATUS_CHANNEL)
        // While the app is on screen its own cards take the answer. Approvals, questions and budget pauses have
        // their own notifications; a Live Update carries the first one's buttons too, and that one then isn't
        // posted separately (no second Allow / Deny). A locked chat's request is answered in the chat, and with the
        // lock on below Android 12 nothing is answered from a notification (LockedNotifications).
        val offers = promoted && !appVisible && !status.lockedChat && LockedNotifications.actionsAllowed(lock.privacy, Build.VERSION.SDK_INT)
        val approval = status.approval
        val question = status.question
        val paused = status.pausedChat
        val covered = when {
            !offers -> null
            approval != null -> "${approval.conversationId}:approval:${approval.key}".also { offerApproval(builder, approval) }
            question != null -> "${question.chatId}:question:${question.key}".also { attention.actions.question(question, lock.privacy).forEach { builder.addAction(it) } }
            paused != null -> "$paused:budget".also { attention.actions.budget(paused, lock.privacy).forEach { builder.addAction(it) } }
            else -> null
        }
        attention.cover(covered)
        // A plan's steps as a progress bar (Android 16+), while nothing waits on the user: a wait keeps the
        // BigTextStyle above, which says what is asked.
        val plan = status.plan?.takeIf { promoted && detail == null }
        return if (plan != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.BAKLAVA) {
            withPlanProgress(builder.build(), plan)
        } else {
            builder.build()
        }
    }

    /**
     * Deny and, where the notification shows all of [request] ([dev.locus.core.data.attention.AttentionActions.mayAllow]), Allow. Closed or popped up it
     * has one line: that is what's asked then, not that something waits. Otherwise it says to open Locus.
     */
    private fun offerApproval(builder: NotificationCompat.Builder, request: ApprovalRequest) {
        val allow = attention.actions.mayAllow(request)
        if (allow) builder.setContentText(request.summary) else builder.setSubText(getString(R.string.data_notif_open_to_answer))
        attention.actions.approval(request.key, lock.privacy, allow).forEach { builder.addAction(it) }
    }

    /**
     * [notification] with the plan's steps as a `ProgressStyle` bar: one segment per step, filled to the steps
     * done. NotificationCompat has no ProgressStyle, so the platform builder takes over the built notification
     * (its text, chip, promotion request, actions and public version stay as they are).
     */
    @androidx.annotation.RequiresApi(Build.VERSION_CODES.BAKLAVA)
    private fun withPlanProgress(notification: Notification, plan: PlanProgress): Notification {
        val style = Notification.ProgressStyle().setStyledByProgress(true).setProgress(plan.progress)
        plan.segments.forEach { style.addProgressSegment(Notification.ProgressStyle.Segment(it)) }
        return Notification.Builder.recoverBuilder(this, notification).setStyle(style).build()
    }

    /** Android 16+, a user-started run, and the user hasn't turned Live Updates off for Locus. */
    private fun canPromote(status: AgentStatus): Boolean =
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.BAKLAVA &&
            status.promotable &&
            NotificationManagerCompat.from(this).canPostPromotedNotifications()

    private data class NotificationModel(
        val active: Int,
        val status: AgentStatus,
        /** The first coding agent's chat with a turn running, for the tap. */
        val agentChat: String?,
        val appVisible: Boolean,
        val lock: AskLock,
    )

    /** A chat's id in [ExternalRuns.active], not a sign-in's or an install's (`sign-in:…`, `install:…`). */
    private fun isChat(id: String) = ':' !in id

    private fun words(text: EngineText): String = text.asString(resources)

    /** What [request] would do, in the chat's words ("Run `ls`"). */
    private fun label(request: dev.locus.core.agent.ApprovalRequest): String = phrases.toolLabel(resources, request.toolName, request.argumentsJson)

    companion object {
        private const val STATUS_CHANNEL = "agent_status"
        private const val NOTIFICATION_ID = 1
        internal const val EXTRA_CALL_ID = "call_id"
        internal const val EXTRA_APPROVE = "approve"
        internal const val KEY_REPLY = "reply"
        internal const val EXTRA_CHAT_ID = "chat_id"
        internal const val EXTRA_CONTINUE = "continue"

        fun intent(context: Context) = Intent(context, AgentService::class.java)

        /**
         * "Helper finished: tap to continue", when Android refused to start this service for a turn Locus
         * began on its own while in the background (AgentRunner.start). Tapping opens the chat, which
         * offers Continue; a notification tap also lets Locus start a foreground service again. [quiet]: the chat is muted.
         */
        fun postTapToContinue(context: Context, conversationId: String, title: EngineText, text: EngineText, quiet: Boolean = false) {
            val manager = NotificationManagerCompat.from(context)
            if (!manager.areNotificationsEnabled()) return
            ScreenOffNotice.ensureChannel(context)
            val open = context.packageManager.getLaunchIntentForPackage(context.packageName)?.let {
                OpenChatLink.attach(context, NotificationIntents.forActivity(it, "continue", conversationId), conversationId)
                PendingIntent.getActivity(context, (conversationId + "#continue").hashCode(), it, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            }
            @Suppress("MissingPermission")
            manager.notify(
                dev.locus.core.data.attention.FinishedNotices.continueId(conversationId),
                NotificationCompat.Builder(context, ScreenOffNotice.CHANNEL)
                    .look(context, NoticeLook.WAITING)
                    .setContentTitle(title.asString(context.resources))
                    .setContentText(text.asString(context.resources))
                    .setContentIntent(open)
                    .setAutoCancel(true)
                    .setSilent(quiet)
                    .build(),
            )
        }

        /**
         * "Research finished", when a long run (the research workflow, docs/design/deep-research.md) ends
         * while Locus isn't on screen. Tapping opens the chat with the report. One per chat; a newer one replaces it.
         */
        internal fun postRunFinished(context: Context, conversationId: String, end: dev.locus.core.data.attention.EndNotice, lock: dev.locus.core.data.attention.AskLock) =
            dev.locus.core.data.attention.FinishedNotices.chat(context, conversationId, end, lock)

        private fun ensureChannels(context: Context) {
            val manager = context.getSystemService(NotificationManager::class.java)
            // Created again on every start, so a channel's name follows the app's language (Android renames
            // an existing channel; its id, importance and the user's settings for it stay).
            manager.createNotificationChannel(NotificationChannel(STATUS_CHANNEL, context.getString(R.string.data_notif_channel_status), NotificationManager.IMPORTANCE_LOW))
        }
    }
}

/**
 * Allow or Deny for Locus's approval, from its notification or the Live Update. Allow needs the unlock: refused, the
 * approval keeps waiting and its notification is posted again to open the chat ([gateNotificationAnswer]).
 */
@AndroidEntryPoint
class ApprovalReceiver : BroadcastReceiver() {
    @Inject lateinit var runner: AgentRunner

    @Inject lateinit var appLock: AppLock

    @Inject lateinit var attention: AttentionNotifier

    override fun onReceive(context: Context, intent: Intent) {
        val key = intent.getStringExtra(AgentService.EXTRA_CALL_ID) ?: return
        val approve = intent.getBooleanExtra(AgentService.EXTRA_APPROVE, false)
        val match = { a: Attention -> a is Attention.Approval && a.request.key == key }
        gateNotificationAnswer(
            AskButton.approval(approve),
            approvalChat(key, attention.find(match)?.chatId),
            ReceiverAnswerCheck(this, context, appLock),
            act = { runner.answer(key, approve) },
            refuse = { attention.remindWhere(match) },
        )
    }
}

/** Continue or Stop for a task paused at its budget, from its notification; Continue needs the unlock, as Allow. */
@AndroidEntryPoint
class BudgetReceiver : BroadcastReceiver() {
    @Inject lateinit var runner: AgentRunner

    @Inject lateinit var appLock: AppLock

    @Inject lateinit var attention: AttentionNotifier

    override fun onReceive(context: Context, intent: Intent) {
        val chatId = intent.getStringExtra(AgentService.EXTRA_CHAT_ID) ?: return
        val continueTask = intent.getBooleanExtra(AgentService.EXTRA_CONTINUE, false)
        gateNotificationAnswer(
            AskButton.budget(continueTask),
            chatId,
            ReceiverAnswerCheck(this, context, appLock),
            act = { runner.answerBudget(chatId, continueTask) },
            refuse = { attention.remindWhere { it is Attention.Budget && it.chatId == chatId } },
        )
    }
}

/** An answer from the question notification: an option button, or text typed into Reply. */
@AndroidEntryPoint
class QuestionReceiver : BroadcastReceiver() {
    @Inject lateinit var runner: AgentRunner

    override fun onReceive(context: Context, intent: Intent) {
        val reply = RemoteInput.getResultsFromIntent(intent)?.getCharSequence(AgentService.KEY_REPLY)?.toString()
        when (val answer = QuestionIntents.answer(intent.dataString, reply)) {
            is QuestionIntents.Answer.Text -> runner.answerQuestion(answer.callId, QuestionAnswer(text = answer.text))
            is QuestionIntents.Answer.Option -> runner.answerQuestionOption(answer.callId, answer.index)
            null -> Unit
        }
    }
}

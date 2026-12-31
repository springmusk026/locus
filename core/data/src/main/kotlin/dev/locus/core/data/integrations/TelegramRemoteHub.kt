package dev.locus.core.data.integrations

import android.content.Context
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ProcessLifecycleOwner
import dagger.hilt.android.qualifiers.ApplicationContext
import dev.locus.core.agent.integrations.Integrations
import dev.locus.core.agent.integrations.Telegram
import dev.locus.core.agent.integrations.TelegramPolling
import dev.locus.core.agent.integrations.TelegramRemote
import dev.locus.core.data.agent.AgentRunner
import dev.locus.core.data.di.ApplicationScope
import dev.locus.core.data.repository.ConversationRepository
import dev.locus.core.data.repository.SettingsRepository
import dev.locus.core.datastore.SecretStore
import dev.locus.core.model.IntegrityKey
import dev.locus.core.model.ModeNote
import dev.locus.core.model.runCatchingCancellable
import io.ktor.client.HttpClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Runs the Telegram remote channel (docs/design/telegram-remote.md) inside the app:
 * - approvals of tasks running while Locus is in the background go to the bot chat (with buttons,
 *   unless they need a tap in Locus), and are withdrawn when they end there;
 * - remote mode: [TelegramRemoteService] keeps the process in the foreground with a notification, and
 *   switches off at its time limit;
 * - getUpdates long polling runs only while buttons wait for a press or remote mode is on. Either way a
 *   foreground service is already up (AgentService for a pending approval), so no extra wakeups.
 *
 * The bot token is read from the vault for each call and never logged or shown to the model.
 */
@Singleton
class TelegramRemoteHub @Inject constructor(
    @param:ApplicationContext private val context: Context,
    @param:ApplicationScope private val scope: CoroutineScope,
    private val http: HttpClient,
    private val secrets: SecretStore,
    private val settings: SettingsRepository,
    private val runner: dagger.Lazy<AgentRunner>,
    private val conversations: ConversationRepository,
    private val integrityKey: IntegrityKey,
    /** Every approval waiting, Locus's and the coding agents' (docs/design/needs-you.md). */
    private val attention: dagger.Lazy<dev.locus.core.data.attention.AttentionList>,
    private val externalAgents: dagger.Lazy<dev.locus.core.data.acp.ExternalAgents>,
) {
    private val started = AtomicBoolean(false)
    private val chatLock = Mutex()

    /** Bumped when the offered approvals change, so polling starts or stops. */
    private val offeredTick = MutableStateFlow(0)

    private val host = object : TelegramRemote.Host {
        override suspend fun remote(): Pair<Boolean, Long> = settings.current().telegramRemote.let { it.inboundOn(now()) to it.since }

        override fun answer(callId: String, approve: Boolean): Boolean {
            val agentCall = dev.locus.core.data.attention.AgentTelegram.agentCall(dev.locus.core.agent.ApprovalKeys.callId(callId))
            return if (agentCall != null) answerAgent(agentCall.first, agentCall.second, approve) else answerOwn(callId, approve)
        }

        override suspend fun task(text: String): String = startTask(text)

        override suspend fun turnOff() {
            settings.updateTelegramRemote { it.copy(inbound = false) }
        }

        override fun now(): Long = System.currentTimeMillis()
    }

    /** Locus's own approval [callId] (its key, [dev.locus.core.agent.ApprovalRequest.key]), answered by Telegram's button; false when it no longer waits. */
    private fun answerOwn(callId: String, approve: Boolean): Boolean {
        val agents = runner.get()
        val waiting = agents.pendingApprovals.any { it.key == callId }
        if (waiting) agents.answer(callId, approve)
        return waiting
    }

    /** A coding agent's permission request [id] in chat [chatId], answered by Telegram's button: allow or reject once. */
    private fun answerAgent(chatId: String, id: Long, approve: Boolean): Boolean {
        val ask = attention.get().items.value.map { it.attention }
            .filterIsInstance<dev.locus.core.data.attention.Attention.AgentPermission>()
            .firstOrNull { it.chatId == chatId && it.permission.id == id }
        val option = ask?.let { dev.locus.core.data.attention.AgentTelegram.option(it, approve) }
        return option != null && externalAgents.get().answerPermission(chatId, id, option)
    }

    /** Every approval waiting: Locus's own, then the coding agents' permission requests. */
    private fun pendingApprovals(items: List<dev.locus.core.data.attention.AttentionItem>): List<dev.locus.core.agent.ApprovalRequest> =
        items.mapNotNull {
            when (val a = it.attention) {
                is dev.locus.core.data.attention.Attention.Approval -> a.request
                is dev.locus.core.data.attention.Attention.AgentPermission -> dev.locus.core.data.attention.AgentTelegram.request(a)
                else -> null
            }
        }

    private val channel = TelegramRemote.Channel(
        http, host,
        inbox = TelegramInboxFile(java.io.File(context.noBackupFilesDir, "telegram/inbox.json"), integrityKey),
    )

    private suspend fun target(): TelegramRemote.Target? =
        TelegramRemote.Target.of(secrets.get(SecretStore.connectorSecret(Integrations.telegram.secret))?.let(Telegram::parse))

    /** Once per process, from the Application. */
    fun start() {
        if (!started.compareAndSet(false, true)) return
        scope.launch {
            // A new process: any remote-mode service from before is gone with the old one, so it's off
            // until the user turns it on again.
            settings.updateTelegramRemote { if (it.inbound) it.copy(inbound = false) else it }
            scope.launch { offerApprovals() }
            scope.launch { pollWhileNeeded() }
            scope.launch { keepRemoteMode() }
            scope.launch {
                TelegramHandOver.tell(attention.get().items, settings.settings) { text ->
                    target()?.let { t -> runCatchingCancellable { Telegram.send(http, t.target, null, text) } }
                }
            }
        }
    }

    /**
     * While approvals by button are on: offers each new approval to the chat when Locus is in the
     * background, and withdraws the ones that ended. Switched off: withdraws them all.
     */
    private suspend fun offerApprovals() {
        settings.settings.map { it.telegramRemote.approvals }.distinctUntilChanged().collectLatest { on ->
            if (!on) {
                target()?.let { t -> channel.offered().forEach { runCatchingCancellable { channel.withdraw(t, it, "Approvals from Telegram were switched off. Answer in Locus.") } } }
                offeredTick.update { it + 1 }
                return@collectLatest
            }
            combine(
                attention.get().items.map(::pendingApprovals).distinctUntilChanged { a, b -> a.map { it.key } == b.map { it.key } },
                ProcessLifecycleOwner.get().lifecycle.currentStateFlow.map { it.isAtLeast(Lifecycle.State.STARTED) }.distinctUntilChanged(),
            ) { pending, visible -> pending to visible }
                .collect { (pending, visible) ->
                    val target = target()
                    if (target != null) {
                        val waiting = pending.map { it.key }.toSet()
                        channel.offered().filter { it !in waiting }.forEach { callId ->
                            runCatchingCancellable { channel.withdraw(target, callId, "No longer waiting: answered in Locus, timed out, or the task ended.") }
                        }
                        if (!visible) {
                            pending.filter { it.key !in channel.offered() }.forEach { request ->
                                try {
                                    channel.offer(target, request)
                                } catch (e: CancellationException) {
                                    throw e
                                } catch (_: Exception) {
                                    // The in-app card and notification still work; nothing to retry here.
                                }
                            }
                        }
                    }
                    offeredTick.update { it + 1 }
                }
        }
    }

    /**
     * getUpdates in a loop, only while buttons wait for a press or remote mode is on; backs off on errors. Handling
     * a message changes what this watches (the first one makes the Telegram chat, "/off" switches remote mode off,
     * a press answers an approval), so a change only makes it look again once the poll in hand is done: it never
     * cancels that poll's handling (#563).
     */
    private suspend fun pollWhileNeeded() {
        TelegramPolling.run(
            changes = combine(settings.settings.map { it.telegramRemote }.distinctUntilChanged(), offeredTick) { remote, tick -> remote to tick },
            needed = { settings.current().telegramRemote.inboundOn(System.currentTimeMillis()) || channel.needsPolling() },
            target = ::target,
            poll = { channel.poll(it) },
        )
    }

    /** While remote mode is on: its foreground service runs, and at its time limit it switches off. */
    private suspend fun keepRemoteMode() {
        // Only switching on (or a new time limit) restarts this, not other changes such as the chat being made.
        settings.settings.map { it.telegramRemote }.distinctUntilChanged { a, b -> a.inbound == b.inbound && a.until == b.until }.collectLatest { remote ->
            if (!remote.inbound) return@collectLatest
            val now = System.currentTimeMillis()
            if (remote.inboundOn(now) && !TelegramRemoteService.running && !TelegramRemoteService.start(context)) {
                // Android refused the service (Locus is in the background): no remote mode without it.
                settings.updateTelegramRemote { it.copy(inbound = false) }
                return@collectLatest
            }
            delay((remote.until - now).coerceAtLeast(0))
            settings.updateTelegramRemote { if (it.inbound && it.until <= System.currentTimeMillis()) it.copy(inbound = false) else it }
            target()?.let { t ->
                runCatchingCancellable { Telegram.send(http, t.target, null, "Remote mode switched itself off at its time limit. Turn it on again in Locus when you need it.") }
            }
        }
    }

    /** A message in remote mode: a task (or a note for the running one) in the Telegram chat. */
    private suspend fun startTask(text: String): String {
        val chatId = telegramChat()
        val locked = settings.current().telegramRemote.lockedChat(chatId)
        val handedOver = TelegramHandOver.waits(attention.get().items.value, chatId)
        if (handedOver) TelegramHandOver.refusal(text)?.let { return it }
        return when (val sent = runner.get().sendRemote(chatId, text, ModeNote.telegram())) {
            is AgentRunner.RemoteSend.Started -> {
                follow(chatId, sent.run)
                "Working on it in Locus (the Telegram chat" + (if (locked) ", read-only" else "") + "). The answer comes here."
            }
            AgentRunner.RemoteSend.Queued -> if (handedOver) TelegramHandOver.QUEUED else "Added to the task that's running; Locus reads it at its next step."
            AgentRunner.RemoteSend.Failed -> "Locus couldn't start a task. Open Locus to check."
        }
    }

    /**
     * Sends the answer of run [runId] back to the bot chat when it ends: that run's own answer, or how it
     * ended. The Telegram chat is reused for every remote task, so an earlier task's answer must never
     * stand in for this one's. Its links follow the chat's address rules, as a task result's do
     * ([AgentRunner.forChannels]), and it goes as link-safe plain text ([sendAnswer]).
     */
    private fun follow(chatId: String, runId: String) {
        scope.launch {
            val run = runner.get().awaitRun(runId) ?: return@launch
            val target = target() ?: return@launch
            runCatchingCancellable { sendAnswer(http, target.target, runner.get().forChannels(chatId, remoteReply(run))) }
        }
    }

    /** The chat remote messages go to, made on the first one. */
    private suspend fun telegramChat(): String = chatLock.withLock {
        settings.current().telegramRemote.chatId?.let { id -> if (conversations.get(id) != null) return@withLock id }
        val chat = conversations.create(settings.current().defaultProviderId)
        conversations.rename(chat.id, "Telegram")
        settings.updateTelegramRemote { it.copy(chatId = chat.id) }
        chat.id
    }

    companion object {
        /** What the bot sends when a remote task ends: its answer, or how it ended without one. */
        internal fun remoteReply(run: dev.locus.core.data.agent.BackgroundRun): String =
            run.endLine?.let { "The task stopped. $it" } ?: run.answer ?: "Done, with nothing to report."

        /**
         * Sends a remote run's [answer], already made link-safe for its chat ([AgentRunner.forChannels]), as plain text:
         * each part checked again after Telegram's split, trusting only the hosts left intact in it.
         */
        internal suspend fun sendAnswer(http: HttpClient, target: Telegram.Target, answer: String) =
            Telegram.send(http, target, "Locus", answer, guard = dev.locus.core.agent.integrations.OutboundGuard.keepingHostsIn(listOf(answer)))
    }
}


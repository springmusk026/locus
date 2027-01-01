package dev.locus.core.data.attention

import android.content.Context
import androidx.core.app.NotificationManagerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ProcessLifecycleOwner
import dagger.hilt.android.qualifiers.ApplicationContext
import dev.locus.core.data.R
import dev.locus.core.data.acp.AgentInstall
import dev.locus.core.data.acp.ExternalAgents
import dev.locus.core.data.acp.ExternalChatState
import dev.locus.core.data.acp.AgentCatalog
import dev.locus.core.data.acp.ExternalItem
import dev.locus.core.data.acp.ExternalPhase
import dev.locus.core.data.acp.ExternalProblem
import dev.locus.core.data.di.ApplicationScope
import dev.locus.core.data.linux.LinuxOperation
import dev.locus.core.data.linux.LinuxSetup
import dev.locus.core.data.linux.LinuxSetupState
import dev.locus.core.data.tasks.AndroidTaskResultNotices
import dev.locus.core.linux.EngineText
import dev.locus.core.ondevice.ModelState
import dev.locus.core.ondevice.OnDeviceModels
import dev.locus.core.ondevice.gguf.GgufDownload
import dev.locus.core.ondevice.gguf.GgufDownloadState
import dev.locus.core.ondevice.gguf.GgufDownloads
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject
import javax.inject.Singleton

/**
 * The chats on screen now (docs/design/needs-you.md, "Finished"): a chat screen says so while it is started, so
 * "on screen" also means Locus is in front. A chat's finished and tap-to-continue notifications go when it opens,
 * however it was opened.
 */
object ChatPresence {
    private val _shown = MutableStateFlow<Set<String>>(emptySet())
    val shown: StateFlow<Set<String>> = _shown.asStateFlow()

    fun shown(context: Context, chatId: String) {
        _shown.update { it + chatId }
        val manager = NotificationManagerCompat.from(context)
        manager.cancel(FinishedNotices.finishedId(chatId))
        manager.cancel(FinishedNotices.continueId(chatId))
        // What a task's run or a follow-up told about it.
        AndroidTaskResultNotices(context).clearChat(chatId)
    }

    fun hidden(chatId: String) = _shown.update { it - chatId }

    fun onScreen(chatId: String): Boolean = chatId in _shown.value
}

/** How a run or a job ended, for its notification. */
enum class RunEnd { DONE, FAILED, NOT_SENT }

/**
 * Whether the end of a run deserves "finished": one the user started (not a scheduled task, which has its own, nor
 * a summary), not one they stopped, and not while they look at its chat. Pure.
 */
fun notifyRunEnd(userStarted: Boolean, stopped: Boolean, onScreen: Boolean): Boolean = userStarted && !stopped && !onScreen

/** What of an agent chat's state tells how its turn ended. */
data class TurnSnapshot(
    val working: Boolean,
    val stopping: Boolean,
    val ready: Boolean,
    val signIn: Boolean,
    /** Offline with a problem: the agent ended, couldn't start, or the connection dropped. */
    val problem: ExternalProblem?,
    val failed: String?,
    val queued: Boolean,
    /** The turn's last word: a stop notice (Stop, refusal, limit) or the agent's reply. */
    val lastNotice: ExternalItem.Notice.Kind?,
    val lastReply: String?,
    /** Locus is reconnecting by itself after the SSH connection dropped. */
    val reconnecting: Boolean = false,
    /** A turn the connection dropped in waits to be checked ([dev.locus.core.data.acp.ExternalChatState.cutOff]). */
    val cutOff: Boolean = false,
) {
    companion object {
        fun of(s: ExternalChatState): TurnSnapshot {
            val last = s.transcript.items.lastOrNull()
            return TurnSnapshot(
                working = s.working,
                stopping = (s.phase as? ExternalPhase.Working)?.stopping == true,
                ready = s.phase is ExternalPhase.Ready,
                signIn = s.phase is ExternalPhase.SignIn,
                problem = (s.phase as? ExternalPhase.Offline)?.problem,
                failed = s.failed?.message,
                queued = s.queued != null,
                lastNotice = (last as? ExternalItem.Notice)?.kind,
                lastReply = s.transcript.items.lastOrNull { it is ExternalItem.Agent }?.let { (it as ExternalItem.Agent).text },
                reconnecting = s.reconnecting,
                cutOff = s.cutOff != null,
            )
        }
    }
}

/**
 * How an agent chat's turn ended going from [before] to [after], or null when nothing ended worth saying. Pure. A turn
 * the SSH connection dropped in ends when reconnecting does ([droppedTurn]), not at the drop.
 */
fun agentTurnEnd(before: TurnSnapshot, after: TurnSnapshot): Pair<RunEnd, String?>? = when {
    droppedTurn(before, after) -> RunEnd.FAILED to null
    // A message waiting for the agent to start didn't go: the start failed.
    notSent(before, after) -> RunEnd.NOT_SENT to null
    !before.working || after.working -> null
    // The user pressed Stop, or Locus stopped the agent: they know.
    before.stopping || after.lastNotice == ExternalItem.Notice.Kind.STOPPED -> null
    // Signing in is on the needs-you list instead.
    after.signIn -> null
    else -> workedEnd(after)
}

/**
 * Reconnecting with a turn the connection dropped in ended, back in the session or given up (not for a sign-in, which is
 * on the needs-you list): the turn's one "failed", said as [dev.locus.core.data.R.string.data_notif_agent_dropped]. Also
 * when the states between were too quick to be seen: a turn that was working, now cut off. Pure.
 */
fun droppedTurn(before: TurnSnapshot, after: TurnSnapshot): Boolean {
    val cut = (before.reconnecting && before.cutOff) || (before.working && !before.cutOff)
    return cut && after.cutOff && !after.reconnecting && !after.signIn
}

/** A queued message stopped waiting without the agent starting, ready or asking for a sign-in: it never went. */
private fun notSent(before: TurnSnapshot, after: TurnSnapshot): Boolean {
    val idle = !after.working && !after.ready && !after.signIn
    val dequeued = before.queued && !after.queued
    return dequeued && idle && after.problem != null
}

/** How a turn that was working ended, as [after] shows it. */
private fun workedEnd(after: TurnSnapshot): Pair<RunEnd, String?>? = when {
    after.failed != null -> RunEnd.FAILED to after.failed
    after.problem != null -> RunEnd.FAILED to null
    after.ready -> RunEnd.DONE to after.lastReply
    else -> null
}

/** How an install ended, going from [before] to [after]; null while it runs, or when it was cancelled. Pure. */
fun installEnd(before: AgentInstall?, after: AgentInstall?): RunEnd? {
    val ended = after?.takeIf { before?.running == true && !it.running && it.agentId == before.agentId }
    return when (ended?.result) {
        AgentInstall.Result.DONE -> RunEnd.DONE
        AgentInstall.Result.FAILED, AgentInstall.Result.LINUX_MISSING -> RunEnd.FAILED
        AgentInstall.Result.CANCELLED, null -> null
    }
}

/**
 * How a Linux install, reinstall, update or package reinstall ended; null while it runs, for repair and
 * remove, or when cancelled. A package reinstall failed when any package didn't come back, even though
 * the card shows no error for that (the Packages screen lists them). Pure.
 */
fun linuxEnd(before: LinuxSetupState, after: LinuxSetupState): RunEnd? {
    val installing = before.operation in LinuxSetupState.DOWNLOADS
    val ended = before.running && !after.running && !after.cancelled
    if (!installing || !ended) return null
    val packagesFailed = before.operation == LinuxOperation.Packages && after.reinstall?.failed?.isNotEmpty() == true
    return if (after.error != null || packagesFailed) RunEnd.FAILED else RunEnd.DONE
}

/**
 * The notification's title for [end] of a Linux run of [operation]: "Linux is ready" and "Linux didn't
 * install", or for a package reinstall "Packages installed again" and "2 packages couldn't be installed"
 * (all of them when apk update failed and nothing was tried). Pure.
 */
fun linuxEndTitle(operation: LinuxOperation?, after: LinuxSetupState, end: RunEnd): EngineText = when {
    operation != LinuxOperation.Packages -> EngineText.Res(if (end == RunEnd.DONE) R.string.data_notif_linux_done else R.string.data_notif_linux_failed, "")
    end == RunEnd.DONE -> EngineText.Res(R.string.data_notif_packages_done)
    else -> {
        val run = after.reinstall
        val n = run?.failed?.size?.takeIf { it > 0 } ?: run?.names?.size ?: 0
        EngineText.Plural(R.plurals.data_notif_packages_failed, n, n)
    }
}

/** Each on-device model download that ended between [before] and [after], by model id. Pure. */
fun modelEnds(before: Map<String, ModelState>, after: Map<String, ModelState>): Map<String, RunEnd> = after.mapNotNull { (id, now) ->
    val was = before[id]
    val running = was is ModelState.Downloading || was is ModelState.Verifying
    when {
        !running -> null
        now is ModelState.Ready -> id to RunEnd.DONE
        now is ModelState.Failed -> id to RunEnd.FAILED
        else -> null
    }
}.toMap()

/** Each GGUF download that ended between [before] and [after], with its name. Pure. */
fun ggufEnds(before: List<GgufDownload>, after: List<GgufDownload>): List<Pair<GgufDownload, RunEnd>> {
    val was = before.associateBy { it.id }
    return after.mapNotNull { d ->
        val old = was[d.id]?.state
        val running = old is GgufDownloadState.Running || old is GgufDownloadState.Queued
        when {
            !running -> null
            d.state is GgufDownloadState.Installed -> d to RunEnd.DONE
            d.state is GgufDownloadState.Failed -> d to RunEnd.FAILED
            else -> null
        }
    }
}

/**
 * "Finished" and "failed" for what runs in the background without Locus's own runner (docs/design/needs-you.md,
 * "Finished"): a coding agent's turn (and a waiting message that never went), an agent install, the Linux install
 * and on-device model downloads. A chat's turn says so unless its chat is on screen; a job unless Locus is.
 */
@Singleton
class RunFinishedWatch @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val agents: ExternalAgents,
    private val linux: LinuxSetup,
    private val models: OnDeviceModels,
    private val gguf: GgufDownloads,
    private val appLock: dev.locus.core.data.lock.AppLock,
    private val conversations: dev.locus.core.data.repository.ConversationRepository,
    private val settings: dev.locus.core.data.repository.SettingsRepository,
    @param:ApplicationScope private val scope: CoroutineScope,
) {
    private val started = AtomicBoolean(false)

    private fun appVisible(): Boolean = runCatching {
        ProcessLifecycleOwner.get().lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
    }.getOrDefault(true)

    /** Once per process, from the Application. */
    fun start() {
        if (!started.compareAndSet(false, true)) return
        scope.launch { pairs(agents.turns).collect { (before, after) -> after.forEach { (chatId, now) -> before[chatId]?.let { agentTurn(chatId, it, now) } } } }
        scope.launch { pairs(agents.install).collect { (before, after) -> installEnd(before, after)?.let { install(after!!, it) } } }
        scope.launch { pairs(agents.machines.install).collect { (before, after) -> installEnd(before, after)?.let { install(after!!, it) } } }
        scope.launch { pairs(linux.state).collect { (before, after) -> linuxEnd(before, after)?.let { linuxDone(linuxEndTitle(before.operation, after, it), it) } } }
        scope.launch { pairs(models.states).collect { (before, after) -> modelEnds(before, after).forEach { (id, end) -> job("model:$id", end, dev.locus.core.model.ModelNames.display(id, models.model(id)?.name)) } } }
        scope.launch { pairs(gguf.downloads).collect { (before, after) -> ggufEnds(before, after).forEach { (d, end) -> job("gguf:${d.id}", end, d.offer.name) } } }
    }

    private fun agentTurn(chatId: String, before: Pair<String, TurnSnapshot>, after: Pair<String, TurnSnapshot>) {
        val (end, detail) = agentTurnEnd(before.second, after.second) ?: return
        if (!notifyRunEnd(userStarted = true, stopped = false, onScreen = ChatPresence.onScreen(chatId))) return
        val agent = after.first
        val title = when (end) {
            RunEnd.DONE -> EngineText.Res(R.string.data_notif_agent_done, agent)
            RunEnd.FAILED -> EngineText.Res(R.string.data_notif_agent_failed, agent)
            RunEnd.NOT_SENT -> EngineText.Res(R.string.data_notif_agent_not_sent, agent)
        }
        // A reply it can't read as plain text still finished.
        val words = runCatching { FinishedNotices.words(detail) }.getOrNull()
        val text = words
            ?: EngineText.Res(
                when {
                    droppedTurn(before.second, after.second) -> R.string.data_notif_agent_dropped
                    end == RunEnd.DONE -> R.string.data_notif_finished_open
                    else -> R.string.data_notif_failed_open
                },
            )
        val notice = EndNotice(title, text, from = EngineText.Plain(agent).takeIf { end == RunEnd.DONE && words != null }, look = endLook(end == RunEnd.DONE))
        // Apart, so reading the title never holds up the turns that end meanwhile.
        scope.launch {
            val named = notice.copy(
                chat = chatNamed(runCatching { conversations.get(chatId)?.title }.getOrNull(), agent),
                quiet = runCatching { chatId in settings.current().mutedChats }.getOrDefault(false),
            )
            // Opened while its title was read: nothing to say any more.
            if (!ChatPresence.onScreen(chatId)) FinishedNotices.chat(context, chatId, named, AskLock.of(appLock.status.value?.settings))
        }
    }

    private fun install(after: AgentInstall, end: RunEnd) {
        val name = AgentCatalog.builtIn.firstOrNull { it.id == after.agentId }?.name ?: after.agentId
        job("install:${after.agentId}", end, name, done = R.string.data_notif_install_done, failed = R.string.data_notif_install_failed)
    }

    private fun linuxDone(title: EngineText, end: RunEnd) = job("linux", end, title)

    private fun job(key: String, end: RunEnd, name: String, done: Int = R.string.data_notif_download_done, failed: Int = R.string.data_notif_download_failed) =
        job(key, end, EngineText.Res(if (end == RunEnd.DONE) done else failed, name))

    private fun job(key: String, end: RunEnd, title: EngineText) {
        if (appVisible()) return
        FinishedNotices.job(context, key, title, EngineText.Res(if (end == RunEnd.DONE) R.string.data_notif_finished_open else R.string.data_notif_failed_open), endLook(end == RunEnd.DONE), AskLock.of(appLock.status.value?.settings))
    }

    private companion object {
        /** Each value of [flow] with the one before it. */
        fun <T> pairs(flow: Flow<T>): Flow<Pair<T, T>> = kotlinx.coroutines.flow.flow {
            var last: Any? = NONE
            flow.collect { now ->
                @Suppress("UNCHECKED_CAST")
                if (last !== NONE) emit((last as T) to now)
                last = now
            }
        }

        val NONE = Any()
    }
}

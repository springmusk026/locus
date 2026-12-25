package dev.locus.core.llm

import dev.locus.core.model.ApiFormat
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch

/**
 * Counts switches of the phone's default network (Wi-Fi to mobile data and back), fed from
 * `ConnectivityManager.registerDefaultNetworkCallback` (core/data `DefaultNetworkWatcher`). After a
 * handover the old socket often dies without a reset, so a stream on it would wait for its idle
 * timeout; [InterruptOnNetworkSwitch] ends it at once instead, and the run's retry goes out on the new
 * network. See docs/design/stream-timeouts.md.
 *
 * Only a different default network counts. Losing the network with nothing to replace it doesn't: a
 * retry then would fail at once and spend the retries, while the stream may still recover if the same
 * network comes back. The idle timeout covers that case, and [online] tells a request that failed meanwhile to wait.
 */
class NetworkSwitches {
    private val _generation = MutableStateFlow(0L)

    /** Goes up by one on every switch. */
    val generation: StateFlow<Long> = _generation.asStateFlow()

    private val _online = MutableStateFlow(true)

    /** Whether the phone has a network that can carry data now. True until [unavailable] says otherwise. */
    val online: StateFlow<Boolean> = _online.asStateFlow()

    private var current: Any? = null
    private val listeners = CopyOnWriteArrayList<() -> Unit>()

    /**
     * [network] is now the default network (the callback's `onAvailable`). The first call, which the
     * platform makes at once on registering with the network in use, only records it.
     */
    fun available(network: Any) {
        val switched = synchronized(this) {
            val before = current
            current = network
            before != null && before != network
        }
        // Before [online]: a request that waited for it must not start on the old network's connections, or be ended by this switch.
        if (switched) switched()
        _online.value = true
    }

    /** No network, or the one in use can't carry data for now (a phone without signal); [available] ends it. */
    fun unavailable() {
        _online.value = false
    }

    /** Runs [listener] after every switch, e.g. to drop pooled connections that belonged to the old network. */
    fun onSwitch(listener: () -> Unit) {
        listeners += listener
    }

    private fun switched() {
        _generation.value += 1
        listeners.forEach { runCatching { it() } }
    }
}

/** The stream was ended because the phone switched networks; an [java.io.IOException], so the run retries it. */
class NetworkSwitchedException : java.io.IOException("the phone switched networks")

/**
 * [inner], with each stream ended by a [NetworkSwitchedException] as soon as the default network
 * changes after it started ([NetworkSwitches]). Cancelling the collection cancels the HTTP call.
 */
class InterruptOnNetworkSwitch(
    override val inner: ChatModel,
    private val switches: NetworkSwitches,
    /** False for a server on this phone or the local network, which may answer when the phone reports no network. */
    private val needsNetwork: Boolean = true,
) : WrappingChatModel {
    override val format: ApiFormat get() = inner.format
    override val online: StateFlow<Boolean>? get() = if (needsNetwork) switches.online else null

    override fun stream(request: ChatRequest): Flow<ChatEvent> = flow {
        val started = switches.generation.value
        coroutineScope {
            val watcher = launch {
                switches.generation.first { it != started }
                throw NetworkSwitchedException()
            }
            try {
                inner.stream(request).collect { emit(it) }
            } finally {
                watcher.cancel()
            }
        }
    }
}

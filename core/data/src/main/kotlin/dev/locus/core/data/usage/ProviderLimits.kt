package dev.locus.core.data.usage

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import dev.locus.core.data.di.ApplicationScope
import dev.locus.core.data.network.ProviderHttpClients
import dev.locus.core.datastore.SecretStore
import dev.locus.core.llm.RateLimitHeaders
import dev.locus.core.llm.RateLimitReading
import dev.locus.core.llm.ResponseObserver
import dev.locus.core.model.ProviderConfig
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsText
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton

/**
 * The last time a provider refused a request for a usage or spending limit ([at]), and when it said the limit
 * starts again ([resetsAt], epoch ms), if it did. Cleared by the next successful answer from that provider.
 */
@Serializable
data class LimitHit(val at: Long, val resetsAt: Long? = null)

/** A provider's balance as Locus knows it: the last good reading, whether it's being read, and why the last try failed. */
data class BalanceState(
    val reading: ProviderBalance? = null,
    val checking: Boolean = false,
    val problem: BalanceProblem? = null,
    /** When it was last asked (successful or not), epoch ms. */
    val checkedAt: Long? = null,
)

/** What's kept across restarts, in `usage-limits.json` in no-backup storage. */
@Serializable
internal data class LimitsFile(
    val rateLimits: Map<String, RateLimitReading> = emptyMap(),
    val hits: Map<String, LimitHit> = emptyMap(),
    val balances: Map<String, ProviderBalance> = emptyMap(),
)

/** Reads and writes [LimitsFile]; a missing or unreadable file is empty. */
internal class LimitsStore(private val file: File?) {
    private val json = Json { ignoreUnknownKeys = true }

    fun load(): LimitsFile = file?.takeIf { it.isFile }?.let { f ->
        runCatching { json.decodeFromString(LimitsFile.serializer(), f.readText()) }.getOrNull()
    } ?: LimitsFile()

    fun save(limits: LimitsFile) {
        val f = file ?: return
        runCatching {
            val tmp = File(f.parentFile, f.name + ".tmp")
            tmp.writeText(json.encodeToString(LimitsFile.serializer(), limits))
            if (!tmp.renameTo(f)) {
                f.writeText(tmp.readText())
                tmp.delete()
            }
        }
    }
}

/** An answer from a balance endpoint: its HTTP status and body. */
data class BalanceAnswer(val status: Int, val body: String)

/** Asks a provider's balance endpoint with the provider's own key; throws [IOException] when it can't be reached. */
fun interface BalanceFetcher {
    suspend fun fetch(provider: ProviderConfig, source: BalanceSource): BalanceAnswer?
}

/**
 * Everything Locus learns about a provider's limits (docs/design/usage-limits.md):
 * - **Rate limits**, read from the headers of the responses Locus already gets ([seen]); nothing is asked for them.
 * - **Limit hits**: the provider refused a request for a usage or spending limit ([limitHit]), with its reset time
 *   when it said one (the ChatGPT plan's `resets_at`).
 * - **Balances**, read on request ([refreshBalances]) from the documented endpoint of the few providers that have one
 *   for an ordinary key ([BalanceSource]), with that provider's own key, on its own host. Never in the background.
 *
 * The last readings are kept in memory and in a small file, so the screen and the widget show them with their time.
 */
@Singleton
class ProviderLimits internal constructor(
    private val store: LimitsStore,
    private val fetcher: BalanceFetcher,
    private val scope: CoroutineScope,
    private val clock: () -> Long = System::currentTimeMillis,
) : ResponseObserver {
    @Inject constructor(@ApplicationContext context: Context, @ApplicationScope scope: CoroutineScope, clients: ProviderHttpClients, secrets: SecretStore) :
        this(LimitsStore(File(context.noBackupFilesDir, STORE_FILE)), HttpBalanceFetcher(clients, secrets), scope)

    private val _rateLimits = MutableStateFlow<Map<String, RateLimitReading>>(emptyMap())

    /** The rate limits each provider's last response stated, by provider id. */
    val rateLimits: StateFlow<Map<String, RateLimitReading>> = _rateLimits.asStateFlow()

    private val _hits = MutableStateFlow<Map<String, LimitHit>>(emptyMap())

    /** Providers whose last refusal was a usage or spending limit, by provider id. */
    val hits: StateFlow<Map<String, LimitHit>> = _hits.asStateFlow()

    private val _balances = MutableStateFlow<Map<String, BalanceState>>(emptyMap())

    /** Each provider's balance as known, by provider id. */
    val balances: StateFlow<Map<String, BalanceState>> = _balances.asStateFlow()

    /** Asks for a save; saves run at most every [SAVE_GAP_MS], the latest state winning. Replays one, so an ask made before the saver starts isn't lost. */
    private val dirty = MutableSharedFlow<Unit>(replay = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)

    /** Done once the saved file is in memory: balance reads wait for it, so a cold start never loses a saved reading. */
    private val loaded = CompletableDeferred<Unit>()

    /** Providers whose limit lifted before the file was read: their saved hit is stale. */
    private val liftedEarly = mutableSetOf<String>()

    init {
        scope.launch(Dispatchers.IO) {
            val saved = store.load()
            // Anything learned before the file was read wins.
            _rateLimits.update { saved.rateLimits + it }
            _hits.update { now -> synchronized(liftedEarly) { saved.hits - liftedEarly } + now }
            _balances.update { now -> saved.balances.mapValues { (_, b) -> BalanceState(reading = b, checkedAt = b.asOf) } + now }
            loaded.complete(Unit)
            dirty.collect {
                store.save(snapshot())
                delay(SAVE_GAP_MS)
            }
        }
    }

    private fun snapshot() = LimitsFile(_rateLimits.value, _hits.value, _balances.value.mapNotNull { (id, s) -> s.reading?.let { id to it } }.toMap())

    override fun seen(providerId: String, status: Int, header: (String) -> String?) {
        val reading = RateLimitHeaders.parse(header, clock())
        var changed = false
        if (reading != null) {
            _rateLimits.update { it + (providerId to reading) }
            changed = true
        }
        // A successful answer: whatever limit stopped this provider has lifted.
        if (status in SUCCESS) {
            if (!loaded.isCompleted) synchronized(liftedEarly) { liftedEarly += providerId }
            if (providerId in _hits.value) {
                _hits.update { it - providerId }
                changed = true
            }
        }
        if (changed) dirty.tryEmit(Unit)
    }

    /** [providerId] refused a request for a usage or spending limit; [resetsAt] (epoch ms) when it said when it starts again. */
    fun limitHit(providerId: String, resetsAt: Long?) {
        synchronized(liftedEarly) { liftedEarly -= providerId }
        _hits.update { it + (providerId to LimitHit(clock(), resetsAt?.takeIf { r -> r > 0 })) }
        dirty.tryEmit(Unit)
    }

    /**
     * Reads the balance of each of [providers] that has a [BalanceSource], one at a time, once the saved readings are
     * in. Unless [force] (the user's Refresh), a provider whose last good reading is less than [STALE_MS] old is
     * skipped; a failed read is tried again next time. Providers without a source aren't asked anything.
     */
    fun refreshBalances(providers: List<ProviderConfig>, force: Boolean = false) {
        val sourced = providers.filter { BalanceSource.of(it) != null }
        if (sourced.isEmpty()) return
        scope.launch {
            loaded.await()
            val now = clock()
            var due = emptyList<ProviderConfig>()
            // Picked and marked in one step, so two refreshes at once never read the same provider twice.
            _balances.update { m ->
                due = sourced.filter { p ->
                    val state = m[p.id]
                    state?.checking != true && (force || state?.reading?.asOf?.let { now - it >= STALE_MS } != false)
                }
                m + due.associate { it.id to (m[it.id] ?: BalanceState()).copy(checking = true) }
            }
            due.forEach { p -> read(p) }
            if (due.isNotEmpty()) dirty.tryEmit(Unit)
        }
    }

    private suspend fun read(provider: ProviderConfig) {
        val source = BalanceSource.of(provider) ?: return
        val (reading, problem) = if (provider.addressUnconfirmed) {
            null to BalanceProblem.UNCONFIRMED
        } else {
            try {
                answerOf(source, withTimeout(TIMEOUT_MS) { fetcher.fetch(provider, source) })
            } catch (@Suppress("SwallowedException") e: kotlinx.coroutines.TimeoutCancellationException) {
                null to BalanceProblem.FAILED
            } catch (e: CancellationException) {
                _balances.update { m -> m + (provider.id to (m[provider.id] ?: BalanceState()).copy(checking = false)) }
                throw e
            } catch (@Suppress("SwallowedException") e: IOException) {
                null to BalanceProblem.OFFLINE
            } catch (@Suppress("TooGenericExceptionCaught", "SwallowedException") e: Exception) {
                null to BalanceProblem.FAILED
            }
        }
        _balances.update { m ->
            val before = m[provider.id] ?: BalanceState()
            // A refused key or an unconfirmed address drops the old reading: it may have been another key's.
            val keep = before.reading.takeIf { problem != BalanceProblem.KEY_REFUSED && problem != BalanceProblem.UNCONFIRMED && problem != BalanceProblem.NO_KEY }
            m + (provider.id to BalanceState(reading = reading ?: keep, checking = false, problem = problem, checkedAt = clock()))
        }
    }

    private fun answerOf(source: BalanceSource, answer: BalanceAnswer?): Pair<ProviderBalance?, BalanceProblem?> = when {
        answer == null -> null to BalanceProblem.NO_KEY
        answer.status == HTTP_UNAUTHORIZED || answer.status == HTTP_FORBIDDEN -> null to BalanceProblem.KEY_REFUSED
        answer.status !in SUCCESS -> null to BalanceProblem.FAILED
        else -> BalanceParsers.parse(source, answer.body, clock())?.let { it to null } ?: (null to BalanceProblem.UNREADABLE)
    }

    internal companion object {
        const val STORE_FILE = "usage-limits.json"
        const val STALE_MS = 15 * 60_000L
        const val TIMEOUT_MS = 20_000L
        const val SAVE_GAP_MS = 2_000L
        const val HTTP_UNAUTHORIZED = 401
        const val HTTP_FORBIDDEN = 403
        val SUCCESS = 200..299
    }
}

/**
 * The real [BalanceFetcher]: a GET to the source's fixed URL through the provider's own HTTP client (its proxy, extra
 * headers and trusted CAs), with its saved key as a bearer token. Null when it has no key or its keys can't be read.
 */
internal class HttpBalanceFetcher(private val clients: ProviderHttpClients, private val secrets: SecretStore) : BalanceFetcher {
    override suspend fun fetch(provider: ProviderConfig, source: BalanceSource): BalanceAnswer? {
        val key = runCatching { secrets.get(SecretStore.providerKey(provider.id)) }.getOrNull()?.takeIf { it.isNotBlank() } ?: return null
        val http = clients.clientFor(provider).http
        val response = http.get(source.url) { header("Authorization", "Bearer $key") }
        return BalanceAnswer(response.status.value, runCatching { response.bodyAsText() }.getOrDefault("").take(MAX_BODY))
    }

    private companion object {
        const val MAX_BODY = 16_000
    }
}

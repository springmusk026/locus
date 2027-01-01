package dev.locus.core.llm

import dev.locus.core.model.AnthropicCloud
import dev.locus.core.model.ApiFormat
import dev.locus.core.model.ModelPrice
import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsBytes
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.decodeFromStream
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import java.io.File
import java.net.URI

/**
 * What the catalogue says about one model. A null fact is unknown, not "no": models.dev always lists
 * `tool_call`, `reasoning` and `modalities`, so for its entries those are known either way, while
 * `structured_output` is listed for only some models.
 */
@Serializable
data class CatalogModel(
    val name: String? = null,
    val context: Int? = null,
    val vision: Boolean? = null,
    val tools: Boolean? = null,
    val reasoning: Boolean? = null,
    /** `structured_output`: JSON-schema constrained output. */
    val structuredOutput: Boolean? = null,
    /** US dollars per million tokens (`cost`), for task budgets' cost estimate; null when not listed. */
    val price: ModelPrice? = null,
    /** `release_date`, "YYYY-MM" or "YYYY-MM-DD": the newest cheap tier is the automatic helper model ([HelperModelChoice]). */
    val released: String? = null,
    /** `status: "deprecated"`: "no longer served by the provider's public API". */
    val deprecated: Boolean? = null,
    /** Listens to sound: `modalities.input` containing `audio`. */
    val audio: Boolean? = null,
)

/** One catalogue provider: its API base URL when it has a fixed one, and its models by id. */
@Serializable
data class CatalogProvider(val api: String? = null, val models: Map<String, CatalogModel> = emptyMap())

/**
 * The models.dev catalogue (https://models.dev, MIT), reduced to what the model sheet shows: per
 * provider, each model's name, context window, and whether it takes images, calls tools and reasons.
 *
 * The source is `https://models.dev/api.json`: an object of providers keyed by id, each with `api`
 * (base URL, optional) and `models` keyed by model id, each with `name`, `tool_call`, `reasoning`,
 * `modalities.input` (e.g. `["text","image","pdf"]`), `limit.context`, and `cost` in US dollars per
 * million tokens (`input`, `output`, optional `cache_read`, `cache_write`, `tiers` and `context_over_200k`).
 */
class ModelCatalogIndex(
    val providers: Map<String, CatalogProvider>,
    /** The time [lookup] prices at unless it's given another. */
    private val now: () -> Long = System::currentTimeMillis,
) {
    private val byProviderLower: Map<String, Map<String, CatalogModel>> by lazy {
        providers.mapValues { (_, p) -> p.models.mapKeys { it.key.lowercase() } }
    }

    /** Every model id (lower-cased) to its entry, preferring the model maker's own listing. */
    private val global: Map<String, CatalogModel> by lazy {
        val order = FIRST_PARTY + providers.keys.filterNot { it in FIRST_PARTY }.sorted()
        buildMap {
            order.forEach { pid -> byProviderLower[pid]?.forEach { (id, m) -> putIfAbsent(id, m) } }
        }
    }

    /**
     * The entry for [modelId] as served by the provider at [baseUrl]: that provider's own listing
     * when the endpoint is a known one, else the same id anywhere in the catalogue (proxies and
     * aggregators usually serve models under their makers' ids), else the id without a `vendor/`
     * prefix. Null when the catalogue doesn't know it, and always null for a local server, which serves
     * whatever the user loaded (LM Studio's `openai/gpt-oss-20b` at 8K is not the catalogue's 131K).
     *
     * Claude on Bedrock and Vertex is also found by its Claude API id, with a regional address's premium ([CloudPrices]).
     *
     * The price is the one a request sent [at] pays: a Gemini 4 model on the Gemini API gets the cache-write price
     * models.dev doesn't list from 2027-01-12 on ([GeminiCacheWrites.priced]), a Gemini image model there the price of
     * pictures ([GeminiImagePrices]), GPT-6.3 Astra the price of sound ([SoundPrices]), and DeepSeek's own API costs more at peak hours ([DeepSeekPeak]).
     */
    fun lookup(baseUrl: String, format: ApiFormat, modelId: String, at: Long = now()): CatalogModel? {
        if (format == ApiFormat.ON_DEVICE) return null
        val id = modelId.trim().removePrefix("models/").lowercase()
        if (id.isEmpty()) return null
        val cloud = AnthropicCloud.parse(baseUrl)
        val listed = if (cloud != null) CloudPrices.lookup(cloud, id, ::anywhere) { byProviderLower["anthropic"]?.get(it) } else {
            providersFor(baseUrl, format).firstNotNullOfOrNull { pid -> byProviderLower[pid]?.get(id) }
                ?: if (hostOf(baseUrl)?.let(::isLocal) == true) null else anywhere(id)
        }
        return listed?.let { DeepSeekPeak.priced(SoundPrices.priced(GeminiImagePrices.priced(GeminiCacheWrites.priced(it, baseUrl, id, at), baseUrl, id), baseUrl, id), baseUrl, at) }
    }

    /** The entry of lower-case [id] at any provider, or without its `vendor/` prefix. */
    private fun anywhere(id: String): CatalogModel? = global[id] ?: id.substringAfterLast('/').takeIf { it != id }?.let { global[it] }

    /**
     * Every host the catalogue lists as a provider's API (its `api` URLs) and the first-party endpoints it
     * lists without one: what a provider draft's review counts as a known provider (docs/design/provider-drafts.md).
     */
    fun apiHosts(): Set<String> = providers.values.mapNotNull { p -> p.api?.let(::hostOf) }.filterNot(::isLocal).toSet() + KNOWN_HOSTS.keys

    /** Catalogue provider ids that describe the endpoint at [baseUrl]. */
    internal fun providersFor(baseUrl: String, format: ApiFormat): List<String> {
        if (format == ApiFormat.CHATGPT) return listOf("openai")
        val host = hostOf(baseUrl) ?: return emptyList()
        if (isLocal(host)) return emptyList()
        val known = KNOWN_HOSTS[host]?.let(::listOf).orEmpty()
        return (known + byApiHost[host].orEmpty()).distinct()
    }

    /**
     * Catalogue provider ids by the host of their `api` URL, sorted. Built once: [lookup] runs for every
     * request Insights and receipts price, and parsing every provider's URL each time made a report of a
     * few thousand requests take seconds.
     */
    private val byApiHost: Map<String, List<String>> by lazy {
        providers.mapNotNull { (id, p) -> p.api?.let(::hostOf)?.let { it to id } }
            .groupBy({ it.first }, { it.second })
            .mapValues { (_, ids) -> ids.sorted() }
    }

    companion object {
        /** Model makers, whose listing wins when several providers serve the same id. */
        val FIRST_PARTY = listOf("anthropic", "openai", "google", "xai", "mistral", "deepseek", "moonshotai", "zai", "alibaba", "minimax")

        /** First-party endpoints the catalogue lists without an `api` URL. */
        private val KNOWN_HOSTS = mapOf(
            "api.anthropic.com" to "anthropic",
            "api.openai.com" to "openai",
            "chatgpt.com" to "openai",
            "generativelanguage.googleapis.com" to "google",
            "api.groq.com" to "groq",
            "api.mistral.ai" to "mistral",
            "api.x.ai" to "xai",
            "api.deepseek.com" to "deepseek",
            "openrouter.ai" to "openrouter",
        )

        /** Whether [url] is a server on the phone or the user's own network ([isLocal]). */
        internal fun isLocalUrl(url: String): Boolean = hostOf(url)?.let(::isLocal) == true

        private fun hostOf(url: String): String? = runCatching { URI(url.trim()).host?.lowercase()?.removePrefix("www.") }.getOrNull()

        /**
         * Local servers (LM Studio, Ollama, vLLM on the LAN, a NAS, a Tailscale node) serve whatever the user
         * loaded; no guessing. Covers loopback, RFC 1918, link-local, Tailscale/CGNAT (`100.64.0.0/10`),
         * IPv6 loopback, unique-local (`fc00::/7`) and link-local (`fe80::/10`) addresses, and the names
         * `localhost`, `*.local`, `*.lan`, `*.home.arpa` and `host.docker.internal`.
         */
        internal fun isLocal(host: String): Boolean {
            val h = host.trim().lowercase().removeSurrounding("[", "]").trimEnd('.')
            if (h == "localhost" || h == "host.docker.internal" || h == "0.0.0.0") return true
            if (h.endsWith(".localhost") || h.endsWith(".local") || h.endsWith(".lan") || h.endsWith(".home.arpa")) return true
            if (':' in h) {
                if (h == "::1" || h == "::") return true
                val first = h.substringBefore(':').toIntOrNull(16) ?: return false
                return first and 0xfe00 == 0xfc00 || first and 0xffc0 == 0xfe80
            }
            val octets = h.split('.').map { it.toIntOrNull() ?: return false }
            if (octets.size != 4 || octets.any { it !in 0..255 }) return false
            val (a, b) = octets
            return a == 127 || a == 10 || (a == 192 && b == 168) || (a == 172 && b in 16..31) || (a == 169 && b == 254) || (a == 100 && b in 64..127)
        }

        private val sourceJson = Json { ignoreUnknownKeys = true }

        /** Parses models.dev's `api.json`. Fields of an unexpected type count as unknown, not as errors. */
        @OptIn(ExperimentalSerializationApi::class)
        fun parseModelsDev(input: java.io.InputStream): ModelCatalogIndex {
            val raw = sourceJson.decodeFromStream(MapSerializer(String.serializer(), RawProvider.serializer()), input)
            return ModelCatalogIndex(raw.mapValues { (_, p) -> CatalogProvider(p.api?.takeIf { it.isNotBlank() }, p.models.mapValues { (_, m) -> m.toCatalog() }) })
        }

        fun parseModelsDev(text: String): ModelCatalogIndex = parseModelsDev(text.byteInputStream())
    }
}

/** models.dev's provider entry, only the fields used. Typed loosely so one odd field can't sink the rest. */
@Serializable
private class RawProvider(val api: String? = null, val models: Map<String, RawModel> = emptyMap())

@Serializable
private class RawModel(
    val name: JsonElement? = null,
    @SerialName("tool_call") val toolCall: JsonElement? = null,
    val reasoning: JsonElement? = null,
    @SerialName("structured_output") val structuredOutput: JsonElement? = null,
    val modalities: JsonElement? = null,
    val limit: JsonElement? = null,
    val cost: JsonElement? = null,
    @SerialName("release_date") val releaseDate: JsonElement? = null,
    val status: JsonElement? = null,
    val experimental: JsonElement? = null,
) {
    fun toCatalog() = CatalogModel(
        name = (name as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() },
        context = ((limit as? JsonObject)?.get("context") as? JsonPrimitive)?.intOrNull?.takeIf { it > 0 },
        vision = takes("image"),
        tools = (toolCall as? JsonPrimitive)?.booleanOrNull,
        reasoning = (reasoning as? JsonPrimitive)?.booleanOrNull,
        structuredOutput = (structuredOutput as? JsonPrimitive)?.booleanOrNull,
        price = (cost as? JsonObject)?.let { priceOf(it) }?.copy(tierPrices = tierPrices()),
        released = (releaseDate as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { RELEASE_DATE.matches(it) },
        deprecated = (status as? JsonPrimitive)?.contentOrNull?.let { it.trim().equals("deprecated", ignoreCase = true) },
        audio = takes("audio"),
    )

    /** Whether `modalities.input` lists [kind]; null when the entry has no such list. */
    private fun takes(kind: String): Boolean? =
        ((modalities as? JsonObject)?.get("input") as? JsonArray)?.any { (it as? JsonPrimitive)?.contentOrNull == kind }

    private companion object {
        val RELEASE_DATE = Regex("""^\d{4}-\d{2}(-\d{2})?$""")
    }

    /** Input and output are required; a price list without both is unknown, not free. */
    private fun priceOf(o: JsonObject, nested: Boolean = false): ModelPrice? {
        fun num(key: String) = (o[key] as? JsonPrimitive)?.doubleOrNull?.takeIf { it >= 0 }
        val input = num("input") ?: return null
        val output = num("output") ?: return null
        return ModelPrice(
            input, output, num("cache_read"), num("cache_write"),
            over200k = if (nested) null else (o["context_over_200k"] as? JsonObject)?.let { priceOf(it, nested = true) },
            tiers = if (nested) emptyList() else tiersOf(o["tiers"]),
            inputAudio = num("input_audio"),
        )
    }

    /**
     * `experimental.modes`: prices of other ways to run the model, each `{"cost": {"input": …}, "provider": {"body": {"service_tier":
     * "priority"}}}`. Kept by the `service_tier` or `speed` the request asks for, which is what a reply says it ran on. A
     * mode without a price, or that sets something else, is left out.
     */
    private fun tierPrices(): Map<String, ModelPrice> =
        ((experimental as? JsonObject)?.get("modes") as? JsonObject).orEmpty().values.mapNotNull { (it as? JsonObject)?.let(::tierPrice) }.toMap()

    private fun tierPrice(mode: JsonObject): Pair<String, ModelPrice>? {
        val body = (mode["provider"] as? JsonObject)?.get("body") as? JsonObject
        val tier = body?.string("service_tier") ?: body?.string("speed")
        return tier?.let { name -> (mode["cost"] as? JsonObject)?.let { priceOf(it, nested = true) }?.let { name.lowercase() to it } }
    }

    /**
     * `cost.tiers`: prices by prompt length, each `{"tier": {"type": "context", "size": 100000}, "input": …}`
     * for a prompt over `size` tokens (Claude Haiku 5.5's 100,000, GPT-5.x's 272,000). Other tier types are
     * skipped, not guessed at.
     */
    private fun tiersOf(e: JsonElement?): List<dev.locus.core.model.PriceTier> = (e as? JsonArray).orEmpty().mapNotNull { t ->
        val o = t as? JsonObject ?: return@mapNotNull null
        val tier = o["tier"] as? JsonObject ?: return@mapNotNull null
        if ((tier["type"] as? JsonPrimitive)?.contentOrNull != "context") return@mapNotNull null
        val size = (tier["size"] as? JsonPrimitive)?.intOrNull?.takeIf { it > 0 } ?: return@mapNotNull null
        priceOf(o, nested = true)?.let { dev.locus.core.model.PriceTier(size, it) }
    }.sortedBy { it.above }
}

/** What Locus keeps on disk: the reduced catalogue and when it was last checked. */
@Serializable
private class CatalogCache(
    val checkedAt: Long,
    val etag: String? = null,
    val providers: Map<String, CatalogProvider>,
    /** [ModelCatalog.CACHE_VERSION] when written; an older copy lacks fields (prices) and is refreshed. */
    val version: Int = 0,
)

/**
 * The catalogue, cached in [cacheFile] and refreshed from [url] at most once per [maxAge]. The request
 * is a plain GET with no credentials, cookies or identifiers (an `If-None-Match` when there's a
 * cached copy). Offline, or when the fetch fails, the cached copy (or nothing) is used; a failed
 * fetch isn't retried for [retryAfter]. Never throws.
 */
class ModelCatalog(
    private val http: HttpClient,
    private val cacheFile: File,
    private val now: () -> Long = System::currentTimeMillis,
    private val url: String = URL,
    private val maxAge: Long = DAY_MS,
    private val retryAfter: Long = HOUR_MS,
) {
    private val mutex = Mutex()
    private var memory: CatalogCache? = null
    private var loadedFromDisk = false
    private var lastFailure: Long? = null
    private var index: ModelCatalogIndex? = null

    /** The copy on disk, without touching the network. */
    suspend fun cached(): ModelCatalogIndex? = mutex.withLock { readCache()?.let(::indexOf) }

    /** The catalogue, refreshed first when the cached copy is older than a day. */
    suspend fun get(): ModelCatalogIndex? = mutex.withLock {
        val cache = readCache()
        val t = now()
        val fresh = cache != null && cache.version >= CACHE_VERSION && t - cache.checkedAt in 0 until maxAge
        val backingOff = lastFailure?.let { t - it in 0 until retryAfter } == true
        val result = if (fresh || backingOff) cache else refresh(cache, t)
        result?.let(::indexOf)
    }

    /**
     * One index per catalogue: callers ask on every task and helper pick, and a new index each time
     * rebuilt its lookup maps and, as a new value, made every price observer recompute (the chat's
     * receipts), which held a copy per pending update until the app ran out of memory. A 304 keeps
     * the same providers, so it keeps the same index.
     */
    private fun indexOf(cache: CatalogCache): ModelCatalogIndex =
        index?.takeIf { it.providers === cache.providers } ?: ModelCatalogIndex(cache.providers, now).also { index = it }

    private suspend fun refresh(cache: CatalogCache?, t: Long): CatalogCache? {
        val fetched = try {
            // Off the caller's dispatcher, so the timeout runs on real time.
            withContext(Dispatchers.IO) { withTimeoutOrNull(FETCH_TIMEOUT_MS) { fetch(cache, t) } }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
        if (fetched == null) {
            lastFailure = t
            return cache
        }
        write(fetched)
        lastFailure = null
        return fetched
    }

    /** Null when the fetch gave nothing usable. */
    private suspend fun fetch(cache: CatalogCache?, t: Long): CatalogCache? {
        val response = http.get(url) { cache?.takeIf { it.version >= CACHE_VERSION }?.etag?.let { header("If-None-Match", it) } }
        return when (response.status.value) {
            // An older copy can't be revalidated: it lacks fields this version keeps, so ask again without the ETag.
            304 -> cache?.takeIf { it.version >= CACHE_VERSION }?.let { CatalogCache(t, it.etag, it.providers, CACHE_VERSION) }
            in 200..299 -> {
                val bytes = response.bodyAsBytes()
                val index = withContext(Dispatchers.Default) { ModelCatalogIndex.parseModelsDev(bytes.inputStream()) }
                index.providers.takeIf { it.isNotEmpty() }?.let { CatalogCache(t, response.headers["ETag"], it, CACHE_VERSION) }
            }
            else -> null
        }
    }

    private suspend fun readCache(): CatalogCache? {
        if (!loadedFromDisk) {
            loadedFromDisk = true
            memory = withContext(Dispatchers.IO) {
                runCatching { if (cacheFile.isFile) cacheJson.decodeFromString(CatalogCache.serializer(), cacheFile.readText()) else null }.getOrNull()
            }
        }
        return memory
    }

    private suspend fun write(cache: CatalogCache) {
        memory = cache
        withContext(Dispatchers.IO) {
            runCatching {
                cacheFile.parentFile?.mkdirs()
                val tmp = File(cacheFile.path + ".tmp")
                tmp.writeText(cacheJson.encodeToString(CatalogCache.serializer(), cache))
                if (!tmp.renameTo(cacheFile)) {
                    cacheFile.delete()
                    tmp.renameTo(cacheFile)
                }
            }
        }
    }

    companion object {
        const val URL = "https://models.dev/api.json"
        const val DAY_MS = 24 * 60 * 60 * 1000L
        const val HOUR_MS = 60 * 60 * 1000L

        /**
         * Bumped when [CatalogModel] gains a field, so a copy written before is fetched again. 1: prices.
         * 2: abilities are tri-state (an older copy stored "no" and "unknown" alike as false) and
         * structured output. 3: price steps (`cost.tiers`). 4: release dates and deprecation, for the automatic helper model.
         * 5: prices of other service tiers, audio input and its price.
         */
        const val CACHE_VERSION = 5
        private const val FETCH_TIMEOUT_MS = 60_000L
        private val cacheJson = Json { ignoreUnknownKeys = true }
    }
}

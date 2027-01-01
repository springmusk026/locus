package dev.locus.core.data.auth

import dev.locus.core.agent.auth.ChatGptAuthException
import dev.locus.core.data.network.AddedFields
import dev.locus.core.data.network.ProviderClient
import dev.locus.core.data.network.ProviderHttpClients
import dev.locus.core.data.network.ScrubbingChatModel
import dev.locus.core.data.network.errorSecretValues
import dev.locus.core.data.network.savedProviderKeys
import dev.locus.core.data.network.withScrubbedErrors
import dev.locus.core.data.R
import dev.locus.core.data.updates.UpdateBuild
import dev.locus.core.datastore.SecretStore
import dev.locus.core.datastore.VaultState
import dev.locus.core.datastore.VaultUnavailableException
import dev.locus.core.datastore.userMessage
import dev.locus.core.linux.EngineText
import dev.locus.core.llm.AttachmentReader
import dev.locus.core.llm.BearerSource
import dev.locus.core.llm.ChatModel
import dev.locus.core.llm.ChatModels
import dev.locus.core.llm.InterruptOnNetworkSwitch
import dev.locus.core.llm.NetworkSwitches
import dev.locus.core.llm.KeyPool
import dev.locus.core.llm.KeyPoolChatModel
import dev.locus.core.llm.parseApiKeys
import dev.locus.core.llm.LlmException
import dev.locus.core.llm.ModelLister
import dev.locus.core.llm.RemoteModel
import dev.locus.core.model.AnthropicCloud
import dev.locus.core.model.ApiFormat
import dev.locus.core.model.ProviderConfig
import dev.locus.core.model.ProviderDraft
import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.http.isSuccess
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.JsonObject
import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton

/**
 * The one place model requests get their credentials: the saved API key, or for ChatGPT providers
 * a fresh access token from [ChatGptSignIn] on every request (runs can outlast the hour a token
 * lives). Agent runs, helpers, the reviewer, sub-agents and model lists all come through here.
 */
@Singleton
class ProviderAccess @Inject constructor(
    private val secrets: SecretStore,
    private val chatGpt: ChatGptSignIn,
    /** Each provider's HTTP client, with its extra headers, proxy and trusted CAs (Settings → Network). */
    private val clients: ProviderHttpClients,
    /** Default-network switches; a stream in flight ends at a switch so its retry runs on the new network. */
    private val switches: NetworkSwitches,
    /** Where the bodies of failed responses go instead of the chat (Diagnostics). */
    private val errors: dev.locus.core.data.diagnostics.ProviderErrorLog,
    /** Rate limits and limit hits for Usage & limits (docs/design/usage-limits.md). */
    private val limits: dev.locus.core.data.usage.ProviderLimits,
    /** Reads attached files for each request through the workspace, never through a link (#597). */
    private val attachments: dev.locus.core.data.repository.AttachmentFiles,
    /** Locus's version, for `{app_version}` in added request fields. */
    build: UpdateBuild = UpdateBuild(enabled = false, debug = false, versionName = "0"),
) {
    private val added = AddedFields(secrets, build.versionName)

    suspend fun apiKey(providerId: String): String? = secrets.get(SecretStore.providerKey(providerId))

    /** The provider's backup keys, tried after its own key runs out (see [KeyPool]). Empty for none. */
    suspend fun backupKeys(providerId: String): List<String> =
        secrets.get(SecretStore.providerBackupKeys(providerId))?.let(::parseApiKeys).orEmpty()

    /** Which key each provider is on and which are resting; process-wide, so every chat shares it. */
    private val keyPool = KeyPool()

    /** Why [provider] can't answer yet (no key, not signed in), in English (the model, logs and the run read it), or null when it can. */
    suspend fun missing(provider: ProviderConfig): String? = problem(provider)?.english

    /** [missing] with its words for the screen. */
    suspend fun problem(provider: ProviderConfig): ProviderProblem? {
        // Saved keys locked (an unusable Keystore key, or before the first unlock): say so, not "no key".
        val locked = if (provider.signsIn || provider.requiresKey) secrets.unavailableReason() else null
        return when {
            // The settings were changed outside Locus, or a backup brought another address: no key goes to an address the user hasn't checked.
            provider.addressUnconfirmed -> ProviderProblem.unconfirmed(provider)
            locked != null -> ProviderProblem(locked, VaultTexts.text(locked))
            provider.signsIn -> if (provider.id in chatGpt.signedIn.first()) null else ProviderProblem(
                "${provider.name} isn't signed in. Continue with ChatGPT in Settings → Models and network.",
                EngineText.Res(R.string.data_provider_not_signed_in, provider.name),
            )
            provider.requiresKey && apiKey(provider.id).isNullOrBlank() -> ProviderProblem(
                "${provider.name} has no API key. Add it in Settings → Models and network.",
                EngineText.Res(R.string.data_provider_no_key, provider.name),
            )
            else -> null
        }
    }

    /**
     * [text] (a provider's error payload) safe to show and copy: the vault's values, credential patterns
     * (`Bearer …`, `sk-…`, tokens) and base64 blobs replaced (SecretScrubber), as Diagnostics shows its entries.
     */
    suspend fun scrubForDisplay(text: String): String =
        dev.locus.core.agent.SecretScrubber(runCatching { secrets.valuesForScrubbing() }.getOrDefault(emptyList())).scrub(text)

    /**
     * A cloud model for [provider]. On-device models come from the on-device engines instead.
     *
     * With [primaryKeyOnly] (Test connection, docs/design/test-connection.md) it uses the provider's own saved key (or
     * sign-in) and nothing else: no backup key, so a pass says the key in the field works; not the shared key pool, so
     * a refusal rests no key; no limit watcher or rate-limit observer, so a 429 changes nothing chats see. The network
     * settings, the added request fields, the secret scrubbing, Diagnostics and the network-switch interruption are the
     * same either way. [conversationId]: the chat the requests are for (a helper's too), which `{chat_id}` in an added
     * field stands for ([AddedFields]); null when there is none.
     */
    suspend fun chatModel(provider: ProviderConfig, primaryKeyOnly: Boolean = false, conversationId: String? = null): ChatModel {
        if (provider.addressUnconfirmed) throw LlmException(ProviderProblem.unconfirmed(provider).english)
        val client = clients.clientFor(provider)
        val fields = added.of(provider, conversationId)
        val model = if (primaryKeyOnly) {
            ProviderCredentials(client.http, ::apiKey, ::bearer, attachments = attachments).chatModel(provider, fields.values)
        } else {
            val built = ProviderCredentials(client.http, ::apiKey, ::bearer, ::backupKeys, keyPool, limits, attachments).chatModel(provider, fields.values)
            dev.locus.core.data.usage.LimitWatchingChatModel(built, provider.id, limits::limitHit)
        }
        // The provider's own keys too (#326): nothing from them while the vault is closed, when no request can send them either.
        val secretValues = errorSecretValues(client.secretValues + fields.secretsFor(provider.baseUrl), savedProviderKeys(secrets, provider.id), provider.baseUrl)
        val scrubbed = if (secretValues.isEmpty()) model else ScrubbingChatModel(model, secretValues)
        // A model its maker switched off says so, with its replacement (docs/design/model-retirements.md).
        val retirement = dev.locus.core.llm.RetirementAwareChatModel(scrubbed, provider.baseUrl, provider.model)
        val watched = errors.watch(retirement, provider.name, provider.model)
        return InterruptOnNetworkSwitch(watched, switches, needsNetwork = !ProviderDraft.isLocalAddress(provider.baseUrl))
    }

    /** The provider's models; [typedKey] is a key typed in the editor but not saved yet. */
    suspend fun listModels(config: ProviderConfig, typedKey: String?): List<RemoteModel> {
        // A key the user just typed goes where they're looking; a saved one, and saved headers, wait for the address to be confirmed.
        if (config.addressUnconfirmed && (typedKey == null || config.network.headerNames.isNotEmpty())) throw LlmException(ProviderProblem.unconfirmed(config).english)
        val credential = if (config.signsIn) bearer(config.id).token() else typedKey ?: apiKey(config.id)
        val client = clients.clientFor(config)
        return withScrubbedErrors(errorsOf(secrets, config, client, listOf(credential, typedKey))) { ModelLister.list(client.http, config, credential) }
    }

    /**
     * Checks a saved provider the cheapest way it documents, never with a paid request (#553): its model list
     * ([listModels]: `GET /models`, Anthropic's `GET /v1/models`, ChatGPT's list), which needs the key at
     * OpenAI, Anthropic, Gemini, Groq and most others. OpenRouter's list is public, so its key is checked with
     * `GET /api/v1/key` first (openrouter.ai/docs/api-reference/api-keys/get-current-key), which reports the
     * key's limits and spends nothing. Returns how many models the list has; throws as [listModels] does.
     * Claude on Bedrock and Vertex is [KeyCheck.NotChecked]: their list is built in, so it would say any credential
     * works (#676), and every request they take is a paid one.
     */
    suspend fun checkKey(config: ProviderConfig): KeyCheck {
        // No key goes to an address the user hasn't confirmed, as for every other request; and a provider with no
        // key (or sign-in) to check isn't asked at all: that's what's wrong, not the key.
        problem(config)?.let { throw LlmException(it.english) }
        if (config.format == ApiFormat.ANTHROPIC_MESSAGES && AnthropicCloud.parse(config.baseUrl) != null) return KeyCheck.NotChecked
        if (isOpenRouter(config.baseUrl) && !config.signsIn) {
            val client = clients.clientFor(config)
            withScrubbedErrors(errorsOf(secrets, config, client, emptyList())) { openRouterKey(config, client) }
        }
        return KeyCheck.Listed(listModels(config, null).size)
    }

    private suspend fun openRouterKey(config: ProviderConfig, client: ProviderClient) {
        val key = apiKey(config.id).orEmpty()
        val response = client.http.get(config.baseUrl.trimEnd('/') + "/key") { header("Authorization", "Bearer $key") }
        if (!response.status.isSuccess()) throw LlmException("${config.name} answered ${response.status.value} to the key check.", httpStatus = response.status.value)
    }

    private fun isOpenRouter(baseUrl: String) = runCatching { java.net.URI(baseUrl).host.orEmpty() }.getOrDefault("").let { it == "openrouter.ai" || it.endsWith(".openrouter.ai") }

    private fun bearer(providerId: String) = BearerSource {
        try {
            chatGpt.accessToken(providerId)
        } catch (e: ChatGptAuthException) {
            // The connection, not the sign-in: the run retries it or waits for the network, as for the request itself.
            if (e.cause is IOException) throw IOException(e.message, e)
            throw LlmException(e.message ?: "The ChatGPT sign-in failed.", httpStatus = 401, cause = e)
        }
    }
}

/**
 * What [config]'s model-list and key-check errors must not show ([withScrubbedErrors]): [client]'s secret values,
 * [extra] keys (one just typed, a sign-in token) and the saved key and backup keys in [secrets].
 */
private fun errorsOf(secrets: SecretStore, config: ProviderConfig, client: ProviderClient, extra: List<String?>): suspend () -> List<String> =
    { errorSecretValues(client.secretValues, extra + savedProviderKeys(secrets, config.id), config.baseUrl) }

/**
 * Why a provider can't answer yet ([ProviderAccess.problem]): [english] is what the model, the logs and
 * the run's state read; [text] is the same in the app's language, for the screen.
 */
data class ProviderProblem(val english: String, val text: EngineText) {
    companion object {
        fun unconfirmed(provider: ProviderConfig) = ProviderProblem(
            "${provider.name}'s settings came from a backup or were changed outside Locus, so its key isn't sent until you check its address (${provider.baseUrl}) and save it in Settings → Models and network.",
            EngineText.Res(R.string.data_provider_unconfirmed, provider.name, provider.baseUrl),
        )
    }
}

/** The saved-keys messages ([dev.locus.core.datastore.userMessage]) in the app's language; any other as it is. */
object VaultTexts {
    /** What [e] says when it is a closed vault's, in the app's language; null for any other error. */
    fun of(e: Throwable): EngineText? = (e as? VaultUnavailableException)?.message?.let(::text)

    /** The string for [of], for a module that doesn't use [EngineText]; null for any other error. */
    fun resourceOf(e: Throwable): Int? = (e as? VaultUnavailableException)?.let { it.message?.let(::resource) ?: R.string.data_vault_unavailable }

    fun text(english: String): EngineText = resource(english)?.let { EngineText.Res(it) } ?: EngineText.Plain(english)

    private fun resource(english: String): Int? = when (english) {
        VaultState.Locked.userMessage() -> R.string.data_selftest_vault_locked
        VaultState.NeedsReset("", permanent = false).userMessage() -> R.string.data_vault_needs_reset
        VaultState.NotOpened.userMessage() -> R.string.data_vault_unavailable
        else -> null
    }
}

/**
 * Builds a provider's model with that provider's own credential, looked up by its id on every call:
 * the key saved for it, or its ChatGPT sign-in. Nothing is cached across providers, so a chat that
 * switches provider can't carry one provider's key to another. Split out of [ProviderAccess] so the
 * isolation is testable without Android.
 */
internal class ProviderCredentials(
    private val http: HttpClient,
    private val apiKey: suspend (providerId: String) -> String?,
    private val bearer: (providerId: String) -> BearerSource,
    /** The provider's backup keys; with any, requests go through a [KeyPoolChatModel]. */
    private val backupKeys: suspend (providerId: String) -> List<String> = { emptyList() },
    private val pool: KeyPool = KeyPool(),
    /** Told each response's status and headers (rate limits for Usage & limits). */
    private val observer: dev.locus.core.llm.ResponseObserver? = null,
    /** Reads attached files for each request (#597). */
    private val attachments: AttachmentReader = AttachmentReader.NoFollow,
) {
    /** [fields]: the ones added to the provider's requests ([AddedFields]). */
    suspend fun chatModel(provider: ProviderConfig, fields: JsonObject = JsonObject(emptyMap())): ChatModel {
        if (provider.signsIn) return ChatModels.create(http, provider, apiKey = null, bearer = bearer(provider.id), observer = observer, attachments = attachments)
        val own = apiKey(provider.id)
        val keys = (listOfNotNull(own?.takeIf { it.isNotBlank() }) + if (provider.requiresKey) backupKeys(provider.id) else emptyList()).distinct()
        if (keys.size < 2) return ChatModels.create(http, provider, own, observer = observer, attachments = attachments, fields = fields)
        return KeyPoolChatModel(provider.format, provider.id, keys, pool) { key -> ChatModels.create(http, provider, key, observer = observer, attachments = attachments, fields = fields) }
    }
}

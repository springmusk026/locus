package dev.locus.core.data.speech

import androidx.datastore.core.DataStore
import dev.locus.core.data.auth.ProviderAccess
import dev.locus.core.data.network.ProviderHttpClients
import dev.locus.core.data.network.errorSecretValues
import dev.locus.core.data.network.savedProviderKeys
import dev.locus.core.data.network.withScrubbedErrors
import dev.locus.core.data.repository.RetirementNotices
import dev.locus.core.datastore.SecretStore
import dev.locus.core.llm.LlmException
import dev.locus.core.llm.RetiredModelErrors
import dev.locus.core.llm.SpeechClient
import dev.locus.core.llm.SpeechException
import dev.locus.core.llm.SpeechProblem
import dev.locus.core.model.AppSettings
import dev.locus.core.model.OwnVoice
import dev.locus.core.model.ProviderConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Speech from the user's own voice (docs/design/voice-mode.md, "Your own voice"): the provider they chose, with its own
 * address, key, headers, proxy and certificates, as its chats use them. Nothing is logged or kept on disk.
 */
@Singleton
class OwnVoiceSpeech @Inject constructor(
    private val settings: DataStore<AppSettings>,
    private val access: ProviderAccess,
    private val clients: ProviderHttpClients,
    private val secrets: SecretStore,
    private val retirements: RetirementNotices = RetirementNotices(null),
) {
    private val client = SpeechClient()

    /** Address and speech model of those found switched off: not asked again until Locus restarts. */
    private val gone: MutableSet<String> = ConcurrentHashMap.newKeySet()

    /** The voices whose switched-off model was said already ([firstTimeGone]). */
    private val toldGone: MutableSet<String> = ConcurrentHashMap.newKeySet()

    /** Whether [own]'s model being switched off hasn't been said yet: once while Locus runs, not once in every chat. */
    fun firstTimeGone(own: OwnVoice): Boolean = toldGone.add("${own.providerId} ${own.model}")

    /** [text] said by [own], as audio the phone can play. Throws only [SpeechException] (and cancellation). */
    suspend fun audio(own: OwnVoice, text: String): ByteArray = try {
        val provider = own.providerIn(settings.data.first().providers) ?: throw SpeechException(SpeechProblem.NO_PROVIDER)
        access.missing(provider)?.let { throw SpeechException(SpeechProblem.KEY, it) }
        withTimeoutOrNull(TIMEOUT_MS) { askUnlessGone(provider, own, text) } ?: throw SpeechException(SpeechProblem.TIMEOUT)
    } catch (e: CancellationException) {
        throw e
    } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
        throw SpeechException.of(e)
    }

    /** [ask], and [SpeechProblem.RETIRED] when the provider no longer finds a model its maker has switched off. */
    private suspend fun askUnlessGone(provider: ProviderConfig, own: OwnVoice, text: String): ByteArray {
        val target = "${provider.baseUrl} ${own.model}"
        if (target in gone) throw SpeechException(SpeechProblem.RETIRED)
        return try {
            ask(provider, own, text)
        } catch (e: LlmException) {
            val retired = RetiredModelErrors.explain(e, provider.format, provider.baseUrl, own.model, retirements.now()) != null
            if (retired) gone += target
            throw if (retired) SpeechException(SpeechProblem.RETIRED) else e
        }
    }

    private suspend fun ask(provider: ProviderConfig, own: OwnVoice, text: String): ByteArray {
        val http = clients.clientFor(provider)
        val hidden = suspend { errorSecretValues(http.secretValues, savedProviderKeys(secrets, provider.id), provider.baseUrl) }
        return withScrubbedErrors(hidden) { client.audio(http.http, provider, access.apiKey(provider.id), own.model, own.voice, text) }
    }

    private companion object {
        /** For one piece of at most 200 characters; longer than this and the phone's voice is the better answer. */
        const val TIMEOUT_MS = 20_000L
    }
}

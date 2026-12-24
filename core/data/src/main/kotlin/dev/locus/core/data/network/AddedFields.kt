package dev.locus.core.data.network

import dev.locus.core.datastore.SecretStore
import dev.locus.core.llm.LlmErrorText
import dev.locus.core.llm.LlmException
import dev.locus.core.model.FieldProblem
import dev.locus.core.model.ProviderConfig
import dev.locus.core.model.RequestFieldRules
import dev.locus.core.model.RequestFieldValues
import dev.locus.core.model.RequestFields
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import java.security.SecureRandom
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * The fields the user added to a provider's requests (Settings → Models → a provider, #898), read from the vault for one
 * chat's requests: placeholders filled in, checked again against what Locus owns now.
 *
 * Nothing is left out quietly: a field with no saved value (a backup restored without its keys), or one Locus sets
 * itself since an update, fails the request and says what to do ([LlmErrorText.Kind.FIELD_NO_VALUE],
 * [LlmErrorText.Kind.FIELD_OWNED]).
 */
internal class AddedFields(private val secrets: SecretStore, private val appVersion: String) {
    private val creating = Mutex()

    /** [values], ready to send. [toString] shows names only. */
    class Loaded(val values: JsonObject, private val saved: List<String>) {
        /** What the provider's errors must not show of them; not a part of the address, which errors name anyway. */
        fun secretsFor(baseUrl: String): List<String> =
            (saved.flatMap(RequestFieldValues::secretParts) + values.values.flatMap { RequestFieldValues.secretParts(it.toString()) })
                .distinct().filterNot { it.lowercase() in baseUrl.lowercase() }

        override fun toString() = "Loaded(${values.keys})"
    }

    /** [provider]'s fields for requests of [conversationId]'s chat (null: of no chat). */
    suspend fun of(provider: ProviderConfig, conversationId: String?): Loaded {
        val names = provider.network.fieldNames
        if (names.isEmpty() || !RequestFieldRules.supports(provider.format)) return Loaded(JsonObject(emptyMap()), emptyList())
        val saved = names.associateWith { name -> found(secrets.get(SecretStore.providerField(provider.id, name)), provider, name) }
        val chat = conversationId?.takeIf { saved.values.any(RequestFieldValues::usesChatId) }?.let { chatId(provider.id, it) }
        val values = LinkedHashMap<String, JsonElement>()
        for ((name, text) in saved) {
            val value = found(RequestFields.value(text), provider, name)
            values[name] = RequestFieldValues.filled(value, chat, appVersion)
        }
        val fields = JsonObject(values)
        RequestFields.check(fields, provider.format)?.let { throw failure(LlmErrorText.Kind.FIELD_OWNED, provider, nameIn(it, names)) }
        return Loaded(fields, saved.values.toList())
    }

    /** [value], or the error that the field [name] has none. */
    private fun <T : Any> found(value: T?, provider: ProviderConfig, name: String): T = value ?: throw failure(LlmErrorText.Kind.FIELD_NO_VALUE, provider, name)

    private fun nameIn(problem: FieldProblem, names: List<String>): String = when (problem) {
        is FieldProblem.Owned -> problem.path
        is FieldProblem.NeedsObject -> problem.name
        is FieldProblem.Duplicate -> problem.name ?: names.first()
        else -> names.joinToString(", ")
    }

    private fun failure(kind: LlmErrorText.Kind, provider: ProviderConfig, field: String): LlmException {
        val text = LlmErrorText(kind, listOf(provider.name, field))
        return LlmException(text.english, retryable = false, text = text)
    }

    /**
     * The id [providerId] sees for a chat: the same for all of the chat's requests, so it can group them, but not the id
     * Locus knows the chat by, and another one at every provider and on every phone.
     */
    private suspend fun chatId(providerId: String, conversationId: String): String {
        val mac = Mac.getInstance(HMAC).apply { init(SecretKeySpec(key().toByteArray(), HMAC)) }
        return mac.doFinal("$providerId\n$conversationId".toByteArray()).take(ID_BYTES).joinToString("") { "%02x".format(it) }
    }

    private suspend fun key(): String = creating.withLock {
        secrets.get(SecretStore.REQUEST_FIELD_IDS) ?: ByteArray(KEY_BYTES).also(SecureRandom()::nextBytes).joinToString("") { "%02x".format(it) }
            .also { secrets.put(SecretStore.REQUEST_FIELD_IDS, it) }
    }

    private companion object {
        const val HMAC = "HmacSHA256"
        const val ID_BYTES = 16
        const val KEY_BYTES = 32
    }
}

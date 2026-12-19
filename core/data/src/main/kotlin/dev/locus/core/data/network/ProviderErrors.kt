package dev.locus.core.data.network

import dev.locus.core.datastore.SecretStore
import dev.locus.core.llm.LlmException
import dev.locus.core.llm.parseApiKeys
import dev.locus.core.model.CloudSecrets
import dev.locus.core.model.runCatchingCancellable
import java.io.IOException
import kotlin.coroutines.cancellation.CancellationException

/*
 * Keeping a provider's credentials out of the errors Locus shows (#326): which values to look for
 * ([errorSecretValues]), what a leaking error becomes ([scrubbedError]), and the wrapper ProviderAccess's model lists
 * and key checks run in ([withScrubbedErrors]). ScrubbingChatModel (ProviderHttpClients.kt) does the same for chats.
 */

/**
 * What a provider's errors must never show ([ScrubbingChatModel], [ProviderAccess]'s model lists): [clientValues] (its
 * extra headers, its proxy's password) and its credentials, [keys] (the saved key, its backup keys, a key just typed).
 * A cloud credential gives only its secret parts ([CloudSecrets.secretParts]: a key file's project ID is no secret),
 * and every value also gives its whitespace-cleaned form (what is sent, [CloudSecrets.cleanCredential]) and its
 * whitespace-separated pieces: a key that wrapped across lines when it was pasted may be quoted joined, or with the
 * break shown any way at all.
 *
 * A key or piece is left out when it's shorter than [MIN_KEY_PIECE] or appears in [baseUrl] (any case): a placeholder
 * key such as `ollama` or `none` is also a host name or a word in a network error ("Failed to connect to ollama/…"),
 * and replacing it there would turn that error into something it isn't. So is a PEM block's BEGIN or END line.
 */
internal fun errorSecretValues(clientValues: List<String>, keys: List<String?>, baseUrl: String): List<String> {
    val address = baseUrl.lowercase()
    fun usable(s: String) = s.length >= MIN_KEY_PIECE && s.lowercase() !in address
    val parts = keys.filterNotNull().filter { it.isNotBlank() }.flatMap { CloudSecrets.secretParts(it) ?: listOf(it) }.map(String::trim)
    val pieces = parts.flatMap { it.split(WHITESPACE) }.filterNot { it.startsWith(PEM_DASHES) || it.endsWith(PEM_DASHES) }
    // As sent: a key stored with a line break goes out joined (AnthropicCloudAuth cleans it), and may come back so.
    val cleaned = parts.filterNot { it.startsWith(PEM_DASHES) }.map(CloudSecrets::cleanCredential)
    return (clientValues + (parts + cleaned + pieces).filter(::usable)).filter { it.isNotEmpty() }.distinct()
}

private val WHITESPACE = Regex("\\s+")
private const val PEM_DASHES = "-----"

/** How far down an exception's causes [scrubbedError] looks for a secret. */
private const val MAX_CAUSES = 8

/** Shorter keys and pieces of a broken key are too common to replace in an error (and too little of a key to matter). */
private const val MIN_KEY_PIECE = 8

/**
 * [e] made safe to show when its message, a cause's message or its raw body holds one of [secrets]; null when none
 * does (throw [e] itself, causes and all), and always for a cancellation. The causes are dropped, since their messages may hold the same text, and
 * what the callers decide on is kept:
 * - an [LlmException] keeps its kind, retryability, status, code and ids;
 * - an [IOException] stays one, of the same class when it can be made with a message (a `ConnectException` stays a
 *   `ConnectException`), so connection retries and "can't reach" verdicts still see a network error;
 * - anything else (Ktor's error for a header value it can't send) becomes an [LlmException] that isn't retried.
 */
internal fun scrubbedError(e: Throwable, secrets: Collection<String>): Throwable? {
    val llm = e as? LlmException
    fun leaks(text: String?) = text != null && secrets.any { it.length >= MIN_SECRET && text.contains(it) }
    val leaked = e !is CancellationException && (generateSequence(e) { it.cause }.take(MAX_CAUSES).any { leaks(it.message) } || leaks(llm?.rawBody))
    val message = if (leaked) scrubSecrets(e.message.orEmpty(), secrets) else ""
    return when {
        !leaked -> null
        llm != null -> LlmException(
            message,
            llm.httpStatus,
            llm.retryable,
            kind = llm.kind,
            retryAfterMs = llm.retryAfterMs,
            rawBody = llm.rawBody?.let { scrubSecrets(it, secrets) },
            errorCode = llm.errorCode,
            requestId = llm.requestId,
            responseId = llm.responseId,
            text = llm.text?.let { t -> t.copy(values = t.values.map { scrubSecrets(it, secrets) }) },
        )
        e is IOException -> sameIoException(e, message)
        else -> LlmException(message, kind = dev.locus.core.llm.LlmFailure.OTHER)
    }
}

/** An exception of [e]'s class with [message], or a plain [IOException] when that class can't be made with one. */
private fun sameIoException(e: IOException, message: String): IOException =
    runCatching { e.javaClass.getConstructor(String::class.java).newInstance(message) }.getOrNull() ?: IOException(message)

/** The saved key and backup keys of [providerId], for scrubbing; none while the vault is closed. */
internal suspend fun savedProviderKeys(secrets: SecretStore, providerId: String): List<String?> =
    listOf(runCatchingCancellable { secrets.get(SecretStore.providerKey(providerId)) }.getOrNull()) +
        runCatchingCancellable { secrets.get(SecretStore.providerBackupKeys(providerId))?.let(::parseApiKeys).orEmpty() }.getOrDefault(emptyList())

/**
 * [block], whose error (any error: Ktor's for a header value with a line break in it quotes the value) can't show any
 * of [secrets] ([scrubbedError]); they are only worked out when there is an error. A cancellation, or an [Error],
 * passes untouched.
 */
internal suspend fun <T> withScrubbedErrors(secrets: suspend () -> List<String>, block: suspend () -> T): T =
    runCatchingCancellable { block() }.getOrElse { e ->
        if (e !is Exception) throw e
        throw scrubbedError(e, secrets()) ?: e
    }

/** Shorter values are too common to replace in an error ([scrubSecrets] skips them too). */
private const val MIN_SECRET = 4

package dev.locus.core.data.repository

import dev.locus.core.agent.ToolException
import dev.locus.core.datastore.SecretStore
import dev.locus.core.datastore.VaultUnavailableException
import dev.locus.core.datastore.valuesOrThrow

/** The saved keys can't be read, so what was about to leave the phone can't be checked for them; nothing was sent. */
class KeysClosedException(reason: String?) :
    ToolException("Locus couldn't read your saved keys to check this for them, so nothing was sent. ${reason.orEmpty()}".trim())

/** [valuesOrThrow] for a tool, a page or a run that sends text away: a closed vault stops it with a plain sentence. */
suspend fun SecretStore.valuesToSend(): Collection<String> = try {
    valuesOrThrow()
} catch (e: VaultUnavailableException) {
    throw KeysClosedException(e.message).apply { initCause(e) }
}

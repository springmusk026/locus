package dev.locus.core.datastore

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.security.keystore.KeyProperties
import androidx.datastore.core.DataStore
import dev.locus.core.model.AppSettings
import dev.locus.core.model.EndpointSeal
import dev.locus.core.model.IntegrityKey
import dev.locus.core.model.IntegrityKeyUnavailableException
import dev.locus.core.model.PolicySeal
import dev.locus.core.model.SealCheck
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.security.GeneralSecurityException
import java.security.KeyStore
import java.security.ProviderException
import java.util.concurrent.atomic.AtomicBoolean
import javax.crypto.KeyGenerator
import javax.crypto.Mac
import javax.crypto.SecretKey
import javax.inject.Inject
import javax.inject.Singleton

/**
 * The HMAC-SHA256 key that seals permission state, kept in the Android Keystore: its material never
 * enters Locus's memory, and only Locus's uid can use it. Linux programs share that uid but can't
 * reach the Keystore, because the binder devices are hidden from them (docs/design/linux-isolation.md).
 *
 * The key is replaced only when it is really gone: invalidated for good ([KeyPermanentlyInvalidatedException],
 * or Android 13's "key doesn't exist" or "corrupted", as [classifyKeyFailure] reads them) or missing from the
 * Keystore. Any other failure (keystore2 busy, a wrapped system error) is tried once more after a pause and then
 * reported as [IntegrityKeyUnavailableException], keeping the key: replacing it would break every seal it made and
 * reset what they protect. The vault's keys make the same distinction (VaultKeys).
 */
open class KeystoreHmacKey internal constructor(
    private val alias: String,
    private val keystore: HmacKeystore,
    private val clock: () -> Long = System::currentTimeMillis,
) : IntegrityKey {
    constructor(alias: String) : this(alias, AndroidHmacKeystore)

    @Volatile private var key: SecretKey? = null
    @Volatile private var created = false

    /** Since when, and how many times in a row, the key has failed in a way that doesn't say why ([KeyFailure.UNKNOWN]). */
    @Volatile private var unknownSince: Long? = null
    @Volatile private var unknownFailures = 0

    private fun key(): SecretKey = key ?: synchronized(this) {
        key ?: retrying { load() }.also { key = it }
    }

    private fun load(): SecretKey {
        var gone = false
        val existing = try {
            keystore.get(alias)
        } catch (e: GeneralSecurityException) {
            gone = permanent(e)
            null
        } catch (e: ProviderException) {
            gone = permanent(e)
            null
        }
        // Gone for good (a lock-screen change, an OS update): replaced. That isn't a first use: what it sealed no
        // longer checks out and falls back to the safe settings once. Not there at all: a first use, unless an
        // entry by that name exists but isn't a usable key.
        if (existing != null) answered()
        return existing ?: available { generate(replacing = gone || keystore.contains(alias)) }
    }

    private fun generate(replacing: Boolean): SecretKey {
        if (replacing) runCatching { keystore.delete(alias) }
        return keystore.generate(alias).also { if (!replacing) created = true }
    }

    override fun mac(data: ByteArray): ByteArray = retrying {
        val k = key()
        val mac = try {
            keystore.mac(k, data).also { answered() }
        } catch (e: GeneralSecurityException) {
            permanent(e)
            null
        } catch (e: ProviderException) {
            permanent(e)
            null
        }
        // Invalidated for good since it was loaded: replace it and try once more.
        mac ?: available { keystore.mac(synchronized(this) { generate(replacing = true).also { key = it } }, data) }
    }

    /**
     * True when [e] means the key is gone for good; any other Keystore failure is thrown as [IntegrityKeyUnavailableException].
     * A failure that doesn't say why ([KeyFailure.UNKNOWN]: below Android 13 that's every failure but an invalidated
     * key, a corrupted entry included) counts as gone once it has gone on for [GIVE_UP_AFTER_MS] over at least
     * [GIVE_UP_AFTER_FAILURES] tries with no answer between: a key that never answers again was replaced once before
     * #535, and without this it would keep permissions restricted, and connectors, skills and helpers unused, for good.
     */
    private fun permanent(e: Exception): Boolean {
        when (classifyKeyFailure(e)) {
            KeyFailure.PERMANENT -> return true
            KeyFailure.UNKNOWN -> {
                val now = clock()
                val since = unknownSince ?: now.also { unknownSince = it }
                if (++unknownFailures >= GIVE_UP_AFTER_FAILURES && now - since >= GIVE_UP_AFTER_MS) return true
            }
            KeyFailure.TEMPORARY -> Unit
        }
        throw IntegrityKeyUnavailableException(e)
    }

    /** The key answered: an earlier run of failures is over. */
    private fun answered() {
        unknownSince = null
        unknownFailures = 0
    }

    /** [block], with a Keystore failure (which can't mean the old key is gone: none is in use here) as [IntegrityKeyUnavailableException]. */
    private inline fun <T> available(block: () -> T): T = try {
        block()
    } catch (e: GeneralSecurityException) {
        throw IntegrityKeyUnavailableException(e)
    } catch (e: ProviderException) {
        throw IntegrityKeyUnavailableException(e)
    }

    override fun createdThisRun(): Boolean {
        key()
        return created
    }

    private companion object {
        /** How long a key may fail without saying why before it counts as gone ([permanent]). */
        const val GIVE_UP_AFTER_MS = 60_000L

        /** How many such failures in a row that takes, at least. */
        const val GIVE_UP_AFTER_FAILURES = 5
    }

    /** [block], and once more after a pause if the Keystore didn't answer: keystore2 can fail for a moment. */
    private fun <T> retrying(block: () -> T): T = try {
        block()
    } catch (_: IntegrityKeyUnavailableException) {
        keystore.pause()
        block()
    }
}

/** The Keystore operations [KeystoreHmacKey] makes; tests replace them to fail in each way the Keystore can. */
internal interface HmacKeystore {
    /** The key under [alias], or null if there is none. Throws when the Keystore can't read it. */
    fun get(alias: String): SecretKey?

    fun contains(alias: String): Boolean

    fun delete(alias: String)

    fun generate(alias: String): SecretKey

    fun mac(key: SecretKey, data: ByteArray): ByteArray

    /** Waits a moment before trying again. */
    fun pause()
}

internal object AndroidHmacKeystore : HmacKeystore {
    private const val KEYSTORE = "AndroidKeyStore"

    private fun store() = KeyStore.getInstance(KEYSTORE).apply { load(null) }

    override fun get(alias: String): SecretKey? = store().getKey(alias, null) as? SecretKey

    override fun contains(alias: String): Boolean = store().containsAlias(alias)

    override fun delete(alias: String) = store().deleteEntry(alias)

    override fun generate(alias: String): SecretKey {
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_HMAC_SHA256, KEYSTORE)
        generator.init(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_SIGN or KeyProperties.PURPOSE_VERIFY).build())
        return generator.generateKey()
    }

    override fun mac(key: SecretKey, data: ByteArray): ByteArray = Mac.getInstance("HmacSHA256").apply { init(key) }.doFinal(data)

    override fun pause() = Thread.sleep(PAUSE_MS)

    private const val PAUSE_MS = 200L
}

/** Seals tool permissions and connector approvals. */
@Singleton
class KeystoreIntegrityKey @Inject constructor() : KeystoreHmacKey("locus_policy_hmac")

/**
 * Seals where requests and keys go ([dev.locus.core.model.EndpointSeal]). A key of its own: that it
 * exists means this install has sealed its endpoints, which no file written outside Locus can undo.
 */
@Singleton
class EndpointIntegrityKey @Inject constructor() : KeystoreHmacKey("locus_endpoint_hmac")

/**
 * Seals what instructs the agent: active skills, helper definitions and persona files
 * ([dev.locus.core.agent.home.InstructionSeal]). A key of its own, like [EndpointIntegrityKey], so the
 * update that introduces these seals trusts what it finds once (the run that creates the key) and an
 * unsealed set is a change outside Locus in every run after.
 */
@Singleton
class InstructionIntegrityKey @Inject constructor() : KeystoreHmacKey("locus_instructions_hmac")

/** Something sealed failed its check and was reset; shown to the user once (app: IntegrityNotice). */
sealed interface IntegrityAlert {
    /** Tool permissions and reviewer settings were changed outside Locus and reset to safe ones. */
    data object ToolPermissions : IntegrityAlert

    /**
     * Provider addresses, proxies, certificates or SSH machines were changed outside Locus: providers
     * wait for the user to confirm their address, proxies and certificates were dropped, SSH host keys cleared.
     */
    data object Endpoints : IntegrityAlert

    /** Connectors added or changed outside Locus were moved back to drafts. */
    data class Connectors(val ids: List<String>) : IntegrityAlert

    /** Active skills changed outside Locus: held as drafts for review, the approved version put back. */
    data class Skills(val names: List<String>) : IntegrityAlert

    /** Helper definitions changed outside Locus: held as drafts for review, the approved version put back. */
    data class Helpers(val names: List<String>) : IntegrityAlert

    /** Persona files changed outside Locus: held for review, the approved version put back. */
    data class Persona(val files: List<String>) : IntegrityAlert

    /** Project rules were changed outside Locus (or the seal couldn't be checked): every rule is suspended until the user resumes it. */
    data object Rules : IntegrityAlert
}

/** Collects [IntegrityAlert]s until the user has seen them. */
@Singleton
class IntegrityAlerts @Inject constructor() {
    private val _alerts = MutableStateFlow<List<IntegrityAlert>>(emptyList())
    val alerts: StateFlow<List<IntegrityAlert>> = _alerts.asStateFlow()

    fun report(alert: IntegrityAlert) = _alerts.update { current ->
        when (alert) {
            is IntegrityAlert.Connectors -> merge(current, alert.ids, { it.ids }, IntegrityAlert::Connectors)
            is IntegrityAlert.Skills -> merge(current, alert.names, { it.names }, IntegrityAlert::Skills)
            is IntegrityAlert.Helpers -> merge(current, alert.names, { it.names }, IntegrityAlert::Helpers)
            is IntegrityAlert.Persona -> merge(current, alert.files, { it.files }, IntegrityAlert::Persona)
            else -> if (alert in current) current else current + alert
        }
    }

    fun dismiss() {
        _alerts.value = emptyList()
    }

    /** One alert of type [T], last, naming everything reported so far. */
    private inline fun <reified T : IntegrityAlert> merge(
        current: List<IntegrityAlert>,
        added: List<String>,
        names: (T) -> List<String>,
        make: (List<String>) -> T,
    ): List<IntegrityAlert> =
        current.filterNot { it is T } + make((current.filterIsInstance<T>().flatMap(names) + added).distinct().sorted())
}

/**
 * The settings DataStore with the permission settings sealed ([PolicySeal]).
 *
 * Reads: settings whose seal fails come out [PolicySeal.restricted], the user is told through
 * [alerts], and the restricted settings are written back (sealed) in [scope]. Settings from a
 * version without seals are trusted once when the key is new, and sealed.
 *
 * Writes: the stored settings are checked first, so an update never seals permissions it didn't
 * check; the result is always sealed. Callers need nothing special: every update reseals.
 */
class SealedSettingsStore(
    private val inner: DataStore<AppSettings>,
    private val key: IntegrityKey,
    private val alerts: IntegrityAlerts,
    private val scope: CoroutineScope,
    /** Seals provider addresses, proxies, certificates and SSH machines ([EndpointSeal]); null leaves them unsealed. */
    private val endpointKey: IntegrityKey? = null,
) : DataStore<AppSettings> {
    private val repairing = AtomicBoolean(false)

    /** The last settings that checked out, so unchanged settings aren't checked against the Keystore again. */
    @Volatile private var lastTrusted: AppSettings? = null

    /** Once this process has written an endpoint seal, an empty one is never a first use again. */
    @Volatile private var endpointsSealed = false

    override val data: Flow<AppSettings> = inner.data.map { stored ->
        val checked = check(stored)
        val trusted = checked.settings
        // Unknown (the Keystore didn't answer): used restricted for now, but nothing is written back or reported.
        if (checked.known) {
            if (trusted !== stored || (stored.policySeal.isEmpty() && !PolicySeal.isDefault(stored)) || endpointsUnsealed(stored)) repair()
        }
        trusted
    }

    override suspend fun updateData(transform: suspend (t: AppSettings) -> AppSettings): AppSettings =
        inner.updateData { stored ->
            val checked = check(stored)
            if (checked.known) {
                val next = transform(checked.settings)
                // The key stopped answering between the check and the seal: as if it hadn't answered at all.
                try {
                    seal(next)
                } catch (_: IntegrityKeyUnavailableException) {
                    keepSeals(next, stored)
                }
            } else {
                keepSeals(transform(stored), stored)
            }
        }

    private fun endpointsUnsealed(s: AppSettings) = endpointKey != null && s.endpointSeal.isEmpty() && !EndpointSeal.isDefault(s)

    /** Settings as checked: [settings] to use, and whether both checks reached a verdict ([SealCheck.UNAVAILABLE] didn't). */
    private class Checked(val settings: AppSettings, val known: Boolean)

    /** [stored] if its permissions and endpoints check out, else the restricted version (and an alert, when it's known). */
    private fun check(stored: AppSettings): Checked {
        if (stored == lastTrusted) return Checked(stored, known = true)
        val verdict = PolicySeal.check(stored, key)
        val policies = when (verdict) {
            SealCheck.DEFAULTS, SealCheck.VALID, SealCheck.FIRST_USE -> stored
            // Sealed before the Telegram chat id was: drop what the old seal didn't cover; [data] reseals it.
            SealCheck.LEGACY -> PolicySeal.migrated(stored, System.currentTimeMillis())
            SealCheck.TAMPERED -> {
                alerts.report(IntegrityAlert.ToolPermissions)
                if (stored.projectRules.values.any { it.isNotEmpty() }) alerts.report(IntegrityAlert.Rules)
                PolicySeal.restricted(stored)
            }
            SealCheck.UNAVAILABLE -> PolicySeal.restricted(stored)
        }
        val checked = endpoints(policies, stored, policyKnown = verdict != SealCheck.UNAVAILABLE)
        // Only settings that checked out are remembered as trusted, so unchanged ones aren't checked again.
        if (checked.known && verdict != SealCheck.TAMPERED && checked.settings === policies) lastTrusted = policies
        return checked
    }

    /** [s] (checked against [stored]'s endpoint seal), or with its endpoints restricted when they fail or can't be checked. */
    private fun endpoints(s: AppSettings, stored: AppSettings, policyKnown: Boolean): Checked {
        val k = endpointKey ?: return Checked(s, policyKnown)
        return when (EndpointSeal.check(stored, k, firstUseAllowed = !endpointsSealed)) {
            SealCheck.DEFAULTS, SealCheck.VALID, SealCheck.FIRST_USE -> Checked(s, policyKnown)
            // Sealed before the SSH machines' alias and login method were (#709): used as they are, and, being a new
            // copy, written back by [data] with a seal in the new format, so no host key is asked for again.
            SealCheck.LEGACY -> Checked(s.copy(), policyKnown)
            SealCheck.TAMPERED -> {
                alerts.report(IntegrityAlert.Endpoints)
                Checked(EndpointSeal.restricted(s), policyKnown)
            }
            SealCheck.UNAVAILABLE -> Checked(EndpointSeal.restricted(s).copy(endpointsUnchecked = true), known = false)
        }
    }

    /**
     * An update while the Keystore can't be used ([SealCheck.UNAVAILABLE]): [next] is written with [stored]'s seals,
     * never new ones, so nothing unchecked is ever sealed, and nothing is reset, while the sealed parts are unchanged.
     * An update that changes permissions or endpoints can't be sealed: it is saved with that part restricted and the
     * user is told, as when sealing fails ([sealPolicies]). It isn't refused: an exception here reached callers that
     * don't expect one (the settings screens and the Telegram remote service crashed, Telegram's start stopped).
     */
    private fun keepSeals(next: AppSettings, stored: AppSettings): AppSettings {
        val policiesSame = PolicySeal.isDefault(next) || PolicySeal.payload(next).contentEquals(PolicySeal.payload(stored))
        val endpointsSame = endpointKey == null || EndpointSeal.isDefault(next) ||
            EndpointSeal.payload(next).contentEquals(EndpointSeal.payload(stored))
        val policies = if (policiesSame) next.copy(policySeal = if (PolicySeal.isDefault(next)) "" else stored.policySeal) else restrictedPolicies(next)
        return when {
            endpointKey == null -> policies
            endpointsSame -> policies.copy(endpointSeal = if (EndpointSeal.isDefault(policies)) "" else stored.endpointSeal)
            else -> restrictedEndpoints(policies)
        }
    }

    private fun seal(s: AppSettings): AppSettings = sealEndpoints(sealPolicies(s)).also { lastTrusted = it }

    private fun sealPolicies(s: AppSettings): AppSettings {
        if (PolicySeal.isDefault(s)) return s.copy(policySeal = "")
        return try {
            PolicySeal.sealed(s, key)
        } catch (e: IntegrityKeyUnavailableException) {
            // Not a broken key: the update keeps the stored seal or waits (updateData); nothing is reset.
            throw e
        } catch (_: Exception) {
            // The Keystore can't be used: other settings still save, permissions stay restricted.
            restrictedPolicies(s)
        }
    }

    /** [s] with its permissions restricted, and the user told: what can't be sealed is never used as it is. */
    private fun restrictedPolicies(s: AppSettings): AppSettings {
        alerts.report(IntegrityAlert.ToolPermissions)
        if (s.projectRules.values.any { it.isNotEmpty() }) alerts.report(IntegrityAlert.Rules)
        return PolicySeal.restricted(s)
    }

    /** [s] with its endpoints restricted, and the user told. */
    private fun restrictedEndpoints(s: AppSettings): AppSettings {
        alerts.report(IntegrityAlert.Endpoints)
        return EndpointSeal.restricted(s)
    }

    private fun sealEndpoints(s: AppSettings): AppSettings {
        val k = endpointKey ?: return s
        return try {
            EndpointSeal.sealed(s, k).also { if (it.endpointSeal.isNotEmpty()) endpointsSealed = true }
        } catch (e: IntegrityKeyUnavailableException) {
            throw e
        } catch (_: Exception) {
            restrictedEndpoints(s)
        }
    }

    /** Writes the checked (restricted or first-use) settings back, sealed; once at a time. */
    private fun repair() {
        if (!repairing.compareAndSet(false, true)) return
        scope.launch {
            try {
                runCatching { updateData { it } }
            } finally {
                repairing.set(false)
            }
        }
    }
}

/**
 * Seals a settings file that isn't open in a DataStore: a restored backup's, staged for the next
 * start (docs/design/backup.md). The user chose to restore it, so its permissions are taken as
 * theirs and sealed with this phone's key; the backup's own seal, made with another key, would fail.
 */
suspend fun resealSettingsFile(file: java.io.File, key: IntegrityKey, endpointKey: IntegrityKey? = null) {
    if (!file.isFile) return
    val format = JsonSerializer(AppSettings.serializer(), AppSettings())
    val restored = file.inputStream().use { format.readFrom(it) }
    val policies = if (PolicySeal.isDefault(restored)) restored.copy(policySeal = "") else PolicySeal.sealed(restored, key)
    val sealed = endpointKey?.let { EndpointSeal.sealed(policies, it) } ?: policies
    val tmp = java.io.File(file.path + ".tmp")
    java.io.FileOutputStream(tmp).use { out ->
        format.writeTo(sealed, out)
        out.fd.sync()
    }
    check(tmp.renameTo(file)) { "Could not seal the restored settings" }
}

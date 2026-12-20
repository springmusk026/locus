package dev.locus.feature.settings

import android.content.res.Resources
import dev.locus.core.data.auth.KeyCheck
import dev.locus.core.designsystem.Tone
import dev.locus.core.llm.LlmException
import dev.locus.core.model.ApiFormat
import dev.locus.core.model.ProviderConfig
import kotlinx.coroutines.CancellationException
import java.io.IOException

/**
 * What saving a provider in Settings → Models found when it checked the provider (#553), with no paid request:
 * the provider's model list, and OpenRouter's key endpoint ([dev.locus.core.data.auth.ProviderAccess.checkKey]). Claude on
 * Bedrock and Vertex can't be checked that way, and says so ([NotChecked]).
 */
sealed interface ProviderCheck {
    /** Nothing to check: a model on this phone. */
    data object Saved : ProviderCheck

    /** The provider answered with its model list. */
    data class Works(val models: Int) : ProviderCheck

    /** Saved, but not checked: Claude on Bedrock or Vertex has no free check (#676); Test connection checks it. */
    data object NotChecked : ProviderCheck

    /** The provider turned the key (or the sign-in) down: 401 or 403. */
    data object KeyRejected : ProviderCheck

    /** The provider couldn't be reached: no connection, or nothing answers at the address. */
    data object Unreachable : ProviderCheck

    /** Any other answer, such as a 404 from an address with no model list, or a server error. */
    data class Failed(val status: Int?) : ProviderCheck

    /** True when the message is a problem, shown in the critical tone. */
    val problem: Boolean get() = this is KeyRejected || this is Unreachable || this is Failed

    /** The message's tone: critical for a problem, caution for a provider saved without a check, else neutral. */
    val tone: Tone get() = when {
        problem -> Tone.Critical
        this is NotChecked -> Tone.Caution
        else -> Tone.Neutral
    }

    companion object {
        /** Whether saving [config] is checked at all: a phone model has nothing to ask. */
        fun checks(config: ProviderConfig): Boolean = config.format != ApiFormat.ON_DEVICE

        /** What [check] found, when it didn't throw. */
        fun of(check: KeyCheck): ProviderCheck = when (check) {
            is KeyCheck.Listed -> Works(check.models)
            KeyCheck.NotChecked -> NotChecked
        }

        /** [error] from the check, as a [ProviderCheck]. Cancellation isn't a result: it's rethrown. */
        fun of(error: Throwable): ProviderCheck = when {
            error is CancellationException -> throw error
            error is LlmException && error.httpStatus in REJECTED -> KeyRejected
            error is LlmException && error.httpStatus != null -> Failed(error.httpStatus)
            error.isNetwork() -> Unreachable
            else -> Failed(null)
        }

        private fun Throwable.isNetwork(): Boolean =
            generateSequence(this) { it.cause }.take(MAX_CAUSES).any { it is IOException || it is java.nio.channels.UnresolvedAddressException || it.javaClass.name.endsWith("TimeoutException") }

        private const val MAX_CAUSES = 8

        /** Unauthorized and Forbidden: the key, or the sign-in, was turned down. */
        private val REJECTED = setOf(401, 403)
    }
}

/** A provider saved from Settings → Models, named as saved, and how its check went. */
data class ProviderSaved(val name: String, val check: ProviderCheck)

/** How long a check may take before the provider counts as unreachable. */
internal const val PROVIDER_CHECK_TIMEOUT_MS = 15_000L

/** The message after saving [name], in the app's language. */
internal fun ProviderCheck.message(resources: Resources, name: String): String = when (this) {
    ProviderCheck.Saved -> resources.getString(R.string.settings_models_saved, name)
    is ProviderCheck.Works -> resources.getQuantityString(R.plurals.settings_models_saved_works, models, name, models)
    ProviderCheck.NotChecked -> resources.getString(R.string.settings_models_saved_not_checked, name)
    ProviderCheck.KeyRejected -> resources.getString(R.string.settings_models_saved_rejected, name)
    ProviderCheck.Unreachable -> resources.getString(R.string.settings_models_saved_unreachable, name)
    is ProviderCheck.Failed -> if (status != null) {
        resources.getString(R.string.settings_models_saved_failed_status, name, status)
    } else {
        resources.getString(R.string.settings_models_saved_failed, name)
    }
}

/**
 * What Remove says will happen to provider [config] (#553): only a provider with a saved key loses one, a ChatGPT
 * provider signs out, and the last provider leaves no default for chats to switch to.
 */
internal fun removeProviderMessage(signsIn: Boolean, hasKey: Boolean, last: Boolean): Int = when {
    signsIn && last -> R.string.settings_models_remove_message_chatgpt_last
    signsIn -> R.string.settings_models_remove_message_chatgpt
    hasKey && last -> R.string.settings_models_remove_message_key_last
    hasKey -> R.string.settings_models_remove_message_key
    last -> R.string.settings_models_remove_message_last
    else -> R.string.settings_models_remove_message_keyless
}

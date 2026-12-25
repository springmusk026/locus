package dev.locus.core.designsystem

import androidx.activity.compose.LocalActivity
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStoreOwner

/**
 * The one rule for secrets typed into a form (#554): an API key, password, token or private key survives a
 * rotation, a fold or a theme change, but never goes into saved instance state, which Android hands to the system
 * and may write to disk. So it lives in memory beside the screen (the activity's view-model store) rather than in
 * `rememberSaveable`; when the process dies, it's gone, and the form asks for it again.
 */
internal class TypedSecrets : ViewModel() {
    val values = mutableStateMapOf<String, String>()

    /** Whole drafts that hold typed secrets ([rememberTypedDraft]). */
    val drafts = HashMap<String, Any>()
}

/**
 * A secret field's text under [key] (unique per form and field, e.g. `"provider-key:<id>"`), starting from
 * [initial]. Kept across configuration changes only; cleared when the form leaves for good.
 */
@Composable
fun rememberTypedSecret(key: String, initial: String = ""): MutableState<String> {
    val holder = typedSecrets() ?: return remember(key) { mutableStateOf(initial) }
    // Nothing is written until something is typed: [SecretState] reads [initial] until then.
    ForgetWhenLeft(holder, key) { holder.values.remove(key) }
    return remember(holder, key) { SecretState(holder, key, initial) }
}

/**
 * A form's draft object under [key], kept as [rememberTypedSecret] keeps a field: for a draft with secrets among its
 * values (extra header values, a proxy's password), which can't go into saved state either.
 */
@Composable
fun <T : Any> rememberTypedDraft(key: String, create: () -> T): T {
    val holder = typedSecrets() ?: return remember(key) { create() }
    ForgetWhenLeft(holder, key) { holder.drafts.remove(key) }
    // A key names one form, so what's under it is always that form's draft.
    @Suppress("UNCHECKED_CAST")
    return remember(holder, key) { holder.drafts.getOrPut(key, create) as T }
}

/**
 * The activity's store: kept across a configuration change. Null in previews and renders with no activity, or one not
 * created yet (no store to ask): then a field is an ordinary remembered one.
 */
@Composable
private fun typedSecrets(): TypedSecrets? {
    val owner = LocalActivity.current as? ViewModelStoreOwner
    return remember(owner) { owner?.let { runCatching { ViewModelProvider(it)[TypedSecrets::class.java] }.getOrNull() } }
}

/** Runs [forget] when the form is left for good (closed, saved, navigated away) rather than recreated or set aside by the app lock. */
@Composable
private fun ForgetWhenLeft(holder: TypedSecrets, key: String, forget: () -> Unit) {
    val activity = LocalActivity.current
    val parked = LocalContentParked.current
    val current by rememberUpdatedState(forget)
    DisposableEffect(holder, key) {
        val mine = current
        onDispose { if (activity?.isChangingConfigurations != true && !parked()) mine() }
    }
}

private class SecretState(private val holder: TypedSecrets, private val key: String, private val initial: String) : MutableState<String> {
    override var value: String
        get() = holder.values[key] ?: initial
        set(v) { holder.values[key] = v }

    override fun component1(): String = value
    override fun component2(): (String) -> Unit = { value = it }
}

/**
 * True while a gate takes its content out of composition to bring it back as it was: the app lock keeps the
 * screen's saved state while locked and restores it on unlock ([ParkableContent]). A secret field that leaves then
 * isn't leaving for good, so [rememberTypedSecret] keeps what was typed, as `rememberSaveable` did for it.
 */
// Set only by ParkableContent, around the app lock gate's content.
@Suppress("CompositionLocalAllowlist")
private val LocalContentParked = staticCompositionLocalOf<() -> Boolean> { { false } }

/** [content], told that it is only set aside, not closed, whenever [parked] is true ([LocalContentParked]). */
@Composable
fun ParkableContent(parked: () -> Boolean, content: @Composable () -> Unit) {
    androidx.compose.runtime.CompositionLocalProvider(LocalContentParked provides parked, content = content)
}

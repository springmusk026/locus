package dev.locus.core.designsystem

import androidx.activity.compose.LocalActivity
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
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
}

/**
 * A secret field's text under [key] (unique per form and field, e.g. `"provider-key:<id>"`), starting from
 * [initial]. Kept across configuration changes only; cleared when the form leaves for good.
 */
@Composable
fun rememberTypedSecret(key: String, initial: String = ""): MutableState<String> {
    val activity = LocalActivity.current
    // The activity's store: kept across a configuration change. Previews and renders with no activity, or one not
    // created yet (no store to ask): an ordinary remembered field.
    val owner = activity as? ViewModelStoreOwner
    val holder = remember(owner) { owner?.let { runCatching { ViewModelProvider(it)[TypedSecrets::class.java] }.getOrNull() } }
        ?: return remember(key) { mutableStateOf(initial) }
    DisposableEffect(holder, key) {
        // Nothing is written until something is typed: [SecretState] reads [initial] until then.
        // Left for good (closed, saved, navigated away) rather than recreated: forget it.
        onDispose { if (activity?.isChangingConfigurations != true) holder.values.remove(key) }
    }
    return remember(holder, key) { SecretState(holder, key, initial) }
}

private class SecretState(private val holder: TypedSecrets, private val key: String, private val initial: String) : MutableState<String> {
    override var value: String
        get() = holder.values[key] ?: initial
        set(v) { holder.values[key] = v }

    override fun component1(): String = value
    override fun component2(): (String) -> Unit = { value = it }
}

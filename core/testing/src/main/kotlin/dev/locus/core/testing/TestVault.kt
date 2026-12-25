package dev.locus.core.testing

import dev.locus.core.datastore.VaultAccess
import dev.locus.core.datastore.VaultState
import kotlinx.coroutines.flow.MutableStateFlow

/** A vault key a test opens and closes: closed, reads and writes of saved keys throw, as before the first unlock. */
class TestVault(open: Boolean = false) : VaultAccess {
    override val state = MutableStateFlow(stateOf(open))

    fun setOpen(open: Boolean) {
        state.value = stateOf(open)
    }

    override fun ensureOpen(): VaultState = state.value
    override fun reset(): VaultState = state.value

    private fun stateOf(open: Boolean): VaultState = if (open) VaultState.Ready else VaultState.Locked
}

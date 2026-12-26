package dev.locus

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dev.locus.core.data.fix.FixOpened
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * The chat a "Fix with …" tap is making, for the activity's life: a rotation meanwhile neither stops the work nor
 * loses the chat, which the screen showing then opens.
 */
internal class FixOpening : ViewModel() {
    /** What came of a tap: the chat, or null when it couldn't be made. */
    class Done(val opened: FixOpened?)

    private val _done = MutableStateFlow<Done?>(null)
    val done: StateFlow<Done?> = _done.asStateFlow()
    private var opening = false

    /** Makes the chat with [work]; nothing while one is being made or waits to be opened. */
    fun open(work: suspend () -> FixOpened) {
        if (opening) return
        opening = true
        viewModelScope.launch {
            _done.value = try {
                Done(work())
            } catch (e: CancellationException) {
                throw e
            } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
                android.util.Log.w("FixWithAgent", "no chat to fix it in", e)
                Done(null)
            }
        }
    }

    /** The screen has opened it, or said that it failed. */
    fun shown() {
        _done.value = null
        opening = false
    }
}

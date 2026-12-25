package dev.locus

import androidx.annotation.StringRes
import dev.locus.core.data.repository.ChatDrafts
import dev.locus.core.designsystem.UiText
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Why a share or a new chat opened nothing, for the screen to say until it's dismissed. */
class NotOpened {
    private val _why = MutableStateFlow<UiText?>(null)
    val why: StateFlow<UiText?> = _why.asStateFlow()

    fun say(@StringRes reason: Int) {
        _why.value = UiText.Res(reason)
    }

    fun dismiss() {
        _why.value = null
    }

    /** What [work] opens; null, with a general [why], when it fails. */
    internal suspend fun <T> unlessOpened(work: suspend () -> T): T? = try {
        work()
    } catch (e: CancellationException) {
        throw e
    } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
        android.util.Log.w("NotOpened", "nothing to open", e)
        say(R.string.app_chat_not_opened)
        null
    }
}

/**
 * Puts [draft] in [chatId]'s box after what the user left there unsent, and gives the whole text. It's saved at once, so
 * another share handled before the chat shows goes after this one.
 */
internal fun ChatDrafts.append(chatId: String, draft: String): String {
    val waiting = get(chatId).orEmpty().trimEnd()
    val all = if (waiting.isEmpty()) draft else "$waiting\n\n$draft"
    set(chatId, all)
    return all
}

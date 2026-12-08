package dev.locus.core.data.agent

import android.content.Intent
import android.net.Uri
import android.os.Build
import androidx.core.net.toUri
import java.net.URLDecoder
import java.net.URLEncoder

/**
 * What tells one notification's button apart from another's. A PendingIntent is matched on its intent's action,
 * data and component, not its extras, and the request codes in [AgentService] are hashes that can collide
 * (`"Aa"` and `"BB"` hash alike). With the same intent, two notifications would share one PendingIntent and
 * the newer extras replace the older: Allow on one call would answer another. The call or chat id goes into
 * the data. A mutable PendingIntent (the question's Reply) can't have its data changed by whoever sends it
 * without FILL_IN_DATA, so [QuestionIntents] reads the question from there (#371).
 */
internal object NotificationIntents {
    /** The data of an intent for [kind] and [parts] (a call id, an option). Each part is escaped, so two different sets never read alike. */
    fun uri(kind: String, vararg parts: String): String =
        "locus-notification://$kind/" + parts.joinToString("/") { URLEncoder.encode(it, "UTF-8") }

    fun data(kind: String, vararg parts: String): Uri = uri(kind, *parts).toUri()

    /** The parts of [uri] if it is a [kind] uri made by [uri], else null. */
    fun parts(uri: String?, kind: String): List<String>? {
        val prefix = "locus-notification://$kind/"
        if (uri == null || !uri.startsWith(prefix)) return null
        return uri.removePrefix(prefix).split('/').map { URLDecoder.decode(it, "UTF-8") }
    }

    /**
     * [intent] made distinct for an activity PendingIntent: an identifier (Android 10+, ignored when the system
     * matches the intent to an activity), so the launcher intent keeps no data. Earlier versions keep the hash.
     */
    fun forActivity(intent: Intent, kind: String, id: String): Intent =
        if (Build.VERSION.SDK_INT >= 29) intent.setIdentifier(uri(kind, id)) else intent
}

/**
 * What a tap on the question notification answers (#371). The Reply action's PendingIntent must be mutable so
 * the system can add the typed text (RemoteInput), so anyone holding it (an app with notification access) can
 * add extras when it sends it. Only the intent's data, which [AgentService] sets and a sender can't replace
 * (Locus never grants FILL_IN_DATA; developer.android.com/reference/android/content/Intent#fillIn), names the
 * question and the option. From the delivered intent only the RemoteInput text is read, and only for Reply.
 * The question must still be open: [AgentRunner.answerQuestion] answers nothing else.
 */
internal object QuestionIntents {
    const val OPTION = "question"
    const val REPLY = "reply"

    sealed interface Answer {
        val callId: String

        data class Option(override val callId: String, val index: Int) : Answer

        data class Text(override val callId: String, val text: String) : Answer
    }

    /** [data] is the delivered intent's data string; [reply] the RemoteInput text, if any. */
    fun answer(data: String?, reply: String?): Answer? {
        val option = NotificationIntents.parts(data, OPTION)?.takeIf { it.size == 2 && it[0].isNotEmpty() }
        val index = option?.get(1)?.toIntOrNull()?.takeIf { it >= 0 }
        val replyTo = NotificationIntents.parts(data, REPLY)?.singleOrNull()?.takeIf { it.isNotEmpty() }
        return when {
            option != null && index != null -> Answer.Option(option[0], index)
            replyTo != null && reply != null -> Answer.Text(replyTo, reply)
            else -> null
        }
    }
}

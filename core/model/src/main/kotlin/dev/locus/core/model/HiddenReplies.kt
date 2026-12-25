package dev.locus.core.model

/** Replies hidden on this phone from the report sheet ([AppSettings.hiddenReplies]). */
object HiddenReplies {
    /** The most kept; the oldest goes first. A hidden reply is only a local preference, never a deletion. */
    const val MAX = 500

    fun key(conversationId: String, replyId: String): String = "$conversationId/$replyId"

    /** The chat of an entry [key] made. */
    fun chatOf(key: String): String = key.substringBefore('/')

    fun hide(list: List<String>, conversationId: String, replyId: String): List<String> =
        (list - key(conversationId, replyId) + key(conversationId, replyId)).takeLast(MAX)

    fun show(list: List<String>, conversationId: String, replyId: String): List<String> = list - key(conversationId, replyId)
}

/** The Linux install notice's version (docs/design/linux-setup.md, "Consent"). Raise it when its text changes. */
object LinuxConsent {
    const val VERSION = 1

    fun accepted(settings: AppSettings): Boolean = settings.linuxConsentVersion >= VERSION
}

package dev.locus.core.model

import kotlinx.serialization.Serializable

/**
 * What the user left out of one chat's context (docs/design/leave-out.md): [ids] are messages and replies by id, and a
 * tool call's result by [step]. Everything ever changed is in [touched], included again or not, and [at] is when the
 * chat's last message was written at the latest change: replies up to then were written after other words than those
 * sent now, so reasoning signed against those can't go back.
 */
@Serializable
data class LeftOutMessages(val ids: Set<String> = emptySet(), val touched: Set<String> = emptySet(), val at: Long = 0) {
    /** With [key] left out ([out]) or included again, in a chat whose last message was written at [lastAt]. */
    fun with(key: String, out: Boolean, lastAt: Long): LeftOutMessages =
        if (out == (key in ids)) this else LeftOutMessages(if (out) ids + key else ids - key, touched + key, lastAt)

    /** The same for a copy of the chat, whose messages have the ids [copies] gives; what wasn't copied is dropped. */
    fun copied(copies: Map<String, String>): LeftOutMessages = LeftOutMessages(ids.copied(copies), touched.copied(copies), at)

    private fun Set<String>.copied(copies: Map<String, String>): Set<String> = mapNotNullTo(LinkedHashSet()) { key ->
        copies[messageOf(key)]?.let { it + key.removePrefix(messageOf(key)) }
    }

    companion object {
        private const val SEPARATOR = ':'

        /** The key of the result of [callId], called in the reply [messageId]: a call's id is unique only within its reply ([ToolPairs]). */
        fun step(messageId: String, callId: String): String = "$messageId$SEPARATOR$callId"

        /** The message [key] is, or whose call's result it is. */
        fun messageOf(key: String): String = key.substringBefore(SEPARATOR)
    }
}

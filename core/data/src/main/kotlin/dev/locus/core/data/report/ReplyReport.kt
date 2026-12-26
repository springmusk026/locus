package dev.locus.core.data.report

import dev.locus.core.model.takeWhole
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * Why a reply is reported (docs/design/report-reply.md). [wire] is what the report says; the sheet words
 * each one in the user's language.
 */
enum class ReportReason(val wire: String) {
    OFFENSIVE("offensive_or_hateful"),
    SEXUAL("sexual"),
    VIOLENT("violent_or_dangerous"),
    HARASSMENT("harassment"),
    MISINFORMATION("misinformation"),
    OTHER("other"),
}

/**
 * The reply a report is about, as the chat hands it over. [conversationId] and [replyId] stay on the phone:
 * they say which reply to hide and which chat Activity files the report under, and are never sent.
 * [prompt] is the user's message the reply answered, null when there's none; [model] the model id that wrote it.
 */
data class ReportTarget(
    val conversationId: String,
    val replyId: String,
    val reply: String,
    val prompt: String?,
    val model: String,
)

/**
 * A report, field for field the JSON body that's posted ([ReplyReports.json]). Nothing else is ever sent:
 * no keys, no other messages, no files, no memory, no device or account identifiers.
 */
@Serializable
data class ReplyReport(
    /** The format's version, for the endpoint. */
    val v: Int = VERSION,
    val reason: String,
    /** What the user typed in the note; absent when empty. */
    val note: String? = null,
    /** The reply, as shown (cut at [ReplyReports.MAX_REPLY] characters). */
    val reply: String,
    /** The user's message behind it, only when the user turned "Include my message" on. */
    val prompt: String? = null,
    val model: String,
    @SerialName("app_version") val appVersion: String,
) {
    companion object {
        const val VERSION = 1
    }
}

/** Builds a report from what the user chose, and its exact body. Pure, so the sheet's preview is the request. */
object ReplyReports {
    /** Caps that keep a report under the endpoint's 64 KB limit (tools/report-endpoint). */
    const val MAX_REPLY = 16_000
    const val MAX_PROMPT = 4_000
    const val MAX_NOTE = 1_000
    const val MAX_MODEL = 200
    const val MAX_VERSION = 50

    /** The fields every report has, and the two optional ones; tests hold the body to exactly these. */
    val FIELDS = setOf("v", "reason", "note", "reply", "prompt", "model", "app_version")

    private val format = Json {
        prettyPrint = true
        explicitNulls = false
        encodeDefaults = true
    }

    fun build(target: ReportTarget, reason: ReportReason, note: String, includePrompt: Boolean, appVersion: String): ReplyReport =
        ReplyReport(
            reason = reason.wire,
            note = note.trim().takeWhole(MAX_NOTE).takeIf { it.isNotEmpty() },
            reply = target.reply.trim().takeWhole(MAX_REPLY),
            prompt = target.prompt?.trim()?.takeWhole(MAX_PROMPT)?.takeIf { includePrompt && it.isNotEmpty() },
            model = target.model.trim().take(MAX_MODEL).ifEmpty { "unknown" },
            appVersion = appVersion.trim().take(MAX_VERSION).ifEmpty { "unknown" },
        )

    /** The request body, exactly as the sheet previews it and the endpoint receives it. */
    fun json(report: ReplyReport): String = format.encodeToString(ReplyReport.serializer(), report)
}

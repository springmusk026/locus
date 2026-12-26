package dev.locus.core.data.acp

import dev.locus.core.data.acp.AcpConnection.Companion.obj
import dev.locus.core.data.acp.AcpConnection.Companion.str
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import kotlin.time.Duration

// The session methods beyond v1's core (sessionCapabilities, configOptions), beside [AcpClient]'s own.

/**
 * `systemPrompt` of session/new, load and resume (sessionCapabilities.systemPrompt, protocol/v1/session-setup): [told] after
 * the agent's own prompt. Always "append", never "override"; nothing at all for no text, as the spec wants.
 */
internal fun JsonObjectBuilder.putTold(told: String?) {
    if (told.isNullOrBlank()) return
    putJsonObject("systemPrompt") {
        put("mode", "append")
        putJsonArray("content") {
            addJsonObject {
                put("type", "text")
                put("text", told)
            }
        }
    }
}

/** `session/resume` (sessionCapabilities.resume): the session goes on without the agent replaying it. */
suspend fun AcpClient.resumeSession(sessionId: String, cwd: String, timeout: Duration? = null, told: String? = null): AcpSessionStart {
    val result = connection.request(
        "session/resume",
        buildJsonObject {
            put("sessionId", sessionId)
            put("cwd", cwd)
            put("mcpServers", JsonArray(emptyList()))
            putTold(told)
        },
        timeout,
    )
    return AcpSessionStart.of(sessionId, result.obj())
}

/** `session/list` (sessionCapabilities.list): the agent's sessions in [cwd], a page at a time. */
suspend fun AcpClient.listSessions(cwd: String, cursor: String? = null, timeout: Duration? = null): AcpSessionPage {
    val result = connection.request(
        "session/list",
        buildJsonObject {
            put("cwd", cwd)
            cursor?.let { put("cursor", it) }
        },
        timeout,
    ).obj()
    return AcpSessionPage(AcpSessionInfo.parseAll(result?.get("sessions")), result?.get("nextCursor").str())
}

/**
 * `session/set_title` (sessionCapabilities.title, https://agentclientprotocol.com/protocol/v1/session-titles): renames
 * session [sessionId]; returns the title the agent stored, which it may have normalised (the client shows that one).
 */
suspend fun AcpClient.setTitle(sessionId: String, title: String, timeout: Duration? = null): String {
    val result = connection.request(
        "session/set_title",
        buildJsonObject {
            put("sessionId", sessionId)
            put("title", title)
        },
        timeout,
    ).obj()
    return result?.get("title").str() ?: title
}

/**
 * `session/close` (sessionCapabilities.close, protocol/v1/session-setup "Closing active sessions"): the agent cancels the
 * session's work and frees it. Closing is idempotent: -32002 (no such active session) counts as closed.
 */
suspend fun AcpClient.closeSession(sessionId: String, timeout: Duration? = null) = forgiveUnknownSession {
    connection.request("session/close", buildJsonObject { put("sessionId", sessionId) }, timeout)
}

/**
 * `session/delete` (sessionCapabilities.delete, protocol/v1/session-delete): the session leaves the agent's session/list.
 * A session already gone (-32002) counts as deleted, as the spec says.
 */
suspend fun AcpClient.deleteSession(sessionId: String, timeout: Duration? = null) = forgiveUnknownSession {
    connection.request("session/delete", buildJsonObject { put("sessionId", sessionId) }, timeout)
}

/** Runs [block]; an agent's -32002 ("resource not found": the session isn't there) is success. */
private suspend fun forgiveUnknownSession(block: suspend () -> Unit) {
    try {
        block()
    } catch (e: AcpException) {
        if (e.code != AcpException.RESOURCE_NOT_FOUND) throw e
    }
}

/**
 * `session/set_config_option`; returns the options as they stand after it (the agent may change others, e.g. the
 * effort levels a model has). A [legacy][AcpConfigOption.legacy] model option goes through `session/set_model`.
 */
suspend fun AcpClient.setConfigOption(sessionId: String, option: AcpConfigOption, value: String): List<AcpConfigOption>? {
    if (option.legacy) {
        connection.request(
            "session/set_model",
            buildJsonObject {
                put("sessionId", sessionId)
                put("modelId", value)
            },
        )
        return null
    }
    val result = connection.request(
        "session/set_config_option",
        buildJsonObject {
            put("sessionId", sessionId)
            put("configId", option.id)
            if (option.boolean) {
                put("type", "boolean")
                put("value", value.toBooleanStrict())
            } else {
                put("value", value)
            }
        },
    ).obj()
    return result?.get("configOptions")?.let { AcpConfigOption.parseAll(it) }
}

/**
 * Picks session [sessionId] up again in [cwd]: session/load when [load] (its replay comes as updates first), else
 * session/resume; timed for chat [chatId]'s timing lines. [told]: as for a new session.
 */
internal suspend fun AcpClient.reopen(chatId: String, sessionId: String, cwd: String, load: Boolean, timeout: Duration?, told: String? = null): AcpSessionStart =
    AcpTimings.time(chatId, if (load) "session/load" else "session/resume") { if (load) loadSession(sessionId, cwd, timeout, told) else resumeSession(sessionId, cwd, timeout, told) }

/**
 * Whether picking a session up again uses session/load: when the agent has it, and either the replay is wanted
 * ([replay]: there's no transcript here yet, or what a turn cut by a drop missed) or it can't resume.
 */
internal fun AcpAgentInfo?.loads(replay: Boolean): Boolean = this?.loadSession == true && (replay || !resumeSession)

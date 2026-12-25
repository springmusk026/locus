package dev.locus.core.data.acp

import dev.locus.core.data.acp.AcpConnection.Companion.bool
import dev.locus.core.data.acp.AcpConnection.Companion.obj
import dev.locus.core.data.acp.AcpConnection.Companion.str
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/*
 * Steering: a message that joins the running turn instead of waiting for it to end. ACP v1 has no such method (the
 * standard proposal, agent-client-protocol PR #1261, was closed), so two vendor extensions are spoken:
 *
 * - `_session/steering` (codex-acp docs/steering.md; claude-agent-acp src/v1/steering.ts), advertised in initialize as
 *   `_meta.steering.supported`: `{sessionId, prompt: ContentBlock[], _meta.steering.idleBehavior: "promptRequired"}`
 *   answers `{outcome: injected | startedNewTurn | promptRequired | failed}`. The idle behaviour keeps an idle steer from
 *   starting a turn behind Locus's back.
 * - Kiro's `_session/steer` (kiro-cli 3.11): `{sessionId, message: string}` answers `{queued, messageId}`; then a
 *   session_info_update says `steering_injected` (read at its next step) or `steering_cleared` (the turn ended first).
 */

/** How the running agent takes a message mid-turn ([ExternalChatState.steering]). */
enum class ExternalSteering {
    /** It doesn't: Send now stops the turn and sends instead. */
    NONE,

    /** Kiro's `_session/steer`: text only. */
    KIRO,

    /** `_session/steering`, with files and pictures too. */
    STEERING,
    ;

    companion object {
        /** What [info]'s agent ([agentId]) offers: its own word first, then Kiro, which says nothing in initialize. */
        fun of(info: AcpAgentInfo?, agentId: String): ExternalSteering = when {
            info?.steering == true -> STEERING
            agentId == KIRO_ID -> KIRO
            else -> NONE
        }

        private const val KIRO_ID = "kiro"
    }
}

/** What the agent did with a steered message. */
sealed interface AcpSteerResult {
    /** It joined the running turn (or started one with it): it's the agent's now. */
    data object Injected : AcpSteerResult

    /** Kiro took it and reads it at its next step; [messageId] names it in steering_injected and steering_cleared. */
    data class Queued(val messageId: String?) : AcpSteerResult

    /** It wasn't taken (no turn running, a refusal, an error): it stays with the client. */
    data object NotTaken : AcpSteerResult

    /** The agent has no such method (-32601): don't ask again on this connection. */
    data object Unsupported : AcpSteerResult
}

/** Steers [text] (and [blocks], `_session/steering` only) into session [sessionId]'s running turn the way [kind] says. */
suspend fun AcpClient.steer(kind: ExternalSteering, sessionId: String, text: String, blocks: List<AcpPromptBlock>): AcpSteerResult = try {
    when (kind) {
        ExternalSteering.NONE -> AcpSteerResult.Unsupported
        ExternalSteering.KIRO -> {
            val result = connection.request(
                KIRO_STEER,
                buildJsonObject {
                    put("sessionId", sessionId)
                    put("message", worded(text))
                },
            ).obj()
            if (result?.get("queued").bool() == false) AcpSteerResult.NotTaken else AcpSteerResult.Queued(result?.get("messageId").str())
        }
        ExternalSteering.STEERING -> {
            val prompt = listOfNotNull(text.takeIf { it.isNotEmpty() }?.let { AcpPromptBlock.Text(it) }) + blocks
            val result = connection.request(
                STEERING,
                buildJsonObject {
                    put("sessionId", sessionId)
                    put("prompt", buildJsonArray { wordedIn(prompt).forEach { add(it.toJson()) } })
                    put("_meta", buildJsonObject { put("steering", buildJsonObject { put("idleBehavior", "promptRequired") }) })
                },
            ).obj()
            when (result?.get("outcome").str()) {
                // startedNewTurn only comes from an adapter that ignored promptRequired: the message was used either way.
                "injected", "startedNewTurn" -> AcpSteerResult.Injected
                else -> AcpSteerResult.NotTaken
            }
        }
    }
} catch (e: CancellationException) {
    throw e
} catch (e: AcpException) {
    if (e.code == AcpException.METHOD_NOT_FOUND) AcpSteerResult.Unsupported else AcpSteerResult.NotTaken
} catch (_: AcpClosedException) {
    AcpSteerResult.NotTaken
}

private const val KIRO_STEER = "_session/steer"
private const val STEERING = "_session/steering"

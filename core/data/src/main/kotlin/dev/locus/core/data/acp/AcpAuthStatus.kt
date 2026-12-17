package dev.locus.core.data.acp

import dev.locus.core.data.acp.AcpConnection.Companion.obj
import dev.locus.core.data.acp.AcpConnection.Companion.str
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlin.time.Duration

/*
 * Authentication status (protocol/v1/authentication, "Authentication status", stable since 2026-12-07): an agent that
 * advertises agentCapabilities.auth.status answers `auth/status` with whether a sign-in is needed, and sends
 * `auth/status_update` when that changes. Locus asks it right after initialize, before session/new, so an agent that
 * isn't signed in goes straight to the sign-in instead of failing or hanging on session/new.
 */

/** AuthStatusResponse's `state` (its `accounts` are for display, and Locus doesn't show them yet). */
data class AcpAuthStatus(val state: State) {
    /** AuthState. A value Locus doesn't know, including `_`-prefixed extensions, is [UNKNOWN], as the spec requires. */
    enum class State(val wire: String) {
        AUTHENTICATED("authenticated"),
        UNAUTHENTICATED("unauthenticated"),
        NOT_REQUIRED("not_required"),
        UNKNOWN("unknown"),
        ;

        companion object {
            fun of(wire: String?): State = entries.firstOrNull { it.wire == wire } ?: UNKNOWN
        }
    }

    companion object {
        /** The response or an `auth/status_update`'s params (the same fields); a missing state is [State.UNKNOWN]. */
        fun parse(element: JsonElement?): AcpAuthStatus = AcpAuthStatus(State.of(element.obj()?.get("state").str()))
    }
}

/** `auth/status` (no params). Only for an agent that advertises it ([AcpAgentInfo.authStatus]): "Clients MUST NOT call it" otherwise. */
suspend fun AcpClient.authStatus(timeout: Duration? = null): AcpAuthStatus =
    AcpAuthStatus.parse(connection.request("auth/status", JsonObject(emptyMap()), timeout))

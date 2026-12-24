package dev.locus.core.agent

import java.io.IOException
import java.net.SocketTimeoutException

/**
 * What a run says when its model stream broke with [e]: [AgentLoop.CONNECTION_DROPPED] and why, in words. The HTTP client
 * reports a server that just closed the connection as an exception with no message, whose class name isn't for reading,
 * and puts the request's address in a timeout's.
 */
internal fun droppedConnection(e: IOException): String {
    val why = when {
        e is SocketTimeoutException -> "the provider didn't answer in time"
        e.message.isNullOrBlank() -> "the provider closed it before the reply was complete"
        else -> e.message.orEmpty().substringBefore(" [url=")
    }
    return "${AgentLoop.CONNECTION_DROPPED}: $why"
}

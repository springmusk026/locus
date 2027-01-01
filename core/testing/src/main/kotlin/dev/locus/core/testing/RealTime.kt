package dev.locus.core.testing

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * Runs [block] with its time limits in real time. For work under a limit that hops to a real thread (a file tool's
 * `withContext(Dispatchers.IO)`) inside runTest: while that thread is busy the test scheduler has nothing else to do, so
 * virtual time jumps to the limit, and a scheduled run ends as "took too long" at random. [atMost] ends a hang.
 */
suspend fun <T> inRealTime(atMost: Duration = 30.seconds, block: suspend () -> T): T =
    withContext(Dispatchers.Default) { withTimeout(atMost) { block() } }

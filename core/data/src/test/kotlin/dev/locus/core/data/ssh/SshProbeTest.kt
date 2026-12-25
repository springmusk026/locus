package dev.locus.core.data.ssh

import dev.locus.core.agent.ToolException
import dev.locus.core.testing.TestGraph
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.Test
import java.net.InetAddress
import java.net.ServerSocket
import kotlin.concurrent.thread
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** What reading a machine's host key says when it fails. */
class SshProbeTest {
    @Test
    fun `a connection that breaks before the host key says what went wrong`() = runBlocking<Unit> {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
                // Says it speaks SSH, then sends a packet of an impossible length.
                thread(isDaemon = true) {
                    server.accept().use {
                        it.getOutputStream().apply { write("SSH-2.0-test\r\n".toByteArray() + ByteArray(64) { -1 }) }.flush()
                        while (it.getInputStream().read() >= 0) Unit
                    }
                }
                val e = assertFailsWith<ToolException> { TestGraph(scope).ssh.probeFingerprint("127.0.0.1", server.localPort) }
                assertTrue(e.message.orEmpty().startsWith("SSH error: ") && e.message.orEmpty().length > "SSH error: ".length, e.message)
            }
        } finally {
            scope.cancel()
        }
    }
}

package dev.locus.core.data.acp

import dev.locus.core.linux.PipedLife
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Runs an agent's install script ([ExternalAgentSpec.installScript]): [start] starts it, [stop] ends it and waits until it has. */
internal class InstallPrograms(private val start: suspend (String) -> Process, private val stop: suspend (Process) -> Unit) {
    /**
     * Runs [script] of [total] steps to its end, [update]ing the install as it goes; returns its exit code. Its reads
     * block, so a cancelled caller stops the program, which ends them (#533).
     */
    suspend fun run(script: String, total: Int, update: ((AgentInstall) -> AgentInstall) -> Unit): Int {
        val process = start(script)
        val log = InstallLog { line ->
            when {
                line.startsWith(ExternalAgentSpec.STEP_MARK) -> {
                    line.removePrefix(ExternalAgentSpec.STEP_MARK).trim().toIntOrNull()?.let { n -> update { it.copy(step = n.coerceIn(1, total)) } }
                    false
                }
                else -> !line.startsWith(ExternalAgentSpec.DONE_MARK)
            }
        }
        try {
            val code = PipedLife.readStoppable(stop = { stop(process) }) {
                runCatching { process.outputStream.close() }
                coroutineScope {
                    listOf(process.inputStream, process.errorStream).forEachIndexed { i, stream ->
                        launch { read(stream) { log.feed(i, it); update { a -> a.copy(log = log.text()) } } }
                    }
                }
                log.close()
                update { it.copy(log = log.text()) }
                process.waitFor()
            }
            update { it.copy(exitCode = code) }
            return code
        } finally {
            withContext(NonCancellable) { stop(process) }
        }
    }

    /** As it comes, not line by line: a progress line rewritten with \r shows its latest state ([InstallLog]). */
    private fun read(stream: java.io.InputStream, each: (String) -> Unit) = stream.reader(Charsets.UTF_8).use { reader ->
        val chunk = CharArray(BUFFER)
        while (true) {
            val n = reader.read(chunk)
            if (n < 0) break
            each(String(chunk, 0, n))
        }
    }

    private companion object {
        const val BUFFER = 4_096
    }
}

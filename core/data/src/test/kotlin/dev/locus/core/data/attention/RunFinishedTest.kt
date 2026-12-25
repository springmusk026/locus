package dev.locus.core.data.attention

import dev.locus.core.data.acp.AgentInstall
import dev.locus.core.data.acp.ExternalItem
import dev.locus.core.data.acp.ExternalProblem
import dev.locus.core.data.linux.LinuxOperation
import dev.locus.core.data.R
import dev.locus.core.data.linux.LinuxSetupState
import dev.locus.core.data.linux.PackageReinstallRun
import dev.locus.core.linux.EngineText
import dev.locus.core.ondevice.ModelState
import dev.locus.core.ondevice.gguf.GgufDownload
import dev.locus.core.ondevice.gguf.GgufDownloadState
import dev.locus.core.ondevice.gguf.GgufOffer
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** When "finished" and "failed" are said (docs/design/needs-you.md, "Finished"). */
class RunFinishedTest {
    @Test
    fun `a run says so only when the user started it, didn't stop it, and isn't looking at its chat`() {
        assertTrue(notifyRunEnd(userStarted = true, stopped = false, onScreen = false))
        assertFalse(notifyRunEnd(userStarted = false, stopped = false, onScreen = false))
        assertFalse(notifyRunEnd(userStarted = true, stopped = true, onScreen = false))
        assertFalse(notifyRunEnd(userStarted = true, stopped = false, onScreen = true))
    }

    private val working = TurnSnapshot(working = true, stopping = false, ready = false, signIn = false, problem = null, failed = null, queued = false, lastNotice = null, lastReply = null)
    private val ready = working.copy(working = false, ready = true, lastReply = "All tests pass.")

    @Test
    fun `an agent's turn ends done, failed or with its message unsent`() {
        assertEquals(RunEnd.DONE to "All tests pass.", agentTurnEnd(working, ready))
        assertEquals(RunEnd.FAILED to "Rate limited", agentTurnEnd(working, ready.copy(failed = "Rate limited")))
        assertEquals(RunEnd.FAILED to null, agentTurnEnd(working, working.copy(working = false, problem = ExternalProblem.Exited(1, ""))))
        // The agent couldn't start, so the message waiting for it never went.
        val waiting = working.copy(working = false, queued = true)
        assertEquals(RunEnd.NOT_SENT to null, agentTurnEnd(waiting, waiting.copy(queued = false, problem = ExternalProblem.Exited(127, ""))))
    }

    @Test
    fun `Stop, a sign-in, and anything that isn't an end say nothing`() {
        assertNull(agentTurnEnd(working.copy(stopping = true), ready))
        assertNull(agentTurnEnd(working, ready.copy(lastNotice = ExternalItem.Notice.Kind.STOPPED)))
        // A review command Locus kept back: nothing went to the agent.
        assertNull(agentTurnEnd(working, ready.copy(lastNotice = ExternalItem.Notice.Kind.REVIEW_NOT_SENT)))
        assertNull(agentTurnEnd(working, working.copy(working = false, signIn = true)))
        assertNull(agentTurnEnd(ready, ready))
        assertNull(agentTurnEnd(working, working))
    }

    @Test
    fun `an install, Linux and downloads say how they ended, not when cancelled`() {
        val running = AgentInstall("claude", 1, 3, "")
        assertEquals(RunEnd.DONE, installEnd(running, running.copy(result = AgentInstall.Result.DONE)))
        assertEquals(RunEnd.FAILED, installEnd(running, running.copy(result = AgentInstall.Result.FAILED)))
        assertNull(installEnd(running, running.copy(result = AgentInstall.Result.CANCELLED)))
        assertNull(installEnd(running, running))
        assertNull(installEnd(null, running.copy(result = AgentInstall.Result.DONE)))

        val installing = LinuxSetupState(running = true, operation = LinuxOperation.Install)
        assertEquals(RunEnd.DONE, linuxEnd(installing, LinuxSetupState()))
        assertEquals(RunEnd.FAILED, linuxEnd(installing, LinuxSetupState(error = EngineText.Plain("No space"))))
        assertNull(linuxEnd(installing, LinuxSetupState(cancelled = true)))

        // Putting packages back: one that didn't come back fails the run, though the card shows no error for it.
        val packages = LinuxSetupState(running = true, operation = LinuxOperation.Packages)
        val partial = LinuxSetupState(operation = LinuxOperation.Packages, reinstall = PackageReinstallRun(listOf("a", "b"), running = false, done = setOf("a"), failed = mapOf("b" to "missing")))
        assertEquals(RunEnd.FAILED, linuxEnd(packages, partial))
        assertEquals(EngineText.Plural(R.plurals.data_notif_packages_failed, 1, 1), linuxEndTitle(LinuxOperation.Packages, partial, RunEnd.FAILED))
        val offline = LinuxSetupState(operation = LinuxOperation.Packages, error = EngineText.Plain("offline"), reinstall = PackageReinstallRun(listOf("a", "b"), running = false))
        assertEquals(EngineText.Plural(R.plurals.data_notif_packages_failed, 2, 2), linuxEndTitle(LinuxOperation.Packages, offline, linuxEnd(packages, offline)!!))
        val back = LinuxSetupState(operation = LinuxOperation.Packages, reinstall = PackageReinstallRun(listOf("a"), running = false, done = setOf("a")))
        assertEquals(RunEnd.DONE, linuxEnd(packages, back))
        assertEquals(EngineText.Res(R.string.data_notif_packages_done), linuxEndTitle(LinuxOperation.Packages, back, RunEnd.DONE))
        assertNull(linuxEnd(packages, back.copy(cancelled = true)))
        assertEquals(EngineText.Res(R.string.data_notif_linux_done, ""), linuxEndTitle(LinuxOperation.Install, LinuxSetupState(), RunEnd.DONE))

        val models = modelEnds(
            mapOf("a" to ModelState.Downloading(1, 2), "b" to ModelState.Verifying, "c" to ModelState.Ready, "d" to ModelState.Downloading(1, 2)),
            mapOf("a" to ModelState.Ready, "b" to ModelState.Failed("bad"), "c" to ModelState.Ready, "d" to ModelState.NotDownloaded),
        )
        assertEquals(mapOf("a" to RunEnd.DONE, "b" to RunEnd.FAILED), models)

        val offer = GgufOffer("Qwen", "q.gguf", "https://huggingface.co/x/resolve/abc/q.gguf", 10, null, "x/y@abc", null)
        fun dl(id: String, state: GgufDownloadState) = GgufDownload(id, offer, false, state)
        val ends = ggufEnds(
            listOf(dl("1", GgufDownloadState.Running(1, 2, null, null)), dl("2", GgufDownloadState.Running(1, 2, null, null)), dl("3", GgufDownloadState.Paused(1, 2))),
            listOf(dl("1", GgufDownloadState.Installed("m", "sha", true)), dl("2", GgufDownloadState.Failed("x", 1, 2, true)), dl("3", GgufDownloadState.Failed("x", 1, 2, true))),
        )
        assertEquals(listOf("1" to RunEnd.DONE, "2" to RunEnd.FAILED), ends.map { it.first.id to it.second })
    }
}

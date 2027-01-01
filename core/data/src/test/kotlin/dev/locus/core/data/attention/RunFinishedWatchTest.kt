package dev.locus.core.data.attention

import android.app.Application
import android.app.NotificationManager
import androidx.core.app.NotificationCompat
import dev.locus.core.data.acp.ExternalLauncher
import dev.locus.core.data.acp.FakeAcpAgent
import dev.locus.core.data.lock.AppLock
import dev.locus.core.data.lock.DeviceSecurity
import dev.locus.core.model.AppSettings
import dev.locus.core.model.CustomAgent
import dev.locus.core.ondevice.gguf.GgufDownloads
import dev.locus.core.testing.TestGraph
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

/** A coding agent's finished turn, from the turn to the notification (docs/design/needs-you.md, "Finished"). */
@RunWith(RobolectricTestRunner::class)
@ConscryptMode(ConscryptMode.Mode.OFF)
@Config(sdk = [36], application = Application::class)
class RunFinishedWatchTest {
    @Test
    fun `an agent's finished notice names the chat`() = runTest {
        val context = RuntimeEnvironment.getApplication()
        val agent = CustomAgent("fake-agent", "Fake", "fake-acp")
        val g = TestGraph(backgroundScope, AppSettings(customAgents = listOf(agent)))
        g.externalAgents.launcher = ExternalLauncher { _, _, s: CoroutineScope -> FakeAcpAgent(s) }
        val lock = AppLock.forTest(g.settingsRepository, DeviceSecurity { true }, backgroundScope)
        lock.status.first { it != null }
        RunFinishedWatch(context, g.externalAgents, g.linuxSetup, g.onDeviceModels, GgufDownloads(context, g.modelNetwork, g.ggufModels), lock, g.conversations, g.settingsRepository, backgroundScope).start()
        val chat = g.externalAgents.create(agent.id, projectId = null, hostId = null)
        g.conversations.rename(chat, "Move to Postgres")
        assertNotNull(g.externalAgents.show(chat)).send("Hi")
        val manager = shadowOf(context.getSystemService(NotificationManager::class.java))
        repeat(200) { if (manager.getNotification(FinishedNotices.finishedId(chat)) == null) testScheduler.advanceTimeBy(50) }
        val posted = assertNotNull(manager.getNotification(FinishedNotices.finishedId(chat)))
        assertEquals("Move to Postgres", NotificationCompat.getSubText(posted)?.toString())
    }
}

package dev.locus.feature.tasks

import dev.locus.core.agent.integrations.ReachMe
import dev.locus.core.data.outbox.OutboxError
import dev.locus.core.database.ReachMeOutboxEntity
import dev.locus.core.model.TaskRunOutcome
import dev.locus.core.screenshot.ScreenshotTest
import dev.locus.core.screenshot.Step
import dev.locus.core.testing.FakeCalendarReader
import dev.locus.core.testing.MainDispatcherRule
import dev.locus.core.testing.TestGraph
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Rule
import org.junit.Test

/**
 * An opened task whose result the reach-me channels didn't take at first (docs/design/reach-me-channels.md, "Outbox"),
 * in each delivery state: waiting to be tried again, sending, given up, and delivered after retrying.
 */
class DeliveryScreenshots : ScreenshotTest() {
    @get:Rule
    val main = MainDispatcherRule()

    private val scope = CoroutineScope(SupervisorJob())

    @After
    fun tearDown() = scope.cancel()

    private fun render(name: String, state: String, channels: List<String>, attempts: Int, lastError: String?) {
        val g = TestGraph(scope)
        val now = System.currentTimeMillis()
        g.outboxClock = { now }
        runBlocking {
            val id = g.tasks.create("Morning weather", "Every morning, check the weather in Kathmandu and tell me if I need an umbrella.", 1_440)
            g.tasks.recordRun(id, "run-1", "Light rain after 3 pm: take an umbrella.", TaskRunOutcome.DONE)
            g.database.reachMeOutboxDao.insert(
                channels.mapIndexed { i, channel ->
                    ReachMeOutboxEntity(
                        id = "row-$i", taskId = id, conversationId = "run-1", channel = channel, title = "Morning weather",
                        body = "Light rain after 3 pm: take an umbrella.", createdAt = now - 30 * 60_000L, expiresAt = now + 60 * 60_000L,
                        attempts = attempts, nextAttemptAt = now + 8 * 60_000L, state = state, lastError = lastError, updatedAt = now,
                    )
                },
            )
        }
        val vm = main.own(TasksViewModel(g.tasks, g.settingsRepository, g.secretResolver, FakeCalendarReader(), g.reminders, g.io))
        runBlocking { withTimeout(10_000) { vm.uiState.first { (it as? TasksUiState.Ready)?.tasks?.singleOrNull()?.delivery != null } } }
        snapAfter(name, steps = listOf(Step.Tap("Morning weather")), heightDp = 1000) { TasksRoute(onBack = {}, onOpenChat = {}, viewModel = vm) }
    }

    @Test
    fun queued() = render(
        "tasks-delivery-queued", ReachMeOutboxEntity.QUEUED, listOf(ReachMe.TELEGRAM, ReachMe.NTFY), 3,
        "Couldn't reach Telegram: Unable to resolve host \"api.telegram.org\"",
    )

    @Test
    fun sending() = render("tasks-delivery-sending", ReachMeOutboxEntity.SENDING, listOf(ReachMe.TELEGRAM), 2, "Telegram answered HTTP 502.")

    @Test
    fun gaveUp() = render("tasks-delivery-gave-up", ReachMeOutboxEntity.GAVE_UP, listOf(ReachMe.TELEGRAM), 8, "Telegram answered HTTP 502.")

    /** Given up because the channel is gone: the message names its settings page, with a link there (#901). */
    @Test
    fun channelRemoved() = render("tasks-delivery-channel-removed", ReachMeOutboxEntity.GAVE_UP, listOf(ReachMe.TELEGRAM), 2, OutboxError.CHANNEL_REMOVED.code)

    @Test
    fun delivered() = render("tasks-delivery-delivered", ReachMeOutboxEntity.DELIVERED, listOf(ReachMe.TELEGRAM), 2, null)
}

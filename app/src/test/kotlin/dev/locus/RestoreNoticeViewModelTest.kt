package dev.locus

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import dev.locus.core.data.backup.RestoreFailure
import dev.locus.core.data.backup.RestoreNotices
import dev.locus.core.designsystem.UiText
import dev.locus.core.testing.MainDispatcherRule
import dev.locus.core.testing.ViewModelHost
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The restore notice (docs/design/backup.md, "Telling the user"): after a restore that finished, the connectors
 * something was left out of are named once, a long list cut to a few names, until the user dismisses it.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class RestoreNoticeViewModelTest {
    @get:Rule
    val main = MainDispatcherRule()

    private val host = ViewModelHost()

    private class FakeNotices(failure: RestoreFailure? = null, missing: List<String>? = null, waiting: List<String>? = null) : RestoreNotices {
        var failure: RestoreFailure? = failure
        val missing = MutableStateFlow(missing)
        val waiting = MutableStateFlow(waiting)
        var dismissedMissing = 0
        var dismissedFailure = 0

        override suspend fun restoreFailure(): RestoreFailure? = failure
        override fun rescheduleFailures(): Flow<String?> = MutableStateFlow(null)
        override suspend fun dismissRestoreFailure() {
            dismissedFailure++
            failure = null
        }

        override suspend fun dismissRescheduleFailure() = Unit
        override fun missingConnectors(): Flow<List<String>?> = missing
        override fun waitingConnectors(): Flow<List<String>?> = waiting
        override suspend fun dismissMissingConnectors() {
            dismissedMissing++
            missing.value = null
            waiting.value = null
        }
    }

    private fun text(message: List<UiText>?): String? =
        message?.joinToString("\n\n") { it.asString(ApplicationProvider.getApplicationContext<Application>()) }

    @Test
    fun `the connectors left incomplete are named once, by name, until dismissed`() = runTest(main.dispatcher) {
        val notices = FakeNotices(missing = listOf("Brave", "Zap"))
        val vm = host.add(RestoreNoticeViewModel(notices))
        assertEquals(
            "Some details of these connectors weren't in the backup: “Brave”, “Zap”. Open Library → Connectors and type them in again.",
            text(vm.message.value),
        )
        assertFalse(vm.restoreUnfinished)
        assertTrue(vm.connectorsIncomplete)
        vm.dismiss()
        assertNull(vm.message.value)
        assertEquals(1, notices.dismissedMissing)
        // A new start reads the record again: dismissed, it says nothing.
        assertNull(host.add(RestoreNoticeViewModel(notices)).message.value)
        host.clear()
    }

    @Test
    fun `one connector, and a long list cut to a few names`() = runTest(main.dispatcher) {
        assertEquals(
            "Some details of this connector weren't in the backup: “Brave”. Open Library → Connectors and type them in again.",
            text(host.add(RestoreNoticeViewModel(FakeNotices(missing = listOf("Brave")))).message.value),
        )
        assertEquals(
            "Some details of these connectors weren't in the backup: “A”, “B”, “C” and 2 more. Open Library → Connectors and type them in again.",
            text(host.add(RestoreNoticeViewModel(FakeNotices(missing = listOf("A", "B", "C", "D", "E")))).message.value),
        )
        assertEquals(
            "Some details of these connectors weren't in the backup: “A”, “B”, “C” and 1 more. Open Library → Connectors and type them in again.",
            text(host.add(RestoreNoticeViewModel(FakeNotices(missing = listOf("A", "B", "C", "D")))).message.value),
        )
        host.clear()
    }

    @Test
    fun `nothing missing says nothing, and a record that arrives later is shown`() = runTest(main.dispatcher) {
        val notices = FakeNotices()
        val vm = host.add(RestoreNoticeViewModel(notices))
        assertNull(vm.message.value)
        assertFalse(vm.connectorsIncomplete)
        // The restored database opened after the notice was first read: the record is final now.
        notices.missing.value = listOf("Brave")
        assertTrue(text(vm.message.value).orEmpty().contains("Brave"), text(vm.message.value).toString())
        host.clear()
    }

    @Test
    fun `a rolled-back restore and an earlier restore's connectors are both said, and both dismissed`() = runTest(main.dispatcher) {
        val notices = FakeNotices(failure = RestoreFailure(at = 1, rolledBack = true, reason = "x"), missing = listOf("Brave"))
        val vm = host.add(RestoreNoticeViewModel(notices))
        assertTrue(vm.restoreUnfinished)
        assertTrue(vm.connectorsIncomplete)
        assertEquals(2, vm.message.value?.size)
        vm.dismiss()
        assertEquals(1, notices.dismissedFailure)
        assertEquals(1, notices.dismissedMissing)
        host.clear()
    }

    @Test
    fun `connectors that wait for a review are named with the reason, until dismissed`() = runTest(main.dispatcher) {
        val notices = FakeNotices(waiting = listOf("Files"))
        val vm = host.add(RestoreNoticeViewModel(notices))
        assertEquals(
            "This connector runs a command on this phone: “Files”. The command, or the files or keys it uses, came from the backup, " +
                "so it stays off until you check it. Open Library → Connectors to review and approve it.",
            text(vm.message.value),
        )
        assertFalse(vm.connectorsIncomplete)
        vm.dismiss()
        assertNull(vm.message.value)
        assertEquals(1, notices.dismissedMissing)
        val both = host.add(RestoreNoticeViewModel(FakeNotices(missing = listOf("Brave"), waiting = listOf("Files", "Notes")))).message.value
        assertEquals(2, both?.size)
        assertTrue(text(both).orEmpty().contains("These connectors run a command on this phone: “Files”, “Notes”."), text(both).toString())
        host.clear()
    }
}

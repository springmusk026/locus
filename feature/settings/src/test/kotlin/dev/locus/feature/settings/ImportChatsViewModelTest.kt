package dev.locus.feature.settings

import dev.locus.core.data.chatimport.ImportResult
import dev.locus.core.data.chatimport.ImportTexts
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runCurrent
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull

/**
 * Settings → Backup & restore → Import chats (docs/design/import-chats.md): a preview first, only the chosen
 * chats written, and a file that isn't an export refused. The importer reads on a real IO thread, so the
 * tests wait for the step it ends in.
 */
/** A Claude export: one chat started in July 2023, one in July 2024. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ImportChatsViewModelTest : ImportChatsTestBase() {
    @Test
    fun `an export is previewed, and only the chosen year is imported`() = test { vm, _ ->
        vm.picked(listOf(file("conversations.json", export)))
        val step = preview(vm)
        assertEquals(listOf(2023 to 1, 2024 to 1), step.summary.perYear)
        assertEquals(2, step.plan.ids.size)

        vm.choose(setOf(2024))
        assertEquals(1, (vm.state.value.step as ImportStep.Preview).plan.ids.size)
        vm.import(ImportTexts())
        val done = vm.state.first { it.outcome != null }
        assertEquals(ImportStep.Idle, done.step)
        assertEquals(ImportOutcome(ImportResult(imported = 1, updated = 0, failed = 0), cancelled = false), done.outcome)
    }

    @Test
    fun `choosing a year with no chats imports nothing`() = test { vm, _ ->
        vm.picked(listOf(file("conversations.json", export)))
        preview(vm)
        vm.choose(setOf(2019))
        vm.import(ImportTexts())
        runCurrent()
        assertIs<ImportStep.Preview>(vm.state.value.step)
        assertNull(vm.state.value.outcome)
    }

    @Test
    fun `closing the preview imports nothing`() = test { vm, _ ->
        vm.picked(listOf(file("conversations.json", export)))
        preview(vm)
        vm.close()
        runCurrent()
        assertEquals(ImportChatsUiState(), vm.state.value)
    }

    @Test
    fun `cancelling an import says how many were written`() = test { vm, _ ->
        vm.picked(listOf(file("conversations.json", export)))
        preview(vm)
        vm.import(ImportTexts())
        // Cancelled before the second pass gets to run: none written.
        vm.cancel()
        runCurrent()
        assertEquals(ImportStep.Idle, vm.state.value.step)
        assertEquals(ImportOutcome(ImportResult(0, 0, 0), cancelled = true), vm.state.value.outcome)

        vm.dismissOutcome()
        assertNull(vm.state.value.outcome)
    }

    @Test
    fun `closing while reading stops it`() = test { vm, _ ->
        vm.picked(listOf(file("conversations.json", export)))
        assertIs<ImportStep.Reading>(vm.state.value.step)
        vm.close()
        runCurrent()
        assertEquals(ImportStep.Idle, vm.state.value.step)
    }
}

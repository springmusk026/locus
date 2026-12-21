package dev.locus.feature.settings

import dev.locus.core.data.chatimport.ImportResult
import dev.locus.core.data.chatimport.ImportTexts
import dev.locus.core.model.ChatImportSource
import dev.locus.core.model.ImportedChats
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runCurrent
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ImportChatsViewModelTest : ImportChatsTestBase() {
    private val chat2023 = ImportedChats.chatId(ChatImportSource.CLAUDE, "c-2023")
    private val chat2024 = ImportedChats.chatId(ChatImportSource.CLAUDE, "c-2024")

    @Test
    fun `an export is previewed, and only the chosen year is imported`() = test { vm, g ->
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
        assertEquals("Fake recipe", assertNotNull(g.conversations.get(chat2024)).title)
        assertNull(g.conversations.get(chat2023))
        assertEquals(listOf(chat2024), g.conversations.allOnce().map { it.id })
    }

    @Test
    fun `choosing a year with no chats imports nothing`() = test { vm, g ->
        vm.picked(listOf(file("conversations.json", export)))
        preview(vm)
        vm.choose(setOf(2019))
        vm.import(ImportTexts())
        runCurrent()
        assertIs<ImportStep.Preview>(vm.state.value.step)
        assertNull(vm.state.value.outcome)
        assertTrue(vm.jobs().isEmpty())
        assertTrue(g.conversations.allOnce().isEmpty())
    }

    @Test
    fun `closing the preview imports nothing`() = test { vm, g ->
        vm.picked(listOf(file("conversations.json", export)))
        preview(vm)
        vm.close()
        runCurrent()
        assertEquals(ImportChatsUiState(), vm.state.value)
        assertTrue(vm.jobs().isEmpty())
        assertTrue(g.conversations.allOnce().isEmpty())
    }

    @Test
    fun `cancelling an import says how many were written`() = test { vm, g ->
        // The scan reads the export whole. The import is held inside a last element that isn't a chat, past more
        // padding than the JSON reader reads ahead, so both chats are written first and none is left after the gate.
        val padding = " ".repeat(PADDING)
        val text = export.dropLast(1) + """$padding,$padding{"fake":"not a chat"}]"""
        val gated = gatedFile(text, holdAt = text.lastIndexOf("{\"fake\"") + 1, fullOpens = 1)
        vm.picked(listOf(gated.uri))
        preview(vm)
        vm.import(ImportTexts())
        runCurrent()
        gated.awaitReached()
        vm.state.first { (it.step as? ImportStep.Importing)?.progress?.chats == 2 }

        val jobs = vm.jobs()
        vm.cancel()
        assertTrue(jobs.isNotEmpty() && jobs.all { it.isCancelled })
        gated.release()
        jobs.forEach { it.join() }
        runCurrent()

        assertEquals(ImportStep.Idle, vm.state.value.step)
        assertEquals(ImportOutcome(ImportResult(2, 0, 0), cancelled = true), vm.state.value.outcome)
        assertEquals(setOf(chat2023, chat2024), g.conversations.allOnce().map { it.id }.toSet())
        vm.dismissOutcome()
        assertNull(vm.state.value.outcome)
    }

    @Test
    fun `closing while reading stops it`() = test { vm, g ->
        // Held part-way through the scan, after the first chat.
        val gated = gatedFile(export, holdAt = export.indexOf(",{") + 1, fullOpens = 0)
        vm.picked(listOf(gated.uri))
        runCurrent()
        gated.awaitReached()
        assertIs<ImportStep.Reading>(vm.state.value.step)

        val jobs = vm.jobs()
        vm.close()
        assertTrue(jobs.isNotEmpty() && jobs.all { it.isCancelled })
        // Let the scan read on: a scan that wasn't cancelled would now finish and show the preview.
        gated.release()
        jobs.forEach { it.join() }
        runCurrent()
        assertEquals(ImportStep.Idle, vm.state.value.step)
        assertTrue(g.conversations.allOnce().isEmpty())
    }

    private companion object {
        /** Well over the JSON reader's buffer. */
        const val PADDING = 256 * 1024
    }
}

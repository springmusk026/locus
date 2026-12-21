package dev.locus.feature.settings

import android.net.Uri
import dev.locus.core.data.chatimport.ExportProblem
import kotlinx.coroutines.flow.first
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertIs

/**
 * Settings → Backup & restore → Import chats (docs/design/import-chats.md): a preview first, only the chosen
 * chats written, and a file that isn't an export refused. The importer reads on a real IO thread, so the
 * tests wait for the step it ends in.
 */
/** Import chats: what isn't an export, or can't be read, is refused and nothing is written. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ImportChatsFailuresTest : ImportChatsTestBase() {
    @Test
    fun `a file that isn't an export is refused`() = test { vm, _ ->
        vm.picked(listOf(file("notes.txt", "fake notes, not an export")))
        val step = vm.state.first { it.step !is ImportStep.Reading }.step
        assertIs<ImportStep.Failed>(step)
    }

    @Test
    fun `a JSON list with no chats in it is not an export`() = test { vm, _ ->
        vm.picked(listOf(file("conversations.json", """[{"fake":1},{"fake":2}]""")))
        val step = vm.state.first { it.step !is ImportStep.Reading }.step
        assertEquals(ImportStep.Failed(ExportProblem.NotAnExport), step)
    }

    @Test
    fun `a file that can't be opened is unreadable`() = test { vm, _ ->
        vm.picked(listOf(Uri.fromFile(File(tmp.root, "gone.json"))))
        val step = vm.state.first { it.step !is ImportStep.Reading }.step
        assertEquals(ImportStep.Failed(ExportProblem.Unreadable), step)
    }

    @Test
    fun `a cancelled picker changes nothing`() = test { vm, _ ->
        vm.picked(emptyList())
        assertEquals(ImportChatsUiState(), vm.state.value)
    }
}

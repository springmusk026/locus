package dev.locus.feature.settings

import android.content.Context
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import dev.locus.core.data.chatimport.ChatImporter
import dev.locus.core.testing.MainDispatcherRule
import dev.locus.core.testing.TestGraph
import dev.locus.core.testing.ViewModelHost
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * What the import chats tests share: the view model over the real importer, and export files in a temp folder.
 * The importer reads on a real IO thread, so the tests wait for the step it ends in.
 */
abstract class ImportChatsTestBase {
    @get:Rule
    val main = MainDispatcherRule(StandardTestDispatcher())

    @get:Rule
    val tmp = TemporaryFolder()

    private val host = ViewModelHost()

    protected fun test(block: suspend TestScope.(ImportChatsViewModel, TestGraph) -> Unit) = runTest(main.dispatcher) {
        val g = TestGraph(backgroundScope)
        val vm = host.add(ImportChatsViewModel(ApplicationProvider.getApplicationContext<Context>(), ChatImporter(g.conversations)))
        try {
            block(vm, g)
        } finally {
            host.clear()
        }
    }

    protected fun file(name: String, text: String): Uri = Uri.fromFile(File(tmp.root, name).apply { writeText(text) })

    /** A Claude export: one chat started in July 2023, one in July 2024. */
    protected val export = """[${chat("c-2023", "Fake trip plan", "2023-07-01T12:00:00Z")},${chat("c-2024", "Fake recipe", "2024-07-01T12:00:00Z")}]"""

    private fun chat(id: String, title: String, at: String) =
        """{"uuid":"$id","name":"$title","created_at":"$at","updated_at":"$at","chat_messages":[""" +
            """{"uuid":"$id-m0","sender":"human","text":"fake question","created_at":"$at"},""" +
            """{"uuid":"$id-m1","sender":"assistant","text":"fake answer","created_at":"$at"}]}"""

    protected suspend fun preview(vm: ImportChatsViewModel): ImportStep.Preview =
        vm.state.first { it.step !is ImportStep.Reading }.step as ImportStep.Preview
}

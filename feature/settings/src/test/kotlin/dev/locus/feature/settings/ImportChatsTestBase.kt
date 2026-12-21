package dev.locus.feature.settings

import android.content.Context
import android.net.Uri
import androidx.lifecycle.viewModelScope
import androidx.test.core.app.ApplicationProvider
import dev.locus.core.data.chatimport.ChatImporter
import dev.locus.core.testing.MainDispatcherRule
import dev.locus.core.testing.TestGraph
import dev.locus.core.testing.ViewModelHost
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import org.robolectric.Shadows.shadowOf
import java.io.ByteArrayInputStream
import java.io.File
import java.io.InputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.assertTrue

/**
 * Settings → Backup & restore → Import chats (docs/design/import-chats.md): what the tests share. The view model
 * runs over the real importer and export files in a temp folder. The importer reads on a real IO thread, so the
 * tests wait for the step it ends in.
 */
abstract class ImportChatsTestBase {
    @get:Rule
    val main = MainDispatcherRule(StandardTestDispatcher())

    @get:Rule
    val tmp = TemporaryFolder()

    private val host = ViewModelHost()
    private val gates = mutableListOf<GatedExport>()

    protected fun test(block: suspend TestScope.(ImportChatsViewModel, TestGraph) -> Unit) = runTest(main.dispatcher) {
        val g = TestGraph(backgroundScope)
        val vm = host.add(ImportChatsViewModel(ApplicationProvider.getApplicationContext<Context>(), ChatImporter(g.conversations)))
        try {
            block(vm, g)
        } finally {
            // A reader still held at a gate would keep the view model's scope from finishing.
            gates.forEach { it.release() }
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

    /**
     * An export behind a content URI. Its first [fullOpens] opens read it whole; later ones stop before byte
     * [holdAt] until [GatedExport.release], so a test can act while the importer is part-way through it.
     */
    protected fun gatedFile(text: String, holdAt: Int, fullOpens: Int): GatedExport {
        val bytes = text.toByteArray()
        val gate = GatedExport(Uri.parse("content://dev.locus.test.exports/conversations.json"))
        var opens = 0
        val resolver = ApplicationProvider.getApplicationContext<Context>().contentResolver
        shadowOf(resolver).registerInputStreamSupplier(gate.uri) {
            if (opens++ < fullOpens) ByteArrayInputStream(bytes) else GatedStream(bytes, holdAt, gate)
        }
        gates += gate
        return gate
    }

    protected class GatedExport(val uri: Uri) {
        internal val reached = CountDownLatch(1)
        internal val released = CountDownLatch(1)

        /** Blocks until the importer has read up to the gate. */
        fun awaitReached() = assertTrue(reached.await(WAIT_SECONDS, TimeUnit.SECONDS), "the importer never reached the gate")

        fun release() = released.countDown()
    }

    /** Hands out bytes up to the gate, then reports none available and blocks until the gate is released. */
    private class GatedStream(private val bytes: ByteArray, private val holdAt: Int, private val gate: GatedExport) : InputStream() {
        private var pos = 0
        private val open get() = gate.released.count == 0L

        private fun waitAtGate() {
            if (pos < holdAt || open) return
            gate.reached.countDown()
            check(gate.released.await(WAIT_SECONDS, TimeUnit.SECONDS)) { "the gate was never released" }
        }

        override fun available(): Int = if (pos < holdAt) holdAt - pos else if (open) bytes.size - pos else 0

        override fun read(): Int {
            if (pos >= bytes.size) return -1
            waitAtGate()
            return bytes[pos++].toInt() and BYTE_MASK
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (len == 0 || pos >= bytes.size) return if (len == 0) 0 else -1
            waitAtGate()
            val end = minOf(if (pos < holdAt) holdAt else bytes.size, pos + len)
            bytes.copyInto(b, off, pos, end)
            return (end - pos).also { pos = end }
        }
    }

    /** The view model's work in flight (its read or import job). */
    protected fun ImportChatsViewModel.jobs(): List<Job> = viewModelScope.coroutineContext.job.children.toList()

    protected suspend fun preview(vm: ImportChatsViewModel): ImportStep.Preview =
        vm.state.first { it.step !is ImportStep.Reading }.step as ImportStep.Preview

    private companion object {
        const val WAIT_SECONDS = 10L
        const val BYTE_MASK = 0xff
    }
}

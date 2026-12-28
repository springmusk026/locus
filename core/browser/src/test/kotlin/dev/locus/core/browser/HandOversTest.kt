package dev.locus.core.browser

import dev.locus.core.agent.ToolCallContext
import dev.locus.core.agent.ToolException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** One hand-over from its start to its end: when it has a code field, what ends that, and that a late code goes nowhere. */
@OptIn(ExperimentalCoroutinesApi::class)
class HandOversTest {
    private val site = "https://accounts.example.com"

    private inner class Page : CodePage {
        var shown = false
        var url: String? = "$site/login"
        var fields = listOf(LoginForm.Field("e3", "code", "text", true, true, 0, listOf("$site/verify"), maxLength = -1, takesCode = true))
        var doc = "doc1"
        var onForm: suspend () -> Unit = {}
        var onFill: suspend () -> Boolean = { true }
        val filled = mutableListOf<String>()

        override suspend fun onScreen() = shown
        override suspend fun url() = url
        override suspend fun vouched(origin: String) = false
        override suspend fun form(): LoginForm? {
            onForm()
            return LoginForm(true, site, fields, true, doc)
        }

        override suspend fun fill(offer: CodeOffer, code: String): Boolean = onFill().also { if (it) filled += code }
    }

    private inner class Rig(val scope: TestScope) {
        val page = Page()
        val done = CompletableDeferred<Unit>()
        val hands = HandOvers { scope.currentTime }
        lateinit var run: Deferred<String?>

        /** [context] null: a call whose history isn't known. */
        fun start(context: ToolCallContext? = ToolCallContext("c", "k", 0, null)) = apply {
            run = scope.async(context ?: kotlin.coroutines.EmptyCoroutineContext) { hands.run("c", "Please enter the code", page, done) }
            scope.runCurrent()
        }

        val code get() = hands.waiting.value["c"]?.code
        val offer get() = assertIs<CodeStep.Offered>(code).offer
        fun ended(reason: CodeEnd) {
            scope.runCurrent()
            assertEquals(CodeStep.Ended(reason), code)
            assertEquals(emptyList(), page.filled)
            assertFalse(run.isCompleted, "the hand-over itself goes on")
        }
    }

    private fun rig(test: suspend TestScope.(Rig) -> Unit) = runTest {
        val r = Rig(this)
        test(r)
        r.done.complete(Unit)
    }

    @Test
    fun `a code goes into the page, ends the hand-over, and is kept from then on`() = rig { r ->
        r.start()
        assertEquals(site, r.offer.origin)
        r.page.onFill = { assertTrue("123456" in r.hands.codes("c"), "known before the page has it"); true }
        assertTrue(r.offer.give("123 456"))
        runCurrent()
        assertEquals(listOf("123456"), r.page.filled)
        assertEquals("accounts.example.com", r.run.await())
        assertTrue(r.hands.waiting.value.isEmpty())
        assertTrue("123456" in r.hands.codes("c"))
        assertTrue(r.hands.codes("other").isEmpty())
        assertFalse("123456" in HandOvers.gaveCode("accounts.example.com"))
    }

    @Test
    fun `odd input leaves the offer as it is`() = rig { r ->
        r.start()
        assertFalse(r.offer.give("12"))
        runCurrent()
        assertTrue(r.offer.give("4821"))
        runCurrent()
        assertEquals(listOf("4821"), r.page.filled)
    }

    @Test
    fun `without a field the hand-over is the plain one`() = rig { r ->
        r.page.fields = emptyList()
        r.start()
        assertEquals(HandOver("Please enter the code"), r.hands.waiting.value["c"])
        r.done.complete(Unit)
        assertNull(r.run.await())
    }

    @Test
    fun `a page that can't be asked leaves the plain card`() = rig { r ->
        r.page.onForm = { throw ToolException("busy") }
        r.start()
        assertNull(r.code)
        assertFalse(r.run.isCompleted)
    }

    @Test
    fun `no field while the page is on screen, or when the call's history isn't known`() {
        rig { r ->
            r.page.shown = true
            r.start()
            assertNull(r.code)
        }
        rig { r ->
            r.start(context = null)
            assertNull(r.code)
        }
    }

    @Test
    fun `a page that changed while it was looked at gets no field`() = rig { r ->
        r.page.onForm = { r.hands.end("c", CodeEnd.CHANGED) }
        r.start()
        assertNull(r.code)
    }

    @Test
    fun `navigation, another tab and opening the page end the offer, and a code for it is dropped`() {
        listOf(CodeEnd.CHANGED, CodeEnd.OPENED).forEach { reason ->
            rig { r ->
                r.start()
                val offer = r.offer
                r.hands.end("c", reason)
                assertTrue(offer.give("123456"), "a code is a code; it just goes nowhere")
                r.ended(reason)
                assertTrue(r.hands.codes("c").isEmpty())
            }
        }
    }

    @Test
    fun `another chat's page changing ends nothing here`() = rig { r ->
        r.start()
        r.hands.end("other", CodeEnd.CHANGED)
        runCurrent()
        assertTrue(r.offer.give("123456"))
        runCurrent()
        assertEquals(listOf("123456"), r.page.filled)
    }

    @Test
    fun `what changed between showing and filling is seen when the code is given`() {
        val changes = listOf<(Page) -> Unit>(
            { p -> p.fields = p.fields.map { it.copy(ref = "e9") } },
            { p -> p.doc = "doc2" },
            { p -> p.url = "https://evil.example/" },
            { p -> p.url = null },
            { p -> p.shown = true },
            { p -> p.fields += p.fields[0].copy(ref = "e4", kind = "password") },
            { p -> p.fields = p.fields.map { it.copy(actions = listOf("https://evil.example/")) } },
            { p -> p.onForm = { throw ToolException("gone") } },
        )
        changes.forEach { change ->
            rig { r ->
                r.start()
                change(r.page)
                r.offer.give("123456")
                r.ended(CodeEnd.CHANGED)
            }
        }
    }

    @Test
    fun `the offer ends after its time, the hand-over doesn't`() = rig { r ->
        r.start()
        val offer = r.offer
        advanceTimeBy(HandOvers.LIMIT_MS - 1)
        assertIs<CodeStep.Offered>(r.code)
        advanceTimeBy(2)
        assertTrue(offer.give("123456"))
        r.ended(CodeEnd.TIMED_OUT)
    }

    @Test
    fun `a code given on time but read late, after the phone slept, is dropped`() = runTest {
        var clock = 0L
        val page = Page()
        val done = CompletableDeferred<Unit>()
        val hands = HandOvers { clock }
        val run = async(ToolCallContext("c", "k", 0, null)) { hands.run("c", "m", page, done) }
        runCurrent()
        clock = HandOvers.LIMIT_MS
        assertIs<CodeStep.Offered>(hands.waiting.value["c"]?.code).offer.give("123456")
        runCurrent()
        assertEquals(CodeStep.Ended(CodeEnd.TIMED_OUT), hands.waiting.value["c"]?.code)
        assertTrue(page.filled.isEmpty())
        done.complete(Unit)
        run.await()
    }

    @Test
    fun `a stopped run takes the offer with it`() = rig { r ->
        r.start()
        val offer = r.offer
        r.run.cancel()
        runCurrent()
        assertTrue(r.hands.waiting.value.isEmpty())
        offer.give("123456")
        runCurrent()
        assertTrue(r.page.filled.isEmpty())
    }

    @Test
    fun `handing back ends the offer`() = rig { r ->
        r.start()
        val offer = r.offer
        r.done.complete(Unit)
        runCurrent()
        assertNull(r.run.await())
        offer.give("123456")
        runCurrent()
        assertTrue(r.page.filled.isEmpty() && r.hands.waiting.value.isEmpty())
        assertEquals(CodeEnd.OPENED, offer.over)
    }

    @Test
    fun `a fill the page doesn't confirm says so, and its code stays scrubbed`() = rig { r ->
        r.page.onFill = { false }
        r.start()
        r.offer.give("123456")
        r.ended(CodeEnd.FAILED)
        assertTrue("123456" in r.hands.codes("c"))
    }

    @Test
    fun `once the code was sent to the page, the card never says that it wasn't filled in`() = rig { r ->
        r.page.onFill = { r.hands.end("c", CodeEnd.CHANGED); throw ToolException("closed") }
        r.start()
        r.offer.give("123456")
        r.ended(CodeEnd.FAILED)
    }

    @Test
    fun `while the code goes in the card says so, without it`() = rig { r ->
        r.page.onFill = { awaitCancellation() }
        r.start()
        r.offer.give("123456")
        runCurrent()
        assertEquals(CodeStep.Filling(site), r.code)
        assertFalse("123456" in r.hands.waiting.value.toString())
        r.run.cancel()
    }

    @Test
    fun `each hand-over makes its own offer`() = rig { r ->
        r.start()
        val first = r.offer
        r.done.complete(Unit)
        r.run.await()
        val second = Rig(this).start()
        assertTrue(first.id != second.offer.id)
        second.done.complete(Unit)
        second.run.await()
    }

    @Test
    fun `a deleted chat's offer and codes go`() = rig { r ->
        r.start()
        r.offer.give("123456")
        r.run.await()
        r.hands.forget("c")
        assertTrue(r.hands.codes("c").isEmpty())
    }
}

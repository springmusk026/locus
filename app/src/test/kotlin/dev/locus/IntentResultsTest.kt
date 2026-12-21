package dev.locus

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The waiting intents' records are read, written and deleted on the I/O dispatcher, in the order asked (#748). */
class IntentResultsTest {
    @get:Rule val temp = TemporaryFolder()

    private val key = "12345678-1234-1234-1234-123456789abc"
    private val other = "87654321-4321-4321-4321-cba987654321"

    private fun dir() = File(temp.root, "intent-results")

    /** Records whose file work waits for the test to run [testScheduler]: nothing of it happens on the caller. */
    private fun TestScope.results() = IntentResults(dir(), StandardTestDispatcher(testScheduler), backgroundScope)

    @Test
    fun `writes, reads and deletes wait for the io dispatcher`() = runTest {
        val results = results()
        val caller = UnconfinedTestDispatcher(testScheduler)
        val write = async(caller, start = CoroutineStart.UNDISPATCHED) { results.opened(key, "chat", "a draft") }
        assertFalse(File(dir(), key).exists(), "not written on the caller")
        runCurrent()
        assertTrue(write.isCompleted && File(dir(), key).isFile)

        val read = async(caller, start = CoroutineStart.UNDISPATCHED) { results.read(key) }
        assertFalse(read.isCompleted, "not read on the caller")
        runCurrent()
        assertEquals("chat", read.await().opened?.chatId)

        results.keepOnly(emptySet())
        assertTrue(File(dir(), key).exists(), "not deleted on the caller")
        runCurrent()
        assertFalse(File(dir(), key).exists())
    }

    @Test
    fun `a delete runs before what's asked after it, and after what was asked before`() = runTest {
        val results = results()
        val caller = UnconfinedTestDispatcher(testScheduler)
        val before = async(caller, start = CoroutineStart.UNDISPATCHED) { results.opened(other, "old", null) }
        results.keepOnly(setOf(key))
        val after = async(caller, start = CoroutineStart.UNDISPATCHED) { results.opened(key, "kept", "draft") }
        val read = async(caller, start = CoroutineStart.UNDISPATCHED) { results.read(key) }
        runCurrent()
        before.await(); after.await()
        assertEquals(IntentResults.Opened("kept", "draft", replayed = true, shared = true), read.await().opened)
        assertEquals(IntentResults.Record(), results.read(other))
    }

    @Test
    fun `a chat opened here isn't new to this process, a recorded one is, once`() = runTest {
        val results = results()
        results.opened(key, "chat", "draft")
        assertFalse(results.firstHere(key))
        val restarted = results()
        assertTrue(restarted.firstHere(key))
        assertFalse(restarted.firstHere(key))
    }
}

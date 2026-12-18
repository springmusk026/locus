package dev.locus.core.ondevice

import dev.locus.core.llm.LlmException
import dev.locus.core.ondevice.gguf.LlamaNativeException
import kotlinx.coroutines.test.runTest
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** #588: a failed llama.cpp init or load never leaves the engine "Loading", and a model being deleted isn't loaded. */
class LlamaLoadTest {
    @Test
    fun `an init that throws llama's own exception settles the status and reaches the agent as an LlmException`() {
        var failed: String? = null
        val e = assertFailsWith<LlmException> {
            LlamaLoad.step(onFailed = { failed = it }, mapError = LlamaLoad::initError) { throw LlamaNativeException("load\nno CPU backend found") }
        }
        assertNotNull(failed, "the status left Loading")
        assertTrue("no CPU backend found" in e.message.orEmpty())
    }

    @Test
    fun `a library that doesn't load is still an LlmException`() {
        var failed: String? = null
        assertFailsWith<LlmException> { LlamaLoad.step(onFailed = { failed = it }, mapError = LlamaLoad::initError) { throw UnsatisfiedLinkError("no locusllama") } }
        assertNotNull(failed)
    }

    @Test
    fun `any other failure settles the status too, and an Error is passed on as it is`() {
        var failed = 0
        assertFailsWith<LlmException> { LlamaLoad.step(onFailed = { failed++ }, mapError = { LlmException("mapped", cause = it) }) { error("boom") } }
        assertFailsWith<OutOfMemoryError> { LlamaLoad.step(onFailed = { failed++ }, mapError = { LlmException("mapped", cause = it) }) { throw OutOfMemoryError() } }
        assertEquals(2, failed)
        assertEquals(7, LlamaLoad.step(onFailed = { failed++ }, mapError = { LlmException("x") }) { 7 })
        assertEquals(2, failed)
    }

    @Test
    fun `a model being deleted isn't loaded, and is again once the delete is over`() = runTest {
        val deleting = DeletingModels()
        var settled = false
        deleting.during("gguf:a") {
            assertFailsWith<LlmException> { deleting.refuseLoad("gguf:a") { settled = true } }
            deleting.refuseLoad("gguf:b") { error("another model loads as usual") }
        }
        assertTrue(settled)
        deleting.refuseLoad("gguf:a") { error("the delete is over") }
        // Two deletes of one model: the first ending doesn't let a load in while the second runs.
        deleting.during("gguf:a") {
            deleting.during("gguf:a") {}
            assertFailsWith<LlmException> { deleting.refuseLoad("gguf:a") {} }
        }
    }
}

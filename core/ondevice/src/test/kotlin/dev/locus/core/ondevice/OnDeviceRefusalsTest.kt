package dev.locus.core.ondevice

import dev.locus.core.llm.LlmErrorText.Kind
import dev.locus.core.llm.LlmException
import dev.locus.core.ondevice.gguf.GgufMemory
import kotlinx.coroutines.test.runTest
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/** The on-device errors whose way out is another model carry their words as data, so the chat can translate them (#901). */
class OnDeviceRefusalsTest {
    private val gib = 1L shl 30

    private fun check(kind: Kind, message: String, e: LlmException) {
        assertEquals(kind, e.text?.kind)
        assertEquals(message, e.message)
        assertEquals(message, e.text?.english)
    }

    @Test
    fun `a deleted model says so and names the way out`() {
        check(Kind.IMPORTED_MODEL_DELETED, "This imported model was deleted. Pick another model for this chat.", OnDeviceRefusals.importedModelDeleted())
    }

    @Test
    fun `a load refused by a delete carries its words`() = runTest {
        val deleting = DeletingModels()
        deleting.during("gguf:a") {
            val e = assertFailsWith<LlmException> { deleting.refuseLoad("gguf:a") {} }
            check(Kind.MODEL_BEING_DELETED, "This model is being deleted. Pick another model for this chat.", e)
        }
    }

    @Test
    fun `an engine a stopped reply still holds says so and names both ways out`() {
        val e = OnDeviceRefusals.notResponding()
        check(
            Kind.MODEL_NOT_RESPONDING,
            "The model on this phone isn't responding: an earlier reply was stopped and still holds on to it. Pick another model that runs " +
                "online, or open Locus's page in Android's settings, tap Force stop and open Locus again.",
            e,
        )
    }

    @Test
    fun `a model too large for the phone says the same at load as in Settings`() {
        val memory = DeviceMemory(4 * gib, null, 2 * gib, false)
        val e = OnDeviceRefusals.tooLarge("Qwen", 5 * gib, memory)
        check(
            Kind.MODEL_TOO_LARGE,
            "Qwen needs about 5 GB of memory and this phone has 4 GB. Android would stop Locus while loading it. Pick a smaller model or quantisation.",
            e,
        )
        assertEquals(e.message, GgufMemory.warning("Qwen", 5 * gib, memory))
    }
}

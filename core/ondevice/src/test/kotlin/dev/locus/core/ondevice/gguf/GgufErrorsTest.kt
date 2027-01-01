package dev.locus.core.ondevice.gguf

import dev.locus.core.llm.LlmErrorText.Kind
import dev.locus.core.llm.LlmException
import dev.locus.core.ondevice.LlamaLoad
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** A model llama.cpp couldn't load says why as data, so the chat can translate it and offer another model at once. */
class GgufErrorsTest {
    private val model = GgufModel(
        id = "gguf:qwen", name = "Qwen", fileName = "qwen.gguf", architecture = "qwen9", quant = "Q4_K_M", sizeLabel = null, license = null,
        sizeBytes = 1, trainedContext = null, contextTokens = 8_192, kvBytesPerToken = null, tools = true, hasTemplate = true, importedAt = 0,
    )

    private fun load(raw: String): LlmException = LlamaLoad.loadError(model, LlamaNativeException(raw))

    private fun check(kind: Kind, message: String, native: String?, e: LlmException) {
        assertEquals(kind, e.text?.kind)
        assertEquals(message, e.message)
        assertEquals(message, e.text?.english)
        assertEquals(native, e.rawBody)
    }

    @Test
    fun `not enough memory names the model, its context and the ways out`() {
        check(
            Kind.MODEL_OUT_OF_MEMORY,
            "Not enough memory to load Qwen with 8K of context. Close other apps, use a smaller quantisation, or pick another model.",
            "ggml: failed to allocate buffer",
            load("memory\nggml: failed to allocate buffer"),
        )
    }

    @Test
    fun `an unknown architecture and a damaged file keep llama's whole words for the details`() {
        check(
            Kind.MODEL_ARCH_UNSUPPORTED,
            "Locus's llama.cpp can't run Qwen (architecture “qwen9”). Pick another model for this chat.",
            "unknown model architecture: 'qwen9'\nfailed to load model",
            load("arch\nunknown model architecture: 'qwen9'\nfailed to load model"),
        )
        check(Kind.MODEL_FILE_DAMAGED, "Qwen looks damaged and couldn't be loaded. Delete it in Settings → Models and network and import it again.", null, load("corrupt\n"))
    }

    @Test
    fun `any other failure still shows its reason in the message`() {
        val e = load("load\nfirst\nno such file")
        assertNull(e.text)
        assertEquals("Couldn't load Qwen. (no such file)", e.message)
    }
}

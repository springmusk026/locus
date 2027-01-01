package dev.locus.core.ondevice

import dev.locus.core.llm.LlmErrorText
import dev.locus.core.llm.LlmException

/**
 * The chat's on-device model can't answer here, so the way out is another model. Each carries its words as data
 * ([LlmException.text]): the chat says them in the user's language and offers Switch model
 * (docs/design/provider-failures.md).
 */
internal object OnDeviceRefusals {
    fun importedModelDeleted(): LlmException = refusal(LlmErrorText(LlmErrorText.Kind.IMPORTED_MODEL_DELETED))

    fun beingDeleted(): LlmException = refusal(LlmErrorText(LlmErrorText.Kind.MODEL_BEING_DELETED))

    /** A reply that was stopped still holds the engine ([StoppableReplies]). */
    fun notResponding(): LlmException = refusal(LlmErrorText(LlmErrorText.Kind.MODEL_NOT_RESPONDING))

    fun tooLarge(name: String, needBytes: Long, memory: DeviceMemory): LlmException = refusal(tooLargeText(name, needBytes, memory))

    /** Also what Settings says before a model like that is loaded ([dev.locus.core.ondevice.gguf.GgufMemory.warning]). */
    fun tooLargeText(name: String, needBytes: Long, memory: DeviceMemory): LlmErrorText = LlmErrorText(
        LlmErrorText.Kind.MODEL_TOO_LARGE,
        listOf(name, MemoryGate.gb(needBytes / MemoryGate.GIB), MemoryGate.gb(memory.totalBytes / MemoryGate.GIB)),
    )

    private fun refusal(text: LlmErrorText) = LlmException(text.english, text = text)
}

package dev.locus.core.ondevice.gguf

import dev.locus.core.llm.AssistantTurn
import dev.locus.core.llm.ChatEvent
import dev.locus.core.llm.ChatModel
import dev.locus.core.llm.ChatRequest
import dev.locus.core.llm.LlmErrorText
import dev.locus.core.llm.LlmException
import dev.locus.core.llm.LlmFailure
import dev.locus.core.model.ApiFormat
import dev.locus.core.model.Part
import dev.locus.core.model.PowerPolicy
import dev.locus.core.model.TokenUsage
import dev.locus.core.ondevice.Accelerator
import dev.locus.core.ondevice.HeatStop
import dev.locus.core.ondevice.LIGHT_CPU_THREADS
import dev.locus.core.ondevice.onDeviceStopReason
import dev.locus.core.ondevice.LIGHT_MAX_OUTPUT_TOKENS
import dev.locus.core.ondevice.OnDeviceEngines
import dev.locus.core.ondevice.TurnSpeed
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Adapts llama.cpp to the agent's [ChatModel]. Each step sends the whole transcript, as for a cloud
 * model; llama.cpp renders it with the model's template and reuses the KV cache for the prefix it has
 * already seen (locus_llama.cpp), so a step only prefills what's new. Tools are declared when the
 * model's template takes them ([GgufModel.tools]); the agent loop runs them and their approvals.
 *
 * Generation blocks a thread inside JNI, so it runs on the IO pool while this flow streams the deltas.
 * Stop, an error downstream and critical heat all end it the same way: a flag the native loop and
 * llama.cpp's abort callback check between tokens.
 */
internal class GgufChatModel(private val engines: OnDeviceEngines, private val modelId: String) : ChatModel {

    override val format = ApiFormat.ON_DEVICE

    /** Whether this model's requests declare tools: false for a chat-only model ([GgufModel.callsTools]). */
    fun sendsTools(): Boolean = engines.ggufSendsTools(modelId)

    override fun stream(request: ChatRequest): Flow<ChatEvent> = flow {
        // Already at critical heat: don't load or prefill at all (#585). The stop below only catches heat that rises mid-reply.
        GgufHeat.refusal(engines.conditions.state.value)?.let { throw it }
        engines.withLlama(modelId, request.chatId) { model, handle ->
            // Again once the engine is ours: a wait for another reply or a load can take long enough to get hot.
            GgufHeat.refusal(engines.conditions.state.value)?.let { throw it }
            val light = engines.lightMode.value
            val body = GgufWire.request(request, withTools = model.callsTools, parallelCalls = engines.llamaParallelCalls(modelId)).toByteArray(Charsets.UTF_8)
            val maxTokens = if (light) LIGHT_MAX_OUTPUT_TOKENS else model.contextTokens
            val threads = if (light) LIGHT_CPU_THREADS else engines.llamaThreads
            val stoppedHot = AtomicBoolean(false)
            val stopRequested = AtomicBoolean(false)
            var announced = 0
            var spoke = false
            // Ids made up for this reply: nine letters or digits, seven random then the call's number, never the same in
            // two replies or two chats (#521), and in the form every bundled template accepts (#587).
            val idPrefix = dev.locus.core.llm.CallIds.alnumReplyPrefix()
            // A chat opened again after its model was unloaded: its saved KV cache, so only the new message is read.
            val kv = engines.kvBegin(model, handle, request, withTools = model.callsTools)

            val reply = coroutineScope {
                val deltas = Channel<Pair<Int, String>>(Channel.UNLIMITED)
                // At critical heat, stop decoding now and keep what was written (PowerPolicy.stopLocalGeneration).
                val heatWatch = launch(Dispatchers.Default) {
                    engines.conditions.state.first(PowerPolicy::stopLocalGeneration)
                    stoppedHot.set(true)
                    LlamaNative.nativeCancel(handle)
                }
                // The native call's failure comes back as a value: a failed async child would cancel this
                // scope first, and the cancellation, not GgufErrors' mapping (a context overflow the agent
                // compacts and retries), would reach the agent.
                val result = async(Dispatchers.IO) {
                    try {
                        runCatching {
                            LlamaNative.nativeGenerate(handle, body, maxTokens, threads) { kind, utf8 ->
                                // nativeGenerate clears the cancel flag as it starts, so a Stop that landed just
                                // before can be lost; the next token then ends it from here. A heat stop is cancelled
                                // again instead, so the native loop ends as "cancelled" and keeps what was written (#585).
                                if (stopRequested.get()) throw StopRequested()
                                if (stoppedHot.get()) LlamaNative.nativeCancel(handle)
                                deltas.trySend(kind to String(utf8, Charsets.UTF_8))
                            }
                        }
                    } finally {
                        // The reply is over: heat from now on doesn't cut it off (#585).
                        heatWatch.cancel()
                        deltas.close()
                    }
                }
                try {
                    for ((kind, text) in deltas) {
                        if (!spoke) engines.firstToken.over()
                        spoke = true
                        when (kind) {
                            LlamaNative.DELTA_CONTENT -> emit(ChatEvent.TextDelta(text))
                            LlamaNative.DELTA_REASONING -> emit(ChatEvent.ReasoningDelta(text))
                            LlamaNative.DELTA_TOOL -> emit(ChatEvent.ToolCallStarted(dev.locus.core.llm.CallIds.alnumId(idPrefix, ++announced), text))
                        }
                    }
                } finally {
                    // Stop pressed (this flow cancelled) or a collector error: end the native loop now.
                    if (!result.isCompleted) {
                        stopRequested.set(true)
                        LlamaNative.nativeCancel(handle)
                    }
                    heatWatch.cancel()
                }
                val bytes = result.await().getOrElse { e ->
                    throw if (e is LlamaNativeException) GgufErrors.generation(model, e) else e
                }
                GgufWire.reply(String(bytes, Charsets.UTF_8))
            }

            if (reply.parseError != null) android.util.Log.w(TAG, "reply of $modelId (${reply.format}) didn't parse: ${reply.parseError.take(300)}")
            var text = reply.content
            var calls = reply.toolCalls.mapIndexed { i, c -> Part.ToolCall(dev.locus.core.llm.CallIds.alnumId(idPrefix, i + 1), c.name, c.arguments) }
            // Heat counts only when it's what ended the native loop: a reply that finished first stays finished (#585).
            val hot = GgufHeat.stoppedHot(stoppedHot.get(), reply.stop)
            if (hot) {
                // A cut-off tool call isn't run; the note says why the reply ends here.
                val note = HeatStop.note(droppedCalls = calls.size)
                calls = emptyList()
                text += note
                emit(ChatEvent.TextDelta(note))
            } else if (reply.stop == GgufHeat.CANCELLED) {
                return@withLlama
            } else if (reply.stop == "error") {
                // llama_decode failed mid-reply (locus_llama.cpp): the reply is cut short, not finished.
                throw LlmException("${model.name} stopped with an error mid-reply. Try again.", retryable = true)
            } else {
                // Calls whose names weren't streamed (a parser that only settled at the end) still show as started.
                for (i in announced until calls.size) emit(ChatEvent.ToolCallStarted(calls[i].id, calls[i].name))
                if (text.isBlank() && calls.isEmpty()) {
                    throw LlmException("${model.name} returned an empty reply. Try again, or rephrase.", retryable = true)
                }
            }

            val prefilled = (reply.promptTokens - reply.reusedTokens).coerceAtLeast(0)
            val speed = TurnSpeed(
                backend = Accelerator.CPU,
                prefillTokens = prefilled.takeIf { it > 0 },
                prefillPerSecond = rate(prefilled, reply.prefillMs),
                decodeTokens = reply.generatedTokens.takeIf { it > 0 },
                decodePerSecond = rate(reply.generatedTokens, reply.decodeMs),
                measured = true,
            )
            engines.recordTurn(text, speed)
            android.util.Log.i(
                TAG,
                "turn done: $modelId format=${reply.format} prompt=${reply.promptTokens} reused=${reply.reusedTokens} " +
                    "generated=${reply.generatedTokens} prefill=${reply.prefillMs.toLong()}ms decode=${reply.decodeMs.toLong()}ms " +
                    "stop=${reply.stop} calls=${calls.size} light=$light threads=$threads",
            )
            emit(
                ChatEvent.Completed(
                    AssistantTurn(
                        text = text,
                        toolCalls = calls,
                        // Stopped for heat is cut off too, like the length and context limits.
                        stopReason = onDeviceStopReason(
                            hasCalls = calls.isNotEmpty(),
                            cutOff = hot || reply.stop == "length" || reply.stop == "context",
                        ),
                        format = ApiFormat.ON_DEVICE,
                        rawPayload = null,
                        usage = TokenUsage(input = reply.promptTokens, output = reply.generatedTokens, cacheRead = reply.reusedTokens),
                    ),
                ),
            )
            engines.kvEnd(kv, KvTurnEnd(reply.stop, stoppedHot = hot, hasCalls = calls.isNotEmpty(), cachedTokens = reply.promptTokens + reply.generatedTokens))
        }
    }.flowOn(engines.dispatcher).let(engines.stoppable::of)

    /** Thrown from the sink to end a generation whose Stop the native cancel flag missed. */
    private class StopRequested : RuntimeException("stopped")

    private fun rate(tokens: Int, millis: Double): Double? = if (tokens <= 0 || millis <= 0.0) null else tokens * 1000.0 / millis

    private companion object {
        const val TAG = "LocusGguf"
    }
}

/** What each llama.cpp failure means to the user. */
internal object GgufErrors {
    /**
     * A load that failed for a reason the user can act on carries its words as data, so the chat says it in the user's
     * language and offers Switch model where that helps; llama.cpp's own words are then its [LlmException.rawBody], for
     * the details sheet and Diagnostics (docs/design/provider-failures.md).
     */
    fun load(model: GgufModel, e: LlamaNativeException): LlmException {
        val text = when (e.kind) {
            LlamaNativeException.Kind.ARCH -> LlmErrorText(LlmErrorText.Kind.MODEL_ARCH_UNSUPPORTED, listOf(model.name, model.architecture))
            LlamaNativeException.Kind.CORRUPT -> LlmErrorText(LlmErrorText.Kind.MODEL_FILE_DAMAGED, listOf(model.name))
            LlamaNativeException.Kind.MEMORY -> LlmErrorText(LlmErrorText.Kind.MODEL_OUT_OF_MEMORY, listOf(model.name, "${model.contextTokens / 1024}"))
            else -> null
        }
        if (text != null) return LlmException(text.english, cause = e, rawBody = e.message?.trim()?.take(MAX_NATIVE_CHARS)?.ifEmpty { null }, text = text)
        val detail = e.message?.lineSequence()?.lastOrNull { it.isNotBlank() }?.trim()?.take(200)
        val message = if (e.kind == LlamaNativeException.Kind.TEMPLATE) "${model.name}'s chat template couldn't be used." else "Couldn't load ${model.name}."
        return LlmException(if (detail != null) "$message ($detail)" else message, cause = e)
    }

    /** The most of llama.cpp's log a failure keeps, in characters. */
    private const val MAX_NATIVE_CHARS = 2_000

    fun generation(model: GgufModel, e: LlamaNativeException): LlmException = when (e.kind) {
        LlamaNativeException.Kind.CONTEXT -> LlmException(
            "This chat no longer fits ${model.name}'s ${model.contextTokens / 1024}K context.",
            cause = e,
            kind = LlmFailure.CONTEXT_OVERFLOW,
        )
        LlamaNativeException.Kind.TEMPLATE -> LlmException("${model.name}'s chat template failed on this chat: ${e.message?.take(200)}", cause = e)
        else -> LlmException("On-device model error: ${e.message?.take(300)}", cause = e)
    }
}

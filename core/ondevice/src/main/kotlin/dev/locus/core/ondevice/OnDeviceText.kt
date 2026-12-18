package dev.locus.core.ondevice

import dev.locus.core.llm.ChatRequest
import dev.locus.core.model.Message
import dev.locus.core.model.Part
import dev.locus.core.model.Role
import dev.locus.core.model.ToolSpec

/**
 * The text side of what LiteRT-LM gets for a request, shared by [OnDeviceChatModel] and the "What was
 * sent" viewer: the declared tools and each turn as the model sees it. Photos are named in the text;
 * the model also gets their pixels with the newest user message.
 */
object OnDeviceText {
    /**
     * Small on-device models handle a short tool list far better, and every declared tool costs
     * prefill time on each step. Local models don't use prompt caching, so trimming is free.
     */
    private val ON_DEVICE_TOOLS = setOf(
        "list_files", "read_file", "write_file", "edit_file", "search_files",
        "run_command", "fetch_url", "browser_open", "browser_read",
        "memory_save", "memory_read", "memory_search", "device_calendar_event", "device_alarm",
        "weather", "wikipedia", "web_search", "chat_history_search", "chat_history_read",
        // A chat with tool discovery reaches the tools above that it doesn't load (the phone's apps,
        // weather, Wikipedia) through these two (docs/design/tool-discovery.md).
        dev.locus.core.model.DiscoveryTools.FIND_TOOLS, dev.locus.core.model.DiscoveryTools.CALL_TOOL,
    )

    fun tools(request: ChatRequest): List<ToolSpec> = request.tools.filter { it.name in ON_DEVICE_TOOLS }

    /**
     * The tools [model] really declared for [request], for "What was sent": none for a GGUF model whose
     * template takes no tools (chat only), the focused list otherwise.
     */
    fun declaredTools(model: dev.locus.core.llm.ChatModel, request: ChatRequest): List<ToolSpec> =
        if (model is dev.locus.core.ondevice.gguf.GgufChatModel && !model.sendsTools()) emptyList() else tools(request)

    /** Each message as (role, text): `user`, `model` (its text, then its tool calls) or `tool`. */
    fun turns(request: ChatRequest): List<Pair<String, String>> {
        val lastUser = request.messages.indexOfLast { it.role == Role.USER }
        return request.messages.mapIndexed { i, message ->
            when (message.role) {
                Role.USER -> {
                    val (images, others) = splitImages(message, withImages = i == lastUser)
                    "user" to userNote(message, images, others)
                }
                Role.ASSISTANT -> "model" to (listOf(message.text) + message.toolCalls.map { "[tool call] ${it.name} ${it.argumentsJson}" })
                    .filter { it.isNotEmpty() }.joinToString("\n")
                Role.TOOL -> "tool" to message.toolResults.joinToString("\n") { "${it.toolName}: ${toolText(it)}" }
            }
        }
    }

    /**
     * A tool result as on-device models read it: text only. A result with images (view_image, from another
     * model of the chat) says they weren't shown; without images it reads as it always did.
     */
    fun toolText(r: Part.ToolResult): String {
        val text = if (r.isError) "Error: ${r.content}" else r.content
        return dev.locus.core.llm.toolImagesNotShown(r.images)?.let { "$text\n$it" } ?: text
    }

    /** The photos sent as pixels (only with the newest user message, and only if still on disk), and the rest. */
    internal fun splitImages(message: Message, withImages: Boolean): Pair<List<Part.Attachment>, List<Part.Attachment>> =
        message.attachments.partition { withImages && it.mimeType.startsWith("image/") && java.io.File(it.path).isFile }

    /**
     * [splitImages] with each photo read through [reader], capped at [MAX_IMAGE_BYTES] (#597): one that can't be read
     * (gone, too large, or only through a link a Linux program put in its place) is named with the other files instead.
     */
    internal fun readImages(
        message: Message,
        withImages: Boolean,
        reader: dev.locus.core.llm.AttachmentReader,
    ): Pair<List<Pair<Part.Attachment, ByteArray>>, List<Part.Attachment>> {
        val (images, others) = splitImages(message, withImages)
        val read = images.map { it to reader.read(java.io.File(it.path), MAX_IMAGE_BYTES) }
        return read.mapNotNull { (a, bytes) -> bytes?.let { a to it } } to others + read.filter { it.second == null }.map { it.first }
    }

    /** The largest photo sent to an on-device model as pixels. */
    internal const val MAX_IMAGE_BYTES = 20L * 1024 * 1024

    internal fun userNote(message: Message, images: List<Part.Attachment>, others: List<Part.Attachment>): String =
        (others.map { "[Attached file: ${it.workspacePath} (${it.mimeType}). It is in the workspace.]" } +
            images.map { "[Photo ${it.workspacePath} is shown above.]" } + message.text).joinToString("\n")
}

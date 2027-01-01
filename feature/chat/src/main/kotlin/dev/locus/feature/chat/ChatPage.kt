package dev.locus.feature.chat

import dev.locus.core.integrations.publish.AiMarks
import dev.locus.core.integrations.publish.PublishPage
import dev.locus.core.model.Part
import org.intellij.markdown.IElementType
import org.intellij.markdown.MarkdownElementTypes
import org.intellij.markdown.MarkdownTokenTypes
import org.intellij.markdown.ast.ASTNode
import org.intellij.markdown.ast.getTextInNode
import org.intellij.markdown.flavours.gfm.GFMFlavourDescriptor
import org.intellij.markdown.html.GeneratingProvider
import org.intellij.markdown.html.HtmlGenerator
import org.intellij.markdown.parser.LinkMap
import org.intellij.markdown.parser.MarkdownParser

/** The words of a published chat page, in the app's language (from string resources). */
internal data class PageLabels(
    val you: String = "You",
    val locus: String = "Locus",
    /** "%1$s · Published from Locus", with the chat's date. */
    val subtitle: String = "%1\$s · Published from Locus",
    val noDate: String = "Published from Locus",
    val summarised: String = "Earlier messages were summarised here.",
    val nothingNew: String = "Locus looked again and found nothing new.",
    /** "You ran the blocked call anyway: %1$s". */
    val ranAnyway: String = "You ran the blocked call anyway: %1\$s",
    /** "Attached: %1$s". */
    val attached: String = "Attached: %1\$s",
    /** "Sent %1$s". */
    val sent: String = "Sent %1\$s",
    val result: String = "Result",
    val memoryHidden: String = "Memory isn't published.",
    /** The step line of any memory tool: never its topic or what was searched for. */
    val memoryStep: String = "Used memory",
    /** "Proposed a plan: %1$s". */
    val plan: String = "Proposed a plan: %1\$s",
    /** "Changed %1$s". */
    val changed: String = "Changed %1\$s",
    /** "AI wrote the parts marked %1$s.", with [locus]. */
    val ai: String = "AI wrote the parts marked %1\$s.",
)

/** A built chat page: the whole document, how many secrets were taken out, and how many pictures it holds. */
internal data class BuiltPage(val html: String, val removed: Int, val images: Int)

/**
 * A chat as one static web page (docs/design/publish.md), built from the rows the chat shows: the
 * active branch, the user's and Locus's words, and each run of steps as a short list. Never in it:
 * reasoning, the system prompt, memory, helper transcripts, and (unless [includeToolResults]) any tool
 * output. A memory tool's step says only that memory was used; its topic, search and result stay out even then.
 *
 * Safety, in order: every piece of text goes through [PublishPage.Scrubber] first; plain text is then
 * escaped ([PublishPage.escape]); Markdown is rendered with raw HTML escaped (it shows as text, as in the
 * chat) and the result is cut to an allowlist ([PublishPage.sanitize]); the page carries a CSP with no
 * scripts and no network ([PublishPage.CHAT_CSP]). Pictures go in as `data:` URLs from [image].
 *
 * Each part a model wrote (a reply, a plan, narration between steps) is marked as AI-written with its model's id
 * ([AiMarks], docs/design/ai-marks.md); what the user wrote and Locus's own step lines aren't.
 */
internal object ChatPage {

    fun build(
        title: String,
        date: String?,
        items: List<ChatItem>,
        labels: PageLabels,
        includeToolResults: Boolean,
        scrubber: PublishPage.Scrubber,
        image: (Part.Attachment) -> String?,
        lang: String = "en",
        /** A model's own picture for the page; one it has no copy of is named instead. */
        replyImage: (Part.Attachment) -> String? = image,
    ): BuiltPage {
        var removed = 0
        var images = 0
        fun clean(text: String): String = scrubber.scrub(text).also { removed += it.removed }.text
        fun plain(text: String) = PublishPage.escape(clean(text))
        fun md(text: String) = PublishPage.sanitize(markdownToHtml(clean(text)))
        fun picture(a: Part.Attachment, read: (Part.Attachment) -> String? = image): String? {
            if (!a.mimeType.lowercase().startsWith("image/") || a.mimeType.contains("svg")) return null
            val data = read(a) ?: return null
            images++
            return "<img src=\"$data\" alt=\"${plain(a.name)}\">"
        }

        val aiParts = mutableListOf<AiMarks.AiPart>()
        fun aiAttributes(model: String?): String {
            val part = AiMarks.AiPart("ai-${aiParts.size + 1}", AiMarks.publicModel(model?.let(::clean)))
            aiParts += part
            return AiMarks.attributes(part)
        }

        val body = StringBuilder()
        var speaker: String? = null
        var steps = StringBuilder()
        fun flushSteps() {
            if (steps.isNotEmpty()) body.append("<ul class=\"steps\">").append(steps).append("</ul>\n")
            steps = StringBuilder()
        }
        fun open(who: String, css: String) {
            if (speaker == who) return
            flushSteps()
            if (speaker != null) body.append("</div></section>\n")
            speaker = who
            body.append("<section class=\"turn ").append(css).append("\"><p class=\"who\">").append(PublishPage.escape(who)).append("</p><div class=\"body\">\n")
        }
        fun close() {
            flushSteps()
            if (speaker != null) body.append("</div></section>\n")
            speaker = null
        }
        fun block(html: String) {
            flushSteps()
            body.append(html).append('\n')
        }
        fun named(files: List<Part.Attachment>) {
            if (files.isNotEmpty()) block("<p class=\"files\">" + plain(labels.attached.format(files.joinToString(", ") { it.name })) + "</p>")
        }
        fun aiBlock(html: String, model: String?) = block("<div class=\"ai\"" + aiAttributes(model) + ">" + html + "</div>")
        fun step(html: String, attributes: String = "") {
            steps.append("<li").append(attributes).append('>').append(html).append("</li>")
        }

        items.forEach { item ->
            when (item) {
                is ChatItem.User -> if (item.ranAnyway != null) {
                    close()
                    block("<p class=\"note\">" + plain(labels.ranAnyway.format(item.ranAnyway.lineSequence().joinToString(" "))) + "</p>")
                } else {
                    close()
                    open(labels.you, "user")
                    if (item.quotes.isNotEmpty()) block(md(dev.locus.core.agent.QuoteWords.markdown(item.quotes, "")))
                    if (item.text.isNotBlank()) block(md(item.text))
                    val pictures = item.attachments.mapNotNull { picture(it) }
                    if (pictures.isNotEmpty()) block("<p>" + pictures.joinToString(" ") + "</p>")
                    val others = item.attachments.filter { a -> !a.mimeType.lowercase().startsWith("image/") || a.mimeType.contains("svg") }
                    named(others)
                }
                is ChatItem.Checkpoint -> {
                    close()
                    block("<p class=\"note\">" + PublishPage.escape(labels.summarised) + "</p>")
                }
                is ChatItem.Assistant -> {
                    val text = if (item.text.isBlank()) "" else md(if (item.nothingNew) labels.nothingNew else item.text)
                    val pictures = item.pictures.shownPictures().map { it to picture(it, replyImage) }
                    val onPage = pictures.mapNotNull { it.second }
                    val html = text + if (onPage.isEmpty()) "" else "<p>" + onPage.joinToString(" ") + "</p>"
                    if (html.isNotEmpty() || pictures.isNotEmpty()) open(labels.locus, "locus")
                    if (html.isNotEmpty()) aiBlock(html, item.replyModel ?: item.model?.model)
                    named(pictures.filter { it.second == null }.map { it.first })
                }
                is ChatItem.ToolCall -> {
                    open(labels.locus, "locus")
                    val label = if (isMemoryTool(item.name)) PublishPage.escape(labels.memoryStep) else plain(ChatExport.stepLabel(item))
                    val result = item.result
                    if (!includeToolResults || result == null) {
                        step(label)
                    } else {
                        flushSteps()
                        val content = if (isMemoryTool(item.name)) PublishPage.escape(labels.memoryHidden) else plain(result.content.take(MAX_RESULT_CHARS).let { if (result.content.length > MAX_RESULT_CHARS) "$it\n…" else it })
                        // The step's pictures as its row shows them: the model's, then those only the user saw (a connector's).
                        val shown = result.images + result.extras.filterIsInstance<dev.locus.core.model.ToolExtra.Picture>().map { it.image }
                        val pictures = if (isMemoryTool(item.name)) emptyList() else shown.mapNotNull { picture(it) }
                        block(
                            "<details><summary>$label</summary><p class=\"who\">${PublishPage.escape(labels.result)}</p><pre><code>$content</code></pre>" +
                                (if (pictures.isEmpty()) "" else "<p>" + pictures.joinToString(" ") + "</p>") + "</details>",
                        )
                    }
                }
                is ChatItem.Note -> {
                    open(labels.locus, "locus")
                    // Narration is the model's; "You ran the blocked call anyway", an approved proposal and a rule's run are Locus's words.
                    val attributes = if (item.byModel) aiAttributes(null) else ""
                    step(plain((if (item.ranAnyway) labels.ranAnyway.format(item.text) else item.text).lineSequence().joinToString(" ").take(300)), attributes)
                }
                is ChatItem.Plan -> {
                    open(labels.locus, "locus")
                    aiBlock(
                        "<p>" + plain(labels.plan.format(item.plan.title)) + "</p><ol>" +
                            item.plan.steps.joinToString("") { "<li>" + plain(it) + "</li>" } + "</ol>",
                        item.plannedBy?.model,
                    )
                }
                is ChatItem.SentFile -> {
                    open(labels.locus, "locus")
                    step(plain(labels.sent.format(item.path.substringAfterLast('/'))))
                }
                is ChatItem.Verification -> {
                    open(labels.locus, "locus")
                    step(plain(ChatExport.stepLabel(item.call)))
                }
                is ChatItem.Changes -> if (item.files.isNotEmpty()) {
                    open(labels.locus, "locus")
                    item.files.forEach { f -> step(plain(labels.changed.format(f.path))) }
                }
                // Reasoning stays private; drafts, receipts and turn ends are the app's own bookkeeping.
                is ChatItem.Thought, is ChatItem.TurnEnd, is ChatItem.ProviderDraft, is ChatItem.TaskDraft, is ChatItem.FollowUpSet, is ChatItem.Receipt, is ChatItem.Noted -> Unit
            }
        }
        close()
        val heading = clean(title.lineSequence().firstOrNull().orEmpty().ifBlank { "Chat" })
        val subtitle = date?.let { labels.subtitle.format(it) } ?: labels.noDate
        return BuiltPage(PublishPage.chatDocument(heading, subtitle, body.toString(), lang, aiParts, labels.ai.format(labels.locus)), removed, images)
    }

    /** Memory is the user's private notes about themselves; it never goes on a page. */
    private fun isMemoryTool(name: String) = name.startsWith("memory_")

    /**
     * Markdown (GitHub flavour) to HTML, with raw HTML escaped so it shows as text: an `<script>` or
     * `<img onerror>` in a reply can't become markup. [PublishPage.sanitize] runs on the result too.
     */
    fun markdownToHtml(markdown: String): String {
        val flavour = GFMFlavourDescriptor()
        val tree = MarkdownParser(flavour).buildMarkdownTreeFromString(markdown)
        val providers: MutableMap<IElementType, GeneratingProvider> = flavour.createHtmlGeneratingProviders(LinkMap.buildLinkMap(tree, markdown), null).toMutableMap()
        providers[MarkdownElementTypes.HTML_BLOCK] = EscapedHtml(block = true)
        providers[MarkdownTokenTypes.HTML_TAG] = EscapedHtml(block = false)
        return HtmlGenerator(markdown, tree, providers, true).generateHtml()
    }

    private class EscapedHtml(private val block: Boolean) : GeneratingProvider {
        override fun processNode(visitor: HtmlGenerator.HtmlGeneratingVisitor, text: String, node: ASTNode) {
            val escaped = PublishPage.escape(node.getTextInNode(text).toString())
            visitor.consumeHtml(if (block) "<p>" + escaped.replace("\n", "<br>") + "</p>" else escaped)
        }
    }

    private const val MAX_RESULT_CHARS = 4_000
}

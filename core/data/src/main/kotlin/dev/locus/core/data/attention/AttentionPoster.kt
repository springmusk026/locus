package dev.locus.core.data.attention

import dev.locus.core.data.acp.AcpElicitAnswer
import dev.locus.core.data.acp.AcpElicitField
import dev.locus.core.data.acp.AcpElicitValue
import dev.locus.core.data.acp.AcpElicitation

/** Where [AttentionPoster]'s notifications go: Android's notification manager, or a fake in tests. */
interface AttentionSink {
    /** Whether Locus may post notifications at all (the user can turn them off). */
    fun enabled(): Boolean

    /**
     * Posts or updates [item]'s notification; [alert]: sound and heads-up (the first time only). [brief]: it only
     * alerts, then times out on its own (the Live Update carries the buttons).
     */
    fun show(item: AttentionItem, alert: Boolean, brief: Boolean = false)

    /** Removes the notification of the item with [key]. */
    fun cancel(key: String)

    /** The group's summary for [items] (from two on, until the last one goes); empty: none. */
    fun summary(items: List<AttentionItem>)
}

/**
 * Keeps one notification per [AttentionItem] (docs/design/needs-you.md, "Notifications"): a new item is posted and
 * alerts once, a changed one is updated quietly, and one that leaves the list (answered anywhere, withdrawn, the turn
 * or the process ended) is cancelled at once. Nothing is posted while Locus is on screen: the waiting banner says it
 * there, and the posted ones are taken down. Back in the background they come back without alerting again.
 *
 * The one the Live Update offers buttons for ([update]'s `covered`) isn't kept twice. But a Live Update is a
 * low-importance notification and never alerts, so an item it covers before it ever alerted is posted once on the
 * high channel, briefly: it sounds and peeks, then times out, leaving the Live Update's buttons.
 */
class AttentionPoster(private val sink: AttentionSink) {
    private val shown = LinkedHashMap<String, Attention>()

    /** Keys that alerted once: they never alert again while they stay on the list. */
    private val alerted = HashSet<String>()
    private var summarized: List<String> = emptyList()

    /** Keys posted only to alert, while the Live Update covers them. */
    private val brief = HashSet<String>()

    /** Keys [remind] asked to post again: each alerts once more, quiet or not. */
    private val reminded = HashSet<String>()

    /** Keys [remind] alerted for already, while they wait and Locus stays off screen: a later refusal doesn't alert. */
    private val remindedOnce = HashSet<String>()

    /** Brings the notifications in line with [items]; [force] re-posts every shown one (the lock's settings changed). */
    @Synchronized
    fun update(items: List<AttentionItem>, appVisible: Boolean, covered: String? = null, force: Boolean = false) {
        val listed = items.mapTo(HashSet()) { it.key }
        alerted.retainAll(listed)
        reminded.retainAll(listed)
        remindedOnce.retainAll(listed)
        // On screen, the chat itself is where it's answered: no extra alert for it later.
        if (appVisible) {
            reminded.clear()
            remindedOnce.clear()
        }
        val posting = if (appVisible || !sink.enabled()) emptyList() else items
        val wanted = posting.filter { it.key != covered }
        val keys = wanted.mapTo(HashSet()) { it.key }
        shown.keys.filter { it !in keys }.forEach { key ->
            sink.cancel(key)
            shown.remove(key)
        }
        alertCovered(posting.firstOrNull { it.key == covered }, keys)
        for (item in wanted) {
            if (!force && shown[item.key] == item.attention) continue
            sink.show(item, alert = alerts(item))
            alerted += item.key
            reminded -= item.key
            shown[item.key] = item.attention
        }
        // Once posted it stays until the last one is answered: taken down earlier, Android takes the group's others with it.
        val summary = if (wanted.size >= 2 || summarized.isNotEmpty()) wanted else emptyList()
        val now = summary.map { it.key }
        if (now != summarized || (force && now.isNotEmpty())) {
            sink.summary(summary)
            summarized = now
        }
    }

    /**
     * The brief alert for [item], the covered one, the first time it's seen; a brief one that left the list (or that
     * now has its own lasting notification, among [keys]) is taken down.
     */
    private fun alertCovered(item: AttentionItem?, keys: Set<String>) {
        brief.filter { it != item?.key }.forEach { key ->
            if (key !in keys) sink.cancel(key)
            brief.remove(key)
        }
        if (item == null || !alerts(item)) return
        sink.show(item, alert = true, brief = true)
        alerted += item.key
        reminded -= item.key
        brief += item.key
    }

    /** Whether posting [item] now sounds and peeks: the first time (unless it's quiet), or once more after [remind]. */
    private fun alerts(item: AttentionItem): Boolean = item.key in reminded || (item.key !in alerted && !item.quiet)

    /**
     * [key]'s answer from its notification was refused until the unlock ([NotificationAnswerGate]): the next [update]
     * posts it again, so its tap can open the chat. The first time it alerts once more, and true says so: the caller
     * takes the old one down first. A later refusal for the same key reposts it quietly (false).
     */
    @Synchronized
    fun remind(key: String): Boolean {
        shown.remove(key)
        if (!remindedOnce.add(key)) return false
        brief.remove(key)
        reminded += key
        return true
    }

    /** [key]'s notification was taken down from outside (its button found nothing to answer): the next [update] posts it again if it still waits. */
    @Synchronized
    fun forget(key: String) {
        shown.remove(key)
    }

    /** What is posted now, by key (for tests). */
    @Synchronized
    fun posted(): Set<String> = shown.keys.toSet()
}

/**
 * How a coding agent's question (a form) can be answered from its notification: its single-choice field's options
 * as buttons, and Reply into its one text field. A form with anything else that must be filled in opens the chat.
 * At most three actions fit: every option when there's no Reply and three or fewer, else two and Reply. Pure.
 */
data class QuestionReplies(
    val choice: AcpElicitField.Choice? = null,
    /** How many of [choice]'s options are buttons. */
    val buttons: Int = 0,
    /** The field Reply fills in; null: no Reply. */
    val reply: AcpElicitField.Text? = null,
) {
    /** Every option is a button, so the text doesn't need to list them. */
    val allButtons: Boolean get() = choice != null && buttons == choice.options.size

    /** The answer for the [index]th option's button; null when it doesn't make a valid answer. */
    fun choose(request: AcpElicitation, index: Int): AcpElicitAnswer.Accept? {
        val field = choice ?: return null
        val option = field.options.getOrNull(index)?.takeIf { index < buttons }
        return option?.let { valid(request, request.defaults() + (field.name to AcpElicitValue.Text(it.value))) }
    }

    /** The answer for Reply with [text]; null when it doesn't make a valid answer (the notification then opens the chat). */
    fun reply(request: AcpElicitation, text: String): AcpElicitAnswer.Accept? {
        val field = reply ?: return null
        return valid(request, request.defaults() + (field.name to AcpElicitValue.Text(text.trim())))
    }

    private fun valid(request: AcpElicitation, content: Map<String, AcpElicitValue>): AcpElicitAnswer.Accept? =
        AcpElicitAnswer.Accept(content.filterValues { !it.empty }).takeIf { request.problems(content).isEmpty() }

    companion object {
        private const val MAX_ACTIONS = 3

        /** What [request]'s notification can offer. */
        fun of(request: AcpElicitation): QuestionReplies =
            if (request.mode == AcpElicitation.Mode.FORM && request.answerable) ofForm(request) else QuestionReplies()

        private fun ofForm(request: AcpElicitation): QuestionReplies {
            val choices = request.fields.filterIsInstance<AcpElicitField.Choice>()
            val texts = request.fields.filterIsInstance<AcpElicitField.Text>()
            val choice = choices.singleOrNull()
            val text = texts.singleOrNull()
            // Anything else the form needs (a number, a switch, a second choice) has to be filled in in the chat.
            val others = request.fields.filter { it != choice && it != text }
            if (others.any { it.required && it.default == null }) return QuestionReplies()
            val reply = text?.takeIf { choice == null || !choice.required || choice.default != null }
            val canChoose = choice != null && (text == null || !text.required || text.default != null)
            val buttons = if (canChoose && choice != null) minOf(choice.options.size, if (reply != null) MAX_ACTIONS - 1 else MAX_ACTIONS) else 0
            return QuestionReplies(choice.takeIf { canChoose }, buttons, reply)
        }
    }
}

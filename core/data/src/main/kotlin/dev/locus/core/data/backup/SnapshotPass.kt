package dev.locus.core.data.backup

/** What [SnapshotPass]es learn about each chat: where what its model sees first changed, and what connector cleaning removed. */
internal class ChatChanges {
    /** By chat: the seq of the first message whose model-visible content changed; [Long.MIN_VALUE] for its system prompt. */
    private val first = mutableMapOf<String, Long>()

    /** By chat: what connector cleaning took out of its calls, to take out of the rest of it too. */
    val removed = linkedMapOf<String, MutableSet<String>>()

    fun note(chat: String, seq: Long) {
        if ((first[chat] ?: Long.MAX_VALUE) > seq) first[chat] = seq
    }

    /** Whether something the model sees changed in [chat] before the message [seq]. */
    fun before(chat: String, seq: Long): Boolean = (first[chat] ?: Long.MAX_VALUE) < seq
}

/**
 * One pass of [SnapshotCleaner] over the snapshot with one [BackupText]: every row ([all]), or one chat's
 * ([chat]: its conversation, messages, Activity and proposals), each cleaned column by its [ColumnRule].
 */
internal class SnapshotPass(private val db: SnapshotDb, private val t: BackupText, private val chats: ChatChanges) {
    fun all() {
        conversations(null)
        messages(null)
        GENERIC.filter(db::has).forEach { table(it, null) }
    }

    fun chat(id: String) {
        conversations(id)
        messages(id)
        CHAT_TABLES.forEach { table(it, id) }
    }

    /** A chat's title and system prompt; a changed system prompt changes what the model sees from its start. */
    private fun conversations(id: String?) {
        db.rows("conversations", listOf("id", "title", "systemPrompt"), id?.let { "id" to it }) { rowid, (chat, title, prompt) ->
            val changes = linkedMapOf<String, String?>()
            title?.let(t::text)?.takeIf { it != title }?.let { changes["title"] = it }
            prompt?.let(t::text)?.takeIf { it != prompt }?.let { changes["systemPrompt"] = it }
            if ("systemPrompt" in changes && chat != null) chats.note(chat, Long.MIN_VALUE)
            if (changes.isNotEmpty()) db.update("conversations", rowid, changes)
        }
    }

    /**
     * Each message's parts and search text cleaned. Its raw payload goes when it holds what the cleaning takes out, or
     * when the parts changed (it repeats them); an Anthropic one after a change in its chat loses its thinking blocks.
     */
    private fun messages(chat: String?) {
        val columns = listOf("conversationId", "role", "format", "partsJson", "rawPayload", "searchText")
        db.rows("messages", columns, chat?.let { "conversationId" to it }, ::message)
    }

    /** One message's row: conversation, role, format, parts, raw payload and search text, in that order. */
    private fun message(seq: Long, v: List<String?>) {
        val conversation = v[0]
        val parts = v[3]
        val raw = v[4]
        val search = v[5]
        val newParts = parts?.let { BackupParts.clean(it, t) }
        val partsChanged = newParts != parts
        // Only what the model sees counts for later turns: not the reasoning shown, nor a result's extras.
        val seen = partsChanged && BackupParts.seenChanged(parts.orEmpty(), newParts.orEmpty())
        val newRaw = raw?.let { payload(it, seen, seq, v) }
        if (conversation != null && (seen || newRaw != raw)) chats.note(conversation, seq)
        drain(conversation)
        val changes = linkedMapOf<String, String?>()
        if (partsChanged) changes["partsJson"] = newParts
        if (newRaw != raw) changes["rawPayload"] = newRaw
        search?.let(t::text)?.takeIf { it != search }?.let { changes["searchText"] = it }
        if (changes.isNotEmpty()) db.update("messages", seq, changes)
    }

    /** A message's [raw] payload as the backup keeps it: dropped, without its thinking, or as it was. */
    private fun payload(raw: String, seen: Boolean, seq: Long, v: List<String?>): String? {
        val conversation = v[0]
        val anthropic = v[1] == "ASSISTANT" && v[2] == RawPayloads.ANTHROPIC
        val changedBefore = seen || (conversation != null && chats.before(conversation, seq))
        val chat = if (v[2] == RawPayloads.OPENAI_CHAT) RawPayloads.chatCompletions(raw, changedBefore, t) else null
        return when {
            chat != null -> chat.raw
            seen || RawPayloads.holds(raw, t) -> null
            anthropic && conversation != null && chats.before(conversation, seq) -> RawPayloads.withoutThinking(raw)
            else -> raw
        }
    }

    /** Any other table: each cleaned column by its rule. */
    private fun table(name: String, chat: String?) {
        val columns = SnapshotColumns.cleaned(name)
        val rules = SnapshotColumns.TABLES.getValue(name)
        val byChat = "conversationId" in rules
        val read = if (byChat) columns + "conversationId" else columns
        db.rows(name, read, chat?.let { "conversationId" to it }) { rowid, values ->
            val changes = linkedMapOf<String, String?>()
            columns.forEachIndexed { i, column ->
                val value = values[i] ?: return@forEachIndexed
                val cleaned = clean(rules.getValue(column), value)
                if (cleaned != value) changes[column] = cleaned
            }
            SnapshotColumns.CLEARED_WITH[name]?.let { (changed, cleared) -> if (changed in changes) changes[cleared] = null }
            drain(if (byChat) values.last() else null)
            if (changes.isNotEmpty()) db.update(name, rowid, changes)
        }
    }

    private fun clean(rule: ColumnRule, value: String): String = when (rule) {
        ColumnRule.Text -> t.text(value)
        ColumnRule.Own -> t.own(value)
        ColumnRule.Arguments -> t.arguments(value)
        ColumnRule.Diff -> DiffText.clean(value, t)
        else -> value
    }

    /** What connector cleaning removed from this row, noted for its chat's second pass. */
    private fun drain(chat: String?) {
        if (chat != null && t.removed.isNotEmpty()) chats.removed.getOrPut(chat) { linkedSetOf() } += t.removed
        t.removed.clear()
    }

    private companion object {
        /** Every table [all] cleans by its rules alone, in [SnapshotColumns.TABLES]. */
        val GENERIC = SnapshotColumns.TABLES.keys.filter { it !in setOf("conversations", "messages") && SnapshotColumns.cleaned(it).isNotEmpty() }

        /** The tables of one chat's second pass: its Activity and its proposals. */
        val CHAT_TABLES = listOf("audit_log", "proposals")
    }
}

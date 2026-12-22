package dev.locus.core.agent.home

import dev.locus.core.agent.SecretScrubber
import dev.locus.core.model.HiddenText
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.security.MessageDigest

/**
 * "About you": what Locus has noted about the user from their own words, one fact per line, in
 * `agent-home/PROFILE.md` (docs/design/learning.md). Separate from USER.md, which the user writes and
 * the agent can't change. Small on purpose: at most [MAX_CHARS] characters, so a full profile makes
 * the agent merge or drop lines instead of growing.
 *
 * Each line's origin (who wrote it, in which chat, when) is kept beside it in `.profile.json` and
 * never shown to the model. A line with no origin was written outside Locus: it isn't used in any
 * prompt until the user keeps it in Library.
 */
object LearnedProfile {
    /** The memory topic memory_save and memory_read use for the profile (its slug is [SLUG]). */
    const val TOPIC = dev.locus.core.model.MemoryLink.PROFILE_TOPIC
    val SLUG: String = AgentHome.memorySlug(TOPIC)

    /** The whole profile: the characters of its lines, one newline each. */
    const val MAX_CHARS = 2_500

    /** One fact per line, at most this long (like a memory index line). */
    const val MAX_LINE = 150

    /** The prompt block's tag (and the topic's spelling in it). */
    const val TAG = "learned_profile"

    const val FILE = "PROFILE.md"

    /** Whether a memory topic name means the profile. */
    fun isTopic(topic: String): Boolean = AgentHome.memorySlug(topic) == SLUG

    /** The characters [lines] take: each line and its newline. */
    fun size(lines: List<String>): Int = lines.sumOf { it.length + 1 }

    /**
     * The lines of a note the agent wrote ([content]): Markdown list items or plain lines, cleaned of
     * hidden characters, each on one line. Headings and blank lines are left out; repeats are kept once.
     */
    fun linesOf(content: String): List<String> = content.lineSequence()
        .map { HiddenText.clean(it).text }
        .map { it.trim() }
        .filter { it.isNotEmpty() && !it.startsWith("#") }
        .map { it.replace(BULLET, "").replace(SPACES, " ").trim() }
        .filter { it.isNotEmpty() }
        .distinct()
        .toList()

    /** What is wrong with one line: too long, or it looks like a secret. Null when it may be kept. */
    fun lineProblem(line: String, knownSecrets: Collection<String> = emptyList()): Problem? = when {
        line.isBlank() -> Problem.Empty
        line.length > MAX_LINE -> Problem.TooLong(line)
        looksSecret(line, knownSecrets) -> Problem.Secret(line)
        else -> null
    }

    /** What is wrong with a whole profile: the first bad line, or the size. Null when it may be saved. */
    fun problem(lines: List<String>, knownSecrets: Collection<String> = emptyList()): Problem? {
        lines.firstNotNullOfOrNull { lineProblem(it, knownSecrets) }?.let { return it }
        val size = size(lines)
        return if (size > MAX_CHARS) Problem.Full(size) else null
    }

    /**
     * Whether [line] holds something that must never go into every prompt: a value from the vault
     * ([knownSecrets]), a key or token by its shape or label ([SecretScrubber]), a card number, an IBAN
     * or a one-time code.
     */
    fun looksSecret(line: String, knownSecrets: Collection<String> = emptyList()): Boolean =
        SecretScrubber(knownSecrets).scrub(line) != line ||
            CARD.findAll(line).any { luhn(it.value.filter(Char::isDigit)) } ||
            IBAN.findAll(line.uppercase()).any { m -> m.value.count(Char::isDigit) >= IBAN_DIGITS } ||
            OTP.containsMatchIn(line)

    /** Why a profile (or one line of it) can't be saved. [english] is what the model is told. */
    sealed interface Problem {
        val english: String

        data object Empty : Problem {
            override val english get() = "A line is empty."
        }

        data class TooLong(val line: String) : Problem {
            override val english get() = "Each line holds one fact in at most $MAX_LINE characters; this one has ${line.length}: “${line.take(60)}…”. Shorten or split it."
        }

        data class Secret(val line: String) : Problem {
            override val english get() = "A line looks like a password, key, card number or code: “${line.take(40)}…”. Never save secrets; leave it out."
        }

        data class Full(val size: Int) : Problem {
            override val english get() = "The profile holds at most $MAX_CHARS characters, and this would be $size. Merge lines that say the same thing, " +
                "drop ones that no longer matter, and save again."
        }
    }

    private val BULLET = Regex("""^(?:[-*•+]|\d{1,3}[.)])\s+""")
    private val SPACES = Regex("""\s+""")

    /** 13 to 19 digits, spaces or dashes between groups. */
    private val CARD = Regex("""(?<![\d])(?:\d[ -]?){12,18}\d(?![\d])""")

    /** Two letters, two check digits, then groups of four letters and digits (the last may be shorter), spaces optional. */
    private val IBAN = Regex("""\b[A-Z]{2}\d{2}(?: ?[A-Z0-9]{4}){2,7}(?: ?[A-Z0-9]{1,4})?\b""")

    /** An IBAN is mostly digits; a model name and a year ("GT86 2019 MODEL") isn't one. */
    private const val IBAN_DIGITS = 10

    /** "code 123456", "OTP: 4821", "PIN 1234", "2FA code is 774 211". */
    private val OTP = Regex("""(?i)\b(?:otp|one[- ]time (?:code|password)|verification code|2fa(?: code)?|pin|passcode|security code)\b\D{0,12}\d(?:[ -]?\d){3,7}\b""")

    private const val DECIMAL = 10

    /** Card numbers are 13 to 19 digits. */
    private val CARD_LENGTHS = 13..19

    private fun luhn(digits: String): Boolean {
        if (digits.length !in CARD_LENGTHS) return false
        val sum = digits.reversed().mapIndexed { i, c ->
            val d = c - '0'
            // Every second digit from the right is doubled; a two-digit result counts as the sum of its digits.
            if (i % 2 == 1) (d * 2).let { it / DECIMAL + it % DECIMAL } else d
        }.sum()
        return sum % DECIMAL == 0
    }
}

/** Where one line of the profile came from. */
@Serializable
data class ProfileOrigin(
    /** A [MemoryAuthor]: [MemoryAuthor.AGENT] or [MemoryAuthor.REFLECTION] in a chat, [MemoryAuthor.USER] in Library. */
    val by: String,
    val savedAt: Long,
    /** The chat it was noted in; null when the user wrote it in Library. */
    val chatId: String? = null,
)

/** One line of the profile; [origin] null: written outside Locus, unused until the user keeps it. */
data class ProfileLine(val text: String, val origin: ProfileOrigin?) {
    val checked: Boolean get() = origin != null
}

/** What undoing a noted change came to. */
enum class UndoOutcome {
    UNDONE,

    /** Changed since (an edit, a later save, a forget): nothing was undone. */
    CHANGED,

    /** Nothing to undo: already undone, or too old to be kept. */
    GONE,
}

@Serializable
private data class StoredLine(val text: String, val origin: ProfileOrigin? = null)

@Serializable
private data class ProfileUndo(val key: String, val after: String, val before: List<StoredLine>)

@Serializable
private data class ProfileRecord(val lines: List<StoredLine> = emptyList(), val undo: List<ProfileUndo> = emptyList())

private val profileJson = Json { ignoreUnknownKeys = true; prettyPrint = true }

/**
 * The profile on disk ([LearnedProfile]): `PROFILE.md` as the user can read it, and `.profile.json`
 * with each line's origin and the last few agent saves that can still be undone. Every change keeps
 * the old `PROFILE.md` in agent-home's history.
 */
class ProfileStore internal constructor(
    file: File,
    record: File,
    archive: (File, String) -> Unit,
    private val clock: () -> Long,
) {
    private val files = ProfileFiles(file, record, archive)

    /** Every line, in order, with its origin (null: written outside Locus). */
    @Synchronized
    fun lines(): List<ProfileLine> {
        val origins = files.load().lines.associate { it.text to it.origin }
        return files.readFile().map { ProfileLine(it, origins[it]) }
    }

    /** The lines Locus wrote or the user kept: what prompts and memory_read get. */
    fun checkedLines(): List<String> = lines().filter { it.checked }.map { it.text }

    /** The characters the profile takes now. */
    fun size(): Int = LearnedProfile.size(lines().map { it.text })

    /** Lines written outside Locus, waiting for the user's check; an agent's [save] keeps them. */
    fun uncheckedLines(): List<String> = lines().filter { !it.checked }.map { it.text }

    /**
     * Replaces the profile with [lines] (already checked with [LearnedProfile.problem]). Lines that were
     * there keep their origin; new ones get [by], [chatId] and now. With [undoKey] (the chat and call that
     * saved it), the change can be undone while the profile stays as this left it ([undo]).
     */
    @Synchronized
    fun save(lines: List<String>, by: String, chatId: String?, undoKey: String? = null): Saved {
        val before = files.current()
        val kept = before.associateBy { it.text }
        val now = clock()
        val saved = lines.distinct().map { kept[it]?.takeIf { s -> s.origin != null } ?: StoredLine(it, ProfileOrigin(by, now, chatId)) }
        // Lines written outside Locus wait for the user, who keeps or forgets them in Library: the agent never
        // sees them (memory_read leaves them out), so its save keeps them as they are.
        val after = saved + before.filter { it.origin == null && saved.none { s -> s.text == it.text } }
        files.write(after)
        if (undoKey != null) {
            val undo = (files.load().undo.filter { it.key != undoKey } + ProfileUndo(undoKey, files.fingerprint(after), before)).takeLast(MAX_UNDO)
            files.store(ProfileRecord(after, undo))
        }
        return Saved(
            added = after.map { it.text }.filter { it !in kept },
            removed = before.map { it.text }.filter { t -> after.none { it.text == t } },
            size = LearnedProfile.size(after.map { it.text }),
        )
    }

    /** What a [save] changed. */
    data class Saved(val added: List<String>, val removed: List<String>, val size: Int)

    /** Undoes the save [undoKey] made, if the profile is still as it left it. */
    @Synchronized
    fun undo(undoKey: String): UndoOutcome {
        val rec = files.load()
        val entry = rec.undo.firstOrNull { it.key == undoKey }
        return when {
            entry == null -> UndoOutcome.GONE
            files.fingerprint(files.current()) != entry.after -> UndoOutcome.CHANGED
            else -> {
                files.write(entry.before)
                files.store(ProfileRecord(entry.before, rec.undo.filter { it.key != undoKey }))
                UndoOutcome.UNDONE
            }
        }
    }

    /** Which of [keys] could be undone now. */
    @Synchronized
    fun undoable(keys: Collection<String>): Set<String> {
        val rec = files.load()
        val now = files.fingerprint(files.current())
        return rec.undo.filter { it.key in keys && it.after == now }.map { it.key }.toSet()
    }

    /** The user adds a line in Library (checked first). */
    @Synchronized
    fun add(line: String) {
        val before = files.current()
        if (before.any { it.text == line }) return
        files.write(before + StoredLine(line, ProfileOrigin(MemoryAuthor.USER, clock())))
    }

    /**
     * The user edits line [old] into [new] in Library (checked first): it becomes theirs. Keeping a line
     * written outside Locus is an edit to the same text. False when [old] is no longer there.
     */
    @Synchronized
    fun edit(old: String, new: String): Boolean {
        val before = files.current()
        if (before.none { it.text == old }) return false
        val mine = StoredLine(new, ProfileOrigin(MemoryAuthor.USER, clock()))
        files.write(before.mapNotNull { if (it.text == old) mine else it.takeIf { s -> s.text != new } })
        return true
    }

    /** Forgets line [text]; false when it was already gone. */
    @Synchronized
    fun forget(text: String): Boolean {
        val before = files.current()
        if (before.none { it.text == text }) return false
        files.write(before.filter { it.text != text })
        return true
    }

    /** Forgets every line (the old profile stays in history). */
    @Synchronized
    fun clear() = files.clear()

    private companion object {
        const val MAX_UNDO = 30
    }
}

/** `PROFILE.md` and `.profile.json` for [ProfileStore]: reading, writing (archiving the old file), fingerprints. */
private class ProfileFiles(private val file: File, private val record: File, private val archive: (File, String) -> Unit) {
    fun current(): List<StoredLine> {
        val origins = load().lines.associate { it.text to it.origin }
        return readFile().map { StoredLine(it, origins[it]) }
    }

    fun readFile(): List<String> =
        if (!file.isFile) emptyList()
        else file.readText().lineSequence().map { it.trim() }.filter { it.startsWith("- ") }.map { it.removePrefix("- ").trim() }.filter { it.isNotEmpty() }.distinct().toList()

    /** Writes [lines] to both files; undo entries are kept (each checks the profile against what it left). */
    fun write(lines: List<StoredLine>) {
        if (file.exists()) archive(file, HISTORY)
        if (lines.isEmpty()) {
            file.delete()
        } else {
            file.parentFile?.mkdirs()
            writeAtomically(file, HEADER + lines.joinToString("") { "- ${it.text}\n" })
        }
        store(ProfileRecord(lines, load().undo))
    }

    fun load(): ProfileRecord = runCatching {
        if (!record.isFile) ProfileRecord() else profileJson.decodeFromString(ProfileRecord.serializer(), record.readText())
    }.getOrDefault(ProfileRecord())

    fun store(rec: ProfileRecord) {
        if (rec.lines.isEmpty() && rec.undo.isEmpty()) record.delete() else writeAtomically(record, profileJson.encodeToString(ProfileRecord.serializer(), rec))
    }

    fun fingerprint(lines: List<StoredLine>): String =
        MessageDigest.getInstance("SHA-256").digest(lines.joinToString("\n") { it.text }.toByteArray()).joinToString("") { "%02x".format(it) }

    /** Deletes both files, keeping the old profile in history. */
    fun clear() {
        if (file.exists()) archive(file, HISTORY)
        file.delete()
        record.delete()
    }

    private companion object {
        const val HISTORY = "profile"
        const val HEADER = "# About you\n\nWhat Locus noted from what you said in chats. Edit it in Library → Memory → About you.\n\n"
    }
}

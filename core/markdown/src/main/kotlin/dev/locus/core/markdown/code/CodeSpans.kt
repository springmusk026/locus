package dev.locus.core.markdown.code

/** What a piece of code is, and so which colour it gets ([dev.locus.core.designsystem.CodeColors]). */
enum class CodeRole { Keyword, Text, Literal, Comment, Metadata, Punctuation, Mark, Tag, Attribute }

/**
 * The coloured pieces of a text, in order, never overlapping and never touching a piece of the same role. Three numbers
 * each in one array: a long file has several hundred thousand.
 */
class CodeSpans internal constructor(private val packed: IntArray, val size: Int) {
    fun start(i: Int): Int = packed[i * FIELDS]
    fun end(i: Int): Int = packed[i * FIELDS + 1]
    fun role(i: Int): CodeRole = Roles[packed[i * FIELDS + 2]]

    /** The first piece that ends after [offset], or [size]. */
    fun firstAfter(offset: Int): Int {
        var low = 0
        var high = size
        while (low < high) {
            val middle = (low + high) ushr 1
            if (end(middle) <= offset) low = middle + 1 else high = middle
        }
        return low
    }

    /** Collects pieces in order. */
    internal class Builder {
        private var packed = IntArray(INITIAL * FIELDS)
        private var size = 0

        /** Adds [start] until [end]; joined to the piece before when that ends here with the same role. */
        fun add(start: Int, end: Int, role: CodeRole) {
            if (end <= start) return
            val last = (size - 1) * FIELDS
            if (size > 0 && packed[last + 1] == start && packed[last + 2] == role.ordinal) {
                packed[last + 1] = end
                return
            }
            val at = size * FIELDS
            if (at == packed.size) packed = packed.copyOf(packed.size * 2)
            packed[at] = start
            packed[at + 1] = end
            packed[at + 2] = role.ordinal
            size++
        }

        fun build(): CodeSpans = CodeSpans(packed.copyOf(size * FIELDS), size)
    }

    private companion object {
        const val FIELDS = 3
        const val INITIAL = 64
        val Roles = CodeRole.entries.toTypedArray()
    }
}

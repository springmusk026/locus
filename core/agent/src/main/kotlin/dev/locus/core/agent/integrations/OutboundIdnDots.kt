package dev.locus.core.agent.integrations

/**
 * Look-alike dots between two labels in scripts other than Latin, for [OutboundNormal]: `データ。コム/c` or
 * `例子．中国?x` is a host under a top-level domain in another script, which an app may make a link of. A look-alike
 * dot there reads as a dot when what follows it is:
 * - an `xn--` label or a top-level domain that is never an ordinary word ([NEVER_WORDS]), however the label ends;
 * - another known top-level domain in another script ([IDN_TLDS]) that goes on into a path, or into a query, fragment
 *   or port with address text after the `?`, `#` or `:` (an ASCII letter or digit, `%`, `=`, `&` or `/`), since these
 *   are also ordinary words: "下一站。日本?" ends a sentence.
 * CJK prose keeps its full stops: "今日は晴れ。明日は雨。" has no top-level domain after a stop, and "例子。中国" at the
 * end of a sentence can't be told from prose, so it stays.
 */
internal object OutboundIdnDots {
    /** What may follow the top-level domain: a path, query, fragment or port. */
    private const val TLD_END = "/?#:"

    /** Besides ASCII letters and digits, what may follow the `?`, `#` or `:` after such a top-level domain. */
    private const val ADDRESS_TEXT = "%=&/"
    private const val ASCII_MAX = 0x7F

    /**
     * Top-level domains written in other scripts (IANA's root zone), the ones in CJK and Hangul and the common
     * Cyrillic ones. Not every one: those missing are still caught in their `xn--` form.
     */
    private val IDN_TLDS = setOf(
        // Countries and regions.
        "中国", "中國", "香港", "台湾", "台灣", "澳門", "澳门", "新加坡", "日本", "한국", "рф", "бел", "укр", "срб", "мкд", "қаз", "мон",
        // Generic.
        "コム", "クラウド", "ストア", "セール", "ポイント", "ファッション", "みんな", "グーグル",
        "公司", "网络", "網絡", "在线", "网址", "网店", "网站", "商城", "商店", "商标", "中文网", "集团", "企业", "信息", "游戏",
        "娱乐", "健康", "手机", "机构", "组织机构", "世界", "购物", "政务", "公益", "我爱你", "时尚", "微博", "八卦", "移动",
        "书籍", "書籍", "通販", "家電", "珠宝", "慈善", "佛山", "广东", "天主教", "点看", "닷컴", "닷넷", "삼성",
        "онлайн", "сайт", "орг", "ком", "рус", "дети", "москва",
    )

    /** Top-level domains that aren't ordinary words, so one after a look-alike dot is a host whatever follows it. */
    private val NEVER_WORDS = setOf("コム", "닷컴", "닷넷", "рф", "срб", "мкд", "қаз")

    private val LONGEST = IDN_TLDS.maxOf { it.length }

    /** Whether the look-alike dot at [i] joins two labels of a host in other scripts (see the object). */
    fun joinsLabels(cps: IntArray, i: Int): Boolean {
        val before = cps.getOrNull(i - 1)
        val label = labelAfter(cps, i)
        val end = label?.let { i + 1 + it.codePointCount(0, it.length) } ?: return false
        return before != null && before > ASCII_MAX && Character.isLetterOrDigit(before) && isTld(label, cps.getOrNull(end), cps.getOrNull(end + 1))
    }

    /** The label after the dot at [i]; null when it is longer than any top-level domain. */
    private fun labelAfter(cps: IntArray, i: Int): String? {
        var end = i + 1
        while (end < cps.size && end - i - 1 <= LONGEST + XN_LABEL && labelChar(cps[end])) end++
        // The label ends where its characters stop; one longer than any top-level domain is none.
        val cut = cps.getOrNull(end)?.let(::labelChar) == true
        return if (cut) null else String(cps, i + 1, end - i - 1)
    }

    /** Whether [label], followed by [next] and [after] it, is a top-level domain in a host (see the object). */
    private fun isTld(label: String, next: Int?, after: Int?): Boolean {
        val addressAfter = after != null && after <= ASCII_MAX && (after.toChar().isLetterOrDigit() || after.toChar() in ADDRESS_TEXT)
        val goesOn = next == '/'.code || (next != null && next <= ASCII_MAX && next.toChar() in TLD_END && addressAfter)
        val xn = label.length > XN_PREFIX.length && label.startsWith(XN_PREFIX, ignoreCase = true) && label.all { it.code <= ASCII_MAX }
        return xn || label in NEVER_WORDS || (goesOn && label in IDN_TLDS)
    }

    /** A letter, digit, mark or `-`: what a label is made of. */
    private fun labelChar(cp: Int) = Character.isLetterOrDigit(cp) || cp == '-'.code || Character.getType(cp) in MARKS

    private const val XN_PREFIX = "xn--"

    /** How much longer than [LONGEST] a label is read: an `xn--` top-level domain is at most 63 characters. */
    private const val XN_LABEL = 63

    private val MARKS = setOf(Character.NON_SPACING_MARK, Character.COMBINING_SPACING_MARK, Character.ENCLOSING_MARK).map { it.toInt() }.toSet()
}

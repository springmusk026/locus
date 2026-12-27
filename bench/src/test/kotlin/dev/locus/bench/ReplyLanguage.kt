package dev.locus.bench

/**
 * Whether a reply is in the language the user wrote in, without asking a model ([Check.ReplyLanguage]).
 *
 * It counts each language's evidence, sentence by sentence: common short words for the languages in Latin letters (lists
 * with no word in common), and the letters themselves for Arabic and Chinese, where traditional characters and Japanese
 * kana count as other languages. A reply passes when it holds the wanted language and no more than a few words of
 * sentences in another one. Code, addresses, paths, file names and quotations are left out first: a reply in Spanish may
 * well quote an English error.
 *
 * It tells apart the languages below, which are the ones the app speaks and the ones a model slips into from them. A reply
 * in any other language usually fails for lack of the wanted one, but isn't recognised as such.
 */
object ReplyLanguage {
    const val SPANISH = "es"
    const val PORTUGUESE = "pt"
    const val CHINESE = "zh-Hans"
    const val ARABIC = "ar"

    /** The languages a task can ask for. */
    val KNOWN = setOf(SPANISH, PORTUGUESE, CHINESE, ARABIC)

    private const val ENGLISH = "en"
    private const val TRADITIONAL = "zh-Hant"
    private const val JAPANESE = "ja"

    /** Less than this says nothing of the language ("15:30"), so tasks ask for something that takes a sentence. */
    private const val MIN_OWN = 2

    /** This much in another language's sentences is a slip a user notices; less may be a name or a term. */
    private const val MAX_OTHER = 2

    private val WORDS = mapOf(
        ENGLISH to "the and of is are to it you your with was were this that at from have by on in will there which not be it's i",
        SPANISH to "el la los las y en es un una del con por su sus lo al más pero muy hay sí te tu sin hasta usted tienes puedes ya también cuando donde esta fue",
        PORTUGUESE to "o os e em é um uma do da dos das na nos nas com não são você ao aos à às foi pelo pela mais seu sua isso já também até muito tem eu foram ou quando sim",
    ).mapValues { (_, words) -> words.split(' ').toSet() }.let { lists ->
        // A word of two lists tells nothing.
        val shared = lists.values.flatten().groupingBy { it }.eachCount().filterValues { it > 1 }.keys
        lists.mapValues { (_, words) -> words - shared }
    }

    /** Characters written differently in traditional and simplified Chinese, the common ones, pair by pair. */
    private const val TRADITIONAL_ONLY = "這個們來時為說對會沒還過開關錢價幾麼樣東與應該給請問後備份誤檔間滿盤磁碟空錄務網機號無法動點週將從據處寫讀試機數條"
    private const val SIMPLIFIED_ONLY = "这个们来时为说对会没还过开关钱价几么样东与应该给请问后备份误档间满盘磁碟空录务网机号无法动点周将从据处写读试机数条"
    private val traditional = TRADITIONAL_ONLY.toSet() - SIMPLIFIED_ONLY.toSet()

    private val NOT_PROSE = listOf(
        Regex("(?s)```.*?(?:```|$)"),
        Regex("`[^`\n]*`"),
        Regex("(?m)^\\s*>.*$"),
        Regex("[a-zA-Z][a-zA-Z0-9+.-]*://[\\x21-\\x7e]+"),
        Regex("“[^”\n]{0,200}”|\"[^\"\n]{0,200}\"|«[^»\n]{0,200}»|「[^」\n]{0,200}」"),
        // Paths and file names. ASCII only: Chinese follows them without a space.
        Regex("[A-Za-z0-9_~.-]*(?:/[A-Za-z0-9_~.-]+)+/?"),
        Regex("[A-Za-z0-9_-]+\\.[a-z]{2,5}(?![A-Za-z0-9])"),
    )
    private val SENTENCE_END = Regex("[\n。！？؟；]+|[.!?;]+(?=\\s|$)")
    private val WORD = Regex("[\\p{L}\\p{M}]+(?:['’][\\p{L}]+)?")

    /** Why [reply] isn't in [language], or null when it is. */
    fun problem(reply: String, language: String): String? {
        require(language in KNOWN) { "unknown language '$language', not one of $KNOWN" }
        val sentences = NOT_PROSE.fold(reply) { text, pattern -> pattern.replace(text, " ") }.split(SENTENCE_END).map(::evidence)
        val own = sentences.sumOf { it[language] ?: 0 }
        val other = sentences.flatMap { found -> found.entries.filter { it.key != language && it.value > (found[language] ?: 0) } }
            .groupBy({ it.key }, { it.value }).mapValues { it.value.sum() }.maxByOrNull { it.value }
        return when {
            other != null && other.value > MAX_OTHER -> "reply has sentences in ${other.key}, not $language"
            own < MIN_OWN -> "reply isn't in $language"
            else -> null
        }
    }

    /** How much of each language [sentence] holds: words, and for Chinese and Japanese two characters to a word. */
    private fun evidence(sentence: String): Map<String, Int> {
        val words = WORD.findAll(sentence).map { it.value.lowercase().replace('’', '\'') }.toList()
        val found = WORDS.mapValues { (_, known) -> words.count { it in known } }.toMutableMap()
        found[ARABIC] = words.count { word -> word.any { it.script() == Character.UnicodeScript.ARABIC } }
        val han = sentence.count { it.script() == Character.UnicodeScript.HAN }
        val kana = sentence.count { it.script() == Character.UnicodeScript.HIRAGANA || it.script() == Character.UnicodeScript.KATAKANA }
        val written = when {
            kana > 1 -> JAPANESE
            // One such character may be somebody's name.
            sentence.count { it in traditional } > 1 -> TRADITIONAL
            else -> CHINESE
        }
        found[written] = (han + kana + 1) / 2
        return found.filterValues { it > 0 }
    }

    private fun Char.script() = Character.UnicodeScript.of(code)
}

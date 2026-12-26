package dev.locus.feature.chat.voice

import android.icu.text.Transliterator
import android.os.Build

/**
 * What the microphone heard and what Locus is saying, made alike before [BargeIn] compares them in Chinese or Japanese:
 * a recognizer writes the same words its own way, "三月十五日" for "3月15日" and "這個" for "这个".
 */
internal object EchoText {
    /** Stands for any number: no letter, so it is never a new word or character itself. */
    const val NUMBER = '\u0000'

    private const val NUMERAL = "[\\p{Nd}零〇一二两兩三四五六七八九十百千万萬亿億]"

    /** What may follow a numeral inside a date, a time or a decimal: "3月15日", "两点半", "2:30". */
    private const val AFTER_NUMERAL = "[年月日号號时時分秒点點半%％]"

    private val number = Regex("(?:百分之)?$NUMERAL(?:$AFTER_NUMERAL|[.,:：/-]?$NUMERAL)*")

    /** Null before Android 10, which has no converter: the two scripts are then different characters. */
    private val simplified: Transliterator? by lazy {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) null else runCatching { Transliterator.getInstance("Traditional-Simplified") }.getOrNull()
    }

    /** [text] in Simplified characters, each number replaced by [NUMBER]. */
    fun plain(text: String): String {
        val oneScript = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) simplified?.transliterate(text) ?: text else text
        return oneScript.replace(number, NUMBER.toString())
    }

    /** Han and kana. "ー" belongs to both kana, so it has no script of its own. */
    fun unspaced(c: Char): Boolean = c == 'ー' || when (Character.UnicodeScript.of(c.code)) {
        Character.UnicodeScript.HAN, Character.UnicodeScript.HIRAGANA, Character.UnicodeScript.KATAKANA -> true
        else -> false
    }
}

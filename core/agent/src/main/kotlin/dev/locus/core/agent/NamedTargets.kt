package dev.locus.core.agent

/**
 * Whether [text] names [key] (a folder, a command prefix, a host, a recipient) as a whole word or path part, for
 * remembered approvals in a tainted run (docs/design/remembered-approvals.md). Case is ignored. "the app folder",
 * "/sdcard/app" and "git status" (for `git`) name it; "happy" doesn't name `app`, "test" doesn't name `te`, and
 * "app.js" doesn't name `app`. Next to Chinese, Japanese or Korean characters a key stands alone ([isWordish]). A key's edge that isn't a letter, digit, `_` or `-` (`./`, a trailing `/`) is
 * matched as it is.
 */
internal fun namesTarget(text: String, key: String): Boolean {
    if (key.isEmpty()) return false
    val haystack = text.lowercase()
    val needle = key.lowercase()
    return generateSequence(haystack.indexOf(needle).takeIf { it >= 0 }) { at -> haystack.indexOf(needle, at + 1).takeIf { it >= 0 } }
        .any { at -> standsAlone(haystack, needle, at) }
}

/** Whether [needle], found in [text] at [at], isn't part of a longer word on either side. */
private fun standsAlone(text: String, needle: String, at: Int): Boolean {
    val end = at + needle.length
    val startOk = !isWordish(needle.first()) || at == 0 || !isWordish(text[at - 1])
    val endOk = !isWordish(needle.last()) || end == text.length || !continuesWord(text, end)
    return startOk && endOk
}

/**
 * A character that can carry a word on. Han, Hiragana, Katakana and Hangul aren't: those scripts write words without
 * spaces between them, so "放到app文件夹" names `app` and "把照片文件夹清理一下" names `照片`.
 */
private fun isWordish(c: Char) = (c.isLetterOrDigit() || c == '_' || c == '-') && Character.UnicodeScript.of(c.code) !in UNSPACED

private val UNSPACED = setOf(Character.UnicodeScript.HAN, Character.UnicodeScript.HIRAGANA, Character.UnicodeScript.KATAKANA, Character.UnicodeScript.HANGUL)

/** Whether the text at [at] carries on the word before it: a word character, or a dot before one (`app.js`). */
private fun continuesWord(text: String, at: Int): Boolean =
    isWordish(text[at]) || (text[at] == '.' && at + 1 < text.length && isWordish(text[at + 1]))

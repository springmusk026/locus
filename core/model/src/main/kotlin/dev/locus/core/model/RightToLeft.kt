package dev.locus.core.model

/* Which way a text's letters read (#974, docs/design/localization.md, "Right to left and digits"). */

/** Whether the text has a letter of a script written right to left (Arabic, Hebrew, Persian…). */
fun CharSequence.hasRightToLeft(): Boolean = any { it >= FIRST_RTL && it.isRightToLeft() }

/**
 * Whether the text's first letter reads right to left, which decides the paragraph's direction (Unicode's rule P2); null
 * when it has no letters (digits, punctuation).
 */
fun CharSequence.startsRightToLeft(): Boolean? =
    firstOrNull { it.isRightToLeft() || Character.getDirectionality(it) == Character.DIRECTIONALITY_LEFT_TO_RIGHT }?.isRightToLeft()

private fun Char.isRightToLeft(): Boolean = Character.getDirectionality(this).let {
    it == Character.DIRECTIONALITY_RIGHT_TO_LEFT || it == Character.DIRECTIONALITY_RIGHT_TO_LEFT_ARABIC
}

/** The Hebrew block's start: nothing before it reads right to left. */
private const val FIRST_RTL = '\u0590'

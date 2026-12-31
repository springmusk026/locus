package dev.locus.core.browser

import dev.locus.core.model.outsideLabel

/** What a web page calls one of its buttons or fields, fit to be quoted on an approval ([outsideLabel]). */
internal fun pageLabel(text: String, max: Int = PAGE_LABEL_CHARS): String = outsideLabel(text, max)

internal const val PAGE_LABEL_CHARS = 60

/** A page dialog's message, which is the question being answered, gets more room. */
internal const val PAGE_MESSAGE_CHARS = 1_000

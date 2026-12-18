package dev.locus.core.designsystem

import android.content.res.Resources
import androidx.compose.runtime.Composable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.ui.platform.LocalResources
import java.util.Locale

/*
 * Putting translated words together the way each language does (docs/design/localization.md, "Formats").
 */

/**
 * Sentences one after the other, the way the language writes them: "Locus stopped. 2 queued messages
 * weren't sent." In English a space between; Chinese sentences end in "。" and take none. Only for
 * sentences from resources: English the model or the logs read is joined where core writes it.
 */
fun Resources.joinSentences(parts: List<String>): String =
    parts.reduceOrNull { all, next -> getString(R.string.common_sentence_join, all, next) }.orEmpty()

/** [joinSentences] in the composition's resources, so it follows a language change. */
@Composable
@ReadOnlyComposable
fun joinSentences(parts: List<String>): String = LocalResources.current.joinSentences(parts)

/**
 * The text with only its first letter lowercased, as [locale] lowercases it ("Yesterday" → "yesterday",
 * Turkish "I" → "ı"), for a phrase put inside a sentence. The rest keeps its capitals ("5 min ago, GPU").
 */
fun String.lowercaseFirst(locale: Locale): String = replaceFirstChar { it.lowercase(locale) }

internal val Resources.firstLocale: Locale get() = configuration.locales[0]

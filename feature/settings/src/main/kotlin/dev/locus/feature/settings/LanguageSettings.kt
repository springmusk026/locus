package dev.locus.feature.settings

import android.os.Build
import androidx.annotation.RequiresApi
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import dev.locus.core.designsystem.AppLocale
import dev.locus.core.designsystem.IconTile
import dev.locus.core.designsystem.JoinedList
import dev.locus.core.designsystem.ListRow
import dev.locus.core.designsystem.LocusIcons
import dev.locus.core.designsystem.LocusSheet
import dev.locus.core.designsystem.RowChevron
import dev.locus.core.designsystem.SheetWhen
import dev.locus.core.designsystem.Spacing
import java.util.Locale

/**
 * A language Settings → Language offers (docs/design/localization.md). [tag] is what goes to
 * [dev.locus.core.designsystem.AppLocale.set], empty for "Same as phone"; the others are the tags in the
 * generated LocaleConfig, so the choice matches App info → Language on Android 13+.
 */
internal data class AppLanguage(val tag: String, val name: String, @StringRes val nameRes: Int = 0)

/**
 * Not translated: each language is named in its own language, so whoever set the wrong one can find
 * theirs. They stay literals (or `translatable="false"`) when the screen's strings move to resources.
 */
internal val AppLanguages = listOf(
    // The name is only the fallback for code without a Context ([languageSummary]); screens show nameRes.
    AppLanguage("", "Same as phone", R.string.settings_language_same_as_phone),
    AppLanguage("en-US", "English"),
    AppLanguage("es", "Español"),
    // values-pt holds Brazilian Portuguese.
    AppLanguage("pt", "Português (Brasil)"),
    AppLanguage("zh-Hans", "简体中文"),
    AppLanguage("ar", "العربية"),
)

/**
 * Which of [AppLanguages] [tags] (a comma-separated locale list, "" for none) means, or null for a
 * language Locus doesn't offer (one set through another app, say). Only the first locale counts, and
 * only its language: "pt-PT" is still the Portuguese row. Traditional Chinese isn't Simplified.
 */
internal fun appLanguageFor(tags: String): AppLanguage? {
    val first = tags.substringBefore(',').trim()
    if (first.isEmpty()) return AppLanguages.first()
    val locale = Locale.forLanguageTag(first)
    val tag = when (locale.language) {
        "en" -> "en-US"
        "es" -> "es"
        "pt" -> "pt"
        "ar" -> "ar"
        "zh" -> "zh-Hans".takeUnless { locale.script == "Hant" || (locale.script.isEmpty() && locale.country in TRADITIONAL_REGIONS) }
        else -> null
    }
    return AppLanguages.firstOrNull { it.tag == tag }
}

private val TRADITIONAL_REGIONS = setOf("TW", "HK", "MO")

/** The Language row's summary: the language's own name, or "Same as phone". */
internal fun languageSummary(tags: String): String =
    appLanguageFor(tags)?.name ?: Locale.forLanguageTag(tags.substringBefore(',').trim()).let { it.getDisplayName(it) }

/** [languageSummary] for a screen: "Same as phone" comes from resources, so it follows the language. */
@Composable
internal fun languageSummaryText(tags: String): String =
    if (tags.substringBefore(',').trim().isEmpty()) stringResource(R.string.settings_language_same_as_phone) else languageSummary(tags)

/**
 * The language of the app, on Android 13 and later, where an app has its own; below that Locus follows the phone and there
 * is no row. Android keeps the choice, and changing it recreates the screen, which reads it again here.
 */
@RequiresApi(Build.VERSION_CODES.TIRAMISU)
@Composable
internal fun LanguageRow() {
    val context = LocalContext.current
    var tags by remember { mutableStateOf(AppLocale.get(context)) }
    var choosing by rememberSaveable { mutableStateOf(false) }
    JoinedList(Modifier.padding(top = Spacing.xl)) {
        piece {
            ListRow(
                stringResource(R.string.settings_language_title),
                Modifier.setting(Setting.Language),
                subtitle = languageSummaryText(tags),
                onClick = { choosing = true },
                leading = { IconTile(LocusIcons.Globe) },
                trailing = { RowChevron() },
            )
        }
    }
    SheetWhen(choosing) {
        LanguageSheet(tags, onPick = { choosing = false; tags = it; AppLocale.set(context, it) }, onDismiss = { choosing = false })
    }
}

/** Settings → Appearance and language → Language: one row per language, the current one checked. Picking one closes the sheet. */
@Composable
internal fun LanguageSheet(current: String, onPick: (String) -> Unit, onDismiss: () -> Unit) {
    val selected = appLanguageFor(current)
    LocusSheet(title = stringResource(R.string.settings_language_title), onDismiss = onDismiss) {
        Column {
            JoinedList {
                AppLanguages.forEach { language ->
                    piece {
                        ListRow(
                            title = if (language.nameRes != 0) stringResource(language.nameRes) else language.name,
                            titleMaxLines = 2,
                            onClick = { onPick(language.tag) },
                            trailing = {
                                if (language == selected) {
                                    Icon(LocusIcons.Check, contentDescription = stringResource(R.string.settings_language_selected), tint = MaterialTheme.colorScheme.primary)
                                }
                            },
                        )
                    }
                }
            }
        }
    }
}

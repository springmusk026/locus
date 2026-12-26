package dev.locus.feature.chat

import androidx.compose.material3.Surface
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.LayoutDirection
import dev.locus.core.designsystem.CardGroup
import dev.locus.core.designsystem.ListRow
import dev.locus.core.designsystem.LocusType
import dev.locus.core.designsystem.Spacing
import dev.locus.core.designsystem.SupportingText
import dev.locus.core.screenshot.ScreenshotTest
import dev.locus.core.screenshot.Variant
import org.junit.Test

/** Arabic and English together, in an Arabic and an English app (#974). */
class ArabicScreenshots : ScreenshotTest() {
    private val reply = """
        ## كيف تشغّل الاختبارات

        افتح **الطرفية** ثم شغّل `./gradlew test --info` داخل المجلد `/etc/locus/` وانتظر 3 دقائق.

        1. افتح الإعدادات ← اللغة
        2. Restart the phone
        3. جرّب `npm test` مرة أخرى
           - قائمة داخلية

        > هذا اقتباس بالعربية، وفيه كلمة Kotlin.

        | الاسم | الحجم |
        |---|---|
        | main.kt | 12 KB |
        | ملف القراءة | 3 KB |

        ```sh
        ./gradlew :app:assembleDebug --stacktrace --info # a long line that scrolls sideways
        ```

        And then an English paragraph (with `code`), which ends in a full stop.

        - English list
        - With two items

        > An English quote.
    """.trimIndent()

    private fun page(name: String, direction: LayoutDirection) = snap(name, heightDp = 1700, variants = listOf(Variant.Light360, Variant.Dark411, Variant.Font200)) {
        CompositionLocalProvider(LocalLayoutDirection provides direction) {
            // A page's text colour, as LocusScreen gives it.
            Surface { Column(Modifier.padding(Spacing.lg), verticalArrangement = Arrangement.spacedBy(Spacing.md)) {
                UserBubble("شغّل npm test من فضلك، ثم أخبرني بالنتيجة.", emptyList(), onEdit = {})
                UserBubble("Run the tests, please.", emptyList(), onEdit = {})
                AssistantMarkdown(reply)
                CardGroup {
                    ListRow("Fix the build (v2).", subtitle = "منذ 3 دقائق", trailing = { Text("12") })
                    ListRow("إصلاح البناء", subtitle = "claude-haiku-4-5 · 12k")
                }
                SupportingText("مشروع/src/main.kt", style = LocusType.path)
            } }
        }
    }

    @Test fun arabicApp() = page("arabic-app", LayoutDirection.Rtl)

    @Test fun englishApp() = page("arabic-in-english-app", LayoutDirection.Ltr)
}

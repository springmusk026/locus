package dev.locus.feature.chat

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.LayoutDirection
import dev.locus.core.designsystem.Spacing
import dev.locus.core.screenshot.ScreenshotTest
import dev.locus.core.screenshot.Variant
import org.junit.Test

/** Tables in a reply: columns as wide as what they hold needs (core/markdown, `columnWidths`). */
class ChatTableScreenshots : ScreenshotTest() {
    @Composable
    private fun Page(content: @Composable () -> Unit) = Column(Modifier.padding(Spacing.lg), verticalArrangement = Arrangement.spacedBy(Spacing.lg)) { content() }

    private fun table(name: String, markdown: String, heightDp: Int = 700) = snap(name, heightDp) { Page { AssistantMarkdown(markdown) } }

    @Test fun mixed() = table("table-mixed", TableSamples.ANIMALS, heightDp = 900)

    @Test fun two() = table("table-two", TableSamples.TWO, heightDp = 500)

    @Test fun short() = table("table-short", TableSamples.SHORT, heightDp = 400)

    @Test fun six() = table("table-six", TableSamples.SIX, heightDp = 900)

    @Test fun maths() = table("table-maths", TableSamples.MATHS)

    /** While it's written: the first row under way, then the second. */
    @Test
    fun streaming() = snap("table-streaming", heightDp = 1200) {
        Page {
            StreamingAssistantMarkdown(TableSamples.ANIMALS.substringBefore(" litter"))
            StreamingAssistantMarkdown(TableSamples.ANIMALS.substringBefore(" at dusk"))
        }
    }

    /** Shared as a picture: nothing scrolls, so all of it is squeezed in. */
    @Test
    fun picture() = snap("table-picture", heightDp = 1500, variants = listOf(Variant.Light360, Variant.Dark360)) {
        Page {
            ShareMarkdown(TableSamples.ANIMALS)
            ShareMarkdown(TableSamples.SIX)
            ShareMarkdown(TableSamples.MATHS)
        }
    }

    @Test
    fun rightToLeft() = snap("table-rtl", heightDp = 1200, variants = listOf(Variant.Light360)) {
        CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) {
            Page {
                AssistantMarkdown("| حيوان | أرجل | ملاحظات |\n|---|---|---|\n| قطة | 4 | تحتاج إلى صندوق نظيف كل يوم وزيارة الطبيب مرة في السنة |\n")
                AssistantMarkdown(TableSamples.SIX)
            }
        }
    }
}

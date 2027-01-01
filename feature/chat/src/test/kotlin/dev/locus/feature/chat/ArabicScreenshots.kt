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
import dev.locus.core.agent.MemoryChange
import dev.locus.core.agent.QuotedReplies
import dev.locus.core.agent.tools.UserQuestion
import dev.locus.core.data.acp.AcpElicitField
import dev.locus.core.data.acp.AcpElicitOption
import dev.locus.core.data.acp.AcpElicitation
import dev.locus.core.data.acp.ExternalQuestion
import dev.locus.core.data.agent.HalfReply
import dev.locus.core.data.agent.SideExchange
import dev.locus.core.data.agent.SideThread
import dev.locus.core.model.ProposedPlan
import dev.locus.core.model.QuoteOrigin
import dev.locus.core.ui.MemoryChangeRows
import dev.locus.core.ui.QuestionCard
import dev.locus.feature.chat.agents.ExternalQuestionActions
import dev.locus.feature.chat.agents.ExternalQuestionCard
import dev.locus.core.designsystem.JoinedList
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
                JoinedList {
                    piece { ListRow("Fix the build (v2).", subtitle = "منذ 3 دقائق", trailing = { Text("12") }) }
                    piece { ListRow("إصلاح البناء", subtitle = "claude-haiku-4-5 · 12k") }
                }
                SupportingText("مشروع/src/main.kt", style = LocusType.path)
            } }
        }
    }

    @Test fun arabicApp() = page("arabic-app", LayoutDirection.Rtl)

    @Test fun englishApp() = page("arabic-in-english-app", LayoutDirection.Ltr)

    /** A reply that stopped half-written, and one that is being written again, in an Arabic app. */
    @Test fun halfReplies() = snap("arabic-half-replies", variants = listOf(Variant.Light360, Variant.Font200)) {
        CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) {
            Surface { Column(Modifier.padding(Spacing.lg), verticalArrangement = Arrangement.spacedBy(Spacing.lg)) {
                HalfReplyRow(HalfReply("تفشل الاختبارات لأن `payment.ts` ما زال يستخدم", "m"))
                HalfReplyRow(HalfReply("تفشل الاختبارات لأن", "m", replaced = true))
            } }
        }
    }

    /** The cards around the messages in an English app: a question, quotes, a plan, a side answer being written, a note, an agent's question. */
    @Test fun cardsInEnglishApp() = snap("arabic-cards-in-english-app", heightDp = 1900, variants = listOf(Variant.Light360, Variant.Dark411, Variant.Font200)) {
        val quote = QuotedReplies.passage("احفظ الصفحة 5 دقائق (v2).", QuoteOrigin.NONE)!!.copy(comment = "لماذا 5؟")
        val field = AcpElicitField.Choice("db", "قاعدة البيانات (v2).", options = listOf(AcpElicitOption("pg", "الأولى (سريعة).", "تعمل كخادم."), AcpElicitOption("s", "SQLite (one file).")))
        Surface { Column(Modifier.padding(Spacing.lg), verticalArrangement = Arrangement.spacedBy(Spacing.md)) {
            QuestionCard(
                UserQuestion("c", "q", "أي قاعدة بيانات نستخدم (v2)؟", options = listOf("الأولى (سريعة).", "PostgreSQL (server)."), multi = true, allowOther = false),
                onAnswer = { _, _ -> },
            )
            QuoteCard(quote, null, onOpen = {}, onRemove = {})
            SentQuotes(listOf(quote))
            PlanCard(ChatItem.Plan("p", ProposedPlan("انقل الخادم إلى Hono (v2).", listOf("انسخ الملفات (كلها).", "Remove Express.")), PlanStatus.Waiting), actionable = false, onApprove = {}, onEdit = {}, onCancel = {})
            SideQuestionCard(SideThread(listOf(SideExchange("s", "كم الحجم؟", "نحو 2 MB (تقريبًا).\n\nAbout 2 MB.")), open = true), running = true, onDismiss = {}, onClear = {})
            MemoryChangeRows(MemoryChange(MemoryChange.Kind.NEW, "الشاي", summary = "يحب الشاي (الأخضر).", content = "يحب الشاي (الأخضر).\nNo sugar (ever)."))
            ExternalQuestionCard(ExternalQuestion(1, AcpElicitation(AcpElicitation.Mode.FORM, "اختر واحدة (الآن).", sessionId = "s", fields = listOf(field))), "Claude", ExternalQuestionActions())
        } }
    }
}

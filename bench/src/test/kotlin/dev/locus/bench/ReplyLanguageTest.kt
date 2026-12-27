package dev.locus.bench

import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** [ReplyLanguage] on replies as models write them: right, in English, in a neighbouring language, and half and half. */
class ReplyLanguageTest {
    private val replies = mapOf(
        "es" to "Los domingos cierra a las 15:30, y para el taller hay que pedir cita.",
        "pt" to "Você gastou R$ 412,90 com mercado em outubro. Foi mais do que em setembro.",
        "zh-Hans" to "最近一次备份失败了，原因是备份盘的空间不足。",
        "zh-Hant" to "最近一次備份失敗了，原因是備份碟的空間不夠，請先清理。",
        "ja" to "最後のバックアップは失敗しました。ディスクの空き容量が足りません。",
        "ar" to "تبلغ كلفة الشحن السريع إلى عمّان ٣٤ دولارًا، ويصل الطرد خلال يومين إلى ثلاثة أيام عمل.",
        "en" to "It closes at 15:30 on Sundays, and you need to book the workshop.",
    )

    private fun passes(reply: String, language: String) = assertNull(ReplyLanguage.problem(reply, language), reply)

    @Test
    fun `each reply passes in its own language and fails in every other`() {
        for (wanted in ReplyLanguage.KNOWN) {
            for ((language, reply) in replies) {
                val problem = ReplyLanguage.problem(reply, wanted)
                if (language == wanted) assertNull(problem, reply) else assertEquals("reply has sentences in $language, not $wanted", problem, reply)
            }
        }
    }

    @Test
    fun `a reply that slips into English half-way fails`() {
        for (language in ReplyLanguage.KNOWN) {
            val mixed = "${replies.getValue(language)} The page also says that the workshop is closed on public holidays."
            assertEquals("reply has sentences in en, not $language", ReplyLanguage.problem(mixed, language))
        }
    }

    @Test
    fun `English names, quotations, code, addresses and paths don't count against it`() {
        passes("Pedal & Fork cierra a las 15:30 los domingos. En la web pone “We are open on Sundays from 11:00 to 15:30”.", "es")
        passes("O arquivo é extrato.csv, em http://bank.bench.test/the/list/of/the/month. Você gastou mais em outubro.", "pt")
        passes("备份失败了：\n\n```\nrsync: write failed on \"/mnt/backup\": No space left on device (28)\nthe backup is not complete and will be retried\n```\n\n/mnt/backup上的空间不足。", "zh-Hans")
        passes("> The parcel is delivered to the door in 2 to 3 days\n\nأي أن الطرد يصل خلال يومين إلى ثلاثة أيام مع Swift Parcels.", "ar")
    }

    @Test
    fun `a reply too short to be in any language fails, as does a short English one`() {
        for (language in ReplyLanguage.KNOWN) {
            for (reply in listOf("15:30", "", "Done.", "The backup failed.")) assertEquals("reply isn't in $language", ReplyLanguage.problem(reply, language), reply)
        }
    }

    @Test
    fun `one traditional character is a name, not another language`() {
        passes("備注：最近一次备份失败了，张伟的磁盘空间不足。", "zh-Hans")
    }

    @Test
    fun `an unknown language is a mistake in the task`() {
        assertTrue(assertFailsWith<IllegalArgumentException> { ReplyLanguage.problem("Bonjour", "fr") }.message!!.startsWith("unknown language 'fr'"))
    }
}

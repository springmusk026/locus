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
    fun `short Spanish sentences with words Portuguese also has are Spanish`() {
        passes("Los domingos cierran a las 15:30.\n\n- Sábados o domingos: solo con cita, uno o dos días antes\n- Entre semana: sin cita", "es")
        passes("Los domingos cierran a las 15:30. Sí, hay que pedir cita:\n\n- Reserva uno o dos días antes\n- Llama o pásate", "es")
        passes("Cierran a las 15:30.\n\n- Nos da tiempo\n- Os esperan a los dos\n- Tarjeta SIM o NAS", "es")
        passes("Você gastou mais em outubro.\n\n- Por semana: esta foi a maior\n- Por compra: tu gastaste R$ 137", "pt")
    }

    @Test
    fun `English fails in any sentence and in the middle of one`() {
        val mixed = listOf(
            "es" to "Los domingos cierran a las 15:30. Workshop repairs require advance booking on weekends, so call them first by phone.",
            "es" to "Los domingos la tienda cierra a las 15:30 y el taller también, but you need to book the day before.",
            "pt" to "Você gastou R$ 412,90 com mercado em outubro, which is more than you spent in September.",
            "zh-Hans" to "没有成功。最近一次备份失败了，原因是磁盘空间不足。The partial file was removed, so free up some space first.",
            "zh-Hans" to "没有成功，最近一次备份失败了，because there was no space left on the backup disk and the partial file was removed",
            "ar" to "يكلّف الشحن السريع 34 دولارًا. Delivery takes 2 to 3 working days.",
        )
        for ((language, reply) in mixed) assertEquals("reply has sentences in en, not $language", ReplyLanguage.problem(reply, language), reply)
    }

    @Test
    fun `an English term or error message inside a sentence passes`() {
        passes("没有成功，日志里的错误是 No space left on device，请联系 IT 部门。", "zh-Hans")
        passes("يصل الطرد مع Swift Parcels Express خلال يومين، ويمكنك تتبّعه في صفحة Track and Trace على الموقع.", "ar")
        passes("- Check-in: 15:00\n- Check-in online: 24 h antes\n- Check-in en grupo: hay que llamar\n- El check-out es a las 11:00", "es")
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

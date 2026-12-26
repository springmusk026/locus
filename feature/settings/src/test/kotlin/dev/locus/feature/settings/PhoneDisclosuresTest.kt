package dev.locus.feature.settings

import org.junit.Test
import java.io.File
import kotlin.test.assertTrue

/**
 * What Settings says leaves the phone (#709): the calendar sheet names calendar-triggered tasks, not only "when you
 * ask", and the privacy map's phone data row names the contact the user picks (contacts_pick), in every language.
 */
class PhoneDisclosuresTest {
    @Test
    fun `the calendar sheet says a calendar-triggered task sends the event`() {
        mapOf(
            "values" to "task started by a calendar event", "values-es" to "tarea que inicia un evento del calendario",
            "values-pt" to "tarefa iniciada por um evento do calendário", "values-b+zh+Hans" to "由日历日程触发的任务",
            "values-ar" to "المهمة التي يبدأها حدث في التقويم",
        ).forEach { (folder, words) -> assertTrue(words in value(folder, "settings_phone_rationale_text"), folder) }
    }

    @Test
    fun `the privacy map's phone data row names the contact the user picks`() {
        mapOf("values" to "a contact you pick", "values-es" to "el contacto que elijas", "values-pt" to "o contato que você escolher", "values-b+zh+Hans" to "你选择的联系人", "values-ar" to "وجهة الاتصال التي تختارها")
            .forEach { (folder, words) -> assertTrue(words in value(folder, "settings_privacy_phone_data_body"), folder) }
    }

    private fun value(folder: String, name: String): String =
        Regex("<string name=\"$name\">(.*?)</string>").find(File("src/main/res/$folder/strings.xml").readText())?.groupValues?.get(1)
            ?: error("$name missing in $folder")
}

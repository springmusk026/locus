package dev.locus.core.data.device

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Before
import org.junit.Test
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Locus's calendar disclosure comes before Android's prompt for reading as well as writing (#661): the request
 * the screen shows carries the rationale and is answered by the user; the strings are translated and not in the
 * code. AndroidPhone needs a Context, so what it asks is checked from its source, as the module's other plain-JVM tests do.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class CalendarRationaleTest {
    private val rationale = PermissionRationale("Let Locus read your calendar?", "message", "blocked")

    @Before fun mainOn() = Dispatchers.setMain(UnconfinedTestDispatcher())

    @After fun mainOff() = Dispatchers.resetMain()

    private fun requests(onScreen: Boolean = true) = PhoneRequests().also { it.onScreen = { onScreen } }

    @Test
    fun `the screen is given the rationale with the permission, and accepting answers granted`() = runTest(UnconfinedTestDispatcher()) {
        val requests = requests()
        var answer: Boolean? = null
        val job = launch { answer = requests.permissions(listOf("android.permission.READ_CALENDAR"), rationale) }
        val shown = requests.current.value as PhoneRequest.Permissions
        assertEquals(listOf("android.permission.READ_CALENDAR"), shown.permissions)
        assertEquals(rationale, shown.rationale)
        requests.answer(shown.id, true)
        job.join()
        assertEquals(true, answer)
    }

    @Test
    fun `declining the rationale answers false`() = runTest(UnconfinedTestDispatcher()) {
        val requests = requests()
        var answer: Boolean? = null
        val job = launch { answer = requests.permissions(listOf("android.permission.READ_CALENDAR"), rationale) }
        requests.answer((requests.current.value as PhoneRequest.Permissions).id, false)
        job.join()
        assertEquals(false, answer)
    }

    @Test
    fun `with Locus in the background nothing is shown and the tool is told`() = runTest(UnconfinedTestDispatcher()) {
        val requests = requests(onScreen = false)
        assertNull(requests.permissions(listOf("android.permission.READ_CALENDAR"), rationale))
        assertNull(requests.current.value)
    }

    @Test
    fun `reading and writing both ask through the rationale, and neither skips it`() {
        val source = File("src/main/kotlin/dev/locus/core/data/device/AndroidPhone.kt").readText()
        val read = source.substringAfter("override suspend fun calendar(").substringBefore("private fun queryInstances")
        assertTrue("requests.permissions(listOf(permission), calendarRationale(context, write = false))" in read)
        assertTrue("requests.permission(" !in source, "no bare Android prompt")
        val write = source.substringAfter("override suspend fun calendarWriteAccess").substringBefore("override suspend fun insertContact")
        assertTrue("requests.permissions(needed, calendarRationale(context, write = true))" in write)
        // Reading granted earlier still leaves the write prompt: it checks both permissions.
        assertTrue("READ_CALENDAR, Manifest.permission.WRITE_CALENDAR" in write && "needed.all" in write)
        assertTrue("\"Let Locus" !in source && "Calendar access is turned off" !in source, "no English text in the code")
    }

    @Test
    fun `the rationale texts are translated, and the read one says where events go`() {
        for (name in NAMES) {
            val english = value("values", name)
            for (folder in listOf("values-es", "values-pt", "values-b+zh+Hans", "values-ar")) {
                assertNotEquals(english, value(folder, name), "$name in $folder")
            }
        }
        assertTrue("model provider" in value("values", "data_calendar_rationale_read_message"))
        // The translations keep the disclosure too, not only the English text.
        mapOf("values-es" to "proveedor", "values-pt" to "provedor", "values-b+zh+Hans" to "提供方", "values-ar" to "مزوّد").forEach { (folder, word) ->
            assertTrue(word in value(folder, "data_calendar_rationale_read_message"), "provider named in $folder")
        }
        assertTrue("model provider" in value("values", "data_calendar_rationale_write_message"))
    }

    @Test
    fun `both rationales say a calendar-triggered task sends the event itself, in every language`() {
        for ((folder, words) in TRIGGERED) {
            for (name in listOf("data_calendar_rationale_read_message", "data_calendar_rationale_write_message")) {
                assertTrue(words in value(folder, name), "$name in $folder")
            }
        }
        assertTrue("title, location and description" in value("values", "data_calendar_rationale_read_message"))
    }

    private fun value(folder: String, name: String): String =
        Regex("<string name=\"$name\">(.*?)</string>").find(File("src/main/res/$folder/strings.xml").readText())?.groupValues?.get(1)
            ?: error("$name missing in $folder")

    private companion object {
        /** How each language names a task started by a calendar event. */
        val TRIGGERED = mapOf(
            "values" to "task started by a calendar event", "values-es" to "tarea que inicia un evento del calendario",
            "values-pt" to "tarefa iniciada por um evento do calendário", "values-b+zh+Hans" to "由日历日程触发的任务",
            "values-ar" to "المهمة التي يبدؤها حدث في التقويم",
        )

        val NAMES = listOf(
            "data_calendar_rationale_write_title", "data_calendar_rationale_write_message",
            "data_calendar_rationale_read_title", "data_calendar_rationale_read_message", "data_calendar_rationale_blocked",
        )
    }
}

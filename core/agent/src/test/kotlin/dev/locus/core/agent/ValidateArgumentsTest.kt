package dev.locus.core.agent

import dev.locus.core.llm.LlmJson
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** The built-in tools' argument check: numbers, Long-range integers and whole doubles, and errors that say what to send. */
class ValidateArgumentsTest {
    private fun json(text: String): JsonObject = LlmJson.parseToJsonElement(text).jsonObject

    private val schema = json(
        """{"type":"object","properties":{"event_id":{"type":"integer"},"ratio":{"type":"number"},"name":{"type":"string"},"on":{"type":"boolean"}},"required":["event_id"],"additionalProperties":false}""",
    )

    @Test
    fun `integers past Int's range, whole doubles and numbers pass`() {
        assertNull(validateArguments(schema, json("""{"event_id":9007199254740993}""")))
        assertNull(validateArguments(schema, json("""{"event_id":5.0,"ratio":0.25}""")))
        assertNull(validateArguments(schema, json("""{"event_id":1,"ratio":3}""")))
    }

    @Test
    fun `wrong types name the value and the fix`() {
        assertEquals("Argument 'event_id': expected integer, got number 5.5", validateArguments(schema, json("""{"event_id":5.5}""")))
        assertEquals("Argument 'ratio': expected number, got boolean true", validateArguments(schema, json("""{"event_id":1,"ratio":true}""")))
        assertEquals("Argument 'name': expected string, got number 42. Send {\"name\": \"42\"}", validateArguments(schema, json("""{"event_id":1,"name":42}""")))
        assertEquals("Argument 'on': expected boolean, got string \"yes\"", validateArguments(schema, json("""{"event_id":1,"on":"yes"}""")))
        assertEquals("Unknown argument 'id'. This tool takes: event_id, ratio, name, on.", validateArguments(schema, json("""{"event_id":1,"id":2}""")))
        assertEquals("Missing required argument(s): event_id", validateArguments(schema, json("""{}""")))
    }

    @Test
    fun `int reads whole numbers however they're written`() {
        assertEquals(5, json("""{"n":5.0}""").int("n"))
        assertEquals(5, json("""{"n":"5"}""").int("n"))
        assertNull(json("""{"n":5.5}""").int("n"))
        assertNull(json("""{"n":9007199254740993}""").int("n"))
    }
}

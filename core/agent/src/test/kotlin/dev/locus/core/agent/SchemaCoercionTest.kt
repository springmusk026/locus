package dev.locus.core.agent

import dev.locus.core.llm.LlmJson
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Models often quote numbers ("5" for an integer). Locus converts only exact, safe cases before a call
 * goes out and tells the model what it converted; anything lossy or ambiguous stays an error that says
 * what to send instead (docs/design/mcp-connectors.md, "Argument types").
 */
class SchemaCoercionTest {
    private fun json(text: String): JsonObject = LlmJson.parseToJsonElement(text).jsonObject
    private fun el(text: String): JsonElement = LlmJson.parseToJsonElement(text)

    private fun schemaOf(property: String) = json("""{"type":"object","properties":{"v":$property}}""")

    /** What `{"v": [sent]}` becomes against `v`'s [property] schema. */
    private fun coerced(property: String, sent: String): JsonElement =
        JsonSchemas.coerce(schemaOf(property), json("""{"v":$sent}""")).value.jsonObject.getValue("v")

    // The reproduction from the diagnosis: Optional[int] and a lost ref.

    @Test
    fun `an Optional int sent as a string names the type and the fix`() {
        val s = json("""{"type":"object","properties":{"limit":{"anyOf":[{"type":"integer"},{"type":"null"}]}}}""")
        val p = JsonSchemas.problems(s, el("""{"limit":"5"}"""))
        assertEquals(listOf("arguments.limit: expected integer or null, got string \"5\". Send {\"limit\": 5}"), p)
    }

    @Test
    fun `a ref into draft-07 definitions is followed`() {
        val r = json("""{"type":"object","properties":{"n":{"${'$'}ref":"#/definitions/N"}},"definitions":{"N":{"type":"integer"}}}""")
        assertFalse(JsonSchemas.problems(r, el("""{"n":"x"}""")).isEmpty())
        assertEquals(el("5"), JsonSchemas.coerce(r, el("""{"n":"5"}""")).value.jsonObject.getValue("n"))
    }

    @Test
    fun `a ref that can't be followed leaves that field unknown and still checks the rest`() {
        val r = json("""{"type":"object","properties":{"n":{"${'$'}ref":"#/definitions/N"},"k":{"type":"integer"}},"required":["k"]}""")
        assertEquals(emptyList(), JsonSchemas.problems(r, el("""{"n":"anything","k":1}""")))
        assertEquals(listOf("arguments.k: expected integer, got string \"x\""), JsonSchemas.problems(r, el("""{"n":"anything","k":"x"}""")))
    }

    // The coercion table: each safe case.

    @Test
    fun `safe conversions`() {
        assertEquals(el("5"), coerced("""{"type":"integer"}""", "\"5\""))
        assertEquals(el("-12"), coerced("""{"type":"integer"}""", "\"-12\""))
        // The largest integers a JavaScript server reads exactly (±(2^53 − 1)).
        assertEquals(el("9007199254740991"), coerced("""{"type":"integer"}""", "\"9007199254740991\""))
        assertEquals(el("-9007199254740991"), coerced("""{"type":"number"}""", "\"-9007199254740991\""))
        assertEquals(el("2.5"), coerced("""{"type":"number"}""", "\"2.5\""))
        assertEquals(el("7"), coerced("""{"type":"number"}""", "\"7\""))
        assertEquals(el("true"), coerced("""{"type":"boolean"}""", "\"true\""))
        assertEquals(el("false"), coerced("""{"type":"boolean"}""", "\"false\""))
        // Numeric enums, typed or not.
        assertEquals(el("2"), coerced("""{"type":"integer","enum":[0,1,2]}""", "\"2\""))
        assertEquals(el("2"), coerced("""{"enum":[1,2,3]}""", "\"2\""))
        // Through $ref, $defs, anyOf and oneOf branches, and nested objects and arrays.
        val nested = json(
            """
            {"type":"object","properties":{
              "page":{"${'$'}ref":"#/${'$'}defs/Page"},
              "ids":{"type":"array","items":{"type":"integer"}},
              "n":{"oneOf":[{"type":"string","enum":["all"]},{"type":"integer"}]},
              "opt":{"type":["integer","null"]}
            },"${'$'}defs":{"Page":{"type":"object","properties":{"size":{"type":"integer"}}}}}
            """.trimIndent(),
        )
        val c = JsonSchemas.coerce(nested, el("""{"page":{"size":"20"},"ids":["1","2"],"n":"3","opt":"4"}"""))
        assertEquals(el("""{"page":{"size":20},"ids":[1,2],"n":3,"opt":4}"""), c.value)
        assertEquals(listOf("page.size", "ids[0]", "ids[1]", "n", "opt"), c.changes.map { it.field })
        assertEquals(emptyList(), JsonSchemas.problems(nested, c.value))
    }

    // ...and each refused one.

    @Test
    fun `nothing lossy or ambiguous is converted`() {
        val kept = listOf(
            """{"type":"integer"}""" to "\"5.5\"",
            """{"type":"integer"}""" to "\"abc\"",
            """{"type":"integer"}""" to "\"05\"",
            """{"type":"integer"}""" to "\" 5\"",
            """{"type":"integer"}""" to "\"5.0\"",
            """{"type":"integer"}""" to "\"\"",
            // Past ±(2^53 − 1) a JavaScript server would round it: the checker reports it instead.
            """{"type":"integer"}""" to "\"9007199254740993\"",
            """{"type":"integer"}""" to "\"12345678901234567890\"",
            """{"type":"number"}""" to "\"-9007199254740993\"",
            """{"type":"number"}""" to "\"NaN\"",
            """{"type":"number"}""" to "\"1,5\"",
            """{"type":"number"}""" to "\"0.1000000000000000000001\"",
            """{"type":"boolean"}""" to "\"yes\"",
            """{"type":"boolean"}""" to "\"1\"",
            """{"type":"boolean"}""" to "\"TRUE\"",
            """{"enum":[1,2,3]}""" to "\"4\"",
            // A string the schema accepts stays a string.
            """{"type":"string"}""" to "\"5\"",
            """{"type":["string","integer"]}""" to "\"5\"",
            """{"anyOf":[{"type":"string"},{"type":"integer"}]}""" to "\"5\"",
            // Numbers are never turned into strings, or strings into null.
            """{"type":"string"}""" to "5",
            """{"type":["integer","null"]}""" to "\"null\"",
        )
        for ((schema, sent) in kept) {
            val c = JsonSchemas.coerce(schemaOf(schema), json("""{"v":$sent}"""))
            assertEquals(el(sent), c.value.jsonObject.getValue("v"), "$schema with $sent")
            assertTrue(c.changes.isEmpty(), "$schema with $sent")
        }
    }

    @Test
    fun `the note says what was converted`() {
        val c = JsonSchemas.coerce(schemaOf("""{"type":"integer"}"""), json("""{"v":"5"}"""))
        assertEquals("[Locus: sent v as 5 (integer), not \"5\". Send integers without quotes.]", c.note())
    }

    // Error text: what's wrong, the value, and the call to send instead.

    @Test
    fun `fix-it errors`() {
        val s = json(
            """
            {"type":"object","properties":{
              "limit":{"type":"integer"},
              "id":{"type":"string"},
              "sort":{"type":"string","enum":["asc","desc"]},
              "query":{"type":"string","description":"What to look for"},
              "due":{"anyOf":[{"type":"string","format":"date"},{"type":"null"}]},
              "filter":{"type":"object","properties":{"open":{"type":"boolean"}}}
            },"required":["query"],"additionalProperties":false}
            """.trimIndent(),
        )
        val p = JsonSchemas.problems(s, el("""{"limit":"5.5","id":42,"sort":"ASC","due":5,"filter":"{\"open\":true}","Limit":1}"""))
        assertEquals(
            listOf(
                "arguments.query: missing, and it's required (string: What to look for)",
                "arguments.limit: expected integer, got string \"5.5\". Send a whole number without quotes",
                "arguments.id: expected string, got number 42. Send {\"id\": \"42\"}",
                "arguments.sort: expected one of \"asc\", \"desc\", got \"ASC\". Send {\"sort\": \"asc\"}",
                "arguments.due: expected string (date) or null, got number 5",
                "arguments.filter: expected object, got string \"{\\\"open\\\":true}\". Send {\"filter\": {\"open\":true}}",
            ),
            p,
        )
        val unknown = JsonSchemas.problems(s, el("""{"query":"x","Limit":1}"""))
        assertEquals(listOf("arguments.Limit isn't an argument this tool takes (it takes: limit, id, sort, query, due, filter). Did you mean \"limit\"?"), unknown)
    }

    @Test
    fun `fields named by an error`() {
        val text = "The arguments don't fit t's schema:\n- arguments.limit: expected integer, got string \"x\"\n- arguments.page.size: missing, and it's required (integer)"
        assertEquals(listOf("limit", "page.size"), JsonSchemas.failedFields(text))
        assertEquals(listOf("limit"), JsonSchemas.failedFields("Argument 'limit': expected integer, got string \"x\""))
        assertEquals(emptyList(), JsonSchemas.failedFields("Something else went wrong"))
    }

    @Test
    fun `open schemas - extra keys are converted only by a schema that types them`() {
        val open = json("""{"type":"object","properties":{"q":{"type":"string"}}}""")
        assertEquals(el("""{"q":"a","extra":"5"}"""), JsonSchemas.coerce(open, el("""{"q":"a","extra":"5"}""")).value)
        val typedExtras = json("""{"type":"object","properties":{"q":{"type":"string"}},"additionalProperties":{"type":"integer"}}""")
        val c = JsonSchemas.coerce(typedExtras, el("""{"q":"5","extra":"5"}"""))
        assertEquals(el("""{"q":"5","extra":5}"""), c.value)
        assertEquals(listOf("extra"), c.changes.map { it.field })
        // A free-form object (no properties) is passed through as sent.
        val free = json("""{"type":"object","properties":{"meta":{"type":"object"}}}""")
        assertEquals(el("""{"meta":{"n":"5","b":"true"}}"""), JsonSchemas.coerce(free, el("""{"meta":{"n":"5","b":"true"}}""")).value)
    }

    @Test
    fun `bounds a strict schema carries only in words are still checked against the original schema`() {
        val s = json(
            """{"type":"object","properties":{"max_length":{"type":"integer","minimum":1,"maximum":999999},"q":{"type":"string","maxLength":5},""" +
                """"tags":{"type":"array","items":{"type":"string"},"minItems":2},"depth":{"type":"integer","exclusiveMinimum":0,"maximum":9007199254740991},"step":{"type":"number","multipleOf":0.5}}}""",
        )
        assertEquals(listOf("arguments.max_length: must be at least 1, got 0"), JsonSchemas.problems(s, el("""{"max_length":0}""")))
        assertEquals(listOf("arguments.max_length: must be at most 999999, got 1000000"), JsonSchemas.problems(s, el("""{"max_length":1000000}""")))
        assertEquals(listOf("arguments.q: must be at most 5 characters long, got 6 characters"), JsonSchemas.problems(s, el("""{"q":"abcdef"}""")))
        assertEquals(listOf("arguments.tags: must have at least 2 items, got 1 item"), JsonSchemas.problems(s, el("""{"tags":["a"]}""")))
        assertEquals(listOf("arguments.depth: must be greater than 0, got 0"), JsonSchemas.problems(s, el("""{"depth":0}""")))
        assertEquals(listOf("arguments.step: must be a multiple of 0.5, got 0.7"), JsonSchemas.problems(s, el("""{"step":0.7}""")))
        assertEquals(emptyList(), JsonSchemas.problems(s, el("""{"max_length":5000,"q":"abc","tags":["a","b"],"depth":3,"step":1.5}""")))
        // A quoted number is converted first, then held to the bound.
        val c = JsonSchemas.coerce(s, el("""{"max_length":"0"}"""))
        assertEquals(el("""{"max_length":0}"""), c.value)
        assertEquals(listOf("arguments.max_length: must be at least 1, got 0"), JsonSchemas.problems(s, c.value))
    }
}

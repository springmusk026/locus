package dev.locus.core.data.agent

import dev.locus.core.agent.ApprovalPreview
import dev.locus.core.agent.Tool
import dev.locus.core.agent.ToolException
import dev.locus.core.agent.approvalCommand
import dev.locus.core.agent.cardContent
import dev.locus.core.model.ApprovalPhrase
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * Which of a tool's arguments its approval shows or reports: each is changed at its end, and the card has to change with it; and
 * each is given with nothing in it, which has to stand there too.
 */
internal object ArgumentsSeen {

    /** What the card shows, and what it says it doesn't. */
    private class Drawn(val text: String, val notShown: Set<String>)

    private suspend fun draw(tool: Tool, args: JsonObject): Drawn {
        val line = tool.approvalText(args)
        val content = tool.cardContent(args, line)
        val card = content.preview ?: ApprovalPreview(emptyList())
        return Drawn(listOf(line?.english ?: tool.describe(args), approvalCommand(args.toString()), card.allRows, card.memory, card.diff?.lines).toString(), content.notShown)
    }

    /** The arguments of [tool] that can change without its card showing or reporting it. [forms]: two values for an argument that takes only some texts. */
    suspend fun unseen(tool: Tool, forms: Map<String, Pair<String, String>> = emptyMap()): List<String> {
        val properties = tool.spec.inputSchema["properties"] as? JsonObject ?: return emptyList()
        val args = JsonObject(properties.mapValues { (name, schema) -> sample(name, schema as JsonObject, other = false, forms) })
        val card = draw(tool, args)
        return properties.keys.filter { name ->
            val changed = JsonObject(args + (name to sample(name, properties.getValue(name) as JsonObject, other = true, forms)))
            name !in card.notShown && draw(tool, changed).text == card.text
        }
    }

    /** The arguments of [tool] that can be given empty (`""`, `[]`, `{}`) without its card saying so, or with its line taken for the whole call. Null, and `{}` where the tool says so ([Tool.emptyMeansNone]), are the same as leaving it out. */
    suspend fun unseenEmpty(tool: Tool, forms: Map<String, Pair<String, String>> = emptyMap()): List<String> {
        val properties = tool.spec.inputSchema["properties"] as? JsonObject ?: return emptyList()
        val required = (tool.spec.inputSchema["required"] as? JsonArray).orEmpty().map { (it as JsonPrimitive).content }.toSet()
        val args = properties.filterKeys { it in required }.mapValues { (name, schema) -> sample(name, schema as JsonObject, other = false, forms) }
        return properties.keys.filter { name ->
            val empties = listOf(JsonPrimitive(""), JsonArray(emptyList())) + listOf(JsonObject(emptyMap())).filter { name !in tool.emptyMeansNone }
            empties.any { empty ->
                val given = JsonObject(args + (name to empty))
                try {
                    val content = tool.cardContent(given, tool.approvalText(given))
                    val row = content.preview?.allRows.orEmpty().any { it.valueText?.phrase == ApprovalPhrase.ROW_VALUE_EMPTY }
                    content.lineSaysAll || !row && content.preview?.diff?.lines.isNullOrEmpty()
                } catch (e: ToolException) {
                    // An element of the page or a key can't be left empty: the tool refuses, so nobody is asked.
                    if ("No page is open" in e.message.orEmpty()) throw e
                    false
                }
            }
        }
    }

    private fun sample(name: String, schema: JsonObject, other: Boolean, forms: Map<String, Pair<String, String>>): JsonElement {
        val choices = schema["enum"] as? JsonArray
        return when {
            choices != null -> if (other) choices.last() else choices.first()
            else -> when ((schema["type"] as? JsonPrimitive)?.content) {
                "integer", "number" -> JsonPrimitive(if (other) 8 else 7)
                "boolean" -> JsonPrimitive(!other)
                "array" -> JsonArray(listOf(sample(name, schema["items"] as? JsonObject ?: JsonObject(emptyMap()), other, forms)))
                "object" -> {
                    val members = schema["properties"] as? JsonObject
                    if (members == null) JsonObject(mapOf("x-$name" to text(name, other))) else JsonObject(members.mapValues { (n, s) -> sample(n, s as JsonObject, other, forms) })
                }
                else -> forms[name]?.let { (one, two) -> JsonPrimitive(if (other) two else one) } ?: text(name, other)
            }
        }
    }

    /** A long text that differs only at its end, so one that is cut doesn't count as shown. */
    private fun text(name: String, other: Boolean) = JsonPrimitive("$name " + "and more ".repeat(30) + if (other) "last" else "first")
}

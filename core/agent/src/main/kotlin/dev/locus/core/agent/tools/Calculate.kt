package dev.locus.core.agent.tools

import dev.locus.core.agent.ObjectSchema
import dev.locus.core.agent.Tool
import dev.locus.core.agent.ToolException
import dev.locus.core.agent.ToolResult
import dev.locus.core.agent.calc.CalcException
import dev.locus.core.agent.calc.Calculator
import dev.locus.core.model.Calculations
import dev.locus.core.model.ToolRisk
import dev.locus.core.model.ToolSpec
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import java.time.LocalDate

/**
 * calculate (docs/design/everyday-tools.md): exact arithmetic, unit conversions and date maths, so an
 * answer's numbers don't depend on the model's mental arithmetic. Reads and changes nothing, so it is a
 * read ([ToolRisk.READ], allowed by default, fine in Read-only chats and background runs). Found on
 * demand: it is in [dev.locus.core.agent.ToolDiscovery.DISCOVERY_ONLY].
 */
class Calculate(private val today: () -> LocalDate = { LocalDate.now() }) : Tool {
    override val risk = ToolRisk.READ

    override val spec = ToolSpec(
        Calculations.TOOL,
        "Work numbers out exactly instead of in your head, and show how. Arithmetic with decimals and parentheses " +
            "(+ - * / ^ mod, sqrt( ), abs( ), pi); percentages (“15% of 82.40”, “82.40 + 15%”, “12 is what % of 80”, " +
            "“% change from 80 to 92”); unit conversions (“3.5 km in miles”, “72 °F to C”, “5 GiB in MB”: length, mass, volume, " +
            "temperature, area, speed, data sizes, time); and date maths with YYYY-MM-DD dates or today (“days between 2026-12-05 " +
            "and 2027-03-01”, “2026-12-05 + 90 days”, “today + 2 weeks”, “weekday of 2027-01-01”). Use it whenever a sum, a " +
            "conversion or a date in your answer has to be right.",
        ObjectSchema().string(
            Calculations.EXPRESSION,
            "What to work out, as one line: “(12.5*4)/3”, “15% of 82.40”, “60 mph in km/h”, “2026-12-05 + 90 days”. " +
                "At most ${Calculator.MAX_INPUT} characters.",
        ).build(),
    )

    override fun describe(args: JsonObject) = "Calculate ${expression(args).ifEmpty { "…" }}"

    override suspend fun execute(args: JsonObject): ToolResult {
        val expression = expression(args)
        if (expression.isBlank()) throw ToolException("Give `${Calculations.EXPRESSION}`: what to work out, such as “15% of 82.40”.")
        // A CalcException's message is the whole answer for the model; any other exception is a bug and goes up as it is.
        val calculation = runCatching { Calculator.calculate(expression, today()) }.getOrElse { e ->
            throw if (e is CalcException) ToolException(e.message ?: "Couldn't work that out.") else e
        }
        return ToolResult(calculation.text)
    }

    private fun expression(args: JsonObject) = (args[Calculations.EXPRESSION] as? JsonPrimitive)?.contentOrNull.orEmpty()
}

package dev.locus.core.model

/**
 * calculate: exact arithmetic, unit conversions and date maths, worked out by Locus rather than by the
 * model (docs/design/everyday-tools.md). Pure: it reads nothing and changes nothing.
 */
object Calculations {
    const val TOOL = "calculate"

    /** The one argument: what to work out, as the user would write it. */
    const val EXPRESSION = "expression"
}

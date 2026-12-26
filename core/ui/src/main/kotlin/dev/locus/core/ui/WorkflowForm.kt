package dev.locus.core.ui

import dev.locus.core.model.WorkflowParam
import dev.locus.core.model.WorkflowParamType

// The rules behind the forms that ask for typed inputs (a workflow, research, a saved prompt) and the editor of those inputs.

/** The first `input_1`, `input_2`… that none of [params] has. */
internal fun freeInputName(params: List<WorkflowParam>): String =
    generateSequence(1) { it + 1 }.map { "input_$it" }.first { name -> params.none { it.name == name } }

/** A choice input's options from what's typed: separated by commas (an Arabic keyboard's too), without blanks. */
internal fun optionsIn(text: String): List<String> = text.split(',', '،').map(String::trim).filter(String::isNotEmpty)

/**
 * What the boxes for [parameters] start with, by name: the default, or [initial]'s value. A switch and a short choice
 * always show an answer, so they start with the one they show, off and the first option, when the default gives none.
 */
internal fun startValues(parameters: List<WorkflowParam>, initial: Map<String, String> = emptyMap()): Map<String, String> =
    parameters.associate { p ->
        val given = initial[p.name] ?: p.default.orEmpty()
        p.name to when {
            p.type == WorkflowParamType.BOOLEAN -> given.trim().equals("true", ignoreCase = true).toString()
            p.type == WorkflowParamType.CHOICE && p.options.size in 1..SHORT_CHOICE && given !in p.options -> p.options.first()
            else -> given
        }
    }

/** Required, and neither filled in in [values] nor with a default to fall back to. A choice without options has no box to fill. */
internal fun WorkflowParam.missingIn(values: Map<String, String>): Boolean =
    required && values[name].isNullOrBlank() && default.isNullOrBlank() && !(type == WorkflowParamType.CHOICE && options.isEmpty())

/** Up to this many options show side by side, one of them always picked; more open as a menu. */
internal const val SHORT_CHOICE = 3

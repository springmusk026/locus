package dev.locus.core.model

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/** Reads the calls that run a command: their arguments, and whether their result says that it ran. */
object CommandCalls {
    /** The tools that run a command and answer with its status line and output. */
    val TOOLS = setOf("run_command", "ssh_exec")

    private val STATUS = listOf("Exit code", "Stopped after", "Timed out", "Killed by signal")

    /** The command in a call's [argumentsJson]; null without one. */
    fun command(argumentsJson: String): String? = argument(argumentsJson, "command")

    /** The text a call's [argumentsJson] gives for [name]; null without one. */
    fun argument(argumentsJson: String, name: String): String? = runCatching {
        (Json.parseToJsonElement(argumentsJson) as? JsonObject)?.get(name).let { (it as? JsonPrimitive)?.contentOrNull }
    }.getOrNull()

    /** A command that ran has a status line; a refused or invalid call doesn't. */
    fun ran(result: String): Boolean = STATUS.any(result::startsWith)
}

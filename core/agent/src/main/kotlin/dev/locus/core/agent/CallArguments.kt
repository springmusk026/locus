package dev.locus.core.agent

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** The call's `command` argument (run_command, ssh_exec, a coding agent's shell call) as sent; null when there's none, it's blank, or the JSON doesn't parse. */
fun approvalCommand(argumentsJson: String): String? = argumentsOf(argumentsJson)?.let(::commandOf)

/** The command the card shows in a block of its own: only a text right in the arguments. */
internal fun commandOf(args: JsonObject): String? = (args["command"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.takeIf { it.isNotBlank() }

/** The name of the argument that block shows, if there is one. */
internal fun commandName(args: JsonObject): Set<String> = if (commandOf(args) != null) setOf("command") else emptySet()

/** [argumentsJson] as an object; null when it is anything else. */
fun argumentsOf(argumentsJson: String): JsonObject? = runCatching { Json.parseToJsonElement(argumentsJson) as? JsonObject }.getOrNull()

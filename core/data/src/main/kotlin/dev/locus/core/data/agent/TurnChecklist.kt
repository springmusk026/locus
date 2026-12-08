package dev.locus.core.data.agent

import dev.locus.core.agent.tools.Todos
import dev.locus.core.model.AgentControlTools
import dev.locus.core.model.Message
import dev.locus.core.model.Role
import dev.locus.core.model.TodoItem

/**
 * The checklist a turn keeps with `todo_write` ([RunState.todos], the Live Update's plan bar): a call's list
 * counts once its result says it ran.
 */
internal class TurnChecklist {
    // `todo_write` calls of this turn waiting for their result, by call id.
    private val written = HashMap<String, List<TodoItem>?>()

    /** The list a `todo_write` in [message] just ran with (empty when it cleared the list); null when none did. */
    fun ran(message: Message): List<TodoItem>? = when (message.role) {
        Role.ASSISTANT -> {
            message.toolCalls.filter { it.name == AgentControlTools.TODO_WRITE }.forEach { written[it.id] = Todos.parse(it.argumentsJson) }
            null
        }
        Role.TOOL -> message.toolResults.lastOrNull { it.callId in written && !it.isError }?.let { written[it.callId] }
        else -> null
    }
}

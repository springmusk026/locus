package dev.locus.core.data.agent

import dev.locus.core.model.TodoItem
import dev.locus.core.model.TodoStatus
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** The Live Update's progress bar: one segment per checklist step, filled to the steps done (PlanProgress). */
class PlanProgressTest {
    private fun todos(vararg statuses: TodoStatus) = statuses.mapIndexed { i, s -> TodoItem("Step ${i + 1}", s) }

    @Test
    fun `one segment per step, filled to the steps done and half into the current one`() {
        val plan = PlanProgress.of(todos(TodoStatus.COMPLETED, TodoStatus.COMPLETED, TodoStatus.IN_PROGRESS, TodoStatus.PENDING))!!
        assertEquals(listOf(2, 2, 2, 2), plan.segments)
        assertEquals(8, plan.max)
        assertEquals(5, plan.progress)
    }

    @Test
    fun `nothing started is empty and everything done is full`() {
        assertEquals(0, PlanProgress.of(todos(TodoStatus.PENDING, TodoStatus.PENDING))!!.progress)
        val done = PlanProgress.of(todos(TodoStatus.COMPLETED, TodoStatus.COMPLETED, TodoStatus.COMPLETED))!!
        assertEquals(done.max, done.progress)
    }

    @Test
    fun `no checklist or a single item shows no bar`() {
        assertNull(PlanProgress.of(null))
        assertNull(PlanProgress.of(emptyList()))
        assertNull(PlanProgress.of(todos(TodoStatus.IN_PROGRESS)))
    }

    @Test
    fun `more steps than Android draws share one segment and still count each step`() {
        val ten = PlanProgress.of(todos(*Array(10) { TodoStatus.PENDING }))!!
        assertEquals(10, ten.segments.size)
        val twelve = PlanProgress.of(todos(*Array(12) { if (it < 3) TodoStatus.COMPLETED else TodoStatus.PENDING }))!!
        assertEquals(listOf(24), twelve.segments)
        assertEquals(6, twelve.progress)
    }

    @Test
    fun `the status carries the working chat's plan, but not a locked chat's or a scheduled run's`() {
        val list = todos(TodoStatus.COMPLETED, TodoStatus.IN_PROGRESS, TodoStatus.PENDING)
        assertEquals(PlanProgress.of(list), agentStatus(mapOf("a" to RunState(running = true, todos = list)), emptyList()).plan)
        assertNull(agentStatus(mapOf("a" to RunState(running = true, todos = list)), emptyList(), lockedChats = setOf("a")).plan)
        assertNull(agentStatus(mapOf("a" to RunState(running = true, todos = list, scheduled = true)), emptyList()).plan)
        assertNull(agentStatus(mapOf("a" to RunState(running = true)), emptyList()).plan)
    }
}

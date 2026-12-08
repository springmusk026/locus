package dev.locus.core.data.agent

import dev.locus.core.model.TodoItem
import dev.locus.core.model.TodoStatus

/**
 * The run's checklist as the Live Update's progress bar (Android 16's `Notification.ProgressStyle`,
 * docs/design/android-bridge.md, "Live Update"): one segment per step, in order, each [STEP] long, and the
 * tracker at the end of the steps done, halfway into the step being worked on.
 *
 * [segments] are the segments' lengths; [progress] is where the bar is filled to, out of [max].
 */
internal data class PlanProgress(val segments: List<Int>, val progress: Int) {
    val max: Int get() = segments.sum()

    companion object {
        /** A step's length on the bar: two, so a step in progress can be half filled. */
        const val STEP = 2

        /** Android draws at most this many segments; with more it merges them all into one. */
        const val MAX_SEGMENTS = 10

        /**
         * The bar for [todos]; null when there is no plan to show (no checklist, or a single item, which
         * says nothing a bar would add). More than [MAX_SEGMENTS] steps share one segment, as Android would
         * draw them anyway, and the fill still counts every step.
         */
        fun of(todos: List<TodoItem>?): PlanProgress? = todos?.takeIf { it.size >= 2 }?.let { steps ->
            val done = steps.count { it.status == TodoStatus.COMPLETED }
            val working = if (done < steps.size && steps.any { it.status == TodoStatus.IN_PROGRESS }) 1 else 0
            val segments = if (steps.size <= MAX_SEGMENTS) List(steps.size) { STEP } else listOf(steps.size * STEP)
            PlanProgress(segments, done * STEP + working)
        }
    }
}

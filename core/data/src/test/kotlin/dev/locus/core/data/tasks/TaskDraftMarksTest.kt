package dev.locus.core.data.tasks

import android.content.SharedPreferences
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** task_draft cards' state, kept outside the database (docs/design/scheduled-runs.md, "From a chat"). */
class TaskDraftMarksTest {
    /** A preferences file in memory: what a second instance (the app after a restart) reads back. */
    private class Prefs : SharedPreferences {
        val values = mutableMapOf<String, Any?>()
        override fun getAll(): Map<String, *> = values.toMap()
        override fun getString(key: String, defValue: String?) = values[key] as? String ?: defValue
        override fun getStringSet(key: String, defValues: Set<String>?) = defValues
        override fun getInt(key: String, defValue: Int) = defValue
        override fun getLong(key: String, defValue: Long) = defValue
        override fun getFloat(key: String, defValue: Float) = defValue
        override fun getBoolean(key: String, defValue: Boolean) = defValue
        override fun contains(key: String) = key in values
        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener) = Unit
        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener) = Unit
        override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
            private val changes = mutableMapOf<String, Any?>()
            override fun putString(key: String, value: String?) = apply { changes[key] = value }
            override fun putStringSet(key: String, values: Set<String>?) = apply { changes[key] = values }
            override fun putInt(key: String, value: Int) = apply { changes[key] = value }
            override fun putLong(key: String, value: Long) = apply { changes[key] = value }
            override fun putFloat(key: String, value: Float) = apply { changes[key] = value }
            override fun putBoolean(key: String, value: Boolean) = apply { changes[key] = value }
            override fun remove(key: String) = apply { changes[key] = null }
            override fun clear() = apply { values.clear() }
            override fun commit(): Boolean = true.also { apply() }
            override fun apply() {
                changes.forEach { (k, v) -> if (v == null) values.remove(k) else values[k] = v }
            }
        }
    }

    @Test
    fun `marks are per chat and call, and survive a restart`() = runTest {
        val prefs = Prefs()
        val marks = TaskDraftMarks(prefs)
        assertEquals(emptyMap<String, TaskDraftMark>(), marks.forChat("c1").first())
        marks.dismiss("c1", "m1:t1")
        marks.saved("c1", "m2:t1", "task-9")
        marks.dismiss("c2", "m1:t1")
        assertEquals(mapOf("m1:t1" to TaskDraftMark.Dismissed, "m2:t1" to TaskDraftMark.Saved("task-9")), marks.forChat("c1").first())
        assertEquals(mapOf("m1:t1" to TaskDraftMark.Dismissed), marks.forChat("c2").first())
        assertEquals<Map<String, Any?>>(mapOf("c1/m1:t1" to "DISMISSED", "c1/m2:t1" to "SAVED:task-9", "c2/m1:t1" to "DISMISSED"), prefs.values)

        val again = TaskDraftMarks(prefs)
        assertEquals(marks.marks.value, again.marks.value)
    }

    @Test
    fun `a saved draft stays saved, a dismissed one can still be saved`() = runTest {
        val marks = TaskDraftMarks(null)
        marks.saved("c", "k", "task-1")
        marks.dismiss("c", "k")
        assertEquals(TaskDraftMark.Saved("task-1"), marks.forChat("c").first()["k"])
        marks.dismiss("c", "k2")
        marks.saved("c", "k2", "task-2")
        assertEquals(TaskDraftMark.Saved("task-2"), marks.forChat("c").first()["k2"])
    }

    @Test
    fun `values it doesn't know read as no mark`() = runTest {
        val prefs = Prefs().apply { values += mapOf("c/a" to "SAVED:", "c/b" to "LATER", "c/c" to 3, "c/d" to "SAVED:t") }
        assertEquals(mapOf("d" to TaskDraftMark.Saved("t")), TaskDraftMarks(prefs).forChat("c").first())
        assertNull(TaskDraftMarks(prefs).forChat("other").first()["d"])
    }

    @Test
    fun `the hand-off to Tasks is taken once`() {
        TaskDraftLinks.clear()
        assertNull(TaskDraftLinks.take())
        val prefill = TaskPrefill("", "Check my inbox", origin = TaskOrigin("c1"))
        TaskDraftLinks.open(prefill)
        assertEquals(prefill, TaskDraftLinks.take())
        assertNull(TaskDraftLinks.take())
        assertNull(TaskDraftLinks.requested.value)
    }
}

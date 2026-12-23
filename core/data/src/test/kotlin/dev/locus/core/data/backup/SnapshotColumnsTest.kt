package dev.locus.core.data.backup

import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Every TEXT column of the newest exported Room schema is either cleaned by a backup without keys or kept with a
 * reason ([SnapshotColumns], #847): a new column fails here until it is decided.
 */
class SnapshotColumnsTest {
    @Test
    fun `every TEXT column of the newest schema is cleaned or kept with a reason`() {
        val text = ExportedSchema.columns.mapValues { (_, columns) -> columns.filter { it.second == "TEXT" }.map { it.first }.toSet() }.filterValues { it.isNotEmpty() }
        assertEquals(text, SnapshotColumns.TABLES.mapValues { it.value.keys })
        SnapshotColumns.TABLES.values.flatMap { it.values }.forEach { rule ->
            when (rule) {
                is ColumnRule.Kept -> assertTrue(rule.reason.isNotBlank())
                is ColumnRule.Index -> assertTrue(rule.reason.isNotBlank())
                else -> Unit
            }
        }
    }

    @Test
    fun `each search index is rebuilt from the table its text comes from`() {
        SnapshotColumns.INDEXES.forEach { (table, index) ->
            assertTrue(SnapshotColumns.TABLES.getValue(index).values.all { it is ColumnRule.Index }, index)
            assertTrue(SnapshotColumns.TABLES.getValue(index).keys.all { it in SnapshotColumns.TABLES.getValue(table) }, index)
        }
    }
}

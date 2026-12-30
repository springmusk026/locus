package dev.locus.feature.settings

import kotlin.test.assertEquals
import org.junit.Test

class RowTitlesTest {
    private fun titles(source: String) = RowTitles.of(source)

    @Test
    fun `a title is seen wherever it stands in the call`() {
        assertEquals(listOf("a"), titles("""ListRow(stringResource(R.string.a), subtitle = stringResource(R.string.no))"""))
        assertEquals(listOf("a"), titles("""SwitchRow(checked = on, subtitle = stringResource(R.string.no), title = stringResource(R.string.a))"""))
        assertEquals(listOf("a"), titles("SwitchRow(\n  // (a remark, with a bracket\n  checked = f(1, \"),\"), \n  title = stringResource(R.string.a),\n)"))
    }

    @Test
    fun `a title that depends on something is each of its texts`() {
        assertEquals(listOf("a", "b"), titles("""ListRow(title = if (x) stringResource(R.string.a) else stringResource(R.string.b), onClick = { say(R.string.no) })"""))
        assertEquals(listOf("a", "b"), titles("""ListRow(title = stringResource(when { x -> R.string.a; else -> UiR.string.no }), onClick = {}); AddRow(stringResource(R.string.b)) { add() }"""))
    }

    @Test
    fun `choices, fields and rows of the page's own are seen, their definitions are not`() {
        assertEquals(listOf("a", "b"), titles("""Segmented(listOf(true, false), on, { stringResource(if (it) R.string.a else R.string.b) }, onSelect = {})"""))
        assertEquals(listOf("a", "b"), titles("""Choice(title = stringResource(R.string.a), options = Day.entries, label = { stringResource(R.string.b) })"""))
        assertEquals(listOf("a"), titles("""OutlinedTextField(value = v, onValueChange = { v = it }, label = { Text(stringResource(R.string.a)) }, placeholder = { Text(stringResource(R.string.no)) })"""))
        assertEquals(listOf("a"), titles("""private fun OwnRow(title: String = text(R.string.no)) = OwnField(stringResource(R.string.a))"""))
    }
}

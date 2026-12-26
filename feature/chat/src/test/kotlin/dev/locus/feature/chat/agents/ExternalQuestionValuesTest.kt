package dev.locus.feature.chat.agents

import dev.locus.core.data.acp.AcpElicitField
import dev.locus.core.data.acp.AcpElicitValue
import org.junit.Test
import kotlin.test.assertEquals

/** What a coding agent's number field holds for what was typed, whichever decimal separator the keyboard has. */
class ExternalQuestionValuesTest {

    private val decimal = AcpElicitField.Number("temperature", "Temperature")
    private val whole = AcpElicitField.Number("workers", "Workers", integer = true)

    @Test
    fun `a decimal comma reads as a number`() {
        assertEquals(AcpElicitValue.Number(0.7), numberValue(decimal, "0,7"))
        assertEquals(AcpElicitValue.Number(12.5), numberValue(decimal, " 12,5 "))
        assertEquals(AcpElicitValue.Number(1234.5), numberValue(decimal, "١٬٢٣٤٫٥"))
        assertEquals(AcpElicitValue.Integer(42), numberValue(whole, "٤٢"))
    }

    @Test
    fun `a decimal point still reads as before`() {
        assertEquals(AcpElicitValue.Number(0.7), numberValue(decimal, "0.7"))
        assertEquals(AcpElicitValue.Number(3.0), numberValue(decimal, "3"))
        assertEquals(null, numberValue(decimal, "  "))
    }

    @Test
    fun `anything else is kept as text, which the field reports as not a number`() {
        assertEquals(AcpElicitValue.Text("1,000.5"), numberValue(decimal, "1,000.5"))
        // A comma before exactly three digits may be a thousands separator: left unread, not taken as 1.0.
        assertEquals(AcpElicitValue.Text("1,000"), numberValue(decimal, "1,000"))
        assertEquals(AcpElicitValue.Number(0.125), numberValue(decimal, "0,125"))
        assertEquals(AcpElicitValue.Text("1,2,3"), numberValue(decimal, "1,2,3"))
        assertEquals(AcpElicitValue.Text("abc"), numberValue(decimal, "abc"))
        assertEquals(AcpElicitValue.Text("0,7"), numberValue(whole, "0,7"))
        assertEquals(AcpElicitValue.Integer(4), numberValue(whole, "4"))
    }
}

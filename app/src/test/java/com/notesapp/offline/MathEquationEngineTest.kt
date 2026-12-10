package com.notesapp.offline

import com.notesapp.offline.data.MathEquationEngine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MathEquationEngineTest {

    @Test
    fun blankEquationSumsEveryNumber() {
        assertEquals(10L, MathEquationEngine.evaluate("", listOf(1L, 2L, 3L, 4L)))
    }

    @Test
    fun ordinalEquationUsesTheNthNumber() {
        assertEquals(-4L, MathEquationEngine.evaluate("(1st+2nd)-(3rd+4th)", listOf(1L, 2L, 3L, 4L)))
    }

    @Test
    fun missingOperandCountsAsZero() {
        assertEquals(3L, MathEquationEngine.evaluate("1st+4th", listOf(3L)))
    }

    @Test
    fun invalidEquationReturnsNull() {
        assertEquals(null, MathEquationEngine.evaluate("1st+", listOf(1L)))
    }

    @Test
    fun wholeNumberLinesBecomeOperands() {
        val parse = MathEquationEngine.parse("12\n7\n\n40")
        assertEquals(listOf(12L, 7L, 40L), parse.values)
        assertFalse(parse.hasIgnored)
    }

    @Test
    fun nonWholeNumbersAreReportedInsteadOfSilentlyDropped() {
        // "3.5" and "1,200" are the two shapes that used to disappear without
        // a trace: the sum came out short and nothing said why.
        val parse = MathEquationEngine.parse("12\n3.5\n1,200\nTotal: 40")
        assertEquals(listOf(12L), parse.values)
        assertEquals(listOf("3.5", "1,200", "Total: 40"), parse.ignored)
        assertTrue(parse.hasIgnored)
    }

    @Test
    fun plainTextLinesAreNotTreatedAsIgnoredNumbers() {
        val parse = MathEquationEngine.parse("apples\nbananas\n5")
        assertEquals(listOf(5L), parse.values)
        assertFalse(parse.hasIgnored)
    }
}

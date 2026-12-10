package com.notesapp.offline

import com.notesapp.offline.data.ForceListEngine
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * The force-list math is the heart of the PIN reveal, so these pin down the
 * behaviour the rewrite had to preserve exactly.
 */
class ForceListEngineTest {

    @Test
    fun twoDigitCodesUpToAHundredItems() {
        assertEquals(2, ForceListEngine.codeDigits(List(100) { "item $it" }))
        assertEquals(3, ForceListEngine.codeDigits(List(101) { "item $it" }))
    }

    @Test
    fun forceWordMovesToThePinPosition() {
        val items = listOf("a", "b", "c", "d")
        // PIN "03" -> position 3 -> "a" lands at index 2.
        assertEquals(listOf("b", "c", "a", "d"), ForceListEngine.buildForcedList(items, "a", "03"))
    }

    @Test
    fun zeroCodesMeanLastPosition() {
        val items = listOf("a", "b", "c", "d")
        assertEquals(listOf("b", "c", "d", "a"), ForceListEngine.buildForcedList(items, "a", "00"))
    }

    @Test
    fun unknownForceWordIsInsertedRatherThanIgnored() {
        val items = listOf("a", "b", "c", "d")
        assertEquals(listOf("a", "b", "x", "c", "d"), ForceListEngine.buildForcedList(items, "x", "03"))
    }

    @Test
    fun blankItemsAreDroppedBeforeCounting() {
        val items = listOf("a", "", " ", "b", "c")
        assertEquals(listOf("a", "b", "c"), ForceListEngine.actualItems(items))
    }

    @Test
    fun insertForcedValueCountsTheInsertedItem() {
        val items = listOf("a", "b", "c")
        // 4 items once the value is in: PIN "04" -> last position.
        assertEquals(listOf("a", "b", "c", "word"), ForceListEngine.insertForcedValue(items, "word", "04"))
    }

    @Test
    fun relevantDigitsTakesTheLastCodeDigits() {
        assertEquals("34", ForceListEngine.relevantDigits(listOf("a"), "1234"))
        assertEquals("12", ForceListEngine.relevantDigits(listOf("a"), "12"))
    }
}

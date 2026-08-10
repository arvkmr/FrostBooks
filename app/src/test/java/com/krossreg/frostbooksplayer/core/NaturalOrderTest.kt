package com.krossreg.frostbooksplayer.core

import com.krossreg.frostbooksplayer.core.objects.NaturalOrder
import org.junit.Assert.*
import org.junit.Test

class NaturalOrderTest {

    private fun sorted(vararg items: String): List<String> =
        items.toList().sortedWith(NaturalOrder.comparator)

    @Test
    fun ordersNumbersByValueNotLexicographically() {
        assertEquals(
            listOf("Chapter 2", "Chapter 3", "Chapter 10", "Chapter 21"),
            sorted("Chapter 10", "Chapter 2", "Chapter 21", "Chapter 3")
        )
    }

    @Test
    fun groupsZeroPaddedAndUnpaddedByValue() {
        // 03 and 3 are equal in value; the padded one sorts first, and 31 comes last.
        assertEquals(
            listOf("Chapter 03", "Chapter 3", "Chapter 31"),
            sorted("Chapter 31", "Chapter 3", "Chapter 03")
        )
    }

    @Test
    fun isCaseInsensitive() {
        assertEquals(
            listOf("apple", "Banana", "cherry"),
            sorted("cherry", "apple", "Banana")
        )
    }

    @Test
    fun handlesMultipleNumericRuns() {
        assertEquals(
            listOf("Disc 1 Track 2", "Disc 1 Track 10", "Disc 2 Track 1"),
            sorted("Disc 2 Track 1", "Disc 1 Track 10", "Disc 1 Track 2")
        )
    }

    @Test
    fun handlesLargeNumbersBeyondIntRange() {
        assertEquals(
            listOf("file 9", "file 100000000000000000000"),
            sorted("file 100000000000000000000", "file 9")
        )
    }

    @Test
    fun handlesPureTextAndEmptyStrings() {
        assertEquals(listOf("", "abc", "abd"), sorted("abd", "", "abc"))
    }

    @Test
    fun textPrefixSortsBeforeLonger() {
        assertEquals(listOf("Chapter", "Chapter 1"), sorted("Chapter 1", "Chapter"))
    }
}

package com.krossreg.frostbooksplayer.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AndroidAutoCatalogTest {
    @Test
    fun page_returnsRequestedSlice() {
        assertEquals(listOf(3, 4, 5), AndroidAutoCatalog.page((0..8).toList(), 1, 3))
    }

    @Test
    fun page_handlesBoundsAndOverflow() {
        val items = listOf("a", "b")

        assertEquals(emptyList<String>(), AndroidAutoCatalog.page(items, 4, 10))
        assertEquals(emptyList<String>(), AndroidAutoCatalog.page(items, Int.MAX_VALUE, Int.MAX_VALUE))
        assertEquals(emptyList<String>(), AndroidAutoCatalog.page(items, -1, 10))
        assertEquals(emptyList<String>(), AndroidAutoCatalog.page(items, 0, 0))
    }

    @Test
    fun bookIds_areStrictlyValidated() {
        assertTrue(AndroidAutoCatalog.isBookId("frostbooks:book:42"))
        assertFalse(AndroidAutoCatalog.isBookId("frostbooks:book:"))
        assertFalse(AndroidAutoCatalog.isBookId("book_42_chapter_0"))
        assertFalse(AndroidAutoCatalog.isBookId(AndroidAutoCatalog.LIBRARY_ID))
    }
}

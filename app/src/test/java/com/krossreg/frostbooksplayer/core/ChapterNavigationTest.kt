package com.krossreg.frostbooksplayer.core

import com.krossreg.frostbooksplayer.core.objects.ChapterNavigation
import org.junit.Assert.assertEquals
import org.junit.Test

class ChapterNavigationTest {
    @Test
    fun `previous restarts a chapter after the restart threshold`() {
        assertEquals(4, ChapterNavigation.previousIndex(4, 3f))
    }

    @Test
    fun `previous moves back when chapter has only just started`() {
        assertEquals(3, ChapterNavigation.previousIndex(4, 2.9f))
    }

    @Test
    fun `previous never moves before the first chapter`() {
        assertEquals(0, ChapterNavigation.previousIndex(0, 0f))
    }
}

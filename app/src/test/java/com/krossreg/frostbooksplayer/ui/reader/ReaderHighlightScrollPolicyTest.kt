package com.krossreg.frostbooksplayer.ui.reader

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ReaderHighlightScrollPolicyTest {
    @Test
    fun `fully visible highlight does not scroll`() {
        assertNull(
            ReaderHighlightScrollPolicy.targetScrollY(
                currentScrollY = 1_000,
                viewportTop = 1_020,
                viewportBottom = 1_780,
                highlightTop = 1_200,
                highlightBottom = 1_500,
            ),
        )
    }

    @Test
    fun `highlight below viewport advances a page and places it at the top`() {
        assertEquals(
            1_680,
            ReaderHighlightScrollPolicy.targetScrollY(
                currentScrollY = 1_000,
                viewportTop = 1_020,
                viewportBottom = 1_780,
                highlightTop = 1_700,
                highlightBottom = 1_900,
            ),
        )
    }

    @Test
    fun `sentence following a page advance does not immediately scroll again`() {
        assertNull(
            ReaderHighlightScrollPolicy.targetScrollY(
                currentScrollY = 1_680,
                viewportTop = 1_700,
                viewportBottom = 2_460,
                highlightTop = 1_930,
                highlightBottom = 2_050,
            ),
        )
    }

    @Test
    fun `highlight above viewport scrolls only enough to reveal its top`() {
        assertEquals(
            780,
            ReaderHighlightScrollPolicy.targetScrollY(
                currentScrollY = 1_000,
                viewportTop = 1_020,
                viewportBottom = 1_780,
                highlightTop = 800,
                highlightBottom = 1_100,
            ),
        )
    }
}

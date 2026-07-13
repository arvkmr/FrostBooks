package com.krossreg.frostbooksplayer.core

import org.junit.Assert.*
import org.junit.Test

class M4bClassifierTest {

    private fun input(
        fileName: String = "book.m4b",
        siblingM4bCount: Int = 1,
        durationHours: Double = 2.0,
        discTag: String? = null,
        trackTag: String? = null,
        title: String? = null,
        album: String? = null,
        chapterCount: Int = 0,
    ) = M4bClassifier.ScoreInput(fileName, siblingM4bCount, durationHours, discTag, trackTag, title, album, chapterCount)

    // ── Signal 1: filename patterns ──────────────────────────────────────

    @Test
    fun `part filename pattern scores as part`() {
        val result = M4bClassifier.score(input(fileName = "Book Part 1.m4b"))
        assertTrue("Part-1 filename should classify as part", result.isPart)
        assertTrue(result.score > M4bClassifier.PART_THRESHOLD)
    }

    @Test
    fun `disc pattern in filename scores as part`() {
        val result = M4bClassifier.score(input(fileName = "Disc 2.m4b"))
        assertTrue(result.isPart)
    }

    @Test
    fun `whole-book filename pattern scores as whole`() {
        val result = M4bClassifier.score(input(fileName = "Unabridged Edition.m4b"))
        assertFalse(result.isPart)
        assertTrue(result.score <= M4bClassifier.PART_THRESHOLD)
    }

    @Test
    fun `complete edition pattern scores as whole`() {
        val result = M4bClassifier.score(input(fileName = "Complete Audiobook.m4b"))
        assertFalse(result.isPart)
    }

    @Test
    fun `omnibus pattern scores as whole`() {
        val result = M4bClassifier.score(input(fileName = "Series Omnibus.m4b"))
        assertFalse(result.isPart)
    }

    // ── Signal 2: folder context ─────────────────────────────────────────

    @Test
    fun `sole M4B nudges toward whole`() {
        val result = M4bClassifier.score(input(siblingM4bCount = 1, durationHours = 2.0))
        assertFalse(result.isPart)
    }

    @Test
    fun `multiple siblings score as part`() {
        val result = M4bClassifier.score(input(siblingM4bCount = 3, durationHours = 2.0))
        assertTrue(result.isPart)
    }

    // ── Signal 3: duration ───────────────────────────────────────────────

    @Test
    fun `short duration scores toward part`() {
        // 0.5h → duration: (2.0-0.5)*12 = +18, offset by sole-M4B -10 = net +8
        val result = M4bClassifier.score(input(durationHours = 0.5))
        assertTrue("Short file should lean toward part, got score ${result.score}", result.score > 0)
        assertTrue(result.signals.any { it.contains("Duration") })
    }

    @Test
    fun `long duration scores as whole`() {
        // 8h → (2.0-8.0)*12 = -72 → capped at -35
        val result = M4bClassifier.score(input(durationHours = 8.0))
        assertFalse(result.isPart)
        assertTrue(result.score < -20)
    }

    // ── Signal 4: disc tag ───────────────────────────────────────────────

    @Test
    fun `multi-disc tag scores as part`() {
        val result = M4bClassifier.score(input(discTag = "2/4"))
        assertTrue(result.isPart)
    }

    @Test
    fun `disc 1 with unknown total gives moderate score`() {
        val result = M4bClassifier.score(input(discTag = "1"))
        assertTrue(result.score > 0)  // +15 from disc 1
    }

    // ── Signal 7: chapters ───────────────────────────────────────────────

    @Test
    fun `many chapters score as whole book`() {
        val result = M4bClassifier.score(input(
            fileName = "Book.m4b",
            durationHours = 8.0,
            chapterCount = 25
        ))
        assertFalse(result.isPart)
    }

    @Test
    fun `no chapters with part indicators scores as part`() {
        val result = M4bClassifier.score(input(
            fileName = "Part 2.m4b",
            siblingM4bCount = 3,
            durationHours = 0.5,
            chapterCount = 0
        ))
        assertTrue(result.isPart)
    }

    // ── Combined signals ─────────────────────────────────────────────────

    @Test
    fun `typical standalone book is whole`() {
        val result = M4bClassifier.score(input(
            fileName = "Great Expectations.m4b",
            siblingM4bCount = 1,
            durationHours = 6.5,
            chapterCount = 30,
            title = "Great Expectations",
            album = "Great Expectations"
        ))
        assertFalse("Full-length book with chapters should be whole", result.isPart)
    }

    @Test
    fun `typical part file is part`() {
        val result = M4bClassifier.score(input(
            fileName = "CD 3.m4b",
            siblingM4bCount = 4,
            durationHours = 1.0,
            chapterCount = 2,
            discTag = "3"
        ))
        assertTrue("Short CD-rip with disc tag should be part", result.isPart)
    }

    // ── Confidence ───────────────────────────────────────────────────────

    @Test
    fun `confidence is always in valid range`() {
        for (hours in listOf(0.3, 1.0, 2.0, 5.0, 12.0)) {
            val result = M4bClassifier.score(input(durationHours = hours))
            assertTrue("Confidence ${result.confidence} out of range", result.confidence in 0.1f..0.97f)
        }
    }
}

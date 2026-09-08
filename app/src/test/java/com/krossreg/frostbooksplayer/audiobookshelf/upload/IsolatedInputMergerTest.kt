package com.krossreg.frostbooksplayer.audiobookshelf.upload

import androidx.work.Data
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Regression (2026-09-07): batch uploads run as a WorkManager chain, and the
 * default OverwritingInputMerger stamped the previous worker's OUTPUT over the
 * next worker's INPUT — the shared "title" key relabeled every later book as
 * the first book, so all uploads merged into one server folder. This merger
 * guarantees each worker sees exactly its own inputData.
 */
class IsolatedInputMergerTest {

    @Test
    fun mergeKeepsOnlyTheWorkersOwnInput() {
        val ownInput = Data.Builder()
            .putString("title", "Book 02 - Children of Ruin")
            .putLong("audiobook_id", 42L)
            .build()
        val parentOutput = Data.Builder()
            .putString("title", "Book 01 - Children of Memory")
            .putInt("file_count", 3)
            .build()

        val merged = IsolatedInputMerger().merge(listOf(ownInput, parentOutput))

        assertEquals(ownInput, merged)
        assertEquals("Book 02 - Children of Ruin", merged.getString("title"))
        assertEquals(42L, merged.getLong("audiobook_id", -1L))
    }

    @Test
    fun mergeWithNoInputsYieldsEmptyData() {
        assertEquals(Data.EMPTY, IsolatedInputMerger().merge(emptyList()))
    }
}

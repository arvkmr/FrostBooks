package com.krossreg.frostbooksplayer.core.listenread

import com.krossreg.frostbooksplayer.core.db.EbookEntity
import org.junit.Assert.assertEquals
import org.junit.Test

class ListenReadBookRankerTest {
    @Test
    fun `normalizes subtitle punctuation and ranks author match first`() {
        val exact = ebook(1, "The Left Hand of Darkness", "Ursula K. Le Guin")
        val other = ebook(2, "Left Hand", "Someone Else")

        val ranked = ListenReadBookRanker.rank(
            "The Left Hand of Darkness: A Novel",
            "Ursula Le Guin",
            listOf(other, exact),
        )

        assertEquals(1, ranked.first().id)
    }

    private fun ebook(id: Int, name: String, author: String) = EbookEntity(
        id = id,
        name = name,
        author = author,
        path = "content://ebooks/$id.epub",
        coverPath = "",
    )
}

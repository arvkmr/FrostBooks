package com.krossreg.frostbooksplayer.goodreads

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.jsoup.Jsoup
import java.time.LocalDate

class GoodreadsMatcherTest {
    @Test
    fun `normalizes subtitle series information and reordered author names`() {
        val best = GoodreadsMatcher.best(
            listOf(
                GoodreadsSearchResult("wrong", "Return of the Rune Bound Professor 6", "Actus", "/book/show/6", "cover"),
                GoodreadsSearchResult("right", "Return of the Rune Bound Professor 7 (The Runebound Professor, #7)", "Actus", "/book/show/7", "cover")
            ),
            "Return of the Runebound Professor 7: A progression fantasy epic",
            "Actus"
        )
        assertEquals("right", best?.id)
    }

    @Test
    fun `title prefix and Last First author form match`() {
        val best = GoodreadsMatcher.best(
            listOf(GoodreadsSearchResult("1", "Gironimo! Riding the Very Terrible 1914 Tour of Italy", "Doe, Jane", "/book/show/1")),
            "Gironimo!", "Jane Doe"
        )
        assertEquals("1", best?.id)
    }

    @Test
    fun `real cover wins an otherwise exact tie`() {
        val best = GoodreadsMatcher.best(
            listOf(
                GoodreadsSearchResult("no-cover", "Example Book 7", "Author", "/book/show/1"),
                GoodreadsSearchResult("cover", "Example Book 7", "Author", "/book/show/2", "https://images.example/cover.jpg")
            ), "Example Book 7", "Author"
        )
        assertEquals("cover", best?.id)
    }

    @Test
    fun `search parser keeps book metadata and ignores stock cover`() {
        val result = GoodreadsSearchResultParser.parse("""
            <tr itemscope itemtype="http://schema.org/Book">
              <td><a class="bookTitle" href="/book/show/12345-example"><span itemprop="name">Example Book</span></a></td>
              <td><a class="authorName"><span itemprop="name">Jane Doe</span></a></td>
              <td><img src="https://images.example/nophoto.jpg" /></td>
            </tr>
        """.trimIndent()).single()
        assertEquals("12345", result.id)
        assertEquals("Example Book", result.title)
        assertEquals("Jane Doe", result.author)
        assertNull(result.coverUrl)
    }

    @Test
    fun `blank cover links are ignored and cannot crash matching`() {
        val results = GoodreadsSearchResultParser.parse("""
            <div><a href="/book/show/111-cover"><img src="cover.jpg" /></a></div>
            <div><a class="bookTitle" href="/book/show/222-real"><span>Real Book</span></a><a class="authorName">Author</a></div>
        """.trimIndent())
        assertEquals(listOf("222"), results.map { it.id })
        assertEquals("222", GoodreadsMatcher.best(results, "Real Book", "Author")?.id)
    }

    @Test
    fun `read date parser skips unrelated review form and fills legacy date selects`() {
        val document = Jsoup.parse("""
            <form action="/review/list"><input name="search[query]"></form>
            <form action="/review/update/42">
              <select name="review[read_at(2i)]"><option value="07">July</option></select>
              <select name="review[read_at(3i)]"><option value="14">14</option></select>
              <select name="review[read_at(1i)]"><option value="2026">2026</option></select>
            </form>
        """.trimIndent())

        val form = GoodreadsReadDateForm.find(document)!!
        assertEquals("/review/update/42", form.attr("action"))
        assertTrue(GoodreadsReadDateForm.apply(form, LocalDate.of(2026, 7, 14)))
        assertEquals("07", form.selectFirst("[name='review[read_at(2i)]']")?.`val`())
        assertEquals("14", form.selectFirst("[name='review[read_at(3i)]']")?.`val`())
        assertEquals("2026", form.selectFirst("[name='review[read_at(1i)]']")?.`val`())
    }

    @Test
    fun `read date parser fills modern finished date input without changing start date`() {
        val document = Jsoup.parse("""
            <form id="editReviewForm" action="/review/update/42">
              <input type="date" name="review[date_started]" value="2026-07-01">
              <input type="date" name="review[finished_at]">
            </form>
        """.trimIndent())

        val form = GoodreadsReadDateForm.find(document)!!
        assertTrue(GoodreadsReadDateForm.apply(form, LocalDate.of(2026, 7, 14)))
        assertEquals("2026-07-01", form.selectFirst("[name='review[date_started]']")?.`val`())
        assertEquals("2026-07-14", form.selectFirst("[name='review[finished_at]']")?.`val`())
    }

    @Test
    fun `read date parser supplies legacy date parameters when current review form omits controls`() {
        val document = Jsoup.parse("""
            <form action="/search"><input name="q"></form>
            <form action="/review/update/244468686">
              <input name="authenticity_token" value="secret">
              <textarea name="review[review]"></textarea>
              <input type="hidden" name="review[spoiler_flag]" value="0">
              <input type="checkbox" name="review[spoiler_flag]" value="1">
            </form>
        """.trimIndent())

        val form = GoodreadsReadDateForm.find(document)!!
        assertTrue(GoodreadsReadDateForm.apply(form, LocalDate.of(2026, 7, 10)))
        assertEquals("2026", form.selectFirst("[name='review[read_at(1i)]']")?.`val`())
        assertEquals("7", form.selectFirst("[name='review[read_at(2i)]']")?.`val`())
        assertEquals("10", form.selectFirst("[name='review[read_at(3i)]']")?.`val`())
    }
}

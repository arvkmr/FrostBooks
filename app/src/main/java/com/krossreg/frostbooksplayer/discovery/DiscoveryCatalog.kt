package com.krossreg.frostbooksplayer.discovery

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.jsoup.Jsoup
import java.net.HttpURLConnection
import java.net.URL

object DiscoveryCatalog {
    const val GUTENBERG_TOP_URL = "https://www.gutenberg.org/browse/scores/top"

    val audiobooks = listOf(
        DiscoverBook(
            catalogId = "4135",
            title = "The Adventures of Sherlock Holmes (version 2)",
            author = "Sir Arthur Conan Doyle",
            type = DiscoverBookType.AUDIOBOOK,
            source = "LibriVox",
            details = "Narrated by Ruth Golding • 13h 29m • 388.6 MB",
            downloadUrl = "https://archive.org/compress/adventures_sherlock_holmes_rg_librivox/formats=64KBPS%20MP3&file=/adventures_sherlock_holmes_rg_librivox.zip",
            fileName = "The Adventures of Sherlock Holmes",
        ),
        DiscoverBook(
            catalogId = "4023",
            title = "Pride and Prejudice (version 4)",
            author = "Jane Austen",
            type = DiscoverBookType.AUDIOBOOK,
            source = "LibriVox",
            details = "Narrated by Elizabeth Klett • 11h 9m • 321.6 MB",
            downloadUrl = "https://archive.org/compress/prideandprejudice_1005_librivox/formats=64KBPS%20MP3&file=/prideandprejudice_1005_librivox.zip",
            fileName = "Pride and Prejudice",
        ),
        DiscoverBook(
            catalogId = "12966",
            title = "Dracula (version 4)",
            author = "Bram Stoker",
            type = DiscoverBookType.AUDIOBOOK,
            source = "LibriVox",
            details = "Narrated by Corrinne LePage • 15h 33m • 438 MB",
            downloadUrl = "https://archive.org/compress/dracula_v4_1903_librivox/formats=64KBPS%20MP3&file=/dracula_v4_1903_librivox.zip",
            fileName = "Dracula",
        ),
    )

    data class EbookCatalogResult(
        val books: List<DiscoverBook>,
        val usedFallback: Boolean,
    )

    suspend fun loadTopEbooks(): EbookCatalogResult = withContext(Dispatchers.IO) {
        val remote = runCatching { fetchTopPage() }
            .map(::parseTopEbooks)
            .getOrDefault(emptyList())
        if (remote.size >= TOP_EBOOK_COUNT) {
            EbookCatalogResult(remote.take(TOP_EBOOK_COUNT), usedFallback = false)
        } else {
            EbookCatalogResult(fallbackEbooks(), usedFallback = true)
        }
    }

    internal fun parseTopEbooks(html: String): List<DiscoverBook> {
        val document = Jsoup.parse(html, GUTENBERG_TOP_URL)
        val list = document.getElementById("books-last1")?.nextElementSibling()
            ?: return emptyList()
        return list.select("li > a[href^=/ebooks/]")
            .mapNotNull { anchor ->
                val id = EBOOK_PATH_REGEX.find(anchor.attr("href"))?.groupValues?.get(1)
                    ?: return@mapNotNull null
                val label = anchor.text().replace(DOWNLOAD_COUNT_REGEX, "").trim()
                val byIndex = label.lastIndexOf(" by ")
                val title = if (byIndex > 0) label.substring(0, byIndex).trim() else label
                val author = if (byIndex > 0) label.substring(byIndex + 4).trim() else "Unknown"
                if (title.isBlank()) return@mapNotNull null
                gutenbergBook(id, title, author)
            }
            .distinctBy(DiscoverBook::catalogId)
            .take(TOP_EBOOK_COUNT)
    }

    internal fun safeFileName(value: String): String = value
        .replace(INVALID_FILE_CHARS, "_")
        .replace(WHITESPACE, " ")
        .trim(' ', '.')
        .take(MAX_FILE_NAME_LENGTH)
        .ifBlank { "book" }

    private fun fetchTopPage(): String {
        val connection = URL(GUTENBERG_TOP_URL).openConnection() as HttpURLConnection
        return try {
            connection.requestMethod = "GET"
            connection.instanceFollowRedirects = true
            connection.connectTimeout = 15_000
            connection.readTimeout = 20_000
            connection.setRequestProperty("User-Agent", USER_AGENT)
            check(connection.responseCode in 200..299) {
                "Project Gutenberg returned HTTP ${connection.responseCode}"
            }
            connection.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
        } finally {
            connection.disconnect()
        }
    }

    private fun gutenbergBook(id: String, title: String, author: String) = DiscoverBook(
        catalogId = id,
        title = title,
        author = author,
        type = DiscoverBookType.EBOOK,
        source = "Project Gutenberg",
        details = "EPUB with images",
        downloadUrl = "https://www.gutenberg.org/ebooks/$id.epub3.images",
        fileName = "${safeFileName(title)} - ${safeFileName(author)}.epub",
    )

    private fun fallbackEbooks(): List<DiscoverBook> = FALLBACK_TOP_EBOOKS.map { entry ->
        gutenbergBook(entry.id, entry.title, entry.author)
    }

    private data class FallbackBook(val id: String, val title: String, val author: String)

    private val FALLBACK_TOP_EBOOKS = listOf(
        FallbackBook("1727", "The Odyssey", "Homer"),
        FallbackBook("2701", "Moby Dick; Or, The Whale", "Herman Melville"),
        FallbackBook("1342", "Pride and Prejudice", "Jane Austen"),
        FallbackBook("2641", "A Room with a View", "E. M. Forster"),
        FallbackBook("1513", "Romeo and Juliet", "William Shakespeare"),
        FallbackBook("2554", "Crime and Punishment", "Fyodor Dostoyevsky"),
        FallbackBook("65238", "The Secret of Chimneys", "Agatha Christie"),
        FallbackBook("67979", "The Blue Castle: a novel", "L. M. Montgomery"),
        FallbackBook("1661", "The Adventures of Sherlock Holmes", "Arthur Conan Doyle"),
        FallbackBook("3268", "The Mysteries of Udolpho", "Ann Ward Radcliffe"),
        FallbackBook("2465", "Carmen", "Prosper Mérimée"),
        FallbackBook("11", "Alice's Adventures in Wonderland", "Lewis Carroll"),
        FallbackBook("34413", "The Love Letters of Mary Wollstonecraft to Gilbert Imlay", "Mary Wollstonecraft"),
        FallbackBook("1260", "Jane Eyre: An Autobiography", "Charlotte Brontë"),
        FallbackBook("5197", "My Life — Volume 1", "Richard Wagner"),
        FallbackBook("2868", "The Green Mummy", "Fergus Hume"),
        FallbackBook("24855", "Concrete Construction: Methods and Costs", "Halbert Powers Gillette and Charles Shattuck Hill"),
        FallbackBook("100", "The Complete Works of William Shakespeare", "William Shakespeare"),
        FallbackBook("145", "Middlemarch", "George Eliot"),
        FallbackBook("2680", "Meditations", "Marcus Aurelius"),
        FallbackBook("345", "Dracula", "Bram Stoker"),
        FallbackBook("21500", "Memoirs of the Court of Queen Elizabeth", "Lucy Aikin"),
        FallbackBook("3011", "The Lady of the Lake", "Walter Scott"),
        FallbackBook("62215", "Le Fantôme de l'Opéra", "Gaston Leroux"),
        FallbackBook("50285", "Dr. Mabuse, der Spieler", "Norbert Jacques"),
    )

    private const val TOP_EBOOK_COUNT = 25
    private const val MAX_FILE_NAME_LENGTH = 120
    private const val USER_AGENT = "FrostBooks/1.0 (Android; public-domain catalog download)"
    private val EBOOK_PATH_REGEX = Regex("^/ebooks/(\\d+)")
    private val DOWNLOAD_COUNT_REGEX = Regex("\\s+\\(\\d+\\)$")
    private val INVALID_FILE_CHARS = Regex("[\\\\/:*?\"<>|]")
    private val WHITESPACE = Regex("\\s+")
}

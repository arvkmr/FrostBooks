package com.krossreg.frostbooksplayer.core

import android.content.Context
import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import me.ag2s.epublib.domain.TOCReference
import me.ag2s.epublib.domain.EpubBook
import me.ag2s.epublib.epub.EpubReader
import org.jsoup.Jsoup

object EpubParser {

    private var cachedBook: EpubBook? = null
    private var cachedUri: Uri? = null

    private suspend fun getBook(context: Context, uri: Uri): EpubBook = withContext(Dispatchers.IO) {
        if (cachedUri == uri && cachedBook != null) {
            return@withContext cachedBook!!
        }
        val book = context.contentResolver.openInputStream(uri)?.use { inputStream ->
            EpubReader().readEpub(inputStream)
        } ?: throw Exception("Could not open EPUB file")
        
        cachedUri = uri
        cachedBook = book
        book
    }

    // 1. LIGHTWEIGHT: Only reads the Table of Contents (Takes milliseconds)
    suspend fun parseEpubMetadata(context: Context, uri: Uri): List<Chapter> = withContext(Dispatchers.IO) {
        val chapters = mutableListOf<Chapter>()
        try {
            val book = getBook(context, uri)
            val spineReferences = book.spine.spineReferences

            // Build TOC Map: href (without fragment) -> list of TOC titles
            val titleMap = mutableMapOf<String, MutableList<String>>()
            fun buildTitleMap(refs: List<TOCReference>?) {
                refs?.forEach { ref ->
                    val href = ref.resource?.href?.substringBefore('#')
                    if (href != null) {
                        titleMap.getOrPut(href) { mutableListOf() }.add(ref.title)
                    }
                    buildTitleMap(ref.children)
                }
            }
            buildTitleMap(book.tableOfContents.tocReferences)

            spineReferences.forEachIndexed { index, spineReference ->
                val href = spineReference.resource.href
                
                // Priority 1: Table of Contents title
                var title = titleMap[href]?.firstOrNull()

                // Priority 2: Guess from filename (Cover, Title Page, etc.)
                if (title == null) {
                    title = guessTitleFromFileName(href)
                }

                // Priority 3: Extract from HTML content (Title or H1)
                if (title == null) {
                    title = tryExtractTitle(spineReference.resource)
                }

                // Priority 4: Fallback to "Section X" (avoiding "Chapter" to prevent confusion)
                if (title == null) {
                    title = "Section ${index + 1}"
                }
                
                chapters.add(Chapter(title, "", index))
            }
        } catch (e: Exception) {
            e.printStackTrace()
        }
        return@withContext chapters
    }

    private fun guessTitleFromFileName(href: String): String? {
        val name = href.lowercase().substringAfterLast('/')
        return when {
            name.contains("cover") -> "Cover"
            name.contains("title") -> "Title Page"
            name.contains("author") -> "Author Information"
            name.contains("copyr") -> "Copyright"
            name.contains("ack") -> "Acknowledgements"
            name.contains("intro") -> "Introduction"
            name.contains("map") -> "Map"
            name.contains("dedic") -> "Dedication"
            name.contains("toc") || name.contains("content") -> "Table of Contents"
            name.contains("prolog") -> "Prologue"
            name.contains("epilog") -> "Epilogue"
            name.contains("glossary") -> "Glossary"
            else -> null
        }
    }

    private fun tryExtractTitle(resource: me.ag2s.epublib.domain.Resource): String? {
        return try {
            val data = resource.data
            // Only parse the first 4KB for efficiency
            val snippet = String(data, 0, minOf(data.size, 4096), Charsets.UTF_8)
            val doc = Jsoup.parse(snippet)
            
            // Try <h1> first as it's most likely the chapter title
            val h1 = doc.select("h1, h2").firstOrNull()?.text()?.trim()
            if (!h1.isNullOrBlank() && h1.length < 100) return h1

            // Fallback to <title>
            val title = doc.title().trim()
            if (!title.isNullOrBlank() && !title.endsWith(".html", true) && !title.endsWith(".xhtml", true)) {
                return title
            }
            
            null
        } catch (e: Exception) {
            null
        }
    }

    // 2. HEAVY: Only parses the text for ONE specific chapter when requested
    suspend fun getChapterText(context: Context, uri: Uri, chapterIndex: Int): String = withContext(Dispatchers.Default) {
        try {
            val book = getBook(context, uri)
            val spineReferences = book.spine.spineReferences

            if (chapterIndex !in spineReferences.indices) return@withContext ""

            val resource = spineReferences[chapterIndex].resource
            val htmlContent = String(resource.data, Charsets.UTF_8)

            val document = Jsoup.parse(htmlContent)
            document.select("script, style").remove()
            
            // Preserve image tags by converting them to a recognizable placeholder
            // We'll use a custom tag format that the reader can identify: [IMAGE:href]
            document.select("img").forEach { img ->
                val src = img.attr("src")
                if (src.isNotBlank()) {
                    img.after("\n\n[IMAGE:$src]\n\n")
                }
                img.remove()
            }

            document.select("p, br").append("\\n")

            return@withContext document.body().text()
                .replace("\\n ", "\n")
                .replace(" \\n", "\n")
                .trim()
        } catch (e: Exception) {
            e.printStackTrace()
            return@withContext "Error loading chapter content."
        }
    }

    /**
     * Extracts an image from the EPUB as a ByteArray.
     */
    suspend fun getImage(context: Context, bookUri: Uri, imageHref: String): ByteArray? = withContext(Dispatchers.IO) {
        try {
            val book = getBook(context, bookUri)
            // Hrefs in the HTML might be relative to the chapter file.
            // epublib usually handles resource lookups by href.
            val resource = book.resources.getByHref(imageHref)
            return@withContext resource?.data
        } catch (e: Exception) {
            e.printStackTrace()
        }
        return@withContext null
    }
}

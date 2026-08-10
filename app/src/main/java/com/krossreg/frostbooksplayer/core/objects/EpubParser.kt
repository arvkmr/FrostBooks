package com.krossreg.frostbooksplayer.core.objects

import android.content.Context
import android.net.Uri
import com.krossreg.frostbooksplayer.core.Chapter
import com.krossreg.frostbooksplayer.core.EpubChapterParser
import com.krossreg.frostbooksplayer.core.EpubNavigationPoint
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import me.ag2s.epublib.domain.TOCReference
import me.ag2s.epublib.domain.EpubBook
import me.ag2s.epublib.domain.Resource
import me.ag2s.epublib.epub.EpubReader
import org.jsoup.Jsoup
import kotlin.collections.plusAssign

object EpubParser {

    private var cachedBook: EpubBook? = null
    private var cachedUri: Uri? = null
    private val cacheMutex = Mutex()

    private suspend fun getBook(context: Context, uri: Uri): EpubBook = withContext(Dispatchers.IO) {
        cacheMutex.withLock {
            cachedBook?.takeIf { cachedUri == uri }?.let { return@withLock it }
            val book = context.contentResolver.openInputStream(uri)?.use { inputStream ->
                EpubReader().readEpub(inputStream)
            } ?: throw Exception("Could not open EPUB file")

            cachedBook = book
            cachedUri = uri
            book
        }
    }

    // 1. LIGHTWEIGHT: Only reads the Table of Contents (Takes milliseconds)
    suspend fun parseEpubMetadata(context: Context, uri: Uri): List<Chapter> = withContext(Dispatchers.IO) {
        try {
            val book = getBook(context, uri)
            val navigationPoints = mutableListOf<EpubNavigationPoint>()
            fun collectNavigationPoints(refs: List<TOCReference>?) {
                refs?.forEach { ref ->
                    val resource = ref.resource
                    if (resource != null) {
                        navigationPoints plusAssign EpubNavigationPoint(
                            title = ref.title.orEmpty(),
                            resourceHref = resource.href.substringBefore('#'),
                            fragmentId = ref.fragmentId
                        )
                    }
                    collectNavigationPoints(ref.children)
                }
            }
            collectNavigationPoints(book.tableOfContents.tocReferences)

            // The TOC describes logical chapters. Several of them may point into the
            // same physical XHTML resource using different fragments.
            val tocChapters = EpubChapterParser.buildChapters(navigationPoints)
            if (tocChapters.isNotEmpty()) return@withContext tocChapters

            val chapters = mutableListOf<Chapter>()
            val spineReferences = book.spine.spineReferences
            spineReferences.forEachIndexed { index, spineReference ->
                val href = spineReference.resource.href

                // No usable navigation document: recover one chapter per spine item.
                var title = guessTitleFromFileName(href)

                if (title == null) {
                    title = tryExtractTitle(spineReference.resource)
                }

                if (title == null) {
                    title = "Section ${index + 1}"
                }

                chapters.add(Chapter(title, "", index, sourceHref = href))
            }
            return@withContext chapters
        } catch (e: Exception) {
            e.printStackTrace()
            return@withContext emptyList()
        }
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

    private fun tryExtractTitle(resource: Resource): String? {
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
    suspend fun getChapterText(context: Context, uri: Uri, chapter: Chapter): String = withContext(Dispatchers.Default) {
        try {
            val book = getBook(context, uri)
            val resource = chapter.sourceHref?.let { book.resources.getByHref(it) }
                ?: book.spine.spineReferences.getOrNull(chapter.index)?.resource
                ?: return@withContext ""
            val htmlContent = String(resource.data, Charsets.UTF_8)
            return@withContext EpubChapterParser.extractChapterText(htmlContent, chapter)
        } catch (e: Exception) {
            e.printStackTrace()
            return@withContext ""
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

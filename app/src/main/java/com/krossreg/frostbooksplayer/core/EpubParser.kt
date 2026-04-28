package com.krossreg.frostbooksplayer.core

import android.content.Context
import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import me.ag2s.epublib.domain.TOCReference
import me.ag2s.epublib.epub.EpubReader
import org.jsoup.Jsoup

object EpubParser {

    // 1. LIGHTWEIGHT: Only reads the Table of Contents (Takes milliseconds)
    suspend fun parseEpubMetadata(context: Context, uri: Uri): List<Chapter> = withContext(Dispatchers.IO) {
        val chapters = mutableListOf<Chapter>()
        try {
            context.contentResolver.openInputStream(uri)?.use { inputStream ->
                val book = EpubReader().readEpub(inputStream)
                val spineReferences = book.spine.spineReferences

                // Build TOC Map
                val titleMap = mutableMapOf<String, String>()
                fun buildTitleMap(refs: List<TOCReference>?) {
                    refs?.forEach { ref ->
                        ref.resource?.href?.let { href -> titleMap[href] = ref.title }
                        buildTitleMap(ref.children)
                    }
                }
                buildTitleMap(book.tableOfContents.tocReferences)

                spineReferences.forEachIndexed { index, spineReference ->
                    val href = spineReference.resource.href
                    val title = titleMap[href] ?: "Chapter ${index + 1}"
                    // Notice we pass an EMPTY string for content here. No Jsoup!
                    chapters.add(Chapter(title, "", index))
                }
            }
        } catch (e: Exception) {
            e.printStackTrace()
        }
        return@withContext chapters
    }

    // 2. HEAVY: Only parses the text for ONE specific chapter when requested
    suspend fun getChapterText(context: Context, uri: Uri, chapterIndex: Int): String = withContext(Dispatchers.Default) {
        try {
            context.contentResolver.openInputStream(uri)?.use { inputStream ->
                val book = EpubReader().readEpub(inputStream)
                val spineReferences = book.spine.spineReferences

                if (chapterIndex !in spineReferences.indices) return@withContext ""

                val resource = spineReferences[chapterIndex].resource
                val htmlContent = String(resource.data, Charsets.UTF_8)

                val document = Jsoup.parse(htmlContent)
                document.select("script, style").remove()
                document.select("p, br").append("\\n")

                return@withContext document.body().text()
                    .replace("\\n ", "\n")
                    .replace(" \\n", "\n")
                    .trim()
            }
        } catch (e: Exception) {
            e.printStackTrace()
            return@withContext "Error loading chapter content."
        }
        return@withContext ""
    }
}
package com.krossreg.frostbooksplayer.core

import android.content.Context
import android.net.Uri
import me.ag2s.epublib.domain.EpubBook
import me.ag2s.epublib.epub.EpubReader
import me.ag2s.epublib.domain.TOCReference
import org.jsoup.Jsoup
import java.io.InputStream

object EpubParser {

    fun parseEpub(context: Context, uri: Uri): List<Chapter> {
        val chapters = mutableListOf<Chapter>()
        try {
            val inputStream: InputStream? = context.contentResolver.openInputStream(uri)
            if (inputStream != null) {
                val book: EpubBook = EpubReader().readEpub(inputStream)
                val spineReferences = book.getSpine().getSpineReferences()
                
                spineReferences.forEachIndexed { index, spineReference ->
                    val resource = spineReference.getResource()
                    val chapterData = resource.getData()
                    val htmlContent = String(chapterData, Charsets.UTF_8)
                    
                    val document = Jsoup.parse(htmlContent)
                    // QuickNovel style: remove scripts and styles
                    document.select("script, style").remove()
                    
                    // Convert <p> and <br> to newlines to preserve paragraph structure for TTS
                    document.select("p").append("\\n")
                    document.select("br").append("\\n")
                    
                    val textContent = document.body().text()
                        .replace("\\n ", "\n")
                        .replace(" \\n", "\n")
                        .trim()
                    
                    val title = book.getTableOfContents().getAllUniqueResources().find { it.getHref() == resource.getHref() }?.let {
                        // In the new library, we might need to find the TOCReference to get the title
                        fun findTitle(refs: List<TOCReference>): String? {
                            for (ref in refs) {
                                if (ref.getResource()?.getHref() == resource.getHref()) return ref.title
                                val childResult = findTitle(ref.getChildren())
                                if (childResult != null) return childResult
                            }
                            return null
                        }
                        findTitle(book.getTableOfContents().getTocReferences())
                    } ?: "Chapter ${index + 1}"

                    chapters.add(Chapter(title, textContent, index))
                }
            }
        } catch (e: Exception) {
            e.printStackTrace()
        }
        return chapters
    }
}

package com.krossreg.frostbooksplayer.core.listenread

import android.content.Context
import android.net.Uri
import com.krossreg.frostbooksplayer.core.db.EbookEntity
import com.krossreg.frostbooksplayer.core.objects.EpubParser
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** The one chapter-local representation shared by the reader and alignment worker. */
fun formatListenReadChapter(title: String, text: String): String =
    if (title.isNotEmpty()) "$title\n\n$text\n\n" else text

object ListenReadEbookText {
    suspend fun loadParagraphs(context: Context, ebook: EbookEntity): List<EbookParagraph> {
        val uri = Uri.parse(ebook.path)
        var sequence = 0
        return if (ebook.path.endsWith(".epub", ignoreCase = true)) {
            val chapters = EpubParser.parseEpubMetadata(context, uri)
            buildList {
                chapters.forEachIndexed { chapterIndex, chapter ->
                    val text = EpubParser.getChapterText(context, uri, chapter)
                    val paragraphs = ListenReadParagraphs.fromFormattedChapter(
                        formatListenReadChapter(chapter.title, text),
                        chapterIndex,
                        sequence,
                    )
                    addAll(paragraphs)
                    sequence += paragraphs.size
                }
            }
        } else {
            val text = withContext(Dispatchers.IO) {
                context.contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() }
                    ?: throw IllegalStateException("Could not open ebook")
            }
            ListenReadParagraphs.fromFormattedChapter(text, 0, 0)
        }
    }
}

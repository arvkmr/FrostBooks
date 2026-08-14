package com.krossreg.frostbooksplayer.core.listenread

import com.krossreg.frostbooksplayer.core.db.EbookEntity

object ListenReadBookRanker {
    fun rank(title: String, author: String, ebooks: List<EbookEntity>): List<EbookEntity> = ebooks
        .sortedWith(
            compareByDescending<EbookEntity> { score(title, author, it) }
                .thenBy { it.name.lowercase() }
        )

    internal fun score(title: String, author: String, ebook: EbookEntity): Int {
        val wantedTitle = canonicalTitle(title)
        val candidateTitle = canonicalTitle(ebook.name)
        val titleScore = when {
            wantedTitle == candidateTitle && wantedTitle.isNotBlank() -> 100
            wantedTitle.contains(candidateTitle) || candidateTitle.contains(wantedTitle) -> 75
            else -> (ListenReadMatcher.similarity(wantedTitle, candidateTitle, 1f) * 60).toInt()
        }
        val wantedAuthor = ListenReadMatcher.normalize(author).split(' ').filter(String::isNotBlank).toSet()
        val candidateAuthor = ListenReadMatcher.normalize(ebook.author).split(' ').filter(String::isNotBlank).toSet()
        val authorScore = when {
            wantedAuthor.isEmpty() || candidateAuthor.isEmpty() -> 0
            wantedAuthor == candidateAuthor -> 30
            else -> (wantedAuthor.intersect(candidateAuthor).size.toFloat() /
                wantedAuthor.union(candidateAuthor).size.coerceAtLeast(1) * 25).toInt()
        }
        return titleScore + authorScore
    }

    private fun canonicalTitle(value: String): String = ListenReadMatcher.normalize(
        value.substringBefore(':').substringBefore(" — ").replace(Regex("\\([^)]*\\)$"), "")
    )
}

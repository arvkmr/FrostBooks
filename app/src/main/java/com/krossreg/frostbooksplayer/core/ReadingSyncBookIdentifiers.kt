package com.krossreg.frostbooksplayer.core

import com.krossreg.frostbooksplayer.audiobookshelf.db.AudiobookshelfDao

/**
 * Edition identifiers an Audiobookshelf library item carries. The server attaches no
 * ISRC to book payloads, so ISBN/ASIN are the exact identifiers reading-sync providers
 * can resolve; both are optional and frequently only one is present.
 */
data class BookIdentifiers(val isbn: String? = null, val asin: String? = null) {

    private val cleanIsbn = isbn?.cleanIdentifier()
    private val cleanAsin = asin?.cleanIdentifier()

    /** Search values in the requested priority order; unusable values are skipped. */
    fun searchValues(asinFirst: Boolean): List<String> =
        if (asinFirst) listOfNotNull(cleanAsin, cleanIsbn) else listOfNotNull(cleanIsbn, cleanAsin)

    fun isEmpty(): Boolean = cleanIsbn == null && cleanAsin == null

    private fun String.cleanIdentifier(): String? =
        trim().replace(Regex("[-\\s]"), "").takeIf { IDENTIFIER.matches(it) }

    private companion object {
        // ISBN-10 (X allowed as check digit), ISBN-13, or a 10-character Amazon ASIN.
        val IDENTIFIER = Regex("^(?:[0-9]{9}[0-9Xx]|[0-9]{13}|[A-Za-z0-9]{10})$")
    }
}

/**
 * Identifiers the active Audiobookshelf profile attached to a local reading row, so
 * provider sync can resolve the exact edition instead of ranking a title search.
 * Purely local books return null and keep the title/author matching heuristics.
 */
suspend fun AudiobookshelfDao.readingSyncIdentifiers(localType: String, localId: Long): BookIdentifiers? {
    // Catalog rows use signed-hash ids, so only the unset sentinel is meaningless.
    if (localId == 0L) return null
    val item = when (localType) {
        "audio" -> activeItemForAudiobook(localId)
        "ebook" -> activeItemForEbook(localId)
        else -> null
    } ?: return null
    return BookIdentifiers(item.isbn, item.asin).takeUnless { it.isEmpty() }
}

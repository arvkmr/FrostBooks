package com.krossreg.frostbooksplayer.core

import com.krossreg.frostbooksplayer.core.db.AudioBookAndFiles
import com.krossreg.frostbooksplayer.core.db.MediaOrigin

/** Local scan cleanup must never treat an absent source as a shared book identity. */
internal fun findDuplicateLocalBooks(books: List<AudioBookAndFiles>): List<AudioBookAndFiles> {
    val seenSources = mutableSetOf<String>()
    return books.filter { entry ->
        val book = entry.book
        book.origin == MediaOrigin.LOCAL &&
            book.remoteProfileId == null && book.remoteItemId == null &&
            book.source.isNotBlank() && !seenSources.add(book.source)
    }
}

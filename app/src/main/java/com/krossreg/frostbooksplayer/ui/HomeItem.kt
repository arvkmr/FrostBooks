package com.krossreg.frostbooksplayer.ui

import com.krossreg.frostbooksplayer.core.objects.AudioBook
import com.krossreg.frostbooksplayer.core.CoverRef
import com.krossreg.frostbooksplayer.core.db.CollectionEntity
import com.krossreg.frostbooksplayer.core.db.EbookEntity

sealed class HomeItem {
    data class AudioBookItem(val book: AudioBook) : HomeItem()
    data class EbookItem(val ebook: EbookEntity) : HomeItem()
    data class CollectionItem(val collection: CollectionEntity, val lastAddedOn: Long = 0) : HomeItem()

    val id: String
        get() = when (this) {
            is AudioBookItem -> "audio_${book.audioBookId}"
            is EbookItem -> "ebook_${ebook.ebookId}"
            is CollectionItem -> "collection_${collection.id}"
        }

    val name: String
        get() = when (this) {
            is AudioBookItem -> book.name
            is EbookItem -> ebook.name
            is CollectionItem -> collection.name
        }

    val author: String
        get() = when (this) {
            is AudioBookItem -> book.author
            is EbookItem -> ebook.author
            is CollectionItem -> ""
        }

    val addedOn: Long
        get() = when (this) {
            is AudioBookItem -> book.addedOn
            is EbookItem -> ebook.addedOn
            is CollectionItem -> lastAddedOn
        }

    val isFinished: Boolean
        get() = when (this) {
            is AudioBookItem -> book.isFinished
            is EbookItem -> ebook.isFinished
            is CollectionItem -> false
        }

    val lastActivity: Long
        get() = when (this) {
            is AudioBookItem -> book.lastActivity
            is EbookItem -> ebook.lastActivity
            is CollectionItem -> 0L
        }

    /** A [CoverRef] to this item's cover image (if available), for both audiobooks
     *  (inline bytes or path) and ebooks (file path). Used by author/collection
     *  cover-grid pipelines so both item types contribute equally. */
    val coverRef: CoverRef?
        get() = when (this) {
            is AudioBookItem -> CoverRef.of(book.albumArt, book.albumArtURL)
            is EbookItem -> ebook.coverPath.takeIf { it.isNotEmpty() }?.let { CoverRef.Path(it) }
            is CollectionItem -> null
        }
}

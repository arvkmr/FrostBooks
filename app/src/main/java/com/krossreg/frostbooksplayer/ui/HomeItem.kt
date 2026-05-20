package com.krossreg.frostbooksplayer.ui

import com.krossreg.frostbooksplayer.core.AudioBook
import com.krossreg.frostbooksplayer.core.db.EbookEntity

sealed class HomeItem {
    data class AudioBookItem(val book: AudioBook) : HomeItem()
    data class EbookItem(val ebook: EbookEntity) : HomeItem()
    
    val id: String
        get() = when (this) {
            is AudioBookItem -> "audio_${book.audioBookId}"
            is EbookItem -> "ebook_${ebook.ebookId}"
        }

    val name: String
        get() = when (this) {
            is AudioBookItem -> book.name
            is EbookItem -> ebook.name
        }

    val author: String
        get() = when (this) {
            is AudioBookItem -> book.author
            is EbookItem -> ebook.author
        }
    
    val addedOn: Long
        get() = when (this) {
            is AudioBookItem -> book.addedOn
            is EbookItem -> ebook.addedOn
        }

    val isFinished: Boolean
        get() = when (this) {
            is AudioBookItem -> book.isFinished
            is EbookItem -> ebook.isFinished
        }

    val lastActivity: Long
        get() = when (this) {
            is AudioBookItem -> book.lastActivity
            is EbookItem -> ebook.lastActivity
        }
}

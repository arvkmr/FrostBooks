package com.krossreg.frostbooksplayer.ui

import com.krossreg.frostbooksplayer.core.db.MediaAvailability
import com.krossreg.frostbooksplayer.core.db.MediaOrigin

sealed class LibrarySourceFilter(val preferenceValue: String) {
    data object All : LibrarySourceFilter("ALL")
    data object OnDevice : LibrarySourceFilter("ON_DEVICE")
    data object Audiobookshelf : LibrarySourceFilter("AUDIOBOOKSHELF")
    data class ServerLibrary(val libraryId: String, val displayName: String) : LibrarySourceFilter("LIBRARY:$libraryId")

    fun matches(item: HomeItem): Boolean = when (this) {
        All -> true
        OnDevice -> when (item) {
            is HomeItem.AudioBookItem -> item.book.availability == MediaAvailability.ON_DEVICE
            is HomeItem.EbookItem -> item.ebook.availability == MediaAvailability.ON_DEVICE
            is HomeItem.CollectionItem -> !item.collection.path.isAudiobookshelfGrouping()
        }
        Audiobookshelf -> when (item) {
            is HomeItem.AudioBookItem -> item.book.origin == MediaOrigin.AUDIOBOOKSHELF
            is HomeItem.EbookItem -> item.ebook.origin == MediaOrigin.AUDIOBOOKSHELF
            is HomeItem.CollectionItem -> item.collection.path.isAudiobookshelfGrouping()
        }
        is ServerLibrary -> when (item) {
            is HomeItem.AudioBookItem -> item.book.remoteLibraryId == libraryId
            is HomeItem.EbookItem -> item.ebook.remoteLibraryId == libraryId
            is HomeItem.CollectionItem -> item.collection.path.isAudiobookshelfGroupingFor(libraryId)
        }
    }

    companion object {
        const val PREFERENCE_KEY = "library_source_filter"

        fun fromPreference(value: String?, libraryName: (String) -> String = { it }): LibrarySourceFilter = when {
            value == OnDevice.preferenceValue -> OnDevice
            value == Audiobookshelf.preferenceValue -> Audiobookshelf
            value?.startsWith("LIBRARY:") == true -> value.removePrefix("LIBRARY:").let { ServerLibrary(it, libraryName(it)) }
            else -> All
        }
    }
}

private fun String.isAudiobookshelfGrouping(): Boolean = startsWith("audiobookshelf-group://")

private fun String.isAudiobookshelfGroupingFor(libraryId: String): Boolean =
    isAudiobookshelfGrouping() && split('/').getOrNull(3) == libraryId

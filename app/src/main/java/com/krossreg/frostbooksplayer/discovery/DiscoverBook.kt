package com.krossreg.frostbooksplayer.discovery

enum class DiscoverBookType {
    AUDIOBOOK,
    EBOOK,
}

data class DiscoverBook(
    val catalogId: String,
    val title: String,
    val author: String,
    val type: DiscoverBookType,
    val source: String,
    val details: String,
    val downloadUrl: String,
    val fileName: String,
) {
    val stableId: String = "${type.name.lowercase()}:$catalogId"
}

sealed interface DiscoverRow {
    data class Header(val title: String) : DiscoverRow
    data class Book(val book: DiscoverBook) : DiscoverRow
    data object Loading : DiscoverRow
}

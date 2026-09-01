package com.krossreg.frostbooksplayer.core

import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.annotation.DrawableRes
import androidx.annotation.OptIn
import androidx.core.net.toUri
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.MediaConstants
import androidx.media3.session.MediaLibraryService.LibraryParams
import com.krossreg.frostbooksplayer.R
import com.krossreg.frostbooksplayer.core.db.AudioBookAndFiles
import com.krossreg.frostbooksplayer.core.db.toAudioBookAndFiles
import com.krossreg.frostbooksplayer.core.db.AudioBookEntity
import com.krossreg.frostbooksplayer.core.db.AudiobookDao
import com.krossreg.frostbooksplayer.core.objects.AudioBook
import com.krossreg.frostbooksplayer.core.objects.AudioFile
import java.util.LinkedList
import java.util.Locale
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import com.krossreg.frostbooksplayer.core.db.MediaAvailability
import com.krossreg.frostbooksplayer.core.db.MediaOrigin

/** Builds the small, driver-safe browse tree rendered by Android Auto and AAOS. */
@OptIn(UnstableApi::class)
internal class AndroidAutoCatalog(
    private val context: Context,
    private val audiobookDao: AudiobookDao,
) {
    data class PlayableSelection(val book: AudioBook, val mediaItem: MediaItem)

    fun rootItem(): MediaItem = browsableItem(
        mediaId = ROOT_ID,
        title = context.getString(R.string.android_auto_browse_title),
        icon = R.drawable.ic_car_library,
    )

    /** Grants only the connected media host access to the cover-art URI subtree. */
    fun grantArtworkAccess(packageName: String) {
        try {
            context.grantUriPermission(
                packageName,
                artworkRootUri(),
                Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_PREFIX_URI_PERMISSION,
            )
        } catch (_: Exception) {
            // Some legacy browser bridges use a synthetic package name. Browsing and playback
            // still work; those older hosts simply fall back to their default cover image.
        }
    }

    fun rootParams(requested: LibraryParams?): LibraryParams {
        val extras = Bundle(requested?.extras ?: Bundle.EMPTY).apply {
            putInt(
                MediaConstants.EXTRAS_KEY_CONTENT_STYLE_BROWSABLE,
                MediaConstants.EXTRAS_VALUE_CONTENT_STYLE_CATEGORY_LIST_ITEM,
            )
            putInt(
                MediaConstants.EXTRAS_KEY_CONTENT_STYLE_PLAYABLE,
                MediaConstants.EXTRAS_VALUE_CONTENT_STYLE_GRID_ITEM,
            )
        }
        return LibraryParams.Builder()
            .setRecent(requested?.isRecent == true)
            .setOffline(true)
            .setSuggested(requested?.isSuggested == true)
            .setExtras(extras)
            .build()
    }

    suspend fun children(parentId: String): List<MediaItem> = when (parentId) {
        ROOT_ID -> listOf(
            browsableItem(
                mediaId = CONTINUE_ID,
                title = context.getString(R.string.android_auto_continue),
                icon = R.drawable.ic_car_continue,
            ),
            browsableItem(
                mediaId = LIBRARY_ID,
                title = context.getString(R.string.android_auto_library),
                icon = R.drawable.ic_car_library,
            ),
            browsableItem(
                mediaId = RECENTLY_ADDED_ID,
                title = context.getString(R.string.android_auto_recently_added),
                icon = R.drawable.ic_car_recent,
            ),
        )

        CONTINUE_ID -> allBooks()
            .asSequence()
            .filter { !it.book.isFinished && it.book.lastActivity > it.book.addedOn }
            .sortedByDescending { it.book.lastActivity }
            .map(::playableItem)
            .toList()

        LIBRARY_ID -> allBooks()
            .sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER) { it.book.name })
            .map(::playableItem)

        RECENTLY_ADDED_ID, LEGACY_FAVORITES_ID -> allBooks()
            .sortedByDescending { it.book.addedOn }
            .map(::playableItem)

        else -> emptyList()
    }

    suspend fun item(mediaId: String): MediaItem? = when (mediaId) {
        ROOT_ID -> rootItem()
        CONTINUE_ID -> browsableItem(
            CONTINUE_ID,
            context.getString(R.string.android_auto_continue),
            R.drawable.ic_car_continue,
        )
        LIBRARY_ID -> browsableItem(
            LIBRARY_ID,
            context.getString(R.string.android_auto_library),
            R.drawable.ic_car_library,
        )
        RECENTLY_ADDED_ID -> browsableItem(
            RECENTLY_ADDED_ID,
            context.getString(R.string.android_auto_recently_added),
            R.drawable.ic_car_recent,
        )
        LEGACY_FAVORITES_ID -> browsableItem(
            LEGACY_FAVORITES_ID,
            context.getString(R.string.android_auto_recently_added),
            R.drawable.ic_car_recent,
        )
        else -> parseBookId(mediaId)?.let { audiobookDao.getAudioBookSync(it) }?.let(::playableItem)
    }

    suspend fun search(query: String): List<MediaItem> {
        val normalized = query.trim().lowercase(Locale.getDefault())
        if (normalized.isEmpty()) return emptyList()
        return allBooks()
            .asSequence()
            .filter {
                it.book.name.lowercase(Locale.getDefault()).contains(normalized) ||
                    it.book.author.lowercase(Locale.getDefault()).contains(normalized) ||
                    it.book.narrator.lowercase(Locale.getDefault()).contains(normalized)
            }
            .sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER) { it.book.name })
            .map(::playableItem)
            .toList()
    }

    suspend fun playableSelection(mediaId: String, query: String?): PlayableSelection? {
        val joined = parseBookId(mediaId)?.let { audiobookDao.getAudioBookSync(it) }
            ?: query?.takeIf { it.isNotBlank() }?.let { searchJoined(it).firstOrNull() }
            ?: return null
        val book = joined.toDomainBook()
        if (book.audioFileList.isEmpty()) return null
        return PlayableSelection(book, playableItem(joined, includePlaybackUri = true))
    }

    suspend fun resumeSelection(): PlayableSelection? {
        val recentId = audiobookDao.getMostRecentlyActiveBook()?.audioBookId
        val joined = recentId?.let { audiobookDao.getAudioBookSync(it) }
            ?: allBooks().maxByOrNull { maxOf(it.book.lastActivity, it.book.addedOn) }
            ?: return null
        val book = joined.toDomainBook()
        if (book.audioFileList.isEmpty()) return null
        return PlayableSelection(book, playableItem(joined, includePlaybackUri = true))
    }

    private suspend fun allBooks(): List<AudioBookAndFiles> =
        audiobookDao.getLibraryBooksSync().map { it.toAudioBookAndFiles() }.filter {
            it.bookFiles.isNotEmpty() && (
                it.book.origin != MediaOrigin.AUDIOBOOKSHELF ||
                    it.book.availability == MediaAvailability.ON_DEVICE ||
                    serverReachableFromDevice()
                )
        }

    private suspend fun searchJoined(query: String): List<AudioBookAndFiles> {
        val normalized = query.trim().lowercase(Locale.getDefault())
        return allBooks().filter {
            it.book.name.lowercase(Locale.getDefault()).contains(normalized) ||
                it.book.author.lowercase(Locale.getDefault()).contains(normalized) ||
                it.book.narrator.lowercase(Locale.getDefault()).contains(normalized)
        }
    }

    private fun browsableItem(
        mediaId: String,
        title: String,
        @DrawableRes icon: Int,
    ): MediaItem {
        val childStyle = Bundle().apply {
            putInt(
                MediaConstants.EXTRAS_KEY_CONTENT_STYLE_PLAYABLE,
                MediaConstants.EXTRAS_VALUE_CONTENT_STYLE_GRID_ITEM,
            )
        }
        return MediaItem.Builder()
            .setMediaId(mediaId)
            .setMediaMetadata(
                MediaMetadata.Builder()
                    .setTitle(title)
                    .setArtworkUri(resourceUri(icon))
                    .setIsBrowsable(true)
                    .setIsPlayable(false)
                    .setMediaType(MediaMetadata.MEDIA_TYPE_FOLDER_AUDIO_BOOKS)
                    .setExtras(childStyle)
                    .build()
            )
            .build()
    }

    private fun playableItem(
        joined: AudioBookAndFiles,
        includePlaybackUri: Boolean = false,
    ): MediaItem {
        val book = joined.book
        val files = joined.bookFiles.sortedBy { it.index ?: 0 }
        val totalSeconds = files.sumOf { it.durationInSecs.coerceAtLeast(0f).toDouble() }
        val elapsedSeconds = files.sumOf {
            it.elapsedSeconds.coerceIn(0f, it.durationInSecs.coerceAtLeast(0f)).toDouble()
        }
        val completion = when {
            book.isFinished -> MediaConstants.EXTRAS_VALUE_COMPLETION_STATUS_FULLY_PLAYED
            elapsedSeconds > 0.0 -> MediaConstants.EXTRAS_VALUE_COMPLETION_STATUS_PARTIALLY_PLAYED
            else -> MediaConstants.EXTRAS_VALUE_COMPLETION_STATUS_NOT_PLAYED
        }
        val extras = Bundle().apply {
            putInt(MediaConstants.EXTRAS_KEY_COMPLETION_STATUS, completion)
            if (totalSeconds > 0.0) {
                putDouble(
                    MediaConstants.EXTRAS_KEY_COMPLETION_PERCENTAGE,
                    (elapsedSeconds / totalSeconds).coerceIn(0.0, 1.0),
                )
            }
            putLong(
                MediaConstants.EXTRAS_KEY_DOWNLOAD_STATUS,
                if (book.availability == MediaAvailability.ON_DEVICE) {
                    MediaConstants.EXTRAS_VALUE_STATUS_DOWNLOADED
                } else {
                    MediaConstants.EXTRAS_VALUE_STATUS_NOT_DOWNLOADED
                },
            )
        }
        val metadata = MediaMetadata.Builder()
            .setTitle(book.name)
            .setArtist(book.author)
            .setSubtitle(book.author)
            .setAlbumTitle(book.name)
            .setAlbumArtist(book.author)
            .setArtworkUri(artworkUri(book))
            .setIsBrowsable(false)
            .setIsPlayable(true)
            .setMediaType(MediaMetadata.MEDIA_TYPE_AUDIO_BOOK)
            .setDurationMs((totalSeconds * 1000.0).toLong())
            .setExtras(extras)
            .build()

        return MediaItem.Builder()
            .setMediaId(bookId(book.audioBookId))
            .apply {
                if (includePlaybackUri) files.firstOrNull()?.path?.let { setUri(it.toUri()) }
            }
            .setMediaMetadata(metadata)
            .build()
    }

    private fun AudioBookAndFiles.toDomainBook(): AudioBook = AudioBook(
        audioBookId = book.audioBookId,
        name = book.name,
        author = book.author,
        narrator = book.narrator,
        year = book.year,
        source = book.source,
        genre = book.genre,
        albumArt = book.image,
        albumArtURL = book.imageURL,
        currentIndex = book.currentIndex,
        audioFileList = LinkedList(bookFiles.sortedBy { it.index ?: 0 }.map { file ->
            AudioFile(
                id = file.id.toLong(),
                index = file.index ?: 0,
                path = file.path,
                name = file.name,
                durationinSecs = file.durationInSecs,
                elapsedSeconds = file.elapsedSeconds,
                audioBookId = file.audioBookId,
                artist = book.author,
                album = book.name,
                cover = book.image,
                startTimeMs = file.startTimeMs,
                size = file.size,
            )
        }),
        isLiked = book.isLiked,
        addedOn = book.addedOn,
        size = bookFiles.sumOf { it.size },
        isFinished = book.isFinished,
        collectionId = book.collectionId,
        lastActivity = book.lastActivity,
        origin = book.origin,
        remoteProfileId = book.remoteProfileId,
        remoteItemId = book.remoteItemId,
        remoteLibraryId = book.remoteLibraryId,
        availability = book.availability,
        downloadState = book.downloadState,
    )

    private fun serverReachableFromDevice(): Boolean {
        val manager = context.getSystemService(ConnectivityManager::class.java) ?: return false
        val network = manager.activeNetwork ?: return false
        val capabilities = manager.getNetworkCapabilities(network) ?: return false
        return capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
            capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
    }

    private fun artworkUri(book: AudioBookEntity): Uri = Uri.Builder()
        .scheme(ContentResolver.SCHEME_CONTENT)
        .authority("${context.packageName}.androidauto.artwork")
        .appendPath("book")
        .appendPath(book.audioBookId.toString())
        // Bust Android Auto's image cache when artwork changes (and after this provider fix).
        .appendQueryParameter(
            "v",
            "${book.image.contentHashCode()}-${book.imageURL.hashCode()}",
        )
        .build()

    private fun artworkRootUri(): Uri = Uri.Builder()
        .scheme(ContentResolver.SCHEME_CONTENT)
        .authority("${context.packageName}.androidauto.artwork")
        .appendPath("book")
        .build()

    private fun resourceUri(@DrawableRes resourceId: Int): Uri = Uri.Builder()
        .scheme(ContentResolver.SCHEME_ANDROID_RESOURCE)
        .authority(context.resources.getResourcePackageName(resourceId))
        .appendPath(context.resources.getResourceTypeName(resourceId))
        .appendPath(context.resources.getResourceEntryName(resourceId))
        .build()

    companion object {
        const val ROOT_ID = "frostbooks:root"
        const val CONTINUE_ID = "frostbooks:continue"
        const val LIBRARY_ID = "frostbooks:library"
        const val RECENTLY_ADDED_ID = "frostbooks:recently-added"
        // Kept as a browse alias so an Android Auto cache created by an older build still resolves.
        private const val LEGACY_FAVORITES_ID = "frostbooks:favorites"
        private const val BOOK_PREFIX = "frostbooks:book:"

        fun isBookId(mediaId: String): Boolean = parseBookId(mediaId) != null

        fun <T> page(items: List<T>, page: Int, pageSize: Int): List<T> {
            if (page < 0 || pageSize <= 0) return emptyList()
            val from = (page.toLong() * pageSize.toLong()).coerceAtMost(items.size.toLong()).toInt()
            val to = (from.toLong() + pageSize.toLong()).coerceAtMost(items.size.toLong()).toInt()
            return items.subList(from, to)
        }

        private fun bookId(audioBookId: Long): String = "$BOOK_PREFIX$audioBookId"

        private fun parseBookId(mediaId: String): Long? =
            mediaId.takeIf { it.startsWith(BOOK_PREFIX) }
                ?.removePrefix(BOOK_PREFIX)
                ?.toLongOrNull()
    }
}

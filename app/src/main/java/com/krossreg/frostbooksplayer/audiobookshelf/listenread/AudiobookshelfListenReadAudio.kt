package com.krossreg.frostbooksplayer.audiobookshelf.listenread

import android.content.Context
import android.net.ConnectivityManager
import android.net.Uri
import com.krossreg.frostbooksplayer.audiobookshelf.api.AbsServerConfig
import com.krossreg.frostbooksplayer.audiobookshelf.api.AudiobookshelfApi
import com.krossreg.frostbooksplayer.audiobookshelf.auth.AudiobookshelfConnectionRepository
import com.krossreg.frostbooksplayer.audiobookshelf.db.AbsAudioTrackEntity
import com.krossreg.frostbooksplayer.audiobookshelf.db.AudiobookshelfDao
import com.krossreg.frostbooksplayer.audiobookshelf.download.DefaultAudiobookshelfDownloadCoordinator
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton

/** A physical audio location a Listen & Read chapter window can be decoded from. */
data class ListenReadAudioSource(
    val uri: Uri,
    val headers: Map<String, String> = emptyMap(),
    val startMs: Long,
)

/**
 * Maps a logical Audiobookshelf chapter (`abs://profile/item/chapter/N`) to a decodable
 * physical audio source. Local books decode straight from their file URIs; Audiobookshelf
 * mirrors chapters as logical locators over physical tracks, so transcription must resolve
 * the track containing the chapter position: the downloaded SAF document when present,
 * otherwise the server's authenticated file-download URL, which MediaExtractor fetches
 * over HTTP range requests while seeking.
 */
@Singleton
class AudiobookshelfListenReadAudio @Inject constructor(
    @ApplicationContext private val context: Context,
    private val dao: AudiobookshelfDao,
    private val connection: AudiobookshelfConnectionRepository,
    private val api: AudiobookshelfApi,
) {
    /**
     * Resolves [chapterPath] at a chapter-relative position. Returns null for any
     * non-Audiobookshelf path so the caller falls back to decoding the path directly.
     */
    suspend fun resolve(chapterPath: String, positionInChapterMs: Long): ListenReadAudioSource? {
        val locator = parseChapterLocator(chapterPath) ?: return null
        val chapters = dao.chapters(locator.profileId, locator.itemId)
        val chapter = chapters.firstOrNull { it.logicalLocator == chapterPath }
            ?: chapters.getOrNull(locator.chapterIndex)
            ?: return null
        val tracks = dao.tracks(locator.profileId, locator.itemId)
            .filter { it.durationSeconds > 0.0 }
            .sortedBy(AbsAudioTrackEntity::startOffsetSeconds)
        if (tracks.isEmpty()) return null
        // Chapter bounds are global across the whole item; rebase into the containing
        // track so decoder seeks address the physical file, and pick the track per call
        // so a chapter spanning two tracks crosses the boundary between segments.
        val globalMs = (chapter.startSeconds * 1_000).toLong() + positionInChapterMs
        val track = tracks.lastOrNull { it.startOffsetSeconds <= globalMs / 1_000.0 } ?: tracks.first()
        val startMs = (globalMs - (track.startOffsetSeconds * 1_000).toLong()).coerceAtLeast(0L)
        track.localDocumentUri?.takeIf(String::isNotBlank)?.let { local ->
            return ListenReadAudioSource(Uri.parse(local), startMs = startMs)
        }
        return remoteSource(locator.itemId, track, startMs)
    }

    private suspend fun remoteSource(
        itemId: String,
        track: AbsAudioTrackEntity,
        startMs: Long,
    ): ListenReadAudioSource {
        if (track.ino.isBlank()) {
            throw IOException("Audiobookshelf track ${track.trackIndex} has no file id")
        }
        assertStreamingAllowed(isNetworkMetered())
        // `authorized` replays the block with a refreshed token after a 401, so the URL
        // handed to MediaExtractor carries credentials that were just verified instead of
        // whatever was cached when the worker started.
        val config = connection.authorized { current ->
            api.progress(current, itemId)
            current
        }
        return ListenReadAudioSource(
            uri = Uri.parse(api.url(config, "api/items/$itemId/file/${track.ino}/download").toString()),
            headers = headersFor(config),
            startMs = startMs,
        )
    }

    internal fun assertStreamingAllowed(metered: Boolean) {
        if (!metered) return
        val policy = context.getSharedPreferences(
            DefaultAudiobookshelfDownloadCoordinator.PREFERENCES,
            Context.MODE_PRIVATE,
        ).getString(METERED_STREAMING, "ASK")
        if (policy != "ALWAYS") {
            throw IOException(
                "Listen & Read needs to stream this audiobook from the server, " +
                    "which is disabled on metered networks.",
            )
        }
    }

    private fun isNetworkMetered(): Boolean =
        context.getSystemService(ConnectivityManager::class.java)?.isActiveNetworkMetered == true

    private fun headersFor(config: AbsServerConfig): Map<String, String> = buildMap {
        config.customHeaders
            .filterKeys { it.lowercase() !in RESERVED_REQUEST_HEADERS }
            .forEach { (name, value) -> put(name, value) }
        config.accessToken?.takeIf(String::isNotBlank)?.let { put("Authorization", "Bearer $it") }
    }

    private fun parseChapterLocator(path: String): ChapterLocator? {
        if (!path.startsWith(SCHEME_PREFIX)) return null
        val segments = path.removePrefix(SCHEME_PREFIX).split('/')
        if (segments.size < 4 || segments[2] != "chapter") return null
        val chapterIndex = segments.getOrNull(3)?.toIntOrNull() ?: return null
        return ChapterLocator(segments[0], segments[1], chapterIndex)
    }

    private data class ChapterLocator(val profileId: String, val itemId: String, val chapterIndex: Int)

    private companion object {
        const val SCHEME_PREFIX = "abs://"
        const val METERED_STREAMING = "metered_streaming"
        val RESERVED_REQUEST_HEADERS = setOf(
            "authorization",
            "x-refresh-token",
            "x-return-tokens",
            "host",
            "cookie",
        )
    }
}

/** Hilt access for classes WorkManager constructs directly, outside the DI graph. */
@EntryPoint
@InstallIn(SingletonComponent::class)
interface AudiobookshelfListenReadEntryPoint {
    fun audiobookshelfListenReadAudio(): AudiobookshelfListenReadAudio
}

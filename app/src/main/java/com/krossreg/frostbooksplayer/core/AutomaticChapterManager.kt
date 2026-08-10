package com.krossreg.frostbooksplayer.core

import android.content.Context
import android.util.Log
import com.krossreg.frostbooksplayer.R
import com.krossreg.frostbooksplayer.core.db.AudioBookFileEntity
import com.krossreg.frostbooksplayer.core.db.AudioRepository
import com.krossreg.frostbooksplayer.core.db.BookmarkEntity
import com.krossreg.frostbooksplayer.core.objects.ChapterProgressRemapper
import kotlin.math.min

object AutomaticChapterPlanner {
    const val INTERVAL_MINUTES = 30
    const val INTERVAL_SECONDS = INTERVAL_MINUTES * 60L
    private const val MICROSECONDS_PER_SECOND = 1_000_000L
    private const val MICROSECONDS_PER_MILLISECOND = 1_000L
    private const val INTERVAL_US = INTERVAL_SECONDS * MICROSECONDS_PER_SECOND

    data class Segment(
        val index: Int,
        val name: String,
        val startTimeMs: Long,
        val durationInSecs: Float,
    )

    /** Returns an empty list when a usable physical-file duration is unavailable. */
    fun create(durationUs: Long): List<Segment> {
        if (durationUs <= 0L) return emptyList()

        val result = mutableListOf<Segment>()
        var startUs = 0L
        while (startUs < durationUs) {
            val endUs = min(startUs + INTERVAL_US, durationUs)
            val index = result.size
            result += Segment(
                index = index,
                name = "Chapter ${index + 1}",
                startTimeMs = startUs / MICROSECONDS_PER_MILLISECOND,
                durationInSecs = (endUs - startUs) / MICROSECONDS_PER_SECOND.toFloat(),
            )
            startUs = endUs
        }
        return result
    }
}

/**
 * Tracks generated layouts without changing the Room schema. Audiobook IDs are stable hashes of
 * their SAF source, so the marker remains valid across rescans and app restarts.
 */
object AutomaticChapterManager {
    const val PREFERENCE_KEY = "automatic_chapters_30_minutes"

    private const val TAG = "KROSS_AUTO_CHAPTERS"
    private const val GENERATED_BOOK_IDS_KEY = "automatic_chapter_book_ids"
    private const val ORIGINAL_NAME_PREFIX = "automatic_chapter_original_name_"

    fun isEnabled(context: Context): Boolean = preferences(context)
        .getBoolean(PREFERENCE_KEY, false)

    fun markGenerated(context: Context, audioBookId: Long, originalName: String) {
        val prefs = preferences(context)
        val ids = generatedBookIds(prefs).toMutableSet().apply { add(audioBookId.toString()) }
        prefs.edit()
            .putStringSet(GENERATED_BOOK_IDS_KEY, ids)
            .putString(originalNameKey(audioBookId), originalName)
            .apply()
    }

    fun clearGenerated(context: Context, audioBookId: Long) {
        val prefs = preferences(context)
        val ids = generatedBookIds(prefs).toMutableSet().apply { remove(audioBookId.toString()) }
        prefs.edit()
            .putStringSet(GENERATED_BOOK_IDS_KEY, ids)
            .remove(originalNameKey(audioBookId))
            .apply()
    }

    /**
     * Replaces every marked generated layout with one playable physical-file row. Progress and
     * bookmarks are converted back to offsets within that file before the old rows are deleted.
     */
    suspend fun collapseGeneratedChapters(
        context: Context,
        repository: AudioRepository,
    ): Int {
        val prefs = preferences(context)
        val markedIds = generatedBookIds(prefs).mapNotNull(String::toLongOrNull)
        var collapsed = 0

        for (audioBookId in markedIds) {
            val joined = repository.getAudioBookById(audioBookId)
            if (joined == null) {
                clearGenerated(context, audioBookId)
                continue
            }

            val oldFiles = joined.bookFiles.sortedBy { it.index ?: Int.MAX_VALUE }
            if (oldFiles.isEmpty() || oldFiles.map { it.path }.distinct().size != 1) {
                Log.w(TAG, "Refusing to collapse unrecognized chapter layout for ${joined.book.name}")
                clearGenerated(context, audioBookId)
                continue
            }

            val totalDuration = oldFiles.sumOf {
                it.durationInSecs.takeIf(Float::isFinite)?.coerceAtLeast(0F)?.toDouble() ?: 0.0
            }.toFloat()
            if (!totalDuration.isFinite() || totalDuration <= 0F) {
                Log.w(TAG, "Cannot collapse ${joined.book.name}: generated layout has no duration")
                continue
            }

            val progress = ChapterProgressRemapper.remap(
                oldChapters = oldFiles.map {
                    ChapterProgressRemapper.ChapterProgress(it.durationInSecs, it.elapsedSeconds)
                },
                oldCurrentIndex = joined.book.currentIndex,
                newChapterDurations = listOf(totalDuration),
                isFinished = joined.book.isFinished,
            )
            val originalName = prefs.getString(originalNameKey(audioBookId), null)
                ?.takeIf(String::isNotBlank)
                ?: joined.book.name
            val collapsedFile = oldFiles.first().copy(
                id = 0,
                index = 0,
                name = originalName,
                durationInSecs = totalDuration,
                elapsedSeconds = progress.elapsedSeconds.singleOrNull() ?: 0F,
                startTimeMs = 0L,
            )
            val newFiles = listOf(collapsedFile)
            val remappedBookmarks = remapBookmarksToChapterLayout(
                bookmarks = repository.getBookmarksForBookSync(audioBookId),
                oldFiles = oldFiles,
                newFiles = newFiles,
            )

            joined.book.currentIndex = 0
            repository.replaceAudioBookMetadataFilesAndBookmarks(
                book = joined.book,
                files = newFiles,
                bookmarks = remappedBookmarks,
            )
            clearGenerated(context, audioBookId)
            collapsed++
        }
        return collapsed
    }

    private fun preferences(context: Context) = context.getSharedPreferences(
        context.getString(R.string.preferences_open_books),
        Context.MODE_PRIVATE,
    )

    private fun generatedBookIds(preferences: android.content.SharedPreferences): Set<String> =
        preferences.getStringSet(GENERATED_BOOK_IDS_KEY, emptySet())?.toSet().orEmpty()

    private fun originalNameKey(audioBookId: Long): String =
        "$ORIGINAL_NAME_PREFIX$audioBookId"
}

internal fun remapBookmarksToChapterLayout(
    bookmarks: List<BookmarkEntity>,
    oldFiles: List<AudioBookFileEntity>,
    newFiles: List<AudioBookFileEntity>,
): List<BookmarkEntity> {
    if (oldFiles.isEmpty() || newFiles.isEmpty()) return bookmarks

    val sortedOldFiles = oldFiles.sortedBy { it.index ?: Int.MAX_VALUE }
    val sortedNewFiles = newFiles.sortedBy { it.index ?: Int.MAX_VALUE }
    val oldDurations = sortedOldFiles.map { it.durationInSecs }
    val newDurations = sortedNewFiles.map { it.durationInSecs }

    return bookmarks.map { bookmark ->
        val oldIndex = bookmark.chapterIndex
            .takeIf { it in sortedOldFiles.indices }
            ?: sortedOldFiles.indexOfFirst { it.path == bookmark.audioFileId }
                .takeIf { it >= 0 }
            ?: 0
        val position = ChapterProgressRemapper.remapPosition(
            oldChapterDurations = oldDurations,
            oldChapterIndex = oldIndex,
            oldChapterElapsedSeconds = bookmark.timestamp,
            newChapterDurations = newDurations,
        )
        val targetFile = sortedNewFiles[position.chapterIndex]
        bookmark.copy(
            audioFileId = targetFile.path,
            chapterIndex = position.chapterIndex,
            timestamp = position.elapsedSeconds,
        )
    }
}

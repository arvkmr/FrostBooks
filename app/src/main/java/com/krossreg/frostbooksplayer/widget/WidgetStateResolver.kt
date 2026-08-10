package com.krossreg.frostbooksplayer.widget

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import com.krossreg.frostbooksplayer.PlayerInstance
import com.krossreg.frostbooksplayer.core.objects.State
import com.krossreg.frostbooksplayer.core.db.AudioBookEntity
import com.krossreg.frostbooksplayer.core.db.AudioDatabase
import com.krossreg.frostbooksplayer.utils.ImageUtils
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Immutable state the [PlayerGlanceWidget] renders from.
 *
 * The last-active item (and thus the mode) is resolved from the database — the
 * max `lastActivity` across the most-recent audiobook and ebook, matching
 * `HomeViewModel.mostRecent`. Live playback state (is it playing? is the player
 * warm enough to control in-process?) is overlaid from the [PlayerInstance]
 * singleton when it is available.
 */
data class WidgetSnapshot(
    val hasContent: Boolean,
    /** true => audiobook (show 30s seek + play/pause); false => TTS ebook (play/pause only). */
    val isAudiobook: Boolean,
    /** true => the live player has this item loaded and can be controlled in-process. */
    val isWarm: Boolean,
    val isPlaying: Boolean,
    val title: String,
    val author: String,
    val cover: Bitmap?
) {
    companion object {
        val EMPTY = WidgetSnapshot(
            hasContent = false,
            isAudiobook = true,
            isWarm = false,
            isPlaying = false,
            title = "",
            author = "",
            cover = null
        )
    }
}

object WidgetStateResolver {

    private const val COVER_PX = 256

    // Cache the decoded cover keyed by item id so frequent refreshes (every
    // play/pause toggle) don't re-decode the same bitmap.
    private var cachedKey: String? = null
    private var cachedCover: Bitmap? = null

    private data class Live(val warm: Boolean, val playing: Boolean)

    suspend fun resolve(context: Context): WidgetSnapshot {
        val db = AudioDatabase.getDatabase(context)
        val book = withContext(Dispatchers.IO) { db.getAudioBookDao().getMostRecentlyActiveBook() }
        val ebook = withContext(Dispatchers.IO) { db.getEbookDao().getMostRecentlyActiveEbook() }

        // Pick the most-recently-active item across both types.
        val pickAudiobook = when {
            book != null && ebook != null -> book.lastActivity >= ebook.lastActivity
            book != null -> true
            ebook != null -> false
            else -> return WidgetSnapshot.EMPTY
        }

        return if (pickAudiobook && book != null) {
            val cover = withContext(Dispatchers.IO) {
                coverFor("book_${book.audioBookId}") { decodeAudiobookCover(book) }
            }
            val live = audiobookLiveState(book.audioBookId)
            WidgetSnapshot(
                hasContent = true,
                isAudiobook = true,
                isWarm = live.warm,
                isPlaying = live.playing,
                title = book.name,
                author = book.author,
                cover = cover
            )
        } else if (ebook != null) {
            val cover = withContext(Dispatchers.IO) {
                coverFor("ebook_${ebook.id}") {
                    ImageUtils.decodeSampledBitmapFromFile(ebook.coverPath, COVER_PX, COVER_PX)
                }
            }
            val live = ttsLiveState()
            WidgetSnapshot(
                hasContent = true,
                isAudiobook = false,
                isWarm = live.warm,
                isPlaying = live.playing,
                title = ebook.name,
                author = ebook.author,
                cover = cover
            )
        } else {
            WidgetSnapshot.EMPTY
        }
    }

    // ── Live playback state ──────────────────────────────────────────────────

    /** Audiobook state — reads plain Kotlin fields, safe from any thread. */
    private fun audiobookLiveState(bookId: Long): Live {
        if (!PlayerInstance.isInitialized()) return Live(warm = false, playing = false)
        return try {
            val p = PlayerInstance.getInstance()
            val active = p.activeBook
            val warm = active != null && active.audioBookId == bookId
            Live(warm = warm, playing = warm && p.state == State.PLAYING)
        } catch (e: Exception) {
            Live(warm = false, playing = false)
        }
    }

    /** TTS state — the player must be read on its (main) application looper.
     *  Never constructs the TtsPlayer (peek only). Warm = narration session
     *  active or paused-but-ready, which is the only case we can resume in-process. */
    @androidx.annotation.OptIn(UnstableApi::class)
    private suspend fun ttsLiveState(): Live = withContext(Dispatchers.Main) {
        val tts = PlayerInstance.peekTtsPlayer() ?: return@withContext Live(warm = false, playing = false)
        try {
            val playing = tts.isPlaying
            val warm = playing || tts.playbackState == Player.STATE_READY
            Live(warm = warm, playing = playing)
        } catch (e: Exception) {
            Live(warm = false, playing = false)
        }
    }

    // ── Cover decoding ─────────────────────────────────────────────────────

    private inline fun coverFor(key: String, decode: () -> Bitmap?): Bitmap? {
        if (key == cachedKey && cachedCover != null) return cachedCover
        val bmp = decode()
        if (bmp != null) {
            cachedKey = key
            cachedCover = bmp
        }
        return bmp
    }

    private fun decodeAudiobookCover(book: AudioBookEntity): Bitmap? {
        val bytes = book.image
        if (bytes.isNotEmpty() && ImageUtils.isValidImageData(bytes)) {
            val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
            opts.inSampleSize = ImageUtils.calculateInSampleSize(opts, COVER_PX, COVER_PX)
            opts.inJustDecodeBounds = false
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)?.let { return it }
        }
        val url = book.imageURL
        if (url.isNotEmpty() && !url.startsWith("http")) {
            return ImageUtils.decodeSampledBitmapFromFile(url, COVER_PX, COVER_PX)
        }
        return null
    }
}

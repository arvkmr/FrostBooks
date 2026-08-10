package com.krossreg.frostbooksplayer.core.audio

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import com.krossreg.frostbooksplayer.core.objects.AudioBook
import com.krossreg.frostbooksplayer.utils.ImageUtils
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicLong

class ArtworkLoader(
    private val scope: CoroutineScope,
    private val onArtworkLoaded: (Bitmap?) -> Unit,
) {
    private val generation = AtomicLong(0)

    fun load(book: AudioBook) {
        val requestGeneration = generation.incrementAndGet()
        scope.launch {
            val decoded: Bitmap? = try {
                if (book.albumArt != null && book.albumArt!!.isNotEmpty()) {
                    BitmapFactory.decodeByteArray(book.albumArt, 0, book.albumArt!!.size)
                } else if (book.albumArtURL.isNotEmpty() && !book.albumArtURL.startsWith("http")) {
                    ImageUtils.decodeSampledBitmapFromFile(book.albumArtURL, 800, 800)
                } else null
            } catch (_: Exception) { null }

            withContext(Dispatchers.Main) {
                if (generation.get() == requestGeneration) onArtworkLoaded(decoded)
            }
        }
    }

    fun clear() {
        generation.incrementAndGet()
        onArtworkLoaded(null)
    }
}

package com.krossreg.frostbooksplayer.core

import android.content.ContentProvider
import android.content.ContentResolver
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.util.Log
import com.krossreg.frostbooksplayer.R
import com.krossreg.frostbooksplayer.core.db.AudioDatabase
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileNotFoundException
import java.io.InputStream

/**
 * Streams locally stored cover art without putting large bitmaps in MediaBrowser Binder results.
 *
 * Android Auto can fetch artwork from a renderer process whose UID differs from the browser that
 * requested the catalog. The manifest therefore exposes this provider, while this implementation
 * remains strictly read-only and accepts only `/book/{numericId}` paths.
 */
class AndroidAutoArtworkProvider : ContentProvider() {
    private companion object {
        const val TAG = "AndroidAutoArtwork"
    }

    private val providerScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onCreate(): Boolean = context != null

    override fun getType(uri: Uri): String = "image/*"

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        if (mode != "r") throw FileNotFoundException("Android Auto artwork is read-only")
        val bookId = uri.pathSegments
            .takeIf { it.size == 2 && it[0] == "book" }
            ?.get(1)
            ?.toLongOrNull()
            ?: throw FileNotFoundException("Unknown artwork URI")
        val appContext = context?.applicationContext
            ?: throw FileNotFoundException("Provider is unavailable")
        val pipe = ParcelFileDescriptor.createPipe()
        providerScope.launch {
            try {
                ParcelFileDescriptor.AutoCloseOutputStream(pipe[1]).use { output ->
                    val book = AudioDatabase.getDatabase(appContext)
                        .getAudioBookDao()
                        .getAudioBookSync(bookId)
                        ?.book

                    val bytesWritten = book?.let {
                        openStoredAudiobookArtwork(appContext, it.image, it.imageURL)
                            ?.use { artwork -> artwork.copyTo(output) }
                    } ?: 0L
                    if (bytesWritten == 0L) {
                        BitmapFactory.decodeResource(
                            appContext.resources,
                            R.drawable.book_default,
                            BitmapFactory.Options().apply { inSampleSize = 1 },
                        )
                            ?.compress(Bitmap.CompressFormat.PNG, 100, output)
                    }
                }
            } catch (error: Exception) {
                // A car host may abandon an image request while scrolling; don't cancel the
                // provider scope or affect subsequent cover requests when its pipe closes early.
                Log.d(TAG, "Unable to stream artwork for book $bookId", error)
            }
        }
        return pipe[0]
    }

    override fun shutdown() {
        providerScope.cancel()
        super.shutdown()
    }

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?,
    ): Cursor? = null

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0

    override fun update(
        uri: Uri,
        values: ContentValues?,
        selection: String?,
        selectionArgs: Array<out String>?,
    ): Int = 0
}

/**
 * The `content://` URI that serves cover art for [audioBookId] through
 * [AndroidAutoArtworkProvider].
 *
 * This is the artwork source for anything on this device -- the browse tree and the now-playing
 * metadata alike. The LAN URL from `MediaCastServer` exists for Cast and Sonos receivers, which
 * are off-device and have no other way to fetch it; using it on device made local artwork depend
 * on the phone having a Wi-Fi address and on an ephemeral port staying put, neither of which
 * holds in a car.
 *
 * [versionKey] busts Android Auto's image cache when a book's artwork changes.
 */
internal fun androidAutoArtworkUri(context: Context, audioBookId: Long, versionKey: String): Uri =
    Uri.Builder()
        .scheme(ContentResolver.SCHEME_CONTENT)
        .authority("${context.packageName}.androidauto.artwork")
        .appendPath("book")
        .appendPath(audioBookId.toString())
        .appendQueryParameter("v", versionKey)
        .build()

/** Opens either of the two artwork representations used by the audiobook database. */
internal fun openStoredAudiobookArtwork(
    context: Context,
    inlineBytes: ByteArray,
    location: String,
): InputStream? {
    if (inlineBytes.isNotEmpty()) return ByteArrayInputStream(inlineBytes)
    if (location.isBlank()) return null

    return try {
        val uri = Uri.parse(location)
        when (uri.scheme?.lowercase()) {
            ContentResolver.SCHEME_CONTENT,
            ContentResolver.SCHEME_FILE -> context.contentResolver.openInputStream(uri)
            null -> File(location).takeIf(File::isFile)?.inputStream()
            else -> null // Network artwork is intentionally never fetched on the browse path.
        }
    } catch (_: Exception) {
        null
    }
}

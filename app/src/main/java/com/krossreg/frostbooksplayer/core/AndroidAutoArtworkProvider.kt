package com.krossreg.frostbooksplayer.core

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.ParcelFileDescriptor
import com.krossreg.frostbooksplayer.R
import com.krossreg.frostbooksplayer.core.db.AudioDatabase
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.io.FileNotFoundException

/** Streams locally stored cover art to trusted media hosts without Binder-sized byte arrays. */
class AndroidAutoArtworkProvider : ContentProvider() {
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
            ParcelFileDescriptor.AutoCloseOutputStream(pipe[1]).use { output ->
                val bytes = AudioDatabase.getDatabase(appContext)
                    .getAudioBookDao()
                    .getAudioBookSync(bookId)
                    ?.book
                    ?.image
                    ?.takeIf { it.isNotEmpty() }
                if (bytes != null) {
                    output.write(bytes)
                } else {
                    BitmapFactory.decodeResource(appContext.resources, R.drawable.book_default)
                        ?.compress(Bitmap.CompressFormat.PNG, 100, output)
                }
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

package com.krossreg.frostbooksplayer.core.objects

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.util.Log
import java.io.File

/**
 * Permanently deletes a book's underlying files from the device. Android-dependent: needs a
 * [Context] to reach the SAF [android.content.ContentResolver]. Library/DB cleanup is handled
 * separately by the caller — this only touches the physical files.
 */
object FileDeleter {
    private const val TAG = "FileDeleter"

    /**
     * Attempts to delete each SAF document referenced by [uriStrings] (the per-file `path` values
     * stored on the book — already de-duplicated by the caller, since one M4B can back many
     * chapters). Returns the number of files successfully removed. Failures (file already gone,
     * revoked permission) are logged and skipped so a single bad URI can't abort the batch.
     */
    fun deleteDocuments(context: Context, uriStrings: List<String>): Int {
        var deleted = 0
        for (raw in uriStrings) {
            if (raw.isBlank()) continue
            try {
                val uri = Uri.parse(raw)
                if (DocumentsContract.deleteDocument(context.contentResolver, uri)) {
                    deleted++
                } else {
                    Log.w(TAG, "deleteDocument returned false for $raw")
                }
            } catch (e: Exception) {
                Log.e(TAG, "Failed to delete $raw", e)
            }
        }
        return deleted
    }

    /**
     * Deletes an app-internal artifact (e.g. an extracted ebook cover) by absolute file path.
     * No-op for blank paths or files outside app storage that no longer exist.
     */
    fun deleteLocalFile(path: String) {
        if (path.isBlank()) return
        try {
            val file = File(path)
            if (file.exists()) file.delete()
        } catch (e: Exception) {
            Log.e(TAG, "Failed to delete local file $path", e)
        }
    }
}

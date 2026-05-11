package com.krossreg.frostbooksplayer.core

import android.content.Context
import android.graphics.BitmapFactory
import android.net.Uri
import android.provider.DocumentsContract
import android.util.Log
import com.krossreg.frostbooksplayer.core.db.EbookDao
import com.krossreg.frostbooksplayer.core.db.EbookEntity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import me.ag2s.epublib.domain.EpubBook
import me.ag2s.epublib.epub.EpubReader
import com.krossreg.frostbooksplayer.R
import kotlinx.coroutines.flow.firstOrNull
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream

class EbookScanner(uri: Uri, private val context: Context, private val ebookDao: EbookDao) {

    private val ioScope = CoroutineScope(Dispatchers.IO)
    private val TAG = "EBOOK_SCAN"

    init {
        ioScope.launch {
            try {
                Log.d(TAG, "Starting ebook scan for URI: $uri")
                val treeId = DocumentsContract.getTreeDocumentId(uri)
                scanDirectory(uri, treeId)

                // Remove missing ebooks if setting is enabled
                val sharedPrefs = context.getSharedPreferences(context.getString(R.string.preferences_open_books), Context.MODE_PRIVATE)
                if (sharedPrefs.getBoolean("remove_missing", true)) {
                    removeMissingEbooks()
                }
            } catch (e: Exception) {
                Log.e(TAG, "Error scanning ebooks", e)
            }
        }
    }

    private suspend fun removeMissingEbooks() {
        Log.d(TAG, "Checking for missing ebooks...")
        val allEbooks = ebookDao.getAllEbooks().firstOrNull() ?: return
        for (ebook in allEbooks) {
            val ebookUri = Uri.parse(ebook.path)
            if (!documentExists(ebookUri)) {
                Log.d(TAG, "  - Removing missing ebook: ${ebook.name} (Path: ${ebook.path})")
                ebookDao.deleteEbook(ebook)
                // Clean up cover image if it exists
                if (ebook.coverPath.isNotEmpty()) {
                    val coverFile = File(ebook.coverPath)
                    if (coverFile.exists()) coverFile.delete()
                }
            }
        }
    }

    private fun documentExists(uri: Uri): Boolean {
        return try {
            val c = context.contentResolver.query(uri, arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID), null, null, null)
            val exists = c?.use { it.count > 0 } ?: false
            exists
        } catch (e: Exception) {
            false
        }
    }

    private suspend fun scanDirectory(baseUri: Uri, docId: String) {
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(baseUri, docId)
        val cursor = context.contentResolver.query(
            childrenUri,
            arrayOf(
                DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                DocumentsContract.Document.COLUMN_MIME_TYPE,
                DocumentsContract.Document.COLUMN_SIZE
            ),
            null, null, null
        )

        cursor?.use { c ->
            while (c.moveToNext()) {
                val childDocId = c.getString(0)
                val name = c.getString(1) ?: ""
                val mime = c.getString(2) ?: ""
                
                if (DocumentsContract.Document.MIME_TYPE_DIR == mime) {
                    scanDirectory(baseUri, childDocId)
                } else if (isEbookFile(name)) {
                    processEbookFile(baseUri, childDocId, name)
                }
            }
        }
    }

    private fun isEbookFile(name: String): Boolean {
        val low = name.lowercase()
        return low.endsWith(".epub") || low.endsWith(".txt")
    }

    private suspend fun processEbookFile(baseUri: Uri, docId: String, name: String) {
        val ebookUri = DocumentsContract.buildDocumentUriUsingTree(baseUri, docId)
        val path = ebookUri.toString()
        
        val existing = ebookDao.getEbookByPath(path)
        if (existing != null) {
            if (existing.isExcluded) {
                Log.d(TAG, "Ebook already exists but is excluded: $name")
                return
            }
            return
        }

        var title = name.substringBeforeLast(".")
        var author = "Unknown"
        var coverPath = ""

        if (name.lowercase().endsWith(".epub")) {
            try {
                context.contentResolver.openInputStream(ebookUri)?.use { input ->
                    val book: EpubBook = EpubReader().readEpub(input)
                    title = if (!book.title.isNullOrBlank()) book.title else title
                    author = book.metadata.authors.firstOrNull()?.let { 
                        "${it.firstname} ${it.lastname}".trim() 
                    } ?: "Unknown"
                    
                    // Extract cover
                    book.coverImage?.let { coverResource ->
                        val coverDir = File(context.filesDir, "covers")
                        if (!coverDir.exists()) coverDir.mkdirs()
                        val coverFile = File(coverDir, "${System.currentTimeMillis()}.jpg")
                        coverFile.outputStream().use { out ->
                            out.write(coverResource.data)
                        }
                        coverPath = coverFile.absolutePath
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "Error parsing EPUB metadata for $name", e)
            }
        }
        
        val ebook = EbookEntity(
            name = title,
            author = author,
            path = path,
            coverPath = coverPath
        )
        
        ebookDao.insertEbook(ebook)
        Log.d(TAG, "Added ebook: $title")
    }
}

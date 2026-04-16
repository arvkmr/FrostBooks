package com.krossreg.krossbooksmanagerplayer.core

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.util.Log
import com.krossreg.krossbooksmanagerplayer.core.db.AudioBookEntity
import com.krossreg.krossbooksmanagerplayer.core.db.AudioBookFileEntity
import com.krossreg.krossbooksmanagerplayer.core.db.AudioRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import java.io.Closeable
import java.lang.Exception
import java.lang.RuntimeException
import java.util.*
import kotlin.math.floor
import kotlinx.coroutines.launch
import java.io.File
import kotlin.coroutines.resume
import kotlin.coroutines.suspendCoroutine


class LibraryBuilderSAF(uri: Uri, context:Context, private val repository: AudioRepository) {

    private val ioScope = CoroutineScope(Dispatchers.IO)

    init {
        ioScope.launch {
            try {
                dumpDirData(uri, context)
            } catch (e: SecurityException) {
                Log.e("LibraryBuilderSAF", "Permission denied for URI: $uri", e)
            } catch (e: Exception) {
                Log.e("LibraryBuilderSAF", "Error scanning library", e)
            }
        }
    }

    private fun dumpDirData(uri: Uri?, context: Context) {
        if (uri == null) return
        
        val treeId = try {
            DocumentsContract.getTreeDocumentId(uri)
        } catch (e: Exception) {
            Log.e("LibraryBuilderSAF", "Failed to get tree ID from $uri", e)
            return
        }

        var childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(uri, treeId)
        // Keep track of our directory hierarchy
        val dirNodes: MutableList<Uri> = LinkedList()
        dirNodes.add(childrenUri)


        while (!dirNodes.isEmpty()) {

            childrenUri = dirNodes.removeAt(0) // get the item from top


            Log.d("TAG", "node uri: " + childrenUri)
            val c = try {
                context.contentResolver.query(
                    childrenUri,
                    arrayOf(
                        DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                        DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                        DocumentsContract.Document.COLUMN_MIME_TYPE,
                        DocumentsContract.Document.COLUMN_SIZE
                    ),
                    null,
                    null,
                    null
                )
            } catch (e: Exception) {
                Log.e("LibraryBuilderSAF", "Query failed for $childrenUri", e)
                null
            }
            try {


                while (c!!.moveToNext()) {

                    val docId = c.getString(0)
                    val name = c.getString(1)
                    val mime = c.getString(2)
                    Log.d(
                        ContentValues.TAG,
                        "docId: $docId, name: $name, mime: $mime"
                    )
                    if (isDirectory(mime)) {
                        val newNode =
                            DocumentsContract.buildChildDocumentsUriUsingTree(uri, docId)
                        ioScope.launch {
                            addBook(uri, newNode, context, docId, name)
                        }
                    } else if(name.contains(".m4a")) {
                        addSingleTrackBook(uri)
                    }
                }
            } finally {
                closeQuietly(c)
            }
        }
    }

    // Util method to close a closeable
    private fun closeQuietly(closeable: Closeable?) {
        if (closeable != null) {
            try {
                closeable.close()
            } catch (re: RuntimeException) {
                throw re
            } catch (ignore: Exception) {
                // ignore exception
            }
        }
    }
    // Util method to check if the mime type is a directory
    private fun isDirectory(mimeType: String): Boolean {
        return DocumentsContract.Document.MIME_TYPE_DIR == mimeType
    }


    fun probe(uri: Uri, context: Context ): MediaInformation? {

        val safeInputPath = FFmpegKitConfig.getSafParameterForRead(context, uri)

        val mediaInformation = FFprobeKit.getMediaInformation(safeInputPath)

        return mediaInformation.mediaInformation

    }


    private fun addSingleTrackBook(uri: Uri?) {

    }


    //function that return a newly created audiobook object
    private suspend fun addBook(dir: Uri, newNode: Uri, context: Context, path:String, dirName:String) {

        val audiobook = AudioBook()

        //initialize values to the audiobook object
        audiobook.audioBookId = floor(Math.random() * 9000000000L).toLong() + 1000000000L


        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(
            dir,path)
        Log.d("TAG", "node uri: $childrenUri")
        val c = try {
            context.contentResolver.query(
                childrenUri,
                arrayOf(
                    DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                    DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                    DocumentsContract.Document.COLUMN_MIME_TYPE,
                    DocumentsContract.Document.COLUMN_SIZE
                ),
                null,
                null,
                null
            )
        } catch (e: Exception) {
            Log.e("LibraryBuilderSAF", "Query failed for $childrenUri", e)
            null
        }

        var info: MediaInformation? = null
        var newUri: Uri? = null
        try {
            if (c != null) {
                while (c.moveToNext()) {
                    val docId = c.getString(0)
                    val name = c.getString(1) ?: ""
                    val mime = c.getString(2) ?: ""

                    if (isDirectory(mime)) {
                        // TODO Handle book collection
                        // Do a recursive call ??
                    } else if (name.contains(".mp3") || name.contains(".m4a") || name.contains(".aac")) {

                        newUri = DocumentsContract.buildDocumentUriUsingTree(dir, docId)
                        info = probe(newUri, context)

                        var track: Int? = null
                        var title: String = ""
                        info?.let {
                            if (it.tags.has("track")) {
                                track = try {
                                    it.tags.get("track").toString().toInt()
                                } catch (e: Exception) {
                                    null
                                }
                            }

                            if (it.tags.has("title")) {
                                title = (it.tags?.get("title").toString())
                            }

                            val audioFile = AudioBookFileEntity(
                                id = 0,
                                audioBookId = audiobook.audioBookId,
                                index = track,
                                path = newUri.toString(),
                                name = title,
                                durationInSecs = it.duration.toFloat(),
                                elapsedSeconds = 0F,
                                size = it.size.toLong() / 1024 / 1024
                            )

                            repository.insertAudioFile(audioFile)
                        }
                    }
                }
            }
        } catch (e: Exception) {
            Log.e("LibraryBuilderSAF", "Error processing children of $dirName", e)
        } finally {
            closeQuietly(c)

            info?.let {
                if (it.tags.has("title")) {
                    audiobook.name = (it.tags?.get("title").toString())
                }
                if (it.tags.has("artist")) {
                    audiobook.author = it.tags?.get("artist").toString()
                }
                if (it.tags.has("TYER")) {
                    audiobook.year = it.tags?.get("TYER").toString()
                }
                if (it.tags.has("genre")) {
                    audiobook.genre = it.tags?.get("genre").toString()
                }
                if (it.tags.has("composer")) {
                    audiobook.narrator = it.tags?.get("composer").toString()
                }
                val image: ByteArray = ByteArray(0)
                var imageUrl: String = ""

                newUri?.let { ur ->
                    val cacheDir = context.filesDir
                    val pipesDir = File(cacheDir, "images")
                    pipesDir.mkdirs();
                    imageUrl = pipesDir.absolutePath + File.separator+"${audiobook.audioBookId}.jpg"

                    createCoverArt(context, ur, imageUrl)
                }

                val audiobookEntity = AudioBookEntity(
                    id = 0,
                    name = audiobook.name,
                    author = audiobook.author,
                    narrator = audiobook.narrator,
                    year = audiobook.year,
                    source = childrenUri.toString(),
                    genre = audiobook.genre,
                    currentIndex = 0,
                    image = image,
                    imageURL = imageUrl,
                    audioBookId = audiobook.audioBookId,
                    collectionId = null,
                    isLiked = false,
                    addedOn = System.currentTimeMillis(),
                    isFinished = false
                )
                repository.insertAudioBook(audiobookEntity)

            }
        }
    }

    private suspend fun createCoverArt(context: Context, uri: Uri, outPath: String) : Boolean {

        val url = FFmpegKitConfig.getSafParameterForRead(context,uri)
        FFmpegKit.execute("-y -i $url -an -vcodec copy $outPath")
        return suspendCoroutine { continuation ->
            FFmpegKit.executeAsync("-y -i $url -an -vcodec copy $outPath", FFmpegSessionCompleteCallback {
                if(File(outPath).exists()){
                    continuation.resume( true)
                }
                else continuation.resume( false)
            })
        }
    }
}

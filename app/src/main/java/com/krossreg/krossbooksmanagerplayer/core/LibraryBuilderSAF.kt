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
import com.arthenica.ffmpegkit.*
import kotlinx.coroutines.launch
import java.io.File
import kotlin.coroutines.Continuation
import kotlin.coroutines.resume
import kotlin.coroutines.suspendCoroutine


class LibraryBuilderSAF(uri: Uri, context:Context, private val repository: AudioRepository) {

    private val ioScope = CoroutineScope(Dispatchers.IO)

    init {
            dumpDirData(uri,context)


    }


    private fun dumpDirData(uri: Uri?, context: Context) {

        var childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(
            uri,
            DocumentsContract.getTreeDocumentId(uri)
        )
        // Keep track of our directory hierarchy
        val dirNodes: MutableList<Uri> = LinkedList()
        dirNodes.add(childrenUri)


        while (!dirNodes.isEmpty()) {

            childrenUri = dirNodes.removeAt(0) // get the item from top


            Log.d("TAG", "node uri: " + childrenUri)
            val c = context.contentResolver.query(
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
                        if (uri != null) {
                            addBook(uri, newNode, context, docId, name)
                        }
                    } else if(name.contains(".m4a")) {
                        addSingleTrackBook(uri)
                    }
                }
            } finally {
                closeQuietly(c)
            }

            //jsonRep.put(childrenUri.path!!, next)

        }


    }

//var obje = JSONObject()
/*
    private fun walkDirectories (childrenUri: Uri, docID:Uri, context: Context) : JSONObject {

        val obj = JSONObject()
        val array = JSONArray()
        Log.d("TAG", "node uri: $docID")
        val c = context.contentResolver.query(
            docID,
            arrayOf(
                DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                DocumentsContract.Document.COLUMN_MIME_TYPE
            ),
            null,
            null,
            null
        )
        try {


            while (c!!.moveToNext()) {

                val docId = c.getString(0)
                val name = c.getString(1)
                val mime = c.getString(2)

                Log.d("Files", "docId: $docId, name: $name, mime: $mime"
                )
                if (isDirectory(mime)) {
                    val newNode =
                        DocumentsContract.buildChildDocumentsUriUsingTree(childrenUri, docId)

                    val oldObj = walkDirectories(childrenUri, newNode, context)
                    array.put(oldObj)
                }
                else {
                    array.put( c.getString(0))
                }
            }
        } finally {
            closeQuietly(c)
            obj.put(docID.path!!, array)
        }

        return obj
    }*/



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
    private fun addBook(dir: Uri, newNode: Uri, context: Context, path:String, dirName:String) {

        ioScope.launch {
            val audiobook = AudioBook()

            //initialize values to the audiobook object
            audiobook.audioBookId = floor(Math.random() * 9000000000L).toLong() + 1000000000L


            context.contentResolver
            val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(
                dir,path)
            Log.d("TAG", "node uri: $childrenUri")
            val c = context.contentResolver.query(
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
            var info: MediaInformation? = null
            var newUri: Uri? = null
            try {
                while (c!!.moveToNext()) {

                    val docId = c.getString(0)
                    val name = c.getString(1)
                    val mime = c.getString(2)


                    if (isDirectory(mime)) {
                        // TODO Handle book collection
                        // Do a recursive call ??
                    } else if (name.contains(".mp3") || name.contains(".m4a") || name.contains(".aac")) {

                        newUri = DocumentsContract.buildDocumentUriUsingTree(dir,docId);
                        info = probe(newUri, context)

                        var track : Int? = null
                        var title : String = ""
                        info?.let {
                            if (it.tags.has("track")) {
                                track =  it.tags.get("track").toString().toInt()
                            }

                            if (it.tags.has("title")) {
                                title = (it.tags?.get("title").toString())
                            }

                            // TODO save info in Audiobook instead, at the end, look at the album field to decide how many books to create and then add everything to db

                            val audioFile = AudioBookFileEntity(
                                0,
                                audiobook.audioBookId,
                                track,
                                newUri.toString(),
                                title,
                                it.duration.toFloat(),
                                0F,
                                info.size.toLong()/1024/1024
                            )


                            repository.insertAudioFile(audioFile);

                        }

                        // TODO handle case when there is no info

                    }
                }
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
                        val file  = context.filesDir


                        // PIPES ARE CREATED UNDER THE PIPES DIRECTORY
                        val cacheDir = context.filesDir
                        val pipesDir = File(cacheDir, "images")
                        pipesDir.mkdirs();
                        imageUrl = pipesDir.absolutePath + File.separator+"${audiobook.audioBookId}.jpg"

                        createCoverArt(context, ur, imageUrl)
                    }

                    val audiobookEntity = AudioBookEntity(
                        0,
                        audiobook.name,
                        audiobook.author,
                        audiobook.narrator,
                        audiobook.year,
                        childrenUri.toString(),
                        audiobook.genre,
                        0,
                        image,
                        imageUrl,
                        audiobook.audioBookId,
                        false,
                        System.currentTimeMillis(),
                        false
                    )
                    repository.insertAudioBook(audiobookEntity)

                }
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

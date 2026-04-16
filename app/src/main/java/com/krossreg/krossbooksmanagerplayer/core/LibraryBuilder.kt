package com.krossreg.krossbooksmanagerplayer.core

import android.util.Log
import com.google.gson.Gson
import com.krossreg.krossbooksmanagerplayer.core.db.AudioBookEntity
import com.krossreg.krossbooksmanagerplayer.core.db.AudioBookFileEntity
import com.krossreg.krossbooksmanagerplayer.core.db.AudioRepository
import com.krossreg.krossbooksmanagerplayer.core.db.CollectionEntity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import org.jaudiotagger.audio.AudioFile
import org.jaudiotagger.audio.AudioFileIO
import org.jaudiotagger.tag.FieldKey
import org.jaudiotagger.tag.Tag
import org.jaudiotagger.tag.TagField
import org.jaudiotagger.tag.id3.AbstractID3v2Frame
import org.jaudiotagger.tag.id3.framebody.FrameBodyAPIC
import org.jaudiotagger.tag.images.ArtworkFactory
import org.jaudiotagger.tag.mp4.field.Mp4TagCoverField
import java.io.File
import kotlin.math.floor


class LibraryBuilder(relativePath: String, private val repository: AudioRepository) {

    private val ioScope = CoroutineScope(Dispatchers.IO)

    init {
        val dir = File(relativePath)
        ioScope.launch {
            processDirectory(dir)
        }
    }

    private suspend fun processDirectory(dir: File, parentCollectionId: Long? = null) {
        val children = dir.listFiles()?.toList() ?: return
        
        children.forEach { child ->
            if (child.isDirectory) {
                processDirectory(child, parentCollectionId)
            }
        }
        
        detectCollectionsOrBooks(dir, parentCollectionId)
    }

    private suspend fun detectCollectionsOrBooks(dir: File, parentCollectionId: Long?) {
        val children = dir.listFiles()?.toList() ?: return
        val subDirectories = children.filter { it.isDirectory }
        
        if (subDirectories.isEmpty()) return
        
        val leafDirectories = subDirectories.filter { isLeafDirectory(it) }
        
        if (leafDirectories.isNotEmpty()) {
            val collectionId = createCollection(dir, parentCollectionId, leafDirectories)
            leafDirectories.forEach { addBook(it, collectionId) }
        } else {
            processNestedCollections(dir, parentCollectionId)
        }
    }

    private fun isLeafDirectory(dir: File): Boolean {
        val files = dir.listFiles()?.toList() ?: return false
        val hasAudioFiles = files.any { isAudioFile(it) }
        return hasAudioFiles
    }

    private fun isAudioFile(file: File): Boolean {
        return file.extension.lowercase() in listOf("mp3", "m4a", "wav", "flac", "ogg", "wma")
    }

    private suspend fun createCollection(dir: File, parentCollectionId: Long?, books: List<File>): Long {
        val coverArt = extractCoverArtFromBooks(books)
        val collection = CollectionEntity(
            name = dir.name,
            path = dir.absolutePath,
            bookCount = books.size,
            parentCollectionId = parentCollectionId,
            coverArt = coverArt
        )
        return repository.insertCollection(collection)
    }

    private fun extractCoverArtFromBooks(books: List<File>): ByteArray? {
        for (bookDir in books) {
            val files = bookDir.listFiles()?.toList()?.filter { isAudioFile(it) } ?: continue
            if (files.isNotEmpty()) {
                for (file in files) {
                    val audioFile = try { AudioFileIO.read(file) } catch (e: Exception) { null }
                    audioFile?.tag?.let { tag ->
                        val coverart = tag.getFields(FieldKey.COVER_ART).firstOrNull()
                        if (coverart != null) {
                            return if (file.extension == "m4a") {
                                (coverart as Mp4TagCoverField).data
                            } else {
                                try {
                                    val coverArtFrame = (coverart as AbstractID3v2Frame).body as FrameBodyAPIC
                                    if (coverArtFrame.isImageUrl) {
                                        null
                                    } else {
                                        coverArtFrame.imageData
                                    }
                                } catch (e: Exception) {
                                    null
                                }
                            }
                        }
                    }
                }
            }
        }
        return null
    }

    private suspend fun processNestedCollections(dir: File, parentCollectionId: Long?) {
        val children = dir.listFiles()?.toList() ?: return
        val subDirectories = children.filter { it.isDirectory }
        
        subDirectories.forEach { subDir ->
            val subSubDirs = subDir.listFiles()?.filter { it.isDirectory }?.toList() ?: emptyList()
            if (subSubDirs.isNotEmpty()) {
                processDirectory(subDir, parentCollectionId)
            }
        }
    }

    private fun addBook(dir: File, collectionId: Long? = null) {
        ioScope.launch {
            if (dir.exists()) {
                val files = dir.listFiles()?.toList()?.filter { isAudioFile(it) } ?: return@launch
                if (files.isEmpty()) return@launch
                val audiobook = AudioBook()
                val jBookTag: AudioFile? = try { AudioFileIO.read(files[0]) } catch (e: Exception) { null }
                jBookTag?.let { it1 ->
                    val tag: Tag = it1.tag

                    audiobook.author = tag.getFirst(FieldKey.ARTIST)
                    audiobook.year = tag.getFirst(FieldKey.YEAR)
                    audiobook.genre = tag.getFirst(FieldKey.GENRE)
                    audiobook.narrator = tag.getFirst(FieldKey.COMPOSER)
                    audiobook.source = dir.absolutePath
                    audiobook.audioBookId = floor(Math.random() * 9000000000L).toLong() + 1000000000L
                    var image: ByteArray = ByteArray(0)
                    var imageUrl: String = ""
                    val coverart: TagField? = tag.getFields(FieldKey.COVER_ART).firstOrNull()
                    if (coverart != null) {
                        if (files[0].name.endsWith("m4a")) {
                            image = (coverart as Mp4TagCoverField).data
                        } else if (files[0].name.endsWith("mp3")) {
                            try {
                                val coverArtFrame = (coverart as AbstractID3v2Frame).body as FrameBodyAPIC
                                if (coverArtFrame.isImageUrl) {
                                    imageUrl = coverArtFrame.imageUrl
                                } else {
                                    image = coverArtFrame.imageData
                                }
                            } catch (e: Exception) { }
                        }
                    }

                    audiobook.name = dir.name
                    val audiobookEntity = AudioBookEntity(
                        id = 0,
                        name = audiobook.name,
                        author = audiobook.author,
                        narrator = audiobook.narrator,
                        year = audiobook.year,
                        source = dir.absolutePath,
                        genre = audiobook.genre,
                        currentIndex = 0,
                        image = image,
                        imageURL = imageUrl,
                        audioBookId = audiobook.audioBookId,
                        collectionId = collectionId,
                        isLiked = false,
                        addedOn = System.currentTimeMillis(),
                        isFinished = false
                    )
                    repository.insertAudioBook(audiobookEntity)
                }

                for (file in files) {
                    val jFile: AudioFile? = try { AudioFileIO.read(file) } catch (e: Exception) { null }
                    jFile?.let { it1 ->
                        val audioTag: Tag = it1.tag
                        val audioFile = AudioBookFileEntity(
                            id = 0,
                            audioBookId = audiobook.audioBookId,
                            index = try { audioTag.getFirst(FieldKey.TRACK).toInt() } catch (e: Exception) { 0 },
                            path = file.absolutePath,
                            name = audioTag.getFirst(FieldKey.TITLE),
                            durationInSecs = it1.audioHeader.trackLength.toFloat(),
                            elapsedSeconds = 0F,
                            size = file.length()
                        )
                        repository.insertAudioFile(audioFile)
                    }
                    val gson = Gson()
                    val json = gson.toJson(audiobook)
                    Log.e(this.javaClass.name, "Audio File object is  :${json}")
                }
            }
        }
    }
}

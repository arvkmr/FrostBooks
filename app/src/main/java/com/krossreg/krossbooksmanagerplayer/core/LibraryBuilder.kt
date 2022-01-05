package com.krossreg.krossbooksmanagerplayer.core

import android.media.Image
import android.os.Environment
import android.util.Log
import com.google.gson.Gson
import com.krossreg.krossbooksmanagerplayer.core.db.AudioBookEntity
import com.krossreg.krossbooksmanagerplayer.core.db.AudioBookFileEntity
import com.krossreg.krossbooksmanagerplayer.core.db.AudioRepository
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
import java.lang.Exception
import kotlin.math.floor


class LibraryBuilder(relativePath: String, private val repository: AudioRepository) {

    private val ioScope = CoroutineScope(Dispatchers.IO)

    init {
        val dir = File(relativePath)
        val files = dir.listFiles()?.toList()

        files?.let {
            for(file in files) {
                for (valbook in repository.books.value!!)
                {
                    if(valbook.bookFiles.first().path.equals(file.absoluteFile)){

                    }
                }

                addBook(file)
            }
        }

    }

    //function that return a newly created audiobook object
    private fun addBook(dir:File) {
        ioScope.launch {
            //checks if the audiobook is present or not if so get its attributes
            if (dir.exists()) {
                val files = dir.listFiles()?.toList()

                val audiobook = AudioBook()
                audiobook.name = dir.nameWithoutExtension
                var jBookTag: AudioFile? = null

                kotlin.runCatching {
                    jBookTag = AudioFileIO.read(files?.get(0))


                    jBookTag?.let {
                        val tag: Tag = it.tag

                        //initialize values to the audiobook object
                        audiobook.author = tag.getFirst(FieldKey.ARTIST)
                        audiobook.year = tag.getFirst(FieldKey.YEAR)
                        audiobook.genre = tag.getFirst(FieldKey.GENRE)
                        audiobook.narrator = tag.getFirst(FieldKey.COMPOSER)
                        audiobook.source = dir.absolutePath
                        audiobook.audioBookId =
                            floor(Math.random() * 9000000000L).toLong() + 1000000000L
                        var image: ByteArray = ByteArray(0)
                        var imageUrl: String = ""
                        val coverart: TagField? = tag.getFields(FieldKey.COVER_ART).first()
                        if (files?.get(0)?.name?.endsWith("m4a") == true) {

                            image = (coverart as Mp4TagCoverField).data
                        } else if (files?.get(0)?.name?.endsWith("mp3") == true) {
                            val coverArt = (coverart as AbstractID3v2Frame).body as FrameBodyAPIC
                            val artwork = ArtworkFactory.getNew()
                            artwork.mimeType = coverArt.mimeType
                            artwork.pictureType = coverArt.pictureType
                            if (coverArt.isImageUrl) {
                                artwork.isLinked = true
                                imageUrl = coverArt.imageUrl
                            } else {
                                image = coverArt.imageData
                            }
                        }


                        val audiobookEntity = AudioBookEntity(
                            0,
                            audiobook.name,
                            audiobook.author,
                            audiobook.narrator,
                            audiobook.year,
                            dir.absolutePath,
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



                    if (files != null) {
                        for (file in files) {

                            //add all files to the audio file linked list with their properties
                            val fileSizeInBytes = file.length()
                            val fileSizeInKB = fileSizeInBytes / 1024
                            val jFile: AudioFile? = AudioFileIO.read(file)
                            jFile?.let {
                                val audioTag: Tag = it.tag


                                //adding this db
                                val audioFile = AudioBookFileEntity(
                                    0,
                                    audiobook.audioBookId,
                                    audioTag.getFirst(FieldKey.TRACK).toInt(),
                                    file.absolutePath,
                                    audioTag.getFirst(FieldKey.TITLE),
                                    it.audioHeader.trackLength,
                                    0F,
                                    fileSizeInKB
                                );

                                repository.insertAudioFile(audioFile);
                            }
                            //just for printing the object as a string
                            val gson = Gson()
                            val json = gson.toJson(audiobook)
                            Log.e(this.javaClass.name, "Audio File object is  :${json}")
                        }
                    }
                }
            }
        }

    }
}
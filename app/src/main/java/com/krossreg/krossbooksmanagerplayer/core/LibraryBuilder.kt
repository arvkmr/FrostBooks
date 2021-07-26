package com.krossreg.krossbooksmanagerplayer.core

import android.os.Environment
import android.util.Log
import com.google.gson.Gson
import org.jaudiotagger.audio.AudioFile
import org.jaudiotagger.audio.AudioFileIO
import org.jaudiotagger.tag.FieldKey
import org.jaudiotagger.tag.Tag
import java.io.File
import kotlin.math.floor


class LibraryBuilder(relativePath:String) {

    init {
       //traversing the audiobook directory
        val dirPath =Environment.getExternalStorageDirectory()
        val dir = File(dirPath.absolutePath+relativePath)
        val files = dir.listFiles()?.toList()
        files?.let {
            for(file in files) {
                addBook(file)
            }
        }

    }

    //function that return a newly created audiobook object
    private fun addBook(dir:File) {

        //checks if the audiobook is present or not if so get its attributes
        if (dir.exists()) {
            val files = dir.listFiles()?.toList()
            val audiobook = AudioBook()
            val jBookTag: AudioFile? = AudioFileIO.read(files?.get(0))
            jBookTag?.let {
                val tag: Tag = it.tag

                //initialize values to the audiobook object
                audiobook.author = tag.getFirst(FieldKey.ARTIST)
                audiobook.year   = tag.getFirst(FieldKey.YEAR)
                audiobook.narrator =tag.getFirst(FieldKey.COMPOSER)
                audiobook.source  = dir.absolutePath

                audiobook.audioBookId = floor(Math.random() * 9000000000L)
                    .toLong() + 1000000000L
            }

            if (files != null) {
                for(file in files) {

                    //add all files to the audio file linked list with their properties

                    val jFile: AudioFile? = AudioFileIO.read(file)
                    jFile?.let {
                        val audioTag: Tag = it.tag

                        val audible = com.krossreg.krossbooksmanagerplayer.core.AudioFile()

                        audible.name = audioTag.getFirst(FieldKey.TITLE)
                        audible.path = file.absolutePath
                        audible.index = audioTag.getFirst(FieldKey.TRACK).toInt()
                        audible.durationInSecs = it.audioHeader.trackLength
                        audible.elapsedSeconds = 0F;
                        audible.id = floor(Math.random() * 9000000000L).toLong() + 1000000000L

                        //adding this audio track to the audiobook file list
                        audiobook.audioFileList.add(audible)

                        //just for printing the object as a string
                        val gson = Gson()
                        val json = gson.toJson(audiobook)
                        Log.d(this.javaClass.name,"Audio File object is  :${json}")
                    }
                }
            }
        }
    }
}
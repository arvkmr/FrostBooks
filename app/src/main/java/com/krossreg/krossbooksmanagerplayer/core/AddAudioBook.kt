package com.krossreg.krossbooksmanagerplayer.core

import android.os.Environment
import android.util.Log
import com.google.gson.Gson
import org.jaudiotagger.audio.AudioFile
import org.jaudiotagger.audio.AudioFileIO
import org.jaudiotagger.tag.FieldKey
import org.jaudiotagger.tag.Tag
import java.io.File
import java.util.*


class AddAudioBook(val path:String) {


    //function that return a newly created audiobook object
     fun add() {

              val dir_path =Environment.getExternalStorageDirectory()
              val dir = File(dir_path.absolutePath+path)

              //checks if the audiobook is present or not if so get its attributes
              if (dir.exists()) {
                  var files = dir.listFiles()
                  val audbook = AudioBook()
                  val f: AudioFile? = AudioFileIO.read(files[0])
                  val tag: Tag = f!!.tag

                  audbook.author = tag.getFirst(FieldKey.ARTIST)
                  audbook.year   = tag.getFirst(FieldKey.YEAR)
                  audbook.narrator =tag.getFirst(FieldKey.COMPOSER)
                  audbook.source  = dir.absolutePath
                  //a UUID is pretty much unique but since here we are truncating it to 10 digits,it may not be unique
                  audbook.audioBookId = UUID.randomUUID().toString().take(10)





                  for(i in 0..files.size)
                  {
                      val f: AudioFile? = AudioFileIO.read(files[i])
                      val tag: Tag = f!!.tag

                      val audfile = com.krossreg.krossbooksmanagerplayer.core.AudioFile()

                      audfile.name = tag.getFirst(FieldKey.TITLE)
                      audfile.path = files[i].absolutePath
                      audfile.index = tag.getFirst(FieldKey.TRACK).toInt()
                      audfile.durationInSecs = f.getAudioHeader().getTrackLength()
                      audfile.elapsedSeconds = 0F;
                      audfile.id = UUID.randomUUID().toString().take(10)


                      //adding this audio track to the audiobook file list
                      audbook.audioFileList.add(audfile)

                      //just for printing the object as a string
                      val gson = Gson()
                      val json = gson.toJson(audbook)
                      Log.d("mytag","Audio File object is  :${json}")
                  }




              }

     }





    //add all files to the audiofile linked list with their properties


      //initalize values to the audiobook object

}
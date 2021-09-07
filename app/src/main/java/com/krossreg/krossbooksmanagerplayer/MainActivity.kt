package com.krossreg.krossbooksmanagerplayer

import android.Manifest
import android.os.Bundle
import android.util.Log
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.lifecycle.Observer
import androidx.navigation.findNavController
import androidx.navigation.ui.AppBarConfiguration
import androidx.navigation.ui.setupActionBarWithNavController
import androidx.navigation.ui.setupWithNavController
import com.google.android.material.bottomnavigation.BottomNavigationView
import com.google.common.primitives.UnsignedInts.toLong
import com.google.gson.Gson
import com.krossreg.krossbooksmanagerplayer.core.AudioBook
import com.krossreg.krossbooksmanagerplayer.core.AudioBookFile
import com.krossreg.krossbooksmanagerplayer.core.db.AudioDatabase
import com.krossreg.krossbooksmanagerplayer.core.LibraryBuilder
import com.krossreg.krossbooksmanagerplayer.core.db.AudioBookAndFiles
import com.krossreg.krossbooksmanagerplayer.core.db.AudioRepository


class MainActivity : AppCompatActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        val navView: BottomNavigationView = findViewById(R.id.nav_view)

        val navController = findNavController(R.id.nav_host_fragment)
        // Passing each menu ID as a set of Ids because each
        // menu should be considered as top level destinations.
        val appBarConfiguration = AppBarConfiguration(setOf(
            R.id.navigation_home, R.id.navigation_dashboard, R.id.navigation_notifications
        ))
      //  setupActionBarWithNavController(navController, appBarConfiguration)
        navView.setupWithNavController(navController)
        //to ask for user permission to access  storage on their phone
        ActivityCompat.requestPermissions(
            this, arrayOf(
                Manifest.permission.READ_EXTERNAL_STORAGE,
                Manifest.permission.WRITE_EXTERNAL_STORAGE
            ), 1
        ) //



        val database by lazy { AudioDatabase.getDatabase(this) }
        val repository by lazy { AudioRepository( database.getAudioBookDao() , database.getAudioFileDao() ) }
        //val bookdir = LibraryBuilder("/Audiobooks", repository)

        var audioBooks: List<AudioBookAndFiles>

        var allAudioBooks:MutableList<AudioBook> = mutableListOf()
        repository.books.observe(this, Observer {
            audioBooks = repository.books.value!!


            for(a_book in audioBooks)
            {
                val audBook = AudioBook()
                audBook.audioBookId = a_book.book.audioBookId
                audBook.author = a_book.book.author
                audBook.genre = a_book.book.genre
                audBook.albumArt = a_book.book.image
                audBook.albumArtURL = a_book.book.imageURL
                audBook.narrator = a_book.book.narrator
                audBook.year = a_book.book.year
                audBook.source = a_book.book.source
                audBook.narrator = a_book.book.narrator

                //adding the necessary audiofiles
                for(a_file in a_book.bookFiles)
                {
                    val audioFile = AudioBookFile(toLong(a_file.id),
                        a_file.index!!,a_file.path,a_file.name,a_file.durationInSecs,a_file.elapsedSeconds, a_file.audioBookId)
                    audBook.audioBookFileList.add(audioFile)

                }
                allAudioBooks.add(audBook)

            }
            val gson = Gson()
            val json= gson.toJson(allAudioBooks)
            Log.e("Files in db are", json)

        })
    }

}
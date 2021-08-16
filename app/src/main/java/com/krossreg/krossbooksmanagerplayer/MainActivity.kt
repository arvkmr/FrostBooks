package com.krossreg.krossbooksmanagerplayer

import android.Manifest
import android.os.Bundle
import android.util.Log
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.lifecycle.Observer
import androidx.lifecycle.observe
import androidx.navigation.findNavController
import androidx.navigation.ui.AppBarConfiguration
import androidx.navigation.ui.setupActionBarWithNavController
import androidx.navigation.ui.setupWithNavController
import com.google.android.material.bottomnavigation.BottomNavigationView
import com.krossreg.krossbooksmanagerplayer.core.db.AudioDatabase
import com.krossreg.krossbooksmanagerplayer.core.LibraryBuilder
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
        setupActionBarWithNavController(navController, appBarConfiguration)
        navView.setupWithNavController(navController)
        //to ask for user permission to access  storage on their phone
        ActivityCompat.requestPermissions(
            this, arrayOf(
                Manifest.permission.READ_EXTERNAL_STORAGE,
                Manifest.permission.WRITE_EXTERNAL_STORAGE
            ), 1
        ) //

        val bookdir = LibraryBuilder("/Audiobooks")

        val database by lazy { AudioDatabase.getDatabase(this) }
        val repository by lazy { AudioRepository( database.getAudioBookDao() , database.getAudioFileDao() ) }


        repository.books.observe(this, Observer {
            Log.d("Files in db are",  repository.books.value.toString())
        })
    }

}
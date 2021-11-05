package com.krossreg.krossbooksmanagerplayer

import android.Manifest
import android.content.Context
import android.content.SharedPreferences
import android.os.Bundle
import android.os.Environment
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
import android.widget.Toast
import com.obsez.android.lib.filechooser.ChooserDialog
import java.io.File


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

        val sharedPref = this.getSharedPreferences(getString(R.string.preferences_open_books), Context.MODE_PRIVATE)
        val dir = sharedPref.getString(getString(R.string.books_directory),"");
        if(dir == ""){
            ChooserDialog(this@MainActivity)
                .withFilter(true, false)
                .withStartFile( Environment.getExternalStorageDirectory().absolutePath) // to handle the result(s)
                .withChosenListener { path, pathFile ->

                    val database by lazy { AudioDatabase.getDatabase(this) }
                    val repository by lazy { AudioRepository( database.getAudioBookDao() , database.getAudioFileDao() ) }

                    LibraryBuilder(path, repository)

                }
                .build()
                .show()
        }


    }





    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
    }

}